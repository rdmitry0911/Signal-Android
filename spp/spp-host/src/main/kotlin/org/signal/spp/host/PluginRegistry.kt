package org.signal.spp.host

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import org.signal.spp.protocol.GrantToken
import org.signal.spp.protocol.PluginManifest
import org.signal.spp.protocol.UiDescriptor
import java.util.concurrent.ConcurrentHashMap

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

  // SPP grant-model extension (closure
  // rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
  // v4 §1.5.4): per-plugin GrantPolicyResult produced by
  // PluginConnectionManager.connectPlugin's evaluate-persist-reject path and
  // consumed by (a) PluginSystem.lookupApprovedMethods (so the per-plugin
  // host binder only allows granted_required ∪ granted_optional) and
  // (b) PluginSystem.notifyOnWake (which appends an additive
  // `effective_grants` 4-set payload to the plugin/onWake notification).
  // NO replaceManifestForTest API on this class — manifest mutation lives
  // in spp-host's ManifestMutationCacheForTest singleton applied at
  // PluginSystem.init BEFORE register + connect so both paths see the
  // same mutated PluginManifest.
  private val grantResults: MutableMap<String, GrantPolicyResult> = ConcurrentHashMap()

  fun setGrantResult(pluginId: String, result: GrantPolicyResult) {
    grantResults[pluginId] = result
  }

  fun getGrantResult(pluginId: String): GrantPolicyResult? = grantResults[pluginId]

  fun clearGrantResult(pluginId: String) {
    grantResults.remove(pluginId)
  }

  fun revokeGrantResult(pluginId: String) {
    grantResults[pluginId] = GrantPolicyResult(
      grantedRequired = emptySet(),
      grantedOptional = emptySet(),
      deniedRequired = emptyList(),
      deniedOptional = emptyList()
    )
  }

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
