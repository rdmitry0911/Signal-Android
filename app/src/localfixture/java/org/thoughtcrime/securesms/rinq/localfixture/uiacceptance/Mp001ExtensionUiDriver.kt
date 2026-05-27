package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance

import android.content.Intent
import org.thoughtcrime.securesms.rinq.localfixture.LocalfixtureSeedReceiver

/**
 * Thin localfixture helper for MP-001 extension-branch seeds.
 *
 * The shell verifiers drive the UI boundary directly; this helper keeps the
 * seed-action names in one place so future instrumentation tests can reuse the
 * same branch vocabulary.
 */
object Mp001ExtensionUiDriver {
  fun seedLoading(): Intent = Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP001_LOADING)
  fun seedError(message: String? = null): Intent = Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP001_ERROR_STATE).apply {
    if (!message.isNullOrEmpty()) putExtra("message", message)
  }
  fun seedEmpty(): Intent = Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP001_EMPTY_LIST)
  fun seedDenied(message: String? = null): Intent = Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP001_DENIED_CAPABILITY).apply {
    if (!message.isNullOrEmpty()) putExtra("message", message)
  }
  fun reset(): Intent = Intent(LocalfixtureSeedReceiver.ACTION_SEED_MP001_RESET)
}
