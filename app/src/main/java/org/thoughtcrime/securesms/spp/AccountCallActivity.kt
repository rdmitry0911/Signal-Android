/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.signal.core.util.eventbus.EventBus
import org.signal.core.ui.compose.Buttons
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.BaseActivity
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.webrtc.v2.CallIntent
import org.thoughtcrime.securesms.events.WebRtcViewModel
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Shows a call to an account that is not open, also over the lock screen. Only one account can be open in a
 * process, so answering restarts the app with that account, and this activity waits there until the call rings
 * in it and answers.
 */
class AccountCallActivity : BaseActivity() {

  companion object {
    private val TAG = Log.tag(AccountCallActivity::class)

    private const val ACTION_ANSWER = "answer"
    private const val ACTION_CONTINUE = "continue"
    private const val PROFILE_ID = "profile_id"
    private const val ANSWERED_AT = "answered_at"

    private val WAIT_TIME = 45.seconds

    fun show(context: Context, profileId: String): Intent = intent(context, profileId, null)

    fun answer(context: Context, profileId: String): Intent = intent(context, profileId, ACTION_ANSWER)

    private fun intent(context: Context, profileId: String, action: String?) =
      Intent(context, AccountCallActivity::class.java).setAction(action).putExtra(PROFILE_ID, profileId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  }

  private var isConnecting by mutableStateOf(false)

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setShowWhenLocked(true)
    setTurnScreenOn(true)
    setContent {
      SignalTheme { Screen() }
    }
    handle(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handle(intent)
  }

  private fun handle(intent: Intent) {
    val profileId = intent.getStringExtra(PROFILE_ID) ?: return finish()
    when (intent.action) {
      ACTION_ANSWER -> answer(profileId)
      ACTION_CONTINUE -> {
        isConnecting = true
        lifecycleScope.launch { waitForCall(profileId, intent.getLongExtra(ANSWERED_AT, 0)) }
      }
      else -> lifecycleScope.launch {
        InactiveAccountCalls.ringing.first { it?.profileId != profileId }
        if (!isConnecting) finish()
      }
    }
  }

  private fun answer(profileId: String) {
    if (isConnecting) return
    val call = InactiveAccountCalls.ringing.value?.takeIf { it.profileId == profileId } ?: return finish()
    isConnecting = true
    InactiveAccountCalls.saveAnswered(this, call.offer)
    InactiveAccountCalls.stop(this, profileId)

    Log.i(TAG, "$profileId: answered, the account is opened")
    AccountContextManager.getActiveAccountId(this)?.let { AccountContextManager.lastActiveAccountFile(this).writeText(it) }
    AccountContextManager.setActiveAccountId(this, profileId)
    File(filesDir, ".last_remount_reason").writeText("call_answered")
    startActivity(
      intent(this, profileId, ACTION_CONTINUE)
        .putExtra(ANSWERED_AT, System.currentTimeMillis())
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
    )
    // At once: this process must not open the activity itself. The system then does it in a new one.
    Runtime.getRuntime().exit(0)
  }

  private suspend fun waitForCall(profileId: String, answeredAt: Long) {
    val isFresh = System.currentTimeMillis() - answeredAt in 0..WAIT_TIME.inWholeMilliseconds
    val rings = isFresh && AccountContextManager.mountedId == profileId && withTimeoutOrNull(WAIT_TIME) {
      while (EventBus.default.getStickyEvent<WebRtcViewModel>()?.state != WebRtcViewModel.State.CALL_INCOMING) delay(50)
      true
    } == true
    if (rings) {
      Log.i(TAG, "$profileId: the call is here")
      startActivity(CallIntent.Builder(this).withAction(CallIntent.Action.ANSWER_AUDIO).withAddedIntentFlags(Intent.FLAG_ACTIVITY_NEW_TASK).build())
    } else {
      Log.w(TAG, "$profileId: no call to answer")
      startActivity(MainActivity.clearTop(this))
    }
    finish()
  }

  @Composable
  private fun Screen() {
    // Kept while the app restarts.
    val call = InactiveAccountCalls.ringing.value
    Surface(modifier = Modifier.fillMaxSize()) {
      Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.safeDrawingPadding().padding(horizontal = 32.dp, vertical = 64.dp)
      ) {
        if (isConnecting || call == null) {
          Spacer(Modifier.weight(1f))
          Text(stringResource(R.string.AccountCallActivity__opening_the_account), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
          Spacer(Modifier.weight(1f))
        } else {
          Text(call.title, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
          Text(call.body, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 16.dp))
          Spacer(Modifier.weight(1f))
          Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
            Buttons.LargeTonal(onClick = { InactiveAccountCalls.stop(this@AccountCallActivity, call.profileId) }) {
              Text(stringResource(R.string.AccountCallActivity__ignore))
            }
            Buttons.LargeTonal(onClick = { answer(call.profileId) }) {
              Text(stringResource(R.string.WebRtcCallScreen__answer))
            }
          }
        }
      }
    }
  }
}
