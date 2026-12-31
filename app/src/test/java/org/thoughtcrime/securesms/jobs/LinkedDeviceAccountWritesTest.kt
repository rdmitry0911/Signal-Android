/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.jobs

import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.signal.core.models.ServiceId.ACI
import org.signal.libsignal.net.RequestResult
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.MiscellaneousValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.util.ProfileUtil
import org.whispersystems.signalservice.api.account.AccountApi
import java.util.UUID

/** A linked device must not change what belongs to the whole account, like the registration lock or the profile. */
class LinkedDeviceAccountWritesTest {

  @get:Rule
  val signalStore = MockSignalStoreRule()

  private val accountApi: AccountApi = mockk()

  @Before
  fun setUp() {
    mockkObject(AppDependencies)
    every { AppDependencies.accountApi } returns accountApi
    every { accountApi.setCapabilities(any()) } returns RequestResult.Success(Unit)
    every { SignalStore.account.isRegistered } returns true
    every { SignalStore.account.isLinkedDevice } returns true
    every { SignalStore.account.isPrimaryDevice } returns false
    every { SignalStore.account.aci } returns ACI.from(UUID.randomUUID())
    every { SignalStore.account.isUnauthorizedReceived } returns false
    every { SignalStore.account.e164 } returns "+12025550123"
    every { SignalStore.svr.hasPin() } returns false
  }

  @After
  fun tearDown() = unmockkAll()

  @Test
  fun `refreshing the attributes sends only the capabilities of the device`() {
    RefreshAttributesJob().onRun()

    verify(exactly = 1) { accountApi.setCapabilities(any()) }
    confirmVerified(accountApi)
  }

  @Test
  fun `the whole profile is not uploaded`() {
    ProfileUtil.uploadProfile(mockk())

    verify(exactly = 0) { AppDependencies.profileApi }
  }

  @Test
  fun `blocking somebody does not give the account another profile key`() {
    mockkObject(SignalDatabase)

    RotateProfileKeyJob().onRun()

    verify(exactly = 0) { SignalDatabase.recipients }
  }

  /** The job shares its queue with the storage sync. A retry would hold up everything that comes from the primary device. */
  @Test
  fun `the username is not claimed again`() {
    val misc: MiscellaneousValues = mockk(relaxUnitFun = true)
    every { SignalStore.misc } returns misc

    assertTrue(ReclaimUsernameAndLinkJob().run().isSuccess)

    verify { misc.needsUsernameRestore = false }
    confirmVerified(accountApi)
  }
}
