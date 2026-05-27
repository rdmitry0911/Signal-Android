package org.thoughtcrime.securesms.rinq.localfixture

import android.app.Activity
import android.os.Bundle
import org.thoughtcrime.securesms.main.SettingsPageNavigationGlue

/**
 * Localfixture-only exported bridge for MP-009 UI acceptance.
 *
 * Shell-driven verification can start this activity with the plugin UI
 * extras and it forwards the intent into the real MainActivity route that
 * consumes `SettingsPageNavigationGlue` extras.
 */
class SettingsPageEntryActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    SettingsPageNavigationGlue.extractPluginUiDestination(intent)?.let { destination ->
      SettingsPageNavigationGlue.queuePendingPluginUiDestination(
        context = this,
        pluginId = destination.pluginId,
        pluginName = destination.pluginName,
        slot = destination.slot
      )
    }

    overridePendingTransition(0, 0)
    finish()
  }
}
