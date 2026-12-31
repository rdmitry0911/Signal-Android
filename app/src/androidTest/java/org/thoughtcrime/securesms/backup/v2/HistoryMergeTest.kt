/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.Base64
import org.signal.core.util.CryptoUtil
import org.signal.core.util.forEach
import org.signal.core.util.getAllTableDefinitions
import org.signal.core.util.logging.Log
import org.signal.core.util.readFully
import org.signal.core.util.readToList
import org.signal.core.util.readToSingleLong
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroup
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroupChange
import org.signal.storageservice.storage.protos.groups.local.DecryptedString
import org.thoughtcrime.securesms.attachments.AttachmentId
import org.thoughtcrime.securesms.attachments.ArchivedAttachment
import org.thoughtcrime.securesms.backup.v2.proto.BackupInfo
import org.thoughtcrime.securesms.backup.v2.proto.Chat
import org.thoughtcrime.securesms.backup.v2.proto.ChatItem
import org.thoughtcrime.securesms.backup.v2.proto.ChatUpdateMessage
import org.thoughtcrime.securesms.backup.v2.proto.Contact
import org.thoughtcrime.securesms.backup.v2.proto.ExpirationTimerChatUpdate
import org.thoughtcrime.securesms.backup.v2.proto.FilePointer
import org.thoughtcrime.securesms.backup.v2.proto.Frame
import org.thoughtcrime.securesms.backup.v2.proto.Group
import org.thoughtcrime.securesms.backup.v2.proto.GroupChangeChatUpdate
import org.thoughtcrime.securesms.backup.v2.proto.GroupMemberJoinedUpdate
import org.thoughtcrime.securesms.backup.v2.proto.GroupNameUpdate
import org.thoughtcrime.securesms.backup.v2.proto.IndividualCall
import org.thoughtcrime.securesms.backup.v2.proto.MessageAttachment
import org.thoughtcrime.securesms.backup.v2.proto.Quote
import org.thoughtcrime.securesms.backup.v2.proto.Reaction
import org.thoughtcrime.securesms.backup.v2.proto.Self
import org.thoughtcrime.securesms.backup.v2.proto.SendStatus
import org.thoughtcrime.securesms.backup.v2.proto.SimpleChatUpdate
import org.thoughtcrime.securesms.backup.v2.proto.StandardMessage
import org.thoughtcrime.securesms.backup.v2.proto.Text
import org.thoughtcrime.securesms.backup.v2.stream.BackupImportReader
import org.thoughtcrime.securesms.backup.v2.stream.PlainTextBackupReader
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.DraftTable
import org.thoughtcrime.securesms.database.IdentityTable
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.ThreadTable
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.ReactionRecord
import org.thoughtcrime.securesms.database.model.databaseprotos.DecryptedGroupV2Context
import org.thoughtcrime.securesms.database.model.databaseprotos.GV2UpdateDescription
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientId
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.whispersystems.signalservice.internal.push.GroupContextV2
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread
import org.thoughtcrime.securesms.backup.v2.proto.Recipient as ArchiveRecipient

/** Adds backups to a database with messages, and compares every row that was there before. */
@RunWith(AndroidJUnit4::class)
class HistoryMergeTest {

  companion object {
    private const val TAG = "HistoryMergeTest"
    private const val DAY = 86_400_000L
    private const val MINUTE = 60_000L

    private const val SELF = 1L
    private const val FRIEND = 2L
    private const val STRANGER = 3L
    private const val GROUP = 4L
    private const val FRIEND_CHAT = 10L
    private const val STRANGER_CHAT = 11L
    private const val GROUP_CHAT = 12L

    /** What the list of chats shows. Everything else of an existing chat has to stay. */
    private val SUMMARY = setOf(
      ThreadTable.DATE, ThreadTable.MEANINGFUL_MESSAGES, ThreadTable.SNIPPET, ThreadTable.SNIPPET_TYPE, ThreadTable.SNIPPET_URI, ThreadTable.SNIPPET_CONTENT_TYPE,
      ThreadTable.SNIPPET_EXTRAS, ThreadTable.SNIPPET_MESSAGE_ID, ThreadTable.SNIPPET_MESSAGE_EXTRAS, ThreadTable.STATUS, ThreadTable.HAS_DELIVERY_RECEIPT,
      ThreadTable.HAS_READ_RECEIPT, ThreadTable.EXPIRES_IN, ThreadTable.ACTIVE
    )
  }

  @get:Rule
  val harness = SignalActivityRule(othersCount = 3, createGroup = true)

  private val now = System.currentTimeMillis()
  private val old = now - 100 * DAY
  private val friend by lazy { harness.others[0] }
  private val strangerAci = ACI.from(UUID.randomUUID())
  private val strangerKey = IdentityKeyPair.generate().publicKey.serialize().toByteString()

  @Before
  fun setUp() {
    AppDependencies.jobManager.shutdown()
    // The tests share a database.
    val db = SignalDatabase.rawDatabase
    db.execSQL("DELETE FROM message")
    db.execSQL("DELETE FROM thread")
    db.execSQL("DELETE FROM call")
    db.execSQL("DELETE FROM attachment")
    db.execSQL("DELETE FROM attachment_metadata")
    SignalDatabase.threads.clearCache()
  }

  // -- The database --

  private fun dump(): Map<String, Map<String, Any?>> {
    val db = SignalDatabase.rawDatabase
    val rows = mutableMapOf<String, Map<String, Any?>>()
    for (table in db.getAllTableDefinitions().map { it.name }.filter { !it.startsWith("message_fts") }) {
      db.query("SELECT rowid AS dump_id, * FROM $table").forEach { cursor ->
        rows["$table ${cursor.getLong(0)}"] = (1 until cursor.columnCount).associate { i ->
          cursor.getColumnName(i) to if (cursor.getType(i) == android.database.Cursor.FIELD_TYPE_BLOB) cursor.getBlob(i).toByteString() else cursor.getString(i)
        }
      }
    }
    return rows
  }

  private fun assertRowsStay(before: Map<String, Map<String, Any?>>) {
    val after = dump()
    val changes = before.mapNotNull { (key, row) ->
      val now = after[key] ?: return@mapNotNull "$key is gone"
      val columns = row.keys.filter {
        row[it] != now[it] && !(key.startsWith("thread ") && it in SUMMARY) &&
        // Signal notes that itself, a little later: the contact is in a group that was added.
        !(key.startsWith("recipient ") && it == "groups_in_common" && now[it] == "1")
      }
      if (columns.isEmpty()) null else "$key: ${columns.map { "$it: ${row[it]} -> ${now[it]}" }}"
    }
    assertThat(changes).isEmpty()
  }

  private fun incoming(from: RecipientId = friend, sent: Long, body: String, group: Boolean = false, expiresIn: Long = 0): Long =
    SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(
        type = MessageType.NORMAL,
        from = from,
        sentTimeMillis = sent,
        serverTimeMillis = sent,
        receivedTimeMillis = sent,
        groupId = if (group) harness.group!!.groupId else null,
        body = body,
        expiresIn = expiresIn
      )
    ).get().messageId

  private fun outgoing(sent: Long, body: String): Long {
    val recipient = Recipient.resolved(friend)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
    val id = SignalDatabase.messages.insertMessageOutbox(OutgoingMessage.text(recipient, body, 0, sent), threadId, false, null).messageId
    SignalDatabase.messages.markAsSent(id, true)
    // It is now for the app, but it was then.
    SignalDatabase.rawDatabase.execSQL("UPDATE message SET date_received = $sent WHERE _id = $id")
    return id
  }

  private fun react(messageId: Long, emoji: String) =
    SignalDatabase.reactions.addReaction(MessageId(messageId), ReactionRecord(emoji, friend, old, old))

  private fun attach(messageId: Long, data: ByteArray, localKey: ByteArray = ByteArray(64) { 7 }): AttachmentId {
    val attachment = localPointer(data, localKey).let {
      ArchivedAttachment(
        contentType = "image/jpeg", size = data.size.toLong(), cdn = 0, uploadTimestamp = 0, key = ByteArray(64) { 1 }, cdnKey = null, archiveCdn = null,
        plaintextHash = CryptoUtil.sha256(data), incrementalMac = null, incrementalMacChunkSize = null, width = 1, height = 1, caption = null, blurHash = null,
        voiceNote = false, borderless = false, stickerLocator = null, gif = false, quote = false, quoteTargetContentType = null, uuid = null, fileName = null,
        localBackupKey = localKey
      )
    }
    val id = SignalDatabase.attachments.insertAttachmentsForMessage(messageId, listOf(attachment), emptyList()).values.single()
    SignalDatabase.attachments.finalizeAttachmentAfterDownload(messageId, id, data.inputStream(), archiveRestore = true)
    return id
  }

  private fun bodies(recipientId: RecipientId): List<String?> {
    val threadId = SignalDatabase.threads.getThreadIdFor(recipientId)!!
    return SignalDatabase.rawDatabase.query("SELECT body FROM message WHERE thread_id = $threadId AND latest_revision_id IS NULL ORDER BY date_received").readToList { it.getString(0) }
  }

  private fun idOf(body: String): Long = SignalDatabase.rawDatabase.query("SELECT _id FROM message WHERE body = ?", arrayOf(body)).readToSingleLong(-1)

  private fun column(body: String, column: String): Long = SignalDatabase.rawDatabase.query("SELECT $column FROM message WHERE body = ?", arrayOf(body)).readToSingleLong(-1)

  private fun search(text: String): Long = SignalDatabase.rawDatabase.query("SELECT COUNT(*) FROM message_fts WHERE message_fts MATCH ?", arrayOf(text)).readToSingleLong()

  // -- The backup --

  private fun reader(frames: Iterator<Frame>): BackupImportReader = object : BackupImportReader, Iterator<Frame> by frames {
    override fun getHeader() = BackupInfo(version = 1, backupTimeMs = now, mediaRootBackupKey = ByteArray(32).toByteString())
    override fun getBytesRead() = 0L
    override fun getStreamLength() = 1L
    override fun close() = Unit
  }

  private fun merge(vararg items: ChatItem): HistoryMerge.Result = HistoryMerge.merge(reader((frames() + items.map { Frame(chatItem = it) }).iterator()), now)

  private fun frames(): List<Frame> {
    val recipient = Recipient.resolved(friend)
    return listOf(
      Frame(recipient = ArchiveRecipient(id = SELF, self = Self())),
      // Another name, key and state than here.
      Frame(
        recipient = ArchiveRecipient(
          id = FRIEND,
          contact = Contact(aci = recipient.requireAci().toByteString(), e164 = recipient.requireE164().removePrefix("+").toLong(), blocked = true, profileGivenName = "Old", identityKey = ByteArray(33) { 5 }.toByteString(), registered = Contact.Registered())
        )
      ),
      Frame(recipient = ArchiveRecipient(id = STRANGER, contact = Contact(aci = strangerAci.toByteString(), profileGivenName = "Stranger", identityKey = strangerKey, identityState = Contact.IdentityState.VERIFIED, registered = Contact.Registered()))),
      Frame(recipient = ArchiveRecipient(id = GROUP, group = Group(masterKey = harness.group!!.masterKey.serialize().toByteString(), whitelisted = false, blocked = true))),
      Frame(chat = Chat(id = FRIEND_CHAT, recipientId = FRIEND, archived = true, pinnedOrder = 1, expirationTimerMs = 5000, muteUntilMs = Long.MAX_VALUE, expireTimerVersion = 9)),
      Frame(chat = Chat(id = STRANGER_CHAT, recipientId = STRANGER, archived = true, pinnedOrder = 2, expirationTimerMs = 5000, markedUnread = true)),
      Frame(chat = Chat(id = GROUP_CHAT, recipientId = GROUP, muteUntilMs = Long.MAX_VALUE))
    )
  }

  private fun text(
    sent: Long,
    body: String,
    chat: Long = FRIEND_CHAT,
    from: Long = FRIEND,
    read: Boolean = true,
    reaction: String? = null,
    attachment: FilePointer? = null,
    quoted: Long? = null,
    expiresIn: Long? = null,
    expireStart: Long? = null,
    revisions: List<ChatItem> = emptyList()
  ) = ChatItem(
    chatId = chat,
    authorId = from,
    dateSent = sent,
    expiresInMs = expiresIn,
    expireStartDate = expireStart,
    revisions = revisions,
    incoming = if (from != SELF) ChatItem.IncomingMessageDetails(dateReceived = sent, dateServerSent = sent, read = read) else null,
    outgoing = if (from == SELF) ChatItem.OutgoingMessageDetails(dateReceived = sent, sendStatus = listOf(SendStatus(recipientId = FRIEND, timestamp = sent, read = SendStatus.Read()), SendStatus(recipientId = STRANGER, timestamp = sent, delivered = SendStatus.Delivered()))) else null,
    standardMessage = StandardMessage(
      text = Text(body = body),
      reactions = listOfNotNull(reaction?.let { Reaction(emoji = it, authorId = SELF, sentTimestamp = sent, sortOrder = sent) }),
      attachments = listOfNotNull(attachment?.let { MessageAttachment(pointer = it, wasDownloaded = true) }),
      quote = quoted?.let { Quote(targetSentTimestamp = it, authorId = FRIEND, text = Text(body = "quoted"), type = Quote.Type.NORMAL) }
    )
  )

  private fun localPointer(data: ByteArray, localKey: ByteArray) = FilePointer(
    contentType = "image/jpeg",
    locatorInfo = FilePointer.LocatorInfo(key = ByteArray(64) { 2 }.toByteString(), plaintextHash = CryptoUtil.sha256(data).toByteString(), size = data.size, localKey = localKey.toByteString())
  )

  private fun timer(sent: Long) = ChatItem(
    chatId = FRIEND_CHAT,
    authorId = FRIEND,
    dateSent = sent,
    directionless = ChatItem.DirectionlessMessageDetails(),
    updateMessage = ChatUpdateMessage(expirationTimerChange = ExpirationTimerChatUpdate(expiresInMs = 5000))
  )

  // -- The tests --

  @Test
  fun newMessagesGoBetweenTheExistingOnesWithTheirOwnParts() {
    val picture = "a picture of the backup".toByteArray()
    val first = incoming(sent = old + 1000, body = "first here")
    react(first, "A")
    attach(first, "a picture that was here".toByteArray())
    outgoing(old + 3000, "mine here")
    val before = dump()

    val result = merge(
      text(old + 500, "older", reaction = "1"),
      text(old + 1000, "first in the backup", reaction = "2", attachment = localPointer(picture, ByteArray(64) { 3 })),
      text(old + 2000, "between", reaction = "3", attachment = localPointer(picture, ByteArray(64) { 3 }), quoted = old + 1000),
      text(old + 3000, "mine in the backup", from = SELF),
      text(old + 4000, "mine new", from = SELF)
    )

    assertThat(listOf(result.added, result.existing, result.skipped)).containsExactly(3, 2, 0)
    assertRowsStay(before)
    assertThat(bodies(friend)).containsExactly("older", "first here", "between", "mine here", "mine new")
    assertThat(SignalDatabase.reactions.getReactions(MessageId(idOf("older"))).map { it.emoji }).containsExactly("1")
    assertThat(SignalDatabase.reactions.getReactions(MessageId(idOf("between"))).map { it.emoji }).containsExactly("3")
    assertThat(SignalDatabase.reactions.getReactions(MessageId(first)).map { it.emoji }).containsExactly("A")
    assertThat(SignalDatabase.attachments.getAttachmentsForMessage(idOf("between")).map { it.dataHash }).containsExactly(Base64.encodeWithPadding(CryptoUtil.sha256(picture)))
    assertThat(SignalDatabase.attachments.getAttachmentsForMessage(idOf("older"))).isEmpty()
    assertThat(SignalDatabase.groupReceipts.getGroupReceiptInfo(idOf("mine new")).size).isEqualTo(2)
    assertThat(search("between")).isEqualTo(1L)
  }

  @Test
  fun theSameBackupTwiceAddsNothing() {
    incoming(sent = old + 1000, body = "here")
    val backup = arrayOf(
      text(old + 1000, "here"),
      text(old + 2000, "new", reaction = "1", attachment = localPointer("x".toByteArray(), ByteArray(64))),
      text(old + 3000, "edited", revisions = listOf(text(old + 2900, "before the edit"))),
      timer(old + 4000),
      timer(old + 4000),
      text(old + 5000, "to the group", chat = GROUP_CHAT, from = STRANGER)
    )
    val first = merge(*backup)
    assertThat(listOf(first.added, first.existing, first.skipped)).containsExactly(5, 1, 0)
    val before = dump()

    val second = merge(*backup)

    assertThat(listOf(second.added, second.existing, second.skipped)).containsExactly(0, 6, 0)
    assertThat(dump()).isEqualTo(before)
  }

  @Test
  fun aMessageWithEditsIsTheSameByAnyOfItsVersions() {
    incoming(sent = old + 1000, body = "not edited here")
    incoming(sent = old + 2500, body = "already edited here")
    val before = dump()

    val result = merge(
      text(old + 1500, "edited in the backup", revisions = listOf(text(old + 1000, "not edited here"))),
      text(old + 2500, "edited twice", revisions = listOf(text(old + 2000, "one"), text(old + 2200, "two"))),
      text(old + 3500, "new and edited", reaction = "1", revisions = listOf(text(old + 3000, "new"), text(old + 3200, "new, second")))
    )

    assertThat(listOf(result.added, result.existing)).containsExactly(1, 2)
    assertRowsStay(before)
    assertThat(bodies(friend)).containsExactly("not edited here", "already edited here", "new and edited")
    val latest = idOf("new and edited")
    assertThat(column("new", MessageTable.LATEST_REVISION_ID)).isEqualTo(latest)
    assertThat(column("new and edited", MessageTable.ORIGINAL_MESSAGE_ID)).isEqualTo(idOf("new"))
    assertThat(column("new and edited", MessageTable.REVISION_NUMBER)).isEqualTo(2L)
    assertThat(SignalDatabase.reactions.getReactions(MessageId(latest)).size).isEqualTo(1)
  }

  @Test
  fun settingsOfChatsAndContactsStay() {
    incoming(sent = old + 1000, body = "here")
    incoming(sent = old + 1000, body = "in the group", group = true)
    val threadId = SignalDatabase.threads.getThreadIdFor(friend)!!
    SignalDatabase.recipients.setMuted(friend, now + DAY)
    SignalDatabase.recipients.setExpireMessages(friend, 60, 3)
    SignalDatabase.drafts.replaceDrafts(threadId, listOf(DraftTable.Draft(DraftTable.Draft.TEXT, "a draft")))
    val before = dump()

    val result = merge(
      text(old + 2000, "new"),
      text(old + 2000, "from a stranger", chat = STRANGER_CHAT, from = STRANGER),
      text(old + 2000, "new in the group", chat = GROUP_CHAT)
    )

    assertThat(result.added).isEqualTo(3)
    assertRowsStay(before)
    val stranger = Recipient.resolved(SignalDatabase.recipients.getByAci(strangerAci).get())
    assertThat(stranger.profileName.toString()).isEqualTo("Stranger")
    assertThat(stranger.expiresInSeconds).isEqualTo(0)
    val identity = SignalDatabase.rawDatabase.query("SELECT identity_key, verified FROM identities WHERE address = ?", arrayOf(strangerAci.toString())).readToList { it.getString(0) to it.getInt(1) }
    assertThat(identity).containsExactly(Base64.encodeWithPadding(strangerKey.toByteArray()) to IdentityTable.VerifiedStatus.DEFAULT.toInt())
    assertThat(SignalDatabase.threads.getPinnedThreadIds()).isEmpty()
    assertThat(bodies(harness.group!!.recipientId)).containsExactly("in the group", "new in the group")
  }

  @Test
  fun nothingIsForTheStorageService() {
    val ids = SignalDatabase.recipients.getContactStorageSyncIds().toSet()

    merge(text(old + 2000, "from a stranger", chat = STRANGER_CHAT, from = STRANGER))

    assertThat(SignalDatabase.recipients.getRecord(SignalDatabase.recipients.getByAci(strangerAci).get()).storageId).isNull()
    assertThat(SignalDatabase.recipients.getContactStorageSyncIds().toSet()).isEqualTo(ids)
  }

  @Test
  fun addedMessagesAreReadAndDisappearInTime() {
    incoming(sent = old + 1000, body = "unread here")
    val threadId = SignalDatabase.threads.getThreadIdFor(friend)!!
    val unread = SignalDatabase.messages.getUnreadCount(threadId)

    val result = merge(
      text(old + 2000, "not read in the backup", read = false),
      text(old + 3000, "expired", expiresIn = DAY, expireStart = old + 3000),
      text(old + 4000, "disappears later", expiresIn = 200 * DAY, expireStart = old + 4000),
      text(old + 5000, "not read, disappears", read = false, expiresIn = DAY)
    )

    assertThat(listOf(result.added, result.skipped)).containsExactly(3, 1)
    assertThat(SignalDatabase.messages.getUnreadCount(threadId)).isEqualTo(unread)
    assertThat(column("not read in the backup", MessageTable.READ)).isEqualTo(1L)
    assertThat(column("not read in the backup", MessageTable.NOTIFIED)).isEqualTo(1L)
    assertThat(idOf("expired")).isEqualTo(-1L)
    assertThat(column("disappears later", MessageTable.EXPIRE_STARTED)).isEqualTo(old + 4000)
    assertThat(column("not read, disappears", MessageTable.EXPIRE_STARTED)).isEqualTo(now)
  }

  @Test
  fun messagesThatArriveMeanwhileAreThereOnce() {
    incoming(sent = old + 1000, body = "here")
    val items = (1..2000).map { text(old + 10_000 + it, "old $it") }
    var arrival: Thread? = null
    val frames = (frames() + items.map { Frame(chatItem = it) }).asSequence().onEachIndexed { i, _ ->
      if (i == 1000) {
        arrival = thread {
          // One that is in the backup, but not imported yet, and one that is new.
          val duplicate = SignalDatabase.messages.insertMessageInbox(IncomingMessage(MessageType.NORMAL, friend, old + 10_000 + 1900, old, old, body = "old 1900"))
          check(!duplicate.isPresent)
          incoming(sent = now, body = "arrived")
        }
        Thread.sleep(500)
      }
    }

    val result = HistoryMerge.merge(reader(frames.iterator()), now)
    arrival!!.join()

    assertThat(result.added).isEqualTo(2000)
    val all = bodies(friend)
    assertThat(all.size).isEqualTo(2002)
    assertThat(all.count { it == "old 1900" }).isEqualTo(1)
    assertThat(all.last()).isEqualTo("arrived")
  }

  @Test
  fun aStopInTheMiddleLeavesEverythingAsItWas() {
    incoming(sent = old + 1000, body = "here")
    val before = dump()
    val items = (1..2000).map { text(old + 10_000 + it, "old $it", chat = STRANGER_CHAT, from = STRANGER) }.map { Frame(chatItem = it) }

    val broken = (frames() + items).asSequence().onEachIndexed { i, _ -> if (i == 1500) throw IOException("broken") }
    assertFailure { HistoryMerge.merge(reader(broken.iterator()), now) }.isInstanceOf(IOException::class)
    assertThat(dump()).isEqualTo(before)

    var asked = 0
    assertFailure { HistoryMerge.merge(reader((frames() + items).iterator()), now, isCanceled = { ++asked > 10 }) }.isInstanceOf(HistoryMerge.CanceledException::class)
    assertThat(dump()).isEqualTo(before)

    // No id of the import is left in memory.
    assertThat(HistoryMerge.merge(reader((frames() + items).iterator()), now).added).isEqualTo(2000)
    assertRowsStay(before)
  }

  @Test
  fun aFileThatIsHereAlreadyIsUsed() {
    val data = "the same picture".toByteArray()
    val here = attach(incoming(sent = old + 1000, body = "here"), data, localKey = ByteArray(64) { 7 })
    val before = dump()

    val result = merge(
      text(old + 2000, "same file", attachment = localPointer(data, ByteArray(64) { 9 })),
      text(old + 3000, "other file", attachment = localPointer("other".toByteArray(), ByteArray(64) { 8 }))
    )

    assertRowsStay(before)
    val same = SignalDatabase.attachments.getAttachmentsForMessage(idOf("same file")).single()
    assertThat(same.transferState).isEqualTo(AttachmentTable.TRANSFER_PROGRESS_DONE)
    assertThat(SignalDatabase.attachments.getAttachmentStream(same.attachmentId, 0).readFully().decodeToString()).isEqualTo("the same picture")
    assertThat(same.attachmentId).isNotEqualTo(here)
    val other = SignalDatabase.attachments.getAttachmentsForMessage(idOf("other file")).single()
    assertThat(other.transferState).isEqualTo(AttachmentTable.TRANSFER_NEEDS_RESTORE)
    // The file of the backup has this key, although the database keeps another one.
    assertThat(result.localKeys[Base64.encodeWithPadding(CryptoUtil.sha256(data))]!!.toByteString()).isEqualTo(ByteArray(64) { 9 }.toByteString())
  }

  @Test
  fun aCallThatIsKnownStays() {
    fun call(id: Long, sent: Long) = ChatItem(
      chatId = FRIEND_CHAT, authorId = FRIEND, dateSent = sent, directionless = ChatItem.DirectionlessMessageDetails(),
      updateMessage = ChatUpdateMessage(individualCall = IndividualCall(callId = id, type = IndividualCall.Type.AUDIO_CALL, direction = IndividualCall.Direction.INCOMING, state = IndividualCall.State.MISSED, startedCallTimestamp = sent, read = false))
    )
    merge(call(1, old + 1000))
    val before = dump()

    val result = merge(call(1, old + 1500), call(2, old + 2000))

    assertThat(listOf(result.added, result.existing)).containsExactly(1, 1)
    assertRowsStay(before)
    val rows = SignalDatabase.rawDatabase.query("SELECT call_id, read, message_id FROM call ORDER BY call_id").readToList { Triple(it.getLong(0), it.getLong(1), it.getLong(2) > 0) }
    assertThat(rows).containsExactly(Triple(1L, 1L, true), Triple(2L, 1L, true))
  }

  /** Signal Desktop names the owner of the account, also if the contact has set the timer. */
  @Test
  fun aTimerIsKnownWhoeverSetIt() {
    fun timer(sent: Long, expiresIn: Long) = ChatItem(
      chatId = FRIEND_CHAT, authorId = SELF, dateSent = sent, directionless = ChatItem.DirectionlessMessageDetails(),
      updateMessage = ChatUpdateMessage(expirationTimerChange = ExpirationTimerChatUpdate(expiresInMs = expiresIn))
    )
    SignalDatabase.messages.insertMessageInbox(IncomingMessage(MessageType.EXPIRATION_UPDATE, friend, old, old, old, expiresIn = 5000)).get()
    val before = dump()

    val backup = arrayOf(timer(old, 5000), timer(old + 1, 5000), timer(old + 2, 0))
    val first = merge(*backup)
    val second = merge(*backup)

    assertThat(listOf(first.added, first.existing)).containsExactly(2, 1)
    assertThat(listOf(second.added, second.existing)).containsExactly(0, 3)
    assertRowsStay(before)
  }

  /** The database allows only one row of an author for a millisecond, so the message goes a little earlier. */
  @Test
  fun aNoticeAtTheSameTimeIsNotTheMessage() {
    SignalDatabase.messages.insertMessageInbox(IncomingMessage(MessageType.EXPIRATION_UPDATE, friend, old, old, old, expiresIn = 5000)).get()
    incoming(sent = old + 1000, body = "here")
    val before = dump()

    val timer = ChatItem(
      chatId = FRIEND_CHAT, authorId = FRIEND, dateSent = old + 1000, directionless = ChatItem.DirectionlessMessageDetails(),
      updateMessage = ChatUpdateMessage(expirationTimerChange = ExpirationTimerChatUpdate(expiresInMs = 7000))
    )
    val backup = arrayOf(text(old, "at the time of the notice"), text(old + 1000, "here"), timer)
    val first = merge(*backup)
    val second = merge(*backup)

    assertThat(listOf(first.added, first.existing, first.skipped)).containsExactly(2, 1, 0)
    assertRowsStay(before)
    assertThat(bodies(friend)).contains("at the time of the notice")
    assertThat(listOf(second.added, second.existing, second.skipped)).containsExactly(0, 3, 0)
  }

  /** The app has written this down itself, as it does when somebody changes the group. */
  private fun renamedHere(name: String, sent: Long) {
    val aci = Recipient.resolved(friend).requireAci().toByteString()
    val context = DecryptedGroupV2Context(
      context = GroupContextV2(masterKey = harness.group!!.masterKey.serialize().toByteString(), revision = 3),
      change = DecryptedGroupChange(editorServiceIdBytes = aci, revision = 3, newTitle = DecryptedString(name)),
      groupState = DecryptedGroup(title = name, revision = 3),
      previousGroupState = DecryptedGroup(title = "before", revision = 2)
    )
    SignalDatabase.messages.insertMessageInbox(IncomingMessage.groupUpdate(friend, sent, harness.group!!.groupId, GV2UpdateDescription(gv2ChangeDescription = context), false, null)).get()
  }

  private fun renamed(name: String, sent: Long, by: ByteString? = Recipient.resolved(friend).requireAci().toByteString()) = ChatItem(
    chatId = GROUP_CHAT, authorId = FRIEND, dateSent = sent, directionless = ChatItem.DirectionlessMessageDetails(),
    updateMessage = ChatUpdateMessage(groupChange = GroupChangeChatUpdate(listOf(GroupChangeChatUpdate.Update(groupNameUpdate = GroupNameUpdate(by, name)))))
  )

  private fun simple(type: SimpleChatUpdate.Type, sent: Long) = ChatItem(
    chatId = FRIEND_CHAT, authorId = FRIEND, dateSent = sent, directionless = ChatItem.DirectionlessMessageDetails(), updateMessage = ChatUpdateMessage(simpleUpdate = SimpleChatUpdate(type))
  )

  /** Another device has its own time for them. */
  @Test
  fun anEventIsKnownByWhatItSays() {
    renamedHere("holidays", old + 20 * DAY)
    renamedHere("work", old + 21 * DAY)
    merge(simple(SimpleChatUpdate.Type.IDENTITY_UPDATE, old + 20 * DAY))
    val before = dump()
    val backup = arrayOf(
      renamed("holidays", old), // the group had this name before, too
      renamed("holidays", old + 20 * DAY - 2),
      renamed("work", old + 21 * DAY + 59 * MINUTE, by = null), // the other device learned of it later, and does not know who it was
      renamed("work", old + 21 * DAY + 1, by = strangerAci.toByteString()), // somebody else
      renamed("another name", old + 21 * DAY), // at the same time as one that is here
      simple(SimpleChatUpdate.Type.IDENTITY_UPDATE, old + 20 * DAY + 5 * MINUTE),
      simple(SimpleChatUpdate.Type.IDENTITY_UPDATE, old + 20 * DAY + 61 * MINUTE), // too late to be sure
      simple(SimpleChatUpdate.Type.END_SESSION, old + 20 * DAY)
    )

    val first = merge(*backup)

    assertThat(listOf(first.added, first.existing, first.skipped)).containsExactly(5, 3, 0)
    assertRowsStay(before)
    val after = dump()
    val second = merge(*backup)
    assertThat(listOf(second.added, second.existing, second.skipped)).containsExactly(0, 8, 0)
    assertThat(dump()).isEqualTo(after)
  }

  /** One of them is here, and both are in the backup. */
  @Test
  fun whatHappenedTwiceStaysTwice() {
    fun joined(sent: Long) = ChatItem(
      chatId = GROUP_CHAT, authorId = STRANGER, dateSent = sent, directionless = ChatItem.DirectionlessMessageDetails(),
      updateMessage = ChatUpdateMessage(groupChange = GroupChangeChatUpdate(listOf(GroupChangeChatUpdate.Update(groupMemberJoinedUpdate = GroupMemberJoinedUpdate(strangerAci.toByteString())))))
    )
    fun times() = SignalDatabase.rawDatabase.query("SELECT date_sent FROM message ORDER BY date_sent").readToList { it.getLong(0) }
    merge(joined(old + 30 * MINUTE))

    // The first one of the backup is near enough, but the second one is nearer.
    val backup = arrayOf(joined(old), joined(old + 30 * MINUTE + 2))
    val first = merge(*backup)
    assertThat(listOf(first.added, first.existing, first.skipped)).containsExactly(1, 1, 0)
    assertThat(times()).containsExactly(old, old + 30 * MINUTE)

    val second = merge(*backup)
    assertThat(listOf(second.added, second.existing, second.skipped)).containsExactly(0, 2, 0)
    assertThat(times()).containsExactly(old, old + 30 * MINUTE)
  }

  /** The examples of all kinds of content that the import of a whole backup is tested with. */
  @Test
  fun everyKindOfContentIsAddedOnce() {
    val assets = InstrumentationRegistry.getInstrumentation().context.resources.assets
    val failures = mutableListOf<String>()
    var messages = 0
    val files = assets.list(ArchiveImportExportTests.TESTS_FOLDER)!!
    for (file in files) {
      val bytes = assets.open("${ArchiveImportExportTests.TESTS_FOLDER}/$file").readFully(true)
      fun add() = PlainTextBackupReader(bytes.inputStream(), bytes.size.toLong()).use { HistoryMerge.merge(it) }
      try {
        SignalDatabase.rawDatabase.execSQL("DELETE FROM message")
        incoming(sent = old + 1000, body = "here")
        val start = dump()
        val first = add()
        assertRowsStay(start)
        messages += first.added
        val before = dump()
        val second = add()
        check(second.added == 0 && second.existing == first.added + first.existing) { "added ${first.added}, then ${second.added}; existing ${first.existing}, then ${second.existing}" }
        check(dump() == before) { "the second time changed something" }
      } catch (e: Throwable) {
        failures += "$file: ${e.javaClass.simpleName} ${e.message?.take(300)}"
      }
    }
    Log.i(TAG, "${files.size} files, $messages messages added, ${failures.size} failures")
    failures.forEach { Log.w(TAG, it) }
    assertThat(failures).isEmpty()
    assertThat(messages).isGreaterThan(0)
  }

  @Test
  fun aLargeBackupIntoALargeAccount() {
    val half = (1..20_000 step 2).map { text(old + it * 1000L, "message $it with some words to search for", reaction = "1") }
    merge(*half.toTypedArray())
    val before = dump()
    val all = (1..20_000).map { text(old + it * 1000L, "message $it with some words to search for", reaction = "1", attachment = if (it % 10 == 0) localPointer("file $it".toByteArray(), ByteArray(64)) else null) }

    val start = System.currentTimeMillis()
    val result = merge(*all.toTypedArray())
    Log.i(TAG, "20000 messages, half of them new: ${System.currentTimeMillis() - start} ms")

    assertThat(listOf(result.added, result.existing, result.skipped)).containsExactly(10_000, 10_000, 0)
    assertRowsStay(before)
  }
}
