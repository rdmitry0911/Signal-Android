package org.signal.spp.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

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

  @Serializable @SerialName("text")
  data class Text(val value: String, val style: TextStyle? = null, val color: String? = null) : UiComponent()

  @Serializable @SerialName("button")
  data class Button(val title: String, val icon: String? = null, val style: ButtonStyle? = null, val action: UiAction) : UiComponent()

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

@Serializable
sealed class UiAction {
  @Serializable @SerialName("PluginCall")
  data class PluginCall(val method: String, val params: Map<String, JsonElement> = emptyMap()) : UiAction()

  @Serializable @SerialName("Navigate")
  data class Navigate(val target: String, val params: Map<String, JsonElement> = emptyMap()) : UiAction()

  @Serializable @SerialName("OpenUrl")
  data class OpenUrl(val url: String) : UiAction()

  @Serializable @SerialName("Submit")
  data class Submit(val method: String) : UiAction()
}
