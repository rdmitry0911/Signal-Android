package org.thoughtcrime.securesms.spp

import android.content.Context
import org.signal.core.util.logging.Log
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.host.PluginDiscovery
import org.signal.spp.host.PluginHostBinder
import org.signal.spp.host.PluginRegistry

/**
 * Singleton entry point for the SPP plugin system.
 * Initialized once during app startup, provides access to plugin components.
 * Discovers plugins, registers them, and auto-connects via bindService.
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

  val discoveredPlugins = mutableListOf<PluginDiscovery.DiscoveredPlugin>()

  private var earlyDiscovered = false

  /**
   * Lightweight discovery — only queries PackageManager for plugin manifests.
   * Called early in Application.onCreate() before AppStartup,
   * so PassphraseRequiredActivity can check hasAccountManagerPlugin().
   * Does NOT bind services — that happens in full init().
   */
  fun earlyDiscover(context: Context) {
    if (earlyDiscovered) return
    earlyDiscovered = true

    try {
      val discovered = PluginDiscovery(context).discoverPlugins()
      discoveredPlugins.clear()
      discoveredPlugins.addAll(discovered)
      android.util.Log.i("PluginSystem", "Early discovery: ${discovered.size} plugin(s)")

      // Check if migration between standard ↔ multi-account mode is needed
      if (AccountMigrator.checkAndMigrate(context)) {
        android.util.Log.i("PluginSystem", "Account migration performed, restart required")
        // Cold restart to pick up new data paths
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        if (intent != null) {
          intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
          context.startActivity(intent)
        }
        Runtime.getRuntime().exit(0)
      }

      // If account manager plugin found and passphrase not yet created,
      // auto-initialize so we skip the welcome/registration screens entirely.
      if (hasAccountManagerPlugin()) {
        if (!org.thoughtcrime.securesms.crypto.MasterSecretUtil.isPassphraseInitialized(context)) {
          org.thoughtcrime.securesms.crypto.MasterSecretUtil.generateMasterSecret(
            context,
            org.thoughtcrime.securesms.crypto.MasterSecretUtil.UNENCRYPTED_PASSPHRASE
          )
          android.util.Log.i("PluginSystem", "Auto-initialized passphrase for plugin-managed flow")
        }
        org.thoughtcrime.securesms.util.TextSecurePreferences.setPromptedPushRegistration(context, true)
      }
    } catch (e: Exception) {
      android.util.Log.w("PluginSystem", "Early discovery failed", e)
    }
  }

  fun init(context: Context) {
    if (initialized) return
    initialized = true

    Log.i(TAG, "Initializing plugin system")

    handlers = AndroidSignalHandlers(context.applicationContext)
    registry = PluginRegistry()
    // Per-plugin host-binder factory: each plugin connection
    // gets its OWN PluginHostBinder, scoped to that plugin's id
    // and approved capabilities. The lookup is dynamic so
    // future grant updates take effect without rebuilding the
    // binder. The plugin's manifest `requests` map keys are the
    // approved signal-namespace methods; methods outside that
    // set are rejected with capability-denied (-32001) and
    // never reach AndroidSignalHandlers.
    connectionManager = PluginConnectionManager(context) { pluginId ->
      PluginHostBinder(
        handlers = handlers,
        pluginId = pluginId,
        lookupApprovedMethods = {
          registry.get(pluginId)
            ?.manifest
            ?.requests
            ?.keys
            ?.toSet()
            ?: emptySet()
        }
      )
    }
    handlers.connectionManager = connectionManager

    val discovered = PluginDiscovery(context).discoverPlugins()
    discoveredPlugins.clear()
    discoveredPlugins.addAll(discovered)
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

      // Auto-connect to the plugin
      val connected = connectionManager.connectPlugin(plugin)
      if (connected) {
        registry.updateStatus(pluginId, PluginRegistry.RegisteredPlugin.Status.Connecting)
        Log.i(TAG, "Binding to plugin: $pluginId")
      }
    }
  }

  /**
   * Returns true if an account-management plugin is installed.
   * When present, the plugin takes over registration flow —
   * Rinq skips the welcome screen and shows Plugins tab directly.
   */
  fun hasAccountManagerPlugin(): Boolean {
    return discoveredPlugins.any { plugin ->
      plugin.manifest.provides.values.any { it.slot == "navigation.tab" } &&
        plugin.manifest.lifecycle.keepAlive
    }
  }

  fun shutdown() {
    if (initialized) {
      connectionManager.disconnectAll()
      Log.i(TAG, "Plugin system shut down")
    }
  }
}
