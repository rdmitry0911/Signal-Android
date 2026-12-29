/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.service

import android.content.Context
import android.content.Intent
import org.thoughtcrime.securesms.jobs.InactiveAccountFetchJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.spp.AccountContextManager
import kotlin.time.Duration.Companion.minutes

/**
 * Looks for messages of the accounts that are not open every 15 minutes, on devices without push.
 * The system can deliver an inexact alarm later than that, and in doze only in a maintenance window.
 */
class InactiveAccountFetchListener : PersistentAlarmManagerListener() {
  companion object {
    private val INTERVAL = 15.minutes.inWholeMilliseconds

    // Not saved: every start of the app fetches anyway.
    @Volatile
    private var nextTime = 0L

    fun schedule(context: Context) {
      InactiveAccountFetchListener().onReceive(context, getScheduleIntent())
    }

    private fun isNeeded(context: Context): Boolean =
      !SignalStore.account.fcmEnabled && AccountContextManager.getInactiveAccounts(context).isNotEmpty()
  }

  /** Without other accounts there is nothing to schedule, and an alarm that is still set is the last one. */
  override fun onReceive(context: Context, intent: Intent) {
    if (isNeeded(context)) super.onReceive(context, intent)
  }

  override fun shouldScheduleExact(): Boolean = true

  override fun getNextScheduledExecutionTime(context: Context): Long {
    if (nextTime == 0L) nextTime = System.currentTimeMillis() + INTERVAL
    return nextTime
  }

  override fun onAlarm(context: Context, scheduledTime: Long): Long {
    nextTime = System.currentTimeMillis() + INTERVAL
    InactiveAccountFetchJob.enqueueIfNecessary(context, "periodic")
    return nextTime
  }
}
