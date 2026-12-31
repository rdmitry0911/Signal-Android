/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import androidx.test.ext.junit.runners.AndroidJUnit4
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import net.zetetic.database.sqlcipher.SQLiteDatabase
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.ServiceId.ACI
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore
import org.signal.storage.database.DatabaseSecretProvider
import org.signal.storage.database.SqlCipherDatabaseHook
import org.thoughtcrime.securesms.database.SessionTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.messages.MessageDecryptor
import org.thoughtcrime.securesms.messages.protocol.BufferedProtocolStore
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.whispersystems.signalservice.internal.push.CallMessage
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.Envelope
import org.whispersystems.signalservice.internal.push.PushTransportDetails
import org.whispersystems.signalservice.internal.push.TypingMessage
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** With real SQLCipher files: those of a profile whose process was killed, which is how a profile is closed. */
@RunWith(AndroidJUnit4::class)
class EnvelopePreviewTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 0)

  private val context get() = harness.application
  private val alice by lazy { SignalStore.account.requireAci() }
  private val bob = ACI.from(UUID.randomUUID())
  private val bobStore = InMemorySignalProtocolStore(IdentityKeyPair.generate(), 1)
  private val profileId by lazy { AccountContextManager.aciHash(alice.toString()) }
  private val databases by lazy { AccountContextManager.databasesDir(context, profileId) }
  private var timestamp = System.currentTimeMillis()

  @Before
  fun setUp() {
    AccountContextManager.mountedId = "0000000000000000"
    val keys = AppDependencies.protocolStore.aci()
    val signed = keys.loadSignedPreKeys().first()
    val kyber = keys.loadLastResortKyberPreKeys().first()
    val bundle = PreKeyBundle(1, 1, PreKeyBundle.NULL_PRE_KEY_ID, null, signed.id, signed.keyPair.publicKey, signed.signature, keys.identityKeyPair.publicKey, kyber.id, kyber.keyPair.publicKey, kyber.signature)
    SessionBuilder(bobStore, SignalProtocolAddress(alice.toString(), 1), SignalProtocolAddress(bob.toString(), 1)).process(bundle)
  }

  @After
  fun tearDown() {
    AccountContextManager.mountedId = null
    AccountContextManager.deleteTree(AccountContextManager.accountDir(context, profileId))
  }

  private fun encrypt(content: Content): Envelope {
    val message = SessionCipher(bobStore, SignalProtocolAddress(alice.toString(), 1), SignalProtocolAddress(bob.toString(), 1))
      .encrypt(PushTransportDetails().getPaddedMessageBody(content.encode()))
    return Envelope(
      type = Envelope.Type.PREKEY_MESSAGE,
      sourceServiceId = bob.toString(),
      sourceDeviceId = 1,
      destinationServiceId = alice.toString(),
      clientTimestamp = ++timestamp,
      serverTimestamp = timestamp,
      content = message.serialize().toByteString(),
      urgent = true
    )
  }

  private fun import(envelope: Envelope): String {
    val buffer = BufferedProtocolStore.create()
    val result = MessageDecryptor.decrypt(context, buffer, envelope, timestamp)
    buffer.flushToDisk()
    return result.javaClass.simpleName
  }

  /** Copies the open files, as they would stay after the process was killed. */
  private fun close() {
    SignalStore.blockUntilAllWritesFinished()
    AccountContextManager.createAccountDir(context, alice.toString())
    AccountContextManager.saveCredentials(context, AccountContextManager.AccountCredentials(aci = alice.toString(), deviceId = 1))
    context.getDatabasePath(SignalDatabase.DATABASE_NAME).parentFile!!.listFiles()!!
      .filter { it.name.startsWith("signal.db") || it.name.startsWith("signal-key-value.db") }
      .forEach { it.copyTo(File(databases, it.name), overwrite = true) }
  }

  private fun hashes(): Map<String, String> = databases.listFiles()!!.associate { file ->
    file.name to MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) } + ":" + file.lastModified()
  }

  private fun openForWriting(name: String, block: (SQLiteDatabase) -> Unit) {
    val secret = DatabaseSecretProvider.getOrCreateDatabaseSecret(context).asHex()
    SQLiteDatabase.openDatabase(File(databases, name).path, secret, null, SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING, null, SqlCipherDatabaseHook()).use(block)
  }

  private fun kinds(envelopes: List<Envelope>): List<EnvelopeKind?> = EnvelopePreview(context).use { preview -> envelopes.map { preview.kindOf(profileId, it) } }

  @Test
  fun callsAreToldFromMessages_andNoFileOfTheProfileChanges_andTheImportStillWorks() {
    // The session is only in the WAL.
    assertThat(import(encrypt(Content(dataMessage = DataMessage(body = "before", timestamp = timestamp + 1))))).isEqualTo("Success")

    val envelopes = listOf(
      Content(dataMessage = DataMessage(body = "a message", timestamp = timestamp + 1)),
      Content(callMessage = CallMessage(offer = CallMessage.Offer(id = 7, type = CallMessage.Offer.Type.OFFER_AUDIO_CALL, opaque = byteArrayOf(1).toByteString()))),
      Content(callMessage = CallMessage(iceUpdate = listOf(CallMessage.IceUpdate(id = 7, opaque = byteArrayOf(1).toByteString())))),
      Content(typingMessage = TypingMessage(timestamp = timestamp + 4, action = TypingMessage.Action.STARTED)),
      Content(callMessage = CallMessage(hangup = CallMessage.Hangup(id = 7, type = CallMessage.Hangup.Type.HANGUP_NORMAL)))
    ).map { encrypt(it) }
    close()
    assertThat(File(databases, "signal.db-wal").length() > 0).isTrue()

    val before = hashes()
    val kinds = kinds(envelopes)
    assertThat(hashes()).isEqualTo(before)

    val callId = (kinds[1] as EnvelopeKind.CallOffer).callId
    assertThat(kinds).isEqualTo(
      listOf(EnvelopeKind.Message, EnvelopeKind.CallOffer(callId), EnvelopeKind.Silent, EnvelopeKind.Silent, EnvelopeKind.CallEnd(callId, "missed"))
    )
    // Again: nothing is remembered.
    assertThat(kinds(envelopes)).isEqualTo(kinds)
    assertThat(hashes()).isEqualTo(before)

    // The files that the import uses are the same, byte for byte.
    for (name in listOf("signal.db", "signal.db-wal")) {
      assertThat(File(databases, name).readBytes().contentEquals(context.getDatabasePath(name).readBytes())).isTrue()
    }
    assertThat(envelopes.map { import(it) }).isEqualTo(envelopes.map { "Success" })
  }

  @Test
  fun noFileChanges_withoutAWal_orWithAWalThatIsInTheDatabaseAlready() {
    val envelopes = listOf(encrypt(Content(callMessage = CallMessage(offer = CallMessage.Offer(id = 8, type = CallMessage.Offer.Type.OFFER_AUDIO_CALL, opaque = byteArrayOf(1).toByteString())))))

    close()
    openForWriting("signal.db") { it.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { cursor -> cursor.moveToFirst() } }
    close()
    listOf("signal.db", "signal-key-value.db").forEach { name -> openForWriting(name) { it.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor -> cursor.moveToFirst() } } }
    databases.listFiles()!!.filter { it.name.endsWith("-wal") || it.name.endsWith("-shm") }.forEach { it.delete() }

    val before = hashes()
    assertThat(before.keys.any { it.endsWith("-wal") }).isFalse()
    assertThat(kinds(envelopes).single()!!).isInstanceOf(EnvelopeKind.CallOffer::class)
    assertThat(hashes()).isEqualTo(before)

    // An empty WAL.
    listOf("signal.db", "signal-key-value.db").forEach { name ->
      File(databases, "$name-wal").createNewFile()
      File(databases, "$name-shm").writeBytes(ByteArray(32768))
    }
    val withEmptyWal = hashes()
    assertThat(kinds(envelopes).single()!!).isInstanceOf(EnvelopeKind.CallOffer::class)
    assertThat(hashes()).isEqualTo(withEmptyWal)
  }

  @Test
  fun aWriteFails_andWhatCannotBeReadIsNotTold() {
    val envelope = encrypt(Content(dataMessage = DataMessage(body = "a message", timestamp = timestamp + 1)))
    assertThat(kinds(listOf(envelope))).isEqualTo(listOf(null))
    close()
    val before = hashes()

    val secret = DatabaseSecretProvider.getOrCreateDatabaseSecret(context).asHex()
    EnvelopePreview.openReadOnly(File(databases, "signal.db"), secret).use { database ->
      assertFailure { database.execSQL("DELETE FROM ${SessionTable.TABLE_NAME}") }
    }
    val broken = envelope.newBuilder().content(byteArrayOf(1, 2, 3).toByteString()).build()
    assertThat(kinds(listOf(broken, envelope))).isEqualTo(listOf(null, EnvelopeKind.Message))
    assertThat(hashes()).isEqualTo(before)

    AccountContextManager.mountedId = profileId
    assertThat(kinds(listOf(envelope))).isEqualTo(listOf(null))
  }
}
