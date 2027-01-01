/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.signal.archive.local.ArchivedFilesReader
import org.signal.archive.local.proto.Metadata
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.backup.MessageBackupKey
import org.signal.core.util.PendingIntentFlags
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.HistoryMerge
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.backup.v2.local.SnapshotFileSystem
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.jobs.RestoreLocalAttachmentJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.NotificationIds
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import kotlin.time.Duration.Companion.hours

/**
 * A backup for one of the profiles of this device. The database of a profile can only be written while the
 * profile is open, so a copy waits in the directory of the profile:
 *
 *   backup_import/SignalBackups/signal-backup/{metadata,main,files}
 *   backup_import/SignalBackups/files/xx/...
 *   backup_import/state   ← written last: without it the copy is not complete
 *
 * The first opening of a profile imports it into the empty database, see [PendingLinkedProfile] and
 * RestoreLocalBackupActivity. A profile that was opened before gets the messages added to its own, see [merge]: at
 * once if it is open, else at its next opening. The copy goes when the media is restored too, or when the profile was
 * not opened within an hour.
 */
object StagedBackup {

  private val TAG = Log.tag(StagedBackup::class)

  private val MAX_AGE = 1.hours.inWholeMilliseconds
  private const val MAX_ATTEMPTS = 3
  private const val MAX_METADATA_SIZE = 64L * 1024
  private val MEDIA_NAME = Regex("[0-9a-f]{64}")

  private class State(val stagedAt: Long, val attempts: Int = 0, val isImported: Boolean = false)

  private fun dir(context: Context, profileId: String) = File(AccountContextManager.accountDir(context, profileId), "backup_import")

  /**
   * Copies a backup from the plugin for the profile [profileId]. An earlier copy is replaced.
   *
   * @param directory the snapshot in the state directory of the plugin; its media is in `files` next to it
   * @param owner the ACI of the account that the backup belongs to, if the plugin knows it
   * @param onCopied gets the number of bytes copied so far
   * @throws IllegalStateException with a message for the user
   */
  suspend fun stage(context: Context, profileId: String, directory: String, plugin: CallingPlugin, owner: String? = null, onCopied: (Long) -> Unit = {}) {
    val isWaiting = PendingLinkedProfile.isWaiting(context, profileId)
    val (key, aci) = when {
      isWaiting -> PendingLinkedProfile.backupKey(context, profileId)
      profileId == AccountContextManager.mountedId -> SignalStore.backup.messageBackupKey to SignalStore.account.requireAci()
      // Its key is in its own database. It is checked when the account is opened.
      else -> null to ACI.parseOrThrow(checkNotNull(AccountContextManager.getCredentials(context, profileId)) { "this account is not on this device any more" }.aci)
    }
    check(read(context, profileId)?.isImported != true) { "The files of the previous backup are still being restored in this account. Try again later." }
    val dir = dir(context, profileId)
    val backups = File(dir, ArchiveFileSystem.MAIN_DIRECTORY_NAME)
    val snapshot = File(backups, ArchiveFileSystem.BACKUP_DIRECTORY_PREFIX)
    val media = File(backups, "files")
    discard(context, profileId)

    var copied = 0L
    suspend fun copy(from: String, to: File, isDurable: Boolean, maxSize: Long = Long.MAX_VALUE) = plugin.files.read(from).use { source ->
      check(source.size <= maxSize) { "this is not a backup" }
      FileOutputStream(to).use {
        PluginCopy.copy(context, source.stream(), it, source.size) { part ->
          copied += part
          onCopied(copied)
        }
        if (isDurable) it.fd.sync()
      }
    }

    try {
      snapshot.mkdirs()
      copy("$directory/${SnapshotFileSystem.METADATA_NAME}", File(snapshot, SnapshotFileSystem.METADATA_NAME), isDurable = true, maxSize = MAX_METADATA_SIZE)
      requireSameAccount(File(snapshot, SnapshotFileSystem.METADATA_NAME), key, aci, owner, isWaiting)
      copy("$directory/${SnapshotFileSystem.MAIN_NAME}", File(snapshot, SnapshotFileSystem.MAIN_NAME), isDurable = true)
      val list = File(snapshot, SnapshotFileSystem.FILES_NAME)
      copy("$directory/${SnapshotFileSystem.FILES_NAME}", list, isDurable = true)

      val names = ArchivedFilesReader(list.inputStream()).use { reader -> reader.asSequence().mapNotNull { it.mediaName }.toSet() }
      check(names.all { MEDIA_NAME.matches(it) }) { "this is not a backup" }
      val source = directory.substringBeforeLast('/')
      var missing = 0
      for (name in names) {
        val target = File(media, "${name.take(2)}/$name").apply { parentFile!!.mkdirs() }
        try {
          // The content is checked when it is restored.
          copy("$source/files/${name.take(2)}/$name", target, isDurable = false)
        } catch (_: FileNotFoundException) {
          missing++ // A backup can be made without a file that could not be read.
        }
      }
      // The plugin deletes its files when it starts again, and then all others were missing.
      plugin.files.read("$directory/${SnapshotFileSystem.METADATA_NAME}").close()

      synchronized(AccountContextManager.lock) {
        check(PendingLinkedProfile.isWaiting(context, profileId) == isWaiting && AccountContextManager.accountDir(context, profileId).exists()) { "this account was opened or deleted meanwhile. Try again" }
        write(context, profileId, State(stagedAt = System.currentTimeMillis()))
      }
      Log.i(TAG, "A backup is ready for $profileId: ${names.size - missing} media files, $missing missing")
    } catch (e: Throwable) {
      discard(context, profileId)
      throw e
    }
    deleteUnusedLater(context)
  }

  /** The metadata decides. It does not say why it does not fit; for that there is [owner]. */
  private fun requireSameAccount(file: File, key: MessageBackupKey?, aci: ACI, owner: String?, isWaiting: Boolean) {
    val metadata = try {
      Metadata.ADAPTER.decode(file.readBytes())
    } catch (_: Exception) {
      throw IllegalStateException("this is not a backup")
    }
    check(LocalArchiver.isSupported(metadata)) { "This backup was made by a newer version of Signal. Update Signal first." }
    val isOther = owner != null && !owner.equals(aci.toString(), ignoreCase = true)
    check(!isOther && (key == null || LocalArchiver.belongsTo(metadata, key, aci))) {
      val reason = when {
        isOther -> "It belongs to another account."
        owner != null -> "The recovery key of this account was changed after the backup was made, so the backup cannot be opened with the new one."
        else -> "It belongs to another account, or the recovery key of this account was changed after the backup was made."
      }
      val rest = if (isWaiting) "This device is linked without the old messages." else "Nothing was changed."
      "The backup was not imported. $reason $rest"
    }
  }

  /** True if the profile that is opened for the first time now has a backup to import. */
  fun isReady(context: Context, profileId: String): Boolean = read(context, profileId)?.let { !it.isImported && !isTooOld(it) } == true

  /**
   * For the profile that is open. Each call is one attempt; the import may have crashed the app.
   *
   * @return the directory with the backup, or null if there is none or it has failed too often
   */
  fun nextAttempt(context: Context): File? {
    val profileId = AccountContextManager.mountedId ?: return null
    val state = read(context, profileId)?.takeIf { !it.isImported && it.attempts < MAX_ATTEMPTS } ?: return null
    write(context, profileId, State(state.stagedAt, state.attempts + 1))
    return dir(context, profileId)
  }

  /** The messages are in the database. The copy stays until the media is there too. */
  fun onMessagesImported(context: Context) {
    val profileId = AccountContextManager.mountedId ?: return
    val state = read(context, profileId) ?: return
    write(context, profileId, State(state.stagedAt, state.attempts, isImported = true))
    deleteIfRestored(context) // The jobs that restore the media can be done before this was written.
  }

  /**
   * Adds the messages of the copy to the open account, which has its own already.
   *
   * @throws IllegalStateException with a message for the user. Nothing was changed then, and the copy is gone.
   */
  fun merge(context: Context, isCanceled: () -> Boolean = { false }, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }): HistoryMerge.Result {
    val profileId = checkNotNull(AccountContextManager.mountedId)
    try {
      val archive = nextAttempt(context)?.let { ArchiveFileSystem.fromFile(context, it) }
      val snapshot = archive?.listSnapshots()?.firstOrNull() ?: throw IOException("There is no backup")
      val result = LocalArchiver.merge(SnapshotFileSystem(context, snapshot.file), isCanceled, onProgress)
      RestoreLocalAttachmentJob.enqueueAfterHistoryMerge(archive.filesFileSystem.allFiles(), result)
      onMessagesImported(context)
      return result
    } catch (e: Exception) {
      Log.w(TAG, "The backup was not added", e)
      discard(context, profileId)
      if (e is HistoryMerge.CanceledException) throw CancellationException("canceled")
      throw IllegalStateException("The backup could not be added. Nothing was changed.")
    }
  }

  /**
   * Called at every start: the account was not open when the user chose the backup for it, or the app was closed while
   * the messages were added.
   */
  @JvmStatic
  fun mergeAtOpening(context: Context) {
    val profileId = AccountContextManager.mountedId ?: return
    val state = read(context, profileId)?.takeUnless { it.isImported } ?: return
    if (!SignalStore.account.isRegistered || PendingLinkedProfile.isWaiting(context, profileId) || PendingLinkedProfile.isWaitingForImport()) return
    if (isTooOld(state)) {
      discard(context, profileId)
      return
    }
    val text = try {
      val result = merge(context)
      context.resources.getQuantityString(R.plurals.PluginBackup__added, result.added, result.added)
    } catch (_: IllegalStateException) {
      context.getString(R.string.PluginBackup__not_added)
    }
    val notification = NotificationCompat.Builder(context, NotificationChannels.getInstance().BACKUPS)
      .setSmallIcon(R.drawable.ic_signal_backup)
      .setContentTitle(text)
      .setAutoCancel(true)
      .setContentIntent(PendingIntent.getActivity(context, 0, MainActivity.clearTop(context), PendingIntentFlags.mutable()))
      .build()
    NotificationManagerCompat.from(context).notify(NotificationIds.PLUGIN_BACKUP_ADDED, notification)
  }

  /** Called when media was restored, and at every start. */
  @JvmStatic
  fun deleteIfRestored(context: Context) {
    val profileId = AccountContextManager.mountedId ?: return
    if (read(context, profileId)?.isImported != true) return
    if (SignalDatabase.attachments.getRemainingRestorableAttachmentSize() > 0) return
    Log.i(TAG, "The backup of $profileId is restored, deleting the copy")
    discard(context, profileId)
  }

  fun discard(context: Context, profileId: String) {
    val dir = dir(context, profileId)
    // First, so that a part of it is never taken for a backup.
    File(dir, "state").delete()
    if (dir.exists() && !AccountContextManager.deleteTree(dir)) Log.w(TAG, "Some files of a backup are still there")
  }

  /** Called at the start of the process, before anything can be staged: removes what was not finished, and [deleteUnused]. */
  fun cleanUp(context: Context) {
    for (profileId in profilesWithBackup(context)) {
      if (read(context, profileId) == null) {
        Log.w(TAG, "Deleting an incomplete copy of a backup")
        discard(context, profileId)
      }
    }
    deleteUnused(context)
    deleteUnusedLater(context)
  }

  /** Nobody expects a copy of all messages in the app for longer than that. */
  @JvmStatic
  fun deleteUnused(context: Context) = synchronized(AccountContextManager.lock) {
    for (profileId in profilesWithBackup(context)) {
      if (profileId != AccountContextManager.mountedId && read(context, profileId)?.let { !it.isImported && isTooOld(it) } == true) {
        Log.i(TAG, "The backup for $profileId was not used within an hour, deleting it")
        discard(context, profileId)
      }
    }
  }

  private fun deleteUnusedLater(context: Context) {
    if (profilesWithBackup(context).isEmpty()) return
    CoroutineScope(Dispatchers.IO).launch {
      delay(MAX_AGE + 1000)
      deleteUnused(context)
    }
  }

  private fun profilesWithBackup(context: Context): List<String> = File(context.filesDir, "accounts").listFiles()?.filter { File(it, "backup_import").exists() }?.map { it.name } ?: emptyList()

  private fun isTooOld(state: State): Boolean = System.currentTimeMillis() - state.stagedAt !in 0..MAX_AGE

  private fun read(context: Context, profileId: String): State? = try {
    val json = JSONObject(File(dir(context, profileId), "state").readText())
    State(json.getLong("staged_at"), json.getInt("attempts"), json.getBoolean("imported"))
  } catch (_: Exception) {
    null
  }

  private fun write(context: Context, profileId: String, state: State) {
    val json = JSONObject().put("staged_at", state.stagedAt).put("attempts", state.attempts).put("imported", state.isImported)
    AccountContextManager.writeDurably(File(dir(context, profileId), "state"), json.toString().toByteArray())
  }
}
