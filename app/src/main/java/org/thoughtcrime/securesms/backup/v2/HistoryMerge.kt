/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2

import androidx.annotation.WorkerThread
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.signal.core.models.ServiceId
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.ServiceId.PNI
import org.signal.core.models.backup.MediaRootBackupKey
import org.signal.core.util.Base64
import org.signal.core.util.SqlUtil
import org.signal.core.util.Stopwatch
import org.signal.core.util.forEach
import org.signal.core.util.insertInto
import org.signal.core.util.logging.Log
import org.signal.core.util.orNull
import org.signal.core.util.readToSet
import org.signal.core.util.readToSingleLong
import org.signal.core.util.readToSingleObject
import org.signal.core.util.toInt
import org.signal.core.util.update
import org.signal.core.util.withinTransaction
import org.signal.libsignal.zkgroup.groups.GroupMasterKey
import org.signal.ringrtc.CallLinkRootKey
import org.thoughtcrime.securesms.backup.v2.importer.CallLinkArchiveImporter
import org.thoughtcrime.securesms.backup.v2.importer.ChatItemArchiveImporter
import org.thoughtcrime.securesms.backup.v2.importer.ContactArchiveImporter
import org.thoughtcrime.securesms.backup.v2.importer.GroupArchiveImporter
import org.thoughtcrime.securesms.backup.v2.processor.AdHocCallArchiveProcessor
import org.thoughtcrime.securesms.backup.v2.proto.AdHocCall
import org.thoughtcrime.securesms.backup.v2.proto.Chat
import org.thoughtcrime.securesms.backup.v2.proto.ChatItem
import org.thoughtcrime.securesms.backup.v2.proto.Contact
import org.thoughtcrime.securesms.backup.v2.proto.Group
import org.thoughtcrime.securesms.backup.v2.proto.GroupChangeChatUpdate
import org.thoughtcrime.securesms.backup.v2.proto.SimpleChatUpdate
import org.thoughtcrime.securesms.backup.v2.stream.BackupImportReader
import org.thoughtcrime.securesms.backup.v2.util.forEachFilePointer
import org.thoughtcrime.securesms.conversation.colors.AvatarColor
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.CallTable
import org.thoughtcrime.securesms.database.IdentityTable
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.MessageTypes
import org.thoughtcrime.securesms.database.RecipientTable
import org.thoughtcrime.securesms.database.SQLiteDatabase
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.ThreadTable
import org.thoughtcrime.securesms.database.model.GroupsV2UpdateMessageConverter
import org.thoughtcrime.securesms.database.model.databaseprotos.DecryptedGroupV2Context
import org.thoughtcrime.securesms.database.model.databaseprotos.MessageExtras
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientId
import org.thoughtcrime.securesms.service.webrtc.links.CallLinkRoomId
import org.thoughtcrime.securesms.util.SignalE164Util
import java.io.IOException
import kotlin.math.abs
import org.thoughtcrime.securesms.backup.v2.proto.CallLink as ArchiveCallLink
import org.thoughtcrime.securesms.backup.v2.proto.Recipient as ArchiveRecipient

/**
 * Adds the messages of a backup to an account that is in use. [BackupRepository.import] replaces the whole
 * database; this one only adds rows, and changes none but the summary of a chat that gets messages.
 *
 * What exists is recognized before anything is inserted, so the importers of the frames never meet a conflict:
 * - a message by its chat, its author and the time when it was sent, a message with edits by any of its versions
 * - a call by its id
 * - a new timer of a chat by its chat, its time and the timer, whoever is named as the one who set it
 * - what every device notes on its own, at its own time (a change of a group, a new safety number): by its content,
 *   see [importEvents]
 * - a contact by its service id or number, a group by its id, a chat by its recipient
 *
 * Of a message that exists nothing is imported. Settings of the account, chat folders, distribution lists and
 * sticker packs are not either: the account has its own. All of it is one transaction. Nothing gets an id for the
 * storage service, so nothing is written there because of the import.
 */
class HistoryMerge private constructor(private val db: SQLiteDatabase, private val now: Long, mediaRootBackupKey: ByteArray) {

  /**
   * @param added messages that were inserted; one with edits is one message
   * @param existing messages that were there already
   * @param skipped messages that are not taken over: expired ones, and those whose chat or author cannot be imported
   * @param localKeys by plaintext hash (base64), what opens the files of the backup. The database keeps one key for
   *   a file, so it can have another one for a file that was there before
   * @param firstAttachmentId attachments before this one were there already
   */
  class Result(val added: Int, val existing: Int, val skipped: Int, val localKeys: Map<String, ByteArray>, val firstAttachmentId: Long)

  class CanceledException : Exception()

  companion object {
    private val TAG = Log.tag(HistoryMerge::class)

    private const val BATCH_SIZE = 500

    /**
     * A change of a group that came in a message has the time of that message on every device, give or take some
     * milliseconds. What a device notices itself has the time of that moment, minutes apart if both are online.
     */
    private const val MAX_EVENT_DISTANCE = 60 * 60 * 1000L

    private const val EVENT_BITS = MessageTypes.KEY_EXCHANGE_MASK or MessageTypes.END_SESSION_BIT or MessageTypes.GROUP_V2_BIT or
      MessageTypes.ENCRYPTION_REMOTE_FAILED_BIT or MessageTypes.SPECIAL_TYPES_MASK

    /**
     * Either everything is added, or nothing, also when the app is killed meanwhile. Whoever wants to write to the
     * database waits until this is done.
     *
     * @throws CanceledException if [isCanceled] says so
     */
    @WorkerThread
    fun merge(frames: BackupImportReader, now: Long = System.currentTimeMillis(), isCanceled: () -> Boolean = { false }, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }): Result {
      val header = frames.getHeader() ?: throw IOException("The backup has no header")
      if (header.version > BackupRepository.VERSION) throw IOException("The backup has the unknown version ${header.version}")

      val stopwatch = Stopwatch("history-merge")
      var merge: HistoryMerge? = null
      var isDone = false
      try {
        // Not the raw database: observers are told after the commit.
        SignalDatabase.writableDatabase.withinTransaction { db ->
          val violations = foreignKeyViolations(db)
          // A message can refer to a later one. What is wrong in the end is found below, before the commit.
          db.execSQL("PRAGMA defer_foreign_keys = ON")
          stopwatch.split("start")

          merge = HistoryMerge(db, now, header.mediaRootBackupKey.toByteArray())
          merge.importAll(frames, isCanceled, onProgress)
          stopwatch.split("frames")
          merge.finish()
          stopwatch.split("finish")

          val newViolations = foreignKeyViolations(db) - violations
          check(newViolations.isEmpty()) { "Foreign key check failed: ${newViolations.map { it.substringBefore(' ') }.toSet()}" }
          if (isCanceled()) throw CanceledException()
          stopwatch.split("check")
        }
        isDone = true
      } finally {
        if (!isDone) {
          // They have ids of the import, which is undone.
          RecipientId.clearCache()
          AppDependencies.recipientCache.clear()
          SignalDatabase.threads.clearCache()
        }
      }

      merge!!.afterCommit()
      stopwatch.split("after")
      stopwatch.stop(TAG)
      return Result(merge.added, merge.existing, merge.skipped, merge.localKeys, merge.firstAttachmentId).also {
        Log.i(TAG, "Added ${it.added} messages, ${it.existing} existed, ${it.skipped} skipped")
      }
    }

    private fun foreignKeyViolations(db: SQLiteDatabase): Set<String> =
      db.rawQuery("PRAGMA foreign_key_check", null).readToSet { "${it.getString(0)} ${it.getString(1)} ${it.getString(2)} ${it.getString(3)}" }
  }

  /** @param authorId null for a change of a group, which says itself who made it */
  private data class EventContent(val threadId: Long, val authorId: RecipientId?, val type: Long, val details: Any?)

  /** @param editors who made each change of a group, null if that is not known */
  private data class EventText(val content: EventContent, val editors: Map<GroupChangeChatUpdate.Update, ByteString?> = emptyMap()) {
    /** Another app does not always know who it was. */
    fun saysTheSameAs(other: EventText): Boolean =
      content == other.content && editors.all { (update, editor) -> editor == null || other.editors[update] == null || editor == other.editors[update] }
  }

  private class Event(val item: ChatItem, val key: MessageKey, val text: EventText)

  private class EventHere(val dateSent: Long, val text: EventText)

  private data class MessageKey(val threadId: Long, val authorId: RecipientId, val dateSent: Long)

  private class MessageHere(val id: Long, val dateSent: Long, val type: Long, val body: String, val expiresIn: Long) {
    val isTimer = MessageTypes.isExpirationTimerUpdate(type)

    /** A change of a group, a call, or something else that nobody has written. */
    val isNotice = (type and (MessageTypes.GROUP_V2_BIT or MessageTypes.KEY_EXCHANGE_MASK or MessageTypes.END_SESSION_BIT)) != 0L ||
      (type and MessageTypes.BASE_TYPE_MASK) in 1 until MessageTypes.BASE_INBOX_TYPE
  }

  private val self = Recipient.self().id
  private val firstRecipientId = nextId(RecipientTable.TABLE_NAME)
  private val firstMessageId = nextId(MessageTable.TABLE_NAME)
  private val firstAttachmentId = nextId(AttachmentTable.TABLE_NAME)

  private val importState = ImportState(MediaRootBackupKey(mediaRootBackupKey))
  private val messages = ChatItemArchiveImporter(db, importState, BATCH_SIZE, isMerge = true)

  /** Recipients that are only known by their id so far: a member of a group, or somebody who was mentioned. */
  private val withoutDetails = mutableSetOf<RecipientId>()
  private val newChats = mutableSetOf<Long>()

  /** Given to [messages], but maybe not in the database yet. With it: whether it is a new timer of the chat. */
  private val pending = mutableMapOf<MessageKey, Boolean>()
  private val changedThreads = mutableSetOf<Long>()
  private val calls = mutableSetOf<Pair<Long, RecipientId>>()

  /** They come last, when all of them are known. */
  private val events = mutableListOf<Event>()
  private val localKeys = mutableMapOf<String, ByteArray>()

  private var added = 0
  private var existing = 0
  private var skipped = 0

  private fun nextId(table: String): Long = db.rawQuery("SELECT COALESCE(MAX(_id), 0) + 1 FROM $table", null).readToSingleLong()

  private fun importAll(frames: BackupImportReader, isCanceled: () -> Boolean, onProgress: (Long, Long) -> Unit) {
    val total = frames.getStreamLength()
    var count = 0
    for (frame in frames) {
      when {
        frame.recipient != null -> import(frame.recipient)
        frame.chat != null -> import(frame.chat)
        frame.chatItem != null -> import(frame.chatItem)
        frame.adHocCall != null -> import(frame.adHocCall)
        else -> Unit // the account has its own settings
      }
      if (++count % 100 == 0) {
        if (isCanceled()) throw CanceledException()
        onProgress(frames.getBytesRead(), total)
      }
    }
    importEvents(isCanceled)
    messages.flush()
  }

  // -- Recipients --

  private fun import(recipient: ArchiveRecipient) {
    val id: RecipientId? = when {
      recipient.self != null -> self
      recipient.contact != null -> import(recipient.contact)
      recipient.group != null -> import(recipient.group)
      recipient.callLink != null -> import(recipient.callLink)
      recipient.releaseNotes != null -> SignalStore.releaseChannel.releaseChannelRecipientId
      else -> null
    }
    if (id != null) importState.remoteToLocalRecipientId[recipient.id] = id
  }

  private fun import(contact: Contact): RecipientId? {
    val aci = ACI.parseOrNull(contact.aci?.toByteArray())
    val pni = PNI.parseOrNull(contact.pni?.toByteArray())
    val e164 = contact.e164?.let { SignalE164Util.formatAsE164("+$it") }

    val byAci = aci?.let { SignalDatabase.recipients.getByAci(it).orNull() }
    if (byAci != null && byAci !in withoutDetails) return byAci
    val byPni = pni?.let { SignalDatabase.recipients.getByPni(it).orNull() }
    val byE164 = e164?.let { SignalDatabase.recipients.getByE164(it).orNull() }
    if (byAci == null) {
      // A number can go to another person. So these count only if nothing says that it is somebody else.
      listOfNotNull(byPni, byE164).firstOrNull { aci == null || SignalDatabase.recipients.getRecord(it).aci == null }?.let { return it }
    }

    // Only what nobody has yet, otherwise the importer would change that recipient.
    val new = contact.newBuilder()
      .pni(contact.pni.takeIf { byPni == null && pni != null })
      .e164(contact.e164.takeIf { byE164 == null && e164 != null })
      .username(contact.username?.takeUnless { SignalDatabase.recipients.getByUsername(it).isPresent })
      .identityKey(contact.identityKey?.takeUnless { hasIdentity((aci ?: pni).toString()) })
      // The user has compared the safety number on another device, not on this one.
      .identityState(Contact.IdentityState.DEFAULT)
      .build()
    if (aci == null && new.pni == null && new.e164 == null) return null

    val id = byAci?.also { fillIds(it, new.pni?.let { pni }, new.e164?.let { e164 }) } ?: insertRecipient(aci, new.pni?.let { pni }, new.e164?.let { e164 })
    withoutDetails -= id
    check(ContactArchiveImporter.import(new) == id) { "A contact was not imported" }
    return id
  }

  private fun hasIdentity(address: String): Boolean =
    db.rawQuery("SELECT COUNT(*) FROM ${IdentityTable.TABLE_NAME} WHERE ${IdentityTable.ADDRESS} = ?", SqlUtil.buildArgs(address)).readToSingleLong() > 0

  /**
   * A recipient that did not exist. The usual way would also get the profile from the server, and give it an id for the
   * storage service.
   */
  private fun insertRecipient(aci: ACI?, pni: PNI?, e164: String?): RecipientId {
    val id = db.insertInto(RecipientTable.TABLE_NAME)
      .values(
        RecipientTable.ACI_COLUMN to aci?.toString(),
        RecipientTable.PNI_COLUMN to pni?.toString(),
        RecipientTable.E164 to e164,
        RecipientTable.AVATAR_COLOR to AvatarColor.random().serialize()
      )
      .run()
    check(id > 0) { "A contact was not imported" }
    return RecipientId.from(id)
  }

  private fun fillIds(id: RecipientId, pni: PNI?, e164: String?) {
    db.update(RecipientTable.TABLE_NAME)
      .values(RecipientTable.PNI_COLUMN to pni?.toString(), RecipientTable.E164 to e164)
      .where("${RecipientTable.ID} = ?", id)
      .run()
  }

  /** The importers look these up, and would create them in the usual way. */
  private fun ensureRecipient(serviceId: ByteString?) {
    when (val id = ServiceId.parseOrNull(serviceId)) {
      is ACI -> if (!id.isUnknown && !SignalDatabase.recipients.getByAci(id).isPresent) withoutDetails += insertRecipient(id, null, null)
      is PNI -> if (!id.isUnknown && !SignalDatabase.recipients.getByPni(id).isPresent) withoutDetails += insertRecipient(null, id, null)
      null -> Unit
    }
  }

  private fun import(group: Group): RecipientId {
    val groupId = GroupId.v2(GroupMasterKey(group.masterKey.toByteArray()))
    SignalDatabase.recipients.getByGroupId(groupId).orNull()?.let { return it }

    group.snapshot?.let { snapshot ->
      snapshot.members.forEach { ensureRecipient(it.userId) }
      snapshot.membersPendingProfileKey.forEach {
        ensureRecipient(it.member?.userId)
        ensureRecipient(it.addedByUserId)
      }
      snapshot.membersPendingAdminApproval.forEach { ensureRecipient(it.userId) }
    }
    return GroupArchiveImporter.import(group)
  }

  private fun import(callLink: ArchiveCallLink): RecipientId? {
    val roomId = try {
      CallLinkRoomId.fromCallLinkRootKey(CallLinkRootKey(callLink.rootKey.toByteArray()))
    } catch (_: Exception) {
      return null
    }
    return SignalDatabase.recipients.getByCallLinkRoomId(roomId).orNull() ?: CallLinkArchiveImporter.import(callLink)
  }

  // -- Chats --

  private fun import(chat: Chat) {
    val recipientId = importState.remoteToLocalRecipientId[chat.recipientId] ?: return
    val existing = SignalDatabase.threads.getThreadIdFor(recipientId)
    val threadId = existing ?: insertThread(recipientId, chat)
    if (existing == null) newChats += threadId

    importState.chatIdToLocalRecipientId[chat.id] = recipientId
    importState.chatIdToLocalThreadId[chat.id] = threadId
    importState.chatIdToBackupRecipientId[chat.id] = chat.recipientId
    importState.recipientIdToLocalThreadId[recipientId] = threadId
  }

  /** Of its settings only this: whether it is in the archive. */
  private fun insertThread(recipientId: RecipientId, chat: Chat): Long =
    db.insertInto(ThreadTable.TABLE_NAME)
      .values(
        ThreadTable.RECIPIENT_ID to recipientId.serialize(),
        ThreadTable.ARCHIVED to chat.archived.toInt(),
        ThreadTable.READ to ThreadTable.ReadStatus.READ.serialize(),
        ThreadTable.ACTIVE to 1
      )
      .run()

  // -- Messages --

  private fun import(item: ChatItem) {
    collectLocalKeys(item)

    val author = importState.remoteToLocalRecipientId[item.authorId]
    val threadId = importState.chatIdToLocalThreadId[item.chatId]
    val admin = item.adminDeletedMessage?.adminId
    if (author == null || threadId == null || !item.hasContent() || (admin != null && importState.remoteToLocalRecipientId[admin] == null)) {
      skipped++
      return
    }

    // A change of the verified state has the author as the recipient.
    val from = when (item.updateMessage?.simpleUpdate?.type) {
      SimpleChatUpdate.Type.IDENTITY_VERIFIED, SimpleChatUpdate.Type.IDENTITY_DEFAULT -> if (item.outgoing != null) importState.chatIdToLocalRecipientId[item.chatId]!! else self
      else -> author
    }
    fun key(dateSent: Long) = MessageKey(threadId, from, dateSent)

    val callId = item.updateMessage?.individualCall?.callId ?: item.updateMessage?.groupCall?.callId
    if (callId != null) {
      val peer = importState.chatIdToLocalRecipientId[item.chatId]!!
      if (!calls.add(callId to peer)) {
        skipped++
        return
      }
      if (hasCall(callId, peer)) {
        existing++
        return
      }
    } else if (item.isEvent()) {
      val values = messages.contentOf(item.updateMessage!!)
      val text = eventText(threadId, from, values.getAsLong(MessageTable.TYPE), values.getAsString(MessageTable.BODY), values.getAsByteArray(MessageTable.MESSAGE_EXTRAS))
      events += Event(item, key(item.dateSent), text)
      return
    } else if (item.updateMessage?.expirationTimerChange?.let { hasTimerChange(threadId, item.dateSent, it.expiresInMs) } == true) {
      existing++
      return
    }

    val isTimer = item.updateMessage?.expirationTimerChange != null
    val keys = (item.revisions.map { it.dateSent } + item.dateSent).map { key(it) }
    val same = keys.mapNotNull { findMessage(it) }.filter { isTimer == it.isTimer && !it.isNotice }
    if ((!isTimer && same.any { it.id < firstMessageId }) || wasMoved(item, key(item.dateSent), isTimer)) {
      existing++
      return
    }
    val expiresAt = (item.expireStartDate ?: 0) + (item.expiresInMs ?: 0)
    if ((item.expireStartDate ?: 0) > 0 && (item.expiresInMs ?: 0) > 0 && expiresAt <= now) {
      skipped++
      return
    }
    // Twice in the backup. The normal import keeps both only for these events, see MessageTable.removeDuplicatesPostBackupRestore.
    if (!item.isEventThatCanRepeat() && (same.any { it.id >= firstMessageId } || keys.any { pending[it] == isTimer })) {
      skipped++
      return
    }

    val dateSent = freeKey(key(item.dateSent)).dateSent
    insert(item, dateSent, threadId, keys + key(dateSent), isTimer)
  }

  /** Whether an import before this one has added it at another time, see [freeKey]. */
  private fun wasMoved(item: ChatItem, key: MessageKey, isTimer: Boolean): Boolean {
    val body = item.standardMessage?.text?.body.orEmpty()
    return generateSequence(findMessage(key)) { findMessage(key.copy(dateSent = it.dateSent - 1)) }
      .drop(1)
      .any { it.id < firstMessageId && !it.isNotice && it.isTimer == isTimer && if (isTimer) it.expiresIn == item.updateMessage?.expirationTimerChange?.expiresInMs else it.body == body }
  }

  /** Two rows of a chat cannot have the same author and time, also if one is a message and the other one a notice. */
  private fun freeKey(key: MessageKey): MessageKey {
    var free = key
    while (isTaken(free)) free = free.copy(dateSent = free.dateSent - 1)
    return free
  }

  private fun isTaken(key: MessageKey): Boolean = key in pending || findMessage(key) != null

  private fun insert(item: ChatItem, dateSent: Long, threadId: Long, keys: List<MessageKey>, isTimer: Boolean = false) {
    ensureMentioned(item)
    val revisions = item.revisions.filter { it.dateSent != item.dateSent && !isTaken(keys.last().copy(dateSent = it.dateSent)) }.distinctBy { it.dateSent }
    messages.import(item.adapted(isNewChat = threadId in newChats, revisions).newBuilder().dateSent(dateSent).build())
    added++
    changedThreads += threadId

    keys.forEach { pending[it] = isTimer }
    if (pending.size >= BATCH_SIZE) {
      messages.flush()
      pending.clear()
    }
  }

  // -- Events --

  /**
   * Each device writes these down with a time of its own, so the time does not tell which one exists already. An event
   * of the backup and one that is here are the same if they are in the same chat, say the same, and are at most
   * [MAX_EVENT_DISTANCE] apart. Each counts once, and the closest ones belong together: if somebody joined twice, both
   * times stay. In doubt the one of the backup is added: a notice can be there twice, but none is lost.
   */
  private fun importEvents(isCanceled: () -> Boolean) {
    val seen = mutableSetOf<Pair<MessageKey, EventText>>()
    val (unique, repeated) = events.partition { it.item.isEventThatCanRepeat() || seen.add(it.key to it.text) }
    skipped += repeated.size

    for ((threadId, inThread) in unique.groupBy { it.key.threadId }) {
      if (isCanceled()) throw CanceledException()
      val here = eventsHere(threadId)
      for ((content, ofBackup) in inThread.groupBy { it.text.content }) {
        val known = matches(ofBackup, here[content].orEmpty())
        for (event in ofBackup) {
          if (event in known) {
            existing++
            continue
          }
          val key = freeKey(event.key)
          insert(event.item, key.dateSent, threadId, listOf(key))
        }
      }
    }
  }

  private fun matches(ofBackup: List<Event>, here: List<EventHere>): Set<Event> {
    val known = mutableSetOf<Event>()
    val used = mutableSetOf<EventHere>()
    ofBackup
      .flatMap { event -> here.filter { it.text.saysTheSameAs(event.text) }.map { Triple(abs(event.key.dateSent - it.dateSent), event, it) } }
      .filter { it.first <= MAX_EVENT_DISTANCE }
      .sortedBy { it.first }
      .forEach { (_, event, partner) -> if (event !in known && used.add(partner)) known += event }
    return known
  }

  private fun eventsHere(threadId: Long): Map<EventContent, List<EventHere>> {
    val events = mutableMapOf<EventContent, MutableList<EventHere>>()
    db.rawQuery(
      """
      SELECT ${MessageTable.FROM_RECIPIENT_ID}, ${MessageTable.TYPE}, ${MessageTable.BODY}, ${MessageTable.MESSAGE_EXTRAS}, ${MessageTable.DATE_SENT}
      FROM ${MessageTable.TABLE_NAME}
      WHERE ${MessageTable.THREAD_ID} = ? AND ${MessageTable.ID} < ? AND
        ((${MessageTable.TYPE} & $EVENT_BITS) != 0 OR (${MessageTable.TYPE} & ${MessageTypes.BASE_TYPE_MASK}) < ${MessageTypes.BASE_INBOX_TYPE})
      """,
      SqlUtil.buildArgs(threadId, firstMessageId)
    ).forEach {
      val text = eventText(threadId, RecipientId.from(it.getLong(0)), it.getLong(1), it.getString(2), it.getBlob(3))
      events.getOrPut(text.content) { mutableListOf() } += EventHere(it.getLong(4), text)
    }
    return events
  }

  private fun eventText(threadId: Long, authorId: RecipientId, type: Long, body: String?, extras: ByteArray?): EventText {
    if (MessageTypes.isGroupV2(type)) {
      groupChange(body, extras)?.let { change ->
        val editors = change.updates.associate { it.splitEditor() }
        return EventText(EventContent(threadId, null, MessageTypes.GROUP_V2_BIT, editors.keys), editors)
      }
    }
    val base = (type and MessageTypes.BASE_TYPE_MASK).takeIf { it < MessageTypes.BASE_INBOX_TYPE } ?: 0
    return EventText(EventContent(threadId, authorId, base or (type and EVENT_BITS), body.orEmpty() to extras?.toByteString()))
  }

  /** The change, and who made it. */
  private fun GroupChangeChatUpdate.Update.splitEditor(): Pair<GroupChangeChatUpdate.Update, ByteString?> = when {
    genericGroupUpdate != null -> newBuilder().genericGroupUpdate(genericGroupUpdate.newBuilder().updaterAci(null).build()).build() to genericGroupUpdate.updaterAci
    groupCreationUpdate != null -> newBuilder().groupCreationUpdate(groupCreationUpdate.newBuilder().updaterAci(null).build()).build() to groupCreationUpdate.updaterAci
    groupNameUpdate != null -> newBuilder().groupNameUpdate(groupNameUpdate.newBuilder().updaterAci(null).build()).build() to groupNameUpdate.updaterAci
    groupAvatarUpdate != null -> newBuilder().groupAvatarUpdate(groupAvatarUpdate.newBuilder().updaterAci(null).build()).build() to groupAvatarUpdate.updaterAci
    groupDescriptionUpdate != null -> newBuilder().groupDescriptionUpdate(groupDescriptionUpdate.newBuilder().updaterAci(null).build()).build() to groupDescriptionUpdate.updaterAci
    groupMembershipAccessLevelChangeUpdate != null -> newBuilder().groupMembershipAccessLevelChangeUpdate(groupMembershipAccessLevelChangeUpdate.newBuilder().updaterAci(null).build()).build() to groupMembershipAccessLevelChangeUpdate.updaterAci
    groupAttributesAccessLevelChangeUpdate != null -> newBuilder().groupAttributesAccessLevelChangeUpdate(groupAttributesAccessLevelChangeUpdate.newBuilder().updaterAci(null).build()).build() to groupAttributesAccessLevelChangeUpdate.updaterAci
    groupAnnouncementOnlyChangeUpdate != null -> newBuilder().groupAnnouncementOnlyChangeUpdate(groupAnnouncementOnlyChangeUpdate.newBuilder().updaterAci(null).build()).build() to groupAnnouncementOnlyChangeUpdate.updaterAci
    groupAdminStatusUpdate != null -> newBuilder().groupAdminStatusUpdate(groupAdminStatusUpdate.newBuilder().updaterAci(null).build()).build() to groupAdminStatusUpdate.updaterAci
    groupMemberAddedUpdate != null -> newBuilder().groupMemberAddedUpdate(groupMemberAddedUpdate.newBuilder().updaterAci(null).build()).build() to groupMemberAddedUpdate.updaterAci
    groupInvitationRevokedUpdate != null -> newBuilder().groupInvitationRevokedUpdate(groupInvitationRevokedUpdate.newBuilder().updaterAci(null).build()).build() to groupInvitationRevokedUpdate.updaterAci
    groupJoinRequestApprovalUpdate != null -> newBuilder().groupJoinRequestApprovalUpdate(groupJoinRequestApprovalUpdate.newBuilder().updaterAci(null).build()).build() to groupJoinRequestApprovalUpdate.updaterAci
    groupInviteLinkResetUpdate != null -> newBuilder().groupInviteLinkResetUpdate(groupInviteLinkResetUpdate.newBuilder().updaterAci(null).build()).build() to groupInviteLinkResetUpdate.updaterAci
    groupInviteLinkEnabledUpdate != null -> newBuilder().groupInviteLinkEnabledUpdate(groupInviteLinkEnabledUpdate.newBuilder().updaterAci(null).build()).build() to groupInviteLinkEnabledUpdate.updaterAci
    groupInviteLinkAdminApprovalUpdate != null -> newBuilder().groupInviteLinkAdminApprovalUpdate(groupInviteLinkAdminApprovalUpdate.newBuilder().updaterAci(null).build()).build() to groupInviteLinkAdminApprovalUpdate.updaterAci
    groupInviteLinkDisabledUpdate != null -> newBuilder().groupInviteLinkDisabledUpdate(groupInviteLinkDisabledUpdate.newBuilder().updaterAci(null).build()).build() to groupInviteLinkDisabledUpdate.updaterAci
    groupExpirationTimerUpdate != null -> newBuilder().groupExpirationTimerUpdate(groupExpirationTimerUpdate.newBuilder().updaterAci(null).build()).build() to groupExpirationTimerUpdate.updaterAci
    groupMemberLabelAccessLevelChangeUpdate != null -> newBuilder().groupMemberLabelAccessLevelChangeUpdate(groupMemberLabelAccessLevelChangeUpdate.newBuilder().updaterAci(null).build()).build() to groupMemberLabelAccessLevelChangeUpdate.updaterAci
    groupMemberRemovedUpdate != null -> newBuilder().groupMemberRemovedUpdate(groupMemberRemovedUpdate.newBuilder().removerAci(null).build()).build() to groupMemberRemovedUpdate.removerAci
    groupSelfInvitationRevokedUpdate != null -> newBuilder().groupSelfInvitationRevokedUpdate(groupSelfInvitationRevokedUpdate.newBuilder().revokerAci(null).build()).build() to groupSelfInvitationRevokedUpdate.revokerAci
    else -> this to null
  }

  /** As the backup has it. A change that this app has seen itself is stored in another form. */
  private fun groupChange(body: String?, extras: ByteArray?): GroupChangeChatUpdate? = try {
    val description = extras?.let { MessageExtras.ADAPTER.decode(it).gv2UpdateDescription }
    description?.groupChangeUpdate
      ?: (description?.gv2ChangeDescription ?: body?.takeIf { it.isNotEmpty() }?.let { DecryptedGroupV2Context.ADAPTER.decode(Base64.decode(it)) })
        ?.let { GroupsV2UpdateMessageConverter.translateDecryptedChange(SignalStore.account.getServiceIds(), it) }
  } catch (e: IOException) {
    Log.w(TAG, "A change of a group cannot be read", e)
    null
  }

  /** The others are calls, or messages of the user that have the time of the sender. */
  private fun ChatItem.isEvent(): Boolean = updateMessage?.run {
    simpleUpdate != null || groupChange != null || profileChange != null || learnedProfileChange != null || threadMerge != null || sessionSwitchover != null
  } == true

  private fun hasCall(callId: Long, peer: RecipientId): Boolean =
    db.rawQuery("SELECT COUNT(*) FROM ${CallTable.TABLE_NAME} WHERE ${CallTable.CALL_ID} = ? AND ${CallTable.PEER} = ?", SqlUtil.buildArgs(callId, peer.toLong())).readToSingleLong() > 0

  /** Signal Desktop does not say who set the timer of a chat, its backups name the owner of the account for that. */
  private fun hasTimerChange(threadId: Long, dateSent: Long, expiresIn: Long): Boolean =
    db.rawQuery(
      """
      SELECT COUNT(*) FROM ${MessageTable.TABLE_NAME}
      WHERE ${MessageTable.DATE_SENT} = ? AND ${MessageTable.THREAD_ID} = ? AND ${MessageTable.EXPIRES_IN} = ? AND
        (${MessageTable.TYPE} & ${MessageTypes.EXPIRATION_TIMER_UPDATE_BIT}) != 0 AND ${MessageTable.ID} < ?
      """,
      SqlUtil.buildArgs(dateSent, threadId, expiresIn, firstMessageId)
    ).readToSingleLong() > 0

  // -- Parts of messages --

  private fun findMessage(key: MessageKey): MessageHere? =
    db.rawQuery(
      "SELECT ${MessageTable.ID}, ${MessageTable.DATE_SENT}, ${MessageTable.TYPE}, ${MessageTable.BODY}, ${MessageTable.EXPIRES_IN} FROM ${MessageTable.TABLE_NAME} WHERE ${MessageTable.DATE_SENT} = ? AND ${MessageTable.FROM_RECIPIENT_ID} = ? AND ${MessageTable.THREAD_ID} = ?",
      SqlUtil.buildArgs(key.dateSent, key.authorId.toLong(), key.threadId)
    ).readToSingleObject { MessageHere(it.getLong(0), it.getLong(1), it.getLong(2), it.getString(3).orEmpty(), it.getLong(4)) }

  private fun ChatItem.hasContent(): Boolean =
    (incoming != null || outgoing != null || directionless != null) &&
      listOfNotNull(
        standardMessage, contactMessage, stickerMessage, remoteDeletedMessage, updateMessage, paymentNotification,
        giftBadge, viewOnceMessage, directStoryReplyMessage, poll, adminDeletedMessage
      ).isNotEmpty()

  private fun ChatItem.isEventThatCanRepeat(): Boolean = when {
    updateMessage?.expirationTimerChange != null -> true
    else -> when (updateMessage?.simpleUpdate?.type) {
      SimpleChatUpdate.Type.CHAT_SESSION_REFRESH, SimpleChatUpdate.Type.BAD_DECRYPT -> true
      else -> false
    }
  }

  /** What was not read when the backup was made is old now. Nobody is notified, and disappearing messages start to disappear. */
  private fun ChatItem.adapted(isNewChat: Boolean, revisions: List<ChatItem> = emptyList()): ChatItem {
    val isTimerMissing = (expiresInMs ?: 0) > 0 && (expireStartDate ?: 0) == 0L && directionless == null
    val builder = newBuilder()
      .revisions(revisions.map { it.adapted(isNewChat) })
      .expireStartDate(if (isTimerMissing) now else expireStartDate)
      .pinDetails(pinDetails.takeIf { isNewChat })
    // These are parts of a oneof: setting one of them, even to null, removes the others.
    if (incoming != null) {
      builder.incoming(incoming.newBuilder().read(true).build())
    }
    val quote = standardMessage?.quote
    if (quote != null && importState.remoteToLocalRecipientId[quote.authorId] == null) {
      builder.standardMessage(standardMessage.newBuilder().quote(null).build())
    }
    val individualCall = updateMessage?.individualCall
    val groupCall = updateMessage?.groupCall
    if (individualCall != null) {
      builder.updateMessage(updateMessage.newBuilder().individualCall(individualCall.newBuilder().read(true).build()).build())
    } else if (groupCall != null) {
      builder.updateMessage(updateMessage.newBuilder().groupCall(groupCall.newBuilder().read(true).build()).build())
    }
    return builder.build()
  }

  private fun ensureMentioned(item: ChatItem) {
    item.standardMessage?.text?.bodyRanges?.forEach { ensureRecipient(it.mentionAci) }
    item.revisions.forEach { ensureMentioned(it) }
  }

  private fun collectLocalKeys(item: ChatItem) = item.forEachFilePointer { pointer, _ ->
    val hash = pointer.locatorInfo?.plaintextHash
    val key = pointer.locatorInfo?.localKey
    if (hash != null && key != null) localKeys.putIfAbsent(Base64.encodeWithPadding(hash.toByteArray()), key.toByteArray())
  }

  private fun import(call: AdHocCall) {
    val peer = importState.remoteToLocalRecipientId[call.recipientId] ?: return
    if (!hasCall(call.callId, peer)) AdHocCallArchiveProcessor.import(call, importState)
  }

  // -- The end --

  private fun finish() {
    // Without it, the storage service does not get them.
    db.update(RecipientTable.TABLE_NAME)
      .values(RecipientTable.STORAGE_SERVICE_ID to null)
      .where("${RecipientTable.ID} >= ?", firstRecipientId)
      .run()

    SignalDatabase.attachments.useDataOfOtherAttachments(firstAttachmentId)
    changedThreads.forEach { SignalDatabase.threads.update(it, unarchive = false, allowDeletion = false) }
  }

  private fun afterCommit() {
    db.rawQuery(
      """
      SELECT ${MessageTable.ID}, ${MessageTable.EXPIRE_STARTED}, ${MessageTable.EXPIRES_IN}
      FROM ${MessageTable.TABLE_NAME}
      WHERE ${MessageTable.ID} >= ? AND ${MessageTable.EXPIRE_STARTED} > 0 AND ${MessageTable.EXPIRES_IN} > 0
      """,
      SqlUtil.buildArgs(firstMessageId)
    ).forEach { AppDependencies.expiringMessageManager.scheduleDeletion(it.getLong(0), true, it.getLong(1), it.getLong(2)) }

    changedThreads.forEach { AppDependencies.databaseObserver.notifyConversationListeners(it) }
    AppDependencies.databaseObserver.notifyConversationListListeners()
  }
}
