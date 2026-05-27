package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance

import android.content.Intent
import org.thoughtcrime.securesms.rinq.localfixture.LocalfixtureSeedReceiver

/**
 * MP-003 activate/link localfixture intent helper.
 *
 * The verifier script uses the same broadcast/action names in shell form, but
 * this helper keeps the Android localfixture source tree aligned with the
 * intent surface so future unit-test-invoked harnesses can reuse the same
 * canonical builders.
 */
object Mp003ExtensionUiDriver {

  fun seedLinkDeviceDelay(delayMs: Long = 400L): Intent {
    return Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP003_LINK_DEVICE_DELAY).apply {
      putExtra("delay_ms", delayMs)
    }
  }

  fun seedLinkDeviceError(message: String = "forced-test-failure"): Intent {
    return Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP003_LINK_DEVICE_ERROR).apply {
      putExtra("message", message)
    }
  }

  fun seedGrantDenied(message: String = "Grant required to link this account."): Intent {
    return Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP003_GRANT_DENIED).apply {
      putExtra("message", message)
    }
  }

  fun seedFocusActivateControl(): Intent {
    return Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP003_FOCUS_ACTIVATE_CONTROL)
  }

  fun seedReset(): Intent {
    return Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP003_RESET)
  }
}
