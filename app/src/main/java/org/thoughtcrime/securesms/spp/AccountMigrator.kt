package org.thoughtcrime.securesms.spp

import android.content.Context
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient

/**
 * Keeps the user's account when an account manager plugin is installed or removed. No data is moved or
 * copied in either direction: only the pointer to the mounted profile changes.
 */
object AccountMigrator {

  private val TAG = Log.tag(AccountMigrator::class)

  /**
   * The plugin was installed over a registered account: list that account as a profile and make it the
   * active one. Its data stays in the app's own directories, which are the ones in use right now, so no
   * restart is needed. Runs on every start, once the stores are open.
   */
  fun adoptRegisteredAccount(context: Context) {
    val aci = SignalStore.account.aci?.toString()
    if (aci == null || !SignalStore.account.isRegistered || AccountContextManager.getActiveAccountId(context) != null) {
      return
    }

    val aciHash = AccountContextManager.aciHash(aci)
    if (AccountContextManager.accountDir(context, aciHash).resolve("databases/signal.db").exists()) {
      Log.w(TAG, "Not adopting $aciHash: this account already has a separate profile")
      return
    }

    // The pointer is last. Without it, the next start repeats all of this.
    AccountContextManager.setUsesStandardLocation(context, aciHash)
    AccountContextManager.saveCredentials(
      context,
      AccountContextManager.AccountCredentials(
        aci = aci,
        pni = SignalStore.account.pni?.toString() ?: "",
        e164 = SignalStore.account.e164 ?: "",
        password = SignalStore.account.servicePassword ?: "",
        deviceId = SignalStore.account.deviceId,
        displayName = Recipient.self().profileName.toString().ifEmpty { SignalStore.account.e164 ?: "" }
      )
    )
    AccountContextManager.setActiveAccountId(context, aciHash)
    AccountContextManager.mountedId = aciHash
    Log.i(TAG, "Adopted the registered account as profile $aciHash")
  }

  /**
   * The plugin is absent: mount the chosen default profile in place. ApplicationContext redirects the
   * data paths to it, so this only makes sure that the pointer names a profile. The other profiles stay
   * on disk untouched.
   */
  fun ensureDefaultProfile(context: Context) {
    if (!AccountContextManager.hasAccounts(context)) return

    if (AccountContextManager.getActiveAccountId(context) == null) {
      AccountContextManager.listAccounts(context).firstOrNull()?.let {
        AccountContextManager.setActiveAccountId(context, AccountContextManager.aciHash(it.aci))
      }
    }
    Log.i(TAG, "Plugin absent: default_profile mounted in place; non-selected profiles preserved (zero-copy)")
  }
}
