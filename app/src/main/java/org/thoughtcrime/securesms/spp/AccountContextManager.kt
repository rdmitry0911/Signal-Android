package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.signal.core.util.logging.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * Manages per-account data directories.
 *
 * Layout:
 *   files/accounts/{aci-hash}/
 *     credentials.json
 *     databases/signal.db
 *     databases/signal-key-value.db
 *     pending/
 *     standard_location    ← only when the databases are in the app's own directories
 *   files/active_account   ← text file with current aci-hash
 */
object AccountContextManager {

  private val TAG = Log.tag(AccountContextManager::class)
  private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

  @Serializable
  data class AccountCredentials(
    val aci: String,
    val pni: String = "",
    val e164: String = "",
    val password: String = "",
    val deviceId: Int = 1,
    val displayName: String = ""
  )

  /** Short hash of ACI for directory name (first 16 hex chars of SHA-256). */
  fun aciHash(aci: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(aci.toByteArray())
    return digest.take(8).joinToString("") { "%02x".format(it) }
  }

  // -- Directory helpers --

  private fun accountsRoot(context: Context): File =
    File(context.filesDir, "accounts")

  fun accountDir(context: Context, aciHash: String): File =
    File(accountsRoot(context), aciHash)

  private fun activeAccountFile(context: Context): File =
    File(context.filesDir, "active_account")

  /**
   * The account that was registered before a plugin was installed keeps its data in the app's own
   * directories. Such a profile is mounted without a redirect; nothing is moved or copied.
   */
  fun usesStandardLocation(context: Context, aciHash: String): Boolean =
    standardLocationMarker(context, aciHash).exists()

  fun setUsesStandardLocation(context: Context, aciHash: String) {
    accountDir(context, aciHash).mkdirs()
    writeDurably(standardLocationMarker(context, aciHash), ByteArray(0))
  }

  private fun standardLocationMarker(context: Context, aciHash: String): File =
    File(accountDir(context, aciHash), "standard_location")

  /** The data directory to mount, or null for the app's own directories. */
  @JvmStatic
  fun getMountDir(context: Context): File? {
    val active = getActiveAccountId(context) ?: return null
    return if (usesStandardLocation(context, active)) null else accountDir(context, active)
  }

  /** Replaces [file] so that a crash leaves either the old or the new content, never a part of it. */
  fun writeDurably(file: File, bytes: ByteArray) {
    val temp = File(file.parentFile, ".${file.name}.tmp")
    FileOutputStream(temp).use {
      it.write(bytes)
      it.fd.sync()
    }
    if (!temp.renameTo(file)) {
      temp.delete()
      throw IOException("Failed to replace ${file.name}")
    }
  }

  // -- Active account --

  fun getActiveAccountId(context: Context): String? {
    val file = activeAccountFile(context)
    return if (file.exists()) file.readText().trim().ifEmpty { null } else null
  }

  fun setActiveAccountId(context: Context, aciHash: String) {
    writeDurably(activeAccountFile(context), aciHash.toByteArray())
    Log.i(TAG, "Active account set to $aciHash")
  }

  // -- Account CRUD --

  fun hasAccounts(context: Context): Boolean {
    val root = accountsRoot(context)
    return root.exists() && root.listFiles()?.any { it.isDirectory } == true
  }

  fun listAccounts(context: Context): List<AccountCredentials> {
    val root = accountsRoot(context)
    if (!root.exists()) return emptyList()

    return root.listFiles()
      ?.filter { it.isDirectory }
      ?.mapNotNull { dir ->
        val credFile = File(dir, "credentials.json")
        if (credFile.exists()) {
          try {
            json.decodeFromString<AccountCredentials>(credFile.readText())
          } catch (e: Exception) {
            Log.w(TAG, "Failed to read credentials from ${dir.name}", e)
            null
          }
        } else null
      } ?: emptyList()
  }

  fun getInactiveAccounts(context: Context): List<AccountCredentials> {
    val activeId = getActiveAccountId(context) ?: return emptyList()
    return listAccounts(context).filter { aciHash(it.aci) != activeId }
  }

  fun createAccountDir(context: Context, aci: String): File {
    val hash = aciHash(aci)
    val dir = accountDir(context, hash)
    File(dir, "databases").mkdirs()
    File(dir, "pending").mkdirs()
    Log.i(TAG, "Created account directory for $hash")
    return dir
  }

  fun saveCredentials(context: Context, credentials: AccountCredentials) {
    val hash = aciHash(credentials.aci)
    val dir = accountDir(context, hash)
    dir.mkdirs()
    val credFile = File(dir, "credentials.json")
    writeDurably(credFile, json.encodeToString(AccountCredentials.serializer(), credentials).toByteArray())
    Log.i(TAG, "Saved credentials for ${credentials.e164} ($hash)")
  }

  fun getCredentials(context: Context, aciHash: String): AccountCredentials? {
    val credFile = File(accountDir(context, aciHash), "credentials.json")
    if (!credFile.exists()) return null
    return try {
      json.decodeFromString<AccountCredentials>(credFile.readText())
    } catch (e: Exception) {
      Log.w(TAG, "Failed to read credentials for $aciHash", e)
      null
    }
  }

  fun deleteAccount(context: Context, aciHash: String) {
    val dir = accountDir(context, aciHash)
    if (dir.exists()) {
      dir.deleteRecursively()
      Log.i(TAG, "Deleted account $aciHash")
    }
  }

  // -- Pending envelopes --

  fun pendingDir(context: Context, aciHash: String): File =
    File(accountDir(context, aciHash), "pending")

  fun getPendingCount(context: Context, aciHash: String): Int =
    PendingEnvelopeStore.getPendingFiles(context, aciHash).size
}
