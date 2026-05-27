package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance

import android.content.Intent
import org.thoughtcrime.securesms.rinq.localfixture.LocalfixtureSeedReceiver

/**
 * Thin localfixture helper for the MP-002 add-profile extension branches.
 *
 * The shell verifier drives the UI boundary directly. This object keeps the
 * additive seed-action names and the add_profile trigger in one place so
 * future instrumentation tests can reuse the same vocabulary.
 */
object Mp002ExtensionUiDriver {
  fun seedLoadingDelay(delayMs: Long = 4000L): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP002_LOADING_DELAY).apply {
      putExtra("delay_ms", delayMs)
    }

  fun seedCreateProfileError(message: String? = null): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP002_CREATE_PROFILE_ERROR).apply {
      if (!message.isNullOrEmpty()) putExtra("message", message)
    }

  fun seedFocusAddControl(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP002_FOCUS_ADD_CONTROL)

  fun reset(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP002_RESET)

  fun triggerAddProfile(displayName: String): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_TRIGGER_UI_ACTION).apply {
      putExtra("action_method", "add_profile")
      putExtra("display_name", displayName)
    }
}
