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
    return if (method in approvedMethods) {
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
}
