package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

import android.content.Intent
import org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.Mp003ExtensionUiDriver

/**
 * Device-acceptance facade for the MP-003 Activate/Link flow.
 *
 * The installed-APK wrapper drives the real UI through the existing
 * localfixture verifier, but this facade keeps the seed vocabulary in one
 * place for future unit-test-invoked harnesses.
 */
object Mp003DeviceAcceptanceUiDriver {
  fun seedLinkDeviceDelay(delayMs: Long = 400L): Intent = Mp003ExtensionUiDriver.seedLinkDeviceDelay(delayMs)

  fun seedLinkDeviceError(message: String = "forced-test-failure"): Intent = Mp003ExtensionUiDriver.seedLinkDeviceError(message)

  fun seedGrantDenied(message: String = "Grant required to activate this account."): Intent = Mp003ExtensionUiDriver.seedGrantDenied(message)

  fun seedFocusActivateControl(): Intent = Mp003ExtensionUiDriver.seedFocusActivateControl()

  fun reset(): Intent = Mp003ExtensionUiDriver.seedReset()
}
