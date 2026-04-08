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
 */
class PluginConnectionManager(private val context: Context) {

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

    val intent = Intent(PluginDiscovery.ACTION_CONNECT).apply {
      component = ComponentName(discovered.packageName, discovered.serviceName)
    }

    val connection = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        val service = ISignalPluginService.Stub.asInterface(binder)
        connections[pluginId] = PluginConnection(pluginId, discovered.packageName, service, this)
        _connectedPlugins.value = connections.keys.toSet()
        Log.i(TAG, "Connected to plugin: $pluginId")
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
