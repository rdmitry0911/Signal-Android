/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.keyvalue

import android.app.Application
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.AccountEntropyPool
import org.signal.core.models.ServiceId
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.components.settings.app.changenumber.ChangeNumberRepository
import org.thoughtcrime.securesms.components.settings.app.changenumber.ChangeNumberResult
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.notifications.UnregisteredNotifier
import org.thoughtcrime.securesms.pin.SvrRepository
import org.thoughtcrime.securesms.testutil.DirectExecutor
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.whispersystems.signalservice.api.svr.SecureValueRecovery.BackupResponse
import java.util.UUID

/** The keys of the account come from the primary device. A linked device never makes or changes them. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class LinkedDeviceAccountKeysTest {

  @get:Rule
  val appDependencies = MockAppDependenciesRule()

  private val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())
  private val account = AccountValues(store, mockk(relaxed = true))
  private val payments = PaymentsValues(store)

  private val fromPrimary = AccountEntropyPool.generate()
  private val identity = IdentityKeyPair.generate()

  @Before
  fun setUp() {
    mockkObject(SignalStore, SignalDatabase)
    every { SignalStore.account } returns account
    every { SignalStore.backup } returns mockk(relaxed = true)
    every { SignalStore.groupsV2AciAuthorizationCache } returns mockk(relaxed = true)

    account.deviceId = 2
    account.setAccountEntropyPoolFromPrimaryDevice(fromPrimary)
    account.restoreAciIdentityKeyFromBackup(identity.publicKey.serialize(), identity.privateKey.serialize())
    account.restorePniIdentityKeyFromBackup(identity.publicKey.serialize(), identity.privateKey.serialize())
  }

  @After
  fun tearDown() = unmockkAll()

  @Test
  fun `a build without the push service keeps its own connection, whatever was stored`() {
    account.fcmEnabled = true

    assertEquals(BuildConfig.PUSH_ENABLED, account.fcmEnabled)
    assertEquals(!BuildConfig.PUSH_ENABLED, SettingsValues.ForceWebsocketMode.DISABLED_AUTOMATICALLY.shouldStayConnected(account.fcmEnabled))
  }

  @Test
  fun `the AEP stays that of the primary device`() {
    account.rotateAccountEntropyPool(AccountEntropyPool.generate())
    account.restoreAccountEntropyPool(AccountEntropyPool.generate())
    account.resetAccountEntropyPool()

    assertEquals(fromPrimary.value, account.accountEntropyPool.value)
  }

  @Test
  fun `a new AEP from the primary device is taken`() {
    val next = AccountEntropyPool.generate()
    account.setAccountEntropyPoolFromPrimaryDevice(next)

    assertEquals(next.value, account.accountEntropyPool.value)
  }

  @Test
  fun `the primary device can still change its AEP`() {
    account.deviceId = 1
    account.rotateAccountEntropyPool(AccountEntropyPool.generate())

    assertNotEquals(fromPrimary.value, account.accountEntropyPool.value)
  }

  @Test
  fun `the identity keys stay those of the primary device`() {
    account.generateAciIdentityKeyIfNecessary()
    account.generatePniIdentityKeyIfNecessary()
    account.resetAciAndPniIdentityKeysAfterFailedRestore()

    assertArrayEquals(identity.publicKey.serialize(), account.aciIdentityKey.publicKey.serialize())
    assertArrayEquals(identity.publicKey.serialize(), account.pniIdentityKey.publicKey.serialize())
  }

  /** The phone sends it. SyncMessageProcessor has checked where it is from. */
  @Test
  fun `a number that was changed on the primary device is taken`() {
    val pni = ServiceId.PNI.from(UUID.randomUUID())
    val next = IdentityKeyPair.generate()
    account.setNumberAndPniIdentity("+12025550199", pni, 7, next)

    assertEquals("+12025550199", account.e164)
    assertEquals(pni, account.pni)
    assertArrayEquals(next.publicKey.serialize(), account.pniIdentityKey.publicKey.serialize())
    assertArrayEquals(identity.publicKey.serialize(), account.aciIdentityKey.publicKey.serialize())
  }

  @Test
  fun `a linked device starts no change of the number`() = runBlocking {
    val accountApi = AppDependencies.accountApi

    val result = ChangeNumberRepository(mockk(relaxed = true)).changeNumberWithRecoveryPassword("password", "+12025550199")

    assertTrue(result is ChangeNumberResult.UnknownError)
    verify(exactly = 0) { accountApi.changeNumber(any()) }
  }

  @Test
  fun `the profile key is kept when the device is unlinked`() {
    mockkObject(UnregisteredNotifier)
    every { UnregisteredNotifier.notify(any()) } returns Unit
    account.setRegistered(true)
    account.isUnauthorizedReceived = true
    account.setRegistered(false)

    verify(exactly = 0) { SignalDatabase.recipients }
  }

  @Test
  fun `no wallet is made`() {
    payments.setMobileCoinPaymentsEnabled(true)

    assertNull(payments.paymentsEntropy)
  }

  @Test
  fun `no PIN is set or removed`() {
    assertTrue(SvrRepository.setPin("1234") is BackupResponse.ApplicationError)
    SvrRepository.optOutOfPin(rotateAep = true)

    assertEquals(fromPrimary.value, account.accountEntropyPool.value)
    verify(exactly = 0) { SignalStore.svr }
  }
}
