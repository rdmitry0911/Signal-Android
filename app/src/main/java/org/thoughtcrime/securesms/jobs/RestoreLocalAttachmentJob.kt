/*
 * Copyright 2024 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.jobs

import android.net.Uri
import okio.ByteString.Companion.toByteString
import org.signal.core.models.backup.MediaName
import org.signal.core.models.database.AttachmentId
import org.signal.core.util.Base64
import org.signal.core.util.StreamUtil
import org.signal.core.util.androidx.DocumentFileInfo
import org.signal.core.util.logging.Log
import org.signal.libsignal.protocol.InvalidMacException
import org.signal.libsignal.protocol.InvalidMessageException
import org.thoughtcrime.securesms.backup.v2.ArchiveRestoreProgress
import org.thoughtcrime.securesms.backup.v2.HistoryMerge
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.AttachmentTable.LocalRestorableAttachment
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobs.protos.RestoreLocalAttachmentJobData
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.MmsException
import org.whispersystems.signalservice.api.crypto.AttachmentCipherInputStream
import org.whispersystems.signalservice.api.crypto.AttachmentCipherInputStream.IntegrityCheck
import org.whispersystems.signalservice.api.crypto.AttachmentCipherInputStream.StreamSupplier
import java.io.IOException

/**
 * Restore attachment from local backup storage.
 */
class RestoreLocalAttachmentJob private constructor(
  parameters: Parameters,
  private val attachmentId: AttachmentId,
  private val messageId: Long,
  private val restoreUri: Uri,
  private val size: Long,
  private val localBackupKey: ByteArray? = null
) : Job(parameters) {

  companion object {
    const val KEY = "RestoreLocalAttachmentJob"
    val TAG = Log.tag(RestoreLocalAttachmentJob::class.java)
    private const val CONCURRENT_QUEUES = 2

    fun enqueueRestoreLocalAttachmentsJobs(mediaNameToFileInfo: Map<String, DocumentFileInfo>) {
      val jobManager = AppDependencies.jobManager

      SignalStore.backup.localRestoreReconcilePending = true

      val orphanedCount = SignalDatabase.attachments.markRestorableAttachmentsWithoutMessageAsFailed()
      if (orphanedCount > 0) {
        Log.w(TAG, "Failed $orphanedCount orphaned restorable attachment(s) with no backing message before enqueueing restores.")
      }

      do {
        val possibleRestorableAttachments: List<LocalRestorableAttachment> = SignalDatabase.attachments.getRestorableLocalAttachments(500)
        val notRestorableAttachments = ArrayList<AttachmentId>(possibleRestorableAttachments.size)
        val restoreAttachmentJobs: MutableList<Job> = ArrayList(possibleRestorableAttachments.size)

        possibleRestorableAttachments
          .forEachIndexed { index, attachment ->
            val fileInfo = if (attachment.plaintextHash != null && attachment.localBackupKey != null) {
              mediaNameToFileInfo[MediaName.forLocalBackupFilename(attachment.plaintextHash, attachment.localBackupKey.key).name]
            } else {
              null
            }

            if (fileInfo != null) {
              restoreAttachmentJobs += RestoreLocalAttachmentJob(queueName(index), attachment, fileInfo)
            } else {
              notRestorableAttachments += attachment.attachmentId
            }
          }

        // Mark not restorable attachments as failed
        SignalDatabase.attachments.setRestoreTransferState(notRestorableAttachments, AttachmentTable.TRANSFER_PROGRESS_FAILED)

        // Intentionally enqueues one at a time for safer attachment transfer state management
        Log.d(TAG, "Adding ${restoreAttachmentJobs.size} restore local attachment jobs")
        restoreAttachmentJobs.forEach { jobManager.add(it) }
      } while (possibleRestorableAttachments.isNotEmpty())

      ArchiveRestoreProgress.onRestoringMedia()

      val checkDoneJobs = (0 until CONCURRENT_QUEUES)
        .map {
          CheckRestoreMediaLeftJob(queueName(it))
        }

      AppDependencies.jobManager.addAll(checkDoneJobs)
    }

    /**
     * For a backup that was added to the messages of this device, see [HistoryMerge]. Attachments that are not from this
     * backup are left as they are.
     */
    fun enqueueAfterHistoryMerge(mediaNameToFileInfo: Map<String, DocumentFileInfo>, merge: HistoryMerge.Result) {
      val missing = mutableListOf<AttachmentId>()
      val jobs = mutableListOf<Job>()
      for (attachment in SignalDatabase.attachments.getRestorableLocalAttachments(Int.MAX_VALUE)) {
        val hash = attachment.plaintextHash ?: continue
        val key = merge.localKeys[Base64.encodeWithPadding(hash)] ?: continue
        val fileInfo = mediaNameToFileInfo[MediaName.forLocalBackupFilename(hash, key).name]
        if (fileInfo != null) {
          jobs += RestoreLocalAttachmentJob(queueName(jobs.size), attachment, fileInfo, key)
        } else {
          missing += attachment.attachmentId
        }
      }
      SignalDatabase.attachments.setRestoreTransferState(missing, AttachmentTable.TRANSFER_PROGRESS_FAILED)

      Log.i(TAG, "Restoring ${jobs.size} attachments of the backup, ${missing.size} are not in it")
      if (jobs.isEmpty()) return
      jobs.forEach { AppDependencies.jobManager.add(it) }
      ArchiveRestoreProgress.onRestoringMedia()
      AppDependencies.jobManager.addAll((0 until CONCURRENT_QUEUES).map { CheckRestoreMediaLeftJob(queueName(it), merge.firstAttachmentId) })
    }

    private fun queueName(index: Int): String {
      return "RestoreLocalAttachmentJob_${index % CONCURRENT_QUEUES}"
    }
  }

  private constructor(queue: String, attachment: LocalRestorableAttachment, info: DocumentFileInfo, localBackupKey: ByteArray? = null) : this(
    Parameters.Builder()
      .setQueue(queue)
      .setLifespan(Parameters.IMMORTAL)
      .setMaxAttempts(3)
      .build(),
    attachmentId = attachment.attachmentId,
    messageId = attachment.mmsId,
    restoreUri = info.documentFile.uri,
    size = info.size,
    localBackupKey = localBackupKey
  )

  override fun serialize(): ByteArray {
    return RestoreLocalAttachmentJobData(
      attachmentId = attachmentId.id,
      messageId = messageId,
      fileUri = restoreUri.toString(),
      fileSize = size,
      localBackupKey = localBackupKey?.toByteString()
    ).encode()
  }

  override fun getFactoryKey(): String {
    return KEY
  }

  override fun onAdded() {
    SignalDatabase.attachments.setRestoreTransferState(attachmentId, AttachmentTable.TRANSFER_RESTORE_IN_PROGRESS)
  }

  override fun run(): Result {
    Log.i(TAG, "onRun() messageId: $messageId  attachmentId: $attachmentId")

    val attachment = SignalDatabase.attachments.getAttachmentWithMetadata(attachmentId)

    if (attachment == null) {
      Log.w(TAG, "attachment no longer exists.")
      return Result.failure()
    }

    val key = localBackupKey ?: attachment.metadata?.localBackupKey?.key
    if (attachment.dataHash == null || key == null) {
      Log.w(TAG, "Attachment no longer has a plaintext hash or local backup key")
      return Result.failure()
    }

    if (attachment.transferState == AttachmentTable.TRANSFER_PROGRESS_DONE) {
      Log.w(TAG, "Attachment does not need to be restored.")
      return Result.success()
    }

    val streamSupplier = StreamSupplier {
      ArchiveFileSystem.openInputStream(context, restoreUri) ?: throw IOException("Unable to open stream for $restoreUri")
    }

    try {
      val iv = ByteArray(16)
      streamSupplier.openStream().use { StreamUtil.readFully(it, iv) }
      AttachmentCipherInputStream.createForAttachment(
        streamSupplier = streamSupplier,
        streamLength = size,
        plaintextLength = attachment.size,
        combinedKeyMaterial = key,
        integrityCheck = IntegrityCheck.forPlaintextHash(
          plaintextHash = Base64.decode(attachment.dataHash)
        ),
        incrementalDigest = null,
        incrementalMacChunkSize = 0
      ).use { input ->
        SignalDatabase
          .attachments
          .finalizeAttachmentAfterDownload(
            mmsId = attachment.mmsId,
            attachmentId = attachment.attachmentId,
            inputStream = input,
            archiveRestore = true
          )
      }
    } catch (e: InvalidMessageException) {
      Log.w(TAG, "Experienced an InvalidMessageException while trying to read attachment.", e)
      if (e.cause is InvalidMacException) {
        Log.w(TAG, "Detected an invalid mac. Treating as a permanent failure.")
        markPermanentlyFailed(messageId, attachmentId)
      }
      return Result.failure()
    } catch (e: MmsException) {
      Log.w(TAG, "Experienced exception while trying to store attachment.", e)
      return Result.failure()
    } catch (e: IOException) {
      Log.w(TAG, "Experienced an exception while trying to read attachment.", e)
      return Result.retry(defaultBackoff())
    } catch (e: SecurityException) {
      Log.w(TAG, "Lost access to the backup directory. Unable to restore attachment.", e)
      SignalStore.backup.localRestoreDirectoryError = true
      return Result.failure()
    }

    return Result.success()
  }

  override fun onFailure() {
    markFailed(messageId, attachmentId)
    AppDependencies.databaseObserver.notifyAttachmentUpdatedObservers()
  }

  private fun markFailed(messageId: Long, attachmentId: AttachmentId) {
    SignalDatabase.attachments.setTransferProgressFailed(attachmentId, messageId)
  }

  private fun markPermanentlyFailed(messageId: Long, attachmentId: AttachmentId) {
    SignalDatabase.attachments.setTransferProgressPermanentFailure(attachmentId, messageId)
  }

  class Factory : Job.Factory<RestoreLocalAttachmentJob?> {
    override fun create(parameters: Parameters, serializedData: ByteArray?): RestoreLocalAttachmentJob {
      val data = RestoreLocalAttachmentJobData.ADAPTER.decode(serializedData!!)
      return RestoreLocalAttachmentJob(
        parameters = parameters,
        attachmentId = AttachmentId(data.attachmentId),
        messageId = data.messageId,
        restoreUri = Uri.parse(data.fileUri),
        size = data.fileSize,
        localBackupKey = data.localBackupKey?.toByteArray()
      )
    }
  }
}
