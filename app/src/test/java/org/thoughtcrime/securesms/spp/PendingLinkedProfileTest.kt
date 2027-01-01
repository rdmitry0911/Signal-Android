/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.storage.keyvalue.Completed
import org.signal.storage.protos.RestoreDecisionState
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.JobManager
import org.thoughtcrime.securesms.jobs.RefreshOwnProfileJob
import org.thoughtcrime.securesms.jobs.StorageSyncJob
import org.thoughtcrime.securesms.service.RotateSignedPreKeyListener
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class PendingLinkedProfileTest {

  @get:Rule
  val appDependencies = MockAppDependenciesRule()

  @get:Rule
  val signalStore = MockSignalStoreRule()

  @Before
  fun setUp() {
    mockkStatic(RotateSignedPreKeyListener::class)
    every { RotateSignedPreKeyListener.schedule(any()) } returns Unit
  }

  @After
  fun tearDown() = unmockkStatic(RotateSignedPreKeyListener::class)

  @Test
  fun `a linked profile gets the settings of its account at once, also after an import`() {
    val chain = mockk<JobManager.Chain>(relaxed = true)
    every { AppDependencies.jobManager.startChain(any<StorageSyncJob>()) } returns chain
    every { chain.then(any<RefreshOwnProfileJob>()) } returns chain

    PendingLinkedProfile.complete(ApplicationProvider.getApplicationContext(), RestoreDecisionState.Completed)

    verifyOrder {
      signalStore.registration.markRegistrationComplete()
      AppDependencies.jobManager.startChain(any<StorageSyncJob>())
      chain.then(any<RefreshOwnProfileJob>())
      chain.enqueue()
    }
    verify(exactly = 1) { chain.enqueue() }
  }
}
