package org.thoughtcrime.securesms.spp

import android.content.Context
import org.signal.core.util.logging.Log
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.host.PluginDiscovery
import org.signal.spp.host.PluginRegistry

/**
 * Singleton entry point for the SPP plugin system.
 * Initialized once during app startup, provides access to plugin components.
 */
object PluginSystem {

  private val TAG = Log.tag(PluginSystem::class)

  lateinit var registry: PluginRegistry
    private set

  lateinit var connectionManager: PluginConnectionManager
    private set

  lateinit var handlers: AndroidSignalHandlers
    private set

  private var initialized = false

  fun init(context: Context) {
    if (initialized) return
    initialized = true

    Log.i(TAG, "Initializing plugin system")

    handlers = AndroidSignalHandlers()
    registry = PluginRegistry()
    connectionManager = PluginConnectionManager(context)

    val discovered = PluginDiscovery(context).discoverPlugins()
    Log.i(TAG, "Discovered ${discovered.size} plugin(s)")

    for (plugin in discovered) {
      val pluginId = plugin.manifest.plugin.id
      registry.register(
        pluginId,
        PluginRegistry.RegisteredPlugin(
          manifest = plugin.manifest,
          packageName = plugin.packageName
        )
      )
      Log.i(TAG, "Registered plugin: ${plugin.manifest.plugin.name} (${plugin.packageName})")
    }
  }
}
