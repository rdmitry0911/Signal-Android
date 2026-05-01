package org.signal.spp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.protocol.PluginMethods
import org.signal.spp.protocol.UiAction
import org.signal.spp.protocol.UiDescriptor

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
 *      `connectionManager.notifyPlugin(pluginId,
 *      "plugin/onUIAction", { method, params })`. The plugin's
 *      `handleUIAction(params)` arm (Android side) consumes the
 *      action.
 *
 * Why request-response (not push-based): the Android SPP host
 * does not yet implement a `host/uiSlotUpdate` notification path
 * (the cache `PluginRegistry.uiSlots` is wired but no incoming
 * channel populates it). Calling `plugin/requestInitialUI` as a
 * request and consuming the immediate response keeps this slice
 * self-contained — A4a-bis does not require the eventual
 * notification-shape pipeline to land first. Push-based updates
 * (descriptor refresh on plugin state change) are deferred to a
 * future slice that adds `host/uiSlotUpdate` handling on Android.
 */
@Composable
fun PluginDetailScreen(
  pluginId: String,
  pluginName: String,
  connectionManager: PluginConnectionManager,
  modifier: Modifier = Modifier,
  json: Json = DefaultJson
) {
  var descriptor by remember(pluginId) { mutableStateOf<UiDescriptor?>(null) }
  var loadError by remember(pluginId) { mutableStateOf<String?>(null) }

  LaunchedEffect(pluginId) {
    val response = withContext(Dispatchers.IO) {
      try {
        connectionManager.sendToPlugin(pluginId, PluginMethods.REQUEST_INITIAL_UI, null)
      } catch (e: Exception) {
        loadError = e.message ?: "request failed"
        null
      }
    }
    if (response == null && loadError == null) {
      loadError = "no response from plugin"
    }
    val result = response?.result
    if (result != null) {
      descriptor = try {
        json.decodeFromJsonElement(UiDescriptor.serializer(), result)
      } catch (e: Exception) {
        loadError = "decode failed: ${e.message}"
        null
      }
    } else if (response?.error != null) {
      loadError = "plugin error: ${response.error?.message}"
    }
  }

  Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
    Text(
      text = pluginName,
      style = MaterialTheme.typography.headlineMedium,
      fontWeight = FontWeight.Bold,
      modifier = Modifier
        .padding(bottom = 8.dp)
        .semantics { contentDescription = "Plugin detail header: $pluginName" }
    )
    val currentDescriptor = descriptor
    val currentError = loadError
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
          onAction = { action ->
            connectionManager.notifyPlugin(
              pluginId,
              PluginMethods.ON_UI_ACTION,
              uiActionToJson(action, json)
            )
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
            .fillMaxSize()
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

/**
 * Encode a `UiAction` into a JSON params object the plugin's
 * `plugin/onUIAction` handler expects. The wire shape mirrors
 * Signal-Desktop's `dispatchUiAction(slot, action)` payload —
 * `{ method, params }`.
 *
 * NOTE: aligning this dispatch payload with the canonical Rust
 * `OnUiActionParams { slot, action_method, params, call_id?,
 * slot_instance_id? }` shape (`crates/spp-protocol/src/methods/plugin.rs`)
 * is a follow-on slice that requires (a) the Android plugin
 * service request handler to consume the canonical `action_method`
 * key (the current `MultiProfileService.handleUIAction` reads
 * `params.method`), and (b) a UI-to-result test that taps a
 * rendered descriptor button and asserts a captured donor/plugin
 * payload or persisted plugin state. Per audit decision
 * `commit-approval/decisions/COMMIT_DECISION_req_20260501T165000Z_android_ui_e2e_a4b_uiaction_discriminator.md`
 * blocking finding #1, that change is deferred so this slice
 * stays scoped to the descriptor decode/render half (the half
 * the live A4a navigator already verifies by asserting
 * `descriptorTitlePresent=true`).
 */
private fun uiActionToJson(action: UiAction, json: Json): JsonElement {
  return when (action) {
    is UiAction.PluginCall -> buildJsonObject {
      put("method", action.method)
      put("params", JsonObject(action.params))
    }
    is UiAction.Submit -> buildJsonObject {
      put("method", action.method)
    }
    else -> json.encodeToJsonElement(UiAction.serializer(), action)
  }
}
