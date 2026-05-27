package org.thoughtcrime.securesms.main

import android.content.Intent
import android.net.Uri
import android.content.Context

/**
 * Generic plugin UI navigation glue for plugin detail routes that need a
 * specific slot. Keeps the host-side intent extras and route construction in
 * one place so test harnesses can open either `navigation.tab` or
 * `settings.page` without plugin-specific host policy.
 */
object SettingsPageNavigationGlue {

  const val EXTRA_PLUGIN_ID = "org.thoughtcrime.securesms.extra.PLUGIN_UI_ID"
  const val EXTRA_PLUGIN_NAME = "org.thoughtcrime.securesms.extra.PLUGIN_UI_NAME"
  const val EXTRA_PLUGIN_SLOT = "org.thoughtcrime.securesms.extra.PLUGIN_UI_SLOT"
  private const val DATA_SCHEME = "org.thoughtcrime.securesms.pluginui"
  private const val DATA_HOST = "open"
  private const val QUERY_PLUGIN_ID = "plugin_id"
  private const val QUERY_PLUGIN_NAME = "plugin_name"
  private const val QUERY_PLUGIN_SLOT = "slot"
  private const val PREFS_PENDING_LAUNCH = "mp009_pending_plugin_ui"
  private const val KEY_PENDING_PLUGIN_ID = "plugin_id"
  private const val KEY_PENDING_PLUGIN_NAME = "plugin_name"
  private const val KEY_PENDING_PLUGIN_SLOT = "slot"

  fun Intent.putPluginUiDestination(
    pluginId: String,
    pluginName: String,
    slot: String = "navigation.tab"
  ): Intent {
    putExtra(EXTRA_PLUGIN_ID, pluginId)
    putExtra(EXTRA_PLUGIN_NAME, pluginName)
    putExtra(EXTRA_PLUGIN_SLOT, slot)
    data = Uri.Builder()
      .scheme(DATA_SCHEME)
      .authority(DATA_HOST)
      .appendQueryParameter(QUERY_PLUGIN_ID, pluginId)
      .appendQueryParameter(QUERY_PLUGIN_NAME, pluginName)
      .appendQueryParameter(QUERY_PLUGIN_SLOT, slot)
      .build()
    return this
  }

  fun extractPluginUiDestination(intent: Intent): MainNavigationDetailLocation.Plugins.PluginUi? {
    val data = intent.data
    val pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID)?.takeIf { it.isNotEmpty() }
      ?: data?.getQueryParameter(QUERY_PLUGIN_ID)?.takeIf { it.isNotEmpty() }
      ?: return null
    val pluginName = intent.getStringExtra(EXTRA_PLUGIN_NAME)?.takeIf { it.isNotEmpty() }
      ?: data?.getQueryParameter(QUERY_PLUGIN_NAME)?.takeIf { it.isNotEmpty() }
      ?: pluginId
    val slot = intent.getStringExtra(EXTRA_PLUGIN_SLOT)?.takeIf { it.isNotEmpty() }
      ?: data?.getQueryParameter(QUERY_PLUGIN_SLOT)?.takeIf { it.isNotEmpty() }
      ?: "navigation.tab"
    return MainNavigationDetailLocation.Plugins.PluginUi(
      pluginId = pluginId,
      pluginName = pluginName,
      slot = slot
    )
  }

  fun queuePendingPluginUiDestination(
    context: Context,
    pluginId: String,
    pluginName: String,
    slot: String
  ) {
    context.getSharedPreferences(PREFS_PENDING_LAUNCH, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_PENDING_PLUGIN_ID, pluginId)
      .putString(KEY_PENDING_PLUGIN_NAME, pluginName)
      .putString(KEY_PENDING_PLUGIN_SLOT, slot)
      .apply()
  }

  fun consumePendingPluginUiDestination(context: Context): MainNavigationDetailLocation.Plugins.PluginUi? {
    val prefs = context.getSharedPreferences(PREFS_PENDING_LAUNCH, Context.MODE_PRIVATE)
    val pluginId = prefs.getString(KEY_PENDING_PLUGIN_ID, null)?.takeIf { it.isNotEmpty() } ?: return null
    val pluginName = prefs.getString(KEY_PENDING_PLUGIN_NAME, null)?.takeIf { it.isNotEmpty() } ?: pluginId
    val slot = prefs.getString(KEY_PENDING_PLUGIN_SLOT, null)?.takeIf { it.isNotEmpty() } ?: "navigation.tab"
    prefs.edit()
      .remove(KEY_PENDING_PLUGIN_ID)
      .remove(KEY_PENDING_PLUGIN_NAME)
      .remove(KEY_PENDING_PLUGIN_SLOT)
      .apply()
    return MainNavigationDetailLocation.Plugins.PluginUi(
      pluginId = pluginId,
      pluginName = pluginName,
      slot = slot
    )
  }
}
