package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance

import android.content.Intent
import org.thoughtcrime.securesms.rinq.localfixture.LocalfixtureSeedReceiver

/**
 * Thin localfixture helper for the MP-004 switch-profile extension branch.
 *
 * The shell verifier drives the real UI boundary. This helper keeps the
 * additive seed-action names in one place so future instrumentation tests can
 * reuse the same localfixture vocabulary.
 */
object Mp004ExtensionUiDriver {
  fun seedFocusSwitchControl(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP004_FOCUS_SWITCH_CONTROL)

  fun reset(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP004_RESET)
}
