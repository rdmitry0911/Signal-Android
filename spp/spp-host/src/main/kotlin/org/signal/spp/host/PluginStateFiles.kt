package org.signal.spp.host

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Files in the state directory of a plugin. Apps cannot see each other's directories, so the plugin has a
 * content provider with the authority `<its package>.spp.files`, which opens the file that the parameter
 * `path` names: `r` for a file that exists, `w` for a new one. The path is relative to the state
 * directory, or absolute as the plugin gave it.
 *
 * The provider is part of the plugin and not trusted: it can answer anything at any time.
 *
 * @param requirePackage returns the package of the plugin if the user still allows it, and throws
 * otherwise. Called before every single file.
 */
class PluginStateFiles(private val context: Context, private val requirePackage: () -> String) {

  class Source(private val descriptor: ParcelFileDescriptor, val size: Long) : AutoCloseable {
    fun stream(): InputStream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)

    override fun close() = descriptor.close()
  }

  @Throws(IOException::class)
  fun read(path: String): Source {
    val descriptor = open(path, "r")
    val size = descriptor.statSize
    if (size < 0) {
      descriptor.close()
      throw FileNotFoundException("Not a regular file")
    }
    return Source(descriptor, size)
  }

  @Throws(IOException::class)
  fun create(path: String): OutputStream {
    val descriptor = open(path, "w")
    if (descriptor.statSize != 0L) {
      descriptor.close()
      throw FileNotFoundException("Not a new regular file")
    }
    return ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
  }

  private fun open(path: String, mode: String): ParcelFileDescriptor {
    val packageName = requirePackage()
    val authority = "$packageName.spp.files"
    // Any app can declare any authority that is still free.
    if (context.packageManager.resolveContentProvider(authority, 0)?.packageName != packageName) {
      throw FileNotFoundException("The plugin has no files for the host")
    }
    val uri = Uri.Builder().scheme("content").authority(authority).appendQueryParameter("path", path).build()
    return try {
      context.contentResolver.openFileDescriptor(uri, mode)
    } catch (e: RuntimeException) {
      throw IOException("The plugin did not open its file", e)
    } ?: throw FileNotFoundException("The plugin did not open its file")
  }
}
