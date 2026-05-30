package org.thoughtcrime.securesms.rinq.localfixture

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.signal.spp.protocol.UiAction
import org.signal.spp.protocol.uiActionToOnUiActionParams
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.spp.PluginSystem
import java.io.File

class Mp004IpcFallbackTriggerReceiver : BroadcastReceiver() {

  companion object {
    private const val TAG = "Mp004IpcFallbackTrigger"

    const val ACTION_PREFIX = "org.thoughtcrime.securesms.rinq.localfixture"
    const val ACTION_UNKNOWN_ROUTE_KEY = "$ACTION_PREFIX.MP004_IPC_FALLBACK_UNKNOWN_ROUTE_KEY"
    const val ACTION_EMPTY_DESCRIPTOR = "$ACTION_PREFIX.MP004_IPC_FALLBACK_EMPTY_DESCRIPTOR"
    const val ACTION_UNSUPPORTED_DESCRIPTOR_TYPE = "$ACTION_PREFIX.MP004_IPC_FALLBACK_UNSUPPORTED_DESCRIPTOR_TYPE"

    private const val PLUGIN_PACKAGE = "org.signal.spp.multiprofile"
    private const val PLUGIN_DEBUG_RECEIVER = "org.signal.spp.multiprofile.debug.DebugSeedReceiver"
  }

  override fun onReceive(context: Context, intent: Intent) {
    require(BuildConfig.FLAVOR_environment == "localfixture") {
      "Mp004IpcFallbackTriggerReceiver invoked outside localfixture build"
    }

    val appContext = context.applicationContext
    when (intent.action) {
      ACTION_UNKNOWN_ROUTE_KEY -> handleUnknownRouteKey(appContext)
      ACTION_EMPTY_DESCRIPTOR -> handleDescriptorVariant(appContext, "empty")
      ACTION_UNSUPPORTED_DESCRIPTOR_TYPE -> handleDescriptorVariant(appContext, "unsupported")
      else -> Log.w(TAG, "unknown action ${intent.action}")
    }
  }

  private fun handleUnknownRouteKey(context: Context) {
    val params = uiActionToOnUiActionParams(
      "mp004.unknown_route_key",
      UiAction.PluginCall(
        method = "__localfixture_unknown_route_key__"
      )
    )
    PluginSystem.notifyPluginUIAction(context, params)
    recordTrigger(context, "unknown_route_key", "plugin/onUIAction", "method=__localfixture_unknown_route_key__")
    Log.i(TAG, "MP004_IPC_FALLBACK_UNKNOWN_ROUTE_KEY dispatched")
  }

  private fun handleDescriptorVariant(context: Context, variant: String) {
    val seedIntent = Intent().apply {
      component = ComponentName(PLUGIN_PACKAGE, PLUGIN_DEBUG_RECEIVER)
      action = "org.signal.spp.multiprofile.debug.seed_ipc_fallback_variant"
      putExtra("slot", "navigation.tab")
      putExtra("variant", variant)
      addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
    }
    context.sendBroadcast(seedIntent)
    recordTrigger(context, if (variant == "empty") "empty_descriptor" else "unsupported_descriptor_type", seedIntent.action.orEmpty(), "slot=navigation.tab,variant=$variant")
    Log.i(TAG, "MP004_IPC_FALLBACK_${variant.uppercase()}_DESCRIPTOR_TYPE seeded")
  }

  private fun recordTrigger(context: Context, branch: String, action: String, detail: String) {
    val externalRoot = context.getExternalFilesDir(null) ?: context.noBackupFilesDir
    val branchDir = File(File(externalRoot, "rinq-localfixture/mp004-ipc-fallback"), "branch_$branch")
    branchDir.mkdirs()
    val payload = buildJsonObject {
      put("branch", branch)
      put("action", action)
      put("detail", detail)
      put("package", context.packageName)
      put("timestamp_ms", System.currentTimeMillis())
    }
    File(branchDir, "trigger.json").writeText(payload.toString(), Charsets.UTF_8)
  }
}
