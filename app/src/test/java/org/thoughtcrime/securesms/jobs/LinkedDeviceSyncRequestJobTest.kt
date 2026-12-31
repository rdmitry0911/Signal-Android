/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.jobs

import android.app.Application
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.whispersystems.signalservice.api.SignalServiceMessageSender
import org.whispersystems.signalservice.api.messages.multidevice.SignalServiceSyncMessage
import org.whispersystems.signalservice.api.push.exceptions.AuthorizationFailedException
import org.whispersystems.signalservice.api.push.exceptions.PushNetworkException
import org.whispersystems.signalservice.internal.push.SyncMessage
import java.io.IOException

/** The connection can be lost right after the server has accepted a new linked device. */
class LinkedDeviceSyncRequestJobTest {

  @get:Rule
  val signalStore = MockSignalStoreRule()

  private val sender: SignalServiceMessageSender = mockk()
  private val job = LinkedDeviceSyncRequestJob()

  @Before
  fun setUp() {
    mockkObject(AppDependencies)
    every { AppDependencies.signalServiceMessageSender } returns sender
    every { sender.sendSyncMessage(any<SignalServiceSyncMessage>()) } returns mockk()
    every { signalStore.account.isRegistered } returns true
    every { signalStore.account.isLinkedDevice } returns true
  }

  @After
  fun tearDown() = unmockkAll()

  @Test
  fun `the phone is asked for everything`() {
    job.onRun()
    verify(exactly = SyncMessage.Request.Type.entries.size - 1) { sender.sendSyncMessage(any<SignalServiceSyncMessage>()) }
  }

  @Test
  fun `a lost connection is tried again later`() {
    val lost = PushNetworkException(IOException("lost"))
    every { sender.sendSyncMessage(any<SignalServiceSyncMessage>()) } throws lost
    assertTrue(runCatching { job.onRun() }.exceptionOrNull() === lost)
    assertTrue(job.onShouldRetry(lost))
    assertFalse(job.onShouldRetry(AuthorizationFailedException(403, "removed")))
    assertFalse(job.onShouldRetry(IllegalStateException()))
  }

  @Test
  fun `a primary device asks nobody`() {
    every { signalStore.account.isLinkedDevice } returns false
    job.onRun()
    verify(exactly = 0) { sender.sendSyncMessage(any<SignalServiceSyncMessage>()) }
  }

  @Test
  fun `the job survives a restart of the app`() {
    assertTrue(JobManagerFactories.getJobFactories(mockk<Application>())[job.factoryKey] is LinkedDeviceSyncRequestJob.Factory)
  }
}
