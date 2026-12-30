/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.registration.data

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.gcm.FcmUtil
import org.thoughtcrime.securesms.registration.data.network.RegisterAccountResult
import java.util.Optional

/** What a build with LINKED_DEVICE_ONLY refuses. The mocks fail if anything uses them. */
class LinkedDeviceOnlyTest {

  @Before
  fun onlyInSuchBuilds() {
    assumeTrue(BuildConfig.LINKED_DEVICE_ONLY)
  }

  @Test
  fun `a number is not registered`() = runTest {
    assertThat(RegistrationRepository.registerAccount(mockk(), null, mockk())).isInstanceOf(RegisterAccountResult.UnknownError::class)
  }

  @Test
  fun `the push service is not asked`() {
    assertThat(FcmUtil.getToken(mockk())).isEqualTo(Optional.empty())
  }
}
