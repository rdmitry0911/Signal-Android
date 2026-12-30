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
import org.signal.libsignal.protocol.IdentityKeyPair
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.lock.v2.PinKeyboardType
import org.thoughtcrime.securesms.pin.SvrRepository
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.whispersystems.signalservice.api.svr.SecureValueRecovery.BackupResponse

/** The keys of the account come from the primary device. A linked device never makes or changes them. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class LinkedDeviceAccountKeysTest {

  @get:Rule
  val appDependencies = MockAppDependenciesRule()

  private val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()))
  private val account = AccountValues(store, mockk(relaxed = true))
  private val payments = PaymentsValues(store)

  private val fromPrimary = AccountEntropyPool.generate()
  private val identity = IdentityKeyPair.generate()

  @Before
  fun setUp() {
    mockkObject(SignalStore, SignalDatabase)
    every { SignalStore.account } returns account
    every { SignalStore.groupsV2AciAuthorizationCache } returns mockk(relaxed = true)

    account.deviceId = 2
    account.setAccountEntropyPoolFromPrimaryDevice(fromPrimary)
    account.restoreAciIdentityKeyFromBackup(identity.publicKey.serialize(), identity.privateKey.serialize())
    account.restorePniIdentityKeyFromBackup(identity.publicKey.serialize(), identity.privateKey.serialize())
  }

  @After
  fun tearDown() = unmockkAll()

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
    account.setPniIdentityKeyAfterChangeNumber(IdentityKeyPair.generate())
    account.resetAciAndPniIdentityKeysAfterFailedRestore()

    assertArrayEquals(identity.publicKey.serialize(), account.aciIdentityKey.publicKey.serialize())
    assertArrayEquals(identity.publicKey.serialize(), account.pniIdentityKey.publicKey.serialize())
  }

  @Test
  fun `the profile key is kept when the device is unlinked`() {
    account.setRegistered(true)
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
    assertTrue(SvrRepository.setPin("1234", PinKeyboardType.NUMERIC) is BackupResponse.ApplicationError)
    SvrRepository.optOutOfPin(rotateAep = true)

    assertEquals(fromPrimary.value, account.accountEntropyPool.value)
    verify(exactly = 0) { SignalStore.svr }
  }
}
