package org.thoughtcrime.securesms.spp

import android.content.Context
import org.signal.core.util.logging.Log
import java.io.File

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
    file.writeBytes(envelope)
  }

  fun getPendingCount(context: Context, aciHash: String): Int {
    val dir = AccountContextManager.pendingDir(context, aciHash)
    return dir.listFiles()?.size ?: 0
  }

  fun getPendingFiles(context: Context, aciHash: String): List<File> {
    val dir = AccountContextManager.pendingDir(context, aciHash)
    return dir.listFiles()?.sortedBy { it.name } ?: emptyList()
  }

  fun clearPending(context: Context, aciHash: String) {
    val dir = AccountContextManager.pendingDir(context, aciHash)
    dir.listFiles()?.forEach { it.delete() }
    Log.i(TAG, "Cleared pending envelopes for $aciHash")
  }
}
