/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.signal.core.util.Stopwatch
import org.signal.core.util.UnableToStartException
import org.signal.core.util.logging.Log
import org.signal.spp.protocol.SignalMethods
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.LocalExportProgress
import org.thoughtcrime.securesms.backup.v2.BackupRepository
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.protos.LocalBackupCreationProgress
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.service.GenericForegroundService
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.signal.core.util.Result as SignalResult

/**
 * Local backups for a plugin, made and read by Signal's own backup code. What happens to a backup is the
 * plugin's business.
 *
 *   signal/exportLocalBackup { directory } -> { snapshot_directory, backup_key, account: { aci, identity_key } }
 *     `directory` is an empty directory in the state directory of the plugin. The user confirms every
 *     export, because the answer has the key of the backup.
 *   signal/signBackupStatement { statement } -> { signature }
 *     Signs one statement about the last export with the identity key of the account, see [PluginExport].
 *   signal/importLocalBackup { directory, account?: { aci } }
 *       -> { imported: true, added, existing, skipped }, or { staged: true }
 *     `directory` is a `snapshot_directory`. The user chooses one of the accounts of this device, and confirms
 *     every import. The open account gets the messages at once, see [HistoryMerge]; another one gets them when
 *     the user opens it, see [StagedBackup]. `account` is the owner of the backup as far as the plugin knows it.
 *
 * @param takeClick true if the user has clicked something in the plugin, not longer ago than this
 * @param notifyProgress sends `plugin/onHostProgress` to the plugin
 */
internal class PluginBackups(
  private val context: Context,
  private val notifyProgress: (pluginId: String, params: JsonObject) -> Unit = { _, _ -> },
  private val takeClick: (pluginId: String, maxAge: Duration) -> Boolean
) {

  companion object {
    private val TAG = Log.tag(PluginBackups::class)
    private val NO_MEDIA_NAME = Regex("\\.nomedia(\\.bin)?")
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

  /** Until it is signed, or until the next export. Not kept when the app is closed. */
  @VisibleForTesting
  val lastExport = AtomicReference<PluginExport?>()

  suspend fun export(plugin: CallingPlugin, params: JsonObject): JsonElement = withDirectory(params) { directory ->
    lastExport.set(null)
    check(SignalStore.account.isRegistered) { "no account is linked here" }
    check(!PendingLinkedProfile.isWaitingForImport()) { "Signal is not ready yet with this account" }
    // The key would be made up otherwise: only the phone has it.
    check(!SignalStore.account.isLinkedDevice || SignalStore.account.restoredAccountEntropyPoolFromPrimary) { "this account has no backup key yet" }
    val progress = progress(plugin, SignalMethods.EXPORT_LOCAL_BACKUP)
    ask(PluginQuestion.ConfirmExport(plugin.name), plugin, 10.seconds, progress) ?: throw IllegalStateException("you did not allow the backup")

    val dir = exportDir(context)
    try {
      inForeground {
        val snapshot = write(dir, progress)
        val contents = PluginCopy.withoutPaths { handOver(File(dir, ArchiveFileSystem.MAIN_DIRECTORY_NAME), directory, plugin, progress) }
        val account = currentAccount()
        lastExport.set(PluginExport(plugin.id, account, snapshot, contents.sha256()))
        buildJsonObject {
          put("snapshot_directory", "$directory/$snapshot")
          put("backup_key", SignalStore.account.accountEntropyPool.value)
          put("account", account)
        }
      }
    } finally {
      AccountContextManager.deleteTree(dir)
    }
  }

  /** The user has agreed to this together with the export. A statement that is refused does not use up the signature. */
  fun sign(plugin: CallingPlugin, params: JsonObject): JsonElement {
    val statement = (params["statement"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    requireNotNull(statement) { "statement: not a text" }
    val export = lastExport.get()?.takeIf { it.pluginId == plugin.id }
    check(export != null && SignalStore.account.isRegistered) { "there is no new backup to sign" }
    val signature = export.sign(statement, currentAccount(), SignalStore.account.aciIdentityKey)
    check(lastExport.compareAndSet(export, null)) { "there is no new backup to sign" }
    Log.i(TAG, "Signed the statement of ${plugin.id} about its backup")
    return buildJsonObject { put("signature", signature) }
  }

  private fun currentAccount(): JsonObject = PluginExport.account(SignalStore.account.requireAci(), SignalStore.account.aciIdentityKey)

  private fun progress(plugin: CallingPlugin, method: String) = HostProgress(method) { notifyProgress(plugin.id, it) }

  private suspend fun <T : Any> ask(question: PluginQuestion<T>, plugin: CallingPlugin, maxAge: Duration, progress: HostProgress): T? {
    val isClicked = takeClick(plugin.id, maxAge)
    if (isClicked) progress.waitForUser()
    return PluginQuestion.ask(context, question, isClicked)?.also { progress.work() }
  }

  suspend fun import(plugin: CallingPlugin, params: JsonObject): JsonElement = withDirectory(params) { directory ->
    val accounts = accounts()
    check(accounts.isNotEmpty()) { "There is no account on this device that can get the backup." }
    // Longer: after the click the plugin first checks the whole backup.
    val progress = progress(plugin, SignalMethods.IMPORT_LOCAL_BACKUP)
    val profileId = ask(PluginQuestion.ChooseAccount(plugin.name, ArchiveFileSystem.timestampOf(directory.substringAfterLast('/')), accounts), plugin, 10.minutes, progress)
      ?: throw IllegalStateException("You did not choose an account. Nothing was imported.")

    val owner = ((params["account"] as? JsonObject)?.get("aci") as? JsonPrimitive)?.contentOrNull
    val isOpen = profileId == AccountContextManager.mountedId
    val coroutine = currentCoroutineContext()
    inForeground {
      PluginCopy.withoutPaths { StagedBackup.stage(context, profileId, directory, plugin, owner) { progress.report(it, null) } }
      if (isOpen) {
        val result = StagedBackup.merge(context, isCanceled = { !coroutine.isActive }) { done, total -> progress.report(done, total) }
        buildJsonObject {
          put("imported", true)
          put("added", result.added)
          put("existing", result.existing)
          put("skipped", result.skipped)
        }
      } else {
        buildJsonObject { put("staged", true) }
      }
    }
  }

  /** The open account is the first one. */
  private fun accounts(): List<PluginQuestion.Account> {
    val waiting = PendingLinkedProfile.list(context).associateBy { AccountContextManager.aciHash(it.aci) }
    val all = AccountContextManager.listAccounts(context).associateBy { AccountContextManager.aciHash(it.aci) } + waiting
    return all
      .map { (id, account) ->
        val state = when (id) {
          AccountContextManager.mountedId -> PluginQuestion.AccountState.OPEN
          in waiting -> PluginQuestion.AccountState.NEW
          else -> PluginQuestion.AccountState.CLOSED
        }
        PluginQuestion.Account(id, account.e164.ifEmpty { account.displayName }, state)
      }
      .filter { it.state != PluginQuestion.AccountState.OPEN || (SignalStore.account.isRegistered && !PendingLinkedProfile.isWaitingForImport()) }
      .sortedBy { it.state }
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
  private suspend fun write(dir: File, progress: HostProgress): String {
    val coroutine = currentCoroutineContext()
    val media = SignalDatabase.attachments.getLocalArchivableAttachments().sumOf { it.size }
    // The copy of the database for the export, and the messages in the backup.
    PluginCopy.requireSpace(context, media + 2 * context.getDatabasePath(SignalDatabase.DATABASE_NAME).length())

    AccountContextManager.deleteTree(dir)
    check(dir.mkdirs()) { "the backup could not be created" }
    val archive = ArchiveFileSystem.fromFile(context, dir)
    val snapshot = archive.createSnapshot() ?: throw IllegalStateException("the backup could not be created")
    SignalDatabase.attachmentMetadata.insertNewKeysForExistingAttachments()
    // The media is most of an export.
    val watcher = CoroutineScope(Dispatchers.Default).launch {
      LocalExportProgress.encryptedProgress.mapNotNull { it.transferring }.filter { it.mediaPhase && it.total > 0 }.collect {
        progress.report((media * (it.completed.toDouble() / it.total)).toLong(), 2 * media)
      }
    }
    val result = try {
      LocalArchiver.export(snapshot, archive.filesFileSystem, Stopwatch("plugin-backup"), cancellationSignal = { !coroutine.isActive })
    } catch (e: Exception) {
      Log.w(TAG, "The export failed", e)
      null
    } finally {
      watcher.cancel()
      LocalExportProgress.setEncryptedProgress(LocalBackupCreationProgress(idle = LocalBackupCreationProgress.Idle()))
    }
    coroutine.ensureActive()
    check(result is SignalResult.Success && snapshot.finalize()) { "the backup could not be created" }
    return archive.listSnapshots().single().name
  }

  /**
   * Copies the backup to the plugin. Each file goes as soon as it is copied, so that all of it takes the space only once.
   *
   * @return what was handed over, as it was read here: the plugin can change its copy at once
   */
  @VisibleForTesting
  suspend fun handOver(backups: File, directory: String, plugin: CallingPlugin, progress: HostProgress): BackupContents {
    val contents = BackupContents()
    // Signal keeps the media scanner out of its directory with an empty file. It is no part of the backup.
    val files = backups.walkTopDown().filter { it.isFile && !(it.parentFile == backups && NO_MEDIA_NAME.matches(it.name)) }.toList()
    // Everything is written twice: by Signal, which is done, and now for the plugin.
    val size = files.sumOf { it.length() }
    var copied = 0L
    for (file in files) {
      check(TEMPORARY_NAME.matches(file.name)) { "the backup could not be created" }
      // Some versions of Android add this to files without a type.
      val path = file.relativeTo(backups).path.removeSuffix(".bin")
      val digest = MessageDigest.getInstance("SHA-256")
      DigestInputStream(file.inputStream(), digest).use { input ->
        plugin.files.create("$directory/$path").use {
          PluginCopy.copy(context, input, it, file.length()) { part ->
            copied += part
            progress.report(size + copied, 2 * size)
          }
        }
      }
      contents.add("${ArchiveFileSystem.MAIN_DIRECTORY_NAME}/$path", digest.digest())
      file.delete()
    }
    return contents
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
