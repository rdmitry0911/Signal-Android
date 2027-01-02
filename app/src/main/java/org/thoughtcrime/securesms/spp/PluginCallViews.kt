/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.spp.ui.PluginSlot
import org.signal.spp.ui.hasPluginSlot
import org.thoughtcrime.securesms.R

private val PANEL_MAX_WIDTH = 400.dp
private val TOP_BAR_HEIGHT = 72.dp

@Composable
private fun pluginCallWith(recipientId: RecipientId): PluginCall? {
  val call by PluginCalls.call.collectAsStateWithLifecycle()
  return call?.takeIf { it.recipientId == recipientId }
}

/** What a plugin says about the other side. Always apart from the name of the contact, and with the name of the plugin. */
@Composable
fun PluginCallInfo(recipientId: RecipientId) {
  val call = pluginCallWith(recipientId) ?: return
  val title = call.title ?: return
  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier
      .padding(top = 12.dp, start = 24.dp, end = 24.dp)
      .testTag("plugin_call_info")
  ) {
    Text(text = title, style = MaterialTheme.typography.headlineSmall, color = Color.White, textAlign = TextAlign.Center)
    Text(
      text = stringResource(R.string.PluginCall__from, call.pluginName, call.way.ifEmpty { title }),
      style = MaterialTheme.typography.titleMedium,
      color = Color.White,
      textAlign = TextAlign.Center,
      modifier = Modifier.padding(top = 4.dp)
    )
  }
}

/** The controls of a plugin during its call, between the name of the contact and the buttons of Signal. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PluginCallPanel(recipientId: RecipientId, bottomInset: Dp) {
  val call = pluginCallWith(recipientId) ?: return
  val hasControls = hasPluginSlot(PluginSystem.registry, call.pluginId, PluginCalls.CONTROLS_SLOT)
  if (!hasControls && call.details.isEmpty()) return
  var isOpen by rememberSaveable(call.callId) { mutableStateOf(true) }

  val statusBar = WindowInsets.statusBarsIgnoringVisibility.asPaddingValues().calculateTopPadding()
  val keyboard = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
  Box(
    contentAlignment = Alignment.BottomCenter,
    modifier = Modifier
      .fillMaxSize()
      .padding(top = statusBar + TOP_BAR_HEIGHT, bottom = maxOf(bottomInset, keyboard) + 8.dp, start = 16.dp, end = 16.dp)
  ) {
    Surface(
      color = SignalTheme.colors.colorSurface1,
      contentColor = MaterialTheme.colorScheme.onSurface,
      shape = RoundedCornerShape(24.dp),
      modifier = Modifier
        .widthIn(max = PANEL_MAX_WIDTH)
        .testTag("plugin_call_panel")
    ) {
      Column {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier
            .fillMaxWidth()
            .then(if (hasControls) Modifier.clickable { isOpen = !isOpen } else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
          Text(
            text = if (call.details.isEmpty()) call.pluginName else stringResource(R.string.PluginCall__from, call.pluginName, call.details),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f)
          )
          if (hasControls) {
            Text(
              text = stringResource(if (isOpen) R.string.PluginCall__hide else R.string.PluginCall__show),
              style = MaterialTheme.typography.labelLarge,
              color = MaterialTheme.colorScheme.primary,
              modifier = Modifier.padding(start = 12.dp)
            )
          }
        }
        // Also asks the plugin for its controls, so it is there while nothing is shown.
        PluginSlot(
          pluginId = call.pluginId,
          slot = PluginCalls.CONTROLS_SLOT,
          key = call.callId,
          isVisible = isOpen,
          connectionManager = PluginSystem.connectionManager,
          registry = PluginSystem.registry,
          modifier = Modifier.verticalScroll(rememberScrollState())
        )
      }
    }
  }
}

@Composable
internal fun PluginCallDialog(question: PluginQuestion.StartCall, onConfirm: () -> Unit, onRefuse: () -> Unit) {
  Dialogs.SimpleAlertDialog(
    title = stringResource(R.string.PluginCall__title, question.target),
    body = stringResource(R.string.PluginCall__body, question.pluginName, question.contact),
    confirm = stringResource(R.string.PluginCall__confirm),
    dismiss = stringResource(android.R.string.cancel),
    onConfirm = onConfirm,
    onDeny = onRefuse,
    onDismissRequest = onRefuse
  )
}

@Composable
internal fun PluginAddressDialog(question: PluginQuestion.UseAddress, onConfirm: () -> Unit, onRefuse: () -> Unit) {
  val scope = when (question.scope) {
    PluginQuestion.AddressScope.INTERNET -> null
    PluginQuestion.AddressScope.LOCAL_NETWORK -> stringResource(R.string.PluginNetwork__local)
    PluginQuestion.AddressScope.THIS_DEVICE -> stringResource(R.string.PluginNetwork__device)
  }
  val reason = question.reason?.let { stringResource(R.string.PluginNetwork__reason, it) }
  Dialogs.SimpleAlertDialog(
    title = stringResource(R.string.PluginNetwork__title, question.pluginName, question.address),
    body = listOfNotNull(stringResource(R.string.PluginNetwork__body), scope, reason, stringResource(R.string.PluginNetwork__limits)).joinToString("\n\n"),
    confirm = stringResource(R.string.PluginNetwork__confirm),
    dismiss = stringResource(android.R.string.cancel),
    onConfirm = onConfirm,
    onDeny = onRefuse,
    onDismissRequest = onRefuse
  )
}
