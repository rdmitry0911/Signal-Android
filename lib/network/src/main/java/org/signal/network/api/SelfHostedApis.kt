/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.network.api

import kotlinx.coroutines.runBlocking
import org.signal.core.models.ServiceId
import org.signal.core.util.Base64
import org.signal.libsignal.net.BadRequestError
import org.signal.libsignal.net.MismatchedDeviceException
import org.signal.libsignal.net.MultiRecipientMessageResponse
import org.signal.libsignal.net.MultiRecipientSendAuthorization
import org.signal.libsignal.net.MultiRecipientSendFailure
import org.signal.libsignal.net.PreKeyCounts
import org.signal.libsignal.net.RequestResult
import org.signal.libsignal.net.RequestUnauthorizedException
import org.signal.libsignal.net.SealedSendFailure
import org.signal.libsignal.net.ServiceIdNotFoundException
import org.signal.libsignal.net.SingleOutboundSealedSenderMessage
import org.signal.libsignal.net.SingleOutboundUnsealedMessage
import org.signal.libsignal.net.SyncSendFailure
import org.signal.libsignal.net.UnsealedSendFailure
import org.signal.libsignal.net.UploadTooLargeException
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.network.crypto.SealedSenderAccess
import org.signal.network.util.JsonUtil
import org.signal.network.websocket.WebSocketRequestMessage
import org.signal.network.websocket.WebsocketResponse
import org.signal.network.websocket.get
import org.signal.network.websocket.put
import org.signal.network.websocket.putCustom
import org.whispersystems.signalservice.api.message.MessageApi
import org.whispersystems.signalservice.api.push.SignedPreKeyEntity
import org.whispersystems.signalservice.api.websocket.SignalWebSocket
import org.whispersystems.signalservice.internal.push.AttachmentUploadForm
import org.whispersystems.signalservice.internal.push.Envelope
import org.whispersystems.signalservice.internal.push.GroupMismatchedDevices
import org.whispersystems.signalservice.internal.push.GroupStaleDevices
import org.whispersystems.signalservice.internal.push.KyberPreKeyEntity
import org.whispersystems.signalservice.internal.push.MismatchedDevices
import org.whispersystems.signalservice.internal.push.OutgoingPushMessage
import org.whispersystems.signalservice.internal.push.OutgoingPushMessageList
import org.whispersystems.signalservice.internal.push.PreKeyEntity
import org.whispersystems.signalservice.internal.push.PreKeyState
import org.whispersystems.signalservice.internal.push.StaleDevices
import org.signal.libsignal.protocol.ServiceId as LibSignalServiceId

/*
 * A self-hosted service is reached with OkHttp, because libsignal only connects to the servers of Signal. Without a
 * connection of libsignal its typed services cannot be used. These send the requests that the service had before them.
 */

private const val OK = 200

/** [MessageApiV2] for a self-hosted service. */
class SelfHostedMessageApiV2(
  private val authWebSocket: SignalWebSocket.AuthenticatedWebSocket,
  private val unauthWebSocket: SignalWebSocket.UnauthenticatedWebSocket,
  private val self: () -> ServiceId
) : MessageApiV2(authWebSocket, unauthWebSocket) {

  override suspend fun sendSealedSenderMessage(
    serviceId: ServiceId,
    timestamp: Long,
    contents: List<SingleOutboundSealedSenderMessage>,
    sealedSenderAccess: SealedSenderAccess,
    onlineOnly: Boolean,
    urgent: Boolean
  ): RequestResult<Unit, SealedSendFailure> {
    val messages = contents.map {
      OutgoingPushMessage(Envelope.Type.UNIDENTIFIED_SENDER.value, it.deviceId, it.registrationId, Base64.encodeWithPadding(it.message))
    }

    var access: SealedSenderAccess = sealedSenderAccess
    while (true) {
      val headers = if (access.applyHeader()) mapOf(access.headerName to access.headerValue) else emptyMap()
      val result = unauthWebSocket.send(serviceId, timestamp, messages, onlineOnly, urgent, isStory = access is SealedSenderAccess.Story, headers) { it as? SealedSendFailure }
      access = (if (result is RequestResult.NonSuccess && result.error is RequestUnauthorizedException) access.switchToFallback() else null) ?: return result
    }
  }

  override suspend fun sendMultiRecipientMessage(
    payload: ByteArray,
    timestamp: Long,
    auth: MultiRecipientSendAuthorization,
    onlineOnly: Boolean,
    urgent: Boolean
  ): RequestResult<MultiRecipientMessageResponse, MultiRecipientSendFailure> {
    return unauthWebSocket.sendMultiRecipient(payload, timestamp, auth, onlineOnly, urgent)
  }

  override suspend fun sendUnsealedSenderMessage(
    serviceId: ServiceId,
    timestamp: Long,
    contents: List<SingleOutboundUnsealedMessage>,
    onlineOnly: Boolean,
    urgent: Boolean
  ): RequestResult<Unit, UnsealedSendFailure> {
    return authWebSocket.send(serviceId, timestamp, contents.toPushMessages(), onlineOnly, urgent) { it as? UnsealedSendFailure }
  }

  override suspend fun sendSyncMessage(
    timestamp: Long,
    contents: List<SingleOutboundUnsealedMessage>,
    urgent: Boolean
  ): RequestResult<Unit, SyncSendFailure> {
    return authWebSocket.send(self(), timestamp, contents.toPushMessages(), onlineOnly = false, urgent) { it as? SyncSendFailure }
  }

  private fun List<SingleOutboundUnsealedMessage>.toPushMessages(): List<OutgoingPushMessage> = map {
    val type = when (it.message.type) {
      CiphertextMessage.PREKEY_TYPE -> Envelope.Type.PREKEY_MESSAGE
      CiphertextMessage.WHISPER_TYPE -> Envelope.Type.DOUBLE_RATCHET
      CiphertextMessage.PLAINTEXT_CONTENT_TYPE -> Envelope.Type.PLAINTEXT_CONTENT
      else -> throw AssertionError("Bad type: ${it.message.type}")
    }
    OutgoingPushMessage(type.value, it.deviceId, it.registrationId, Base64.encodeWithPadding(it.message.serialize()))
  }

  private suspend fun <E : BadRequestError> SignalWebSocket.send(
    serviceId: ServiceId,
    timestamp: Long,
    messages: List<OutgoingPushMessage>,
    onlineOnly: Boolean,
    urgent: Boolean,
    isStory: Boolean = false,
    headers: Map<String, String> = emptyMap(),
    cast: (Exception?) -> E?
  ): RequestResult<Unit, E> {
    val body = OutgoingPushMessageList(serviceId.toString(), timestamp, messages, onlineOnly, urgent)
    return requestResult(
      request = WebSocketRequestMessage.put("/v1/messages/$serviceId?story=$isStory", body, headers),
      parseSuccess = { },
      mapError = { response -> cast(response.toFailure(serviceId)) }
    )
  }

  private fun WebsocketResponse.toFailure(serviceId: ServiceId): Exception? = when (status) {
    401 -> RequestUnauthorizedException("Unauthorized")
    404 -> ServiceIdNotFoundException("Not registered")
    409 -> mismatched(entry(serviceId.libSignalServiceId, JsonUtil.fromJson(body, MismatchedDevices::class.java)))
    410 -> mismatched(entry(serviceId.libSignalServiceId, JsonUtil.fromJson(body, StaleDevices::class.java)))
    else -> null
  }
}

/** [MessageApi] for a self-hosted service. */
class SelfHostedMessageApi(
  authWebSocket: SignalWebSocket.AuthenticatedWebSocket,
  private val unauthWebSocket: SignalWebSocket.UnauthenticatedWebSocket
) : MessageApi(authWebSocket, unauthWebSocket) {

  override fun sendGroupMessage(body: ByteArray, auth: MultiRecipientSendAuthorization, timestamp: Long, online: Boolean, urgent: Boolean): RequestResult<MultiRecipientMessageResponse, MultiRecipientSendFailure> {
    return runBlocking { unauthWebSocket.sendMultiRecipient(body, timestamp, auth, online, urgent) }
  }
}

/** [KeysApiV2] for a self-hosted service. */
class SelfHostedKeysApiV2(
  private val authWebSocket: SignalWebSocket.AuthenticatedWebSocket,
  unauthWebSocket: SignalWebSocket.UnauthenticatedWebSocket
) : KeysApiV2(authWebSocket, unauthWebSocket) {

  override suspend fun getPreKeyCounts(): RequestResult<PreKeyCounts, Nothing> {
    return when (val aci = getCounts(LibSignalServiceId.Kind.ACI)) {
      is RequestResult.Success -> getCounts(LibSignalServiceId.Kind.PNI).map { pni ->
        PreKeyCounts(aci.result.first, aci.result.second, pni.first, pni.second)
      }
      is RequestResult.NonSuccess -> aci
      is RequestResult.RetryableNetworkError -> aci
      is RequestResult.ApplicationError -> aci
    }
  }

  override suspend fun setOneTimeEcPreKeys(serviceIdType: LibSignalServiceId.Kind, preKeys: List<PreKeyRecord>): RequestResult<Unit, Nothing> {
    return put(serviceIdType, PreKeyState(oneTimeEcPreKeys = preKeys.map { PreKeyEntity(it.id.toLong(), it.keyPair.publicKey) }))
  }

  override suspend fun setOneTimeKemPreKeys(serviceIdType: LibSignalServiceId.Kind, preKeys: List<KyberPreKeyRecord>): RequestResult<Unit, Nothing> {
    return put(serviceIdType, PreKeyState(oneTimeKyberKeys = preKeys.map { it.toEntity() }))
  }

  override suspend fun setSignedEcPreKey(serviceIdType: LibSignalServiceId.Kind, preKey: SignedPreKeyRecord): RequestResult<Unit, Nothing> {
    return put(serviceIdType, PreKeyState(signedPreKey = SignedPreKeyEntity(preKey.id.toLong(), preKey.keyPair.publicKey, preKey.signature)))
  }

  override suspend fun setLastResortKemPreKey(serviceIdType: LibSignalServiceId.Kind, preKey: KyberPreKeyRecord): RequestResult<Unit, Nothing> {
    return put(serviceIdType, PreKeyState(lastResortKyberKey = preKey.toEntity()))
  }

  private fun KyberPreKeyRecord.toEntity() = KyberPreKeyEntity(id.toLong(), keyPair.publicKey, signature)

  private fun LibSignalServiceId.Kind.query(): String = name.lowercase()

  private suspend fun put(serviceIdType: LibSignalServiceId.Kind, keys: PreKeyState): RequestResult<Unit, Nothing> {
    return authWebSocket.requestResult<Unit, Nothing>(
      request = WebSocketRequestMessage.put("/v2/keys?identity=${serviceIdType.query()}", keys),
      parseSuccess = { },
      mapError = { null }
    )
  }

  private suspend fun getCounts(serviceIdType: LibSignalServiceId.Kind): RequestResult<Pair<Int, Int>, Nothing> {
    return authWebSocket.requestResult<Pair<Int, Int>, Nothing>(
      request = WebSocketRequestMessage.get("/v2/keys?identity=${serviceIdType.query()}"),
      parseSuccess = { response ->
        val counts = JsonUtil.fromJson(response.body, Map::class.java)
        (counts["count"] as? Int ?: 0) to (counts["pqCount"] as? Int ?: 0)
      },
      mapError = { null }
    )
  }
}

/** [AttachmentApi] for a self-hosted service. */
class SelfHostedAttachmentApi(private val authWebSocket: SignalWebSocket.AuthenticatedWebSocket) : AttachmentApi(authWebSocket) {

  override fun getAttachmentV4UploadForm(uploadSizeBytes: Long): RequestResult<AttachmentUploadForm, UploadTooLargeException> {
    return runBlocking {
      authWebSocket.requestResult(
        request = WebSocketRequestMessage.get("/v4/attachments/form/upload?uploadLength=$uploadSizeBytes"),
        parseSuccess = { JsonUtil.fromJson(it.body, AttachmentUploadForm::class.java) },
        mapError = { if (it.status == 413) UploadTooLargeException("Too large") else null }
      )
    }
  }
}

private suspend fun SignalWebSocket.UnauthenticatedWebSocket.sendMultiRecipient(
  payload: ByteArray,
  timestamp: Long,
  auth: MultiRecipientSendAuthorization,
  onlineOnly: Boolean,
  urgent: Boolean
): RequestResult<MultiRecipientMessageResponse, MultiRecipientSendFailure> {
  val headers = when (auth) {
    is MultiRecipientSendAuthorization.GroupSend -> mapOf("Group-Send-Token" to Base64.encodeWithPadding(auth.token.serialize()))
    else -> emptyMap()
  }

  return requestResult(
    request = WebSocketRequestMessage.putCustom(
      path = "/v1/messages/multi_recipient?ts=$timestamp&online=$onlineOnly&urgent=$urgent&story=${headers.isEmpty()}",
      body = payload,
      headers = mapOf("content-type" to "application/vnd.signal-messenger.mrm") + headers
    ),
    isSuccess = { it == OK },
    parseSuccess = { response ->
      val notRegistered = JsonUtil.fromJson(response.body, Map::class.java)["uuids404"] as? List<*> ?: emptyList<Any>()
      MultiRecipientMessageResponse(notRegistered.map { ServiceId.parseOrThrow(it.toString()).libSignalServiceId })
    },
    mapError = { response ->
      when (response.status) {
        401 -> RequestUnauthorizedException("Unauthorized")
        409 -> mismatched(
          *JsonUtil.fromJson(response.body, Array<GroupMismatchedDevices>::class.java)
            .map { entry(ServiceId.parseOrThrow(it.uuid).libSignalServiceId, it.devices) }
            .toTypedArray()
        )
        410 -> mismatched(
          *JsonUtil.fromJson(response.body, Array<GroupStaleDevices>::class.java)
            .map { entry(ServiceId.parseOrThrow(it.uuid).libSignalServiceId, it.devices) }
            .toTypedArray()
        )
        else -> null
      }
    }
  )
}

private fun mismatched(vararg entries: MismatchedDeviceException.Entry) = MismatchedDeviceException("Mismatched devices", arrayOf(*entries))

private fun entry(account: LibSignalServiceId, devices: MismatchedDevices): MismatchedDeviceException.Entry {
  return MismatchedDeviceException.Entry(account, devices.missingDevices.toIntArray(), devices.extraDevices.toIntArray(), IntArray(0))
}

private fun entry(account: LibSignalServiceId, devices: StaleDevices): MismatchedDeviceException.Entry {
  return MismatchedDeviceException.Entry(account, IntArray(0), IntArray(0), devices.staleDevices.toIntArray())
}
