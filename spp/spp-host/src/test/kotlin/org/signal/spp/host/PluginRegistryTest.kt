package org.signal.spp.host

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.spp.protocol.LifecycleConfig
import org.signal.spp.protocol.PluginManifest
import org.signal.spp.protocol.PluginMeta
import org.signal.spp.protocol.ProvideDeclaration
import org.signal.spp.protocol.UiComponent
import org.signal.spp.protocol.UiDescriptor
import kotlin.concurrent.thread

class PluginRegistryTest {

  @Test
  fun `updateUiSlot emits and caches declared slot descriptors`() = runBlocking {
    val registry = PluginRegistry()
    registry.register(
      "plugin-a",
      PluginRegistry.RegisteredPlugin(
        manifest = manifestWithSlot("plugin-a", "navigation.tab"),
        packageName = "org.example.plugin"
      )
    )

    val updates = mutableListOf<PluginRegistry.UiSlotUpdate>()
    val ready = CompletableDeferred<Unit>()
    val collector = launch {
      ready.complete(Unit)
      registry.uiSlotUpdates.take(1).collect { updates += it }
    }
    ready.await()
    yield()

    val descriptor = UiDescriptor(
      title = "Profiles",
      root = UiComponent.Text(value = "Profiles")
    )
    assertTrue(
      registry.updateUiSlot(
        pluginId = "plugin-a",
        slot = "navigation.tab",
        descriptor = descriptor,
        slotInstanceId = "plugin-a::navigation.tab"
      )
    )

    collector.join()

    assertEquals(1, updates.size)
    assertEquals("plugin-a", updates.single().pluginId)
    assertEquals("navigation.tab", updates.single().slot)
    assertEquals("plugin-a::navigation.tab", updates.single().slotInstanceId)
    assertEquals(descriptor, updates.single().uiDescriptor)
    assertEquals(listOf("plugin-a" to descriptor), registry.getUiForSlot("navigation.tab"))
  }

  @Test
  fun `plugins that answer at the same time do not lose each other's screen`() {
    val registry = PluginRegistry()
    val ids = List(8) { "plugin-$it" }
    ids.forEach { registry.register(it, PluginRegistry.RegisteredPlugin(manifestWithSlot(it, "navigation.tab"), "org.example.plugin")) }

    ids.map { id ->
      thread { for (version in 1..500) registry.updateUiSlot(id, "navigation.tab", UiDescriptor(title = "$version", root = UiComponent.Text(value = id))) }
    }.forEach { it.join() }

    assertEquals(ids.map { it to "500" }, registry.getUiForSlot("navigation.tab").map { (id, descriptor) -> id to descriptor.title })
  }

  @Test
  fun `a screen that the plugin sends while it answers is not replaced by the older answer`() {
    val registry = PluginRegistry()
    registry.register("plugin", PluginRegistry.RegisteredPlugin(manifestWithSlot("plugin", "navigation.tab"), "org.example.plugin"))
    fun screen(text: String) = UiDescriptor(title = text, root = UiComponent.Text(value = text))
    fun shown() = registry.getUiForSlot("navigation.tab").single().second.title
    var now = "start"
    fun push(text: String) {
      now = text
      registry.updateUiSlot("plugin", "navigation.tab", screen(text))
    }

    // The answer was made before the other thread of the plugin was ready, and comes after its message.
    val answer = registry.storeAnswer("plugin", "navigation.tab", ask = { "adding".also { push("added") } }, askAgain = { now }, decode = ::screen)
    assertEquals("added", answer)
    assertEquals("added", shown())

    // The message was sent first this time, and the answer is the newer one.
    registry.storeAnswer("plugin", "navigation.tab", ask = { push("working"); now = "done"; now }, askAgain = { now }, decode = ::screen)
    assertEquals("done", shown())

    // Without a message in between the plugin is asked once.
    registry.storeAnswer("plugin", "navigation.tab", ask = { "quiet" }, askAgain = { error("asked again") }, decode = ::screen)
    assertEquals("quiet", shown())

    // An answer without a screen changes nothing. A plugin that always sends something is not asked for ever.
    registry.storeAnswer("plugin", "navigation.tab", ask = { "nothing" }, askAgain = { null }, decode = { null })
    assertEquals("quiet", shown())
    var questions = 0
    registry.storeAnswer("plugin", "navigation.tab", ask = { push("0"); "old" }, askAgain = { push("${++questions}"); "old" }, decode = ::screen)
    assertEquals("$questions", shown())
  }

  @Test
  fun `a plugin can take its screen back, also while it answers`() {
    val registry = PluginRegistry()
    registry.register("plugin", PluginRegistry.RegisteredPlugin(manifestWithSlot("plugin", "navigation.tab"), "org.example.plugin"))
    val screen = UiDescriptor(title = "call", root = UiComponent.Text(value = "call"))
    registry.updateUiSlot("plugin", "navigation.tab", screen)
    registry.removeUiSlot("plugin", "navigation.tab")
    assertTrue(registry.getUiForSlot("navigation.tab").isEmpty())

    registry.storeAnswer("plugin", "navigation.tab", ask = { "old".also { registry.removeUiSlot("plugin", "navigation.tab") } }, askAgain = { null }, decode = { screen })
    assertTrue(registry.getUiForSlot("navigation.tab").isEmpty())
    registry.removeUiSlot("unknown", "navigation.tab")
  }

  @Test
  fun `updateUiSlot rejects undeclared slots`() {
    val registry = PluginRegistry()
    registry.register(
      "plugin-b",
      PluginRegistry.RegisteredPlugin(
        manifest = manifestWithSlot("plugin-b", "settings.page"),
        packageName = "org.example.plugin"
      )
    )

    val descriptor = UiDescriptor(
      title = "Profiles",
      root = UiComponent.Text(value = "Profiles")
    )

    assertFalse(
      registry.updateUiSlot(
        pluginId = "plugin-b",
        slot = "navigation.tab",
        descriptor = descriptor
      )
    )
    assertTrue(registry.getUiForSlot("navigation.tab").isEmpty())
  }

  private fun manifestWithSlot(pluginId: String, slot: String): PluginManifest {
    return PluginManifest(
      plugin = PluginMeta(
        id = pluginId,
        name = "Example",
        version = "1.0.0"
      ),
      provides = mapOf(
        "ui_example" to ProvideDeclaration(
          method = "plugin/renderUI",
          description = "Renderable slot",
          slot = slot
        )
      ),
      lifecycle = LifecycleConfig()
    )
  }
}
