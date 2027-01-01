/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.registration

import androidx.lifecycle.SavedStateHandle
import assertk.assertThat
import assertk.assertions.isEqualTo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** A build that can only become a linked device reaches nothing that registers a number or an account. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkedDeviceOnlyRegistrationTest {

  private val testDispatcher = StandardTestDispatcher()
  private lateinit var repository: RegistrationRepository

  @Before
  fun setup() {
    Dispatchers.setMain(testDispatcher)
    repository = mockk(relaxed = true)
    every { repository.isLinkedDeviceOnly } returns true
    coEvery { repository.restoreFlowState() } returns null
    coEvery { repository.getPreExistingRegistrationData() } returns null
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `only the routes for linking open`() = runTest(testDispatcher) {
    val viewModel = RegistrationViewModel(repository, SavedStateHandle())
    advanceUntilIdle()

    val refused = listOf<RegistrationRoute>(
      RegistrationRoute.PhoneNumberEntry,
      RegistrationRoute.VerificationCodeEntry,
      RegistrationRoute.Permissions(nextRoute = RegistrationRoute.PhoneNumberEntry),
      RegistrationRoute.EnterAepForRemoteBackupPreRegistration("+12025550123")
    )
    for (route in refused) {
      viewModel.onEvent(RegistrationFlowEvent.NavigateToScreen(route))
      viewModel.onEvent(RegistrationFlowEvent.NavigateBackToScreen(route))
    }
    advanceUntilIdle()
    assertThat(viewModel.state.value.backStack).isEqualTo(listOf<RegistrationRoute>(RegistrationRoute.Welcome))

    val link = RegistrationRoute.LinkAccount(showCreateAccount = false)
    viewModel.onEvent(RegistrationFlowEvent.NavigateToScreen(link))
    advanceUntilIdle()
    assertThat(viewModel.state.value.backStack).isEqualTo(listOf(RegistrationRoute.Welcome, link))
  }

  @Test
  fun `no other route can be opened from outside`() = runTest(testDispatcher) {
    val refused = RegistrationViewModel(repository, SavedStateHandle(), startDestination = RegistrationRoute.PhoneNumberEntry)
    val allowed = RegistrationViewModel(repository, SavedStateHandle(), startDestination = RegistrationRoute.LinkAccount(showCreateAccount = false))

    assertThat(refused.state.value.backStack).isEqualTo(listOf<RegistrationRoute>(RegistrationRoute.Welcome))
    assertThat(allowed.state.value.backStack).isEqualTo(listOf<RegistrationRoute>(RegistrationRoute.LinkAccount(showCreateAccount = false)))
  }

  @Test
  fun `an interrupted registration is not continued`() = runTest(testDispatcher) {
    coEvery { repository.restoreFlowState() } returns RegistrationFlowState(backStack = listOf(RegistrationRoute.Welcome, RegistrationRoute.PhoneNumberEntry))

    val viewModel = RegistrationViewModel(repository, SavedStateHandle())
    advanceUntilIdle()

    assertThat(viewModel.state.value.backStack).isEqualTo(listOf<RegistrationRoute>(RegistrationRoute.Welcome))
  }
}
