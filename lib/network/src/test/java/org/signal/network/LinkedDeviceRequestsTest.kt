/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.network

import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.backup.MessageBackupKey
import org.signal.libsignal.internal.CompletableFuture
import org.signal.libsignal.net.AuthenticatedChatConnection
import org.signal.libsignal.net.BadRequestError
import org.signal.libsignal.net.ChatConnection
import org.signal.libsignal.net.ChatConnectionListener
import org.signal.libsignal.net.Network
import org.signal.libsignal.net.RequestResult
import org.signal.libsignal.net.UnauthenticatedChatConnection
import org.signal.network.api.SvrBApi
import org.signal.network.websocket.WebSocketRequestMessage
import org.whispersystems.signalservice.api.fromWebSocketRequest
import org.whispersystems.signalservice.api.websocket.SignalWebSocket
import org.whispersystems.signalservice.api.websocket.WebSocketFactory
import org.whispersystems.signalservice.internal.push.AuthCredentials
import org.whispersystems.signalservice.internal.util.StaticCredentialsProvider
import org.whispersystems.signalservice.internal.websocket.LibSignalChatConnection
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

class LinkedDeviceRequestsTest {

  private val id = "9d0652a3-dcc3-4d11-975f-74d61598733f"

  private val ofTheAccount = listOf(
    "PUT /v1/accounts/attributes", "PUT /v1/accounts/registration_lock", "DELETE /v1/accounts/registration_lock", "DELETE /v1/accounts/me",
    "PUT /v2/accounts/number", "PUT /v2/accounts/phone_number_discoverability", "PUT /v1/accounts/name?deviceId=1",
    "PUT /v1/accounts/username_hash/reserve", "PUT /v1/accounts/username_hash/confirm", "DELETE /v1/accounts/username_hash",
    "PUT /v1/accounts/username_link", "DELETE /v1/accounts/username_link", "PUT /v1/profile", "PUT /v1/storage", "PUT /v1/storage/",
    "DELETE /v1/devices/2", "PUT /v1/provisioning/abc", "PUT /v1/devices/transfer_archive", "PUT /v1/devices/restore_account/abc",
    "PUT /v1/archives/backupid", "PUT /v1/archives/keys", "PUT /v1/archives/media", "PUT /v1/archives/media/batch",
    "POST /v1/archives/media/delete", "POST /v1/archives", "DELETE /v1/archives", "POST /v1/archives/redeem-receipt",
    "PUT /v1/subscription/abc", "DELETE /v1/subscription/abc", "POST /v1/donation/redeem-receipt",
    "POST /v1/registration", "POST /v1/verification/session", "PATCH /v1/verification/session/abc", "PUT /v1/verification/session/abc/code",
    "GET /v2/svr/auth", "GET /v3/backup/auth", "GET /v1/archives/auth/svrb",
    "GET /v1/archives/upload/form?uploadLength=1", "GET /v1/archives/media/upload/form"
  )

  private val ofTheDevice = listOf(
    "PUT /v1/devices/link", "PUT /v1/devices/capabilities", "PUT /v2/keys?identity=aci", "POST /v2/keys/check", "GET /v2/keys?identity=pni",
    "PUT /v1/messages/$id?story=false", "PUT /v1/messages/multi_recipient?ts=1&online=false", "POST /v1/messages/report/$id/$id",
    "PUT /v1/challenge", "PUT /v2/groups/", "PATCH /v2/groups/?inviteLinkPassword=abc", "PUT /v1/storage/read", "GET /v1/storage/auth",
    "GET /v1/storage/manifest/version/3", "GET /v1/profile/$id/abc", "GET /v1/devices", "GET /v1/accounts/whoami"
  )

  @After
  fun tearDown() {
    LinkedDeviceRequests.applies = { false }
  }

  private fun refused(request: String) = request.split(" ").let { (method, path) -> LinkedDeviceRequests.refuses(method, path) }

  @Test
  fun `a linked device changes only what is its own`() {
    LinkedDeviceRequests.applies = { true }
    assertEquals(emptyList<String>(), ofTheAccount.filterNot(::refused))
    assertEquals(emptyList<String>(), ofTheDevice.filter(::refused))
  }

  @Test
  fun `nothing changes for a primary device`() {
    assertFalse((ofTheAccount + ofTheDevice).any(::refused))
  }

  @Test
  fun `a refused request does not reach the connection`() {
    LinkedDeviceRequests.applies = { true }
    val webSocket = SignalWebSocket.AuthenticatedWebSocket({ error("connected") }, { true }, { }, 1000)

    val result = NetworkResult.fromWebSocketRequest(webSocket, WebSocketRequestMessage(verb = "DELETE", path = "/v1/accounts/me"))

    assertTrue(result is NetworkResult.StatusCodeError<*> && result.code == LinkedDeviceRequests.REFUSED)
  }

  /** The production build talks to the server through libsignal, not through OkHttp. */
  @Test
  fun `libsignal gets only what a linked device may send`() {
    for (identified in listOf(true, false)) {
      LinkedDeviceRequests.applies = { true }
      val sent = mutableListOf<String>()
      val webSocket = webSocketOfLibSignal(identified, sent)
      val answers = (ofTheAccount + ofTheDevice).associateWith { request ->
        val (method, path) = request.split(" ")
        webSocket.request(WebSocketRequestMessage(verb = method, path = path)).blockingGet().status
      }
      assertEquals(ofTheDevice, sent)
      assertEquals(ofTheAccount, answers.filterValues { it == LinkedDeviceRequests.REFUSED }.keys.toList())

      sent.clear()
      LinkedDeviceRequests.applies = { false }
      webSocket.request(WebSocketRequestMessage(verb = "PUT", path = "/v1/profile"), 5.seconds).blockingGet()
      assertEquals("the primary device may", listOf("PUT /v1/profile"), sent)

      sent.clear()
      LinkedDeviceRequests.applies = { true }
      webSocket.request(WebSocketRequestMessage(verb = "PUT", path = "/v1/profile"), 5.seconds).blockingGet()
      assertEquals(emptyList<String>(), sent)
    }
  }

  /** Suspending requests have a way of their own to the connection. */
  @Test
  fun `suspending requests are refused too`() = runTest {
    for (identified in listOf(true, false)) {
      LinkedDeviceRequests.applies = { true }
      val sent = mutableListOf<String>()
      val webSocket = webSocketOfLibSignal(identified, sent)

      val refused = webSocket.requestSuspend(WebSocketRequestMessage(verb = "PUT", path = "/v1/profile"))
      val allowed = webSocket.requestSuspend(WebSocketRequestMessage(verb = "GET", path = "/v1/devices"))

      assertEquals(LinkedDeviceRequests.REFUSED, refused.status)
      assertEquals(200, allowed.status)
      assertEquals(listOf("GET /v1/devices"), sent)
    }
  }

  @Test
  fun `a typed call for the primary device is not made`() = runTest {
    LinkedDeviceRequests.applies = { true }
    val neverConnected = WebSocketFactory { error("connected") }
    val auth = SignalWebSocket.AuthenticatedWebSocket(neverConnected, { true }, { }, 1000)
    val unauth = SignalWebSocket.UnauthenticatedWebSocket(neverConnected, { true }, { }, 1000)

    val results: List<RequestResult<Unit, BadRequestError>> = listOf(
      auth.runCatchingOnPrimaryDevice("test") { error("called") },
      unauth.runCatchingOnPrimaryDevice("test") { error("called") }
    )

    for (result in results) {
      assertTrue((result as RequestResult.RetryableNetworkError).networkError is PrimaryDeviceOnlyException)
    }
  }

  private fun webSocketOfLibSignal(identified: Boolean, sent: MutableList<String>): SignalWebSocket {
    fun <T : ChatConnection> connected(chat: T): CompletableFuture<T> {
      every { chat.start() } returns Unit
      every { chat.info() } returns mockk(relaxed = true)
      every { chat.send(any()) } answers {
        sent += firstArg<ChatConnection.Request>().run { "${method()} ${pathAndQuery()}" }
        CompletableFuture<ChatConnection.Response>().apply { complete(ChatConnection.Response(200, "", emptyMap(), ByteArray(0))) }
      }
      return CompletableFuture<T>().apply { complete(chat) }
    }

    val network = mockk<Network>()
    every { network.connectAuthChat(any(), any(), any(), any<ChatConnectionListener>()) } returns connected(mockk<AuthenticatedChatConnection>())
    every { network.connectUnauthChat(any<ChatConnectionListener>()) } returns connected(mockk<UnauthenticatedChatConnection>())

    val credentials = StaticCredentialsProvider(ACI.from(UUID.fromString(id)), null, null, 2, "password")
    val factory = WebSocketFactory { LibSignalChatConnection("test", network, credentials.takeIf { identified }, true, mockk(relaxed = true)) }
    return if (identified) {
      SignalWebSocket.AuthenticatedWebSocket(factory, { true }, { }, 60_000)
    } else {
      SignalWebSocket.UnauthenticatedWebSocket(factory, { true }, { }, 60_000)
    }
  }

  @Test
  fun `the server for the key of the backup is not asked`() {
    LinkedDeviceRequests.applies = { true }
    val auth = AuthCredentials.create("name", "password")
    val network = mockk<Network>()
    val backupKey = MessageBackupKey(ByteArray(32))

    val stored = SvrBApi(network).store(auth, backupKey, ByteArray(0))
    val restored = SvrBApi(network).restore(auth, backupKey, ByteArray(0))

    assertTrue(stored is SvrBApi.StoreResult.SvrError)
    assertTrue(restored is SvrBApi.RestoreResult.SvrError)
    confirmVerified(network)
  }
}
