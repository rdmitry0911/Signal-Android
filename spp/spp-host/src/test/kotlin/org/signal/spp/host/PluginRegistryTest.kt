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
