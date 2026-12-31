/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.registration.ui.restore.local

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.signal.core.util.ByteSize
import org.signal.core.util.Result
import org.signal.core.util.bytes
import org.signal.core.util.eventbus.EventBus
import org.signal.core.util.eventbus.ThreadMode
import org.signal.core.util.logging.Log
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.storage.keyvalue.Completed
import org.signal.storage.keyvalue.NewAccount
import org.signal.storage.protos.RestoreDecisionState
import org.thoughtcrime.securesms.backup.v2.BackupRepository
import org.thoughtcrime.securesms.backup.v2.RestoreV2Event
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.backup.v2.local.SnapshotFileSystem
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.impl.DataRestoreConstraint
import org.thoughtcrime.securesms.jobs.RestoreLocalAttachmentJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.spp.AccountContextManager
import org.thoughtcrime.securesms.spp.PendingLinkedProfile
import org.thoughtcrime.securesms.spp.PluginSystem
import org.thoughtcrime.securesms.spp.StagedBackup

class RestoreLocalBackupActivityViewModel : ViewModel() {

  companion object {
    private val TAG = Log.tag(RestoreLocalBackupActivityViewModel::class)
  }

  private val internalState = MutableStateFlow(RestoreLocalBackupScreenState())
  val state: StateFlow<RestoreLocalBackupScreenState> = internalState

  private val restoreEvents = EventBus.default.subscribe<RestoreV2Event>(ThreadMode.MAIN) { onRestoreEvent(it) }

  init {
    beginRestore()
  }

  override fun onCleared() {
    restoreEvents.unsubscribe()
  }

  private fun onRestoreEvent(event: RestoreV2Event) {
    internalState.update {
      when (event.type) {
        RestoreV2Event.Type.PROGRESS_RESTORE -> it.copy(
          restorePhase = RestorePhase.RESTORING,
          bytesRead = event.count,
          totalBytes = event.estimatedTotalCount,
          progress = event.getProgress()
        )

        RestoreV2Event.Type.PROGRESS_DOWNLOAD -> it.copy(
          restorePhase = RestorePhase.RESTORING,
          bytesRead = event.count,
          totalBytes = event.estimatedTotalCount,
          progress = event.getProgress()
        )

        RestoreV2Event.Type.PROGRESS_FINALIZING -> it.copy(
          restorePhase = RestorePhase.FINALIZING
        )
      }
    }
  }

  private fun beginRestore() {
    viewModelScope.launch(Dispatchers.IO) {
      internalState.update { it.copy(restorePhase = RestorePhase.RESTORING) }

      val self = Recipient.self()
      val selfData = BackupRepository.SelfData(self.aci.get(), self.pni.get(), self.e164.get(), ProfileKey(self.profileKey))

      if (PendingLinkedProfile.isWaitingForImport()) {
        importStagedBackup(selfData)
      } else {
        Log.w(TAG, "There is no backup to import")
        internalState.update { it.copy(restorePhase = RestorePhase.COMPLETE) }
      }
    }
  }

  /** Without the backup the device is still linked. So it is used without the old messages then. */
  private fun importStagedBackup(selfData: BackupRepository.SelfData) {
    val context = AppDependencies.application
    val archive = StagedBackup.nextAttempt(context)?.let { ArchiveFileSystem.fromFile(context, it) }
    val snapshot = archive?.listSnapshots()?.firstOrNull()

    val isImported = snapshot != null &&
      try {
        DataRestoreConstraint.isRestoringData = true
        LocalArchiver.import(SnapshotFileSystem(context, snapshot.file), selfData, SignalStore.backup.messageBackupKey) is Result.Success
      } catch (e: Exception) {
        Log.w(TAG, "Failed to import the backup", e)
        false
      } finally {
        DataRestoreConstraint.isRestoringData = false
      }

    Log.i(TAG, "Import of the backup that a plugin brought: $isImported")
    if (isImported) {
      RestoreLocalAttachmentJob.enqueueRestoreLocalAttachmentsJobs(archive.filesFileSystem.allFiles())
      StagedBackup.onMessagesImported(context)
      PendingLinkedProfile.complete(context, RestoreDecisionState.Completed)
    } else {
      AccountContextManager.mountedId?.let { StagedBackup.discard(context, it) }
      PendingLinkedProfile.complete(context, RestoreDecisionState.NewAccount)
    }
    PluginSystem.onAccountReady(context)
    internalState.update { it.copy(restorePhase = if (isImported) RestorePhase.COMPLETE else RestorePhase.NOT_IMPORTED) }
  }
}

data class RestoreLocalBackupScreenState(
  val restorePhase: RestorePhase = RestorePhase.RESTORING,
  val bytesRead: ByteSize = 0L.bytes,
  val totalBytes: ByteSize = 0L.bytes,
  val progress: Float = 0f
)

enum class RestorePhase {
  RESTORING,
  FINALIZING,
  COMPLETE,

  /** Signal goes on without the backup. */
  NOT_IMPORTED
}
