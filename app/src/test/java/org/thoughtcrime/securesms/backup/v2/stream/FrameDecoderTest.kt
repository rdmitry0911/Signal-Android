/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2.stream

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotInstanceOf
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString
import org.junit.Test
import org.signal.core.util.writeVarInt32
import org.thoughtcrime.securesms.backup.v2.proto.BackupInfo
import org.thoughtcrime.securesms.backup.v2.proto.Chat
import org.thoughtcrime.securesms.backup.v2.proto.ChatFolder
import org.thoughtcrime.securesms.backup.v2.proto.DistributionList
import org.thoughtcrime.securesms.backup.v2.proto.DistributionListItem
import org.thoughtcrime.securesms.backup.v2.proto.Frame
import org.thoughtcrime.securesms.backup.v2.proto.NotificationProfile
import org.thoughtcrime.securesms.backup.v2.proto.Recipient
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

/** Signal Desktop writes empty lists of numbers. */
class FrameDecoderTest {

  /** "My Story" as Signal Desktop writes it, with an empty list of members at the end. */
  private val myStory = "1244080822400a10000000000000000000000000000000001a2c0a2430303030303030302d303030302d303030302d303030302d303030303030303030303030100118032200".decodeHex().toByteArray()
  private val myStoryFrame = Frame(
    recipient = Recipient(
      id = 8,
      distributionList = DistributionListItem(
        distributionId = ByteArray(16).toByteString(),
        distributionList = DistributionList(name = "00000000-0000-0000-0000-000000000000", allowReplies = true, privacyMode = DistributionList.PrivacyMode.ALL)
      )
    )
  )

  @Test
  fun `empty lists are read`() {
    assertThat(FrameDecoder.decode(myStory)).isEqualTo(myStoryFrame)
    // Both lists are empty, and are not the last fields
    assertThat(FrameDecoder.decode("420a0a01613a0042004a0107".decodeHex().toByteArray()))
      .isEqualTo(Frame(chatFolder = ChatFolder(name = "a", id = "07".decodeHex())))
    assertThat(FrameDecoder.decode("3a070a01613a005a00".decodeHex().toByteArray()))
      .isEqualTo(Frame(notificationProfile = NotificationProfile(name = "a")))
  }

  @Test
  fun `lists that are not empty stay`() {
    val frame = Frame(chatFolder = ChatFolder(name = "a", includedRecipientIds = listOf(1, 300), excludedRecipientIds = listOf(5)))
    assertThat(FrameDecoder.decode(frame.encode())).isEqualTo(frame)
  }

  @Test
  fun `what follows such a frame is read`() {
    val chat = Frame(chat = Chat(id = 1, recipientId = 8))
    val backup = ByteArrayOutputStream().apply {
      for (bytes in listOf(BackupInfo(version = 1).encode(), myStory, chat.encode())) {
        writeVarInt32(bytes.size)
        write(bytes)
      }
    }.toByteArray()
    assertThat(PlainTextBackupReader(backup.inputStream(), backup.size.toLong()).asSequence().toList()).isEqualTo(listOf(myStoryFrame, chat))
  }

  @Test
  fun `a frame that is not valid is not the end of the backup`() {
    // A recipient that should have 68 bytes
    assertFailure { FrameDecoder.decode(byteArrayOf(0x12, 0x44, 0x08)) }.apply {
      isInstanceOf(IOException::class)
      isNotInstanceOf(EOFException::class)
    }
  }
}
