package org.signal.spp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.host.PluginRegistry
import org.signal.spp.protocol.JsonRpcResponse
import org.signal.spp.protocol.PluginMethods
import org.signal.spp.protocol.UiDescriptor
import org.signal.spp.protocol.decodeOnUiActionResult
import org.signal.spp.protocol.inputValues
import org.signal.spp.protocol.uiActionToOnUiActionParams

/**
 * ANDROID_UI_E2E_001 substrate slice A4a-bis — generic plugin UI
 * launcher destination. Renders the cached or freshly-requested
 * `navigation.tab` `UiDescriptor` for the plugin identified by
 * `pluginId`, and dispatches user-visible `UiAction`s back to the
 * plugin via `plugin/onUIAction`.
 *
 * Repository boundary: this lives in `spp-ui` (generic donor
 * substrate). It does NOT hard-code Multi-Profile Manager
 * behavior; any plugin that responds to
 * `plugin/requestInitialUI` with a renderable
 * `UiDescriptor` can be opened through this screen. Plugin policy
 * (what the buttons mean, what the descriptor contains) stays in
 * the plugin.
 *
 * Wire flow:
 *
 *   1. `LaunchedEffect(pluginId)` calls
 *      `connectionManager.sendToPlugin(pluginId,
 *      "plugin/requestInitialUI", null)`. The Android plugin
 *      contract is request-response over `ISignalPluginService`
 *      (the AIDL `handleMessage(String) → String`); the plugin's
 *      `renderUI()` returns the descriptor as the JSON-RPC
 *      result.
 *   2. The `JsonElement` result is decoded into a
 *      `UiDescriptor` and stored in local Compose state. While
 *      `null`, the screen shows a `CircularProgressIndicator`
 *      with `contentDescription = "Loading plugin UI"` so the
 *      eventual A4a verifier can distinguish loading vs. failure
 *      vs. rendered states.
 *   3. The descriptor is rendered via `PluginUiRenderer`. Any
 *      `UiAction` the user triggers (button tap, list-item tap)
 *      is forwarded back to the plugin via
 *      `connectionManager.sendToPlugin(pluginId,
 *      "plugin/onUIAction",
 *      uiActionToOnUiActionParams(slot, action))` on the IO
 *      dispatcher (request path — the plugin's request-side
 *      `handleUIAction` arm consumes it; the prior
 *      `notifyPlugin` notification was discarded by the
 *      Android plugin AIDL `handleNotification` log-only
 *      stub). The dispatched payload is the canonical
 *      `OnUiActionParams { slot, action_method, params, ... }`
 *      shape (see Rust
 *      `crates/spp-protocol/src/methods/plugin.rs`) AND
 *      mirrors the legacy `method` key for plugin services
 *      that haven't adopted `action_method` yet. The plugin's
 *      response is decoded via `decodeOnUiActionResult(...)`
 *      which accepts BOTH the canonical
 *      `OnUiActionResult { updated_ui }` envelope AND the
 *      legacy direct-`UiDescriptor` shape; the resulting
 *      descriptor (if any) replaces local Compose state and
 *      the screen re-renders. The same accepted descriptor is
 *      also written into `PluginRegistry.uiSlots`, which gives
 *      the donor a cache-backed uiSlot subscription point for
 *      future push updates.
 *
 * Why request-response (not push-based): the Android SPP host
 * still uses the request/response loop for the initial render,
 * but the returned descriptor is now cached in
 * `PluginRegistry.uiSlots` and replayed through the same
 * subscription path the future `host/uiSlotUpdate` push will
 * use. Calling `plugin/requestInitialUI` as a request keeps
 * this screen self-contained while still wiring the donor-side
 * uiSlot cache so later descriptor refreshes can land without
 * changing the renderer contract.
 */
@Composable
fun PluginDetailScreen(
  pluginId: String,
  pluginName: String,
  connectionManager: PluginConnectionManager,
  registry: PluginRegistry,
  modifier: Modifier = Modifier,
  /**
   * Slot the descriptor came from. Forwarded to the plugin in the
   * canonical `OnUiActionParams.slot` field of every dispatched
   * action — see Rust
   * `crates/spp-protocol/src/methods/plugin.rs`
   * `OnUiActionParams { slot, action_method, params, ... }`.
   * Defaults to `"navigation.tab"` because this destination
   * renders the plugin's `provides.navigation.tab` slot.
   */
  slot: String = "navigation.tab",
  json: Json = DefaultJson
) {
  var descriptor by remember(pluginId, slot) { mutableStateOf<UiDescriptor?>(null) }
  var loadError by remember(pluginId, slot) { mutableStateOf<String?>(null) }
  // Why the last action failed. The surface stays, together with what the user typed.
  var actionError by remember(pluginId, slot) { mutableStateOf<String?>(null) }
  val inputs = remember(pluginId, slot) { mutableStateMapOf<String, String>() }
  val coroutineScope = rememberCoroutineScope()
  val pluginState by registry.plugins.collectAsState()

  /**
   * Apply a `plugin/onUIAction` response to the local
   * descriptor state. Accepts BOTH wire shapes the donor's
   * generic dispatch bridge has to handle — canonical
   * `OnUiActionResult { updated_ui }` AND the legacy direct-
   * `UiDescriptor` body — via
   * `decodeOnUiActionResult(json, result)`. If the canonical
   * envelope contains `updated_ui = null` the donor leaves
   * the existing descriptor in place (the plugin
   * acknowledged the action without producing a fresh
   * render).
   */
  fun applyResponseDescriptor(response: JsonRpcResponse?) {
    val error = response?.error
    val result = response?.result
    if (error != null) {
      val detail = ((error.data as? JsonObject)?.get("detail") as? JsonPrimitive)?.contentOrNull
      actionError = detail ?: error.message
    } else if (result != null) {
      try {
        val updated = decodeOnUiActionResult(json, result)
        loadError = null
        if (updated != null) {
          inputs.clear()
          inputs.putAll(updated.root.inputValues())
          descriptor = updated
        }
      } catch (e: Exception) {
        actionError = "decode failed: ${e.message}"
      }
    } else {
      actionError = "The plugin did not answer."
    }
  }

  /** Must not run on the main thread. A newer version that the plugin sends in the meantime is not lost. */
  fun request(method: String, params: JsonElement, decode: (JsonElement) -> UiDescriptor?): JsonRpcResponse? {
    fun currentUi() = connectionManager.sendToPlugin(pluginId, PluginMethods.REQUEST_INITIAL_UI, buildJsonObject { put("slot", slot) })
    return registry.storeAnswer(
      pluginId = pluginId,
      slot = slot,
      ask = { connectionManager.sendToPlugin(pluginId, method, params) },
      askAgain = { currentUi()?.takeIf { it.error == null && it.result != null } },
      decode = { response ->
        try {
          response.takeIf { it.error == null }?.result?.let(decode)
        } catch (e: Exception) {
          null // The main thread decodes it again and shows the error.
        }
      }
    )
  }

  LaunchedEffect(pluginId, slot) {
    var response: org.signal.spp.protocol.JsonRpcResponse? = null
    var lastError: String? = null
    for (attempt in 0 until 20) {
      response = withContext(Dispatchers.IO) {
        try {
          request(PluginMethods.REQUEST_INITIAL_UI, buildJsonObject { put("slot", slot) }) { json.decodeFromJsonElement(UiDescriptor.serializer(), it) }
        } catch (e: Exception) {
          lastError = e.message ?: "request failed"
          null
        }
      }
      if (response != null || lastError != null) {
        break
      }
      if (attempt < 19) {
        delay(1000)
      }
    }
    if (response == null && loadError == null) {
      loadError = lastError ?: "no response from plugin"
    }
    val result = response?.result
    if (result != null) {
      descriptor = try {
        json.decodeFromJsonElement(UiDescriptor.serializer(), result).also { decoded ->
          inputs.clear()
          inputs.putAll(decoded.root.inputValues())
        }
      } catch (e: Exception) {
        loadError = "decode failed: ${e.message}"
        null
      }
    } else if (response?.error != null) {
      loadError = "plugin error: ${response.error?.message}"
    }
  }

  Column(modifier = modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
    Text(
      text = pluginName,
      style = MaterialTheme.typography.headlineMedium,
      fontWeight = FontWeight.Bold,
      modifier = Modifier
        .padding(bottom = 8.dp)
        .semantics { contentDescription = "Plugin detail header: $pluginName" }
    )
    val currentDescriptor = pluginState[pluginId]?.uiSlots?.get(slot) ?: descriptor
    // The plugin can also send a new version by itself. What the user is typing stays then.
    LaunchedEffect(currentDescriptor) {
      currentDescriptor?.root?.inputValues()?.forEach { (name, value) -> inputs.putIfAbsent(name, value) }
    }
    val currentError = loadError
    actionError?.let { error ->
      Text(
        text = error,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier
          .padding(bottom = 8.dp)
          .semantics { liveRegion = LiveRegionMode.Polite }
      )
    }
    when {
      currentDescriptor != null -> {
        // Title from the descriptor, when present, gives the
        // verifier a stable assertion target ("Profiles" for
        // multi-profile's ProfileList view).
        currentDescriptor.title?.let { title ->
          Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier
              .padding(bottom = 8.dp)
              .semantics { contentDescription = "Plugin descriptor title: $title" }
          )
        }
        PluginUiRenderer(
          descriptor = currentDescriptor,
          inputs = inputs,
          onAction = { action ->
            // Dispatch on the IO dispatcher so the AIDL
            // round-trip does not block the Compose thread,
            // then refresh the local descriptor state from the
            // plugin's response. The plugin's onUIAction
            // handler typically returns the post-action
            // descriptor (rinq-multiprofile-plugin's
            // MultiProfileService.handleUIAction returns
            // renderUI()), so the response feeds the
            // re-render directly.
            actionError = null
            connectionManager.noteClick(pluginId)
            val params = uiActionToOnUiActionParams(slot, action, inputs.toMap())
            coroutineScope.launch {
              val response = withContext(Dispatchers.IO) {
                try {
                  request(PluginMethods.ON_UI_ACTION, params) { decodeOnUiActionResult(json, it) }
                } catch (e: Exception) {
                  null
                }
              }
              applyResponseDescriptor(response)
            }
          }
        )
      }
      currentError != null -> {
        Text(
          text = "Failed to load plugin UI: $currentError",
          color = MaterialTheme.colorScheme.error,
          modifier = Modifier.semantics { contentDescription = "Plugin UI load error" }
        )
      }
      else -> {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Loading plugin UI" },
          contentAlignment = Alignment.Center
        ) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
          ) {
            CircularProgressIndicator()
            Text(
              text = "Loading plugin UI",
              modifier = Modifier.padding(top = 16.dp),
              style = MaterialTheme.typography.bodyMedium
            )
          }
        }
      }
    }
  }
}

private val DefaultJson = Json {
  ignoreUnknownKeys = true
  isLenient = true
  encodeDefaults = false
}
