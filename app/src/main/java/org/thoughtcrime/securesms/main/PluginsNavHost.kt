package org.thoughtcrime.securesms.main

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import org.thoughtcrime.securesms.spp.PluginSystem

fun NavGraphBuilder.pluginsNavGraphBuilder() {
  composable<MainNavigationDetailLocation.Empty> {
    EmptyDetailScreen()
  }

  // ANDROID_UI_E2E_001 substrate slice A4a-bis — host-rendered
  // plugin UI destination. When the user taps a tile in the
  // Plugins tab, the PluginsNavHostController routes to this
  // composable, which fetches the plugin's navigation.tab
  // descriptor via PluginConnectionManager.sendToPlugin and
  // renders it through the generic PluginUiRenderer. Donor
  // substrate only — plugin policy stays in the plugin.
  composable<MainNavigationDetailLocation.Plugins.PluginUi> { backStackEntry ->
    val args = backStackEntry.toRoute<MainNavigationDetailLocation.Plugins.PluginUi>()
    org.signal.spp.ui.PluginDetailScreen(
      pluginId = args.pluginId,
      pluginName = args.pluginName,
      connectionManager = PluginSystem.connectionManager,
      registry = PluginSystem.registry,
      slot = args.slot
    )
  }
}
