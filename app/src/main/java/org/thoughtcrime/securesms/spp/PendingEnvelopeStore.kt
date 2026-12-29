package org.thoughtcrime.securesms.spp

import android.content.Context
import org.signal.core.util.logging.Log
import java.io.File
import java.security.MessageDigest

/**
 * MP-008: outcome of an importPending call. `imported` is the number of
 * pending-envelope files transitioned to the donor-owned ledger this call;
 * `remaining` is the post-call count of pending files left.
 */
data class ImportOutcome(val imported: Int, val remaining: Int)

/**
 * Stores raw envelope bytes for inactive accounts in their pending/ directory.
 * Envelopes are stored BEFORE ACK on the WebSocket to prevent data loss.
 * When the account becomes active, pending envelopes are replayed through the full pipeline.
 */
object PendingEnvelopeStore {

  private val TAG = Log.tag(PendingEnvelopeStore::class)

  fun store(context: Context, aciHash: String, envelope: ByteArray, serverTimestamp: Long) {
    val dir = AccountContextManager.pendingDir(context, aciHash)
    dir.mkdirs()
    val file = File(dir, "${serverTimestamp}_${System.nanoTime()}.bin")
    AccountContextManager.writeDurably(file, envelope)
  }

  fun getPendingCount(context: Context, aciHash: String): Int = getPendingFiles(context, aciHash).size

  fun getPendingFiles(context: Context, aciHash: String): List<File> {
    val dir = AccountContextManager.pendingDir(context, aciHash)
    return dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") }?.sortedBy { it.name } ?: emptyList()
  }

  fun clearPending(context: Context, aciHash: String) {
    val dir = AccountContextManager.pendingDir(context, aciHash)
    dir.listFiles()?.forEach { it.delete() }
    Log.i(TAG, "Cleared pending envelopes for $aciHash")
  }

  /**
   * MP-008: idempotent import of pending envelopes for a profile.
   *
   * For each pending envelope file (sorted by name, optionally limited):
   *   - Compute event_id = first 32 hex chars of sha256(envelope_bytes).
   *   - If event_id is already in <accountDir>/imported_events.txt → SKIPPED:
   *     remove the pending file (it was already imported on a prior call) but
   *     do NOT append to the ledger.
   *   - Else → IMPORTED: append event_id to imported_events.txt, copy envelope
   *     bytes to <accountDir>/imported/<event_id>.bin, remove the pending file.
   *
   * The donor-owned <accountDir>/imported/ directory + imported_events.txt
   * ledger constitute the localfixture-visible final result for MP-008
   * acceptance per the anomaly's split scope (full SignalDatabase row
   * insertion remains OUT OF SCOPE).
   */
  fun importPending(context: Context, aciHash: String, limit: Int? = null): ImportOutcome {
    val accountDir = AccountContextManager.accountDir(context, aciHash)
    val pendingDir = AccountContextManager.pendingDir(context, aciHash)
    val importedDir = File(accountDir, "imported")
    val ledgerFile = File(accountDir, "imported_events.txt")

    val pendingFiles = pendingDir.listFiles()?.sortedBy { it.name } ?: emptyList()
    if (pendingFiles.isEmpty()) {
      return ImportOutcome(imported = 0, remaining = 0)
    }

    val seen: MutableSet<String> = if (ledgerFile.exists()) {
      ledgerFile.readLines().filter { it.isNotEmpty() }.toMutableSet()
    } else mutableSetOf()

    importedDir.mkdirs()

    val maxFiles = limit?.coerceAtLeast(0) ?: pendingFiles.size
    var imported = 0
    var processed = 0
    for (pendingFile in pendingFiles) {
      if (processed >= maxFiles) break
      processed++
      val bytes = try {
        pendingFile.readBytes()
      } catch (e: Exception) {
        Log.w(TAG, "importPending: read failed file=${pendingFile.name}", e)
        continue
      }
      val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
      val eventId = digest.take(16).joinToString("") { "%02x".format(it) }
      if (eventId in seen) {
        if (!pendingFile.delete()) {
          Log.w(TAG, "importPending: failed to delete duplicate pending file ${pendingFile.name}")
        }
        continue
      }
      val importedFile = File(importedDir, "$eventId.bin")
      try {
        importedFile.writeBytes(bytes)
      } catch (e: Exception) {
        Log.w(TAG, "importPending: failed to write imported file event_id=$eventId", e)
        continue
      }
      ledgerFile.appendText("$eventId\n")
      seen.add(eventId)
      if (!pendingFile.delete()) {
        Log.w(TAG, "importPending: failed to delete pending file ${pendingFile.name}")
      }
      imported++
    }

    val remaining = pendingDir.listFiles()?.size ?: 0
    Log.i(TAG, "importPending: aciHash=$aciHash imported=$imported remaining=$remaining ledgerSize=${seen.size}")
    return ImportOutcome(imported = imported, remaining = remaining)
  }
}
