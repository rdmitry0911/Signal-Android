package org.signal.spp.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the canonical Rust spp-protocol `UiAction` wire shape
 * (`crates/spp-protocol/src/ui_descriptor.rs` —
 * `#[serde(tag = "type", rename_all = "snake_case")]`) to the
 * Android decoder. Regression-guards the bug that A4a-bis
 * surfaced as `Plugin UI load error`: the prior PascalCase
 * `@SerialName` values rejected `{"type":"plugin_call",...}`.
 */
class UiActionWireShapeTest {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  @Test
  fun decodesPluginCallSnakeCase() {
    val wire = """{"type":"plugin_call","method":"add_account","params":{"foo":"bar"}}"""
    val decoded = json.decodeFromString(UiAction.serializer(), wire)
    assertTrue(decoded is UiAction.PluginCall)
    val pc = decoded as UiAction.PluginCall
    assertEquals("add_account", pc.method)
    assertEquals(JsonPrimitive("bar"), pc.params["foo"])
  }

  @Test
  fun decodesPluginCallEmptyParams() {
    val wire = """{"type":"plugin_call","method":"refresh"}"""
    val decoded = json.decodeFromString(UiAction.serializer(), wire)
    assertTrue(decoded is UiAction.PluginCall)
    assertEquals("refresh", (decoded as UiAction.PluginCall).method)
    assertTrue(decoded.params.isEmpty())
  }

  @Test
  fun decodesNavigateSnakeCase() {
    val wire = """{"type":"navigate","target":"profile_detail","params":{"id":"abc"}}"""
    val decoded = json.decodeFromString(UiAction.serializer(), wire)
    assertTrue(decoded is UiAction.Navigate)
    val nav = decoded as UiAction.Navigate
    assertEquals("profile_detail", nav.target)
    assertEquals(JsonPrimitive("abc"), nav.params["id"])
  }

  @Test
  fun decodesOpenUrlSnakeCase() {
    val wire = """{"type":"open_url","url":"https://example.com/help"}"""
    val decoded = json.decodeFromString(UiAction.serializer(), wire)
    assertTrue(decoded is UiAction.OpenUrl)
    assertEquals("https://example.com/help", (decoded as UiAction.OpenUrl).url)
  }

  @Test
  fun decodesSubmitSnakeCase() {
    val wire = """{"type":"submit","method":"save_profile"}"""
    val decoded = json.decodeFromString(UiAction.serializer(), wire)
    assertTrue(decoded is UiAction.Submit)
    assertEquals("save_profile", (decoded as UiAction.Submit).method)
  }

  /**
   * Pins the multi-profile plugin's exact `View::ProfileList`
   * descriptor button payload. Fixture string copied from a live
   * Android emulator post-tap dump after A4a-bis landed:
   * `{"type":"plugin_call","method":"add_account"}`.
   */
  @Test
  fun decodesMultiProfileAddAccountFixture() {
    val wire = """{"type":"plugin_call","method":"add_account"}"""
    val decoded = json.decodeFromString(UiAction.serializer(), wire)
    assertTrue(decoded is UiAction.PluginCall)
    val pc = decoded as UiAction.PluginCall
    assertEquals("add_account", pc.method)
    assertTrue(pc.params.isEmpty())
  }

  @Test
  fun decodesNestedListItemAction() {
    val wire = """
      {
        "title": "Default",
        "subtitle": "active",
        "indicator": "green",
        "action": {"type":"plugin_call","method":"activate_profile","params":{"profile_id":"primary"}}
      }
    """.trimIndent()
    val decoded = json.decodeFromString(ListItem.serializer(), wire)
    val action = decoded.action
    assertTrue(action is UiAction.PluginCall)
    assertEquals("activate_profile", (action as UiAction.PluginCall).method)
    assertEquals(JsonPrimitive("primary"), action.params["profile_id"])
  }

  @Test
  fun decodesProfileListDescriptorEnvelope() {
    val wire = """
      {
        "title": "Profiles",
        "root": {
          "type": "vstack",
          "spacing": 8,
          "children": [
            {
              "type": "list",
              "items": [
                {
                  "title": "Default",
                  "indicator": "green",
                  "action": {"type":"plugin_call","method":"activate_profile","params":{"id":"default"}}
                }
              ]
            },
            {
              "type": "button",
              "title": "Add Profile",
              "style": "primary",
              "action": {"type":"plugin_call","method":"add_account"}
            }
          ]
        }
      }
    """.trimIndent()
    val descriptor = json.decodeFromString(UiDescriptor.serializer(), wire)
    assertEquals("Profiles", descriptor.title)
    val root = descriptor.root
    assertTrue(root is UiComponent.Vstack)
    val children = (root as UiComponent.Vstack).children
    assertEquals(2, children.size)
    val list = children[0]
    assertTrue(list is UiComponent.ComponentList)
    val firstItem = (list as UiComponent.ComponentList).items[0]
    assertEquals("Default", firstItem.title)
    assertTrue(firstItem.action is UiAction.PluginCall)
    val button = children[1]
    assertTrue(button is UiComponent.Button)
    val btn = button as UiComponent.Button
    assertEquals("Add Profile", btn.title)
    assertTrue(btn.action is UiAction.PluginCall)
    assertEquals("add_account", (btn.action as UiAction.PluginCall).method)
  }

  /**
   * rinq-multiprofile-plugin's Kotlin-native
   * `MultiProfileService.kt` emits `{"type":"button","label":...}`
   * instead of canonical `title`. The donor accepts either form
   * via `@JsonNames("title", "label")` so the descriptor decodes
   * without forcing a plugin-side change. Generic — any plugin
   * still emitting `label` will decode.
   */
  @Test
  fun decodesButtonWithLegacyLabelAlias() {
    val wire = """
      {
        "type": "button",
        "label": "Add Account",
        "style": "primary",
        "action": {"type":"plugin_call","method":"add_account"}
      }
    """.trimIndent()
    val decoded = Json { ignoreUnknownKeys = true }
      .decodeFromString(UiComponent.serializer(), wire)
    assertTrue(decoded is UiComponent.Button)
    val btn = decoded as UiComponent.Button
    assertEquals("Add Account", btn.title)
    assertTrue(btn.action is UiAction.PluginCall)
  }

  /**
   * Same backward-compat for `Text.value` aliased from `content`.
   */
  @Test
  fun decodesTextWithLegacyContentAlias() {
    val wire = """{"type":"text","content":"Linked","style":"caption","color":"#009688"}"""
    val decoded = Json { ignoreUnknownKeys = true }
      .decodeFromString(UiComponent.serializer(), wire)
    assertTrue(decoded is UiComponent.Text)
    assertEquals("Linked", (decoded as UiComponent.Text).value)
  }

  /**
   * Decodes the rinq-multiprofile-plugin Kotlin-native fixture
   * end-to-end — the live wire shape captured from the running
   * MultiProfileService.kt renderUI() with one default account.
   */
  @Test
  fun decodesMultiProfileKotlinPluginFixture() {
    val wire = """
      {
        "title": "Accounts",
        "icon": "users",
        "root": {
          "type": "vstack",
          "spacing": 12,
          "children": [
            {
              "type": "hstack",
              "children": [
                {
                  "type": "button",
                  "label": "Default ●",
                  "style": "primary",
                  "action": {"type":"plugin_call","method":"switch_account","params":{"account_id":"default"}}
                },
                {"type":"text","content":"Linked","style":"caption","color":"#009688"},
                {"type":"spacer"}
              ]
            },
            {"type":"divider"},
            {
              "type": "button",
              "label": "Add Account",
              "style": "primary",
              "action": {"type":"plugin_call","method":"add_account"}
            }
          ]
        }
      }
    """.trimIndent()
    val descriptor = json.decodeFromString(UiDescriptor.serializer(), wire)
    assertEquals("Accounts", descriptor.title)
    val root = descriptor.root
    assertTrue(root is UiComponent.Vstack)
    val children = (root as UiComponent.Vstack).children
    val firstHstack = children[0] as UiComponent.Hstack
    val firstButton = firstHstack.children[0] as UiComponent.Button
    assertEquals("Default ●", firstButton.title)
    val firstText = firstHstack.children[1] as UiComponent.Text
    assertEquals("Linked", firstText.value)
    val addButton = children[2] as UiComponent.Button
    assertEquals("Add Account", addButton.title)
    assertEquals("add_account", (addButton.action as UiAction.PluginCall).method)
  }

  @Test
  fun roundTripPluginCall() {
    val action: UiAction = UiAction.PluginCall(
      method = "save",
      params = mapOf("k" to JsonPrimitive("v"))
    )
    val encoded = json.encodeToString(UiAction.serializer(), action)
    val decoded = json.decodeFromString(UiAction.serializer(), encoded)
    assertTrue(decoded is UiAction.PluginCall)
    assertEquals(action, decoded)
    assertTrue(
      "encoded JSON must use snake_case discriminator: $encoded",
      encoded.contains("\"type\":\"plugin_call\"")
    )
  }
}
