package org.signal.spp.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

  // ── OnUiActionParams dispatch payload ─────────────────────────
  // Verifies the donor-side compatibility bridge that emits BOTH
  // the canonical Rust `OnUiActionParams { slot, action_method,
  // params }` shape AND the legacy `method` key the current
  // Kotlin-native plugin services read.

  @Test
  fun dispatchPluginCallEmitsCanonicalAndLegacyKeys() {
    val payload = uiActionToOnUiActionParams(
      slot = "navigation.tab",
      action = UiAction.PluginCall(
        method = "add_account",
        params = mapOf("source" to JsonPrimitive("ui"))
      )
    )
    val obj = payload.jsonObject
    assertEquals("navigation.tab", obj["slot"]!!.jsonPrimitive.content)
    assertEquals("add_account", obj["action_method"]!!.jsonPrimitive.content)
    assertEquals("add_account", obj["method"]!!.jsonPrimitive.content)
    assertEquals(
      JsonPrimitive("ui"),
      obj["params"]!!.jsonObject["source"]
    )
  }

  @Test
  fun dispatchPluginCallEmptyParamsEmitsEmptyParamsObject() {
    val payload = uiActionToOnUiActionParams(
      slot = "navigation.tab",
      action = UiAction.PluginCall(method = "refresh")
    )
    val obj = payload.jsonObject
    assertEquals("refresh", obj["action_method"]!!.jsonPrimitive.content)
    assertEquals("refresh", obj["method"]!!.jsonPrimitive.content)
    assertTrue(obj["params"]!!.jsonObject.isEmpty())
  }

  @Test
  fun dispatchSubmitEmitsCanonicalAndLegacyKeys() {
    val payload = uiActionToOnUiActionParams(
      slot = "navigation.tab",
      action = UiAction.Submit(method = "save_profile")
    )
    val obj = payload.jsonObject
    assertEquals("navigation.tab", obj["slot"]!!.jsonPrimitive.content)
    assertEquals("save_profile", obj["action_method"]!!.jsonPrimitive.content)
    assertEquals("save_profile", obj["method"]!!.jsonPrimitive.content)
    assertTrue(obj["params"]!!.jsonObject.isEmpty())
  }

  @Test
  fun dispatchNavigateEmitsTargetAsActionMethodAndLegacyMethod() {
    val payload = uiActionToOnUiActionParams(
      slot = "settings.page",
      action = UiAction.Navigate(
        target = "profile_detail",
        params = mapOf("id" to JsonPrimitive("default"))
      )
    )
    val obj = payload.jsonObject
    assertEquals("settings.page", obj["slot"]!!.jsonPrimitive.content)
    assertEquals("profile_detail", obj["action_method"]!!.jsonPrimitive.content)
    assertEquals("profile_detail", obj["method"]!!.jsonPrimitive.content)
    assertEquals(
      JsonPrimitive("default"),
      obj["params"]!!.jsonObject["id"]
    )
  }

  @Test
  fun dispatchOpenUrlEmitsOpenUrlMethodAndUrlParam() {
    val payload = uiActionToOnUiActionParams(
      slot = "navigation.tab",
      action = UiAction.OpenUrl(url = "https://example.com/help")
    )
    val obj = payload.jsonObject
    assertEquals("open_url", obj["action_method"]!!.jsonPrimitive.content)
    assertEquals("open_url", obj["method"]!!.jsonPrimitive.content)
    assertEquals(
      JsonPrimitive("https://example.com/help"),
      obj["params"]!!.jsonObject["url"]
    )
  }

  @Test
  fun dispatchSlotIsNeverNullOrMissing() {
    // Generic invariant — the donor must always emit `slot`.
    // Verifier asserts this for every variant so a downstream
    // canonical handler can route by slot regardless of which
    // UiAction subtype the plugin emitted.
    listOf(
      UiAction.PluginCall(method = "x"),
      UiAction.Submit(method = "y"),
      UiAction.Navigate(target = "z"),
      UiAction.OpenUrl(url = "https://e.com")
    ).forEach { action ->
      val obj = uiActionToOnUiActionParams("any.slot", action).jsonObject
      assertEquals("any.slot", obj["slot"]!!.jsonPrimitive.content)
      assertNull("legacy `params.action` must NOT be emitted", obj["action"])
    }
  }

  // ── OnUiActionResult response decoding ──────────────────────
  // Pins the donor's response-shape compatibility bridge that
  // accepts BOTH the canonical Rust
  // `OnUiActionResult { updated_ui }` envelope AND the legacy
  // direct-`UiDescriptor` body emitted by Kotlin-native plugin
  // services. Per audit decision
  // `commit-approval/decisions/COMMIT_DECISION_req_20260501T172200Z_android_ui_e2e_a4b_dispatch_bridge.md`
  // blocking finding #2.

  @Test
  fun decodeOnUiActionResultAcceptsCanonicalEnvelope() {
    val wire = """
      {
        "updated_ui": {
          "title": "Profiles",
          "root": {"type":"vstack","children":[{"type":"divider"}]}
        }
      }
    """.trimIndent()
    val result = json.parseToJsonElement(wire)
    val descriptor = decodeOnUiActionResult(json, result)
    assertEquals("Profiles", descriptor?.title)
    assertTrue(descriptor?.root is UiComponent.Vstack)
  }

  @Test
  fun decodeOnUiActionResultAcceptsCanonicalEnvelopeWithNullUpdatedUi() {
    val wire = """{"updated_ui": null}"""
    val result = json.parseToJsonElement(wire)
    val descriptor = decodeOnUiActionResult(json, result)
    assertNull(descriptor)
  }

  @Test
  fun decodeOnUiActionResultAcceptsCanonicalEnvelopeWithMissingUpdatedUi() {
    // Rust serde with `#[serde(default)]` produces `{}` when
    // `updated_ui` is `None` — kotlinx default for
    // `Option<UiDescriptor>` mapped Kotlin-side as
    // `UiDescriptor? = null` decodes the empty object the
    // same way.
    val wire = """{}"""
    val result = json.parseToJsonElement(wire)
    val descriptor = decodeOnUiActionResult(json, result)
    assertNull(descriptor)
  }

  @Test
  fun decodeOnUiActionResultAcceptsLegacyDirectDescriptor() {
    // The rinq-multiprofile-plugin Kotlin-native
    // `MultiProfileService.handleUIAction` returns the bare
    // descriptor as `result`, no `updated_ui` envelope.
    // Donor must accept both wire shapes.
    val wire = """
      {
        "title": "Accounts",
        "root": {
          "type": "vstack",
          "children": [
            {"type":"button","label":"Add Account","action":{"type":"plugin_call","method":"add_account"}}
          ]
        }
      }
    """.trimIndent()
    val result = json.parseToJsonElement(wire)
    val descriptor = decodeOnUiActionResult(json, result)
    assertEquals("Accounts", descriptor?.title)
    assertTrue(descriptor?.root is UiComponent.Vstack)
    val children = (descriptor!!.root as UiComponent.Vstack).children
    assertTrue(children[0] is UiComponent.Button)
    assertEquals("Add Account", (children[0] as UiComponent.Button).title)
  }

  @Test
  fun decodeOnUiActionResultDistinguishesByRootKey() {
    // Disambiguation contract: presence of top-level `root`
    // means a bare UiDescriptor; absence means the canonical
    // envelope. Here the canonical envelope's inner descriptor
    // also has a `root` field, but the top-level object does
    // NOT — the wrapper's only top-level field is
    // `updated_ui`. The decoder must descend into
    // `updated_ui` and not mistake the inner descriptor as
    // the top-level one.
    val canonical = """{"updated_ui":{"title":"X","root":{"type":"divider"}}}"""
    val direct = """{"title":"Y","root":{"type":"divider"}}"""
    val canonicalResult = decodeOnUiActionResult(json, json.parseToJsonElement(canonical))
    val directResult = decodeOnUiActionResult(json, json.parseToJsonElement(direct))
    assertEquals("X", canonicalResult?.title)
    assertEquals("Y", directResult?.title)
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

  @Test
  fun submitSendsTheValuesOfAllNamedInputs() {
    val wire = """
      {"root":{"type":"vstack","children":[
        {"type":"input","name":"server","placeholder":"Server","value":"https://a.example","input_type":"text"},
        {"type":"hstack","children":[{"type":"input","name":"key","placeholder":"Key","input_type":"password"}]},
        {"type":"input","placeholder":"No name"},
        {"type":"button","title":"Save","action":{"type":"submit","method":"save"}}
      ]}}
    """
    val descriptor = json.decodeFromString(UiDescriptor.serializer(), wire)
    val inputs = descriptor.root.inputValues()
    assertEquals(mapOf("server" to "https://a.example", "key" to ""), inputs)

    val button = (descriptor.root as UiComponent.Vstack).children.last() as UiComponent.Button
    val params = uiActionToOnUiActionParams("settings.page", button.action, inputs + ("key" to "secret")).jsonObject
    assertEquals("save", params["action_method"]!!.jsonPrimitive.content)
    assertEquals(
      JsonObject(mapOf("server" to JsonPrimitive("https://a.example"), "key" to JsonPrimitive("secret"))),
      params["params"]
    )
  }
}
