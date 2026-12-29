/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.signal.core.util.Hex
import org.signal.core.util.Util
import org.signal.core.util.logging.Log
import java.io.File
import java.io.IOException

/**
 * Files that the user gives to a plugin or takes from it. The user chooses in the file dialog of the
 * system and the host copies, so the plugin learns neither the place nor anything else in it.
 *
 *   signal/openFile { extensions? } -> { file, name, size } | { file: null }
 *     `file` is the name of the copy in `incoming` of the plugin's state directory, chosen by the host;
 *     `name` is what the user knows it by, only to be shown. The copy belongs to the plugin, also after
 *     an error. `{ done: file }` is answered with `{ file: null }`, as on other systems.
 *   signal/saveFile { name } -> { saved }
 *     Copies `outgoing/<name>` from the state directory of the plugin.
 *
 * @param takeClick true if the user has just clicked something in the plugin
 */
internal class PluginFiles(private val context: Context, private val takeClick: (pluginId: String) -> Boolean) {

  companion object {
    private val TAG = Log.tag(PluginFiles::class)
    private const val MAX_NAME_LENGTH = 200
    private const val MAX_EXTENSIONS = 20
    private val EXTENSION = Regex("[a-z0-9]{1,16}(\\.[a-z0-9]{1,16})?")
    private val COPY = Regex("[0-9a-f]{32}(\\.[a-z0-9.]{1,33})?")
    private val OUTGOING_NAME = Regex("[A-Za-z0-9_][A-Za-z0-9 ._-]*")
    private val CONTROL_CHARACTERS = Regex("[\\p{C}\\p{Zl}\\p{Zp}]+")

    /** Names the document that is being written. */
    private fun unfinishedFile(context: Context) = File(context.filesDir, "plugin_unfinished_document")

    /** Called at every start: removes a document that was not complete when the app was closed. */
    @JvmStatic
    fun cleanUp(context: Context) {
      val file = unfinishedFile(context)
      if (!file.exists()) return
      Log.w(TAG, "Deleting a document that was not finished")
      delete(context, Uri.parse(file.readText()))
      file.delete()
    }

    private fun delete(context: Context, document: Uri) {
      try {
        DocumentsContract.deleteDocument(context.contentResolver, document)
      } catch (e: Exception) {
        Log.w(TAG, "A document could not be deleted: ${e.javaClass.simpleName}")
      }
    }
  }

  suspend fun open(plugin: CallingPlugin, params: JsonObject): JsonElement {
    params["done"]?.let { done ->
      require(done is JsonPrimitive && done.isString && COPY.matches(done.content)) { "done: unknown file" }
      return buildJsonObject { put("file", JsonNull) }
    }
    val extensions = (params["extensions"] ?: JsonArray(emptyList())).let { list ->
      require(list is JsonArray && list.size <= MAX_EXTENSIONS) { "extensions: invalid" }
      list.map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
    }
    require(extensions.all { EXTENSION.matches(it) }) { "extensions: invalid" }

    // The system knows no extensions, only types, and has none for many of them. So all files are offered.
    val source = ask(plugin, PluginQuestion.ChooseFile()) ?: return buildJsonObject { put("file", JsonNull) }
    return PluginCopy.withoutPaths {
      val name = displayName(source)
      val extension = extensions.filter { name.lowercase().endsWith(".$it") }.maxByOrNull { it.length }
      val file = Hex.toStringCondensed(Util.getSecretBytes(16)) + (extension?.let { ".$it" } ?: "")
      val input = context.contentResolver.openInputStream(source) ?: throw IOException("No content")
      val size = input.use {
        plugin.files.create("incoming/$file").use { output -> PluginCopy.copy(context, input, output, sizeOf(source)) }
      }
      Log.i(TAG, "Copied $size bytes to ${plugin.id}")
      buildJsonObject {
        put("file", file)
        put("name", name.replace(CONTROL_CHARACTERS, " ").take(MAX_NAME_LENGTH))
        put("size", size)
      }
    }
  }

  suspend fun save(plugin: CallingPlugin, params: JsonObject): JsonElement {
    val name = (params["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    require(name.length <= MAX_NAME_LENGTH && OUTGOING_NAME.matches(name)) { "name: not a file name" }
    val path = "outgoing/$name"
    try {
      plugin.files.read(path).close()
    } catch (_: IOException) {
      throw IllegalArgumentException("name: no such file")
    }

    val target = ask(plugin, PluginQuestion.ChooseTarget(name)) ?: return buildJsonObject { put("saved", false) }
    PluginCopy.withoutPaths { write(plugin, path, target) }
    return buildJsonObject { put("saved", true) }
  }

  /** All or nothing, also if the app is closed in the middle: see [cleanUp]. */
  private suspend fun write(plugin: CallingPlugin, path: String, target: Uri) {
    val unfinished = unfinishedFile(context)
    val resolver = context.contentResolver
    var isComplete = false
    try {
      try {
        // Without it the document could not be deleted after a restart.
        resolver.takePersistableUriPermission(target, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
      } catch (e: SecurityException) {
        Log.w(TAG, "This place gives no lasting permission")
      }
      AccountContextManager.writeDurably(unfinished, target.toString().toByteArray())

      plugin.files.read(path).use { source ->
        val output = resolver.openFileDescriptor(target, "w") ?: throw IOException("No document")
        ParcelFileDescriptor.AutoCloseOutputStream(output).use {
          PluginCopy.copy(context, source.stream(), it, source.size)
          try {
            output.fileDescriptor.sync()
          } catch (_: IOException) {
            // It is not a file, but a pipe to another app.
          }
        }
        Log.i(TAG, "Copied ${source.size} bytes from ${plugin.id}")
      }
      isComplete = true
    } finally {
      if (!isComplete) delete(context, target)
      unfinished.delete()
      try {
        resolver.releasePersistableUriPermission(target, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
      } catch (_: SecurityException) {
        // There was none.
      }
    }
  }

  /** A plugin may open these dialogs only as the answer to a click, so that it cannot pester the user. */
  private suspend fun <T : Any> ask(plugin: CallingPlugin, question: PluginQuestion<T>): T? {
    check(takeClick(plugin.id)) { "Signal asks the user only after a click in the plugin" }
    return PluginQuestion.ask(context, question)
  }

  private fun displayName(uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
      ?.use { if (it.moveToFirst()) it.getString(0) else null }
      ?: "file"

  /** Null if it is not a file, but is made while it is read. */
  private fun sizeOf(uri: Uri): Long? =
    context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }?.takeIf { it >= 0 }
}
