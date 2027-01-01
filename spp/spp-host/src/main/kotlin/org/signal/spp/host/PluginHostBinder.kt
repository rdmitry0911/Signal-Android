package org.signal.spp.host

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.signal.spp.IPluginCallback
import org.signal.spp.ISignalPluginHost
import org.signal.spp.protocol.PluginMethods
import org.signal.spp.protocol.PluginRequestDispatcher
import org.signal.spp.protocol.SignalCapabilityGate
import org.signal.spp.protocol.UiDescriptor

/**
 * AIDL binder that plugins call for signal-namespace methods.
 * Each plugin connection gets its OWN PluginHostBinder instance,
 * scoped to that plugin's identity (`pluginId`) and approved
 * capabilities (`approvedMethods` — derived from the plugin
 * manifest's `requests` block at construction time, or
 * dynamically via `lookupApprovedMethods` when grants/manifest
 * change).
 *
 * Deserializes JSON-RPC, ENFORCES that the requested method is
 * in the plugin's approved capability set, then dispatches to
 * `SignalHandlers`. Methods outside the approved set return a
 * JSON-RPC error with `CapabilityDenied` (-32001) and never
 * reach the handler.
 *
 * SPP capability contract (per `docs/multi-profile-acceptance-spec.md`
 * MP-011 Capability Grant Handling, `docs/signal-plugin-protocol-v2.md`
 * §3.4 Grant Token):
 *   - the plugin must not call donor methods without a grant;
 *   - capability additions must be narrowly scoped per plugin;
 *   - a plugin's binder may call only the methods listed in
 *     that plugin's manifest `requests`.
 */
class PluginHostBinder(
  private val handlers: SignalHandlers,
  private val pluginId: String,
  private val lookupApprovedMethods: () -> Set<String>,
  // SPP grant-model extension (closure
  // rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
  // v4 §1.5.11): per-capability denial-reason lookup. PluginSystem wires this
  // to `PluginRegistry.getGrantResult(pluginId).deniedOptional` so any
  // optional capability denied at handshake produces a structured
  // -32001 error response with the deterministic `data` payload (`method` +
  // `required_capability` + `reason`) the L3 verifier's Case 4 JSON-RPC-
  // error schema asserts. Defaults to a null-returning lookup which
  // preserves the legacy error shape for existing call sites.
  private val lookupDenialReason: (capability: String) -> String? = { null },
  // The plugin has a new version of one of its own surfaces, or null if there is nothing to show. Needs no capability.
  private val onUiUpdated: ((slot: String, descriptor: UiDescriptor?) -> Unit)? = null,
  private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)
) : ISignalPluginHost.Stub() {

  companion object {
    private const val TAG = "PluginHostBinder"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * JSON-RPC error code for capability denial. Mirrors
     * [SignalCapabilityGate.ERROR_CAPABILITY_DENIED] so callers
     * that already imported the binder don't need a second
     * import.
     */
    const val ERROR_CAPABILITY_DENIED: Int = SignalCapabilityGate.ERROR_CAPABILITY_DENIED
  }

  override fun sendMessage(jsonRpcMessage: String): String {
    Log.d(TAG, "[$pluginId] sendMessage")
    return PluginRequestDispatcher.dispatchBlocking(
      jsonRpcMessage = jsonRpcMessage,
      pluginId = pluginId,
      approvedMethods = lookupApprovedMethods() + if (onUiUpdated != null) setOf(PluginMethods.UI_UPDATED) else emptySet(),
      handler = { method, params ->
        if (method == PluginMethods.UI_UPDATED) handleUiUpdated(params) else handlers.handle(pluginId, method, params)
      },
      denialReasonLookup = lookupDenialReason
    )
  }

  private fun handleUiUpdated(params: JsonElement?): JsonElement {
    val fields = params!!.jsonObject
    val slot = fields["slot"]?.jsonPrimitive?.contentOrNull ?: "navigation.tab"
    val descriptor = fields.getValue("ui_descriptor").takeIf { it !is JsonNull }
    onUiUpdated?.invoke(slot, descriptor?.let { json.decodeFromJsonElement(UiDescriptor.serializer(), it) })
    return JsonObject(emptyMap())
  }

  override fun sendAsync(jsonRpcMessage: String, callback: IPluginCallback?) {
    scope.launch {
      val response = sendMessage(jsonRpcMessage)
      try {
        callback?.onResponse(response)
      } catch (e: Exception) {
        Log.w(TAG, "[$pluginId] Callback failed", e)
      }
    }
  }
}
