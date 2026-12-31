package org.thoughtcrime.securesms.main

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import org.signal.core.ui.compose.split.detailEntry
import org.signal.core.ui.navigation.TransitionSpecs
import org.signal.spp.ui.PluginDetailScreen
import org.signal.spp.ui.PluginTabScreen
import org.thoughtcrime.securesms.MainNavigator
import org.thoughtcrime.securesms.spp.PluginSystem

/**
 * The plugins tab's list pane: the plugins found on this device, and what each of them is allowed to do.
 */
@Composable
fun PluginsListPane(modifier: Modifier = Modifier) {
  val activity = LocalActivity.current as FragmentActivity
  val mainNavigationViewModel: MainNavigationViewModel = viewModel(viewModelStoreOwner = activity) { error("Should already be created.") }

  InformNavigatorWeAreReady()

  PluginTabScreen(
    approvals = PluginSystem.approvals,
    onAllow = { plugin, switchedOff -> PluginSystem.allow(activity.applicationContext, plugin, switchedOff) },
    onRefuse = { plugin -> PluginSystem.refuse(plugin) },
    modifier = modifier,
    onPluginClick = { pluginId, slot ->
      val pluginName = PluginSystem
        .discoveredPlugins
        .firstOrNull { it.manifest.plugin.id == pluginId }
        ?.manifest?.plugin?.name
        ?: pluginId

      mainNavigationViewModel.onEvent(
        MainNavigationEvents.GoToDetail(
          MainDetailRoute.Plugins.PluginUi(
            pluginId = pluginId,
            pluginName = pluginName,
            slot = slot
          )
        )
      )
    }
  )
}

/**
 * The screen of one plugin. The plugin only describes it; the host draws it and sends the actions back.
 */
fun EntryProviderScope<NavKey>.registerPluginsTabDetailRoutes() {
  detailEntry<MainDetailRoute.Plugins.PluginUi>(
    metadata = TransitionSpecs.None.metadata
  ) { route ->
    InformNavigatorWeAreReady()

    PluginDetailScreen(
      pluginId = route.pluginId,
      pluginName = route.pluginName,
      connectionManager = PluginSystem.connectionManager,
      registry = PluginSystem.registry,
      slot = route.slot
    )
  }
}

@Composable
private fun InformNavigatorWeAreReady() {
  val activity = LocalActivity.current
  LaunchedEffect(Unit) {
    (activity as? MainNavigator.NavigatorProvider)?.onFirstRender()
  }
}
