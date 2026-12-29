/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test
import org.signal.core.models.ServiceId.ACI
import org.whispersystems.signalservice.internal.push.CallMessage
import org.whispersystems.signalservice.internal.push.CallMessage.Hangup
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.ReceiptMessage
import org.whispersystems.signalservice.internal.push.TypingMessage
import java.util.UUID

class EnvelopeKindTest {

  private val sender = ACI.from(UUID.randomUUID())
  private val data = "x".encodeUtf8()

  private fun kindOf(content: Content, from: ACI = sender) = EnvelopePreview.kindOf(from, content, deviceId = 2)
  private fun offer(id: Long) = Content(callMessage = CallMessage(offer = CallMessage.Offer(id = id, opaque = data)))
  private fun hangup(id: Long, type: Hangup.Type?) = Content(callMessage = CallMessage(hangup = Hangup(id = id, type = type)))
  private fun callId(kind: EnvelopeKind) = (kind as EnvelopeKind.CallOffer).callId

  @Test
  fun `the envelopes of a call share an id that is not the one of the call`() {
    val id = callId(kindOf(offer(1234567)))
    assertThat(id.length).isEqualTo(32)
    assertThat(kindOf(hangup(1234567, Hangup.Type.HANGUP_NORMAL))).isEqualTo(EnvelopeKind.CallEnd(id, "missed"))
    assertThat(callId(kindOf(offer(1234568)))).isNotEqualTo(id)
    assertThat(callId(kindOf(offer(1234567), ACI.from(UUID.randomUUID())))).isNotEqualTo(id)
  }

  @Test
  fun `a hangup tells if another device took the call`() {
    val states = (Hangup.Type.entries + null).associateWith { (kindOf(hangup(1, it)) as EnvelopeKind.CallEnd).state }
    assertThat(states).isEqualTo(
      mapOf(
        Hangup.Type.HANGUP_NORMAL to "missed",
        Hangup.Type.HANGUP_ACCEPTED to "answered_elsewhere",
        Hangup.Type.HANGUP_DECLINED to "ended",
        Hangup.Type.HANGUP_BUSY to "missed",
        Hangup.Type.HANGUP_NEED_PERMISSION to "missed",
        null to "missed"
      )
    )
  }

  @Test
  fun `only what is known not to matter is silent`() {
    val silent = listOf(
      Content(callMessage = CallMessage(iceUpdate = listOf(CallMessage.IceUpdate(id = 1, opaque = data)))),
      Content(callMessage = CallMessage(answer = CallMessage.Answer(id = 1, opaque = data))),
      Content(callMessage = CallMessage(busy = CallMessage.Busy(id = 1))),
      Content(callMessage = CallMessage(offer = CallMessage.Offer(id = 1, opaque = data), destinationDeviceId = 3)),
      Content(receiptMessage = ReceiptMessage()),
      Content(typingMessage = TypingMessage())
    )
    assertThat(silent.map { kindOf(it) }.distinct()).isEqualTo(listOf(EnvelopeKind.Silent))

    val messages = listOf(
      Content(dataMessage = DataMessage(body = "x")),
      Content(callMessage = CallMessage(opaque = CallMessage.Opaque(data_ = data, urgency = CallMessage.Opaque.Urgency.HANDLE_IMMEDIATELY))),
      Content()
    )
    assertThat(messages.map { kindOf(it) }.distinct()).isEqualTo(listOf(EnvelopeKind.Message))
  }
}
