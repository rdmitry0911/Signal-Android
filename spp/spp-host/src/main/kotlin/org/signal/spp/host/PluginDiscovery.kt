package org.signal.spp.host

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.serialization.json.Json
import org.signal.spp.protocol.PluginManifest

/**
 * Discovers installed plugin APKs by querying PackageManager
 * for services with the org.signal.spp.CONNECT intent action.
 */
class PluginDiscovery(private val context: Context) {

  companion object {
    const val ACTION_CONNECT = "org.signal.spp.CONNECT"
    const val META_MANIFEST = "org.signal.spp.manifest"
    private const val TAG = "PluginDiscovery"
  }

  data class DiscoveredPlugin(
    val packageName: String,
    val serviceName: String,
    val manifest: PluginManifest
  )

  fun discoverPlugins(): List<DiscoveredPlugin> {
    val intent = Intent(ACTION_CONNECT)
    val resolveInfos = context.packageManager.queryIntentServices(
      intent,
      PackageManager.GET_META_DATA
    )

    return resolveInfos.mapNotNull { info ->
      try {
        val metaData = info.serviceInfo.metaData ?: return@mapNotNull null
        val manifestResId = metaData.getInt(META_MANIFEST, 0)
        if (manifestResId == 0) return@mapNotNull null

        val pluginContext = context.createPackageContext(
          info.serviceInfo.packageName,
          Context.CONTEXT_RESTRICTED
        )
        val manifestJson = pluginContext.resources.openRawResource(manifestResId)
          .bufferedReader()
          .readText()

        val manifest = Json.decodeFromString<PluginManifest>(manifestJson)

        DiscoveredPlugin(
          packageName = info.serviceInfo.packageName,
          serviceName = info.serviceInfo.name,
          manifest = manifest
        ).also {
          Log.i(TAG, "Discovered plugin: ${manifest.plugin.id} (${manifest.plugin.name}) in ${info.serviceInfo.packageName}")
        }
      } catch (e: Exception) {
        Log.w(TAG, "Failed to read plugin manifest from ${info.serviceInfo.packageName}", e)
        null
      }
    }
  }
}
