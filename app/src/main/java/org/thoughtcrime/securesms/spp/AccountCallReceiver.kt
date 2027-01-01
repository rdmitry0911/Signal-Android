/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** "Ignore" in the notification of a call. The caller is not told: that needs the account to be open. */
class AccountCallReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    InactiveAccountCalls.stop(context, intent.getStringExtra("profile_id") ?: return)
  }
}
