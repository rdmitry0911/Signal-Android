package org.signal.spp.host

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import org.signal.spp.protocol.GrantToken
import org.signal.spp.protocol.PluginManifest
import org.signal.spp.protocol.UiDescriptor

/**
 * Registry of all discovered and connected plugins.
 * Exposes reactive state for Compose UI.
 */
class PluginRegistry {

  data class RegisteredPlugin(
    val manifest: PluginManifest,
    val packageName: String,
    val grantToken: GrantToken? = null,
    val status: Status = Status.Discovered,
    val uiSlots: Map<String, UiDescriptor> = emptyMap()
  ) {
    enum class Status { Discovered, Connecting, Connected, Disconnected }
  }

  private val _plugins = MutableStateFlow<Map<String, RegisteredPlugin>>(emptyMap())
  val plugins: StateFlow<Map<String, RegisteredPlugin>> = _plugins

  fun register(pluginId: String, plugin: RegisteredPlugin) {
    _plugins.value = _plugins.value + (pluginId to plugin)
  }

  fun updateStatus(pluginId: String, status: RegisteredPlugin.Status) {
    _plugins.value = _plugins.value.mapValues { (id, p) ->
      if (id == pluginId) p.copy(status = status) else p
    }
  }

  fun updateUiSlot(pluginId: String, slot: String, descriptor: UiDescriptor) {
    _plugins.value = _plugins.value.mapValues { (id, p) ->
      if (id == pluginId) p.copy(uiSlots = p.uiSlots + (slot to descriptor)) else p
    }
  }

  fun getUiForSlot(slot: String): List<Pair<String, UiDescriptor>> {
    return _plugins.value.flatMap { (pluginId, plugin) ->
      plugin.uiSlots.filter { it.key == slot }.map { pluginId to it.value }
    }
  }

  fun get(pluginId: String): RegisteredPlugin? = _plugins.value[pluginId]

  fun remove(pluginId: String) {
    _plugins.value = _plugins.value - pluginId
  }
}
