/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.jobs

import android.content.Context
import org.json.JSONObject
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.CoroutineJob
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.service.InactiveAccountFetchListener
import org.thoughtcrime.securesms.spp.AccountContextManager
import org.thoughtcrime.securesms.spp.InactiveAccountDrainer
import org.thoughtcrime.securesms.spp.StagedBackup
import kotlin.time.Duration.Companion.minutes

/**
 * Fetches the messages of the accounts that are not open. A push does the same, but not every device
 * gets pushes.
 */
class InactiveAccountFetchJob private constructor(
  private val reason: String,
  parameters: Parameters
) : CoroutineJob(parameters) {

  companion object {
    const val KEY = "InactiveAccountFetchJob"

    @JvmStatic
    fun enqueueIfNecessary(context: Context, reason: String) {
      if (AccountContextManager.getInactiveAccounts(context).isEmpty()) return

      AppDependencies.jobManager.add(
        InactiveAccountFetchJob(
          reason = reason,
          parameters = Parameters.Builder()
            .addConstraint(NetworkConstraint.KEY)
            .setMaxInstancesForFactory(1)
            .setLifespan(15.minutes.inWholeMilliseconds)
            .build()
        )
      )
      InactiveAccountFetchListener.schedule(context)
    }
  }

  override fun serialize(): ByteArray = JSONObject().put("reason", reason).toString().toByteArray()

  override fun getFactoryKey(): String = KEY

  override suspend fun doRun(): Result {
    StagedBackup.deleteUnused(context)
    InactiveAccountDrainer.drainAll(context, reason)
    return Result.success()
  }

  override fun onFailure() = Unit

  class Factory : Job.Factory<InactiveAccountFetchJob> {
    override fun create(parameters: Parameters, serializedData: ByteArray?): InactiveAccountFetchJob =
      InactiveAccountFetchJob(serializedData?.let { JSONObject(String(it)).getString("reason") } ?: "app_start", parameters)
  }
}
