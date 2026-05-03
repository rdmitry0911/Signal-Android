/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.spp.protocol.SignalMethods

// MP-001: AndroidSignalHandlers exposes four pointer/list-shape Profile-named
// handlers consumed by the multi-profile plugin's renderUI ground-truth:
// getDefaultProfile, getCurrentProfileId (donor-only alias), listProfiles,
// readProfileDb. Each handler reads from AccountContextManager only — no
// live PluginConnectionManager / RegistrationRepository required.
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class AndroidSignalHandlersBatchTest {

  private lateinit var context: Application
  private lateinit var handlers: AndroidSignalHandlers

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    val accountsRoot = java.io.File(context.filesDir, "accounts")
    if (accountsRoot.exists()) accountsRoot.deleteRecursively()
    val markerFile = java.io.File(context.filesDir, "active_account")
    if (markerFile.exists()) markerFile.delete()
    handlers = AndroidSignalHandlers(context)
  }

  private fun seedAccount(aci: String, e164: String, displayName: String = "") {
    AccountContextManager.createAccountDir(context, aci)
    AccountContextManager.saveCredentials(
      context,
      AccountContextManager.AccountCredentials(
        aci = aci,
        pni = "",
        e164 = e164,
        password = "",
        deviceId = 1,
        displayName = displayName
      )
    )
  }

  private fun call(method: String, params: JsonObject? = null): JsonObject = runBlocking {
    handlers.handle(method, params).jsonObject
  }

  @Test
  fun `getDefaultProfile returns null when no active account`() {
    val result = call(SignalMethods.GET_DEFAULT_PROFILE)
    assertThat(result["profile_id"]).isEqualTo(JsonNull)
  }

  @Test
  fun `getDefaultProfile returns active aciHash`() {
    seedAccount("00000000-0000-4000-8000-000000000A01", "+15555550A01")
    val hash = AccountContextManager.aciHash("00000000-0000-4000-8000-000000000A01")
    AccountContextManager.setActiveAccountId(context, hash)
    val result = call(SignalMethods.GET_DEFAULT_PROFILE)
    assertThat(result["profile_id"]!!.jsonPrimitive.content).isEqualTo(hash)
  }

  @Test
  fun `listProfiles enumerates seeded accounts with active marker`() {
    seedAccount("00000000-0000-4000-8000-000000000A01", "+15555550A01", "A")
    seedAccount("00000000-0000-4000-8000-000000000A02", "+15555550A02", "B")
    val activeHash = AccountContextManager.aciHash("00000000-0000-4000-8000-000000000A01")
    AccountContextManager.setActiveAccountId(context, activeHash)

    val result = call(SignalMethods.LIST_PROFILES)
    val profiles = result["profiles"]!!.jsonArray
    assertThat(profiles.size).isEqualTo(2)
    val active = profiles.first { it.jsonObject["profile_id"]!!.jsonPrimitive.content == activeHash }
    assertThat(active.jsonObject["is_active"]!!.jsonPrimitive.boolean).isTrue()
  }

  @Test
  fun `readProfileDb returns Unknown profile when display_name empty`() {
    seedAccount("00000000-0000-4000-8000-000000000B01", "")
    val hash = AccountContextManager.aciHash("00000000-0000-4000-8000-000000000B01")
    val params = buildJsonObject { put("profile_id", hash) }
    val result = call(SignalMethods.READ_PROFILE_DB, params)
    assertThat(result["display_name"]!!.jsonPrimitive.content).isEqualTo("Unknown profile")
  }

  @Test
  fun `readProfileDb returns -32004 for unknown profile`() {
    val params = buildJsonObject { put("profile_id", "deadbeefcafebabe") }
    val result = call(SignalMethods.READ_PROFILE_DB, params)
    val error = result["error"]!!.jsonObject
    assertThat(error["code"]!!.jsonPrimitive.int).isEqualTo(-32004)
  }

  @Test
  fun `getCurrentProfileId returns null when no active account`() {
    val result = call(SignalMethods.GET_CURRENT_PROFILE_ID)
    assertThat(result["profile_id"]).isEqualTo(JsonNull)
  }

  @Test
  fun `getCurrentProfileId returns active aciHash matching getDefaultProfile`() {
    // Per FIX_PLAN_v2 §3.2.b: the donor-only getCurrentProfileId is a
    // body-identical alias of getDefaultProfile (active_account marker),
    // not a SignalStore.account.aci read.
    seedAccount("00000000-0000-4000-8000-000000000F01", "+15555550F01")
    val hash = AccountContextManager.aciHash("00000000-0000-4000-8000-000000000F01")
    AccountContextManager.setActiveAccountId(context, hash)

    val current = call(SignalMethods.GET_CURRENT_PROFILE_ID)
    val default = call(SignalMethods.GET_DEFAULT_PROFILE)
    assertThat(current["profile_id"]!!.jsonPrimitive.content).isEqualTo(hash)
    assertThat(default["profile_id"]!!.jsonPrimitive.content).isEqualTo(hash)
    assertThat(current["profile_id"]).isEqualTo(default["profile_id"])
  }
}
