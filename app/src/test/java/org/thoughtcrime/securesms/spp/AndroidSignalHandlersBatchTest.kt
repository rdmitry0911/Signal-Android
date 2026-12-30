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
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId
import org.signal.spp.protocol.SignalMethods
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.database.model.databaseprotos.RestoreDecisionState
import org.thoughtcrime.securesms.keyvalue.intendToRestore
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.whispersystems.signalservice.internal.push.Envelope
import java.util.UUID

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
  private val removedDevices = mutableListOf<String>()
  private var removalResult: () -> Boolean = { true }

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    val accountsRoot = java.io.File(context.filesDir, "accounts")
    if (accountsRoot.exists()) accountsRoot.deleteRecursively()
    val markerFile = java.io.File(context.filesDir, "active_account")
    if (markerFile.exists()) markerFile.delete()
    AccountContextManager.mountedId = null
    removedDevices.clear()
    handlers = AndroidSignalHandlers(context) { account ->
      removedDevices += account.aci
      removalResult()
    }
    every { signalStore.account.isLinkedDevice } returns false
  }

  @get:Rule
  val signalStore = MockSignalStoreRule()

  private fun seedAccount(aci: String, e164: String, displayName: String = "", deviceId: Int = 1) {
    AccountContextManager.createAccountDir(context, aci)
    AccountContextManager.saveCredentials(
      context,
      AccountContextManager.AccountCredentials(
        aci = aci,
        pni = "",
        e164 = e164,
        password = "",
        deviceId = deviceId,
        displayName = displayName
      )
    )
  }

  private fun call(method: String, params: JsonObject? = null): JsonObject = runBlocking {
    handlers.handle(method, params).jsonObject
  }

  @Test
  fun `a build that can only be linked does not register a number for a plugin`() {
    assumeTrue(BuildConfig.LINKED_DEVICE_ONLY)
    val asked = java.util.concurrent.atomic.AtomicInteger()
    java.net.ServerSocket(0).use { server ->
      kotlin.concurrent.thread(isDaemon = true) { runCatching { while (true) server.accept().use { asked.incrementAndGet() } } }
      val result = call(
        SignalMethods.REGISTER_ACCOUNT,
        Json.parseToJsonElement(
          """
          {"identity": {"kind": "domain_name", "value": "example.org"}, "clientRuntimeId": "test", "authorization": {"mode": "none"},
           "server": {"kind": "local_signal_server", "baseUrl": "http://127.0.0.1:${server.localPort}", "trustRoot": {"mode": "local_fixture_dev"}}}
          """
        ).jsonObject
      )
      assertThat(result["failureReason"]?.jsonPrimitive?.content).isEqualTo("linked_device_only")
    }
    assertThat(asked.get()).isEqualTo(0)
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

  @Test
  fun `requestBackgroundBudget returns a bounded grant`() {
    val result = call(SignalMethods.REQUEST_BACKGROUND_BUDGET)
    assertThat(result["granted_ms"]!!.jsonPrimitive.content.toLong()).isEqualTo(30_000L)
  }

  // -- MP-005 canonical mounted-profile primitives --

  private val ACI_A = "00000000-0000-4000-8000-000000000A01"
  private val ACI_B = "00000000-0000-4000-8000-000000000B02"
  private val A_HASH get() = AccountContextManager.aciHash(ACI_A)
  private val B_HASH get() = AccountContextManager.aciHash(ACI_B)

  private class RecordingExitScheduler : AndroidSignalHandlers.RemountExitScheduler {
    val recorded = mutableListOf<() -> Unit>()
    override fun scheduleExit(action: () -> Unit) { recorded.add(action) }
  }

  private fun seedABActiveA() {
    seedAccount(ACI_A, "+15555550100", "A")
    seedAccount(ACI_B, "+15555550200", "B")
    AccountContextManager.setActiveAccountId(context, A_HASH)
  }

  @Test
  fun `setDefaultProfile returns ok true on success and updates marker`() {
    seedABActiveA()
    val result = call(SignalMethods.SET_DEFAULT_PROFILE, buildJsonObject { put("profile_id", B_HASH) })
    assertThat(result["ok"]!!.jsonPrimitive.boolean).isTrue()
    assertThat(AccountContextManager.getActiveAccountId(context)).isEqualTo(B_HASH)
    val lastActive = java.io.File(context.filesDir, ".last_active_account")
    assertThat(lastActive.exists()).isTrue()
    assertThat(lastActive.readText()).isEqualTo(A_HASH)
  }

  @Test
  fun `setDefaultProfile returns ok false on unknown profile_id`() {
    seedABActiveA()
    val result = call(SignalMethods.SET_DEFAULT_PROFILE, buildJsonObject { put("profile_id", "00000000_unknown") })
    assertThat(result["ok"]!!.jsonPrimitive.boolean).isFalse()
    assertThat(AccountContextManager.getActiveAccountId(context)).isEqualTo(A_HASH)
  }

  @Test
  fun `setDefaultProfile returns ok false on missing profile_id`() {
    seedABActiveA()
    val result = runBlocking { handlers.handle(SignalMethods.SET_DEFAULT_PROFILE, null).jsonObject }
    assertThat(result["ok"]!!.jsonPrimitive.boolean).isFalse()
  }

  @Test
  fun `setDefaultProfile returns ok false on empty profile_id`() {
    seedABActiveA()
    val result = call(SignalMethods.SET_DEFAULT_PROFILE, buildJsonObject { put("profile_id", "") })
    assertThat(result["ok"]!!.jsonPrimitive.boolean).isFalse()
  }

  @Test
  fun `setDefaultProfile to same target is idempotent ok and does not write last_active`() {
    seedABActiveA()
    val result = call(SignalMethods.SET_DEFAULT_PROFILE, buildJsonObject { put("profile_id", A_HASH) })
    assertThat(result["ok"]!!.jsonPrimitive.boolean).isTrue()
    val lastActive = java.io.File(context.filesDir, ".last_active_account")
    assertThat(lastActive.exists()).isFalse()
  }

  @Test
  fun `remountProfile returns canonical result and schedules exit when target is active`() {
    seedABActiveA()
    AccountContextManager.setActiveAccountId(context, B_HASH)
    val recorder = RecordingExitScheduler()
    handlers.remountExitScheduler = recorder
    val result = call(
      SignalMethods.REMOUNT_PROFILE,
      buildJsonObject {
        put("target_profile_id", B_HASH)
        put("reason", "delete_recovery")
      }
    )
    assertThat(result["restart_required"]!!.jsonPrimitive.boolean).isTrue()
    assertThat(result["initiated"]!!.jsonPrimitive.boolean).isTrue()
    val reasonFile = java.io.File(context.filesDir, ".last_remount_reason")
    assertThat(reasonFile.exists()).isTrue()
    assertThat(reasonFile.readText()).isEqualTo("delete_recovery")
    assertThat(recorder.recorded.size).isEqualTo(1)
  }

  @Test
  fun `remountProfile returns initiated false on target mismatch and does not schedule exit`() {
    seedABActiveA()
    val recorder = RecordingExitScheduler()
    handlers.remountExitScheduler = recorder
    val result = call(SignalMethods.REMOUNT_PROFILE, buildJsonObject { put("target_profile_id", B_HASH) })
    assertThat(result["restart_required"]!!.jsonPrimitive.boolean).isTrue()
    assertThat(result["initiated"]!!.jsonPrimitive.boolean).isFalse()
    assertThat(recorder.recorded.size).isEqualTo(0)
    assertThat(java.io.File(context.filesDir, ".last_remount_reason").exists()).isFalse()
  }

  @Test
  fun `remountProfile returns both false on unknown target_profile_id`() {
    seedABActiveA()
    val recorder = RecordingExitScheduler()
    handlers.remountExitScheduler = recorder
    val result = call(SignalMethods.REMOUNT_PROFILE, buildJsonObject { put("target_profile_id", "00000000_unknown") })
    assertThat(result["restart_required"]!!.jsonPrimitive.boolean).isFalse()
    assertThat(result["initiated"]!!.jsonPrimitive.boolean).isFalse()
    assertThat(recorder.recorded.size).isEqualTo(0)
  }

  @Test
  fun `remountProfile returns both false on missing target_profile_id`() {
    seedABActiveA()
    val recorder = RecordingExitScheduler()
    handlers.remountExitScheduler = recorder
    val result = runBlocking { handlers.handle(SignalMethods.REMOUNT_PROFILE, null).jsonObject }
    assertThat(result["restart_required"]!!.jsonPrimitive.boolean).isFalse()
    assertThat(result["initiated"]!!.jsonPrimitive.boolean).isFalse()
    assertThat(recorder.recorded.size).isEqualTo(0)
  }

  @Test
  fun `remountProfile default reason is manual_switch when reason omitted`() {
    seedABActiveA()
    val recorder = RecordingExitScheduler()
    handlers.remountExitScheduler = recorder
    call(SignalMethods.REMOUNT_PROFILE, buildJsonObject { put("target_profile_id", A_HASH) })
    val reasonFile = java.io.File(context.filesDir, ".last_remount_reason")
    assertThat(reasonFile.exists()).isTrue()
    assertThat(reasonFile.readText()).isEqualTo("manual_switch")
  }

  // -- MP-008 canonical pending-import + shell-state primitives --

  private fun seedPendingEnvelope(aciHash: String, bytes: ByteArray, ts: Long = System.currentTimeMillis()) {
    PendingEnvelopeStore.store(context, aciHash, bytes, ts)
  }

  private fun ledgerLines(aciHash: String): List<String> {
    val ledger = java.io.File(AccountContextManager.accountDir(context, aciHash), "imported_events.txt")
    if (!ledger.exists()) return emptyList()
    return ledger.readLines().filter { it.isNotEmpty() }
  }

  private fun importedFiles(aciHash: String): List<java.io.File> {
    val dir = java.io.File(AccountContextManager.accountDir(context, aciHash), "imported")
    return dir.listFiles()?.toList()?.sortedBy { it.name } ?: emptyList()
  }

  private fun shellStateJson(aciHash: String): org.json.JSONObject? {
    val f = java.io.File(AccountContextManager.accountDir(context, aciHash), "shell_state.json")
    if (!f.exists()) return null
    return org.json.JSONObject(f.readText())
  }

  @Test
  fun `importPendingProfileEvents returns canonical imported and remaining on success`() {
    seedABActiveA()
    seedPendingEnvelope(A_HASH, "envelope-one".toByteArray(), 1L)
    seedPendingEnvelope(A_HASH, "envelope-two".toByteArray(), 2L)
    val result = call(
      SignalMethods.IMPORT_PENDING_PROFILE_EVENTS,
      buildJsonObject { put("profile_id", A_HASH) }
    )
    assertThat(result["imported"]!!.jsonPrimitive.int).isEqualTo(2)
    assertThat(result["remaining"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(PendingEnvelopeStore.getPendingCount(context, A_HASH)).isEqualTo(0)
    assertThat(ledgerLines(A_HASH).size).isEqualTo(2)
    assertThat(importedFiles(A_HASH).size).isEqualTo(2)
  }

  @Test
  fun `importPendingProfileEvents is idempotent on retry`() {
    seedABActiveA()
    seedPendingEnvelope(A_HASH, "envelope-one".toByteArray(), 1L)
    seedPendingEnvelope(A_HASH, "envelope-two".toByteArray(), 2L)
    call(SignalMethods.IMPORT_PENDING_PROFILE_EVENTS, buildJsonObject { put("profile_id", A_HASH) })
    val retry = call(SignalMethods.IMPORT_PENDING_PROFILE_EVENTS, buildJsonObject { put("profile_id", A_HASH) })
    assertThat(retry["imported"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(retry["remaining"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(ledgerLines(A_HASH).size).isEqualTo(2)
    assertThat(importedFiles(A_HASH).size).isEqualTo(2)
  }

  @Test
  fun `importPendingProfileEvents skips duplicate bytes and removes pending file`() {
    seedABActiveA()
    val payload = "envelope-dup".toByteArray()
    seedPendingEnvelope(A_HASH, payload, 1L)
    call(SignalMethods.IMPORT_PENDING_PROFILE_EVENTS, buildJsonObject { put("profile_id", A_HASH) })
    seedPendingEnvelope(A_HASH, payload, 99L)
    assertThat(PendingEnvelopeStore.getPendingCount(context, A_HASH)).isEqualTo(1)
    val result = call(SignalMethods.IMPORT_PENDING_PROFILE_EVENTS, buildJsonObject { put("profile_id", A_HASH) })
    assertThat(result["imported"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(result["remaining"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(PendingEnvelopeStore.getPendingCount(context, A_HASH)).isEqualTo(0)
    assertThat(ledgerLines(A_HASH).size).isEqualTo(1)
    assertThat(importedFiles(A_HASH).size).isEqualTo(1)
  }

  @Test
  fun `a message for a profile without keys is kept`() {
    every { signalStore.account.aci } returns null
    seedABActiveA()
    val message = Envelope(type = Envelope.Type.UNIDENTIFIED_SENDER, serverTimestamp = 5L, content = "x".encodeUtf8()).encode()
    seedPendingEnvelope(A_HASH, message, 1L)

    val result = call(SignalMethods.IMPORT_PENDING_PROFILE_EVENTS, buildJsonObject { put("profile_id", A_HASH) })

    assertThat(result["imported"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(result["remaining"]!!.jsonPrimitive.int).isEqualTo(1)
    assertThat(result["error"]!!.jsonPrimitive.content).isEqualTo("profile_not_registered")
    assertThat(PendingEnvelopeStore.getPendingFiles(context, A_HASH).single().readBytes().contentEquals(message)).isTrue()
    assertThat(ledgerLines(A_HASH).size).isEqualTo(0)
  }

  @Test
  fun `copies of one event are imported once and all removed`() {
    seedABActiveA()
    val payload = "envelope-dup".toByteArray()
    seedPendingEnvelope(A_HASH, payload, 1L)
    seedPendingEnvelope(A_HASH, payload, 2L)
    val result = call(SignalMethods.IMPORT_PENDING_PROFILE_EVENTS, buildJsonObject { put("profile_id", A_HASH) })
    assertThat(result["imported"]!!.jsonPrimitive.int).isEqualTo(1)
    assertThat(result["remaining"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(ledgerLines(A_HASH).size).isEqualTo(1)
  }

  @Test
  fun `an account registered before the plugin is adopted without moving its data`() {
    val aci = ServiceId.ACI.from(UUID.fromString("00000000-0000-4000-8000-000000000c03"))
    every { signalStore.account.aci } returns aci
    every { signalStore.account.isRegistered } returns true
    every { signalStore.account.pni } returns null
    every { signalStore.account.e164 } returns "+15555550300"
    every { signalStore.account.servicePassword } returns "password"
    every { signalStore.account.deviceId } returns 1
    mockkObject(Recipient)
    every { Recipient.self() } returns mockk { every { profileName } returns ProfileName.EMPTY }

    try {
      AccountMigrator.adoptRegisteredAccount(context)
    } finally {
      unmockkObject(Recipient)
    }

    val hash = AccountContextManager.aciHash(aci.toString())
    assertThat(AccountContextManager.getActiveAccountId(context)).isEqualTo(hash)
    assertThat(AccountContextManager.getCredentials(context, hash)!!.e164).isEqualTo("+15555550300")
    // null: the app keeps using its own directories.
    assertThat(AccountContextManager.mount(context) == null).isTrue()
  }

  @Test
  fun `importPendingProfileEvents respects limit`() {
    seedABActiveA()
    seedPendingEnvelope(A_HASH, "env-1".toByteArray(), 1L)
    seedPendingEnvelope(A_HASH, "env-2".toByteArray(), 2L)
    seedPendingEnvelope(A_HASH, "env-3".toByteArray(), 3L)
    val result = call(
      SignalMethods.IMPORT_PENDING_PROFILE_EVENTS,
      buildJsonObject {
        put("profile_id", A_HASH)
        put("limit", 2)
      }
    )
    assertThat(result["imported"]!!.jsonPrimitive.int).isEqualTo(2)
    assertThat(result["remaining"]!!.jsonPrimitive.int).isEqualTo(1)
    assertThat(ledgerLines(A_HASH).size).isEqualTo(2)
    assertThat(PendingEnvelopeStore.getPendingCount(context, A_HASH)).isEqualTo(1)
  }

  @Test
  fun `nothing is imported before the backup that would delete it`() {
    seedABActiveA()
    seedPendingEnvelope(A_HASH, "env-1".toByteArray(), 1L)
    every { signalStore.account.isLinkedDevice } returns true
    every { signalStore.registration.isRegistrationComplete } returns false
    every { signalStore.registration.restoreDecisionState } returns RestoreDecisionState.intendToRestore(hasOldDevice = false, fromRemote = false, fromLocalV2 = true)
    val result = call(SignalMethods.IMPORT_PENDING_PROFILE_EVENTS, buildJsonObject { put("profile_id", A_HASH) })
    assertThat(result["imported"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(result["remaining"]!!.jsonPrimitive.int).isEqualTo(1)
    assertThat(PendingEnvelopeStore.getPendingCount(context, A_HASH)).isEqualTo(1)
  }

  @Test
  fun `importPendingProfileEvents returns zero on unknown profile_id`() {
    seedABActiveA()
    val result = call(
      SignalMethods.IMPORT_PENDING_PROFILE_EVENTS,
      buildJsonObject { put("profile_id", "00000000_unknown") }
    )
    assertThat(result["imported"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(result["remaining"]!!.jsonPrimitive.int).isEqualTo(0)
  }

  @Test
  fun `importPendingProfileEvents returns zero on missing profile_id`() {
    seedABActiveA()
    val result = runBlocking { handlers.handle(SignalMethods.IMPORT_PENDING_PROFILE_EVENTS, null).jsonObject }
    assertThat(result["imported"]!!.jsonPrimitive.int).isEqualTo(0)
    assertThat(result["remaining"]!!.jsonPrimitive.int).isEqualTo(0)
  }

  @Test
  fun `updateShellState returns updated true on success`() {
    seedABActiveA()
    val result = call(
      SignalMethods.UPDATE_SHELL_STATE,
      buildJsonObject {
        put("profile_id", A_HASH)
        put("unread_count", 0)
        put("last_message", JsonNull)
        put("ringing", false)
      }
    )
    assertThat(result["updated"]!!.jsonPrimitive.boolean).isTrue()
    val json = shellStateJson(A_HASH)
    assertThat(json).isNotNull()
    assertThat(json!!.optInt("unread_count", -1)).isEqualTo(0)
    assertThat(json.has("last_message")).isTrue()
    assertThat(json.isNull("last_message")).isTrue()
    assertThat(json.optBoolean("ringing", true)).isFalse()
  }

  @Test
  fun `updateShellState returns updated false on unknown profile_id`() {
    seedABActiveA()
    val result = call(
      SignalMethods.UPDATE_SHELL_STATE,
      buildJsonObject { put("profile_id", "00000000_unknown") }
    )
    assertThat(result["updated"]!!.jsonPrimitive.boolean).isFalse()
  }

  @Test
  fun `updateShellState returns updated false on missing profile_id`() {
    seedABActiveA()
    val result = runBlocking { handlers.handle(SignalMethods.UPDATE_SHELL_STATE, null).jsonObject }
    assertThat(result["updated"]!!.jsonPrimitive.boolean).isFalse()
  }

  @Test
  fun `updateShellState merges partial updates`() {
    seedABActiveA()
    call(
      SignalMethods.UPDATE_SHELL_STATE,
      buildJsonObject {
        put("profile_id", A_HASH)
        put("unread_count", 7)
        put("ringing", true)
      }
    )
    val result = call(
      SignalMethods.UPDATE_SHELL_STATE,
      buildJsonObject {
        put("profile_id", A_HASH)
        put("unread_count", 5)
      }
    )
    assertThat(result["updated"]!!.jsonPrimitive.boolean).isTrue()
    val json = shellStateJson(A_HASH)
    assertThat(json).isNotNull()
    assertThat(json!!.optInt("unread_count", -1)).isEqualTo(5)
    assertThat(json.optBoolean("ringing", false)).isTrue()
  }

  // -- deleteProfile --

  private fun delete(profileId: String?): Boolean = try {
    call(SignalMethods.DELETE_PROFILE, buildJsonObject { put("profile_id", profileId) })["deleted"]!!.jsonPrimitive.boolean
  } catch (_: IllegalArgumentException) {
    false
  }

  @Test
  fun `deleteProfile removes the whole directory of a profile that is not open`() {
    seedABActiveA()
    seedPendingEnvelope(B_HASH, "envelope".toByteArray())
    AccountContextManager.mount(context)
    AccountContextManager.lastActiveAccountFile(context).writeText(B_HASH)

    assertThat(delete(B_HASH)).isTrue()

    assertThat(AccountContextManager.lastActiveAccountFile(context).exists()).isFalse()
    val root = java.io.File(context.filesDir, "accounts")
    assertThat(root.walk().none { B_HASH in it.path }).isTrue()
    assertThat(AccountContextManager.listAccounts(context).map { AccountContextManager.aciHash(it.aci) }).isEqualTo(listOf(A_HASH))
    assertThat(delete(B_HASH)).isFalse()
  }

  @Test
  fun `deleteProfile removes a linked device from the account, and deletes the profile also when that fails`() {
    val results = listOf<() -> Boolean>({ true }, { false }, { throw java.io.IOException("no network") }).map { result ->
      seedAccount(ACI_A, "+15555550100", "A")
      seedAccount(ACI_B, "+15555550200", "B", deviceId = 2)
      AccountContextManager.setActiveAccountId(context, A_HASH)
      removalResult = result
      val answer = call(SignalMethods.DELETE_PROFILE, buildJsonObject { put("profile_id", B_HASH) })
      assertThat(answer["deleted"]!!.jsonPrimitive.boolean).isTrue()
      assertThat(AccountContextManager.accountDir(context, B_HASH).exists()).isFalse()
      answer["device_removed"]!!.jsonPrimitive.boolean
    }
    assertThat(results).isEqualTo(listOf(true, false, false))
    assertThat(removedDevices).isEqualTo(listOf(ACI_B, ACI_B, ACI_B))
  }

  @Test
  fun `deleteProfile does not ask the server for a profile that it does not delete, or that is a phone`() {
    seedAccount(ACI_A, "+15555550100", "A", deviceId = 2)
    seedAccount(ACI_B, "+15555550200", "B", deviceId = 1)
    AccountContextManager.setActiveAccountId(context, A_HASH)

    assertThat(delete(A_HASH)).isFalse()
    val answer = call(SignalMethods.DELETE_PROFILE, buildJsonObject { put("profile_id", B_HASH) })
    assertThat("device_removed" in answer).isFalse()
    assertThat(removedDevices).isEqualTo(emptyList<String>())
  }

  @Test
  fun `deleteProfile refuses the open profile and the one that opens next`() {
    seedABActiveA()
    AccountContextManager.mount(context)
    assertThat(delete(A_HASH)).isFalse()

    AccountContextManager.setActiveAccountId(context, B_HASH)
    assertThat(delete(A_HASH)).isFalse()
    assertThat(delete(B_HASH)).isFalse()
    assertThat(AccountContextManager.listAccounts(context).size).isEqualTo(2)
  }

  @Test
  fun `deleteProfile refuses the account of the app itself`() {
    seedABActiveA()
    AccountContextManager.setUsesStandardLocation(context, B_HASH)
    assertThat(delete(B_HASH)).isFalse()
    assertThat(AccountContextManager.getCredentials(context, B_HASH)).isNotNull()
  }

  @Test
  fun `deleteProfile does not leave the accounts directory`() {
    seedABActiveA()
    val outside = java.io.File(context.filesDir, "outside").apply { mkdirs() }
    val file = java.io.File(outside, "file").apply { writeText("x") }

    for (id in listOf(null, "", ".", "..", "../outside", "accounts", outside.absolutePath)) {
      assertThat(delete(id)).isFalse()
    }

    // A link in place of a profile, and a link inside of one.
    val accounts = java.io.File(context.filesDir, "accounts")
    java.nio.file.Files.createSymbolicLink(java.io.File(accounts, "0123456789abcdef").toPath(), outside.toPath())
    assertThat(delete("0123456789abcdef")).isFalse()
    java.nio.file.Files.createSymbolicLink(java.io.File(accounts, "$B_HASH/link").toPath(), outside.toPath())
    assertThat(delete(B_HASH)).isTrue()

    assertThat(file.exists()).isTrue()
    outside.deleteRecursively()
  }

  @Test
  fun `an interrupted deletion is finished at the next start`() {
    seedABActiveA()
    val accounts = java.io.File(context.filesDir, "accounts")
    val rest = java.io.File(accounts, ".deleted/$B_HASH-1").apply { mkdirs() }
    java.io.File(rest, "credentials.json").writeText("{}")

    AccountContextManager.finishDeletions(context)

    assertThat(java.io.File(accounts, ".deleted").exists()).isFalse()
    assertThat(AccountContextManager.listAccounts(context).size).isEqualTo(2)
  }

  @Test
  fun `the copy of the drain is removed once its event is imported, not before`() {
    seedABActiveA()
    val consumed = java.io.File(AccountContextManager.accountDir(context, A_HASH), "inbound_transport_queue_consumed").apply { mkdirs() }
    java.io.File(consumed, "1.bin").writeText("envelope-one")
    java.io.File(consumed, "2.bin").writeText("envelope-two")
    seedPendingEnvelope(A_HASH, "envelope-one".toByteArray(), 1L)

    call(SignalMethods.IMPORT_PENDING_PROFILE_EVENTS, buildJsonObject { put("profile_id", A_HASH) })

    assertThat(consumed.list()!!.toList()).isEqualTo(listOf("2.bin"))
  }
}
