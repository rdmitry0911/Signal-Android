/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2.stream

import okio.Buffer
import org.thoughtcrime.securesms.backup.v2.proto.Frame
import java.io.EOFException
import java.io.IOException

/**
 * Decodes the frames of a backup. Signal Desktop writes lists of numbers also if they are empty, which is valid, but Wire
 * reads past the end of such a list and fails. With an [EOFException] at that, which looks like the end of the backup.
 */
object FrameDecoder {

  private const val VARINT = 0
  private const val FIXED_64 = 1
  private const val LENGTH_DELIMITED = 2
  private const val FIXED_32 = 5

  /** @param lists the fields that are lists of numbers */
  private class Fields(val lists: Set<Int> = emptySet(), val messages: Map<Int, Fields> = emptyMap())

  private val FRAME = Fields(
    messages = mapOf(
      // recipient.distributionList.distributionList.memberRecipientIds
      2 to Fields(messages = mapOf(4 to Fields(messages = mapOf(3 to Fields(lists = setOf(4)))))),
      // notificationProfile.allowedMembers, scheduleDaysEnabled
      7 to Fields(lists = setOf(7, 11)),
      // chatFolder.includedRecipientIds, excludedRecipientIds
      8 to Fields(lists = setOf(7, 8))
    )
  )

  /** Never throws an [EOFException]: the frame is complete, so that is not the end of the backup. */
  @Throws(IOException::class)
  fun decode(frame: ByteArray): Frame {
    return try {
      Frame.ADAPTER.decode(frame)
    } catch (_: IOException) {
      try {
        Frame.ADAPTER.decode(withoutEmptyLists(frame, FRAME))
      } catch (e: EOFException) {
        throw IOException("Invalid frame", e)
      }
    }
  }

  private fun withoutEmptyLists(message: ByteArray, fields: Fields): ByteArray {
    val source = Buffer().write(message)
    val result = Buffer()
    while (!source.exhausted()) {
      val key = source.readVarint()
      val field = (key ushr 3).toInt()
      when ((key and 7).toInt()) {
        VARINT -> result.writeVarint(key).writeVarint(source.readVarint())
        FIXED_64 -> result.writeVarint(key).write(source, 8)
        FIXED_32 -> result.writeVarint(key).write(source, 4)
        LENGTH_DELIMITED -> {
          val length = source.readVarint()
          if (length == 0L && field in fields.lists) continue
          if (length < 0) throw IOException("Invalid length")
          val content = source.readByteArray(length).let { bytes -> fields.messages[field]?.let { withoutEmptyLists(bytes, it) } ?: bytes }
          result.writeVarint(key).writeVarint(content.size.toLong()).write(content)
        }
        else -> throw IOException("Unknown wire type")
      }
    }
    return result.readByteArray()
  }

  private fun Buffer.readVarint(): Long {
    var value = 0L
    for (shift in 0 until 64 step 7) {
      val byte = readByte().toLong()
      value = value or ((byte and 0x7F) shl shift)
      if (byte and 0x80 == 0L) return value
    }
    throw IOException("Invalid number")
  }

  private fun Buffer.writeVarint(value: Long): Buffer {
    var rest = value
    while (rest and 0x7F.inv() != 0L) {
      writeByte(((rest and 0x7F) or 0x80).toInt())
      rest = rest ushr 7
    }
    return writeByte(rest.toInt())
  }
}
