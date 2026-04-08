package org.thoughtcrime.securesms.spp

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File

/**
 * ContextWrapper that redirects all data paths to a per-account directory.
 *
 * When multi-account mode is active, this wraps the application context so that
 * getDatabasePath(), getDir(), and getSharedPreferences() all resolve to the
 * active account's isolated directory.
 *
 * This means SignalDatabase, KeyValueDatabase, BlobProvider, and all other
 * components that use context for data storage automatically get per-account isolation
 * without any code changes.
 */
class AccountContext(
  base: Context,
  private val accountId: String
) : ContextWrapper(base) {

  private val accountDir = File(base.filesDir, "accounts/$accountId")

  override fun getDatabasePath(name: String): File {
    val dbDir = File(accountDir, "databases")
    dbDir.mkdirs()
    return File(dbDir, name)
  }

  override fun getDir(name: String, mode: Int): File {
    val dir = File(accountDir, "app_$name")
    dir.mkdirs()
    return dir
  }

  override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
    // Prefix prefs with account id to isolate per account
    val scopedName = "${accountId}_${name ?: "default"}"
    return super.getSharedPreferences(scopedName, mode)
  }

  override fun getFilesDir(): File {
    val dir = File(accountDir, "files")
    dir.mkdirs()
    return dir
  }
}
