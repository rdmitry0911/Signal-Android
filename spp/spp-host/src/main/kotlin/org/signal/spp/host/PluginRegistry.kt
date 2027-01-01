package org.signal.spp.host

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import org.signal.spp.protocol.GrantToken
import org.signal.spp.protocol.PluginManifest
import org.signal.spp.protocol.UiDescriptor
import java.util.concurrent.ConcurrentHashMap

/**
 * Registry of all discovered and connected plugins.
 * Exposes reactive state for Compose UI.
 */
class PluginRegistry {

  private companion object {
    const val MAX_QUESTIONS = 5
  }

  data class UiSlotUpdate(
    val pluginId: String,
    val slot: String,
    val slotInstanceId: String,
    val uiDescriptor: UiDescriptor
  )

  data class RegisteredPlugin(
    val manifest: PluginManifest,
    val packageName: String,
    val grantToken: GrantToken? = null,
    val status: Status = Status.Discovered,
    val uiSlots: Map<String, UiDescriptor> = emptyMap(),
    /** How often each slot has changed. */
    val uiVersions: Map<String, Long> = emptyMap()
  ) {
    enum class Status { Discovered, Connecting, Connected, Disconnected }
  }

  private val _plugins = MutableStateFlow<Map<String, RegisteredPlugin>>(emptyMap())
  val plugins: StateFlow<Map<String, RegisteredPlugin>> = _plugins

  private val _uiSlotUpdates = MutableSharedFlow<UiSlotUpdate>(
    replay = 1,
    extraBufferCapacity = 32
  )
  val uiSlotUpdates: SharedFlow<UiSlotUpdate> = _uiSlotUpdates.asSharedFlow()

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
    _plugins.update { it + (pluginId to plugin) }
  }

  fun updateStatus(pluginId: String, status: RegisteredPlugin.Status) {
    _plugins.update { plugins ->
      plugins.mapValues { (id, p) ->
        if (id == pluginId) p.copy(status = status) else p
      }
    }
  }

  fun updateUiSlot(
    pluginId: String,
    slot: String,
    descriptor: UiDescriptor,
    slotInstanceId: String = "${pluginId}::$slot"
  ): Boolean = store(pluginId, slot, descriptor, slotInstanceId, askedAt = null)

  /** The plugin has nothing to show in [slot] any more. */
  fun removeUiSlot(pluginId: String, slot: String) {
    _plugins.update { plugins ->
      val plugin = plugins[pluginId] ?: return@update plugins
      plugins + (pluginId to plugin.copy(uiSlots = plugin.uiSlots - slot, uiVersions = plugin.uiVersions + (slot to (plugin.uiVersions[slot] ?: 0) + 1)))
    }
  }

  /**
   * Stores the screen that [ask] gets from the plugin. While the plugin answers, it can send another version from another
   * thread, and nothing says which of the two is newer. Then [askAgain] gets the screen of now. Returns the last answer.
   */
  fun <T : Any> storeAnswer(pluginId: String, slot: String, ask: () -> T?, askAgain: () -> T?, decode: (T) -> UiDescriptor?): T? {
    var askedAt = uiVersion(pluginId, slot)
    var answer = ask() ?: return null
    repeat(MAX_QUESTIONS) {
      val descriptor = decode(answer) ?: return answer
      if (!declares(pluginId, slot) || store(pluginId, slot, descriptor, "$pluginId::$slot", askedAt)) return answer
      askedAt = uiVersion(pluginId, slot)
      answer = askAgain() ?: return answer
    }
    return answer
  }

  private fun uiVersion(pluginId: String, slot: String): Long = _plugins.value[pluginId]?.uiVersions?.get(slot) ?: 0

  private fun declares(pluginId: String, slot: String): Boolean = _plugins.value[pluginId]?.manifest?.provides?.values?.any { it.slot == slot } == true

  /** With [askedAt] only if the slot has not changed since that version. */
  private fun store(pluginId: String, slot: String, descriptor: UiDescriptor, slotInstanceId: String, askedAt: Long?): Boolean {
    if (!declares(pluginId, slot)) return false

    while (true) {
      val before = _plugins.value
      val plugin = before[pluginId] ?: return false
      val version = plugin.uiVersions[slot] ?: 0
      if (askedAt != null && askedAt != version) return false
      val changed = plugin.copy(uiSlots = plugin.uiSlots + (slot to descriptor), uiVersions = plugin.uiVersions + (slot to version + 1))
      if (_plugins.compareAndSet(before, before + (pluginId to changed))) break
    }
    _uiSlotUpdates.tryEmit(
      UiSlotUpdate(
        pluginId = pluginId,
        slot = slot,
        slotInstanceId = slotInstanceId,
        uiDescriptor = descriptor
      )
    )
    return true
  }

  fun getUiForSlot(slot: String): List<Pair<String, UiDescriptor>> {
    return _plugins.value.flatMap { (pluginId, plugin) ->
      plugin.uiSlots.filter { it.key == slot }.map { pluginId to it.value }
    }
  }

  fun get(pluginId: String): RegisteredPlugin? = _plugins.value[pluginId]

  fun remove(pluginId: String) {
    _plugins.update { it - pluginId }
  }
}
