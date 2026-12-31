/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2.util

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import org.junit.Test
import org.signal.core.models.database.AttachmentId
import org.signal.core.util.Base64
import org.thoughtcrime.securesms.attachments.AttachmentMetadata
import org.thoughtcrime.securesms.attachments.Cdn
import org.thoughtcrime.securesms.attachments.DatabaseAttachment
import org.thoughtcrime.securesms.attachments.LocalBackupKey
import org.thoughtcrime.securesms.backup.v2.BackupMode
import org.thoughtcrime.securesms.database.AttachmentTable

/** A local backup names exactly the files that are in it. */
class LocalFilePointerTest {

  private val hash = ByteArray(32) { 1 }
  private val key = ByteArray(64) { 2 }

  private fun attachment(hasData: Boolean, state: Int) = DatabaseAttachment(
    attachmentId = AttachmentId(1),
    mmsId = 1,
    hasData = hasData,
    hasThumbnail = false,
    contentType = "text/x-signal-plain",
    transferProgress = state,
    size = 10,
    fileName = null,
    cdn = Cdn.CDN_0,
    location = null,
    key = Base64.encodeWithPadding(key),
    digest = null,
    incrementalDigest = null,
    incrementalMacChunkSize = 0,
    fastPreflightId = null,
    voiceNote = false,
    borderless = false,
    videoGif = false,
    width = 0,
    height = 0,
    quote = false,
    caption = null,
    stickerLocator = null,
    blurHash = null,
    audioHash = null,
    transformProperties = null,
    displayOrder = 0,
    uploadTimestamp = 0,
    dataHash = Base64.encodeWithPadding(hash),
    archiveCdn = null,
    thumbnailRestoreState = AttachmentTable.ThumbnailRestoreState.NONE,
    archiveTransferState = AttachmentTable.ArchiveTransferState.NONE,
    archiveThumbnailTransferState = AttachmentTable.ArchiveTransferState.NONE,
    uuid = null,
    quoteTargetContentType = null,
    metadata = AttachmentMetadata(LocalBackupKey(key))
  )

  @Test
  fun `an attachment that is here has a file in the backup`() {
    val locator = attachment(hasData = true, AttachmentTable.TRANSFER_PROGRESS_DONE).toLocatorInfo(BackupMode.LOCAL)

    assertThat(locator.localKey).isNotNull()
    assertThat(locator.plaintextHash!!.toByteArray().toList()).isEqualTo(hash.toList())
  }

  @Test
  fun `an attachment without its file has none`() {
    for (state in listOf(AttachmentTable.TRANSFER_PROGRESS_DONE, AttachmentTable.TRANSFER_NEEDS_RESTORE)) {
      assertThat(attachment(hasData = false, state).toLocatorInfo(BackupMode.LOCAL).localKey).isNull()
    }
  }
}
