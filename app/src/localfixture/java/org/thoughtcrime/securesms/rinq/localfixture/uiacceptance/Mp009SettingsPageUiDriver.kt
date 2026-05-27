package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance

import android.content.Intent
import android.net.Uri
import org.thoughtcrime.securesms.main.SettingsPageNavigationGlue
import org.thoughtcrime.securesms.rinq.localfixture.LocalfixtureSeedReceiver

/**
 * Thin localfixture helper for the MP-009 settings-page acceptance branches.
 *
 * The shell verifier drives the real UI boundary directly. This helper keeps
 * the additive MP-009 intent vocabulary in one place so future
 * instrumentation tests can reuse the same localfixture actions and host
 * navigation extras.
 */
object Mp009SettingsPageUiDriver {

  fun openSettingsPage(pluginId: String, pluginName: String = "Multi-Profile Manager"): Intent {
    return Intent().apply {
      putExtra(SettingsPageNavigationGlue.EXTRA_PLUGIN_ID, pluginId)
      putExtra(SettingsPageNavigationGlue.EXTRA_PLUGIN_NAME, pluginName)
      putExtra(SettingsPageNavigationGlue.EXTRA_PLUGIN_SLOT, "settings.page")
      data = Uri.Builder()
        .scheme("org.thoughtcrime.securesms.pluginui")
        .authority("open")
        .appendQueryParameter("plugin_id", pluginId)
        .appendQueryParameter("plugin_name", pluginName)
        .appendQueryParameter("slot", "settings.page")
        .build()
    }
  }

  fun seedLoading(delayMs: Long = 400L): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP009_LOADING_DELAY).apply {
      putExtra("delay_ms", delayMs)
    }

  fun seedError(message: String? = null): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP009_RENDER_ERROR).apply {
      if (!message.isNullOrEmpty()) putExtra("message", message)
    }

  fun seedEmpty(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP009_EMPTY_STATE)

  fun seedFocusSettingsTitle(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP009_FOCUS_SETTINGS_TITLE)

  fun reset(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP009_RESET)
}
