package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

import android.content.Intent
import org.thoughtcrime.securesms.rinq.localfixture.LocalfixtureSeedReceiver

/**
 * Device-acceptance facade for the MP-004 switch-profile flow.
 *
 * The installed-APK verifier drives the real donor/plugin UI, while this
 * helper keeps the additive localfixture seed vocabulary in one place for
 * future instrumentation tests.
 */
object Mp004DeviceAcceptanceUiDriver {
  fun seedSetDefaultFailure(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP004_DEVICE_SET_DEFAULT_FAIL)

  fun seedRemountFailure(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP004_DEVICE_REMOUNT_FAIL)

  fun seedFocusSwitchControl(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP004_DEVICE_FOCUS_SWITCH_CONTROL)

  fun seedPendingForB(payload: String = "mp004-device-pending-for-b"): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP004_DEVICE_SEED_PENDING_FOR_B).apply {
      putExtra("payload", payload)
    }

  fun reset(): Intent =
    Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP004_DEVICE_RESET)
}
