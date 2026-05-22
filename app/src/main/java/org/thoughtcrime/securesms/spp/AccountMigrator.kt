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

      // Plugin removed/absent: mount the chosen default_profile IN PLACE
      // (zero-copy). MP-010 (docs/multi-profile-acceptance-spec.md), the
      // host/plugin boundary contract (C-SINGLE-MOUNT / C-NO-PLUGIN) and
      // AGENTS.md require plugin removal to leave one selected profile usable
      // WITHOUT data migration and to preserve non-selected profile dirs as
      // data ("Switching ... pointer/remount based, not DB-copy based").
      //
      // The pointer-keyed ApplicationContext redirect (onCreate, after early
      // discovery) already mounts files/accounts/{active_account}/ in place, so
      // here we only ensure the active_account pointer (the canonical
      // default_profile) names a surviving account and return false: no
      // destructive migrateToStandard, no DB copy/move into signal.db, no
      // accountsRoot.deleteRecursively(), no active_account deletion, no cold
      // restart. Returning false lets the existing in-place mount run; the
      // donor then behaves as a normal single-profile client on the chosen
      // profile while non-selected profile directories remain untouched data.
      !hasPlugin && hasAccountDirs -> {
        val activeId = AccountContextManager.getActiveAccountId(context)
        if (activeId == null) {
          val accounts = AccountContextManager.listAccounts(context)
          if (accounts.isNotEmpty()) {
            AccountContextManager.setActiveAccountId(
              context,
              AccountContextManager.aciHash(accounts[0].aci)
            )
          }
        }
        Log.i(TAG, "Plugin absent: default_profile mounted in place; non-selected profiles preserved (zero-copy)")
        false
      }

      else -> false
    }
  }
}
