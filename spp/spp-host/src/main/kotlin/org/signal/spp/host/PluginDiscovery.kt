package org.signal.spp.host

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import kotlinx.serialization.json.Json
import org.signal.spp.protocol.PluginManifest
import java.security.MessageDigest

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
    val manifest: PluginManifest,
    /** SHA-256 of the certificate that signed the package, in hex. Several signers are joined with a comma. */
    val certificate: String
  )

  fun discoverPlugins(): List<DiscoveredPlugin> = query(Intent(ACTION_CONNECT)).also { plugins ->
    for (plugin in plugins) {
      Log.i(TAG, "Discovered plugin: ${plugin.manifest.plugin.id} (${plugin.manifest.plugin.name}) in ${plugin.packageName}")
    }
  }

  /** What is installed now under the names of [plugin]. It can have changed since it was discovered. */
  fun refresh(plugin: DiscoveredPlugin): DiscoveredPlugin? =
    query(Intent(ACTION_CONNECT).setPackage(plugin.packageName)).firstOrNull { it.serviceName == plugin.serviceName }

  private fun query(intent: Intent): List<DiscoveredPlugin> =
    context.packageManager.queryIntentServices(intent, PackageManager.GET_META_DATA).mapNotNull { read(it.serviceInfo) }

  private fun read(service: ServiceInfo): DiscoveredPlugin? = try {
    val manifestResId = service.metaData?.getInt(META_MANIFEST, 0) ?: 0
    if (manifestResId == 0) {
      null
    } else {
      val manifestJson = context.createPackageContext(service.packageName, Context.CONTEXT_RESTRICTED)
        .resources.openRawResource(manifestResId)
        .bufferedReader()
        .use { it.readText() }

      DiscoveredPlugin(
        packageName = service.packageName,
        serviceName = service.name,
        manifest = Json.decodeFromString<PluginManifest>(manifestJson),
        certificate = certificateOf(service.packageName)
      )
    }
  } catch (e: Exception) {
    Log.w(TAG, "Failed to read plugin manifest from ${service.packageName}", e)
    null
  }

  /** As in [DiscoveredPlugin.certificate]. Throws if there is no such package. */
  @Suppress("DEPRECATION")
  fun certificateOf(packageName: String): String {
    val signers = if (Build.VERSION.SDK_INT >= 28) {
      context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
    } else {
      context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
    }
    check(!signers.isNullOrEmpty()) { "no signing certificate" }
    return signers
      .map { signer -> MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).joinToString("") { "%02x".format(it) } }
      .sorted()
      .joinToString(",")
  }
}
