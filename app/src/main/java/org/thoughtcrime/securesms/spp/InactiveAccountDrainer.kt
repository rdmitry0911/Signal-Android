package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.whispersystems.signalservice.internal.websocket.WebSocketMessage
import org.whispersystems.signalservice.internal.websocket.WebSocketRequestMessage
import org.whispersystems.signalservice.internal.websocket.WebSocketResponseMessage
import java.io.File
import java.security.MessageDigest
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
 *
 * MP-007 production-call-push-metadata-threading v2 — adds deterministic
 * snapshot-level call-push correlation:
 *   - At drainAll, an IMMUTABLE `DrainSessionSnapshot` is captured ONCE from
 *     `AccountContextManager.getInactiveAccounts(context)` and passed by
 *     parameter to every drainAccount coroutine. Cross-coroutine state is
 *     never mutated; correlation is single-read deterministic.
 *   - In drainAccount, per-envelope: write encrypted bytes to
 *     `<accountDir(aciHash)>/inbound_transport_queue/<seq>_<eventId>.bin`
 *     UNCONDITIONALLY (so drainProfileTransport can classify either as
 *     call_offer when companion metadata is also written, OR fall through
 *     to message). When `sessionSnapshot.callPushCorrelationEligible` AND
 *     `envelopesCorrelatedThisDrain == 0` AND exactly one in-TTL provisional
 *     in `<filesDir>/spp_call_push_provisional/`, atomic-consume the
 *     provisional and write the 6-field companion metadata to
 *     `<accountDir(aciHash)>/pending_metadata/<eventId>.json`. Else REFUSE
 *     deterministically (no metadata write; no wrong-profile ringing).
 *   - BackgroundNotifier.showNewMessages is GATED behind
 *     PluginSystem.hasMultiProfilePluginConnected(context). The legacy
 *     BackgroundNotifier.showIncomingCall + the `urgent && isMessage`
 *     hasCallOffer heuristic are REMOVED (the plugin owns call-offer
 *     dispatch via drainProfileTransport's call_offer typed event when
 *     companion metadata is present).
 */
object InactiveAccountDrainer {

  private val TAG = Log.tag(InactiveAccountDrainer::class)
  private const val DRAIN_TIMEOUT_MS = 10_000L
  private const val READ_TIMEOUT_MS = 3_000L
  // MP-007 production-call-push-metadata-threading — TTL for in-flight FCM
  // call-push provisionals. Matches plan §1.4.1 / contract v4 §4.
  private const val PROVISIONAL_TTL_MS = 5L * 60L * 1000L

  /**
   * MP-007 production-call-push-metadata-threading v2 — IMMUTABLE per-drain-
   * session snapshot. Created ONCE at the top of drainAll BEFORE any
   * per-account drainAccount coroutine launches. Passed by parameter (NOT a
   * shared mutable field) to each drainAccount; coroutines share NO mutable
   * state via this object. `callPushCorrelationEligible` enforces the v4
   * contract's load-bearing CONSERVATIVE-REFUSE invariant deterministically:
   * call-push provisional correlation can only proceed when EXACTLY ONE
   * inactive account participates in the drain session. Under any other
   * snapshot size, correlation refuses for every envelope of every account.
   */
  internal data class DrainSessionSnapshot(
    val accountsSnapshot: List<AccountContextManager.AccountCredentials>
  ) {
    val callPushCorrelationEligible: Boolean = accountsSnapshot.size == 1
  }

  // The server keeps only one connection per device, so two drains would interrupt each other.
  private val drainMutex = Mutex()

  suspend fun drainAll(context: Context, reason: String = "push") = drainMutex.withLock {
    val accounts = AccountContextManager.getInactiveAccounts(context)
    if (accounts.isEmpty()) return@withLock

    // MP-007 production-call-push-metadata-threading v2 — capture the
    // immutable session snapshot once BEFORE any drainAccount coroutine
    // launches. Every coroutine sees the same fully-populated snapshot at
    // correlation time → deterministic, race-free.
    val sessionSnapshot = DrainSessionSnapshot(accountsSnapshot = accounts)
    Log.i(TAG, "drainAll: snapshot_size=${sessionSnapshot.accountsSnapshot.size} callPushCorrelationEligible=${sessionSnapshot.callPushCorrelationEligible}")

    val stored = coroutineScope {
      accounts.map { account ->
        async(Dispatchers.IO) {
          try {
            drainAccount(context, account, sessionSnapshot)
          } catch (e: Exception) {
            Log.w(TAG, "Failed to drain ${AccountContextManager.aciHash(account.aci)}", e)
          }
          AccountContextManager.accountDir(context, AccountContextManager.aciHash(account.aci))
            .resolve("inbound_transport_queue").list()?.isNotEmpty() == true
        }
      }.awaitAll().any { it }
    }

    // An earlier wake reached the plugin before the messages did.
    if (stored) {
      PluginSystem.notifyAllPluginsOnWake(context, reason)
    }
  }

  private suspend fun drainAccount(
    context: Context,
    account: AccountContextManager.AccountCredentials,
    sessionSnapshot: DrainSessionSnapshot
  ) {
    val aciHash = AccountContextManager.aciHash(account.aci)
    // MP-007 production-call-push-metadata-threading v2 — per-coroutine
    // sequential counter; NON-shared local state. Multiple envelopes within
    // one drainAccount session can only correlate the FIRST one against the
    // provisional (Case E gate); subsequent envelopes refuse.
    var envelopesCorrelatedThisDrain = 0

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

    try {
      val connected = java.util.concurrent.CountDownLatch(1)

      ws = client.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
          Log.i(TAG, "Connected to drain $aciHash")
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
          Log.w(TAG, "WebSocket failure for $aciHash", t)
          connected.countDown()
          incomingQueue.offer(POISON_PILL)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
          incomingQueue.offer(POISON_PILL)
        }
      })

      // Wait for connection
      if (!connected.await(10, TimeUnit.SECONDS)) {
        Log.w(TAG, "Timeout connecting to drain $aciHash")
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
        val stored = synchronized(AccountContextManager.lock) {
          AccountContextManager.getCredentials(context, aciHash) != null && run {
            PendingEnvelopeStore.store(context, aciHash, body, serverTimestamp)
            true
          }
        }
        if (!stored) {
          Log.i(TAG, "Stopped the drain of $aciHash: it was deleted")
          break
        }

        // MP-007 production-call-push-metadata-threading v2 — per-envelope
        // additive: write to inbound_transport_queue (always); attempt
        // call-push correlation only under deterministic snapshot + sequential
        // gates; updates per-coroutine counter on success.
        envelopesCorrelatedThisDrain = synchronized(AccountContextManager.lock) {
          if (AccountContextManager.getCredentials(context, aciHash) == null) return@synchronized envelopesCorrelatedThisDrain
          processEnvelopeAdditive(
            context, aciHash, body, serverTimestamp,
            sessionSnapshot, envelopesCorrelatedThisDrain
          )
        }

        // Classify for notifications (urgent && isMessage hasCallOffer
        // heuristic REMOVED per v2 plan B.3 — the plugin now owns
        // call-offer dispatch via drainProfileTransport's call_offer typed
        // event when companion metadata is present).
        val header = EnvelopeClassifier.classify(body)
        if (header.isMessage) messageCount++

        // ACK the envelope
        sendAck(ws, msg)
      }
    } finally {
      ws?.close(1000, "drain complete")
      client.dispatcher.executorService.shutdown()
    }

    // Show notifications. MP-007 v2 plan §B.3: gate behind plugin presence so
    // the legacy donor-side fallback only fires when the multi-profile plugin
    // is NOT connected (the plugin owns its own showNotification dispatch via
    // drainProfileTransport's typed events when present).
    if (!PluginSystem.hasMultiProfilePluginConnected(context)) {
      if (messageCount > 0) {
        BackgroundNotifier.showNewMessages(context, account, messageCount)
        Log.i(TAG, "Drained $messageCount message(s) for $aciHash (legacy fallback)")
      }
    }
    // BackgroundNotifier.showIncomingCall REMOVED entirely per v2 §B.3.
  }

  /**
   * MP-007 production-call-push-metadata-threading v2 — per-envelope additive
   * step. Writes envelope bytes to `<accountDir(aciHash)>/inbound_transport_queue/`
   * UNCONDITIONALLY. Attempts call-push correlation only under the
   * deterministic snapshot-level rule:
   *   (a) `sessionSnapshot.callPushCorrelationEligible` (exactly one inactive
   *       account in the drain session) AND
   *   (b) `envelopesCorrelatedThisDrain == 0` (Case E sequential gate) AND
   *   (c) exactly one matching unconsumed FCM call-push provisional within
   *       the 5-minute TTL in `<filesDir>/spp_call_push_provisional/` AND
   *   (d) atomic `renameTo(consumed)` succeeds.
   * On all four gates passing, writes the 6-field companion metadata to
   * `<accountDir(aciHash)>/pending_metadata/<eventId>.json` and returns
   * `envelopesCorrelatedThisDrain + 1`. On any gate REFUSING, returns
   * `envelopesCorrelatedThisDrain` UNCHANGED (no metadata write).
   */
  private fun processEnvelopeAdditive(
    context: Context,
    aciHash: String,
    body: ByteArray,
    serverTimestamp: Long,
    sessionSnapshot: DrainSessionSnapshot,
    envelopesCorrelatedThisDrain: Int
  ): Int {
    val eventId = sha256Hex16Bytes(body)

    // Step 1: ALWAYS write envelope bytes to inbound_transport_queue/.
    val accountDir = AccountContextManager.accountDir(context, aciHash)
    val queueDir = File(accountDir, "inbound_transport_queue").apply { mkdirs() }
    val seq = System.currentTimeMillis()
    try {
      File(queueDir, "${seq}_${eventId}.bin").writeBytes(body)
    } catch (e: Exception) {
      Log.w(TAG, "drainAccount: inbound_transport_queue write failed aciHash=$aciHash eventId=$eventId", e)
    }

    // Step 2: snapshot-level eligibility gate (deterministic v2 rule).
    if (!sessionSnapshot.callPushCorrelationEligible) {
      Log.i(TAG, "drainAccount: aciHash=$aciHash eventId=$eventId correlation_refused=ambiguous_account_snapshot snapshot_size=${sessionSnapshot.accountsSnapshot.size}")
      return envelopesCorrelatedThisDrain
    }

    // Step 3: per-coroutine sequential gate (Case E).
    if (envelopesCorrelatedThisDrain > 0) {
      Log.i(TAG, "drainAccount: aciHash=$aciHash eventId=$eventId correlation_refused=case_e_multiple_envelopes_in_drain envelope_index=${envelopesCorrelatedThisDrain + 1}")
      return envelopesCorrelatedThisDrain
    }

    // Step 4: enumerate matching in-TTL unconsumed provisionals.
    val provisionalDir = File(context.filesDir, "spp_call_push_provisional")
    val consumedDir = File(context.filesDir, "spp_call_push_provisional_consumed").apply { mkdirs() }
    val now = System.currentTimeMillis()
    val matching: List<File> = if (provisionalDir.isDirectory) {
      provisionalDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.filter { f ->
        try {
          val obj = JSONObject(f.readText())
          val ts = obj.optLong("provisional_created_ts", 0L)
          val priority = obj.optString("priority", "")
          val channel = obj.optString("channel", "")
          val dataType = obj.optString("data_type", "")
          val isCallPush = priority == "voip" || channel == "signal_call_channel" || dataType == "call"
          val inTtl = ts > 0 && (now - ts) <= PROVISIONAL_TTL_MS
          isCallPush && inTtl
        } catch (_: Exception) { false }
      } ?: emptyList()
    } else emptyList()

    if (matching.size != 1) {
      Log.i(TAG, "drainAccount: aciHash=$aciHash eventId=$eventId correlation_refused=case_c_or_d_provisional_count matching_count=${matching.size}")
      return envelopesCorrelatedThisDrain
    }

    // Step 5: atomic consume.
    val provisionalFile = matching.first()
    val consumedFile = File(consumedDir, provisionalFile.name)
    val renamed = try { provisionalFile.renameTo(consumedFile) } catch (_: Exception) { false }
    if (!renamed) {
      Log.i(TAG, "drainAccount: aciHash=$aciHash eventId=$eventId correlation_refused=provisional_consumed_or_expired")
      return envelopesCorrelatedThisDrain
    }

    // Step 6: write companion metadata (6-field schema per v2 §1.4.2).
    val provisionalObj = try { JSONObject(consumedFile.readText()) } catch (_: Exception) { JSONObject() }
    val priority = provisionalObj.optString("priority", "")
    val channel = provisionalObj.optString("channel", "")
    val fcmMessageId = provisionalObj.optString("fcm_message_id", "")
    val header = try { EnvelopeClassifier.classify(body) } catch (_: Exception) { null }
    val sourceUuid = header?.sourceServiceId ?: ""

    val metadataDir = File(accountDir, "pending_metadata").apply { mkdirs() }
    val metadataFile = File(metadataDir, "${eventId}.json")
    val metadataJson = JSONObject().apply {
      put("event_id", eventId)
      put("priority", priority)
      put("channel", channel)
      put("call_offer_id", eventId)
      put("source_uuid", sourceUuid)
      put("server_timestamp", serverTimestamp)
    }
    try {
      metadataFile.writeText(metadataJson.toString())
      Log.i(TAG, "drainAccount: aciHash=$aciHash eventId=$eventId correlation_success call_offer_id=$eventId fcm_message_id=$fcmMessageId")
    } catch (e: Exception) {
      Log.w(TAG, "drainAccount: companion metadata write failed aciHash=$aciHash eventId=$eventId", e)
      return envelopesCorrelatedThisDrain
    }

    return envelopesCorrelatedThisDrain + 1
  }

  /**
   * MP-007 production-call-push-metadata-threading v2 — extracted-for-test
   * entry that exercises the SAME private `processEnvelopeAdditive` helper
   * the production drainAccount body invokes. Reads the session snapshot
   * from the SAME `AccountContextManager.getInactiveAccounts(context)`
   * source production drainAll reads.
   *
   * Returns the updated `envelopesCorrelatedThisDrain` counter so the
   * verifier can simulate the Case E sequential gate by passing the
   * previous return value as the next call's input counter (sub-case 7).
   */
  @androidx.annotation.VisibleForTesting
  internal fun processEnvelopeForTest(
    context: Context,
    aciHash: String,
    body: ByteArray,
    serverTimestamp: Long,
    envelopesCorrelatedThisDrain: Int = 0
  ): Int {
    val accounts = AccountContextManager.getInactiveAccounts(context)
    val sessionSnapshot = DrainSessionSnapshot(accountsSnapshot = accounts)
    Log.i(TAG, "processEnvelopeForTest: snapshot_size=${sessionSnapshot.accountsSnapshot.size} callPushCorrelationEligible=${sessionSnapshot.callPushCorrelationEligible} aciHash=$aciHash envelopesCorrelatedThisDrain=$envelopesCorrelatedThisDrain")
    PendingEnvelopeStore.store(context, aciHash, body, serverTimestamp)
    return processEnvelopeAdditive(
      context, aciHash, body, serverTimestamp, sessionSnapshot, envelopesCorrelatedThisDrain
    )
  }

  private fun sha256Hex16Bytes(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.take(16).joinToString("") { "%02x".format(it) }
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
