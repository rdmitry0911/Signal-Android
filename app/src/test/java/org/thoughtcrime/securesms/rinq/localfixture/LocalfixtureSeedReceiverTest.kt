/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.rinq.localfixture

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.spp.AccountContextManager

// MP-001: LocalfixtureSeedReceiver is the localfixture-only seed surface
// used by scripts/verify-android-localfixture-mp001-profile-list.sh to
// arrange Accounts A/B/C state for the profile-list rendering test.
// Action handlers covered here:
//   SEED_ACCOUNT, SEED_MISSING_METADATA_ACCOUNT, SET_ACTIVE_ACCOUNT,
//   CLEAR_SEEDED_ACCOUNTS.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class LocalfixtureSeedReceiverTest {

  private lateinit var context: Application
  private lateinit var receiver: LocalfixtureSeedReceiver

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    receiver = LocalfixtureSeedReceiver()
    val root = AccountContextManager.accountDir(context, "00000000")
    if (root.parentFile?.exists() == true) root.parentFile?.deleteRecursively()
  }

  @Test
  fun `SEED_ACCOUNT creates account dir and credentials`() {
    val intent = Intent(LocalfixtureSeedReceiver.ACTION_SEED_ACCOUNT).apply {
      putExtra("aci", "00000000-0000-4000-8000-000000000201")
      putExtra("e164", "+15555550200")
      putExtra("display_name", "Seeded Account")
    }
    receiver.onReceive(context, intent)

    val accounts = AccountContextManager.listAccounts(context)
    val seeded = accounts.firstOrNull { it.aci == "00000000-0000-4000-8000-000000000201" }
    assertThat(seeded).isNotNull()
    assertThat(seeded!!.e164).isEqualTo("+15555550200")
    assertThat(seeded.displayName).isEqualTo("Seeded Account")
  }

  @Test
  fun `SEED_MISSING_METADATA_ACCOUNT writes empty metadata`() {
    val intent = Intent(LocalfixtureSeedReceiver.ACTION_SEED_MISSING_METADATA_ACCOUNT).apply {
      putExtra("aci", "00000000-0000-4000-8000-000000000301")
    }
    receiver.onReceive(context, intent)

    val accounts = AccountContextManager.listAccounts(context)
    val seeded = accounts.firstOrNull { it.aci == "00000000-0000-4000-8000-000000000301" }
    assertThat(seeded).isNotNull()
    assertThat(seeded!!.e164).isEqualTo("")
    assertThat(seeded.displayName).isEqualTo("")
  }

  @Test
  fun `SET_ACTIVE_ACCOUNT writes active marker`() {
    val intent = Intent(LocalfixtureSeedReceiver.ACTION_SET_ACTIVE_ACCOUNT).apply {
      putExtra("aci_hash", "deadbeefcafebabe")
    }
    receiver.onReceive(context, intent)
    assertThat(AccountContextManager.getActiveAccountId(context)).isEqualTo("deadbeefcafebabe")
  }

  @Test
  fun `CLEAR_SEEDED_ACCOUNTS removes accounts except keep`() {
    val keepIntent = Intent(LocalfixtureSeedReceiver.ACTION_SEED_ACCOUNT).apply {
      putExtra("aci", "00000000-0000-4000-8000-000000000401")
      putExtra("e164", "+15555550400")
    }
    val dropIntent = Intent(LocalfixtureSeedReceiver.ACTION_SEED_ACCOUNT).apply {
      putExtra("aci", "00000000-0000-4000-8000-000000000402")
      putExtra("e164", "+15555550400")
    }
    receiver.onReceive(context, keepIntent)
    receiver.onReceive(context, dropIntent)
    val keepHash = AccountContextManager.aciHash("00000000-0000-4000-8000-000000000401")
    val dropHash = AccountContextManager.aciHash("00000000-0000-4000-8000-000000000402")

    val clearIntent = Intent(LocalfixtureSeedReceiver.ACTION_CLEAR_SEEDED_ACCOUNTS).apply {
      putExtra("keep_aci_hash", keepHash)
    }
    receiver.onReceive(context, clearIntent)

    assertThat(AccountContextManager.accountDir(context, keepHash).exists()).isTrue()
    assertThat(AccountContextManager.accountDir(context, dropHash).exists()).isFalse()
  }
}
