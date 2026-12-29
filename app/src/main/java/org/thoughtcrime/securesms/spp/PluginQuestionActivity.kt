/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.BaseActivity
import org.thoughtcrime.securesms.R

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
        SignalTheme {
          Dialogs.RadioListDialog(
            title = stringResource(R.string.PluginBackup__choose_account),
            labels = question.accounts.values.toTypedArray(),
            values = question.accounts.keys.toTypedArray(),
            selectedIndex = -1,
            onSelected = { question.answer.complete(question.accounts.keys.elementAt(it)) },
            onDismissRequest = { question.answer.complete(null) }
          )
        }
      }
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
