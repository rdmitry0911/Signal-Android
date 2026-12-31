/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.app.Application
import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class HostProgressTest {

  private val sent = mutableListOf<String>()
  private val progress = HostProgress("signal/x") { sent += it.toString() }

  @Test
  fun `the plugin hears of a question, and then of the work`() {
    progress.waitForUser()
    progress.work()
    progress.report(5, null)
    assertThat(sent).isEqualTo(listOf("""{"method":"signal/x","waiting_for":"user"}""", """{"method":"signal/x"}""", """{"method":"signal/x","done":5}"""))
  }

  @Test
  fun `not every step is sent, but always the last one`() {
    for (done in 1L..100L) progress.report(done, 100)
    assertThat(sent).isEqualTo(listOf("""{"method":"signal/x","done":1,"total":100}""", """{"method":"signal/x","done":100,"total":100}"""))
    ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
    progress.report(50, 100)
    assertThat(sent.size).isEqualTo(3)
    progress.report(0, 0)
    assertThat(sent.size).isEqualTo(3)
  }
}
