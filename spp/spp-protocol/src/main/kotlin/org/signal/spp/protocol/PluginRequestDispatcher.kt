package org.signal.spp.protocol

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Pure-Kotlin JSON-RPC dispatcher for plugin → donor
 * signal-namespace requests with built-in MP-011 capability
 * gating. Used by Android `PluginHostBinder.sendMessage`
 * (ANDROID_UI_E2E_001 A4c.1 v3 host authorization layer).
 *
 * Why a separate object: exposing the full
 * parse → gate → dispatch → encode pipeline as pure Kotlin
 * (no Android AIDL stubs) lets unit tests in this module
 * exercise the EXACT boundary `PluginHostBinder.sendMessage`
 * uses — request parsing, capability gating, handler
 * invocation, JSON-RPC error encoding — without needing the
 * Android instrumentation test runner. Per audit decision
 * `commit-approval/decisions/COMMIT_DECISION_req_20260501T185300Z_android_ui_e2e_a4c_1_plugin_link_ui_v2.md`
 * finding #1: "no test sends JSON-RPC through
 * `PluginHostBinder.sendMessage`; no test asserts the denied
 * path returns -32001 and leaves the fake handler uncalled".
 *
 * Wire shape:
 * - input: JSON-RPC 2.0 request string
 * - output: JSON-RPC 2.0 response string (success XOR error)
 * - canonical error codes:
 *   - -32001 capability-denied (per
 *     [SignalCapabilityGate.ERROR_CAPABILITY_DENIED])
 *   - -32603 internal handler error
 *   - -32700 JSON-RPC parse error
 */
object PluginRequestDispatcher {

  /**
   * Pure-Kotlin handler interface — receives an approved
   * method/params pair AFTER capability check passes. Mirrors
   * the spp-host `SignalHandlers.handle(...)` contract but
   * without depending on spp-host (so spp-protocol stays
   * Android-free).
   */
  fun interface Handler {
    suspend fun handle(method: String, params: JsonElement?): JsonElement
  }

  private val json: Json = Json { encodeDefaults = false }

  /**
   * Dispatch one JSON-RPC request synchronously (uses
   * `runBlocking` internally; safe in AIDL `Stub.sendMessage`
   * context which is already off the main thread).
   *
   * Behaviour contract (asserted by
   * `PluginRequestDispatcherTest`):
   *
   * - parse failure → JSON-RPC error -32700 (id=0); handler
   *   never invoked.
   * - capability denied → JSON-RPC error -32001 with message
   *   `"Method '<method>' not approved for plugin '<pluginId>'"`;
   *   handler never invoked.
   * - capability allowed AND handler returns a value →
   *   JSON-RPC success result.
   * - capability allowed AND handler throws → JSON-RPC error
   *   -32603 carrying the exception message.
   * - id, method, params propagation: the response.id matches
   *   request.id; the handler receives request.method and
   *   request.params verbatim.
   */
  fun dispatchBlocking(
    jsonRpcMessage: String,
    pluginId: String,
    approvedMethods: Set<String>,
    handler: Handler,
    // SPP grant-model extension (closure
    // rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
    // v4 §1.5.11): optional lookup that returns the denial reason for a
    // denied capability so the response can carry the deterministic
    // additive `data` payload (`method` + `required_capability` + `reason`)
    // the L3 verifier's Case 4 JSON-RPC-error schema asserts. Defaults to
    // a null-returning lookup which preserves the legacy error shape (no
    // `data` field) for callers that don't supply it.
    denialReasonLookup: (capability: String) -> String? = { null }
  ): String {
    return try {
      val request = json.decodeFromString<JsonRpcRequest>(jsonRpcMessage)
      val decision = SignalCapabilityGate.evaluate(
        pluginId = pluginId,
        method = request.method,
        approvedMethods = approvedMethods
      )
      when (decision) {
        is SignalCapabilityGate.Decision.Deny -> {
          val capability = SignalCapabilityGate.capabilityFor(request.method)
          val reason = denialReasonLookup(capability)
          val response = if (reason != null) {
            SignalCapabilityGate.denialResponseWithData(
              id = request.id,
              deny = decision,
              requiredCapability = capability,
              reason = reason
            )
          } else {
            SignalCapabilityGate.denialResponse(request.id, decision)
          }
          json.encodeToString(response)
        }
        is SignalCapabilityGate.Decision.Allow -> {
          try {
            val result = runBlocking { handler.handle(request.method, request.params) }
            json.encodeToString(JsonRpcResponse.success(request.id, result))
          } catch (e: Exception) {
            json.encodeToString(
              JsonRpcResponse.error(request.id, -32603, e.message ?: "Internal error")
            )
          }
        }
      }
    } catch (e: Exception) {
      // Fallback: try to recover the id; otherwise default to 0.
      try {
        val request = json.decodeFromString<JsonRpcRequest>(jsonRpcMessage)
        json.encodeToString(JsonRpcResponse.error(request.id, -32700, e.message ?: "Parse error"))
      } catch (_: Exception) {
        json.encodeToString(JsonRpcResponse.error(0, -32700, "Parse error: ${e.message}"))
      }
    }
  }
}
