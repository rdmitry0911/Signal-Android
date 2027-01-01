package org.signal.spp.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.host.PluginRegistry
import org.signal.spp.protocol.JsonRpcResponse
import org.signal.spp.protocol.PluginMethods
import org.signal.spp.protocol.UiAction
import org.signal.spp.protocol.UiDescriptor
import org.signal.spp.protocol.decodeOnUiActionResult
import org.signal.spp.protocol.inputValues
import org.signal.spp.protocol.uiActionToOnUiActionParams

private val slotJson = Json { ignoreUnknownKeys = true; isLenient = true }

@Composable
fun hasPluginSlot(registry: PluginRegistry, pluginId: String, slot: String): Boolean {
  val plugins by registry.plugins.collectAsState()
  return plugins[pluginId]?.uiSlots?.containsKey(slot) == true
}

/**
 * What a plugin shows inside a screen of the app. Nothing while it has nothing to show, and no errors: unlike
 * [PluginDetailScreen] it is not the thing that the user opened.
 *
 * @param key a new one asks the plugin again and forgets what was typed
 */
@Composable
fun PluginSlot(
  pluginId: String,
  slot: String,
  key: Any?,
  isVisible: Boolean,
  connectionManager: PluginConnectionManager,
  registry: PluginRegistry,
  modifier: Modifier = Modifier
) {
  val plugins by registry.plugins.collectAsState()
  val descriptor = plugins[pluginId]?.uiSlots?.get(slot)
  val inputs = remember(pluginId, slot, key) { mutableStateMapOf<String, String>() }
  val scope = rememberCoroutineScope()

  fun currentUi(): JsonRpcResponse? =
    connectionManager.sendToPlugin(pluginId, PluginMethods.REQUEST_INITIAL_UI, buildJsonObject { put("slot", slot) })?.takeIf { it.error == null && it.result != null }

  /** Not on the main thread. */
  fun request(ask: () -> JsonRpcResponse?, decode: (JsonElement) -> UiDescriptor?): JsonRpcResponse? = registry.storeAnswer(
    pluginId = pluginId,
    slot = slot,
    ask = ask,
    askAgain = ::currentUi,
    decode = { response ->
      try {
        response.takeIf { it.error == null }?.result?.let(decode)
      } catch (_: Exception) {
        null
      }
    }
  )

  LaunchedEffect(pluginId, slot, key) {
    withContext(Dispatchers.IO) { request(::currentUi) { slotJson.decodeFromJsonElement(UiDescriptor.serializer(), it) } }
  }
  // What the user is typing stays when the plugin sends a new version.
  LaunchedEffect(descriptor) {
    descriptor?.root?.inputValues()?.forEach { (name, value) -> if (inputs[name].isNullOrEmpty()) inputs[name] = value }
  }

  if (descriptor == null || !isVisible) return
  PluginUiRenderer(
    descriptor = descriptor,
    inputs = inputs,
    modifier = modifier,
    onAction = { action ->
      connectionManager.noteClick(pluginId)
      val params = uiActionToOnUiActionParams(slot, action, inputs.toMap())
      scope.launch {
        val response = withContext(Dispatchers.IO) {
          request({ connectionManager.sendToPlugin(pluginId, PluginMethods.ON_UI_ACTION, params) }) { decodeOnUiActionResult(slotJson, it) }
        }
        // Another button must not clear what is not sent yet.
        val updated = response?.result?.takeIf { action is UiAction.Submit }?.let { runCatching { decodeOnUiActionResult(slotJson, it) }.getOrNull() }
        updated?.root?.inputValues()?.let { inputs.putAll(it) }
      }
    }
  )
}
