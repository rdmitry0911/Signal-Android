/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.util

import android.app.Application
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.keyvalue.RemoteConfigValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testutil.LogRecorder

/** The options of the server that libsignal gets in the rinq builds. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class RemoteConfigLibsignalTest {

  private companion object {
    const val H2 = "android.libsignal.useH2ForUnauthChat"
    const val GRPC = "android.libsignal.grpc.AccountsAnonymousLookupUsernameHash"
    const val TIMEOUT = "android.libsignal.chatRequestConnectionCheckTimeoutMillis"
    const val NAGLE = "android.libsignal.disableNagleAlgorithm"
  }

  private val log = LogRecorder()

  /** What survives a restart. */
  private var current: String? = null
  private var pending: String? = null

  @Before
  fun setUp() {
    Log.initialize(log)
    val values = mockk<RemoteConfigValues>(relaxUnitFun = true)
    every { values.currentConfig } answers { current }
    every { values.currentConfig = any() } answers { current = firstArg() }
    every { values.pendingConfig } answers { pending }
    every { values.pendingConfig = any() } answers { pending = firstArg() }

    mockkObject(SignalStore)
    every { SignalStore.remoteConfig } returns values
    restart()
  }

  @After
  fun tearDown() {
    unmockkObject(SignalStore)
    RemoteConfig.REMOTE_VALUES.clear()
    RemoteConfig.initialized = false
  }

  private fun restart() {
    RemoteConfig.REMOTE_VALUES.clear()
    RemoteConfig.initialized = false
  }

  @Test
  fun `options that an earlier version has stored are dropped, and named in the log`() {
    pending = """{"$H2":true,"$GRPC":true,"$TIMEOUT":"5000","$NAGLE":true}"""

    assertThat(RemoteConfig.libsignalConfigs).isEqualTo(mapOf("chatRequestConnectionCheckTimeoutMillis" to "5000", "disableNagleAlgorithm" to "true"))

    val dropped = log.warnings.mapNotNull { it.message }.filter { it.contains("[libsignal]") }
    assertThat(dropped).hasSize(1)
    assertThat(dropped.single()).contains("useH2ForUnauthChat")
    assertThat(dropped.single()).contains("grpc.AccountsAnonymousLookupUsernameHash")
  }

  @Test
  fun `options that arrive later are dropped before and after the next start`() {
    assertThat(RemoteConfig.libsignalConfigs).isEqualTo(emptyMap())

    RemoteConfig.update(mapOf(H2 to true, GRPC to true, TIMEOUT to "5000"))
    assertThat(RemoteConfig.libsignalConfigs).isEqualTo(emptyMap())

    restart()
    // Without this the test would pass because nothing has arrived.
    assertThat(pending!!).contains("useH2ForUnauthChat")
    assertThat(RemoteConfig.libsignalConfigs).isEqualTo(mapOf("chatRequestConnectionCheckTimeoutMillis" to "5000"))
  }

  @Test
  fun `every grpc option and every variant is dropped, whatever its value`() {
    val names = listOf(
      "useH2ForUnauthChat.beta",
      "grpc.AccountsAnonymousLookupUsernameLink",
      "grpc.AccountsAnonymousCheckAccountExistence",
      "grpc.MessagesAnonymousSendMultiRecipientMessage.beta",
      "grpc.SomethingNew"
    )
    val config = names.flatMap { listOf("android.libsignal.$it" to "1") }.toMap() + mapOf(H2 to "", GRPC to 1)

    assertThat(RemoteConfig.computeLibsignalConfigs(config)).isEqualTo(emptyMap())
  }

  @Test
  fun `other builds pass everything that is not false`() {
    val config = mapOf(H2 to true, GRPC to false, NAGLE to false, TIMEOUT to "5000", "android.other" to true)

    assertThat(RemoteConfig.computeLibsignalConfigs(config, allowHttp2 = true))
      .isEqualTo(mapOf("useH2ForUnauthChat" to "true", "chatRequestConnectionCheckTimeoutMillis" to "5000"))
  }
}
