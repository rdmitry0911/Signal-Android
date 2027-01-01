/*
 * Copyright 2027 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.app.Application
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.LiveRecipientCache
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testutil.RecipientTestRule

/** With a plugin that manages accounts, the main screen and the settings are open before there is an account. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class WithoutAccountTest {

  @get:Rule
  val recipients = RecipientTestRule()

  @Before
  fun setUp() {
    mockkObject(PluginSystem)
    every { AppDependencies.recipientCache } returns LiveRecipientCache(Runnable::run) // One that has not seen self yet.
    every { SignalStore.account.aci } returns null
    every { SignalStore.account.e164 } returns null
  }

  @After
  fun tearDown() = unmockkObject(PluginSystem)

  @Test
  fun `self is unknown when a plugin manages the accounts`() {
    every { PluginSystem.hasAccountManagerPlugin() } returns true
    assertThat(Recipient.self().id).isEqualTo(RecipientId.UNKNOWN)
    assertThat(Recipient.isSelfSet).isFalse()
  }

  @Test
  fun `self stays an error without such a plugin`() {
    every { PluginSystem.hasAccountManagerPlugin() } returns false
    assertFailure { Recipient.self() }.isInstanceOf(IllegalStateException::class)
  }
}
