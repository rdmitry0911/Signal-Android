/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.registration.ui.link

import android.app.Application
import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.registration.ui.link.RegisterLinkDeviceQrViewModel.QrState
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.whispersystems.signalservice.api.provisioning.ProvisioningSocket
import org.whispersystems.signalservice.internal.crypto.SecondaryProvisioningCipher.ProvisioningDecryptResult
import org.whispersystems.signalservice.internal.push.ProvisionMessage
import java.io.Closeable
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class RegisterLinkDeviceQrViewModelTest {

  @get:Rule
  val appDependencies = MockAppDependenciesRule()

  private class Started(
    val handler: ProvisioningSocket.ProvisioningSocketExceptionHandler,
    val block: suspend CoroutineScope.(ProvisioningSocket<ProvisionMessage>) -> Unit
  )

  private val started = mutableListOf<Started>()

  @Before
  fun setUp() {
    mockkObject(ProvisioningSocket.Companion, SignalStore)
    every { SignalStore.misc } returns mockk { every { isClientDeprecated } returns false }
    every { ProvisioningSocket.start<ProvisionMessage>(any(), any(), any(), any(), any()) } answers {
      started += Started(arg(3), arg(4))
      Closeable { }
    }
  }

  @After
  fun tearDown() {
    unmockkObject(ProvisioningSocket.Companion, SignalStore)
  }

  /** The phone scans the code of the newest socket. */
  private fun scan(socketId: Int) = runBlocking {
    val socket = mockk<ProvisioningSocket<ProvisionMessage>> {
      every { id } returns socketId
      coEvery { getProvisioningUrl() } returns "sgnl://linkdevice?uuid=$socketId"
      coEvery { getProvisioningMessageDecryptResult() } returns ProvisioningDecryptResult.Success(ProvisionMessage(number = "+$socketId"))
    }
    started.last().block(this, socket)
  }

  @Test
  fun `a link without an answer ends in an error, and the next attempt uses a new code`() {
    val viewModel = RegisterLinkDeviceQrViewModel()
    scan(1000)
    assertThat(viewModel.state.value.isRegistering).isTrue()
    assertThat(viewModel.state.value.provisionMessage).isNotNull()

    viewModel.setRegisterAsLinkedDeviceError(RegisterLinkDeviceResult.NetworkException(IOException("timeout")))

    // The screen shows the progress for as long as isRegistering is set, and not the error.
    assertThat(viewModel.state.value.isRegistering).isFalse()
    assertThat(viewModel.state.value.registrationErrorResult!!).isInstanceOf<RegisterLinkDeviceResult.NetworkException>()
    // It would be sent again when the screen comes back to the front.
    assertThat(viewModel.state.value.provisionMessage).isNull()

    viewModel.clearErrors()

    assertThat(started).hasSize(2)
    assertThat(viewModel.state.value.registrationErrorResult).isNull()
    assertThat(viewModel.state.value.qrState).isEqualTo(QrState.Loading)

    scan(1001)
    assertThat(viewModel.state.value.isRegistering).isTrue()
    assertThat(viewModel.state.value.provisionMessage!!.number).isEqualTo("+1001")
  }

  @Test
  fun `a retry without a connection is shown as failed`() {
    val viewModel = RegisterLinkDeviceQrViewModel()
    scan(1000)
    viewModel.setRegisterAsLinkedDeviceError(RegisterLinkDeviceResult.NetworkException(IOException("timeout")))
    viewModel.clearErrors()

    started.last().handler.handleException(1001, IOException("no network"))

    assertThat(viewModel.state.value.qrState).isEqualTo(QrState.Failed)
  }
}
