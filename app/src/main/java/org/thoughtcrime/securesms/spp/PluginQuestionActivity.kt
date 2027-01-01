/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.Manifest
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.DateUtils
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.BaseActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.spp.PluginQuestion.AccountState

/** Shows the current [PluginQuestion]. Closing it is a refusal. */
class PluginQuestionActivity : BaseActivity() {

  companion object {
    private val TAG = Log.tag(PluginQuestionActivity::class)
  }

  /** Null if the app was closed since the question was asked. */
  private val question = PluginQuestion.current()

  private val chooseFile = registerForActivityResult(OpenDocument()) { uri ->
    (question as? PluginQuestion.ChooseFile)?.answer?.complete(uri)
  }

  private val chooseTarget = registerForActivityResult(CreateDocument("application/octet-stream")) { uri ->
    val isWanted = (question as? PluginQuestion.ChooseTarget)?.answer?.complete(uri) == true
    if (!isWanted && uri != null) deleteDocument(uri)
  }

  private val askForMicrophone = registerForActivityResult(RequestPermission()) { isGranted ->
    (question as? PluginQuestion.StartCall)?.answer?.complete(isGranted)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val question = question ?: return

    lifecycleScope.launch {
      question.answer.join()
      finish()
    }

    when (question) {
      is PluginQuestion.ChooseFile -> if (savedInstanceState == null) chooseFile.launch(arrayOf("*/*"))
      is PluginQuestion.ChooseTarget -> if (savedInstanceState == null) chooseTarget.launch(question.name)
      is PluginQuestion.ConfirmExport -> setContent {
        SignalTheme {
          Dialogs.SimpleAlertDialog(
            title = stringResource(R.string.PluginBackup__title),
            body = stringResource(R.string.PluginBackup__body, question.pluginName),
            confirm = stringResource(R.string.PluginBackup__confirm),
            dismiss = stringResource(android.R.string.cancel),
            onConfirm = { question.answer.complete(Unit) },
            onDeny = { question.answer.complete(null) },
            onDismissRequest = { question.answer.complete(null) }
          )
        }
      }

      is PluginQuestion.ChooseAccount -> setContent {
        SignalTheme { ChooseAccount(question) }
      }

      is PluginQuestion.StartCall -> setContent {
        SignalTheme {
          PluginCallDialog(
            question = question,
            onConfirm = { askForMicrophone.launch(Manifest.permission.RECORD_AUDIO) },
            onRefuse = { question.answer.complete(null) }
          )
        }
      }

      is PluginQuestion.UseAddress -> setContent {
        SignalTheme { PluginAddressDialog(question = question, onConfirm = { question.answer.complete(Unit) }, onRefuse = { question.answer.complete(null) }) }
      }
    }
  }

  @Composable
  private fun ChooseAccount(question: PluginQuestion.ChooseAccount) {
    var chosen by rememberSaveable { mutableIntStateOf(if (question.accounts.size == 1) 0 else -1) }
    val account = question.accounts.getOrNull(chosen)
    if (account == null) {
      Dialogs.RadioListDialog(
        title = stringResource(R.string.PluginBackup__choose_account),
        labels = question.accounts.map { if (it.state == AccountState.OPEN) stringResource(R.string.PluginBackup__open_account, it.number) else it.number }.toTypedArray(),
        values = question.accounts.map { it.id }.toTypedArray(),
        selectedIndex = -1,
        onSelected = { chosen = it },
        // Also called after a choice.
        onDismissRequest = { if (chosen < 0) question.answer.complete(null) }
      )
    } else {
      val backup = if (question.backupTime != null) {
        stringResource(R.string.PluginBackup__backup_from, DateUtils.formatDateTime(this, question.backupTime, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME))
      } else {
        stringResource(R.string.PluginBackup__a_backup)
      }
      val body = when (account.state) {
        AccountState.OPEN -> R.string.PluginBackup__add_now
        AccountState.CLOSED -> R.string.PluginBackup__add_later
        AccountState.NEW -> R.string.PluginBackup__add_to_new
      }
      Dialogs.SimpleAlertDialog(
        title = stringResource(R.string.PluginBackup__add_title, account.number),
        body = stringResource(body, question.pluginName, backup),
        confirm = stringResource(R.string.PluginBackup__add_confirm),
        dismiss = stringResource(android.R.string.cancel),
        onConfirm = { question.answer.complete(account.id) },
        onDeny = { question.answer.complete(null) },
        onDismissRequest = { question.answer.complete(null) }
      )
    }
  }

  override fun onPostResume() {
    super.onPostResume()
    // Not earlier: the answer of the system's file dialog arrives just before this.
    if (question == null) finish()
  }

  override fun onDestroy() {
    if (isFinishing) question?.answer?.complete(null)
    super.onDestroy()
  }

  /** The system has created it already, and nobody will write it. */
  private fun deleteDocument(uri: Uri) = SignalExecutors.BOUNDED.execute {
    try {
      DocumentsContract.deleteDocument(contentResolver, uri)
    } catch (e: Exception) {
      Log.w(TAG, "An empty document could not be deleted", e)
    }
  }
}
