package org.signal.spp.protocol

/**
 * Pure-Kotlin capability gate for plugin -> donor signal-namespace
 * JSON-RPC requests (Android Rinq donor side, ANDROID_UI_E2E_001
 * A4c.1 v2). Lives in spp-protocol so it has zero Android
 * dependencies and is unit-testable from the JVM test source set
 * shared with the wire-shape decoder tests.
 *
 * Per docs/multi-profile-acceptance-spec.md MP-011 and
 * docs/signal-plugin-protocol-v2.md section 3.4 (Grant Token):
 * the plugin must not call donor methods without a grant; a
 * plugin's binder may call only the methods listed in that
 * plugin's manifest `requests` map. Capability additions are
 * narrowly scoped per plugin.
 *
 * The Android donor's PluginHostBinder is constructed
 * per-plugin and consults this gate on every JSON-RPC request.
 * Methods outside the approved set are rejected with JSON-RPC
 * error code [SignalCapabilityGate.ERROR_CAPABILITY_DENIED]
 * (-32001) and never reach the platform SignalHandlers.
 */
object SignalCapabilityGate {

  /** JSON-RPC error code returned for capability denial. */
  const val ERROR_CAPABILITY_DENIED: Int = -32001

  /**
   * Decision returned by [evaluate].
   * - [Allow]: the request method is in the plugin's approved
   *   capability set; caller may invoke the platform handler.
   * - [Deny]: the request method is not approved; caller MUST
   *   return a JSON-RPC error response with code
   *   [ERROR_CAPABILITY_DENIED] and a message that names the
   *   plugin id + method, and MUST NOT call the platform
   *   handler.
   */
  sealed class Decision {
    object Allow : Decision()
    data class Deny(val pluginId: String, val method: String, val message: String) : Decision()
  }

  /** The capability that allows [method]: the method itself, unless it only completes another one. */
  fun capabilityFor(method: String): String =
    if (method == SignalMethods.SIGN_BACKUP_STATEMENT) SignalMethods.EXPORT_LOCAL_BACKUP else method

  /**
   * Evaluate whether [pluginId] is allowed to call [method]
   * given its [approvedMethods] capability set (typically
   * derived from the plugin manifest's `requests` map keys).
   *
   * Allow when [method] is in [approvedMethods]; otherwise
   * Deny with a stable message
   * `"Method '<method>' not approved for plugin '<pluginId>'"`.
   * The message format is part of the contract — verifier
   * scripts grep for it.
   */
  fun evaluate(
    pluginId: String,
    method: String,
    approvedMethods: Set<String>
  ): Decision {
    return if (capabilityFor(method) in approvedMethods) {
      Decision.Allow
    } else {
      Decision.Deny(
        pluginId = pluginId,
        method = method,
        message = "Method '$method' not approved for plugin '$pluginId'"
      )
    }
  }

  /**
   * Convenience: build a JSON-RPC error response object for
   * a denied request.
   */
  fun denialResponse(id: Long, deny: Decision.Deny): JsonRpcResponse {
    return JsonRpcResponse.error(id, ERROR_CAPABILITY_DENIED, deny.message)
  }

  /**
   * SPP grant-model extension (closure
   * rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
   * v4 §1.5.11): additive error-shape variant that carries the deterministic
   * `data` payload required by the L3 verifier's Case 4
   * (`ungranted_runtime_call`) JSON-RPC-error schema check. Preserves the
   * existing -32001 error code + message; appends a structured `data` object
   * with three fields:
   *   - `method`              — the JSON-RPC method that was denied (e.g.
   *                             "signal/getProfileTransportCredentials").
   *   - `required_capability` — the capability name that was missing (same as
   *                             `method` at v4 scope: one method = one
   *                             capability, but separating the field leaves
   *                             headroom for future composite capabilities).
   *   - `reason`              — the denial reason recorded by the grant
   *                             policy (e.g. `test_runtime_denial`).
   * Callers that don't need the extended shape continue to use the existing
   * [denialResponse]; the extended overload is used by call sites that have
   * both the [Decision.Deny] AND a denial reason in context (the per-plugin
   * runtime gate consults `PluginRegistry.getGrantResult` for the reason).
   */
  fun denialResponseWithData(
    id: Long,
    deny: Decision.Deny,
    requiredCapability: String,
    reason: String
  ): JsonRpcResponse {
    val data = kotlinx.serialization.json.buildJsonObject {
      put("method", kotlinx.serialization.json.JsonPrimitive(deny.method))
      put("required_capability", kotlinx.serialization.json.JsonPrimitive(requiredCapability))
      put("reason", kotlinx.serialization.json.JsonPrimitive(reason))
    }
    return JsonRpcResponse(
      id = id,
      error = RpcError(
        code = ERROR_CAPABILITY_DENIED,
        message = deny.message,
        data = data
      )
    )
  }
}
