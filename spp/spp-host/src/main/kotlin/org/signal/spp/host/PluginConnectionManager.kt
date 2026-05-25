package org.signal.spp.host

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.signal.spp.ISignalPluginService
import org.signal.spp.protocol.JsonRpcNotification
import org.signal.spp.protocol.JsonRpcRequest
import org.signal.spp.protocol.JsonRpcResponse
import org.signal.spp.protocol.PluginMethods
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages bound service connections to plugin APKs.
 * Handles lifecycle, death rebinding, and message dispatch.
 *
 * Each plugin connection gets its OWN per-plugin
 * `PluginHostBinder`, constructed via `hostBinderFactory` and
 * delivered to the plugin via `ISignalPluginService.attachHost`
 * after a successful bindService. The per-plugin binder enforces
 * the plugin's manifest-declared capability set (only methods
 * listed in the plugin's `requests` block can reach
 * `SignalHandlers`); requests for any other signal-namespace
 * method are rejected with JSON-RPC error code
 * `PluginHostBinder.ERROR_CAPABILITY_DENIED` (-32001) and never
 * reach the handler.
 *
 * Old plugins compiled against the pre-attachHost AIDL respond
 * with `RemoteException UNKNOWN_TRANSACTION` when the donor
 * calls `attachHost`; the call site swallows it so legacy
 * plugins continue functioning for donor->plugin calls only.
 *
 * Note: Kotlin block comments nest, so phrases like
 * `signal/<verb>` are used in place of literal
 * slash-star-slash sequences inside KDoc.
 */
class PluginConnectionManager(
  private val context: Context,
  private val hostBinderFactory: ((pluginId: String) -> PluginHostBinder)? = null,
  // Generic post-connect callback fired once per plugin after the host binder
  // is attached (so the plugin can already make signal/* calls back). The donor
  // app uses this to drive accepted host->plugin startup hooks such as
  // plugin/preMountProfile; spp-host stays generic and product-policy-free.
  private val onPluginConnected: ((pluginId: String) -> Unit)? = null,
  // SPP grant-model extension (closure
  // rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
  // v4 §1.5.5):
  //   - `grantPolicy` classifies each manifest-declared `requests[cap]` entry
  //     into one of four buckets at handshake time (granted_required /
  //     granted_optional / denied_required / denied_optional). Production
  //     wiring uses DefaultGrantPolicy; localfixture substitutes a
  //     manifest-classification-respecting TestGrantPolicy via PluginSystem's
  //     grantPolicyForTest field.
  //   - `onGrantPolicyEvaluated` is the callback the donor wires to
  //     `PluginRegistry.setGrantResult` so downstream lookupApprovedMethods +
  //     notifyOnWake see the same 4-set classification.
  //
  // Defaults preserve production behaviour for existing callers that don't
  // (yet) wire grant-policy parameters: DefaultGrantPolicy grants everything,
  // and the no-op callback drops the result on the floor.
  private val grantPolicy: GrantPolicy = DefaultGrantPolicy,
  private val onGrantPolicyEvaluated: (pluginId: String, result: GrantPolicyResult) -> Unit = { _, _ -> }
) {

  companion object {
    private const val TAG = "PluginConnMgr"
  }

  private val connections = ConcurrentHashMap<String, PluginConnection>()
  private val nextId = AtomicLong(1)

  private val _connectedPlugins = MutableStateFlow<Set<String>>(emptySet())
  val connectedPlugins: StateFlow<Set<String>> = _connectedPlugins

  data class PluginConnection(
    val pluginId: String,
    val packageName: String,
    val service: ISignalPluginService?,
    val serviceConnection: ServiceConnection
  )

  fun connectPlugin(discovered: PluginDiscovery.DiscoveredPlugin): Boolean {
    val pluginId = discovered.manifest.plugin.id

    if (connections.containsKey(pluginId)) {
      Log.w(TAG, "Already connected to $pluginId")
      return true
    }

    // SPP grant-model extension (closure
    // rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
    // v4 §1.5.5): evaluate the grant policy against discovered.manifest BEFORE
    // bind. The caller (PluginSystem.init) guarantees discovered.manifest has
    // already had ManifestMutationCacheForTest.apply applied so localfixture
    // mutations are visible here. Persist the 4-bucket result via the callback
    // (production: PluginRegistry.setGrantResult). Reject the handshake if
    // ANY required capability was denied — the plugin never receives a host
    // binder and downstream onPluginConnected callbacks never fire. Optional
    // denials are recorded but do NOT block the handshake; the plugin's own
    // per-feature entry-guard short-circuits the degraded surface.
    val grantResult = grantPolicy.evaluate(pluginId, discovered.manifest)
    try {
      onGrantPolicyEvaluated(pluginId, grantResult)
    } catch (e: Exception) {
      Log.w(TAG, "onGrantPolicyEvaluated callback failed for $pluginId", e)
    }
    if (grantResult.deniedRequired.isNotEmpty()) {
      val deniedNames = grantResult.deniedRequired.joinToString(",") { it.capability }
      val deniedReasons = grantResult.deniedRequired.joinToString(",") { "${it.capability}:${it.denialReason}" }
      Log.w(TAG, "HANDSHAKE_REJECTED_REQUIRED_CAPABILITIES_DENIED pluginId=$pluginId denied=$deniedNames reasons=$deniedReasons")
      return false
    }

    val intent = Intent(PluginDiscovery.ACTION_CONNECT).apply {
      component = ComponentName(discovered.packageName, discovered.serviceName)
    }

    val connection = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        val service = ISignalPluginService.Stub.asInterface(binder)
        connections[pluginId] = PluginConnection(pluginId, discovered.packageName, service, this)
        _connectedPlugins.value = connections.keys.toSet()
        Log.i(TAG, "Connected to plugin: $pluginId")

        // Deliver a PER-PLUGIN host binder so the plugin can
        // make signal-namespace calls back into the donor
        // (e.g. signal/linkDevice) AND so the donor can enforce
        // capability denial against the plugin's manifest
        // requests. Legacy plugins compiled against the
        // pre-attachHost AIDL respond with UNKNOWN_TRANSACTION
        // (RemoteException); swallow so donor->plugin calls
        // keep working.
        val factory = hostBinderFactory
        if (factory != null) {
          try {
            val perPluginHost = factory(pluginId)
            service.attachHost(perPluginHost)
            Log.i(TAG, "attachHost delivered to plugin: $pluginId")
          } catch (e: android.os.RemoteException) {
            Log.w(TAG, "attachHost not supported by $pluginId (legacy AIDL): ${e.message}")
          } catch (e: Exception) {
            Log.w(TAG, "attachHost failed for $pluginId", e)
          }
        }

        // Generic post-connect hook (donor drives accepted startup hooks like
        // plugin/preMountProfile here; idempotent on reconnect/rebind).
        try {
          onPluginConnected?.invoke(pluginId)
        } catch (e: Exception) {
          Log.w(TAG, "onPluginConnected callback failed for $pluginId", e)
        }
      }

      override fun onServiceDisconnected(name: ComponentName) {
        connections[pluginId] = connections[pluginId]?.copy(service = null) ?: return
        _connectedPlugins.value = connections.keys.toSet()
        Log.w(TAG, "Plugin disconnected: $pluginId — will rebind")
      }

      override fun onBindingDied(name: ComponentName) {
        Log.w(TAG, "Plugin binding died: $pluginId")
        disconnectPlugin(pluginId)
      }
    }

    val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    if (bound) {
      connections[pluginId] = PluginConnection(pluginId, discovered.packageName, null, connection)
    } else {
      Log.e(TAG, "Failed to bind to plugin: $pluginId")
    }
    return bound
  }

  fun disconnectPlugin(pluginId: String) {
    connections.remove(pluginId)?.let { conn ->
      try {
        context.unbindService(conn.serviceConnection)
      } catch (e: Exception) {
        Log.w(TAG, "Error unbinding $pluginId", e)
      }
    }
    _connectedPlugins.value = connections.keys.toSet()
  }

  fun disconnectAll() {
    connections.keys.toList().forEach { disconnectPlugin(it) }
  }

  /** Send a JSON-RPC request to a plugin and wait for response. */
  fun sendToPlugin(pluginId: String, method: String, params: JsonElement?): JsonRpcResponse? {
    val conn = connections[pluginId]?.service ?: run {
      Log.w(TAG, "Plugin not connected: $pluginId")
      return null
    }

    val request = JsonRpcRequest(
      id = nextId.getAndIncrement(),
      method = method,
      params = params
    )

    return try {
      val responseJson = conn.handleMessage(Json.encodeToString(request))
      Json.decodeFromString<JsonRpcResponse>(responseJson)
    } catch (e: Exception) {
      Log.e(TAG, "Error sending to plugin $pluginId", e)
      null
    }
  }

  /** Send a fire-and-forget notification to a plugin. */
  fun notifyPlugin(pluginId: String, method: String, params: JsonElement?) {
    val conn = connections[pluginId]?.service ?: return
    val notification = JsonRpcNotification(method = method, params = params)

    try {
      conn.handleNotification(Json.encodeToString(notification))
    } catch (e: Exception) {
      Log.e(TAG, "Error notifying plugin $pluginId", e)
    }
  }

  /** Request initial UI from a connected plugin. */
  fun requestInitialUi(pluginId: String) {
    val params = buildJsonObject {
      put("slots", kotlinx.serialization.json.buildJsonArray {
        add(kotlinx.serialization.json.JsonPrimitive("navigation.tab"))
      })
    }
    notifyPlugin(pluginId, PluginMethods.REQUEST_INITIAL_UI, params)
  }

  /** Send a fire-and-forget notification to ALL connected plugins. */
  fun notifyAllPlugins(method: String, params: JsonElement?) {
    for ((pluginId, _) in connections) {
      notifyPlugin(pluginId, method, params)
    }
  }

  fun isConnected(pluginId: String): Boolean {
    return connections[pluginId]?.service != null
  }
}
