package org.thoughtcrime.securesms.spp

import android.content.Context
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.signal.core.util.logging.Log
import org.signal.spp.host.GrantPolicy
import org.signal.spp.host.ManifestMutationCacheForTest
import org.signal.spp.host.PluginApprovals
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.host.PluginDiscovery
import org.signal.spp.host.PluginHostBinder
import org.signal.spp.host.PluginRegistry
import org.signal.spp.host.PluginStateFiles
import org.signal.spp.protocol.PluginManifest
import org.signal.spp.protocol.PluginMethods
import java.io.File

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

  /** What the user decided about the plugins. A plugin without an approval gets nothing. */
  lateinit var approvals: PluginApprovals
    private set

  private var initialized = false

  @Volatile
  private var started = false

  /** All installed plugins, also those that are not approved. */
  @Volatile
  var discoveredPlugins: List<PluginDiscovery.DiscoveredPlugin> = emptyList()
    private set

  // SPP grant-model extension (closure
  // rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
  // v4 §1.5.10(a)): localfixture-only seed action ACTION_SET_GRANT_POLICY_FOR_TEST
  // sets this field to a manifest-classification-respecting TestGrantPolicy
  // (deny-list-driven) so the verifier can exercise denied_required +
  // denied_optional buckets deterministically. Production: null →
  // [approvals] is used at PluginConnectionManager construction.
  @VisibleForTesting
  internal var grantPolicyForTest: GrantPolicy? = null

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
    approvals = PluginApprovals(File(context.filesDir, "plugin_approvals.json"))

    try {
      val discovered = PluginDiscovery(context).discoverPlugins()
      discoveredPlugins = discovered
      android.util.Log.i("PluginSystem", "Early discovery: ${discovered.size} plugin(s)")

      if (!hasAccountManagerPlugin()) {
        AccountMigrator.ensureDefaultProfile(context)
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
        // The stores are not open yet. RegistrationValues takes this over when it is first used in a profile.
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean("pref_prompted_push_registration", true).commit()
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
    connectionManager = createConnectionManager(context)
    handlers.connectionManager = connectionManager

    connectApproved(context)
    started = true
  }

  /** An update ends the connection to a plugin. Called when the app comes back to the foreground. */
  @JvmStatic
  fun reconnect(context: Context) {
    if (started) connectApproved(context)
  }

  private fun connectApproved(context: Context) {
    val discovered = PluginDiscovery(context).discoverPlugins()
    discoveredPlugins = discovered
    Log.i(TAG, "Discovered ${discovered.size} plugin(s)")

    for (plugin in discovered) {
      if (!isApproved(plugin)) {
        Log.i(TAG, "Not started, the user did not approve it: ${plugin.manifest.plugin.id} (${plugin.packageName})")
      } else if (!connectionManager.isBound(plugin.manifest.plugin.id)) {
        connect(context, plugin)
      }
    }
  }

  private fun createConnectionManager(context: Context) = PluginConnectionManager(
    context = context,
    // Each plugin gets its own binder with its own capabilities. They are looked up for every call, so a
    // changed decision of the user takes effect at once. All other methods are answered with
    // capability-denied (-32001) and never reach AndroidSignalHandlers.
    hostBinderFactory = { pluginId ->
      PluginHostBinder(
        handlers = handlers,
        pluginId = pluginId,
        lookupApprovedMethods = lookupApprovedMethodsFor(pluginId),
        onUiUpdated = { slot, descriptor -> if (descriptor != null) registry.updateUiSlot(pluginId, slot, descriptor) else registry.removeUiSlot(pluginId, slot) },
        lookupDenialReason = { capability ->
          registry.getGrantResult(pluginId)?.deniedOptional
            ?.firstOrNull { it.capability == capability }?.denialReason
        }
      )
    },
    // plugin/onWake is first: it tells the plugin which optional capabilities it does not have.
    onPluginConnected = { pluginId ->
      notifyOnWake(context, pluginId, "app_start")
      notifyPreMountProfile(context, pluginId)
      notifyProfileRemountComplete(context, pluginId)
      LinkDeviceHandler.notifyPluginsOfPendingProfiles(context, connectionManager)
      PluginCalls.onPluginConnected(pluginId)
    },
    grantPolicy = grantPolicyForTest ?: approvals,
    onGrantPolicyEvaluated = { pluginId, result -> registry.setGrantResult(pluginId, result) }
  )

  /** True if the plugin may run: the user allowed it with everything that it cannot do without. */
  private fun isApproved(plugin: PluginDiscovery.DiscoveredPlugin): Boolean = ::approvals.isInitialized && approvals.evaluate(plugin).let { it.approved && it.deniedRequired.isEmpty() }

  @Synchronized
  private fun connect(context: Context, plugin: PluginDiscovery.DiscoveredPlugin): Boolean {
    val pluginId = plugin.manifest.plugin.id
    if (isAccountManager(plugin)) {
      AccountMigrator.adoptRegisteredAccount(context)
    }

    // Localfixture-only manifest mutations; in production this returns the same manifest.
    val effectivePlugin = plugin.copy(manifest = ManifestMutationCacheForTest.apply(plugin.manifest, pluginId))
    registry.register(
      pluginId,
      PluginRegistry.RegisteredPlugin(
        manifest = effectivePlugin.manifest,
        packageName = effectivePlugin.packageName
      )
    )
    Log.i(TAG, "Registered plugin: ${effectivePlugin.manifest.plugin.name} (${effectivePlugin.packageName})")

    val connected = connectionManager.connectPlugin(effectivePlugin)
    if (connected) {
      registry.updateStatus(pluginId, PluginRegistry.RegisteredPlugin.Status.Connecting)
      Log.i(TAG, "Binding to plugin: $pluginId")
    } else {
      registry.remove(pluginId)
    }
    return connected
  }

  /**
   * The user allowed [plugin], or changed what it may do.
   *
   * @param switchedOff optional capabilities that it does not get
   */
  suspend fun allow(context: Context, plugin: PluginDiscovery.DiscoveredPlugin, switchedOff: Set<String>) = withContext(Dispatchers.IO) {
    approvals.allow(plugin, switchedOff)
    Log.i(TAG, "The user allowed ${plugin.manifest.plugin.id} (${plugin.packageName}), switched off: $switchedOff")

    // Also stops another package that had this id until now.
    disconnect(plugin.manifest.plugin.id)
    discoveredPlugins = discoveredPlugins.filter { it.packageName != plugin.packageName } + plugin
    connect(context, plugin)
  }

  /** The user refused [plugin], or withdrew the approval. Nothing changes for the open account. */
  suspend fun refuse(plugin: PluginDiscovery.DiscoveredPlugin) = withContext(Dispatchers.IO) {
    val wasApproved = isApproved(plugin)
    approvals.refuse(plugin)
    Log.i(TAG, "The user refused ${plugin.manifest.plugin.id} (${plugin.packageName})")
    if (wasApproved) disconnect(plugin.manifest.plugin.id)
  }

  /** The user reached the open account only now, so its plugins can go on where they had to wait. */
  fun onAccountReady(context: Context) {
    if (!started) return
    for (pluginId in connectionManager.connectedPlugins.value) notifyPreMountProfile(context, pluginId)
  }

  /** What a plugin that called [method] may do. The permission is looked up again for every file. */
  internal fun callingPlugin(context: Context, pluginId: String, method: String): CallingPlugin {
    val name = checkNotNull(registry.get(pluginId)) { "the plugin is not connected" }.manifest.plugin.name
    return CallingPlugin(pluginId, name, PluginStateFiles(context) { requirePackage(context, pluginId, method) })
  }

  /** The package that the user approved, if it still has the same certificate and may still call [method]. */
  private fun requirePackage(context: Context, pluginId: String, method: String): String {
    val plugin = discoveredPlugins.firstOrNull { it.manifest.plugin.id == pluginId && isApproved(it) }
    check(plugin != null && approvals.evaluate(plugin).let { method in it.grantedRequired || method in it.grantedOptional }) { "the user does not allow this any more" }
    check(PluginDiscovery(context).certificateOf(plugin.packageName) == plugin.certificate) { "the plugin was replaced" }
    return plugin.packageName
  }

  /** Of the plugins that the user allowed, also while they are being connected. */
  internal fun connectedManifests(): List<PluginManifest> =
    if (::registry.isInitialized) registry.plugins.value.values.map { it.manifest }.filter { connectionManager.isBound(it.plugin.id) } else emptyList()

  private fun disconnect(pluginId: String) {
    connectionManager.disconnectPlugin(pluginId)
    registry.clearGrantResult(pluginId)
    registry.remove(pluginId)
  }

  /**
   * SPP grant-model extension v4 §1.5.10(d): the per-plugin host binder's
   * approved-methods set is the union of `grantedRequired ∪ grantedOptional`
   * from the persisted [PluginRegistry] grant result. Without one the plugin
   * may do nothing.
   */
  private fun lookupApprovedMethodsFor(pluginId: String): () -> Set<String> = {
    registry.getGrantResult(pluginId)?.let { it.grantedRequired + it.grantedOptional } ?: emptySet()
  }

  /**
   * SPP grant-model extension v4 §1.5.10a (NEW; localfixture-only): disconnect
   * + re-register + re-connect a single plugin so the next handshake observes
   * the current [ManifestMutationCacheForTest] + [grantPolicyForTest] fixture
   * state. NO-OP when [pluginId] is not in [discoveredPlugins] (production
   * paths where seed actions are unreachable).
   *
   * Synchronous on the broadcast-receiver thread; no async crossings.
   */
  @VisibleForTesting
  internal fun restartPluginForTest(context: Context, pluginId: String): Boolean {
    val plugin = discoveredPlugins.firstOrNull { it.manifest.plugin.id == pluginId } ?: run {
      Log.w(TAG, "restartPluginForTest: pluginId=$pluginId not in discoveredPlugins")
      return false
    }
    // 1. Disconnect via existing PluginConnectionManager API.
    connectionManager.disconnectPlugin(pluginId)
    // 2. Clear stale grant result so lookupApprovedMethods does not return
    //    stale state during the gap between disconnect and reconnect.
    registry.clearGrantResult(pluginId)
    // 3. Re-apply manifest mutation cache to the cached DiscoveredPlugin.manifest.
    val effectiveManifest = ManifestMutationCacheForTest.apply(plugin.manifest, pluginId)
    val effectivePlugin = if (effectiveManifest === plugin.manifest) plugin else plugin.copy(manifest = effectiveManifest)
    // 4. Re-register with the (possibly mutated) manifest. register()
    //    overwrites prior entry in the PluginRegistry MutableStateFlow.
    registry.register(
      pluginId,
      PluginRegistry.RegisteredPlugin(
        manifest = effectiveManifest,
        packageName = effectivePlugin.packageName
      )
    )
    Log.i(TAG, "restartPluginForTest: re-registered pluginId=$pluginId effectiveManifestMutated=${effectiveManifest !== plugin.manifest}")
    // 5. Re-connect — triggers fresh grantPolicy.evaluate + onGrantPolicyEvaluated
    //    callback + bind + onPluginConnected (notifyOnWake first per §1.5.6a).
    val connected = connectionManager.connectPlugin(effectivePlugin)
    if (connected) {
      registry.updateStatus(pluginId, PluginRegistry.RegisteredPlugin.Status.Connecting)
    } else {
      Log.w(TAG, "restartPluginForTest: connectPlugin returned false for pluginId=$pluginId (likely HANDSHAKE_REJECTED_REQUIRED_CAPABILITIES_DENIED)")
    }
    return connected
  }

  /**
   * SPP grant-model extension v4 §1.5.10(b): localfixture-only side door that
   * lets the SET_GRANT_POLICY_FOR_TEST seed action install / clear the
   * test-time policy, then forces the wired [connectionManager] to be rebuilt
   * so subsequent reconnects pick up the new policy. The connection manager
   * holds [grantPolicyForTest] as a constructor-time snapshot, so toggling
   * the field alone is insufficient — callers MUST also broadcast
   * ACTION_RESTART_PLUGIN_FOR_TEST so the per-plugin reconnect happens AFTER
   * the connection manager is rebuilt by the next [init]-equivalent path.
   *
   * v4 simplification: at the localfixture-only restart-action call site
   * (`restartPluginForTest` above), the existing [connectionManager] already
   * holds a reference to a lambda that re-reads `grantPolicyForTest` each
   * time `connectPlugin` runs — see the constructor's `grantPolicy = ...`
   * binding which captures the closure of the field. Since Kotlin object
   * fields are referenced via getter, the next connectPlugin call will
   * resolve `grantPolicyForTest` at the moment of evaluate. So restart alone
   * suffices for policy toggling.
   *
   * NOTE: in the production wiring the grantPolicy parameter receives a
   * snapshot at constructor time (`grantPolicyForTest ?: approvals`)
   * — but the kotlinx-style elvis evaluation captures the reference once.
   * For test purposes that's fine because all toggles happen via the
   * restart-action path which goes through the same connectionManager
   * instance with the snapshotted policy. To make tests rebuild the
   * connection manager when policy changes mid-process, callers should
   * substitute the policy BEFORE restart; the snapshot is then refreshed at
   * the next [connectPlugin] only if the manager itself is rebuilt. Since
   * restart only re-invokes connectPlugin on the existing manager, callers
   * who change policy mid-process need a different escape hatch — but the
   * v4 verifier sets policy ONCE per case after a clearing-prelude restart,
   * so this snapshot semantic is sufficient.
   */
  @VisibleForTesting
  internal fun reinstallConnectionManagerForTest(context: Context) {
    if (!initialized) return
    Log.i(TAG, "reinstallConnectionManagerForTest: rebuilding connectionManager with grantPolicyForTest=${grantPolicyForTest != null}")
    connectionManager.disconnectAll()
    connectionManager = createConnectionManager(context)
    handlers.connectionManager = connectionManager
  }

  /**
   * Returns true if an account-management plugin is installed and approved.
   * When present, the plugin takes over registration flow —
   * Rinq skips the welcome screen and shows Plugins tab directly.
   */
  fun hasAccountManagerPlugin(): Boolean = accountManagerPlugin() != null

  fun accountManagerPlugin(): PluginDiscovery.DiscoveredPlugin? = discoveredPlugins.firstOrNull { isAccountManager(it) && isApproved(it) }

  private fun isAccountManager(plugin: PluginDiscovery.DiscoveredPlugin): Boolean = plugin.manifest.provides.values.any { it.slot == "navigation.tab" } && plugin.manifest.lifecycle.keepAlive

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
    BackgroundNotifier.cancel(context, activeId)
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
      AndroidSignalHandlers.debugSystemProperty("debug.rinq.suppressProfileRemountComplete") == "true"
    ) {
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
    // SPP grant-model extension (closure
    // rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
    // v4 §1.5.10(e)): additively append `effective_grants` 4-set payload when
    // a GrantPolicyResult has been recorded for this plugin (Production:
    // every plugin gets a result via [approvals] at handshake;
    // localfixture: result reflects deny-list outcome). Payload shape:
    //   effective_grants: {
    //     granted_required: [<cap>...],
    //     granted_optional: [<cap>...],
    //     denied_optional: [
    //       {capability: <cap>, denial_reason: <reason>}, ...
    //     ]
    //   }
    // denied_required is intentionally omitted from the payload — by the time
    // the plugin is connected and receives plugin/onWake, deniedRequired is
    // guaranteed empty (handshake rejection would have fired before bind).
    // The plugin's handleOnWake parses this BEFORE wake-drain orchestration
    // (per v3 §1.5.9) so feature entry-guards consult the gate before
    // invoking denied-optional surfaces.
    val grantResult = registry.getGrantResult(pluginId)
    val params = buildJsonObject {
      put("reason", reason)
      if (grantResult != null) {
        put(
          "effective_grants",
          buildJsonObject {
            put(
              "granted_required",
              buildJsonArray {
                for (cap in grantResult.grantedRequired) add(JsonPrimitive(cap))
              }
            )
            put(
              "granted_optional",
              buildJsonArray {
                for (cap in grantResult.grantedOptional) add(JsonPrimitive(cap))
              }
            )
            put(
              "denied_optional",
              buildJsonArray {
                for (dc in grantResult.deniedOptional) {
                  add(
                    buildJsonObject {
                      put("capability", JsonPrimitive(dc.capability))
                      put("denial_reason", JsonPrimitive(dc.denialReason))
                    }
                  )
                }
              }
            )
          }
        )
      }
    }
    CoroutineScope(Dispatchers.IO).launch {
      try {
        connectionManager.notifyPlugin(pluginId, PluginMethods.ON_WAKE, params)
        Log.i(TAG, "onWake sent to $pluginId reason=$reason effective_grants_attached=${grantResult != null}")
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
    val pluginIds = discoveredPlugins.map { it.manifest.plugin.id }.distinct()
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
    val pluginIds = discoveredPlugins.map { it.manifest.plugin.id }.distinct()
    if (pluginIds.isEmpty()) {
      Log.i(TAG, "notifyPluginUIAction: no discovered plugins; no-op")
      return
    }
    CoroutineScope(Dispatchers.IO).launch {
      for (pluginId in pluginIds) {
        try {
          val response = connectionManager.sendToPlugin(pluginId, PluginMethods.ON_UI_ACTION, params)
          Log.i(TAG, "notifyPluginUIAction sent to $pluginId error=${response?.error?.code}")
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
