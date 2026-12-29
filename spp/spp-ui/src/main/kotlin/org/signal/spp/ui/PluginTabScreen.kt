package org.signal.spp.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.spp.host.PluginApprovals
import org.signal.spp.host.PluginDiscovery

/**
 * Plugin tab screen — discovers installed plugin APKs and shows them.
 */
private const val PLUGIN_CATALOG_URL = "https://abxdev.com/downloads#rinq-plugins"

@Composable
fun PluginTabScreen(
  approvals: PluginApprovals,
  onAllow: suspend (plugin: PluginDiscovery.DiscoveredPlugin, switchedOff: Set<String>) -> Unit,
  onRefuse: suspend (plugin: PluginDiscovery.DiscoveredPlugin) -> Unit,
  modifier: Modifier = Modifier,
  /**
   * ANDROID_UI_E2E_001 substrate slice A4a-bis — invoked when the
   * user taps a plugin tile. Routes to a host-rendered plugin UI
   * destination (see Signal-Android `PluginsNavHost` +
   * `MainNavigationDetailLocation.Plugins.PluginUi`). Donor code
   * is generic — it does not encode multi-profile policy. Default
   * is a no-op so existing call sites that don't yet wire
   * navigation continue to compile.
   */
  onPluginClick: (pluginId: String, slot: String) -> Unit = { _, _ -> }
) {
  val context = LocalContext.current
  var plugins by remember { mutableStateOf<List<PluginDiscovery.DiscoveredPlugin>>(emptyList()) }

  var asked by remember { mutableStateOf<PluginDiscovery.DiscoveredPlugin?>(null) }
  val decisions by approvals.decisions.collectAsState()
  val scope = rememberCoroutineScope()

  // Again after returning from the installer.
  LifecycleResumeEffect(Unit) {
    scope.launch { plugins = withContext(Dispatchers.IO) { PluginDiscovery(context).discoverPlugins() } }
    onPauseOrDispose { }
  }

  asked?.let { plugin ->
    PluginConsentScreen(
      plugin = plugin,
      approvals = approvals,
      onAllow = { switchedOff ->
        scope.launch {
          onAllow(plugin, switchedOff)
          asked = null
        }
      },
      onRefuse = {
        scope.launch {
          onRefuse(plugin)
          asked = null
        }
      },
      onDismiss = { asked = null },
      modifier = modifier
    )
    return
  }

  Column(
    modifier = modifier
      .fillMaxSize()
      .padding(16.dp)
  ) {
    Text(
      text = "Plugins",
      style = MaterialTheme.typography.headlineMedium,
      fontWeight = FontWeight.Bold,
      modifier = Modifier.padding(bottom = 16.dp)
    )

    if (plugins.isEmpty()) {
      Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        Text(
          text = "No plugins installed",
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = "Install a plugin APK to extend Rinq",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(
          onClick = {
            val intent = Intent(Intent.ACTION_VIEW).apply {
              setDataAndType(Uri.parse("market://search?q=rinq+plugin"), "")
            }
            if (intent.resolveActivity(context.packageManager) != null) {
              context.startActivity(intent)
            } else {
              context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PLUGIN_CATALOG_URL)))
            }
          }
        ) {
          Text("Get Plugins")
        }
      }
    } else {
      LazyColumn(
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        items(plugins) { plugin ->
          PluginCard(
            plugin = plugin,
            status = remember(plugin, decisions) { approvals.status(plugin) },
            isUsable = remember(plugin, decisions) { approvals.evaluate(plugin).let { it.approved && it.deniedRequired.isEmpty() } },
            onPluginClick = onPluginClick,
            onPermissionsClick = { asked = plugin }
          )
        }
      }
    }
  }
}

@Composable
private fun PluginCard(
  plugin: PluginDiscovery.DiscoveredPlugin,
  status: PluginApprovals.Status,
  isUsable: Boolean,
  onPluginClick: (pluginId: String, slot: String) -> Unit,
  onPermissionsClick: () -> Unit
) {
  // ANDROID_UI_E2E_001 substrate slice A4a-bis — make the tile
  // tap-navigable so the eventual A4a UI navigator can drive
  // user-visible flows. Modifier.clickable fires the host-side
  // navigation; Modifier.semantics{contentDescription} surfaces a
  // stable accessible name AccessibilityNodeInfo exposes as
  // clickable=true (UiAutomator-discoverable) for verifier
  // selectors. Generic donor substrate — no plugin-specific
  // policy here.
  val pluginId = plugin.manifest.plugin.id
  val pluginName = plugin.manifest.plugin.name
  val slots = plugin.manifest.provides.values.mapNotNull { it.slot }
  val mainSlot = if ("navigation.tab" !in slots && "settings.page" in slots) "settings.page" else "navigation.tab"
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .semantics { contentDescription = "Open $pluginName" }
      .clickable { if (isUsable) onPluginClick(pluginId, mainSlot) else onPermissionsClick() },
    shape = RoundedCornerShape(12.dp),
    colors = CardDefaults.cardColors(
      containerColor = MaterialTheme.colorScheme.surfaceVariant
    )
  ) {
    Column(modifier = Modifier.padding(16.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = plugin.manifest.plugin.name,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
          )
          Text(
            text = "v${plugin.manifest.plugin.version}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
        Badge(
          containerColor = MaterialTheme.colorScheme.primary
        ) {
          Text(
            text = when (status) {
              PluginApprovals.Status.New -> "Needs your approval"
              PluginApprovals.Status.MoreCapabilities -> "Asks for more"
              PluginApprovals.Status.Allowed -> "Active"
              PluginApprovals.Status.Refused -> "Not allowed"
            },
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
          )
        }
      }

      plugin.manifest.plugin.description?.let { desc ->
        Spacer(modifier = Modifier.height(8.dp))
        Text(
          text = desc,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
      }

      if (plugin.manifest.provides.isNotEmpty()) {
        Spacer(modifier = Modifier.height(8.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          plugin.manifest.provides.values.forEach { provide ->
            provide.slot?.let { slot ->
              Badge(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
              ) {
                Text(
                  text = slot,
                  modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                  style = MaterialTheme.typography.labelSmall
                )
              }
            }
          }
        }
      }

      Row {
        if (isUsable && mainSlot != "settings.page" && "settings.page" in slots) {
          TextButton(onClick = { onPluginClick(pluginId, "settings.page") }) {
            Text("Settings")
          }
        }
        TextButton(onClick = onPermissionsClick) {
          Text(if (status == PluginApprovals.Status.New) "Review" else "Permissions")
        }
      }
    }
  }
}
