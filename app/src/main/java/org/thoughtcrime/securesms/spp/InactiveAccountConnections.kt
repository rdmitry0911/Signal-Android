/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.signal.core.util.ServiceUtil
import org.signal.core.util.logging.Log
import org.signal.network.websocket.WebSocketMessage
import org.signal.network.websocket.WebSocketRequestMessage
import org.signal.network.websocket.WebSocketResponseMessage
import org.thoughtcrime.securesms.messages.IncomingMessageObserver
import org.signal.core.util.SafeForegroundService
import org.thoughtcrime.securesms.util.AlarmSleepTimer
import org.thoughtcrime.securesms.util.WakeLockUtil
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * One connection for each account that is not open, for as long as the app runs, so that messages and calls
 * of every account arrive at once. The server sends what it has, and everything else as it comes.
 */
object InactiveAccountConnections {

  private val TAG = Log.tag(InactiveAccountConnections::class)

  // As in SignalWebSocketHealthMonitor while the app is in the background.
  private val KEEP_ALIVE_INTERVAL = 60.seconds.inWholeMilliseconds
  private val MAX_RETRY_DELAY = 60.seconds.inWholeMilliseconds

  // Enough for the plugin to say what arrived. Without it the device can fall asleep in between.
  private val WAKE_LOCK_TIMEOUT = 15.seconds.inWholeMilliseconds
  private const val QUIET_MS = 150L

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val connections = HashMap<String, Connection>()
  private var isWatchingNetwork = false

  /** Connects every account that is not open, and only those. Safe to call at any time. */
  @Synchronized
  fun update(context: Context) {
    val accounts = AccountContextManager.getInactiveAccounts(context).associateBy { AccountContextManager.aciHash(it.aci) }
    (connections.keys - accounts.keys).forEach { connections.remove(it)?.stop() }
    accounts.forEach { (id, account) ->
      val connection = connections[id]
      if (connection?.isRunning != true || connection.account != account) {
        connection?.stop()
        connections[id] = Connection(context.applicationContext, id, account).also { it.start() }
      }
    }
    if (accounts.isEmpty()) return

    watchNetwork(context)
    // The process has to go on without a window, as for users without push.
    if (!SafeForegroundService.start(context, IncomingMessageObserver.ForegroundService::class.java)) {
      Log.w(TAG, "Unable to start the foreground service")
    }
  }

  /** Until each account has what waited for it on the server, or cannot be connected. */
  suspend fun awaitCaughtUp() {
    val waiting = synchronized(this) { connections.values.toList() }
    waiting.forEach { it.caughtUp.await() }
  }

  private fun watchNetwork(context: Context) {
    if (isWatchingNetwork) return
    isWatchingNetwork = true
    ServiceUtil.getConnectivityManager(context).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        synchronized(this@InactiveAccountConnections) { connections.values.toList() }.forEach { it.retryNow() }
      }
    })
  }

  private class Connection(private val context: Context, private val id: String, val account: AccountContextManager.AccountCredentials) {
    private val retry = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    /** Also completed when there is nothing to wait for. */
    @Volatile
    var caughtUp = CompletableDeferred<Unit>()
      private set

    val isRunning: Boolean get() = job?.isActive == true

    fun start() {
      job = scope.launch {
        try {
          keep()
        } catch (e: Exception) {
          Log.w(TAG, "$id: stopped", e)
        } finally {
          caughtUp.complete(Unit)
        }
      }
    }

    fun stop() {
      job?.cancel()
    }

    fun retryNow() {
      retry.trySend(Unit)
    }

    private suspend fun keep() {
      var delay = 1_000L
      while (true) {
        val started = SystemClock.elapsedRealtime()
        val end = Socket(context, id, account) { caughtUp.complete(Unit) }.run()
        coroutineContext.ensureActive()
        caughtUp.complete(Unit)
        when (end) {
          // Linked again or deleted: update() starts a new one.
          End.NOT_AUTHORIZED, End.DELETED -> {
            Log.i(TAG, "$id: $end")
            return
          }
          End.LOST -> Unit
        }
        if (SystemClock.elapsedRealtime() - started > MAX_RETRY_DELAY) delay = 1_000L
        withTimeoutOrNull(delay) { retry.receive() }
        delay = (delay * 2).coerceAtMost(MAX_RETRY_DELAY)
      }
    }
  }

  private enum class End { LOST, NOT_AUTHORIZED, DELETED }

  private class Socket(
    private val context: Context,
    private val id: String,
    private val account: AccountContextManager.AccountCredentials,
    private val onCaughtUp: () -> Unit
  ) : WebSocketListener() {

    private val queue = LinkedBlockingQueue<WebSocketRequestMessage>()

    @Volatile
    private var end: End? = null

    @Volatile
    private var lastReceived = SystemClock.elapsedRealtime()

    suspend fun run(): End {
      val server = ProfileServer(account)
      val request = server.request("/v1/websocket/")
        // The server deletes stories otherwise.
        .header("X-Signal-Receive-Stories", "true")
        .build()
      val socket = server.client.newWebSocket(request, this)
      val keepAlive = Thread({ keepAlive(socket) }, "inactive-account-keep-alive").apply { start() }
      try {
        return runInterruptible { receive(socket) }
      } finally {
        end = end ?: End.LOST
        keepAlive.interrupt()
        socket.cancel()
        server.close()
      }
    }

    private fun receive(socket: WebSocket): End {
      val session = InactiveAccountDrainer.newSession(context)
      var isNews = false
      while (true) {
        val message = queue.poll(if (isNews) QUIET_MS else 1_000, TimeUnit.MILLISECONDS)
        if (message == null || message === STOP) {
          if (isNews) {
            isNews = false
            PluginSystem.notifyAllPluginsOnWake(context, "push")
          }
          if (message == null) continue
          return end ?: End.LOST
        }

        val body = message.body?.toByteArray()
        if (message.path == "/api/v1/message" && body != null && body.isNotEmpty()) {
          // Stored before it is confirmed: then the server deletes it.
          if (!session.store(id, body)) return End.DELETED
          isNews = true
        }
        confirm(socket, message)
        if (message.path == "/api/v1/queue/empty") onCaughtUp()
      }
    }

    private fun keepAlive(socket: WebSocket) {
      val timer = AlarmSleepTimer(context)
      var sent = 0L
      while (end == null) {
        timer.sleep(KEEP_ALIVE_INTERVAL)
        if (end != null) return
        if (sent != 0L && lastReceived < sent) {
          Log.i(TAG, "$id: no answer to the last keep-alive")
          socket.cancel()
          return
        }
        sent = SystemClock.elapsedRealtime()
        val request = WebSocketRequestMessage(verb = "GET", path = "/v1/keepalive", id = System.currentTimeMillis())
        socket.send(WebSocketMessage(type = WebSocketMessage.Type.REQUEST, request = request).encode().toByteString())
      }
    }

    private fun confirm(socket: WebSocket, request: WebSocketRequestMessage) {
      val response = WebSocketResponseMessage(id = request.id, status = 200, message = "OK")
      socket.send(WebSocketMessage(type = WebSocketMessage.Type.RESPONSE, response = response).encode().toByteString())
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
      Log.i(TAG, "$id: connected")
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
      lastReceived = SystemClock.elapsedRealtime()
      try {
        WebSocketMessage.ADAPTER.decode(bytes).request?.let {
          WakeLockUtil.acquire(context, PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TIMEOUT, "inactiveAccount")
          queue.offer(it)
        }
      } catch (e: Exception) {
        Log.w(TAG, "$id: not a message of the server", e)
      }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
      Log.i(TAG, "$id: connection lost, ${response?.code ?: t.javaClass.simpleName}")
      stop(if (response?.code == 401 || response?.code == 403) End.NOT_AUTHORIZED else End.LOST)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
      Log.i(TAG, "$id: closed by the server, $code")
      webSocket.close(1000, null)
      stop(End.LOST)
    }

    private fun stop(why: End) {
      if (end == null) end = why
      queue.offer(STOP)
    }
  }

  private val STOP = WebSocketRequestMessage(verb = "STOP", path = "/stop")
}
