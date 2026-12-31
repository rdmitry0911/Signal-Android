package org.thoughtcrime.securesms.rinq.localfixture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject
import org.signal.benchmark.setup.Generator
import org.signal.benchmark.setup.OtherClient
import org.signal.core.models.ServiceId
import org.signal.core.util.logging.Log
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.spp.host.DeniedCapability
import org.signal.spp.host.GrantPolicy
import org.signal.spp.host.GrantPolicyResult
import org.signal.spp.host.ManifestMutationCacheForTest
import org.signal.spp.host.PluginDiscovery
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.crypto.PreKeyUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.messages.MessageDecryptor
import org.thoughtcrime.securesms.messages.protocol.BufferedProtocolStore
import org.thoughtcrime.securesms.spp.AccountContextManager
import org.thoughtcrime.securesms.spp.AndroidSignalHandlers
import org.thoughtcrime.securesms.spp.InactiveAccountDrainer
import org.thoughtcrime.securesms.spp.PendingEnvelopeStore
import org.thoughtcrime.securesms.spp.PluginSystem
import org.whispersystems.signalservice.api.crypto.ContentHint
import org.whispersystems.signalservice.api.crypto.EnvelopeContent
import org.whispersystems.signalservice.internal.push.CallMessage
import org.whispersystems.signalservice.internal.push.Content
import java.io.File
import java.security.MessageDigest
import java.util.Optional

// MP-001 substrate: localfixture-only seed surface used by the
// scripts/verify-android-localfixture-mp001-profile-list.sh verifier
// to arrange Accounts A/B/C state for the profile-list rendering test
// without depending on any production code path. Four actions:
// SEED_ACCOUNT, SEED_MISSING_METADATA_ACCOUNT, SET_ACTIVE_ACCOUNT,
// CLEAR_SEEDED_ACCOUNTS.
//
// Security boundary: this class lives in the localfixture sourceSet
// exclusively, so production rinqProd and staging builds do not include
// it at compile time. The runtime guard below is defensive: if some
// future merger ever pulled this class into a non-localfixture variant,
// require(...) aborts before any side effect runs.
//
// Manifest registration is in app/src/localfixture/AndroidManifest.xml.
// The receiver is exported=true without a custom permission because the
// build-flavor isolation is the security boundary; only the localfixture
// APK is broadcastable on the test emulator's adb shell.
class LocalfixtureSeedReceiver : BroadcastReceiver() {

  companion object {
    private val TAG = Log.tag(LocalfixtureSeedReceiver::class)

    const val ACTION_PREFIX = "org.thoughtcrime.securesms.rinq.localfixture"
    const val ACTION_SEED_ACCOUNT = "$ACTION_PREFIX.SEED_ACCOUNT"
    const val ACTION_SEED_MISSING_METADATA_ACCOUNT = "$ACTION_PREFIX.SEED_MISSING_METADATA_ACCOUNT"
    const val ACTION_SET_ACTIVE_ACCOUNT = "$ACTION_PREFIX.SET_ACTIVE_ACCOUNT"
    const val ACTION_CLEAR_SEEDED_ACCOUNTS = "$ACTION_PREFIX.CLEAR_SEEDED_ACCOUNTS"
    const val ACTION_SEED_PENDING_ENVELOPE = "$ACTION_PREFIX.SEED_PENDING_ENVELOPE"

    // MP-008 decryptable-envelope fixture seed (closure
    // rinq-mp-008-decryptable-envelope-fixture-seed v1).
    const val ACTION_SEED_DECRYPTABLE_PENDING_ENVELOPE = "$ACTION_PREFIX.SEED_DECRYPTABLE_PENDING_ENVELOPE"

    // MP-007 v3 wake/background-drain (closure
    // rinq-mp-007-wake-background-drain-l3-proof v3 message-only). Stages an
    // encrypted message envelope (urgent=true) into
    // <accountDir(B)>/inbound_transport_queue/ so the donor's
    // signal/drainProfileTransport handler classifies and writes it to pending/
    // at the next plugin/onWake invocation. NOT a production trigger; this is
    // the localfixture-only test substrate per plan v3 §3 Slice B.5.
    const val ACTION_SEED_DECRYPTABLE_TRANSPORT_MESSAGE = "$ACTION_PREFIX.SEED_DECRYPTABLE_TRANSPORT_MESSAGE"

    // MP-007 v3 wake-trigger test harness. Re-invokes the SAME
    // PluginSystem.notifyOnWake dispatch primitive that the production
    // app_start path uses (just from a different source). Used by the verifier
    // for idempotency re-tests AFTER the cold-start app_start has fired.
    // Annotated as test-only in matrix evidence_ref and closure-notes.
    const val ACTION_TRIGGER_WAKE = "$ACTION_PREFIX.TRIGGER_WAKE"

    // MP-007 call-offer/ringing classification sibling closure (closure
    // rinq-mp-007-call-offer-ringing-classification v2). Two new seed actions
    // that produce companion-metadata-file substrate at
    // <accountDir(B)>/pending_metadata/. SEED_CALL_OFFER_WITH_TRANSPORT_PRIORITY
    // writes an encrypted call-offer envelope into the transport queue PLUS a
    // companion metadata file marking priority=voip; SEED_CALL_STATE_FOLLOWUP
    // writes a standalone metadata-only file with call_state_followup (no
    // companion envelope). The donor's handleDrainProfileTransport reads
    // these alongside envelopes to classify call_offer / call_state typed
    // events per the call-offer plan §1.4 binding.
    const val ACTION_SEED_CALL_OFFER_WITH_TRANSPORT_PRIORITY = "$ACTION_PREFIX.SEED_CALL_OFFER_WITH_TRANSPORT_PRIORITY"
    const val ACTION_SEED_CALL_STATE_FOLLOWUP = "$ACTION_PREFIX.SEED_CALL_STATE_FOLLOWUP"

    // MP-007 production-call-push-metadata-threading v2 — combined test
    // harness for the production FCM call-push correlation flow. Mode "S1"
    // invokes the extracted-for-test FcmReceiveService.writeCallPushProvisionalForTest
    // (no FCM round-trip); mode "S2" constructs a synthetic encrypted
    // envelope via OtherClient/Generator AND invokes the extracted-for-test
    // InactiveAccountDrainer.processEnvelopeForTest entry which reads the
    // SAME getInactiveAccounts(context) snapshot the production drainAll
    // reads. Sub-case 7 (Case E) threads `envelopes_correlated_this_drain`
    // via intent extra to simulate the per-coroutine sequential gate
    // across two sequential broadcasts.
    const val ACTION_TRIGGER_FCM_RECEIVE_PRODUCTION_SHAPED = "$ACTION_PREFIX.TRIGGER_FCM_RECEIVE_PRODUCTION_SHAPED"

    // MP-002 add-profile L3 matrix proof (closure
    // rinq-mp-002-add-profile-l3-matrix-proof v2). UI-boundary test harness:
    // forwards a synthetic `plugin/onUIAction` notification to all connected
    // plugins through the SAME PluginConnectionManager.notifyPlugin path
    // the donor PluginDetailScreen uses for a rendered button tap. Intent
    // extras: `action_method` (e.g., "add_profile"), `display_name` (passed
    // through to plugin handler), `fail_next_create_profile` (boolean — sets
    // AndroidSignalHandlers.failNextCreateProfileForTest for sub-case 2),
    // `fail_next_remount_profile` (boolean — sets corresponding sysprop for
    // sub-case 3). NOT a production trigger; localfixture-only verifier path
    // per closure plan §1.4.9 + binding constraint #4.
    const val ACTION_TRIGGER_UI_ACTION = "$ACTION_PREFIX.TRIGGER_UI_ACTION"

    // MP-006 startup + pre-mount L3 proof (closure
    // rinq-mp-006-startup-premount-l3-proof v1). Localfixture-only Case 2
    // missing-pointer setup: deletes the donor's active_account marker file
    // so the next cold-start runs with an empty default_profile, triggering
    // the plugin's preMountProfile repair path. No-op if file already absent.
    const val ACTION_CLEAR_ACTIVE_ACCOUNT = "$ACTION_PREFIX.CLEAR_ACTIVE_ACCOUNT"

    // SPP grant-model extension (closure
    // rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
    // v4 §1.5.7): three localfixture-only seed actions drive the L3 verifier's
    // four cases:
    //   - MUTATE_PARSED_MANIFEST_FOR_TEST  writes per-plugin per-capability
    //     `required: Boolean` overrides into the spp-host
    //     ManifestMutationCacheForTest singleton. Apply takes effect on the
    //     NEXT handshake (next connectPlugin); caller MUST follow with
    //     RESTART_PLUGIN_FOR_TEST.
    //   - SET_GRANT_POLICY_FOR_TEST       installs a manifest-classification-
    //     respecting deny-list TestGrantPolicy on PluginSystem.grantPolicyForTest.
    //     Pre-empties the field on empty CSV (restores the decision of the user).
    //     Apply takes effect on the next connectionManager rebuild; caller
    //     MUST follow with RESTART_PLUGIN_FOR_TEST (which rebuilds the
    //     connection manager via reinstallConnectionManagerForTest then
    //     restarts the plugin so the snapshot picks up the new policy).
    //   - RESTART_PLUGIN_FOR_TEST         disconnect + re-register + re-connect
    //     a single plugin so the next handshake observes the configured
    //     fixture state.
    const val ACTION_MUTATE_PARSED_MANIFEST_FOR_TEST = "$ACTION_PREFIX.MUTATE_PARSED_MANIFEST_FOR_TEST"
    const val ACTION_SET_GRANT_POLICY_FOR_TEST = "$ACTION_PREFIX.SET_GRANT_POLICY_FOR_TEST"
    const val ACTION_RESTART_PLUGIN_FOR_TEST = "$ACTION_PREFIX.RESTART_PLUGIN_FOR_TEST"
    const val ACTION_SEED_SYSTEM_SURFACES_RESET = "$ACTION_PREFIX.SEED_SYSTEM_SURFACES_RESET"
    const val ACTION_SEED_REQUEST_POST_NOTIFICATIONS = "$ACTION_PREFIX.SEED_REQUEST_POST_NOTIFICATIONS"
    const val ACTION_SEED_CONSENT_REQUEST_PENDING = "$ACTION_PREFIX.SEED_CONSENT_REQUEST_PENDING"
    const val ACTION_SEED_CONSENT_GRANT = "$ACTION_PREFIX.SEED_CONSENT_GRANT"
    const val ACTION_SEED_CONSENT_REVOKE_POST_LOAD = "$ACTION_PREFIX.SEED_CONSENT_REVOKE_POST_LOAD"
    const val ACTION_SEED_ATTESTATION_PENDING = "$ACTION_PREFIX.SEED_ATTESTATION_PENDING"
    const val ACTION_SEED_ATTESTATION_FAILED = "$ACTION_PREFIX.SEED_ATTESTATION_FAILED"
    const val ACTION_SEED_MANIFEST_TAMPERED = "$ACTION_PREFIX.SEED_MANIFEST_TAMPERED"
    const val ACTION_SEED_ENTRYPOINT_SHA_MISMATCH = "$ACTION_PREFIX.SEED_ENTRYPOINT_SHA_MISMATCH"
    const val ACTION_SEED_RUNTIME_PANIC_RENDER = "$ACTION_PREFIX.SEED_RUNTIME_PANIC_RENDER"
    const val ACTION_SEED_MP001_LOADING = "$ACTION_PREFIX.SEED_MP001_LOADING"
    const val ACTION_SEED_MP001_ERROR_STATE = "$ACTION_PREFIX.SEED_MP001_ERROR_STATE"
    const val ACTION_SEED_MP001_EMPTY_LIST = "$ACTION_PREFIX.SEED_MP001_EMPTY_LIST"
    const val ACTION_SEED_MP001_DENIED_CAPABILITY = "$ACTION_PREFIX.SEED_MP001_DENIED_CAPABILITY"
    const val ACTION_SEED_MP001_RESET = "$ACTION_PREFIX.SEED_MP001_RESET"
    const val ACTION_SEED_MP002_LOADING_DELAY = "$ACTION_PREFIX.SEED_MP002_LOADING_DELAY"
    const val ACTION_SEED_MP002_CREATE_PROFILE_ERROR = "$ACTION_PREFIX.SEED_MP002_CREATE_PROFILE_ERROR"
    const val ACTION_SEED_MP002_FOCUS_ADD_CONTROL = "$ACTION_PREFIX.SEED_MP002_FOCUS_ADD_CONTROL"
    const val ACTION_SEED_MP002_RESET = "$ACTION_PREFIX.SEED_MP002_RESET"
    const val ACTION_SEED_MP003_LINK_DEVICE_DELAY = "$ACTION_PREFIX.SEED_MP003_LINK_DEVICE_DELAY"
    const val ACTION_SEED_MP003_LINK_DEVICE_ERROR = "$ACTION_PREFIX.SEED_MP003_LINK_DEVICE_ERROR"
    const val ACTION_SEED_MP003_GRANT_DENIED = "$ACTION_PREFIX.SEED_MP003_GRANT_DENIED"
    const val ACTION_SEED_MP003_FOCUS_ACTIVATE_CONTROL = "$ACTION_PREFIX.SEED_MP003_FOCUS_ACTIVATE_CONTROL"
    const val ACTION_SEED_MP003_RESET = "$ACTION_PREFIX.SEED_MP003_RESET"
    const val ACTION_SEED_MP004_FOCUS_SWITCH_CONTROL = "$ACTION_PREFIX.SEED_MP004_FOCUS_SWITCH_CONTROL"
    const val ACTION_SEED_MP004_RESET = "$ACTION_PREFIX.SEED_MP004_RESET"
    const val ACTION_SEED_MP004_DEVICE_SET_DEFAULT_FAIL = "$ACTION_PREFIX.SEED_MP004_DEVICE_SET_DEFAULT_FAIL"
    const val ACTION_SEED_MP004_DEVICE_REMOUNT_FAIL = "$ACTION_PREFIX.SEED_MP004_DEVICE_REMOUNT_FAIL"
    const val ACTION_SEED_MP004_DEVICE_FOCUS_SWITCH_CONTROL = "$ACTION_PREFIX.SEED_MP004_DEVICE_FOCUS_SWITCH_CONTROL"
    const val ACTION_SEED_MP004_DEVICE_SEED_PENDING_FOR_B = "$ACTION_PREFIX.SEED_MP004_DEVICE_SEED_PENDING_FOR_B"
    const val ACTION_SEED_MP004_DEVICE_RESET = "$ACTION_PREFIX.SEED_MP004_DEVICE_RESET"
    const val ACTION_SEED_MP009_LOADING_DELAY = "$ACTION_PREFIX.SEED_MP009_LOADING_DELAY"
    const val ACTION_SEED_MP009_RENDER_ERROR = "$ACTION_PREFIX.SEED_MP009_RENDER_ERROR"
    const val ACTION_SEED_MP009_EMPTY_STATE = "$ACTION_PREFIX.SEED_MP009_EMPTY_STATE"
    const val ACTION_SEED_MP009_FOCUS_SETTINGS_TITLE = "$ACTION_PREFIX.SEED_MP009_FOCUS_SETTINGS_TITLE"
    const val ACTION_SEED_MP009_RESET = "$ACTION_PREFIX.SEED_MP009_RESET"

    private const val PLUGIN_APP_PACKAGE = "org.signal.spp.multiprofile"
    private const val PLUGIN_DEBUG_RECEIVER = "org.signal.spp.multiprofile.debug.DebugSeedReceiver"
    private const val PLUGIN_ID = "org.rinq.multi-profile"
  }

  override fun onReceive(context: Context, intent: Intent) {
    require(BuildConfig.FLAVOR_environment == "localfixture") {
      "LocalfixtureSeedReceiver invoked outside localfixture build"
    }

    val appContext = context.applicationContext
    when (intent.action) {
      ACTION_SEED_ACCOUNT -> handleSeedAccount(appContext, intent)
      ACTION_SEED_MISSING_METADATA_ACCOUNT -> handleSeedMissingMetadataAccount(appContext, intent)
      ACTION_SET_ACTIVE_ACCOUNT -> handleSetActiveAccount(appContext, intent)
      ACTION_CLEAR_SEEDED_ACCOUNTS -> handleClearSeededAccounts(appContext, intent)
      ACTION_SEED_PENDING_ENVELOPE -> handleSeedPendingEnvelope(appContext, intent)
      ACTION_SEED_DECRYPTABLE_PENDING_ENVELOPE -> handleSeedDecryptableEnvelope(appContext, intent)
      ACTION_SEED_DECRYPTABLE_TRANSPORT_MESSAGE -> handleSeedTransportMessage(appContext, intent)
      ACTION_TRIGGER_WAKE -> handleTriggerWake(appContext, intent)
      ACTION_SEED_CALL_OFFER_WITH_TRANSPORT_PRIORITY -> handleSeedCallOfferWithTransportPriority(appContext, intent)
      ACTION_SEED_CALL_STATE_FOLLOWUP -> handleSeedCallStateFollowup(appContext, intent)
      ACTION_TRIGGER_FCM_RECEIVE_PRODUCTION_SHAPED -> handleTriggerFcmReceiveProductionShaped(appContext, intent)
      ACTION_TRIGGER_UI_ACTION -> handleTriggerUIAction(appContext, intent)
      ACTION_CLEAR_ACTIVE_ACCOUNT -> handleClearActiveAccount(appContext, intent)
      ACTION_MUTATE_PARSED_MANIFEST_FOR_TEST -> handleMutateParsedManifestForTest(appContext, intent)
      ACTION_SET_GRANT_POLICY_FOR_TEST -> handleSetGrantPolicyForTest(appContext, intent)
      ACTION_RESTART_PLUGIN_FOR_TEST -> handleRestartPluginForTest(appContext, intent)
      ACTION_SEED_SYSTEM_SURFACES_RESET -> handleSeedSystemSurfacesReset(appContext, intent)
      ACTION_SEED_REQUEST_POST_NOTIFICATIONS -> handleSeedRequestPostNotifications(appContext, intent)
      ACTION_SEED_CONSENT_REQUEST_PENDING -> forwardPluginConsentTrustSeed(appContext, intent, ACTION_SEED_CONSENT_REQUEST_PENDING)
      ACTION_SEED_CONSENT_GRANT -> forwardPluginConsentTrustSeed(appContext, intent, ACTION_SEED_CONSENT_GRANT)
      ACTION_SEED_CONSENT_REVOKE_POST_LOAD -> handleSeedConsentRevokePostLoad(appContext, intent)
      ACTION_SEED_ATTESTATION_PENDING -> forwardPluginConsentTrustSeed(appContext, intent, ACTION_SEED_ATTESTATION_PENDING)
      ACTION_SEED_ATTESTATION_FAILED -> forwardPluginConsentTrustSeed(appContext, intent, ACTION_SEED_ATTESTATION_FAILED)
      ACTION_SEED_MANIFEST_TAMPERED -> forwardPluginConsentTrustSeed(appContext, intent, ACTION_SEED_MANIFEST_TAMPERED)
      ACTION_SEED_ENTRYPOINT_SHA_MISMATCH -> forwardPluginConsentTrustSeed(appContext, intent, ACTION_SEED_ENTRYPOINT_SHA_MISMATCH)
      ACTION_SEED_RUNTIME_PANIC_RENDER -> forwardPluginConsentTrustSeed(appContext, intent, ACTION_SEED_RUNTIME_PANIC_RENDER)
      ACTION_SEED_MP001_LOADING -> handleSeedMp001UiState(appContext, "loading", null)
      ACTION_SEED_MP001_ERROR_STATE -> handleSeedMp001UiState(appContext, "error", intent.getStringExtra("message"))
      ACTION_SEED_MP001_EMPTY_LIST -> handleSeedMp001UiState(appContext, "empty", null)
      ACTION_SEED_MP001_DENIED_CAPABILITY -> handleSeedMp001UiState(appContext, "denied", intent.getStringExtra("message"))
      ACTION_SEED_MP001_RESET -> handleSeedMp001UiState(appContext, null, null)
      ACTION_SEED_MP002_LOADING_DELAY -> handleSeedMp002LoadingDelay(appContext, intent)
      ACTION_SEED_MP002_CREATE_PROFILE_ERROR -> handleSeedMp002CreateProfileError(appContext, intent)
      ACTION_SEED_MP002_FOCUS_ADD_CONTROL -> handleSeedMp002FocusAddControl(appContext, intent)
      ACTION_SEED_MP002_RESET -> handleSeedMp002Reset(appContext, intent)
      ACTION_SEED_MP003_LINK_DEVICE_DELAY -> handleSeedMp003LinkDeviceDelay(appContext, intent)
      ACTION_SEED_MP003_LINK_DEVICE_ERROR -> handleSeedMp003LinkDeviceError(appContext, intent)
      ACTION_SEED_MP003_GRANT_DENIED -> handleSeedMp003GrantDenied(appContext, intent)
      ACTION_SEED_MP003_FOCUS_ACTIVATE_CONTROL -> handleSeedMp003FocusActivateControl(appContext, intent)
      ACTION_SEED_MP003_RESET -> handleSeedMp003Reset(appContext, intent)
      ACTION_SEED_MP004_FOCUS_SWITCH_CONTROL -> handleSeedMp004FocusSwitchControl(appContext, intent)
      ACTION_SEED_MP004_RESET -> handleSeedMp004Reset(appContext, intent)
      ACTION_SEED_MP004_DEVICE_SET_DEFAULT_FAIL -> handleSeedMp004DeviceSetDefaultFail(appContext, intent)
      ACTION_SEED_MP004_DEVICE_REMOUNT_FAIL -> handleSeedMp004DeviceRemountFail(appContext, intent)
      ACTION_SEED_MP004_DEVICE_FOCUS_SWITCH_CONTROL -> handleSeedMp004DeviceFocusSwitchControl(appContext, intent)
      ACTION_SEED_MP004_DEVICE_SEED_PENDING_FOR_B -> handleSeedMp004DeviceSeedPendingForB(appContext, intent)
      ACTION_SEED_MP004_DEVICE_RESET -> handleSeedMp004DeviceReset(appContext, intent)
      else -> Log.w(TAG, "LocalfixtureSeed: unknown action ${intent.action}")
    }
  }

  internal fun buildPluginDebugIntent(action: String, source: Intent? = null): Intent {
    val suffix = action.removePrefix(ACTION_PREFIX)
    val debugAction = "org.signal.spp.multiprofile.debug$suffix"
    return Intent(debugAction).apply {
      setClassName(PLUGIN_APP_PACKAGE, PLUGIN_DEBUG_RECEIVER)
      setPackage(PLUGIN_APP_PACKAGE)
      addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
      source?.extras?.let { putExtras(it) }
    }
  }

  internal fun buildNotificationPermissionLaunchIntent(source: Intent? = null): Intent {
    return Intent().apply {
      setClassName(PLUGIN_APP_PACKAGE, "org.signal.spp.multiprofile.NotificationPermissionEntryActivity")
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
      source?.extras?.let { putExtras(it) }
    }
  }

  private fun forwardPluginConsentTrustSeed(context: Context, source: Intent, action: String) {
    val explicit = buildPluginDebugIntent(action, source)
    context.sendBroadcast(explicit)
    Log.i(TAG, "LocalfixtureSeed: forwarded $action to $PLUGIN_DEBUG_RECEIVER")
  }

  private fun handleSeedConsentRevokePostLoad(context: Context, source: Intent) {
    forwardPluginConsentTrustSeed(context, source, ACTION_SEED_CONSENT_REVOKE_POST_LOAD)
    runCatching { PluginSystem.registry.revokeGrantResult(PLUGIN_ID) }
      .onSuccess { Log.i(TAG, "LocalfixtureSeed: revoked grant result for $PLUGIN_ID after revoke seed") }
      .onFailure { Log.w(TAG, "LocalfixtureSeed: grant result revoke skipped for $PLUGIN_ID after revoke seed", it) }
  }

  private fun handleSeedSystemSurfacesReset(context: Context, source: Intent) {
    val clearPluginState = Intent("org.signal.spp.multiprofile.debug.CLEAR_PLUGIN_STATE").apply {
      setClassName(PLUGIN_APP_PACKAGE, PLUGIN_DEBUG_RECEIVER)
      setPackage(PLUGIN_APP_PACKAGE)
      addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
    }
    context.sendBroadcast(clearPluginState)
    Log.i(TAG, "LocalfixtureSeed: requested plugin debug state clear for $PLUGIN_ID; verifier should clear package data with pm clear before requesting POST_NOTIFICATIONS")
  }

  private fun handleSeedMp001UiState(context: Context, mode: String?, message: String?) {
    when (mode) {
      null -> {
        org.thoughtcrime.securesms.spp.AndroidSignalHandlers.clearDebugSystemProperty("debug.rinq.mp001UiState")
        org.thoughtcrime.securesms.spp.AndroidSignalHandlers.clearDebugSystemProperty("debug.rinq.mp001UiError")
      }
      else -> {
        org.thoughtcrime.securesms.spp.AndroidSignalHandlers.setDebugSystemProperty("debug.rinq.mp001UiState", mode)
        if (message.isNullOrEmpty()) {
          org.thoughtcrime.securesms.spp.AndroidSignalHandlers.clearDebugSystemProperty("debug.rinq.mp001UiError")
        } else {
          org.thoughtcrime.securesms.spp.AndroidSignalHandlers.setDebugSystemProperty("debug.rinq.mp001UiError", message)
        }
      }
    }
    Log.i(TAG, "LocalfixtureSeed: MP001 ui_state mode=${mode ?: "<cleared>"} message=${message ?: "<null>"}")
  }

  private fun handleSeedMp002LoadingDelay(context: Context, source: Intent) {
    val delayMs = source.getLongExtra("delay_ms", 4000L).coerceAtLeast(300L)
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP002_LOADING_DELAY)
    Log.i(TAG, "LocalfixtureSeed: MP002 loading delay set delay_ms=$delayMs")
  }

  private fun handleSeedMp002CreateProfileError(context: Context, source: Intent) {
    val message = source.getStringExtra("message")?.takeIf { it.isNotEmpty() } ?: "Unable to create profile."
    PluginSystem.handlers.failNextCreateProfileForTest = true
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP002_CREATE_PROFILE_ERROR)
    Log.i(TAG, "LocalfixtureSeed: MP002 createProfile error armed message=$message")
  }

  private fun handleSeedMp002FocusAddControl(context: Context, source: Intent) {
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP002_FOCUS_ADD_CONTROL)
    Log.i(TAG, "LocalfixtureSeed: MP002 focus target reset to Add Account control")
  }

  private fun handleSeedMp002Reset(context: Context, source: Intent) {
    PluginSystem.handlers.failNextCreateProfileForTest = false
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP002_RESET)
    Log.i(TAG, "LocalfixtureSeed: MP002 state reset")
  }

  private fun handleSeedMp003LinkDeviceDelay(context: Context, source: Intent) {
    val delayMs = source.getLongExtra("delay_ms", 400L).coerceAtLeast(300L)
    org.thoughtcrime.securesms.spp.AndroidSignalHandlers.setDebugSystemProperty(
      "debug.rinq.forceLinkDeviceDelayMs",
      delayMs.toString()
    )
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP003_LINK_DEVICE_DELAY)
    Log.i(TAG, "LocalfixtureSeed: MP003 linkDevice delay armed delay_ms=$delayMs")
  }

  private fun handleSeedMp003LinkDeviceError(context: Context, source: Intent) {
    val message = source.getStringExtra("message")?.takeIf { it.isNotEmpty() } ?: "forced-test-failure"
    org.thoughtcrime.securesms.spp.AndroidSignalHandlers.setDebugSystemProperty(
      "debug.rinq.forceLinkDeviceErrorOnce",
      "true"
    )
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP003_LINK_DEVICE_ERROR)
    Log.i(TAG, "LocalfixtureSeed: MP003 linkDevice error armed message=$message")
  }

  private fun handleSeedMp003GrantDenied(context: Context, source: Intent) {
    val message = source.getStringExtra("message")?.takeIf { it.isNotEmpty() } ?: "Grant required to link this account."
    ManifestMutationCacheForTest.setOverrides(
      PLUGIN_ID,
      mapOf("signal/linkDevice" to false)
    )
    PluginSystem.grantPolicyForTest = TestGrantPolicy(
      mapOf("signal/linkDevice" to "forced-test-denial")
    )
    PluginSystem.reinstallConnectionManagerForTest(context)
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP003_GRANT_DENIED)
    Log.i(TAG, "LocalfixtureSeed: MP003 grant denied armed message=$message")
  }

  private fun handleSeedMp003FocusActivateControl(context: Context, source: Intent) {
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP003_FOCUS_ACTIVATE_CONTROL)
    Log.i(TAG, "LocalfixtureSeed: MP003 focus target reset to activate/link control")
  }

  private fun handleSeedMp003Reset(context: Context, source: Intent) {
    org.thoughtcrime.securesms.spp.AndroidSignalHandlers.clearDebugSystemProperty("debug.rinq.forceLinkDeviceDelayMs")
    org.thoughtcrime.securesms.spp.AndroidSignalHandlers.clearDebugSystemProperty("debug.rinq.forceLinkDeviceErrorOnce")
    ManifestMutationCacheForTest.setOverrides(PLUGIN_ID, emptyMap())
    PluginSystem.grantPolicyForTest = null
    PluginSystem.reinstallConnectionManagerForTest(context)
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP003_RESET)
    Log.i(TAG, "LocalfixtureSeed: MP003 state reset")
  }

  private fun handleSeedMp004FocusSwitchControl(context: Context, source: Intent) {
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP004_FOCUS_SWITCH_CONTROL)
    Log.i(TAG, "LocalfixtureSeed: MP004 focus target reset to switch control")
  }

  private fun handleSeedMp004Reset(context: Context, source: Intent) {
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP004_RESET)
    Log.i(TAG, "LocalfixtureSeed: MP004 state reset")
  }

  private fun handleSeedMp004DeviceSetDefaultFail(context: Context, source: Intent) {
    AndroidSignalHandlers.setDebugSystemProperty("debug.rinq.forceSetDefaultFailOnce", "true")
    Log.i(TAG, "LocalfixtureSeed: MP004 device setDefault failure armed")
  }

  private fun handleSeedMp004DeviceRemountFail(context: Context, source: Intent) {
    AndroidSignalHandlers.setDebugSystemProperty("debug.rinq.forceRemountInitiationFailOnce", "true")
    Log.i(TAG, "LocalfixtureSeed: MP004 device remount failure armed")
  }

  private fun handleSeedMp004DeviceFocusSwitchControl(context: Context, source: Intent) {
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP004_FOCUS_SWITCH_CONTROL)
    Log.i(TAG, "LocalfixtureSeed: MP004 device focus target reset to switch control")
  }

  private fun handleSeedMp004DeviceSeedPendingForB(context: Context, source: Intent) {
    val bHash = AccountContextManager.aciHash("00000000-0000-4000-8000-000000000B02")
    val active = AccountContextManager.getActiveAccountId(context)
    if (active != bHash) {
      Log.w(TAG, "LocalfixtureSeed: MP004 device pending seed skipped active_account=$active expected=$bHash")
      return
    }
    val payload = source.getStringExtra("payload") ?: "mp004-device-pending-for-b"
    val seedIntent = Intent(ACTION_SEED_DECRYPTABLE_PENDING_ENVELOPE).apply {
      putExtra("aci_hash", bHash)
      putExtra("payload", payload)
    }
    handleSeedDecryptableEnvelope(context, seedIntent)
    Log.i(TAG, "LocalfixtureSeed: MP004 device pending seeded for B hash=$bHash payload=$payload")
  }

  private fun handleSeedMp004DeviceReset(context: Context, source: Intent) {
    AndroidSignalHandlers.clearDebugSystemProperty("debug.rinq.forceSetDefaultFailOnce")
    AndroidSignalHandlers.clearDebugSystemProperty("debug.rinq.forceRemountInitiationFailOnce")
    forwardPluginDebugSeed(context, source, ACTION_SEED_MP004_RESET)
    Log.i(TAG, "LocalfixtureSeed: MP004 device state reset")
  }

  private fun forwardPluginDebugSeed(context: Context, source: Intent, action: String) {
    context.sendBroadcast(buildPluginDebugIntent(action, source))
    Log.i(TAG, "LocalfixtureSeed: forwarded $action to $PLUGIN_DEBUG_RECEIVER")
  }

  private fun handleSeedRequestPostNotifications(context: Context, source: Intent) {
    forwardPluginConsentTrustSeed(context, source, ACTION_SEED_REQUEST_POST_NOTIFICATIONS)
    val launch = buildNotificationPermissionLaunchIntent(source)
    try {
      context.startActivity(launch)
      Log.i(TAG, "LocalfixtureSeed: started notification permission entry activity for $PLUGIN_APP_PACKAGE")
    } catch (t: Throwable) {
      Log.w(TAG, "LocalfixtureSeed: failed to start notification permission entry activity for $PLUGIN_APP_PACKAGE", t)
    }
  }

  // SPP grant-model extension (closure
  // rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection
  // v4 §1.5.7 Action A): write per-plugin per-capability `required: Boolean`
  // overrides into the spp-host ManifestMutationCacheForTest singleton.
  // Extras:
  //   plugin_id            (required) — plugin id (e.g. org.rinq.multi-profile).
  //   set_optional_csv     comma-separated capability names to mark required=false.
  //   set_required_csv     comma-separated capability names to mark required=true.
  // Both CSVs empty / absent → clear any prior overrides for this plugin_id.
  private fun handleMutateParsedManifestForTest(context: Context, intent: Intent) {
    val pluginId = intent.getStringExtra("plugin_id")?.takeIf { it.isNotEmpty() } ?: run {
      Log.w(TAG, "LocalfixtureSeed: MUTATE_PARSED_MANIFEST_FOR_TEST missing plugin_id"); return
    }
    val setOptional = parseCsv(intent.getStringExtra("set_optional_csv"))
    val setRequired = parseCsv(intent.getStringExtra("set_required_csv"))
    val overrides = mutableMapOf<String, Boolean>()
    setOptional.forEach { overrides[it] = false }
    setRequired.forEach { overrides[it] = true }
    ManifestMutationCacheForTest.setOverrides(pluginId, overrides)
    Log.i(TAG, "LocalfixtureSeed: MUTATE_PARSED_MANIFEST_FOR_TEST pluginId=$pluginId set_optional=${setOptional.size} set_required=${setRequired.size} cleared=${overrides.isEmpty()}")
  }

  // SPP grant-model extension v4 §1.5.7 Action B: install / clear a deny-list-
  // driven manifest-classification-respecting TestGrantPolicy on
  // PluginSystem.grantPolicyForTest. The policy is reinstalled on the
  // connectionManager (which holds a snapshot of grantPolicyForTest at
  // construction) via reinstallConnectionManagerForTest so the next
  // connectPlugin sees the new policy.
  // Extras:
  //   deny_capabilities_csv  comma-separated "cap:reason" entries.
  //                          Empty → clear override (restore the decision of the user).
  private fun handleSetGrantPolicyForTest(context: Context, intent: Intent) {
    val deny = parseCapReasonCsv(intent.getStringExtra("deny_capabilities_csv"))
    if (deny.isEmpty()) {
      PluginSystem.grantPolicyForTest = null
      PluginSystem.reinstallConnectionManagerForTest(context)
      Log.i(TAG, "LocalfixtureSeed: SET_GRANT_POLICY_FOR_TEST cleared override (restored the decision of the user)")
      return
    }
    val denyReasons = deny.associate { it.capability to it.denialReason }
    PluginSystem.grantPolicyForTest = TestGrantPolicy(denyReasons)
    PluginSystem.reinstallConnectionManagerForTest(context)
    Log.i(TAG, "LocalfixtureSeed: SET_GRANT_POLICY_FOR_TEST applied deny.size=${deny.size}")
  }

  // SPP grant-model extension v4 §1.5.7 Action C: disconnect + re-register +
  // re-connect a single plugin so the next handshake observes the configured
  // ManifestMutationCacheForTest + grantPolicyForTest fixture state.
  // Extras:
  //   plugin_id  (required)
  private fun handleRestartPluginForTest(context: Context, intent: Intent) {
    val pluginId = intent.getStringExtra("plugin_id")?.takeIf { it.isNotEmpty() } ?: run {
      Log.w(TAG, "LocalfixtureSeed: RESTART_PLUGIN_FOR_TEST missing plugin_id"); return
    }
    val ok = PluginSystem.restartPluginForTest(context, pluginId)
    Log.i(TAG, "LocalfixtureSeed: RESTART_PLUGIN_FOR_TEST pluginId=$pluginId ok=$ok")
  }

  // Parse "cap1,cap2" → set of strings (whitespace trimmed; blanks dropped).
  private fun parseCsv(csv: String?): Set<String> = csv?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

  // Parse "cap1:reason1,cap2:reason2" → list of DeniedCapability.
  // Entries missing the ':' separator or with empty capability are dropped.
  private fun parseCapReasonCsv(csv: String?): List<DeniedCapability> = csv?.split(",")?.mapNotNull { entry ->
    val parts = entry.trim().split(":", limit = 2)
    if (parts.size != 2 || parts[0].isEmpty()) null
    else DeniedCapability(parts[0], parts[1])
  } ?: emptyList()

  // SPP grant-model extension v4 §1.5.7 — manifest-classification-respecting
  // TestGrantPolicy. Reads each capability's bucket from
  // manifest.requests[cap].required (NOT from constructor input); applies the
  // deny-list to decide grant vs deny. NEVER reclassifies a manifest-required
  // capability as optional (and vice versa) — that is the v4 BINDING that
  // separates this from v3's rejected constructor-pre-classified pattern.
  internal class TestGrantPolicy(
    private val denyReasons: Map<String, String>
  ) : GrantPolicy {
    override fun evaluate(plugin: PluginDiscovery.DiscoveredPlugin): GrantPolicyResult {
      // The test only takes away more. It does not replace the approval of the user.
      PluginSystem.approvals.evaluate(plugin).let { if (!it.approved) return it }
      val manifest = plugin.manifest
      val grantedRequired = mutableSetOf<String>()
      val grantedOptional = mutableSetOf<String>()
      val deniedRequired = mutableListOf<DeniedCapability>()
      val deniedOptional = mutableListOf<DeniedCapability>()
      for ((cap, rc) in manifest.requests) {
        val isRequired = rc.required // manifest-driven classification ONLY
        val denyReason = denyReasons[cap]
        when {
          denyReason != null && isRequired -> deniedRequired.add(DeniedCapability(cap, denyReason))
          denyReason != null && !isRequired -> deniedOptional.add(DeniedCapability(cap, denyReason))
          denyReason == null && isRequired -> grantedRequired.add(cap)
          else -> grantedOptional.add(cap)
        }
      }
      return GrantPolicyResult(grantedRequired, grantedOptional, deniedRequired, deniedOptional)
    }
  }

  // MP-008: seed a pending envelope file under <accountDir>/pending/ for the
  // donor's idempotent import primitive. Localfixture-only.
  private fun handleSeedPendingEnvelope(context: Context, intent: Intent) {
    val aciHash = intent.getStringExtra("aci_hash")
    val envelopeBase64 = intent.getStringExtra("envelope_b64")
    if (aciHash.isNullOrEmpty() || envelopeBase64.isNullOrEmpty()) {
      Log.w(TAG, "LocalfixtureSeed: SEED_PENDING_ENVELOPE missing aci_hash or envelope_b64 extra")
      return
    }
    val serverTimestamp = intent.getLongExtra("server_timestamp", -1L)
    val bytes = try {
      android.util.Base64.decode(envelopeBase64, android.util.Base64.NO_WRAP)
    } catch (e: Exception) {
      Log.w(TAG, "LocalfixtureSeed: SEED_PENDING_ENVELOPE failed to decode envelope_b64", e)
      return
    }
    val ts = if (serverTimestamp > 0) serverTimestamp else System.currentTimeMillis()
    PendingEnvelopeStore.store(context, aciHash, bytes, ts)
    val pendingCount = PendingEnvelopeStore.getPendingCount(context, aciHash)
    Log.i(TAG, "LocalfixtureSeed: SEED_PENDING_ENVELOPE aciHash=$aciHash bytes=${bytes.size} ts=$ts pending_count=$pendingCount")
  }

  private fun handleSeedAccount(context: Context, intent: Intent) {
    val aci = intent.getStringExtra("aci") ?: run {
      Log.w(TAG, "LocalfixtureSeed: SEED_ACCOUNT missing aci extra")
      return
    }
    val pni = intent.getStringExtra("pni") ?: ""
    val e164 = intent.getStringExtra("e164") ?: ""
    val password = intent.getStringExtra("password") ?: ""
    val deviceId = intent.getIntExtra("deviceId", 1)
    val displayName = intent.getStringExtra("display_name") ?: e164

    AccountContextManager.createAccountDir(context, aci)
    AccountContextManager.saveCredentials(
      context,
      AccountContextManager.AccountCredentials(
        aci = aci,
        pni = pni,
        e164 = e164,
        password = password,
        deviceId = deviceId,
        displayName = displayName
      )
    )
    Log.i(TAG, "LocalfixtureSeed: SEED_ACCOUNT aci=$aci e164=$e164")
  }

  private fun handleSeedMissingMetadataAccount(context: Context, intent: Intent) {
    val aci = intent.getStringExtra("aci") ?: run {
      Log.w(TAG, "LocalfixtureSeed: SEED_MISSING_METADATA_ACCOUNT missing aci extra")
      return
    }
    AccountContextManager.createAccountDir(context, aci)
    AccountContextManager.saveCredentials(
      context,
      AccountContextManager.AccountCredentials(
        aci = aci,
        pni = "",
        e164 = "",
        password = "",
        deviceId = 1,
        displayName = ""
      )
    )
    Log.i(TAG, "LocalfixtureSeed: SEED_MISSING_METADATA_ACCOUNT aci=$aci")
  }

  private fun handleSetActiveAccount(context: Context, intent: Intent) {
    val aciHash = intent.getStringExtra("aci_hash") ?: run {
      Log.w(TAG, "LocalfixtureSeed: SET_ACTIVE_ACCOUNT missing aci_hash extra")
      return
    }
    AccountContextManager.setActiveAccountId(context, aciHash)
    Log.i(TAG, "LocalfixtureSeed: SET_ACTIVE_ACCOUNT aci_hash=$aciHash")
  }

  // MP-006 startup + pre-mount L3 proof (closure
  // rinq-mp-006-startup-premount-l3-proof v1): Case 2 missing-pointer setup.
  // Deletes the donor's active_account marker file so the next cold-start
  // sees an empty default_profile and triggers the plugin's preMountProfile
  // repair logic. No-op if the file is already absent.
  private fun handleClearActiveAccount(context: Context, intent: Intent) {
    val activeFile = java.io.File(context.filesDir, "active_account")
    val existed = activeFile.exists()
    val deleted = if (existed) activeFile.delete() else true
    Log.i(TAG, "LocalfixtureSeed: CLEAR_ACTIVE_ACCOUNT existed=$existed deleted=$deleted path=${activeFile.absolutePath}")
  }

  private fun handleClearSeededAccounts(context: Context, intent: Intent) {
    val keep = intent.getStringExtra("keep_aci_hash")
    val accounts = AccountContextManager.listAccounts(context)
    var removed = 0
    for (account in accounts) {
      val hash = AccountContextManager.aciHash(account.aci)
      if (keep != null && hash == keep) continue
      AccountContextManager.deleteAccount(context, hash)
      removed++
    }
    Log.i(TAG, "LocalfixtureSeed: CLEAR_SEEDED_ACCOUNTS removed=$removed keep=$keep")
  }

  // MP-008 decryptable-envelope fixture seed (closure
  // rinq-mp-008-decryptable-envelope-fixture-seed v1, plan §3 Slice B.3).
  // Localfixture-only. Produces a Signal-protocol decryptable pending envelope
  // for the MOUNTED profile B by reusing benchmarkShared's in-process
  // OtherClient (synthetic sender) + Generator (envelope construction). The
  // post-mount-singleton invariant (inherited from parent closure
  // rinq-mp-008-signaldb-row-insertion-pending-import v2) requires the action
  // be invoked while B is the active mounted profile (active-account guard
  // below enforces it defensively). Marker-guarded idempotency: re-invocation
  // with the same payload short-circuits before re-encryption. NO row
  // insertion (parent v2 closure's job). NO Signal-Server. No per-profile
  // factory: all reads/writes go through active-mount singletons
  // (SignalDatabase.signedPreKeys / .kyberPreKeys, SignalStore.account,
  // AppDependencies.protocolStore) which are scoped to B post-mount.
  private fun handleSeedDecryptableEnvelope(context: Context, intent: Intent) {
    val aciHash = intent.getStringExtra("aci_hash")
    if (aciHash.isNullOrEmpty()) {
      Log.w(TAG, "SeedDecryptableEnvelope: missing aci_hash extra")
      return
    }
    val payload = intent.getStringExtra("payload") ?: "mp008-decryptable-seed-test"
    val payloadDigest = sha256Hex16Bytes(payload.toByteArray())

    // Active-mount guard (post-mount-singleton invariant).
    val active = AccountContextManager.getActiveAccountId(context)
    if (active != aciHash) {
      Log.w(TAG, "SeedDecryptableEnvelope: profile_id=$aciHash active_account=$active status=fail error=not_mounted")
      return
    }

    val pendingDir = File(AccountContextManager.accountDir(context, aciHash), "pending")
    pendingDir.mkdirs()
    val marker = File(pendingDir, ".seed_$payloadDigest.marker")
    if (marker.exists() && marker.length() > 0) {
      val existingEventId = marker.readText().trim()
      Log.i(TAG, "SeedDecryptableEnvelope: profile_id=$aciHash event_id=$existingEventId bytes=0 plaintext_digest=$payloadDigest payload=\"$payload\" status=skipped_existing")
      return
    }

    try {
      // SEED_ACCOUNT only writes credentials.json; it does NOT populate
      // SignalStore (no aci / identity / registrationId / prekeys). Before we
      // can run OtherClient — which needs SignalStore.account.requireAci()
      // + B's signed + last-resort-kyber prekeys — register the active self
      // via benchmarkShared's TestUsers.setupSelf(). This is a production-
      // donor primitive INVOKE (RegistrationRepository.registerAccountLocally
      // + MasterSecretUtil + PreKeyUtil), not a production-donor SOURCE edit
      // — permitted per plan §8 ("production-donor read, not edit").
      // TestUsers.setupSelf registers Harness.SELF_ACI as the active self
      // (the mounted profile B's data dir holds the resulting SignalStore
      // state via the active-mount per-profile SharedPreferences redirect).
      // Idempotent: only runs when SignalStore is not yet registered for this
      // mounted profile (subsequent invocations short-circuit on the marker).
      if (SignalStore.account.aci == null) {
        Log.i(TAG, "SeedDecryptableEnvelope: profile_id=$aciHash SignalStore not yet registered; running TestUsers.setupSelf()")
        org.signal.benchmark.setup.TestUsers.setupSelf()
      }
      // TestUsers.setupSelf also provisions signed + one-time + (via
      // RegistrationRepository.generateSignedAndLastResortPreKeys) last-resort
      // kyber prekeys. The explicit PreKeyUtil top-up below is a defensive
      // no-op when setupSelf ran (existing entries) and a fallback if a
      // future SignalStore-bootstrap variant ever lands without them.
      val aciProtocolStore = AppDependencies.protocolStore.aci()
      val aciPreKeysMeta = SignalStore.account.aciPreKeys
      val selfAci = SignalStore.account.requireAci()
      if (SignalDatabase.signedPreKeys.getAll(selfAci).isEmpty()) {
        PreKeyUtil.generateAndStoreSignedPreKey(aciProtocolStore, aciPreKeysMeta)
        Log.i(TAG, "SeedDecryptableEnvelope: profile_id=$aciHash provisioned signedPreKey for $selfAci")
      }
      if (SignalDatabase.kyberPreKeys.getAllLastResort(selfAci).isEmpty()) {
        PreKeyUtil.generateAndStoreLastResortKyberPreKey(aciProtocolStore, aciPreKeysMeta)
        Log.i(TAG, "SeedDecryptableEnvelope: profile_id=$aciHash provisioned lastResortKyberPreKey for $selfAci")
      }

      // Synthetic sender (Bob): deterministic identity constants. The Bob
      // identity is local to this seed action; profileKey filled with 0x42
      // bytes (32-byte ProfileKey accepted by Signal protocol harness).
      val syntheticAci = ServiceId.parseOrThrow("00000000-0000-4000-8000-000000c0de01")
      val syntheticE164 = "+15555550999"
      val syntheticIdKeyPair = IdentityKeyPair.generate()
      val syntheticProfileKey = ProfileKey(ByteArray(32) { 0x42 })
      val otherClient = OtherClient(syntheticAci, syntheticE164, syntheticIdKeyPair, syntheticProfileKey)

      // Single `now` for both the DataMessage content timestamp and the
      // envelope timestamp — EnvelopeContentValidator rejects with "Timestamps
      // don't match" if they diverge by even a millisecond.
      val now = System.currentTimeMillis()
      val envelopeContent = Generator.encryptedTextMessage(now = now, message = payload)
      // Use the non-sealed-sender overload: MessageDecryptor's production
      // SealedSenderAccessUtil.getCertificateValidator() rejects synthetic
      // Harness-signed certificates (InvalidCertificateException) so the
      // round-trip decrypt smoke (D2) must consume a non-sealed envelope.
      val rawEnvelope = otherClient.encrypt(envelopeContent, now, useSealedSender = false)
      // Generator.toEnvelope does not set sourceServiceId (it was designed for
      // sealed-sender, which hides source). For a non-sealed envelope the
      // receiver needs sourceServiceId/sourceServiceIdBinary to look up the
      // sender's session — without it, MessageDecryptor throws
      // InvalidMessageStructureException → Result.Ignore. Re-wrap the
      // envelope with the synthetic sender's identifiers.
      val envelope = rawEnvelope.newBuilder()
        .sourceServiceId(syntheticAci.toString())
        .sourceServiceIdBinary(syntheticAci.toByteString())
        .sourceDeviceId(1)
        .build()
      val envelopeBytes = envelope.encode()
      val eventId = sha256Hex16Bytes(envelopeBytes)
      val serverTs = envelope.serverTimestamp ?: System.currentTimeMillis()

      // Write the pending file FIRST (atomicity: a crash between this write
      // and the marker write below leaves an orphan pending file the next
      // invocation re-processes — acceptable per plan §3 Slice B.3 step (j);
      // the inverse ordering would leave an orphan marker permanently short-
      // circuiting on this payload).
      PendingEnvelopeStore.store(context, aciHash, envelopeBytes, serverTs)
      marker.writeText(eventId)

      Log.i(TAG, "SeedDecryptableEnvelope: profile_id=$aciHash event_id=$eventId bytes=${envelopeBytes.size} plaintext_digest=$payloadDigest payload=\"$payload\" status=ok")

      // Variant D2 (plan §3 Slice A step 7): observation-only decrypt smoke
      // through the SAME decrypt path the parent v2 closure's handler will
      // use (MessageDecryptor.decrypt + BufferedProtocolStore.create). MUST
      // NOT insert a row (parent v2's responsibility).
      try {
        val bufferedStore = BufferedProtocolStore.create()
        val result = MessageDecryptor.decrypt(context, bufferedStore, envelope, serverTs)
        val plaintextOk = when (result) {
          is MessageDecryptor.Result.Success -> result.content.dataMessage?.body == payload
          else -> false
        }
        val resultClass = result.javaClass.simpleName
        Log.i(TAG, "SeedDecryptableEnvelope: profile_id=$aciHash event_id=$eventId decrypt=ok plaintext_matches=$plaintextOk result=$resultClass")
      } catch (e: Exception) {
        Log.w(TAG, "SeedDecryptableEnvelope: profile_id=$aciHash event_id=$eventId decrypt=fail error=${e.javaClass.simpleName}", e)
      }
    } catch (e: Exception) {
      Log.w(TAG, "SeedDecryptableEnvelope: profile_id=$aciHash status=fail sub_step=encrypt_or_store error=${e.javaClass.simpleName}", e)
    }
  }

  // Content-addressed event_id matching PendingEnvelopeStore convention:
  // SHA-256 over the bytes, take first 16 bytes, render as 32 hex chars.
  private fun sha256Hex16Bytes(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.take(16).joinToString("") { "%02x".format(it) }
  }

  // MP-007 v3 wake/background-drain transport-queue seed (plan v3 §3 Slice B.5).
  // Localfixture-only. Produces an encrypted message Envelope with urgent=true
  // (so the donor drain handler's Option 2 classifier predicate matches —
  // `urgent && EnvelopeClassifier.isMessage`) and writes the raw envelope bytes
  // into <accountDir(B)>/inbound_transport_queue/<seq>_<plaintext_digest>.bin
  // (NEW queue directory, NOT pending/). Idempotency marker .seed_<digest>.marker
  // in the queue dir short-circuits re-invoke. Mirrors
  // handleSeedDecryptableEnvelope's TestUsers.setupSelf + OtherClient/Generator
  // pattern, but the output path differs: pending/ is the MP-008 import substrate;
  // inbound_transport_queue/ is the MP-007 v3 drain-handler input substrate.
  //
  // The seeded envelope passes through B's per-profile SignalStore session state
  // at the moment of seed (B MUST be the active mounted profile when this seed
  // action runs — defensive active-mount guard below enforces it). After this
  // action, B is typically switched out (verifier sets active to A and cold-starts)
  // so that the wake-drain runs WHILE A is mounted and B is inactive — that's the
  // whole point of MP-007 v3 (drain inactive profile B's pending events while A
  // is mounted, WITHOUT decrypting the envelope body — encrypted bytes preserved
  // for MP-008 to decrypt + insert at mount-time later).
  //
  // NO row insertion (MP-008's job). NO Signal-Server. NO per-profile factory:
  // all reads/writes go through active-mount singletons scoped to B post-mount.
  private fun handleSeedTransportMessage(context: Context, intent: Intent) {
    val aciHash = intent.getStringExtra("aci_hash")
    if (aciHash.isNullOrEmpty()) {
      Log.w(TAG, "SeedTransportMessage: missing aci_hash extra")
      return
    }
    val payload = intent.getStringExtra("payload") ?: "mp007-v3-transport-message"
    val payloadDigest = sha256Hex16Bytes(payload.toByteArray())

    // Active-mount guard: B MUST be the active mounted profile so OtherClient's
    // encrypt path can write to B's session state.
    val active = AccountContextManager.getActiveAccountId(context)
    if (active != aciHash) {
      Log.w(TAG, "SeedTransportMessage: profile_id=$aciHash active_account=$active status=fail error=not_mounted")
      return
    }

    val queueDir = File(AccountContextManager.accountDir(context, aciHash), "inbound_transport_queue")
    queueDir.mkdirs()
    val marker = File(queueDir, ".seed_$payloadDigest.marker")
    if (marker.exists() && marker.length() > 0) {
      val existingEventId = marker.readText().trim()
      Log.i(TAG, "SeedTransportMessage: profile_id=$aciHash event_id=$existingEventId bytes=0 plaintext_digest=$payloadDigest urgent=true payload=\"$payload\" queue_path=${marker.parent} status=skipped_existing")
      return
    }

    try {
      // Provision B's self + prekeys via the same primitives the accepted
      // decryptable-envelope-fixture-seed uses. Idempotent: only runs when
      // SignalStore is not yet registered for the mounted profile (subsequent
      // invocations short-circuit on the marker above).
      if (SignalStore.account.aci == null) {
        Log.i(TAG, "SeedTransportMessage: profile_id=$aciHash SignalStore not yet registered; running TestUsers.setupSelf()")
        org.signal.benchmark.setup.TestUsers.setupSelf()
      }
      val aciProtocolStore = AppDependencies.protocolStore.aci()
      val aciPreKeysMeta = SignalStore.account.aciPreKeys
      val selfAci = SignalStore.account.requireAci()
      if (SignalDatabase.signedPreKeys.getAll(selfAci).isEmpty()) {
        PreKeyUtil.generateAndStoreSignedPreKey(aciProtocolStore, aciPreKeysMeta)
      }
      if (SignalDatabase.kyberPreKeys.getAllLastResort(selfAci).isEmpty()) {
        PreKeyUtil.generateAndStoreLastResortKyberPreKey(aciProtocolStore, aciPreKeysMeta)
      }

      val syntheticAci = ServiceId.parseOrThrow("00000000-0000-4000-8000-000000c0de07")
      val syntheticE164 = "+15555550997"
      val syntheticIdKeyPair = IdentityKeyPair.generate()
      val syntheticProfileKey = ProfileKey(ByteArray(32) { 0x37 })
      val otherClient = OtherClient(syntheticAci, syntheticE164, syntheticIdKeyPair, syntheticProfileKey)

      val now = System.currentTimeMillis()
      val envelopeContent = Generator.encryptedTextMessage(now = now, message = payload)
      val rawEnvelope = otherClient.encrypt(envelopeContent, now, useSealedSender = false)
      // Re-wrap with: (a) synthetic sourceServiceId so the drain handler's
      // wrapper read picks up the sender; (b) urgent=true so the planner-chosen
      // Option 2 classifier (`urgent && isMessage`) matches at drain time.
      val envelope = rawEnvelope.newBuilder()
        .sourceServiceId(syntheticAci.toString())
        .sourceServiceIdBinary(syntheticAci.toByteString())
        .sourceDeviceId(1)
        .urgent(true)
        .build()
      val envelopeBytes = envelope.encode()
      val eventId = sha256Hex16Bytes(envelopeBytes)

      // Write the queue file FIRST, marker SECOND (atomicity: a crash between
      // write + marker leaves an orphan queue file the next invocation re-
      // processes; the inverse ordering would leave an orphan marker
      // permanently short-circuiting).
      val seq = System.currentTimeMillis()
      val queueFile = File(queueDir, "${seq}_$payloadDigest.bin")
      queueFile.writeBytes(envelopeBytes)
      marker.writeText(eventId)

      Log.i(TAG, "SeedTransportMessage: profile_id=$aciHash event_id=$eventId bytes=${envelopeBytes.size} plaintext_digest=$payloadDigest urgent=true payload=\"$payload\" queue_path=${queueFile.absolutePath} status=ok")
    } catch (e: Exception) {
      Log.w(TAG, "SeedTransportMessage: profile_id=$aciHash status=fail sub_step=encrypt_or_store error=${e.javaClass.simpleName}", e)
    }
  }

  // MP-007 v3 wake-trigger test harness (plan v3 §3 Slice B.5). Re-invokes the
  // SAME PluginSystem.notifyOnWake dispatch primitive that the production
  // app_start hook uses, so the verifier's idempotency re-test exercises the
  // exact wake boundary the production path uses — not a parallel/private code
  // path. The internal visibility on PluginSystem.notifyOnWake is module-local,
  // so this localfixture-flavor receiver (in the same Kotlin module as main)
  // can invoke it while production / staging callers cannot.
  private fun handleTriggerWake(context: Context, intent: Intent) {
    val reason = intent.getStringExtra("reason") ?: "app_start"
    val plugins = PluginSystem.discoveredPlugins.map { it.manifest.plugin.id }
    if (plugins.isEmpty()) {
      Log.w(TAG, "TriggerWake: no discovered plugins; reason=$reason no-op")
      return
    }
    for (pluginId in plugins) {
      PluginSystem.notifyOnWake(context, pluginId, reason)
      Log.i(TAG, "TriggerWake: invoked notifyOnWake(plugin=$pluginId, reason=$reason)")
    }
  }

  // MP-007 call-offer/ringing sibling closure (closure
  // rinq-mp-007-call-offer-ringing-classification v2, plan §3 Slice B.5).
  // Localfixture-only. Produces an encrypted CallMessage.Offer envelope into
  // <accountDir(B)>/inbound_transport_queue/<seq>_<digest>.bin AND a companion
  // metadata file <accountDir(B)>/pending_metadata/<envelope_event_id>.json
  // with priority=voip + channel=signal_call_channel + call_offer_id (per the
  // companion-metadata-file substrate binding from the call-offer plan §1.4).
  // Donor's handleDrainProfileTransport sees both and emits a `call_offer`
  // typed event in the drain response.
  //
  // CallMessage.Offer content is constructed inline (no benchmarkShared edit
  // per plan §3 Slice B.6 preferred path); existing OtherClient.encrypt is
  // reused to produce a real Signal-protocol-decryptable envelope.
  //
  // Active-mount guard mirrors handleSeedTransportMessage (B MUST be the
  // active mounted profile so OtherClient's encrypt path can write to B's
  // session state).
  private fun handleSeedCallOfferWithTransportPriority(context: Context, intent: Intent) {
    val aciHash = intent.getStringExtra("aci_hash")
    if (aciHash.isNullOrEmpty()) {
      Log.w(TAG, "SeedCallOfferWithTransportPriority: missing aci_hash extra")
      return
    }
    val callOfferId = intent.getStringExtra("call_offer_id")
    if (callOfferId.isNullOrEmpty()) {
      Log.w(TAG, "SeedCallOfferWithTransportPriority: missing call_offer_id extra")
      return
    }
    val payload = intent.getStringExtra("payload") ?: "mp007-call-offer-test"
    val payloadDigest = sha256Hex16Bytes("call_offer:$callOfferId:$payload".toByteArray())

    val active = AccountContextManager.getActiveAccountId(context)
    if (active != aciHash) {
      Log.w(TAG, "SeedCallOfferWithTransportPriority: profile_id=$aciHash active_account=$active status=fail error=not_mounted")
      return
    }

    val accountDir = AccountContextManager.accountDir(context, aciHash)
    val queueDir = File(accountDir, "inbound_transport_queue")
    val metadataDir = File(accountDir, "pending_metadata")
    queueDir.mkdirs()
    metadataDir.mkdirs()
    val marker = File(queueDir, ".seed_call_offer_$payloadDigest.marker")
    if (marker.exists() && marker.length() > 0) {
      val existingEventId = marker.readText().trim()
      Log.i(TAG, "SeedCallOfferWithTransportPriority: profile_id=$aciHash envelope_event_id=$existingEventId bytes=0 call_offer_id=$callOfferId queue_path=${marker.parent} metadata_path=${File(metadataDir, "$existingEventId.json").absolutePath} status=skipped_existing")
      return
    }

    try {
      if (SignalStore.account.aci == null) {
        Log.i(TAG, "SeedCallOfferWithTransportPriority: profile_id=$aciHash SignalStore not yet registered; running TestUsers.setupSelf()")
        org.signal.benchmark.setup.TestUsers.setupSelf()
      }
      val aciProtocolStore = AppDependencies.protocolStore.aci()
      val aciPreKeysMeta = SignalStore.account.aciPreKeys
      val selfAci = SignalStore.account.requireAci()
      if (SignalDatabase.signedPreKeys.getAll(selfAci).isEmpty()) {
        PreKeyUtil.generateAndStoreSignedPreKey(aciProtocolStore, aciPreKeysMeta)
      }
      if (SignalDatabase.kyberPreKeys.getAllLastResort(selfAci).isEmpty()) {
        PreKeyUtil.generateAndStoreLastResortKyberPreKey(aciProtocolStore, aciPreKeysMeta)
      }

      val syntheticAci = ServiceId.parseOrThrow("00000000-0000-4000-8000-000000c0de08")
      val syntheticE164 = "+15555550996"
      val syntheticIdKeyPair = IdentityKeyPair.generate()
      val syntheticProfileKey = ProfileKey(ByteArray(32) { 0x38 })
      val otherClient = OtherClient(syntheticAci, syntheticE164, syntheticIdKeyPair, syntheticProfileKey)

      val now = System.currentTimeMillis()
      // Construct call-offer EnvelopeContent inline. CallMessage.Offer wire-
      // proto fields: id (UInt64), type (Offer.Type enum), opaque (bytes) —
      // all optional. Set id (derived from callOfferId.hashCode()) + type
      // (OFFER_AUDIO_CALL = 0) for a minimally-valid offer.
      val callOfferContent = Content.Builder()
        .callMessage(
          CallMessage.Builder()
            .offer(
              CallMessage.Offer.Builder()
                .id(callOfferId.hashCode().toLong())
                .type(CallMessage.Offer.Type.OFFER_AUDIO_CALL)
                .build()
            )
            .build()
        )
        .build()
      val envelopeContent = EnvelopeContent.encrypted(callOfferContent, ContentHint.IMPLICIT, Optional.empty())
      val rawEnvelope = otherClient.encrypt(envelopeContent, now, useSealedSender = false)
      // urgent=true so the v3 message-fallback predicate would also match this
      // envelope IF the companion metadata file is absent (Branch 5 failure-
      // recovery sub-case). With the metadata present, the call_offer-
      // classifier wins per decision order (i) before the v3 message
      // predicate (iii).
      val envelope = rawEnvelope.newBuilder()
        .sourceServiceId(syntheticAci.toString())
        .sourceServiceIdBinary(syntheticAci.toByteString())
        .sourceDeviceId(1)
        .urgent(true)
        .build()
      val envelopeBytes = envelope.encode()
      val envelopeEventId = sha256Hex16Bytes(envelopeBytes)

      // Write envelope first, then companion metadata (so a partial-crash
      // before the metadata commits leaves the envelope to fall through to
      // the v3 message predicate — degraded silent miss per Branch 5 —
      // rather than a metadata-only orphan that classifies a non-existent
      // envelope).
      val seq = System.currentTimeMillis()
      val queueFile = File(queueDir, "${seq}_$payloadDigest.bin")
      queueFile.writeBytes(envelopeBytes)

      val metadataFile = File(metadataDir, "$envelopeEventId.json")
      val metaJson = JSONObject().apply {
        put("event_id", envelopeEventId)
        put("priority", "voip")
        put("channel", "signal_call_channel")
        put("call_offer_id", callOfferId)
        put("source_uuid", syntheticAci.toString())
        put("server_timestamp", envelope.serverTimestamp ?: now)
      }
      metadataFile.writeText(metaJson.toString())
      marker.writeText(envelopeEventId)

      Log.i(TAG, "SeedCallOfferWithTransportPriority: profile_id=$aciHash envelope_event_id=$envelopeEventId bytes=${envelopeBytes.size} call_offer_id=$callOfferId queue_path=${queueFile.absolutePath} metadata_path=${metadataFile.absolutePath} status=ok")
    } catch (e: Exception) {
      Log.w(TAG, "SeedCallOfferWithTransportPriority: profile_id=$aciHash call_offer_id=$callOfferId status=fail sub_step=encrypt_or_store error=${e.javaClass.simpleName}", e)
    }
  }

  // MP-007 call-offer/ringing sibling closure: writes a standalone metadata-
  // only file <accountDir(B)>/pending_metadata/<derived_event_id>.call_state.json
  // — no companion envelope (per plan §1.4 binding: call_state is a transient
  // lifecycle signal, not envelope-content-derived). Donor's drain handler
  // synthesizes a `call_state` typed event from this metadata with content-
  // addressed event_id = SHA-256(canonical_json)[0:16].
  private fun handleSeedCallStateFollowup(context: Context, intent: Intent) {
    val aciHash = intent.getStringExtra("aci_hash")
    if (aciHash.isNullOrEmpty()) {
      Log.w(TAG, "SeedCallStateFollowup: missing aci_hash extra")
      return
    }
    val callOfferId = intent.getStringExtra("call_offer_id")
    if (callOfferId.isNullOrEmpty()) {
      Log.w(TAG, "SeedCallStateFollowup: missing call_offer_id extra")
      return
    }
    val newState = intent.getStringExtra("new_state")
    if (newState.isNullOrEmpty()) {
      Log.w(TAG, "SeedCallStateFollowup: missing new_state extra")
      return
    }
    val accountDir = AccountContextManager.accountDir(context, aciHash)
    val metadataDir = File(accountDir, "pending_metadata")
    metadataDir.mkdirs()

    val sourceUuid = intent.getStringExtra("source_uuid") ?: ""
    val serverTs = intent.getLongExtra("server_timestamp", System.currentTimeMillis())

    // Content-addressed event_id from canonical-JSON of the immutable fields
    // (must match the donor's exact canonicalization in
    // handleDrainProfileTransport so a re-seed produces the same event_id and
    // the donor dedup ledger suppresses duplicate emission).
    val canonical = "{\"call_offer_id\":\"$callOfferId\",\"new_state\":\"$newState\",\"source_uuid\":\"$sourceUuid\",\"server_timestamp\":$serverTs}"
    val eventId = sha256Hex16Bytes(canonical.toByteArray(Charsets.UTF_8))

    val metadataFile = File(metadataDir, "$eventId.call_state.json")
    val metaJson = JSONObject().apply {
      put("event_id", eventId)
      put("priority", JSONObject.NULL)
      put("channel", JSONObject.NULL)
      put("source_uuid", sourceUuid)
      put("server_timestamp", serverTs)
      put(
        "call_state_followup",
        JSONObject().apply {
          put("call_offer_id", callOfferId)
          put("new_state", newState)
        }
      )
    }
    metadataFile.writeText(metaJson.toString())
    Log.i(TAG, "SeedCallStateFollowup: profile_id=$aciHash call_offer_id=$callOfferId new_state=$newState event_id=$eventId metadata_path=${metadataFile.absolutePath} status=ok")
  }

  // MP-007 production-call-push-metadata-threading v2 (plan §3 Slice B.6).
  // Localfixture-only test harness exercising the SAME extracted-for-test
  // entries the production path uses:
  //   - mode "S1": writes a per-FCM call-push provisional via the public
  //     FcmReceiveService.writeCallPushProvisionalForTest entry (no real
  //     FCM round-trip; the SAME private writeCallPushProvisional helper
  //     onMessageReceived calls);
  //   - mode "S2": constructs a synthetic encrypted envelope via
  //     OtherClient.encrypt + Generator (same primitives the accepted
  //     decryptable-envelope-fixture-seed uses) AND invokes the
  //     extracted-for-test InactiveAccountDrainer.processEnvelopeForTest
  //     entry which reads the SAME getInactiveAccounts(context) snapshot
  //     the production drainAll reads.
  //
  // Sub-case 7 (Case E sequential gate) threads the per-call counter via
  // the `envelopes_correlated_this_drain` intent extra; the handler logs
  // `counter_in` and `counter_out` so the verifier can extract counter_out
  // and pass it as counter_in for the next broadcast.
  //
  // Active-mount guard mirrors handleSeedTransportMessage: B MUST be the
  // active mounted profile so OtherClient's encrypt path can write to B's
  // session state.
  private fun handleTriggerFcmReceiveProductionShaped(context: Context, intent: Intent) {
    val mode = intent.getStringExtra("mode") ?: ""
    when (mode) {
      "S1" -> {
        val fcmMessageId = intent.getStringExtra("fcm_message_id") ?: ""
        if (fcmMessageId.isEmpty()) {
          Log.w(TAG, "TriggerFcmReceiveProductionShaped[S1]: missing fcm_message_id")
          return
        }
        val priority = intent.getStringExtra("priority") ?: "voip"
        val channel = intent.getStringExtra("channel") ?: "signal_call_channel"
        val dataType = intent.getStringExtra("data_type") ?: "call"
        val sentTime = intent.getLongExtra("sent_time", System.currentTimeMillis())
        // Allow callers (sub-case 4 — provisional expired / Case D) to
        // override the created_ts to a past timestamp so the provisional
        // is observed as expired without waiting 5 minutes of wall-clock.
        val createdTs = intent.getLongExtra("created_ts", System.currentTimeMillis())
        org.thoughtcrime.securesms.gcm.FcmReceiveService.writeCallPushProvisionalForTest(
          context,
          fcmMessageId,
          priority,
          channel,
          dataType,
          sentTime,
          createdTs
        )
        Log.i(TAG, "TriggerFcmReceiveProductionShaped[S1]: fcm_message_id=$fcmMessageId priority=$priority channel=$channel data_type=$dataType created_ts=$createdTs status=ok")
      }
      "S2" -> {
        val aciHash = intent.getStringExtra("aci_hash") ?: ""
        if (aciHash.isEmpty()) {
          Log.w(TAG, "TriggerFcmReceiveProductionShaped[S2]: missing aci_hash")
          return
        }
        val payload = intent.getStringExtra("payload") ?: "mp007-prodfcm-payload"
        val previousCounter = intent.getIntExtra("envelopes_correlated_this_drain", 0)

        // Construct synthetic encrypted envelope via the SAME pipeline the
        // accepted decryptable-envelope-fixture-seed + transport-message seed
        // use. The verifier flow for sub-case 1 + 7 is:
        //   (1) SET_ACTIVE=B → cold_start → B mounted (in-memory SignalStore
        //       holds B's session state)
        //   (2) SET_ACTIVE=A on disk (file-write only; no cold-restart →
        //       SignalStore.account.aci STILL B in-process)
        //   (3) TRIGGER_FCM_RECEIVE_PRODUCTION_SHAPED mode=S2 aci_hash=B
        //       → getActiveAccountId(context) reads disk (returns A), but
        //         SignalStore.account.aci is B → OtherClient.encrypt works
        //         for B's session; the call-push correlation snapshot reads
        //         getInactiveAccounts(context) which returns [B] (B is
        //         disk-inactive). Eligible.
        //
        // Therefore the disk-based active-mount guard from
        // handleSeedTransportMessage/handleSeedDecryptableEnvelope is
        // INTENTIONALLY relaxed here — the only invariant we need is that
        // SignalStore.account.aci is initialized (the OtherClient.encrypt
        // will throw and the catch logs fail otherwise).
        val active = AccountContextManager.getActiveAccountId(context)
        val mountedAci = try { SignalStore.account.aci?.toString() } catch (_: Exception) { null }
        Log.i(TAG, "TriggerFcmReceiveProductionShaped[S2]: profile_id=$aciHash disk_active=$active in_memory_aci=$mountedAci")
        try {
          if (SignalStore.account.aci == null) {
            org.signal.benchmark.setup.TestUsers.setupSelf()
          }
          val aciProtocolStore = AppDependencies.protocolStore.aci()
          val aciPreKeysMeta = SignalStore.account.aciPreKeys
          val selfAci = SignalStore.account.requireAci()
          if (SignalDatabase.signedPreKeys.getAll(selfAci).isEmpty()) {
            PreKeyUtil.generateAndStoreSignedPreKey(aciProtocolStore, aciPreKeysMeta)
          }
          if (SignalDatabase.kyberPreKeys.getAllLastResort(selfAci).isEmpty()) {
            PreKeyUtil.generateAndStoreLastResortKyberPreKey(aciProtocolStore, aciPreKeysMeta)
          }

          val syntheticAci = ServiceId.parseOrThrow("00000000-0000-4000-8000-000000c0de08")
          val syntheticE164 = "+15555550998"
          val syntheticIdKeyPair = IdentityKeyPair.generate()
          val syntheticProfileKey = ProfileKey(ByteArray(32) { 0x39 })
          val otherClient = org.signal.benchmark.setup.OtherClient(
            syntheticAci,
            syntheticE164,
            syntheticIdKeyPair,
            syntheticProfileKey
          )

          val now = System.currentTimeMillis()
          val envelopeContent = org.signal.benchmark.setup.Generator.encryptedTextMessage(now = now, message = payload)
          val rawEnvelope = otherClient.encrypt(envelopeContent, now, useSealedSender = false)
          val envelope = rawEnvelope.newBuilder()
            .sourceServiceId(syntheticAci.toString())
            .sourceServiceIdBinary(syntheticAci.toByteString())
            .sourceDeviceId(1)
            .urgent(true)
            .build()
          val envelopeBytes = envelope.encode()
          val serverTimestamp = System.currentTimeMillis()

          // Invoke the extracted-for-test entry that calls the SAME private
          // processEnvelopeAdditive production drainAccount invokes.
          val newCounter = InactiveAccountDrainer.processEnvelopeForTest(
            context,
            aciHash,
            envelopeBytes,
            serverTimestamp,
            previousCounter
          )
          Log.i(TAG, "TriggerFcmReceiveProductionShaped[S2]: aciHash=$aciHash counter_in=$previousCounter counter_out=$newCounter status=ok")
        } catch (e: Exception) {
          Log.w(TAG, "TriggerFcmReceiveProductionShaped[S2]: aciHash=$aciHash status=fail error=${e.javaClass.simpleName}", e)
        }
      }
      else -> Log.w(TAG, "TriggerFcmReceiveProductionShaped: unknown mode='$mode' (expected S1 or S2)")
    }
  }

  // MP-002 add-profile L3 matrix proof (closure
  // rinq-mp-002-add-profile-l3-matrix-proof v2 + plan §1.4.9): forwards a
  // synthetic `plugin/onUIAction` notification to all connected plugins via
  // `PluginSystem.notifyPluginUIAction` — the SAME PluginConnectionManager
  // path the donor PluginDetailScreen uses for a rendered Add Profile button
  // tap. NOT a production trigger; localfixture-only verifier substrate per
  // binding constraint #4 ("UI action must be driven through plugin/onUIAction
  // boundary"). Pass-through extras for failure-injection test flags
  // (fail_next_create_profile → AndroidSignalHandlers.failNextCreateProfileForTest;
  // fail_next_remount_profile → debug.rinq.forceRemountInitiationFailOnce sysprop).
  private fun handleTriggerUIAction(context: Context, intent: Intent) {
    val actionMethod = intent.getStringExtra("action_method")
    if (actionMethod.isNullOrEmpty()) {
      Log.w(TAG, "TriggerUIAction: missing action_method extra")
      return
    }

    // Apply pass-through test flags BEFORE dispatching the UI action, so the
    // synthetic action's downstream donor call (e.g., signal/createProfile,
    // signal/remountProfile) sees the toggle.
    if (intent.getBooleanExtra("fail_next_create_profile", false)) {
      org.thoughtcrime.securesms.spp.PluginSystem.handlers.failNextCreateProfileForTest = true
      Log.i(TAG, "TriggerUIAction: set failNextCreateProfileForTest=true")
    }
    if (intent.getBooleanExtra("fail_next_remount_profile", false)) {
      // Use the additive failNextRemountProfileForTest field on
      // AndroidSignalHandlers (added by MP-002 v3 plan §B.1). The MP-004 v4
      // sysprop seam requires `adb shell setprop` (system-properties writes
      // are restricted to system uids); a non-system broadcast receiver
      // cannot reach the sysprop via reflection. The field-based toggle
      // mirrors the sysprop's one-shot semantic and produces the same
      // DEBUG-FORCED log line from handleRemountProfile.
      org.thoughtcrime.securesms.spp.PluginSystem.handlers.failNextRemountProfileForTest = true
      Log.i(TAG, "TriggerUIAction: set failNextRemountProfileForTest=true")
    }

    // Build the JSON-RPC `params` shape the plugin's handleNotification
    // expects for `plugin/onUIAction`. Donor's PluginDetailScreen sends both
    // canonical `action_method` and legacy `method` per the existing
    // MultiProfileService dispatch bridge at handleUIAction:528. We mirror
    // both so the same parser path works.
    val nestedParams = JSONObject()
    intent.getStringExtra("display_name")?.let { nestedParams.put("display_name", it) }
    intent.getStringExtra("account_id")?.let { nestedParams.put("account_id", it) }
    // Allow arbitrary additional string extras as plugin params by convention:
    // any extra prefixed with `param_` is unwrapped into nestedParams.
    intent.extras?.keySet()?.forEach { k ->
      if (k.startsWith("param_")) {
        val v = intent.getStringExtra(k)
        if (v != null) nestedParams.put(k.substring("param_".length), v)
      }
    }
    val rpcParams = JSONObject()
      .put("action_method", actionMethod)
      .put("method", actionMethod) // legacy field per MultiProfileService.kt:528
      .put("params", nestedParams)

    val paramsJson = kotlinx.serialization.json.Json.parseToJsonElement(rpcParams.toString())
    org.thoughtcrime.securesms.spp.PluginSystem.notifyPluginUIAction(context, paramsJson)
    Log.i(TAG, "TriggerUIAction: dispatched action_method=$actionMethod params=$nestedParams status=ok")
  }
}
