package org.thoughtcrime.securesms.rinq.localfixture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject
import org.signal.core.util.Hex
import org.signal.core.util.concurrent.SignalExecutors
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import java.security.MessageDigest

/**
 * Answers with the SHA-256 of everything that all devices of an account share, so that a test can compare a linked
 * device with its primary device. Only in the localfixture source set.
 *
 *     adb shell am broadcast -n <package>/org.thoughtcrime.securesms.rinq.localfixture.AccountKeysReceiver
 */
class AccountKeysReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    require(BuildConfig.FLAVOR_environment == "localfixture") { "AccountKeysReceiver invoked outside localfixture build" }

    val result = goAsync()
    SignalExecutors.BOUNDED.execute {
      val account = SignalStore.account
      val values = mapOf(
        "profileKey" to Recipient.self().fresh().profileKey,
        "accountEntropyPool" to account.accountEntropyPool.value.toByteArray(),
        "masterKey" to SignalStore.svr.masterKey.serialize(),
        "storageKey" to SignalStore.storageService.storageKey.serialize(),
        "mediaRootBackupKey" to SignalStore.backup.mediaRootBackupKey.value,
        "aciIdentityKey" to account.aciIdentityKey.publicKey.serialize(),
        "pniIdentityKey" to account.pniIdentityKey.publicKey.serialize(),
        "username" to account.username?.toByteArray(),
        "usernameLink" to account.usernameLink?.entropy,
        "paymentsEntropy" to SignalStore.payments.paymentsEntropy?.bytes,
        "pin" to SignalStore.svr.pin?.toByteArray(),
        "temporaryMasterKey" to SignalStore.svr.masterKeyForInitialDataRestore?.serialize()
      )
      val hashes = values.mapValues { (_, value) -> value?.let { Hex.toStringCondensed(MessageDigest.getInstance("SHA-256").digest(it)) } ?: "none" }
      result.resultData = JSONObject(hashes).toString()
      result.finish()
    }
  }
}
