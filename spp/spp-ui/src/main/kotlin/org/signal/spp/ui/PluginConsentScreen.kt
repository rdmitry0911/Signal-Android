package org.signal.spp.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.signal.spp.host.PluginApprovals
import org.signal.spp.host.PluginDiscovery

/**
 * Asks the user whether a plugin may run and what it may do, and changes that later. The name and the
 * texts about the capabilities come from the plugin. The package and the certificate come from the
 * system, and only they identify it.
 *
 * @param onAllow gets the optional capabilities that are switched off
 * @param onDismiss decides nothing: the user is asked again the next time
 */
@Composable
fun PluginConsentScreen(
  plugin: PluginDiscovery.DiscoveredPlugin,
  approvals: PluginApprovals,
  onAllow: (switchedOff: Set<String>) -> Unit,
  onRefuse: () -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier
) {
  val name = plugin.manifest.plugin.name
  val status = remember(plugin) { approvals.status(plugin) }
  val replaced = remember(plugin) { approvals.replaces(plugin) }
  val shown = remember(plugin) {
    val undecided = approvals.undecided(plugin)
    plugin.manifest.requests.filterKeys { status != PluginApprovals.Status.MoreCapabilities || it in undecided }
  }
  val switchedOff = remember(plugin) {
    mutableStateMapOf<String, Boolean>().apply { approvals.decision(plugin)?.denied?.forEach { put(it, true) } }
  }
  val allow = { onAllow(switchedOff.filterValues { it }.keys.toSet()) }

  BackHandler(onBack = onDismiss)

  Column(
    modifier = modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    Text(
      text = if (status == PluginApprovals.Status.Allowed) name else "Allow $name to run?",
      style = MaterialTheme.typography.headlineSmall,
      fontWeight = FontWeight.Bold
    )

    if (replaced != null) {
      Text(
        text = if (replaced.packageName == plugin.packageName) {
          "The developer key of this plugin changed. It can be from someone else. The key was:\n${fingerprint(replaced.certificate)}"
        } else {
          "Another app is already allowed as this plugin: ${replaced.packageName}. If you allow this one, that one stops."
        },
        color = MaterialTheme.colorScheme.error
      )
    }

    Fact("Version", plugin.manifest.plugin.version)
    Fact("Package name", plugin.packageName)
    Fact("Developer key", fingerprint(plugin.certificate))
    HorizontalDivider()

    Text(
      text = if (status == PluginApprovals.Status.MoreCapabilities) "The new version of $name also asks for:" else "$name asks for:",
      style = MaterialTheme.typography.titleMedium
    )
    for ((method, request) in shown.entries.sortedByDescending { it.value.required }) {
      val description = request.description ?: method
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
          Text(text = description, style = MaterialTheme.typography.bodyLarge)
          request.reason?.let {
            Text(text = it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
        if (request.required) {
          Text(text = "Required", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
          Switch(
            checked = switchedOff[method] != true,
            onCheckedChange = { switchedOff[method] = !it },
            modifier = Modifier.semantics { contentDescription = "Allow: $description" }
          )
        }
      }
    }
    HorizontalDivider()

    Text(
      text = "$name is an app of its own. Android keeps it away from Signal's files. The permissions on this screen cover only " +
        "what it gets from Signal. What else it may do, for example use the network or read your contacts, is in its Android " +
        "app permissions. Allow it only if you trust the developer.",
      style = MaterialTheme.typography.bodyMedium
    )

    if (status == PluginApprovals.Status.Allowed) {
      Button(onClick = allow, modifier = Modifier.fillMaxWidth()) { Text("Save") }
      OutlinedButton(onClick = onRefuse, modifier = Modifier.fillMaxWidth()) { Text("Withdraw permission") }
    } else {
      Button(onClick = allow, modifier = Modifier.fillMaxWidth()) { Text("Allow") }
      OutlinedButton(onClick = onRefuse, modifier = Modifier.fillMaxWidth()) { Text("Don't allow") }
      TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Not now") }
    }
  }
}

/** In groups of four digits, to compare it by eye. */
private fun fingerprint(certificate: String): String =
  certificate.split(',').joinToString("\n") { it.chunked(4).joinToString(" ") }

@Composable
private fun Fact(label: String, value: String) {
  Column {
    Text(text = label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(text = value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
  }
}
