/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.registration.ui.restore.local

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.Previews
import org.signal.core.ui.compose.horizontalGutters
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.BaseActivity
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import kotlin.math.max

/**
 * Imports the messages of the backup that a plugin brought for the account that was just linked. Media is handled by
 * background tasks.
 */
class RestoreLocalBackupActivity : BaseActivity() {
  companion object {
    fun getIntent(context: Context): Intent {
      return Intent(context, RestoreLocalBackupActivity::class.java)
    }
  }

  private val viewModel: RestoreLocalBackupActivityViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    setContent {
      val state by viewModel.state.collectAsStateWithLifecycle()

      LaunchedEffect(state.restorePhase) {
        if (state.restorePhase == RestorePhase.COMPLETE) {
          openMain()
        }
      }

      SignalTheme {
        RestoreLocalBackupScreen(
          state = state,
          onNotImportedConfirm = ::openMain
        )
      }
    }
  }

  private fun openMain() {
    startActivity(MainActivity.clearTop(this))
    finishAffinity()
  }
}

@Composable
private fun RestoreLocalBackupScreen(
  state: RestoreLocalBackupScreenState,
  onNotImportedConfirm: () -> Unit
) {
  val density = LocalDensity.current
  var headerHeightPx by remember { mutableIntStateOf(0) }
  var contentHeightPx by remember { mutableIntStateOf(0) }

  Surface {
    BoxWithConstraints(
      modifier = Modifier
        .fillMaxSize()
        .horizontalGutters()
    ) {
      val totalHeightPx = with(density) { maxHeight.roundToPx() }
      val screenCenterTop = with(density) { max((totalHeightPx - contentHeightPx) / 2, headerHeightPx).toDp() }

      Column(
        modifier = Modifier
          .fillMaxWidth()
          .onSizeChanged { headerHeightPx = it.height }
      ) {
        Spacer(modifier = Modifier.height(40.dp))

        Text(
          text = stringResource(R.string.PluginBackup__restoring_backup),
          style = MaterialTheme.typography.headlineMedium,
          modifier = Modifier.fillMaxWidth()
        )

        Text(
          text = stringResource(R.string.PluginBackup__restoring_takes_a_while),
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(top = 16.dp)
        )
      }

      Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = screenCenterTop)
          .onSizeChanged { contentHeightPx = it.height }
      ) {
        if (state.progress > 0f) {
          CircularProgressIndicator(
            progress = { state.progress },
            modifier = Modifier.size(60.dp),
            strokeWidth = 5.dp,
            trackColor = MaterialTheme.colorScheme.primaryContainer,
            gapSize = 0.dp
          )
        } else {
          CircularProgressIndicator(
            modifier = Modifier.size(60.dp),
            strokeWidth = 5.dp,
            trackColor = MaterialTheme.colorScheme.primaryContainer,
            gapSize = 0.dp
          )
        }

        val statusText = when (state.restorePhase) {
          RestorePhase.RESTORING -> stringResource(R.string.PluginBackup__restoring_messages)
          RestorePhase.FINALIZING -> stringResource(R.string.PluginBackup__finalizing)
          RestorePhase.COMPLETE -> stringResource(R.string.PluginBackup__restore_complete)
          RestorePhase.NOT_IMPORTED -> stringResource(R.string.PluginBackup__not_imported_title)
        }

        Text(
          text = statusText,
          textAlign = TextAlign.Center,
          style = MaterialTheme.typography.bodyLarge,
          modifier = Modifier.padding(top = 16.dp)
        )

        if (state.restorePhase == RestorePhase.RESTORING && state.totalBytes.inWholeBytes > 0) {
          val progressPercent = (state.progress * 100).toInt()
          Text(
            text = stringResource(R.string.PluginBackup__s_of_s_d_percent, state.bytesRead.toUnitString(), state.totalBytes.toUnitString(), progressPercent),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp)
          )
        }
      }
    }

    if (state.restorePhase == RestorePhase.NOT_IMPORTED) {
      Dialogs.SimpleMessageDialog(
        title = stringResource(R.string.PluginBackup__not_imported_title),
        message = stringResource(R.string.PluginBackup__not_imported_body),
        dismiss = stringResource(android.R.string.ok),
        onDismiss = onNotImportedConfirm
      )
    }
  }
}

@DayNightPreviews
@Composable
private fun RestoreLocalBackupScreenPreview() {
  Previews.Preview {
    RestoreLocalBackupScreen(
      state = RestoreLocalBackupScreenState(),
      onNotImportedConfirm = {}
    )
  }
}
