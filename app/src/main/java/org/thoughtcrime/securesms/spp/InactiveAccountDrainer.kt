package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.whispersystems.signalservice.internal.websocket.WebSocketMessage
import org.whispersystems.signalservice.internal.websocket.WebSocketRequestMessage
import org.whispersystems.signalservice.internal.websocket.WebSocketResponseMessage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Drains pending messages for inactive accounts via temporary WebSocket connections.
 *
 * Called from FcmFetchManager after the active account has been drained.
 * For each inactive account:
 *   1. Connect WebSocket with account's credentials
 *   2. Read all pending envelopes
 *   3. Store raw bytes in pending/ directory BEFORE ACK
 *   4. ACK each envelope
 *   5. Disconnect
 *   6. Show notification if messages received
 */
object InactiveAccountDrainer {

  private val TAG = Log.tag(InactiveAccountDrainer::class)
  private const val DRAIN_TIMEOUT_MS = 10_000L
  private const val READ_TIMEOUT_MS = 3_000L

  suspend fun drainAll(context: Context) {
    val accounts = AccountContextManager.getInactiveAccounts(context)
    if (accounts.isEmpty()) return

    Log.i(TAG, "Draining ${accounts.size} inactive account(s)")

    coroutineScope {
      accounts.map { account ->
        async(Dispatchers.IO) {
          try {
            drainAccount(context, account)
          } catch (e: Exception) {
            Log.w(TAG, "Failed to drain ${account.e164}", e)
          }
        }
      }.awaitAll()
    }
  }

  private suspend fun drainAccount(context: Context, account: AccountContextManager.AccountCredentials) {
    val aciHash = AccountContextManager.aciHash(account.aci)
    val serviceUrl = getServiceUrl()
    if (serviceUrl == null) {
      Log.w(TAG, "No service URL available for drain")
      return
    }

    val wsUrl = serviceUrl.replace("https://", "wss://").replace("http://", "ws://") +
      "/v1/websocket/?login=${account.aci}.${account.deviceId}&password=${account.password}"

    val incomingQueue = LinkedBlockingQueue<WebSocketRequestMessage>()
    val client = OkHttpClient.Builder()
      .readTimeout(30, TimeUnit.SECONDS)
      .connectTimeout(15, TimeUnit.SECONDS)
      .build()

    val request = Request.Builder()
      .url(wsUrl)
      .addHeader("Authorization", Credentials.basic(
        "${account.aci}.${account.deviceId}",
        account.password
      ))
      .build()

    var ws: WebSocket? = null
    var messageCount = 0
    var hasCallOffer = false

    try {
      val connected = java.util.concurrent.CountDownLatch(1)

      ws = client.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
          Log.i(TAG, "Connected to drain ${account.e164}")
          connected.countDown()
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
          try {
            val message = WebSocketMessage.ADAPTER.decode(bytes.toByteArray())
            if (message.type == WebSocketMessage.Type.REQUEST && message.request != null) {
              incomingQueue.offer(message.request!!)
            }
          } catch (e: Exception) {
            Log.w(TAG, "Failed to parse WebSocket message", e)
          }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          Log.w(TAG, "WebSocket failure for ${account.e164}", t)
          connected.countDown()
          incomingQueue.offer(POISON_PILL)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
          incomingQueue.offer(POISON_PILL)
        }
      })

      // Wait for connection
      if (!connected.await(10, TimeUnit.SECONDS)) {
        Log.w(TAG, "Timeout connecting to drain ${account.e164}")
        return
      }

      // Read envelopes until timeout
      val deadline = System.currentTimeMillis() + DRAIN_TIMEOUT_MS
      while (System.currentTimeMillis() < deadline) {
        val msg = incomingQueue.poll(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS) ?: break
        if (msg === POISON_PILL) break

        // Extract envelope from request body
        val body = msg.body?.toByteArray() ?: continue
        if (body.isEmpty()) continue

        // Store BEFORE ACK (crash safety)
        val serverTimestamp = System.currentTimeMillis()
        PendingEnvelopeStore.store(context, aciHash, body, serverTimestamp)

        // Classify for notifications
        val header = EnvelopeClassifier.classify(body)
        if (header.isMessage) messageCount++
        if (header.urgent && header.isMessage) hasCallOffer = true

        // ACK the envelope
        sendAck(ws, msg)
      }
    } finally {
      ws?.close(1000, "drain complete")
      client.dispatcher.executorService.shutdown()
    }

    // Show notifications
    if (messageCount > 0) {
      BackgroundNotifier.showNewMessages(context, account, messageCount)
      Log.i(TAG, "Drained $messageCount message(s) for ${account.e164}")
    }
    if (hasCallOffer) {
      BackgroundNotifier.showIncomingCall(context, account)
    }
  }

  private fun sendAck(ws: WebSocket, request: WebSocketRequestMessage) {
    val response = WebSocketMessage(
      type = WebSocketMessage.Type.RESPONSE,
      response = WebSocketResponseMessage(
        id = request.id,
        status = 200,
        message = "OK"
      )
    )
    ws.send(ByteString.of(*response.encode()))
  }

  private fun getServiceUrl(): String? {
    return try {
      val urls = AppDependencies.signalServiceNetworkAccess.getConfiguration().signalServiceUrls
      urls.firstOrNull()?.url
    } catch (e: Exception) {
      Log.w(TAG, "Failed to get service URL", e)
      null
    }
  }

  /** Sentinel value to signal end of queue. */
  private val POISON_PILL = WebSocketRequestMessage(
    verb = "POISON",
    path = "/poison"
  )
}
