/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.signal.core.util.Stopwatch
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.BackupRepository
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.jobs.UnableToStartException
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.service.GenericForegroundService
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.signal.core.util.Result as SignalResult

/**
 * Local backups for a plugin, made and read by Signal's own backup code. What happens to a backup is the
 * plugin's business.
 *
 *   signal/exportLocalBackup { directory } -> { snapshot_directory, backup_key }
 *     `directory` is an empty directory in the state directory of the plugin. The user confirms every
 *     export, because the answer has the key of the backup.
 *   signal/importLocalBackup { directory } -> { staged: true }
 *     `directory` is a `snapshot_directory`. The user chooses one of the accounts that are linked, but
 *     were not opened yet, and Signal imports the backup when the user opens that account.
 *
 * @param takeClick true if the user has clicked something in the plugin, not longer ago than this
 */
internal class PluginBackups(private val context: Context, private val takeClick: (pluginId: String, maxAge: Duration) -> Boolean) {

  companion object {
    private val TAG = Log.tag(PluginBackups::class)
    private val TEMPORARY_NAME = Regex("([0-9a-f]{64}|metadata|main|files)(\\.bin)?")

    private fun exportDir(context: Context) = File(context.cacheDir, "plugin_backup")

    /** Called at the start of the process: nothing of an interrupted operation stays. */
    @JvmStatic
    fun cleanUp(context: Context) {
      if (exportDir(context).exists()) {
        Log.w(TAG, "Deleting an unfinished backup")
        BackupRepository.deleteLocalDatabaseSnapshots()
        AccountContextManager.deleteTree(exportDir(context))
      }
      StagedBackup.cleanUp(context)
    }
  }

  private val isBusy = AtomicBoolean()

  suspend fun export(plugin: CallingPlugin, params: JsonObject): JsonElement = withDirectory(params) { directory ->
    check(SignalStore.account.isRegistered) { "no account is linked here" }
    check(!PendingLinkedProfile.isWaitingForImport()) { "Signal is not ready yet with this account" }
    // The key would be made up otherwise: only the phone has it.
    check(!SignalStore.account.isLinkedDevice || SignalStore.account.restoredAccountEntropyPoolFromPrimary) { "this account has no backup key yet" }
    PluginQuestion.ask(context, PluginQuestion.ConfirmExport(plugin.name), takeClick(plugin.id, 10.seconds)) ?: throw IllegalStateException("you did not allow the backup")

    val dir = exportDir(context)
    try {
      inForeground {
        val snapshot = write(dir)
        PluginCopy.withoutPaths { handOver(File(dir, ArchiveFileSystem.MAIN_DIRECTORY_NAME), directory, plugin) }
        buildJsonObject {
          put("snapshot_directory", "$directory/$snapshot")
          put("backup_key", SignalStore.account.accountEntropyPool.value)
        }
      }
    } finally {
      AccountContextManager.deleteTree(dir)
    }
  }

  suspend fun import(plugin: CallingPlugin, params: JsonObject): JsonElement = withDirectory(params) { directory ->
    val waiting = PendingLinkedProfile.list(context).associate { AccountContextManager.aciHash(it.aci) to it.e164 }
    check(waiting.isNotEmpty()) { "No account is waiting for a backup. Link the account again, and import the backup before you open it." }
    // Longer: after the click the plugin first checks the whole backup.
    val profileId = PluginQuestion.ask(context, PluginQuestion.ChooseAccount(waiting), takeClick(plugin.id, 10.minutes))
      ?: throw IllegalStateException("You did not choose an account. Nothing was imported.")

    inForeground {
      PluginCopy.withoutPaths { StagedBackup.stage(context, profileId, directory, plugin) }
    }
    buildJsonObject { put("staged", true) }
  }

  private suspend fun <T> withDirectory(params: JsonObject, work: suspend (String) -> T): T {
    val directory = (params["directory"] as? JsonPrimitive)?.contentOrNull?.trimEnd('/').orEmpty()
    require(directory.startsWith("/")) { "directory: not an absolute path" }
    check(isBusy.compareAndSet(false, true)) { "another backup is in progress" }
    try {
      return work(directory)
    } finally {
      isBusy.set(false)
    }
  }

  /** @return the name of the snapshot */
  private suspend fun write(dir: File): String {
    val coroutine = currentCoroutineContext()
    val media = SignalDatabase.attachments.getLocalArchivableAttachments().sumOf { it.size }
    // The copy of the database for the export, and the messages in the backup.
    PluginCopy.requireSpace(context, media + 2 * context.getDatabasePath(SignalDatabase.DATABASE_NAME).length())

    AccountContextManager.deleteTree(dir)
    check(dir.mkdirs()) { "the backup could not be created" }
    val archive = ArchiveFileSystem.fromFile(context, dir)
    val snapshot = archive.createSnapshot() ?: throw IllegalStateException("the backup could not be created")
    SignalDatabase.attachmentMetadata.insertNewKeysForExistingAttachments()
    val result = try {
      LocalArchiver.export(snapshot, archive.filesFileSystem, Stopwatch("plugin-backup"), cancellationSignal = { !coroutine.isActive })
    } catch (e: Exception) {
      Log.w(TAG, "The export failed", e)
      null
    }
    coroutine.ensureActive()
    check(result is SignalResult.Success && snapshot.finalize()) { "the backup could not be created" }
    return archive.listSnapshots().single().name
  }

  /** Copies the backup to the plugin. Each file goes as soon as it is copied, so that all of it takes the space only once. */
  private suspend fun handOver(backups: File, directory: String, plugin: CallingPlugin) {
    for (file in backups.walkTopDown().filter { it.isFile }) {
      check(TEMPORARY_NAME.matches(file.name)) { "the backup could not be created" }
      // Some versions of Android add this to files without a type.
      val path = file.relativeTo(backups).path.removeSuffix(".bin")
      file.inputStream().use { input ->
        plugin.files.create("$directory/$path").use { PluginCopy.copy(context, input, it, file.length()) }
      }
      file.delete()
    }
  }

  /** So that the system does not stop the app when the user goes elsewhere meanwhile. */
  private suspend fun <T> inForeground(work: suspend () -> T): T {
    val notification = try {
      GenericForegroundService.startForegroundTask(
        context,
        context.getString(R.string.PluginBackup__in_progress),
        NotificationChannels.getInstance().BACKUPS,
        R.drawable.ic_signal_backup
      ).also { it.setIndeterminateProgress() }
    } catch (e: UnableToStartException) {
      Log.w(TAG, "No foreground service, continuing without", e)
      null
    }
    try {
      return work()
    } finally {
      notification?.close()
    }
  }
}
