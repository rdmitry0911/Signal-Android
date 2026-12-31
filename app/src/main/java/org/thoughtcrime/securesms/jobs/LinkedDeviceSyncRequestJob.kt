/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.jobs

import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.whispersystems.signalservice.api.messages.multidevice.RequestMessage
import org.whispersystems.signalservice.api.messages.multidevice.SignalServiceSyncMessage
import org.whispersystems.signalservice.api.push.exceptions.AuthorizationFailedException
import org.whispersystems.signalservice.api.push.exceptions.ServerRejectedException
import org.whispersystems.signalservice.internal.push.SyncMessage
import java.io.IOException
import kotlin.time.Duration.Companion.days

/** Asks the primary device for everything that it does not send by itself, right after this device was linked. */
class LinkedDeviceSyncRequestJob private constructor(parameters: Parameters) : BaseJob(parameters) {

  companion object {
    const val KEY = "LinkedDeviceSyncRequestJob"

    private val TAG = Log.tag(LinkedDeviceSyncRequestJob::class)
  }

  constructor() : this(
    Parameters.Builder()
      .setQueue(KEY)
      .setMaxInstancesForFactory(1)
      .addConstraint(NetworkConstraint.KEY)
      .setLifespan(1.days.inWholeMilliseconds)
      .setMaxAttempts(Parameters.UNLIMITED)
      .build()
  )

  override fun serialize(): ByteArray? = null

  override fun getFactoryKey(): String = KEY

  public override fun onRun() {
    if (!SignalStore.account.isRegistered || !SignalStore.account.isLinkedDevice) return

    // All of them again after an error: the phone may get a request twice.
    for (type in SyncMessage.Request.Type.entries.filter { it != SyncMessage.Request.Type.UNKNOWN }) {
      Log.i(TAG, "Sending sync request for $type")
      AppDependencies.signalServiceMessageSender.sendSyncMessage(SignalServiceSyncMessage.forRequest(RequestMessage(SyncMessage.Request(type = type))))
    }
  }

  public override fun onShouldRetry(e: Exception): Boolean = e is IOException && e !is ServerRejectedException && e !is AuthorizationFailedException

  override fun onFailure() {
    Log.w(TAG, "The phone was not asked for its data")
  }

  class Factory : Job.Factory<LinkedDeviceSyncRequestJob> {
    override fun create(parameters: Parameters, serializedData: ByteArray?) = LinkedDeviceSyncRequestJob(parameters)
  }
}
