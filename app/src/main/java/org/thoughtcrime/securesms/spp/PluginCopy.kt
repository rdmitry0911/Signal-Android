/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.signal.core.util.logging.Log
import org.signal.spp.host.PluginStateFiles
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The plugin for which the host does something, as the user allowed it. */
class CallingPlugin(val id: String, val name: String, val files: PluginStateFiles)

/** Copies files between the host, a plugin and the user. */
internal object PluginCopy {
  private val TAG = Log.tag(PluginCopy::class)
  private const val CHUNK_SIZE = 1024 * 1024
  private const val FREE_SPACE_MARGIN = 100L * 1024 * 1024

  /** The plugin and this app keep their files on the same volume. */
  fun requireSpace(context: Context, size: Long) {
    check(context.filesDir.usableSpace >= size + FREE_SPACE_MARGIN) { "there is not enough free space" }
  }

  /**
   * Stops when the coroutine is cancelled.
   *
   * @param size if known. Neither more nor less is copied then.
   * @param onCopied gets the number of bytes of each part
   * @return the number of bytes
   */
  suspend fun copy(context: Context, input: InputStream, output: OutputStream, size: Long? = null, onCopied: (Int) -> Unit = {}): Long {
    requireSpace(context, size ?: 0)
    val buffer = ByteArray(CHUNK_SIZE)
    var position = 0L
    while (size == null || position < size) {
      currentCoroutineContext().ensureActive()
      if (size == null) requireSpace(context, 0)
      val read = input.read(buffer, 0, if (size == null) buffer.size else minOf(buffer.size.toLong(), size - position).toInt())
      if (read == -1) {
        check(size == null) { "the file changed during the copy" }
        break
      }
      output.write(buffer, 0, read)
      position += read
      onCopied(read)
    }
    return position
  }

  /** An error of the file system can name a path, which is not for the plugin. */
  suspend fun <T> withoutPaths(work: suspend () -> T): T = try {
    work()
  } catch (e: IOException) {
    Log.w(TAG, "Failed to copy a file: ${e.javaClass.simpleName}")
    throw IllegalStateException("the file could not be copied")
  } catch (e: SecurityException) {
    Log.w(TAG, "Not allowed to copy a file")
    throw IllegalStateException("the file could not be copied")
  }
}
