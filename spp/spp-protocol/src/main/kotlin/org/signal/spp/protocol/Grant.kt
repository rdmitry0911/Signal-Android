package org.signal.spp.protocol

import kotlinx.serialization.Serializable

/**
 * Grant token — Ed25519-signed capability token issued to plugins after consent.
 * Wire-compatible with Rust spp-protocol GrantToken.
 */

@Serializable
data class GrantToken(
  val claims: GrantClaims,
  val signature: String
)

@Serializable
data class GrantClaims(
  /** Issuer (host identifier). */
  val iss: String,
  /** Subject (plugin ID). */
  val sub: String,
  /** Issued-at timestamp (Unix seconds). */
  val iat: Long,
  /** Expiry timestamp (Unix seconds). */
  val exp: Long,
  /** Approved signal methods. */
  val grants: List<String>,
  /** Denied signal methods. */
  val denied: List<String> = emptyList(),
  /** SHA-256 hash binding the grant to a specific binary/APK. */
  val binaryHash: String? = null
)

/** Method name constants for signal API. */
object SignalMethods {
  const val GET_PROFILE = "signal/getProfile"
  const val LIST_ACCOUNTS = "signal/listAccounts"
  const val LIST_PROFILES = "signal/listProfiles"
  const val CREATE_PROFILE = "signal/createProfile"
  const val REGISTER_ACCOUNT = "signal/registerAccount"
  const val OPEN_PROFILE = "signal/openProfile"
  const val DELETE_PROFILE = "signal/deleteProfile"
  const val READ_PROFILE_DB = "signal/readProfileDb"
  const val SET_WINDOW_TITLE = "signal/setWindowTitle"
  const val SEND_MESSAGE = "signal/sendMessage"
  const val READ_CONTACTS = "signal/readContacts"
  const val SHOW_NOTIFICATION = "signal/showNotification"
  const val GET_ACCOUNT_STATE = "signal/getAccountState"
  const val SET_ACCOUNT_STATE = "signal/setAccountState"
  const val SWITCH_ACCOUNT = "signal/switchAccount"
  const val LINK_DEVICE = "signal/linkDevice"
  // ANDROID_UI_E2E_001 A4c.4 — donor-side profile config persistence
  // for plugins. Plugins push refreshed display metadata
  // (display_name, given_name, family_name) for an account managed
  // by the host; the donor persists per-account via
  // AccountContextManager.updateCredentials so the next
  // signal/getProfile call reflects the pushed values. Per the
  // multi-profile acceptance spec MP-003: "Linked profile metadata
  // should be refreshed through donor APIs such as
  // signal/getProfile and persisted through signal/updateProfileConfig."
  const val UPDATE_PROFILE_CONFIG = "signal/updateProfileConfig"

  // MP-001 Profile List substrate — pointer-read primitives for the
  // plugin's renderUI ground-truth (signal/getDefaultProfile points at
  // the active profile; signal/getCurrentProfileId is a non-manifested
  // donor-only alias of the same pointer covered by JVM tests).
  const val GET_DEFAULT_PROFILE = "signal/getDefaultProfile"
  const val GET_CURRENT_PROFILE_ID = "signal/getCurrentProfileId"

  // MP-005 current-profile delete pointer repair — canonical mounted-profile
  // pointer flip + cold-restart primitives. Plugin owns survivor-selection
  // policy; donor exposes only generic pointer write and process-restart.
  // Wire shapes mirror crates/spp-protocol/src/methods/signal.rs:160-184.
  const val SET_DEFAULT_PROFILE = "signal/setDefaultProfile"
  const val REMOUNT_PROFILE = "signal/remountProfile"

  // MP-008 pending-import-on-mount — canonical pending-event drainage primitives.
  // Plugin owns trigger policy (when to call after switch/start); donor exposes
  // only generic file-level idempotent import + a localfixture-visible ledger.
  // Wire shapes mirror crates/spp-protocol/src/methods/signal.rs:186-219.
  const val IMPORT_PENDING_PROFILE_EVENTS = "signal/importPendingProfileEvents"
  const val UPDATE_SHELL_STATE = "signal/updateShellState"

  // MP-007 v3 wake/background-drain — message-only inactive-profile transport
  // drain primitives. Plugin owns wake orchestration; donor exposes per-profile
  // credentials lookup (read-only from AccountContextManager) + wake-time drain
  // that parses ONLY the outer Envelope proto wrapper, classifies via the
  // existing EnvelopeClassifier surface, writes encrypted bytes to
  // <accountDir(B)>/pending/<event_id>.bin (MP-008-compatible), and returns
  // message-typed events only (call_offer/call_state branch deferred to
  // sibling closure rinq-mp-007-call-offer-ringing-classification). NO
  // wake-time body decrypt; NO per-profile factory; NO mount swap.
  const val GET_PROFILE_TRANSPORT_CREDENTIALS = "signal/getProfileTransportCredentials"
  const val DRAIN_PROFILE_TRANSPORT = "signal/drainProfileTransport"
  const val REQUEST_BACKGROUND_BUDGET = "signal/requestBackgroundBudget"

  // Backups of the open account, and files that the user chooses.
  const val EXPORT_LOCAL_BACKUP = "signal/exportLocalBackup"
  const val SIGN_BACKUP_STATEMENT = "signal/signBackupStatement"
  const val IMPORT_LOCAL_BACKUP = "signal/importLocalBackup"
  const val OPEN_FILE = "signal/openFile"
  const val SAVE_FILE = "signal/saveFile"

  // Calls through a contact that connects them, and addresses that the user entered in the plugin.
  const val INITIATE_CALL = "signal/initiateCall"
  const val REQUEST_NETWORK_ACCESS = "signal/requestNetworkAccess"
  // SHOW_NOTIFICATION already declared above at line 46 — first production use
  // ships with this closure for message-event notification dispatch.
}

/** Method name constants for plugin callbacks. */
object PluginMethods {
  const val HELLO = "plugin/hello"
  const val READY = "plugin/ready"
  const val ON_MESSAGE_RECEIVED = "plugin/onMessageReceived"
  const val ON_UI_ACTION = "plugin/onUIAction"
  const val RENDER_UI = "plugin/renderUI"
  const val REQUEST_INITIAL_UI = "plugin/requestInitialUI"
  const val UI_UPDATED = "plugin/uiUpdated"
  const val GET_STATUS = "plugin/getStatus"
  const val SHUTDOWN = "plugin/shutdown"
  const val ON_LINK_DEVICE_COMPLETE = "plugin/onLinkDeviceComplete"
  const val ON_ACCOUNT_SWITCHED = "plugin/onAccountSwitched"
  const val ON_BACKGROUND_MESSAGE = "plugin/onBackgroundMessage"

  // MP-006/MP-008 mounted-startup hook (boundary contract S2). The host
  // invokes this on the connected account-manager plugin at startup, after the
  // pointer-keyed default_profile mount, so the plugin can run its
  // mounted-startup policy (e.g. idempotent pending-event import for the
  // mounted default_profile) using the existing generic signal/* primitives.
  const val PRE_MOUNT_PROFILE = "plugin/preMountProfile"

  // MP-004 SPP emission-order rework — generic post-mount completion hook.
  // The donor emits this AFTER every cold-restart mount (manual_switch /
  // startup_mount / any reason) with the mounted profile_id and reason. The
  // plugin runs its post-mount policy (e.g. idempotent
  // signal/importPendingProfileEvents for a freshly-mounted manual-switch
  // target so any pending envelopes queued before the switch drain through).
  // Plugin defensive-ignores when the switch-flow flag is absent or the
  // reason isn't "manual_switch" — generic emitter, plugin-side policy gate.
  const val ON_PROFILE_REMOUNT_COMPLETE = "plugin/onProfileRemountComplete"

  // MP-007 v3 wake/background-drain hook. The donor invokes this on every
  // connected plugin once per cold-restart (production app_start trigger via
  // PluginSystem.onPluginConnected callback; localfixture-only ACTION_TRIGGER_WAKE
  // re-test broadcast exercises the SAME notifyOnWake dispatch primitive). The
  // plugin enumerates inactive linked profiles and drives signal/drainProfileTransport
  // per profile to acquire pending events into <accountDir(B)>/pending/<event_id>.bin.
  // Generic emitter; plugin owns per-profile orchestration and notification policy.
  // Residual production wake triggers (push / call_push / resume / network_online)
  // are deferred to follow-on closures.
  const val ON_WAKE = "plugin/onWake"

  // How far a long call of the plugin is.
  const val ON_HOST_PROGRESS = "plugin/onHostProgress"

  // Calls that the plugin takes part in.
  const val ON_CALL_INCOMING = "plugin/onCallIncoming"
  const val ON_CALL_OUTGOING = "plugin/onCallOutgoing"
  const val ON_CALL_STATE_CHANGED = "plugin/onCallStateChanged"
  const val ON_DATA_CHANNEL_MESSAGE = "plugin/onDataChannelMessage"
}
