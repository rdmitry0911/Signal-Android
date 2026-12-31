/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.ByteString.Companion.toByteString
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.Base64
import org.signal.libsignal.protocol.IdentityKeyPair
import java.security.MessageDigest

/** The files of an export with their SHA-256, in the format of sha256sum. Paths start with `SignalBackups/`. */
internal class BackupContents {
  private val lines = mutableListOf<Pair<String, String>>()

  fun add(path: String, sha256: ByteArray) {
    lines += path to "${sha256.toByteString().hex()}  $path\n"
  }

  /** The names of a backup are ASCII, so this is also the order of their bytes. */
  fun text(): String = lines.sortedBy { it.first }.joinToString("") { it.second }

  fun sha256(): String = MessageDigest.getInstance("SHA-256").digest(text().toByteArray()).toByteString().hex()
}

/**
 * What a plugin got with its last export. It may have one statement about that export signed with the
 * identity key of the account.
 */
internal class PluginExport(val pluginId: String, val account: JsonObject, private val snapshot: String, private val contentsSha256: String) {

  companion object {
    private const val TYPE = "rinq-backup-statement"
    private const val VERSION = "1"
    private const val MAX_SIZE = 16 * 1024
    private val DOMAIN = "rinq-backup-statement-v1".toByteArray() + 0

    /** How the account is named to a plugin. */
    fun account(aci: ACI, identity: IdentityKeyPair): JsonObject = buildJsonObject {
      put("aci", aci.toString())
      put("identity_key", Base64.encodeUrlSafeWithoutPadding(identity.publicKey.serialize()))
    }
  }

  /**
   * @param current the account that is open now
   * @throws IllegalArgumentException if [statement] is not about this export
   */
  fun sign(statement: String, current: JsonObject, identity: IdentityKeyPair): String {
    require(statement.length <= MAX_SIZE) { "statement: too long" }
    val bytes = try {
      statement.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
      throw IllegalArgumentException("statement: not a text")
    }
    require(bytes.size <= MAX_SIZE) { "statement: too long" }
    val fields = try {
      Json.parseToJsonElement(statement) as? JsonObject
    } catch (_: SerializationException) {
      null
    }
    requireNotNull(fields) { "statement: not a JSON object" }
    require(fields["type"] == JsonPrimitive(TYPE)) { "statement: unknown type" }
    require((fields["version"] as? JsonPrimitive)?.let { !it.isString && it.content == VERSION } == true) { "statement: unknown version" }
    require(fields["account"] == account && account == current) { "statement: another account" }
    require(fields["snapshot"] == JsonPrimitive(snapshot)) { "statement: another backup" }
    require(fields["contents_sha256"] == JsonPrimitive(contentsSha256)) { "statement: the files are not the exported ones" }
    return Base64.encodeUrlSafeWithoutPadding(identity.privateKey.calculateSignature(DOMAIN + bytes))
  }
}
