package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

import android.content.Intent
import org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.Mp002ExtensionUiDriver

/**
 * Device-acceptance facade for the MP-002 add-profile flow.
 *
 * The shell verifier still drives the real UI boundary. This object keeps the
 * device-acceptance seed vocabulary in one place and delegates to the existing
 * localfixture MP-002 helpers so the installed-APK wrapper and the unit tests
 * can share the same action names.
 */
object Mp002DeviceAcceptanceUiDriver {
  fun seedLoadingDelay(delayMs: Long = 4_000L): Intent = Mp002ExtensionUiDriver.seedLoadingDelay(delayMs)

  fun seedCreateProfileError(message: String? = null): Intent = Mp002ExtensionUiDriver.seedCreateProfileError(message)

  fun seedFocusAddProfile(): Intent = Mp002ExtensionUiDriver.seedFocusAddControl()

  fun reset(): Intent = Mp002ExtensionUiDriver.reset()

  fun triggerAddProfile(displayName: String): Intent = Mp002ExtensionUiDriver.triggerAddProfile(displayName)
}
