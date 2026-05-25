package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.signal.core.util.logging.Log
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.host.PluginDiscovery
import org.signal.spp.host.PluginHostBinder
import org.signal.spp.host.PluginRegistry
import org.signal.spp.protocol.PluginMethods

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
    connectionManager = PluginConnectionManager(
      context = context,
      hostBinderFactory = { pluginId ->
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
      },
      // MP-006/MP-008: when a plugin connects at startup, invoke the accepted
      // plugin/preMountProfile hook for the mounted default_profile so the
      // plugin can run its mounted-startup policy (idempotent pending import).
      // MP-004 v4: also emit the generic plugin/onProfileRemountComplete hook
      // on every mount completion (cold-restart-after-switch or first startup)
      // so the plugin's post-mount policy (manual_switch import drain) can
      // run via the existing signal/* primitives.
      // MP-007 v3: additionally emit plugin/onWake with reason="app_start" on
      // every plugin connection. This is the single MVP production wake
      // trigger shipped in MP-007 v3 message-only scope (residuals push /
      // call_push / resume / network_online deferred to follow-on closures).
      // Plugin enumerates inactive linked profiles and drives wake-drain.
      onPluginConnected = { pluginId ->
        notifyPreMountProfile(context, pluginId)
        notifyProfileRemountComplete(context, pluginId)
        notifyOnWake(context, pluginId, "app_start")
      }
    )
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

  /**
   * MP-007 production-call-push-metadata-threading v2 — predicate the donor's
   * `InactiveAccountDrainer` consults to gate the legacy `BackgroundNotifier`
   * fallback. Returns true when an account-manager-class plugin is discovered
   * AND registered (the multi-profile plugin owns `signal/showNotification`
   * dispatch via `drainProfileTransport`'s `call_offer` / message typed
   * events when present, so the legacy `BackgroundNotifier.showNewMessages`
   * + the v1-removed `BackgroundNotifier.showIncomingCall` must not double-
   * dispatch). NO-OP when the plugin is absent — the donor falls back to its
   * own legacy notifier. Reuses the `hasAccountManagerPlugin()` discovery
   * predicate (same source of truth used by Application.onCreate's
   * navigation-tab gate).
   *
   * @JvmStatic so the donor's Kotlin call site can resolve without a
   * companion-object indirection.
   */
  @JvmStatic
  fun hasMultiProfilePluginConnected(@Suppress("UNUSED_PARAMETER") context: Context): Boolean {
    return hasAccountManagerPlugin()
  }

  /**
   * MP-006/MP-008: invoke the accepted plugin/preMountProfile hook on a freshly
   * connected plugin for the currently-mounted default_profile (active_account).
   * Generic host wiring only — the plugin owns the mounted-startup policy
   * (idempotent pending-event import + conditional shell-state clear) and runs
   * it via the existing signal-namespace primitives. Safe on reconnect because
   * the import primitive is idempotent.
   *
   * MP-006 startup + pre-mount L3 proof (closure
   * rinq-mp-006-startup-premount-l3-proof v1): the host MUST also fire this
   * hook when no active_account marker exists (donor's
   * `AccountContextManager.getActiveAccountId` returns null), passing
   * `profile_id=""`. The plugin's preMountProfile handler distinguishes:
   *   * non-empty + matches a plugin Account.donorProfileId → Case A valid
   *     pointer (no repair);
   *   * empty (this missing-pointer branch) → Case B repair via plugin's
   *     first-linked-account selection + signal/setDefaultProfile flip;
   *   * non-empty but no matching plugin Account.donorProfileId → Case C
   *     deleted-profile pointer repair.
   * The previous early-return-on-null elided Case B entirely; that produced
   * a no-mount steady state with no chance for the plugin to recover. The
   * recovery itself is still owned by the plugin (this site is host wiring
   * only — no policy added on the donor side); the missing-pointer
   * notification simply ensures the SPP hook fires in ALL three cases the
   * plugin policy handles, instead of suppressing Case B at the host.
   */
  private fun notifyPreMountProfile(context: Context, pluginId: String) {
    val activeId = AccountContextManager.getActiveAccountId(context).orEmpty()
    val params = buildJsonObject { put("profile_id", activeId) }
    CoroutineScope(Dispatchers.IO).launch {
      try {
        connectionManager.notifyPlugin(pluginId, PluginMethods.PRE_MOUNT_PROFILE, params)
        Log.i(TAG, "preMountProfile sent to $pluginId for default_profile=$activeId")
      } catch (e: Exception) {
        Log.w(TAG, "Failed to send preMountProfile to $pluginId", e)
      }
    }
  }

  /**
   * MP-004 v4 — generic post-mount completion emitter. Fires on EVERY plugin
   * connection (cold-restart-after-switch as well as a clean startup) carrying
   * the mounted profile_id and the reason recorded in the donor-side
   * `.last_remount_reason` marker file (written by AndroidSignalHandlers
   * `handleRemountProfile`). Defaults to "startup_mount" when the marker is
   * absent. Plugin defensive-ignores when the switch-flow flag is absent or
   * the reason isn't "manual_switch" — generic emitter, plugin-side policy
   * gate. Verifier failure-branches sub-case 3a/3b drive the suppress toggle
   * `debug.rinq.suppressProfileRemountComplete` via `adb shell setprop` to
   * simulate a missing callback.
   */
  private fun notifyProfileRemountComplete(context: Context, pluginId: String) {
    val activeId = AccountContextManager.getActiveAccountId(context) ?: return

    if (org.thoughtcrime.securesms.BuildConfig.DEBUG &&
        AndroidSignalHandlers.debugSystemProperty("debug.rinq.suppressProfileRemountComplete") == "true") {
      Log.i(TAG, "onProfileRemountComplete SUPPRESSED via debug.rinq.suppressProfileRemountComplete for plugin=$pluginId default_profile=$activeId")
      return
    }

    val reasonMarker = java.io.File(context.filesDir, ".last_remount_reason")
    val reason = if (reasonMarker.isFile) {
      try { reasonMarker.readText().trim().ifEmpty { "startup_mount" } } catch (_: Exception) { "startup_mount" }
    } else {
      "startup_mount"
    }
    val params = buildJsonObject {
      put("profile_id", activeId)
      put("reason", reason)
    }
    CoroutineScope(Dispatchers.IO).launch {
      try {
        connectionManager.notifyPlugin(pluginId, PluginMethods.ON_PROFILE_REMOUNT_COMPLETE, params)
        Log.i(TAG, "onProfileRemountComplete sent to $pluginId profile_id=$activeId reason=$reason")
      } catch (e: Exception) {
        Log.w(TAG, "Failed to send onProfileRemountComplete to $pluginId", e)
      }
    }
  }

  /**
   * MP-007 v3 — generic wake-trigger dispatch. Fires plugin/onWake({reason}) on
   * the connected plugin so it can run its wake-drain orchestration over
   * inactive linked profiles (signal/getProfileTransportCredentials +
   * signal/drainProfileTransport per inactive profile B; donor writes encrypted
   * envelope bytes to <accountDir(B)>/pending/<event_id>.bin; plugin issues
   * signal/updateShellState + signal/showNotification for message-typed events).
   *
   * Trigger reason at MP-007 v3 scope: only "app_start" (production hook —
   * called from onPluginConnected above; cold-restart per plugin connection).
   * Residual production triggers (push / call_push / resume / network_online)
   * are deferred to follow-on closures; the helper is reusable when those
   * triggers ship — call notifyOnWake(context, pluginId, "push") etc. from
   * the respective receiver call sites.
   *
   * Visibility: `internal` so the localfixture flavor's
   * LocalfixtureSeedReceiver.ACTION_TRIGGER_WAKE handler can re-trigger the
   * SAME dispatch primitive for verifier re-tests (idempotency assertions).
   * The localfixture sourceSet is in the same Kotlin module as `main`, so
   * module-internal visibility is accessible from that receiver while
   * remaining inaccessible to plugins or external callers.
   */
  internal fun notifyOnWake(context: Context, pluginId: String, reason: String) {
    val params = buildJsonObject { put("reason", reason) }
    CoroutineScope(Dispatchers.IO).launch {
      try {
        connectionManager.notifyPlugin(pluginId, PluginMethods.ON_WAKE, params)
        Log.i(TAG, "onWake sent to $pluginId reason=$reason")
      } catch (e: Exception) {
        Log.w(TAG, "Failed to send onWake to $pluginId reason=$reason", e)
      }
    }
  }

  /**
   * MP-007 wake-trigger-routing — public broadcast convenience for the donor's
   * production hook sites (FcmReceiveService, ApplicationContext.onForeground,
   * NetworkConstraintObserver). Iterates discoveredPlugins and invokes the
   * existing internal per-plugin notifyOnWake for each connected plugin id.
   *
   * `@JvmStatic` so Java hook sites in `app/src/main` can call
   * `PluginSystem.notifyAllPluginsOnWake(context, reason)` without dealing with
   * Kotlin object-instance access or internal-visibility name mangling. NOT an
   * SPP method; donor-internal Kotlin convenience added explicitly by contract
   * §3 S1 ("if absent or not yet reason-agnostic: planner adds a minimal
   * generic dispatcher method that accepts a string `reason`") — the per-plugin
   * `notifyOnWake` IS already reason-agnostic, this just spares the three Java
   * call sites from duplicating the `discoveredPlugins` iteration.
   *
   * The per-plugin `notifyOnWake` above remains `internal` and UNCHANGED.
   */
  @JvmStatic
  fun notifyAllPluginsOnWake(context: Context, reason: String) {
    val pluginIds = discoveredPlugins.map { it.manifest.plugin.id }
    if (pluginIds.isEmpty()) {
      Log.i(TAG, "notifyAllPluginsOnWake: no discovered plugins; reason=$reason no-op")
      return
    }
    for (pluginId in pluginIds) {
      notifyOnWake(context, pluginId, reason)
    }
  }

  /**
   * MP-002 add-profile L3 matrix proof — broadcast convenience for the
   * localfixture TRIGGER_UI_ACTION seed action. Iterates discoveredPlugins
   * and invokes the SAME `plugin/onUIAction` REQUEST path that
   * `PluginDetailScreen` uses when a user taps a rendered UI control
   * (`connectionManager.sendToPlugin(pluginId, PluginMethods.ON_UI_ACTION,
   * params)` → plugin's `binder.handleMessage` → `handleUIAction`).
   * NOT an SPP method; donor-internal Kotlin convenience that keeps the
   * verifier's UI-boundary acceptance test through the public SPP request
   * path rather than reaching into a private plugin helper or sending a
   * one-way notification (the plugin's handleNotification dispatcher does
   * NOT have a `plugin/onUIAction` branch — UI actions are synchronous
   * requests in production).
   *
   * `params` carries the JSON-RPC `params` shape the plugin's
   * `handleUIAction` expects — typically `{action_method: <name>, params:
   * { ... }}` or the legacy `{method: <name>, params: { ... }}` envelope
   * per the existing plugin dispatch at `MultiProfileService.kt`.
   */
  @JvmStatic
  fun notifyPluginUIAction(context: Context, params: kotlinx.serialization.json.JsonElement) {
    val pluginIds = discoveredPlugins.map { it.manifest.plugin.id }
    if (pluginIds.isEmpty()) {
      Log.i(TAG, "notifyPluginUIAction: no discovered plugins; no-op")
      return
    }
    CoroutineScope(Dispatchers.IO).launch {
      for (pluginId in pluginIds) {
        try {
          val response = connectionManager.sendToPlugin(pluginId, PluginMethods.ON_UI_ACTION, params)
          Log.i(TAG, "notifyPluginUIAction sent to $pluginId params=$params response=$response")
        } catch (e: Exception) {
          Log.w(TAG, "Failed to send notifyPluginUIAction to $pluginId", e)
        }
      }
    }
  }

  fun shutdown() {
    if (initialized) {
      connectionManager.disconnectAll()
      Log.i(TAG, "Plugin system shut down")
    }
  }
}
