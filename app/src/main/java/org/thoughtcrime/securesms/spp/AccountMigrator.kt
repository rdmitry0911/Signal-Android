package org.thoughtcrime.securesms.spp

import android.content.Context
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.io.File

/**
 * Handles bidirectional migration between standard single-account mode
 * and multi-account (plugin-managed) mode.
 *
 * - Activate plugin: standard paths → accounts/{aci}/ (File.renameTo = instant)
 * - Deactivate plugin: accounts/{aci}/ → standard paths (File.renameTo = instant)
 */
object AccountMigrator {

  private val TAG = Log.tag(AccountMigrator::class)

  /**
   * Migrate existing single-account data INTO multi-account directory structure.
   * Called when account manager plugin is activated on Rinq with existing account.
   *
   * @return true if migration was performed and restart is needed
   */
  fun migrateToPlugin(context: Context): Boolean {
    if (!SignalStore.account.isRegistered) {
      Log.i(TAG, "No registered account to migrate")
      return false
    }

    val aci = SignalStore.account.aci?.toString()
    if (aci.isNullOrEmpty()) {
      Log.w(TAG, "No ACI available for migration")
      return false
    }

    val aciHash = AccountContextManager.aciHash(aci)

    // Check if already migrated
    if (AccountContextManager.getActiveAccountId(context) != null) {
      Log.i(TAG, "Already in multi-account mode")
      return false
    }

    Log.i(TAG, "Migrating to plugin mode: $aciHash")

    val standardDbDir = context.getDatabasePath("signal.db").parentFile ?: return false
    val accountDir = AccountContextManager.accountDir(context, aciHash)
    val accountDbDir = File(accountDir, "databases")
    accountDbDir.mkdirs()

    // Move databases (renameTo = atomic on same filesystem, instant)
    val dbNames = listOf("signal.db", "signal.db-wal", "signal.db-shm",
      "signal-key-value.db", "signal-key-value.db-wal", "signal-key-value.db-shm",
      "signal-jobmanager.db", "signal-megaphone.db", "signal-local-metrics.db")

    for (name in dbNames) {
      val src = File(standardDbDir, name)
      if (src.exists()) {
        val dst = File(accountDbDir, name)
        if (src.renameTo(dst)) {
          Log.i(TAG, "Moved $name → account dir")
        } else {
          Log.w(TAG, "Failed to move $name, copying instead")
          src.copyTo(dst, overwrite = true)
          src.delete()
        }
      }
    }

    // Move app directories (avatars, emoji, etc.)
    val appDirs = listOf("avatars", "emoji", "draft_blobs", "multi_session_blobs")
    for (dirName in appDirs) {
      val src = context.getDir(dirName, Context.MODE_PRIVATE)
      if (src.exists() && src.listFiles()?.isNotEmpty() == true) {
        val dst = File(accountDir, "app_$dirName")
        if (src.renameTo(dst)) {
          Log.i(TAG, "Moved app_$dirName → account dir")
        }
      }
    }

    // Save credentials
    AccountContextManager.saveCredentials(
      context,
      AccountContextManager.AccountCredentials(
        aci = aci,
        pni = SignalStore.account.pni?.toString() ?: "",
        e164 = SignalStore.account.e164 ?: "",
        password = SignalStore.account.servicePassword ?: "",
        deviceId = SignalStore.account.deviceId,
        displayName = try {
          org.thoughtcrime.securesms.recipients.Recipient.self().profileName.toString()
        } catch (_: Exception) { "" }
      )
    )

    // Set active account
    AccountContextManager.setActiveAccountId(context, aciHash)

    Log.i(TAG, "Migration to plugin mode complete. Restart required.")
    return true
  }

  /**
   * Migrate chosen account FROM multi-account directory structure back to standard paths.
   * Called when plugin is deactivated or removed.
   *
   * @return true if migration was performed and restart is needed
   */
  fun migrateToStandard(context: Context, keepAciHash: String): Boolean {
    val accountDir = AccountContextManager.accountDir(context, keepAciHash)
    val accountDbDir = File(accountDir, "databases")

    if (!accountDbDir.exists()) {
      Log.w(TAG, "Account directory not found: $keepAciHash")
      return false
    }

    Log.i(TAG, "Migrating to standard mode, keeping: $keepAciHash")

    val standardDbDir = context.getDatabasePath("signal.db").parentFile ?: return false
    standardDbDir.mkdirs()

    // Move databases back to standard location
    val dbFiles = accountDbDir.listFiles() ?: emptyArray()
    for (file in dbFiles) {
      val dst = File(standardDbDir, file.name)
      if (file.renameTo(dst)) {
        Log.i(TAG, "Restored ${file.name} → standard dir")
      } else {
        Log.w(TAG, "Failed to move ${file.name}, copying instead")
        file.copyTo(dst, overwrite = true)
      }
    }

    // Move app directories back
    val appDirs = accountDir.listFiles()?.filter { it.isDirectory && it.name.startsWith("app_") } ?: emptyList()
    for (dir in appDirs) {
      val targetName = dir.name.removePrefix("app_")
      val dst = context.getDir(targetName, Context.MODE_PRIVATE)
      if (dir.renameTo(dst)) {
        Log.i(TAG, "Restored ${dir.name} → standard dir")
      }
    }

    // Delete ALL account directories and metadata
    val accountsRoot = File(context.filesDir, "accounts")
    accountsRoot.deleteRecursively()
    File(context.filesDir, "active_account").delete()

    Log.i(TAG, "Migration to standard mode complete. Restart required.")
    return true
  }

  /**
   * Check if migration is needed and perform it.
   * Called early in ApplicationContext.onCreate().
   *
   * @return true if migration was performed and cold restart is needed
   */
  fun checkAndMigrate(context: Context): Boolean {
    val hasPlugin = PluginSystem.hasAccountManagerPlugin()
    val hasAccountDirs = AccountContextManager.hasAccounts(context)
    val hasStandardDb = context.getDatabasePath("signal.db").exists()

    return when {
      // Plugin just activated on existing Rinq → migrate to plugin
      hasPlugin && hasStandardDb && !hasAccountDirs -> {
        Log.i(TAG, "Plugin activated: migrating existing account to plugin mode")
        migrateToPlugin(context)
      }

      // Plugin removed, single account → auto-migrate back
      !hasPlugin && hasAccountDirs -> {
        val accounts = AccountContextManager.listAccounts(context)
        when {
          accounts.size == 1 -> {
            Log.i(TAG, "Plugin removed: auto-migrating single account to standard mode")
            migrateToStandard(context, AccountContextManager.aciHash(accounts[0].aci))
          }
          accounts.size > 1 -> {
            // Multiple accounts — needs user selection (ProfileSelectionActivity)
            // For now, migrate the active account
            val activeId = AccountContextManager.getActiveAccountId(context)
            if (activeId != null) {
              Log.i(TAG, "Plugin removed: migrating active account to standard mode (${accounts.size} accounts, others will be lost)")
              migrateToStandard(context, activeId)
            } else {
              Log.w(TAG, "Plugin removed: no active account, migrating first")
              migrateToStandard(context, AccountContextManager.aciHash(accounts[0].aci))
            }
          }
          else -> false
        }
      }

      else -> false
    }
  }
}
