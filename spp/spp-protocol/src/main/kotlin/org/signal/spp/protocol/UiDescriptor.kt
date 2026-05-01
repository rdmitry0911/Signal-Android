package org.signal.spp.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames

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

  @Serializable @SerialName("input")
  data class Input(val placeholder: String, val value: String? = null, @SerialName("input_type") val inputType: InputType? = null, val action: UiAction) : UiComponent()

  @Serializable @SerialName("list")
  data class ComponentList(val items: List<ListItem> = emptyList()) : UiComponent()

  @Serializable @SerialName("divider")
  data object Divider : UiComponent()

  @Serializable @SerialName("spacer")
  data class Spacer(val size: Int? = null) : UiComponent()

  @Serializable @SerialName("indicator")
  data class Indicator(val color: String, val label: String? = null) : UiComponent()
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

  @Serializable @SerialName("submit")
  data class Submit(val method: String) : UiAction()
}
