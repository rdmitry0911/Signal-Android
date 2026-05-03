package org.thoughtcrime.securesms.rinq.localfixture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.spp.AccountContextManager
import org.thoughtcrime.securesms.spp.PendingEnvelopeStore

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
      else -> Log.w(TAG, "LocalfixtureSeed: unknown action ${intent.action}")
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
}
