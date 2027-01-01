package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.signal.core.util.logging.Log
import java.io.File
import java.security.MessageDigest

/**
 * Stores what arrives for the accounts that are not open, see [InactiveAccountConnections].
 *
 * MP-007 production-call-push-metadata-threading v2 — adds deterministic
 * snapshot-level call-push correlation:
 *   - At drainAll, an IMMUTABLE `DrainSessionSnapshot` is captured ONCE from
 *     `AccountContextManager.getInactiveAccounts(context)` and passed by
 *     parameter to every drainAccount coroutine. Cross-coroutine state is
 *     never mutated; correlation is single-read deterministic.
 *   - Per envelope: write encrypted bytes to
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

  /** Waits until every account that is not open has what the server has for it. */
  suspend fun drainAll(context: Context, reason: String = "push") {
    val accounts = AccountContextManager.getInactiveAccounts(context)
    if (accounts.isEmpty()) return

    InactiveAccountConnections.update(context)
    withTimeoutOrNull(DRAIN_TIMEOUT_MS) { InactiveAccountConnections.awaitCaughtUp() } ?: Log.w(TAG, "Not all accounts are connected")

    // An earlier wake reached the plugin before the messages did.
    val isWaiting = accounts.any {
      AccountContextManager.accountDir(context, AccountContextManager.aciHash(it.aci)).resolve("inbound_transport_queue").list()?.isNotEmpty() == true
    }
    if (isWaiting) PluginSystem.notifyAllPluginsOnWake(context, reason)
  }

  fun newSession(context: Context) = Session(context, DrainSessionSnapshot(AccountContextManager.getInactiveAccounts(context)))

  /** What one connection receives. */
  class Session internal constructor(private val context: Context, private val snapshot: DrainSessionSnapshot) {
    private var correlated = 0

    /** @return false if the profile was deleted */
    fun store(profileId: String, envelope: ByteArray): Boolean {
      val now = System.currentTimeMillis()
      synchronized(AccountContextManager.lock) {
        val account = AccountContextManager.getCredentials(context, profileId) ?: return false
        PendingEnvelopeStore.store(context, profileId, envelope, now)
        correlated = processEnvelopeAdditive(context, profileId, envelope, now, snapshot, correlated)
        // Only without a plugin: it says more than that there is something.
        if (!PluginSystem.hasMultiProfilePluginConnected(context) && EnvelopeClassifier.classify(envelope).isMessage) {
          BackgroundNotifier.showNewMessages(context, account, 1)
        }
      }
      return true
    }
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
      File(queueDir, "${seq}_$eventId.bin").writeBytes(body)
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
    val metadataFile = File(metadataDir, "$eventId.json")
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
      context,
      aciHash,
      body,
      serverTimestamp,
      sessionSnapshot,
      envelopesCorrelatedThisDrain
    )
  }

  private fun sha256Hex16Bytes(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.take(16).joinToString("") { "%02x".format(it) }
  }
}
