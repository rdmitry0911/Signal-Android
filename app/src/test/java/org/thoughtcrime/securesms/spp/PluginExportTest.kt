/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.app.Application
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.Base64
import org.signal.libsignal.protocol.IdentityKeyPair
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import java.util.UUID

/** What the host signs with the identity key of the account, and what not. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class PluginExportTest {

  private companion object {
    const val SNAPSHOT = "signal-backup-2027-01-01-00-00-00"
    val CONTENTS = "3507ecf96d546b48".repeat(4)
  }

  @get:Rule
  val signalStore = MockSignalStoreRule()

  private val aci = ACI.from(UUID.randomUUID())
  private val identity = IdentityKeyPair.generate()
  private val account = PluginExport.account(aci, identity)
  private val plugin = CallingPlugin("org.example.plugin", "Plugin", mockk())
  private val backups = PluginBackups(mockk()) { _, _ -> false }

  @Before
  fun setUp() {
    every { signalStore.account.isRegistered } returns true
    every { signalStore.account.requireAci() } returns aci
    every { signalStore.account.aciIdentityKey } returns identity
    export()
  }

  private fun export() = backups.lastExport.set(PluginExport(plugin.id, account, SNAPSHOT, CONTENTS))

  private fun statement(change: Map<String, JsonPrimitive?> = emptyMap(), account: JsonObject = this.account): String {
    val fields = buildJsonObject {
      put("type", "rinq-backup-statement")
      put("version", 1)
      put("account", account)
      put("snapshot", SNAPSHOT)
      put("contents_sha256", CONTENTS)
      put("frames_root", "not checked")
    }
    return JsonObject((fields + change).mapNotNull { (key, value) -> value?.let { key to it } }.toMap()).toString()
  }

  private fun sign(statement: String, caller: CallingPlugin = plugin): String =
    (backups.sign(caller, buildJsonObject { put("statement", statement) }) as JsonObject)["signature"]!!.jsonPrimitive.content

  private fun assertRefused(statement: String, reason: String) {
    assertFailure { sign(statement) }.messageContains(reason)
    sign(statement()) // The refusal did not use up the signature, and nothing else was wrong.
    export()
  }

  @Test
  fun `the signature is that of the account, over the exact text`() {
    val statement = " " + statement() + "\n"
    val signature = Base64.decode(sign(statement))
    assertThat(signature.size).isEqualTo(64)
    val signed = "rinq-backup-statement-v1".toByteArray() + byteArrayOf(0) + statement.toByteArray()
    assertThat(identity.publicKey.publicKey.verifySignature(signed, signature)).isTrue()
    assertThat(Base64.decode(account["identity_key"]!!.jsonPrimitive.content).size).isEqualTo(33)
    assertThat(account["aci"]!!.jsonPrimitive.content).isEqualTo(aci.toString())
  }

  @Test
  fun `one export gives one signature`() {
    sign(statement())
    assertFailure { sign(statement()) }.messageContains("no new backup")
  }

  @Test
  fun `without an export, or after a failed one, nothing is signed`() {
    backups.lastExport.set(null)
    assertFailure { sign(statement()) }.messageContains("no new backup")
  }

  @Test
  fun `another plugin gets no signature`() {
    assertFailure { sign(statement(), CallingPlugin("org.example.other", "Other", mockk())) }.messageContains("no new backup")
    sign(statement())
  }

  @Test
  fun `a statement about something else is refused`() {
    assertRefused(statement(mapOf("type" to JsonPrimitive("other"))), "unknown type")
    assertRefused(statement(mapOf("type" to null)), "unknown type")
    assertRefused(statement(mapOf("version" to JsonPrimitive(2))), "unknown version")
    assertRefused(statement(mapOf("version" to JsonPrimitive("1"))), "unknown version")
    assertRefused(statement(mapOf("snapshot" to JsonPrimitive("signal-backup-2026-01-01-00-00-00"))), "another backup")
    assertRefused(statement(mapOf("contents_sha256" to JsonPrimitive("0".repeat(64)))), "not the exported ones")
    assertRefused(statement(mapOf("contents_sha256" to null)), "not the exported ones")
  }

  @Test
  fun `a statement in another name is refused`() {
    assertRefused(statement(account = PluginExport.account(ACI.from(UUID.randomUUID()), identity)), "another account")
    assertRefused(statement(account = PluginExport.account(aci, IdentityKeyPair.generate())), "another account")
  }

  @Test
  fun `the account of the export must still be open`() {
    every { signalStore.account.requireAci() } returns ACI.from(UUID.randomUUID())
    assertFailure { sign(statement()) }.messageContains("another account")
    every { signalStore.account.isRegistered } returns false
    assertFailure { sign(statement()) }.messageContains("no new backup")
  }

  @Test
  fun `only a short JSON object is signed`() {
    assertRefused("", "not a JSON object")
    assertRefused("rinq-backup-statement", "not a JSON object")
    assertRefused("[1]", "not a JSON object")
    assertRefused("{\"type\":", "not a JSON object")
    assertRefused(statement(mapOf("more" to JsonPrimitive("\uD800"))), "not a text")
    assertRefused(statement(mapOf("more" to JsonPrimitive("x".repeat(16 * 1024)))), "too long")
    // Fewer characters than the limit, but more bytes.
    assertRefused(statement(mapOf("more" to JsonPrimitive("\u20ac".repeat(6 * 1024)))), "too long")
    assertFailure { backups.sign(plugin, buildJsonObject { put("statement", 1) }) }.messageContains("not a text")
    assertFailure { backups.sign(plugin, buildJsonObject { }) }.messageContains("not a text")
  }
}
