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
  private val PROFILE_ID = Regex("[0-9a-f]{16}")

  /** Held while a profile that is not open is written to, chosen as the next one, or deleted. */
  val lock = Any()

  /** The profile whose data this process uses. The pointer can already name the next one. */
  @Volatile
  var mountedId: String? = null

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

  fun accountDir(context: Context, aciHash: String): File {
    require('/' !in aciHash && !aciHash.startsWith(".")) { "Not a profile id" }
    return File(accountsRoot(context), aciHash)
  }

  /** The databases of a profile, open or not. */
  fun databasesDir(context: Context, aciHash: String): File =
    File(if (usesStandardLocation(context, aciHash)) File(context.applicationInfo.dataDir) else accountDir(context, aciHash), "databases")

  private fun activeAccountFile(context: Context): File =
    File(context.filesDir, "active_account")

  /** The account that was open before the current one. */
  fun lastActiveAccountFile(context: Context): File =
    File(context.filesDir, ".last_active_account")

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

  /**
   * Called once at the start of the process.
   *
   * @return the data directory to mount, or null for the app's own directories
   */
  @JvmStatic
  fun mount(context: Context): File? {
    val active = getActiveAccountId(context) ?: return null
    mountedId = active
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
    return root.exists() && root.listFiles()?.any { it.isDirectory && !it.name.startsWith(".") } == true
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
            Log.w(TAG, "Failed to read credentials from ${dir.name}: ${e.javaClass.simpleName}") // its message has a part of the file
            null
          }
        } else null
      } ?: emptyList()
  }

  fun getInactiveAccounts(context: Context): List<AccountCredentials> {
    val activeId = getActiveAccountId(context) ?: return emptyList()
    return listAccounts(context).filter { aciHash(it.aci) != activeId && aciHash(it.aci) != mountedId }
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
    Log.i(TAG, "Saved credentials for $hash")
  }

  fun getCredentials(context: Context, aciHash: String): AccountCredentials? {
    val credFile = File(accountDir(context, aciHash), "credentials.json")
    if (!credFile.exists()) return null
    return try {
      json.decodeFromString<AccountCredentials>(credFile.readText())
    } catch (e: Exception) {
      Log.w(TAG, "Failed to read credentials for $aciHash: ${e.javaClass.simpleName}")
      null
    }
  }

  /** False for the open profile, the app's own account, and anything that is not a profile. */
  fun canDelete(context: Context, profileId: String): Boolean {
    if (!PROFILE_ID.matches(profileId) || profileId == mountedId || profileId == getActiveAccountId(context)) return false
    val dir = accountDir(context, profileId)
    return dir.isDirectory && !isLink(dir) && !usesStandardLocation(context, profileId)
  }

  /**
   * Removes the credentials, messages and keys of a profile. It is gone at once: a crash can only leave
   * files in `.deleted`, which [finishDeletions] removes at the next start.
   *
   * @return false if this profile cannot be deleted
   */
  fun deleteAccount(context: Context, profileId: String): Boolean = synchronized(lock) {
    if (!canDelete(context, profileId)) return false

    val trash = trashDir(context).apply { mkdirs() }
    if (!accountDir(context, profileId).renameTo(File(trash, "$profileId-${System.nanoTime()}"))) {
      throw IOException("Failed to delete profile $profileId")
    }
    lastActiveAccountFile(context).let { if (it.exists() && it.readText().trim() == profileId) it.delete() }
    Log.i(TAG, "Deleted account $profileId")
    finishDeletions(context)
    true
  }

  fun finishDeletions(context: Context) = synchronized(lock) {
    val trash = trashDir(context)
    if (trash.exists() && !deleteTree(trash)) {
      Log.w(TAG, "Some files of a deleted account are still there")
    }
  }

  private fun trashDir(context: Context): File = File(accountsRoot(context), ".deleted")

  /** Does not follow links, so nothing outside of [file] is deleted. */
  fun deleteTree(file: File): Boolean {
    if (!isLink(file)) {
      file.listFiles()?.forEach { deleteTree(it) }
    }
    return file.delete()
  }

  private fun isLink(file: File): Boolean =
    File(file.parentFile!!.canonicalFile, file.name).let { it.canonicalFile != it.absoluteFile }

  // -- Pending envelopes --

  fun pendingDir(context: Context, aciHash: String): File =
    File(accountDir(context, aciHash), "pending")

  fun getPendingCount(context: Context, aciHash: String): Int =
    PendingEnvelopeStore.getPendingFiles(context, aciHash).size
}
