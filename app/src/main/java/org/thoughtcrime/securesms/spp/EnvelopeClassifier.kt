package org.thoughtcrime.securesms.spp

/**
 * Minimal envelope header parsing WITHOUT decryption.
 *
 * Signal envelope protobuf has unencrypted outer fields:
 * - type (field 1): envelope type
 * - sourceServiceId (field 11): sender ACI string (NOT present for sealed sender)
 * - timestamp (field 5): message timestamp
 * - serverTimestamp (field 15): server delivery timestamp
 *
 * We parse just enough to classify the envelope for notification purposes.
 */
object EnvelopeClassifier {

  // Envelope type values from Signal's Envelope.proto
  const val TYPE_UNKNOWN = 0
  const val TYPE_CIPHERTEXT = 1
  const val TYPE_KEY_EXCHANGE = 2
  const val TYPE_PREKEY_BUNDLE = 3
  const val TYPE_RECEIPT = 5
  const val TYPE_UNIDENTIFIED_SENDER = 6  // sealed sender
  const val TYPE_PLAINTEXT_CONTENT = 8
  const val TYPE_SERVER_DELIVERY_RECEIPT = 7

  data class EnvelopeHeader(
    val type: Int = TYPE_UNKNOWN,
    val sourceServiceId: String? = null,
    val timestamp: Long = 0,
    val serverTimestamp: Long = 0,
    val urgent: Boolean = false
  ) {
    val isSealedSender: Boolean get() = type == TYPE_UNIDENTIFIED_SENDER
    val isMessage: Boolean get() = type == TYPE_CIPHERTEXT || type == TYPE_PREKEY_BUNDLE || type == TYPE_UNIDENTIFIED_SENDER
    val isReceipt: Boolean get() = type == TYPE_RECEIPT || type == TYPE_SERVER_DELIVERY_RECEIPT
  }

  /**
   * Parse envelope header from raw protobuf bytes.
   * Uses manual protobuf wire format parsing to avoid proto dependency.
   */
  fun classify(raw: ByteArray): EnvelopeHeader {
    var type = TYPE_UNKNOWN
    var sourceServiceId: String? = null
    var timestamp = 0L
    var serverTimestamp = 0L
    var urgent = false
    var pos = 0

    try {
      while (pos < raw.size) {
        val tag = readVarint(raw, pos)
        pos = tag.second
        val fieldNumber = (tag.first ushr 3).toInt()
        val wireType = (tag.first and 0x7).toInt()

        when (wireType) {
          0 -> { // varint
            val value = readVarint(raw, pos)
            pos = value.second
            when (fieldNumber) {
              1 -> type = value.first.toInt()          // type
              5 -> timestamp = value.first             // timestamp
              14 -> urgent = value.first != 0L         // urgent
              15 -> serverTimestamp = value.first       // serverTimestamp
            }
          }
          2 -> { // length-delimited
            val len = readVarint(raw, pos)
            pos = len.second
            val dataEnd = pos + len.first.toInt()
            when (fieldNumber) {
              11 -> { // sourceServiceId (string)
                if (dataEnd <= raw.size) {
                  sourceServiceId = String(raw, pos, len.first.toInt(), Charsets.UTF_8)
                }
              }
            }
            pos = dataEnd
          }
          5 -> pos += 4  // 32-bit
          1 -> pos += 8  // 64-bit
          else -> break  // unknown wire type, stop
        }

        if (pos < 0 || pos > raw.size) break
      }
    } catch (_: Exception) {
      // Best-effort parsing
    }

    return EnvelopeHeader(type, sourceServiceId, timestamp, serverTimestamp, urgent)
  }

  private fun readVarint(data: ByteArray, startPos: Int): Pair<Long, Int> {
    var result = 0L
    var shift = 0
    var pos = startPos
    while (pos < data.size) {
      val b = data[pos].toLong() and 0xFF
      result = result or ((b and 0x7F) shl shift)
      pos++
      if (b and 0x80 == 0L) break
      shift += 7
      if (shift >= 64) break
    }
    return Pair(result, pos)
  }
}
