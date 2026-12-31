/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.whispersystems.signalservice.api.svr

import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.signal.network.LinkedDeviceRequests
import org.signal.network.config.SignalServiceConfiguration
import org.signal.network.config.SignalSvr2Url
import org.signal.network.exceptions.NonSuccessfulResponseCodeException
import org.signal.svr2.proto.Request
import org.whispersystems.signalservice.internal.push.AuthCredentials

/** The servers for secure value recovery have connections of their own, that [LinkedDeviceRequests] does not see. */
class LinkedDeviceSvr2Test {

  @After
  fun tearDown() {
    LinkedDeviceRequests.applies = { false }
  }

  @Test
  fun `the server that keeps the PIN is not asked`() {
    LinkedDeviceRequests.applies = { true }
    val auth = AuthCredentials.create("name", "password")
    val configuration = mockk<SignalServiceConfiguration> { every { signalSvr2Urls } returns arrayOf(SignalSvr2Url("https://svr2.invalid", mockk())) }

    val written = assertThrows(NonSuccessfulResponseCodeException::class.java) { Svr2Socket(configuration, "abcd").makeRequest(auth, Request()) }

    assertEquals(LinkedDeviceRequests.REFUSED, written.code)
  }
}
