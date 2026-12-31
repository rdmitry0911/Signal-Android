package org.signal.spp.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * UI Descriptor Language — wire-compatible with Rust spp-protocol UiDescriptor.
 * Plugins return these JSON descriptors; each platform renders them natively.
 */

@Serializable
data class UiDescriptor(
  val root: UiComponent,
  val title: String? = null,
  val icon: String? = null
)

@Serializable
sealed class UiComponent {
  @Serializable @SerialName("vstack")
  data class Vstack(val spacing: Int? = null, val children: List<UiComponent> = emptyList()) : UiComponent()

  @Serializable @SerialName("hstack")
  data class Hstack(val spacing: Int? = null, val children: List<UiComponent> = emptyList()) : UiComponent()

  @Serializable @SerialName("grid")
  data class Grid(val columns: Int, val children: List<UiComponent> = emptyList()) : UiComponent()

  /**
   * Text component. Canonical Rust field name is `value`
   * (`crates/spp-protocol/src/ui_descriptor.rs`). The
   * `@JsonNames("value", "content")` alias accepts the legacy
   * `content` key emitted by some Kotlin-native plugin
   * implementations (e.g. rinq-multiprofile-plugin's
   * `MultiProfileService.kt` emits `"content"`); the donor
   * normalizes to the canonical `value` on decode. Generic —
   * no plugin name hard-coded.
   */
  @OptIn(ExperimentalSerializationApi::class)
  @Serializable @SerialName("text")
  data class Text(
    @JsonNames("value", "content") val value: String,
    val style: TextStyle? = null,
    val color: String? = null
  ) : UiComponent()

  /**
   * Button component. Canonical Rust field name is `title`
   * (`crates/spp-protocol/src/ui_descriptor.rs`). The
   * `@JsonNames("title", "label")` alias accepts the legacy
   * `label` key emitted by some Kotlin-native plugin
   * implementations; canonical wire is preferred and produced
   * on encode.
   */
  @OptIn(ExperimentalSerializationApi::class)
  @Serializable @SerialName("button")
  data class Button(
    @JsonNames("title", "label") val title: String,
    val icon: String? = null,
    val style: ButtonStyle? = null,
    val action: UiAction
  ) : UiComponent()

  @Serializable @SerialName("image")
  data class Image(val src: String, val width: Int? = null, val height: Int? = null) : UiComponent()

  /** [name] is the key of the typed value in the params of a [UiAction.Submit]. */
  @Serializable @SerialName("input")
  data class Input(
    val name: String? = null,
    val placeholder: String,
    val value: String? = null,
    @SerialName("input_type") val inputType: InputType? = null,
    val action: UiAction? = null
  ) : UiComponent()

  @Serializable @SerialName("list")
  data class ComponentList(val items: List<ListItem> = emptyList()) : UiComponent()

  @Serializable @SerialName("divider")
  data object Divider : UiComponent()

  @Serializable @SerialName("spacer")
  data class Spacer(val size: Int? = null) : UiComponent()

  /** A dot with a label, or a bar if [progress] is set, in percent. The label says all that the bar shows. */
  @Serializable @SerialName("indicator")
  data class Indicator(val color: String, val label: String? = null, val progress: Int? = null) : UiComponent()
}

@Serializable
enum class TextStyle {
  @SerialName("title") Title,
  @SerialName("subtitle") Subtitle,
  @SerialName("body") Body,
  @SerialName("caption") Caption,
  @SerialName("monospace") Monospace
}

@Serializable
enum class ButtonStyle {
  @SerialName("primary") Primary,
  @SerialName("secondary") Secondary,
  @SerialName("danger") Danger,
  @SerialName("ghost") Ghost
}

@Serializable
enum class InputType {
  @SerialName("text") Text,
  @SerialName("phone") Phone,
  @SerialName("number") Number,
  @SerialName("password") Password
}

@Serializable
data class ListItem(
  val title: String,
  val subtitle: String? = null,
  val indicator: String? = null,
  val icon: String? = null,
  val action: UiAction? = null
)

/**
 * UI action wire shape — wire-compatible with Rust spp-protocol
 * `UiAction` (`crates/spp-protocol/src/ui_descriptor.rs`):
 * `#[serde(tag = "type", rename_all = "snake_case")]` produces
 * the canonical flat tagged JSON
 * `{"type":"plugin_call","method":"...","params":{...}}`.
 *
 * kotlinx-serialization defaults the polymorphic class
 * discriminator field to `"type"`, so the SerialName values
 * below align with Rust's snake_case enum-variant rename to make
 * Android decode the canonical wire shape any rinq-plugin
 * produces. Bug fix: the prior PascalCase SerialNames
 * (`"PluginCall"` / `"Navigate"` / `"OpenUrl"` / `"Submit"`) were
 * inherited from kotlinx defaults but never matched what plugins
 * actually emit, which caused
 * `Serializer for subclass 'plugin_call' is not found in the
 * polymorphic scope of 'UiAction'` and surfaced as the
 * `Plugin UI load error` sentinel in `PluginDetailScreen` (see
 * decision
 * `commit-approval/decisions/COMMIT_DECISION_req_20260501T161000Z_android_ui_e2e_a4a_bis_plugin_ui_launcher_v2.md`).
 */
@Serializable
sealed class UiAction {
  @Serializable @SerialName("plugin_call")
  data class PluginCall(val method: String, val params: Map<String, JsonElement> = emptyMap()) : UiAction()

  @Serializable @SerialName("navigate")
  data class Navigate(val target: String, val params: Map<String, JsonElement> = emptyMap()) : UiAction()

  @Serializable @SerialName("open_url")
  data class OpenUrl(val url: String) : UiAction()

  /** Sends the values of all named inputs of the surface as params. */
  @Serializable @SerialName("submit")
  data class Submit(val method: String) : UiAction()
}

/** The start values of all named inputs below this component. */
fun UiComponent.inputValues(): Map<String, String> = when (this) {
  is UiComponent.Input -> name?.let { mapOf(it to value.orEmpty()) }.orEmpty()
  is UiComponent.Vstack -> children.inputValues()
  is UiComponent.Hstack -> children.inputValues()
  is UiComponent.Grid -> children.inputValues()
  else -> emptyMap()
}

private fun List<UiComponent>.inputValues(): Map<String, String> =
  fold(emptyMap()) { all, child -> all + child.inputValues() }

/**
 * Encode a [UiAction] into the canonical `OnUiActionParams`
 * payload that `plugin/onUIAction` expects, with a generic
 * legacy-shape compatibility bridge.
 *
 * Canonical wire shape — Rust
 * `crates/spp-protocol/src/methods/plugin.rs`:
 *
 * ```rust
 * pub struct OnUiActionParams {
 *     pub slot: String,
 *     pub action_method: String,
 *     pub params: HashMap<String, serde_json::Value>,
 *     pub call_id: Option<String>,
 *     pub slot_instance_id: Option<String>,
 * }
 * ```
 *
 * Some Kotlin-native plugin services (e.g.
 * `rinq-multiprofile-plugin`'s
 * `MultiProfileService.handleUIAction`) currently read the
 * legacy `params.method` key emitted by Signal-Desktop's
 * `dispatchUiAction` flat fallback. To keep the donor a
 * generic substrate, this builder emits BOTH keys in the same
 * payload object — the canonical `action_method` plus the
 * legacy `method`, alongside `slot` and `params`. Plugin
 * services already on the canonical shape ignore the legacy
 * key; services still on legacy shape continue working until
 * they adopt `action_method`. No multi-profile policy is
 * encoded in the donor.
 *
 * Per-variant mapping:
 * - [UiAction.PluginCall] → `action_method = method`,
 *   legacy `method = method`, `params` verbatim.
 * - [UiAction.Submit] → `action_method = method`,
 *   legacy `method = method`, `params` = the input values.
 * - [UiAction.Navigate] → `action_method = target`,
 *   legacy `method = target`, `params` verbatim.
 * - [UiAction.OpenUrl] → `action_method = "open_url"`,
 *   legacy `method = "open_url"`,
 *   `params = { "url": <value> }`.
 *
 * Every payload carries `slot` so a plugin providing several
 * slots can route by slot in its canonical handler.
 */
/**
 * Canonical `plugin/onUIAction` result envelope —
 * wire-compatible with Rust
 * `crates/spp-protocol/src/methods/plugin.rs`:
 *
 * ```rust
 * pub struct OnUiActionResult {
 *     #[serde(default)]
 *     pub updated_ui: Option<UiDescriptor>,
 * }
 * ```
 *
 * `kotlinx.serialization` decodes a missing key into the
 * default `null`, so plugins that send
 * `{"updated_ui": null}` or `{}` decode to
 * `OnUiActionResult(updatedUi = null)` without error.
 */
@Serializable
data class OnUiActionResult(
  @SerialName("updated_ui") val updatedUi: UiDescriptor? = null
)

/**
 * Decode a `plugin/onUIAction` JSON-RPC `result` value into a
 * (possibly null) `UiDescriptor`. Accepts BOTH wire shapes the
 * generic dispatch bridge has to deal with:
 *
 * - canonical Rust SPP envelope
 *   `OnUiActionResult { updated_ui: Option<UiDescriptor> }`,
 *   produced by Rust plugins via the `spp-client` `client.rs`
 *   serialiser; AND
 * - the legacy direct-`UiDescriptor` body emitted by some
 *   Kotlin-native plugin services (e.g. rinq-multiprofile-
 *   plugin's `MultiProfileService.handleUIAction` returns
 *   `renderUI()` as the bare descriptor JSON).
 *
 * Decoding strategy: the canonical envelope has no
 * `root` field at top level (its only field is
 * `updated_ui`), while a bare `UiDescriptor` requires
 * `root`. We disambiguate by checking for `root` first.
 * If `root` is present, decode as `UiDescriptor`. Otherwise
 * decode as `OnUiActionResult` and unwrap `updatedUi`.
 *
 * Returns `null` when the response is `OnUiActionResult` with
 * `updated_ui = null` (plugin acknowledged the action but did
 * not produce a fresh descriptor); the donor should leave the
 * current descriptor in place.
 */
fun decodeOnUiActionResult(json: kotlinx.serialization.json.Json, result: JsonElement): UiDescriptor? {
  val obj = result as? JsonObject ?: return null
  return if (obj.containsKey("root")) {
    json.decodeFromJsonElement(UiDescriptor.serializer(), result)
  } else {
    val envelope = json.decodeFromJsonElement(OnUiActionResult.serializer(), result)
    envelope.updatedUi
  }
}

fun uiActionToOnUiActionParams(slot: String, action: UiAction, inputs: Map<String, String> = emptyMap()): JsonElement {
  return buildJsonObject {
    put("slot", slot)
    when (action) {
      is UiAction.PluginCall -> {
        put("action_method", action.method)
        put("method", action.method)
        put("params", JsonObject(action.params))
      }
      is UiAction.Submit -> {
        put("action_method", action.method)
        put("method", action.method)
        put("params", JsonObject(inputs.mapValues { JsonPrimitive(it.value) }))
      }
      is UiAction.Navigate -> {
        put("action_method", action.target)
        put("method", action.target)
        put("params", JsonObject(action.params))
      }
      is UiAction.OpenUrl -> {
        put("action_method", "open_url")
        put("method", "open_url")
        put("params", buildJsonObject { put("url", action.url) })
      }
    }
  }
}
