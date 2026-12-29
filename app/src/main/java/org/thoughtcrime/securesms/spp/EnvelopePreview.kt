/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import android.net.Uri
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.signal.core.models.ServiceId
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.Base64
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.thoughtcrime.securesms.crypto.DatabaseSecretProvider
import org.thoughtcrime.securesms.crypto.SealedSenderAccessUtil
import org.thoughtcrime.securesms.database.KeyValueDatabase
import org.thoughtcrime.securesms.database.KyberPreKeyTable
import org.thoughtcrime.securesms.database.OneTimePreKeyTable
import org.thoughtcrime.securesms.database.SessionTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.SignedPreKeyTable
import org.thoughtcrime.securesms.database.SqlCipherDatabaseHook
import org.thoughtcrime.securesms.keyvalue.AccountValues
import org.whispersystems.signalservice.api.SignalServiceAccountDataStore
import org.whispersystems.signalservice.api.SignalSessionLock
import org.whispersystems.signalservice.api.crypto.SignalServiceCipher
import org.whispersystems.signalservice.api.push.SignalServiceAddress
import org.whispersystems.signalservice.internal.push.CallMessage.Hangup
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.Envelope
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest

/** What an envelope is about. Calls have the hash of an id that all envelopes of a call share. */
internal sealed interface EnvelopeKind {
  data object Message : EnvelopeKind

  /** A receipt, typing, or a part of a call that the user need not know about. */
  data object Silent : EnvelopeKind

  data class CallOffer(val callId: String) : EnvelopeKind

  data class CallEnd(val callId: String, val state: String) : EnvelopeKind
}

/**
 * Tells calls from messages for a profile that is not open: the envelope itself does not say what it is.
 *
 * It decrypts in memory. The files of the profile are opened read-only and what the decryption changes is
 * thrown away, so the import decrypts the same envelopes again when the user opens the profile. Only an
 * [EnvelopeKind] leaves this class: no key, content or name, neither to the caller nor to the log.
 */
internal class EnvelopePreview(private val context: Context) : Closeable {

  private val profiles = HashMap<String, Profile?>()

  /**
   * To be called in the order of arrival.
   *
   * @return null if it cannot be told, for example because the profile was never opened
   */
  fun kindOf(profileId: String, envelope: Envelope): EnvelopeKind? {
    if (profileId !in profiles) profiles[profileId] = quietly { open(profileId) }
    return profiles[profileId]?.let { profile -> quietly { profile.kindOf(envelope) } }
  }

  override fun close() = profiles.values.forEach { it?.close() }

  private fun open(profileId: String): Profile {
    val mounted = checkNotNull(AccountContextManager.mountedId)
    check(profileId != mounted && profileId != AccountContextManager.getActiveAccountId(context))
    val directory = AccountContextManager.databasesDir(context, profileId)
    val database = File(directory, SignalDatabase.DATABASE_NAME)
    check(database.exists())
    val credentials = AccountContextManager.getCredentials(context, profileId)!!
    val aci = ACI.parseOrThrow(credentials.aci)
    val secret = DatabaseSecretProvider.getOrCreateDatabaseSecret(context).asString()

    val keys = openReadOnly(File(directory, KeyValueDatabase.DATABASE_NAME), secret).use { keyValues ->
      IdentityKeyPair(
        IdentityKey(keyValues.blob("SELECT value FROM key_value WHERE key = ?", AccountValues.KEY_ACI_IDENTITY_PUBLIC_KEY)!!),
        ECPrivateKey(keyValues.blob("SELECT value FROM key_value WHERE key = ?", AccountValues.KEY_ACI_IDENTITY_PRIVATE_KEY)!!)
      )
    }
    return Profile(credentials, aci, ReadOnlyStore(openReadOnly(database, secret), aci, keys))
  }

  private class Profile(private val credentials: AccountContextManager.AccountCredentials, private val aci: ACI, private val store: ReadOnlyStore) : Closeable by store {
    private val cipher = SignalServiceCipher(
      SignalServiceAddress(aci, credentials.e164.ifEmpty { null }),
      credentials.deviceId,
      store,
      // Not the lock of the open profile: these sessions belong to this object.
      SignalSessionLock { SignalSessionLock.Lock { } },
      SealedSenderAccessUtil.getCertificateValidator()
    )

    fun kindOf(envelope: Envelope): EnvelopeKind {
      check(ServiceId.parseOrNull(envelope.destinationServiceId, envelope.destinationServiceIdBinary) == aci)
      val result = cipher.decrypt(envelope, envelope.serverTimestamp ?: 0)!!
      return kindOf(result.metadata.sourceServiceId, result.content, credentials.deviceId)
    }
  }

  companion object {
    private val decrypting = ThreadLocal<Boolean>()

    private val unexpected = Proxy.newProxyInstance(SignalServiceAccountDataStore::class.java.classLoader, arrayOf(SignalServiceAccountDataStore::class.java)) { _, method, _ ->
      throw UnsupportedOperationException(method.name)
    } as SignalServiceAccountDataStore

    /** libsignal logs addresses and public keys of a sender when something fails. */
    @JvmStatic
    fun isDecrypting(): Boolean = decrypting.get() == true

    private fun <T> quietly(block: () -> T): T? {
      decrypting.set(true)
      return try {
        block()
      } catch (_: Exception) {
        null
      } finally {
        decrypting.remove()
      }
    }

    /**
     * SQLite writes to files beside a database that is only read: it repairs the index of the WAL, or
     * creates a WAL. With these parameters it does not. Only without a WAL the database may be "immutable",
     * because SQLite then ignores the WAL and the newest sessions in it.
     */
    fun openReadOnly(file: File, secret: String): SQLiteDatabase {
      val parameter = if (File("${file.path}-wal").exists()) "readonly_shm=1" else "immutable=1"
      // The default error handler deletes a damaged database.
      return SQLiteDatabase.openDatabase("${Uri.fromFile(file)}?$parameter", secret, null, SQLiteDatabase.OPEN_READONLY, { _, e -> throw e }, SqlCipherDatabaseHook())
    }

    private fun SQLiteDatabase.blob(query: String, vararg args: Any): ByteArray? =
      rawQuery(query, *args).use { if (it.moveToFirst()) it.getBlob(0) else null }

    fun kindOf(sender: ServiceId, content: Content, deviceId: Int): EnvelopeKind {
      val call = content.callMessage
      val offer = call?.offer?.id
      val hangup = call?.hangup
      val hangupId = hangup?.id
      val receiver = call?.destinationDeviceId
      return when {
        receiver != null && receiver != deviceId -> EnvelopeKind.Silent
        offer != null -> EnvelopeKind.CallOffer(callId(sender, offer))
        hangupId != null -> EnvelopeKind.CallEnd(
          callId(sender, hangupId),
          when (hangup.type) {
            Hangup.Type.HANGUP_ACCEPTED -> "answered_elsewhere"
            Hangup.Type.HANGUP_DECLINED -> "ended"
            else -> "missed"
          }
        )
        // A call in a group. Only RingRTC can read it.
        call?.opaque != null -> EnvelopeKind.Message
        call != null || content.receiptMessage != null || content.typingMessage != null -> EnvelopeKind.Silent
        else -> EnvelopeKind.Message
      }
    }

    private fun callId(sender: ServiceId, id: Long): String =
      MessageDigest.getInstance("SHA-256").digest("$sender:$id".toByteArray()).take(16).joinToString("") { "%02x".format(it) }
  }

  /**
   * The keys of the profile. Changed sessions are kept in memory, as the next envelope can need them. What
   * is not expected here fails, and the envelope counts as one that cannot be decrypted.
   */
  private class ReadOnlyStore(
    private val database: SQLiteDatabase,
    private val aci: ACI,
    private val keys: IdentityKeyPair
  ) : SignalServiceAccountDataStore by unexpected, Closeable by database {

    private val sessions = HashMap<SignalProtocolAddress, SessionRecord>()

    override fun getIdentityKeyPair() = keys

    // It only gets into a new session, and that is thrown away.
    override fun getLocalRegistrationId() = 0
    override fun isTrustedIdentity(address: SignalProtocolAddress, key: IdentityKey, direction: IdentityKeyStore.Direction) = true
    override fun saveIdentity(address: SignalProtocolAddress, key: IdentityKey) = IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED

    override fun loadSession(address: SignalProtocolAddress): SessionRecord = sessions.getOrPut(address) {
      database.blob(
        "SELECT ${SessionTable.RECORD} FROM ${SessionTable.TABLE_NAME} WHERE ${SessionTable.ACCOUNT_ID} = ? AND ${SessionTable.ADDRESS} = ? AND ${SessionTable.DEVICE} = ?",
        aci.toString(),
        address.name,
        address.deviceId
      )?.let { SessionRecord(it) } ?: SessionRecord()
    }

    override fun containsSession(address: SignalProtocolAddress) = loadSession(address).hasSenderChain()

    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) {
      sessions[address] = record
    }

    override fun loadPreKey(id: Int): PreKeyRecord =
      database.rawQuery(
        "SELECT ${OneTimePreKeyTable.PUBLIC_KEY}, ${OneTimePreKeyTable.PRIVATE_KEY} FROM ${OneTimePreKeyTable.TABLE_NAME} WHERE ${OneTimePreKeyTable.ACCOUNT_ID} = ? AND ${OneTimePreKeyTable.KEY_ID} = ?",
        aci.toString(),
        id
      ).use {
        if (!it.moveToFirst()) throw InvalidKeyIdException("no such key")
        PreKeyRecord(id, ECKeyPair(ECPublicKey(Base64.decode(it.getString(0))), ECPrivateKey(Base64.decode(it.getString(1)))))
      }

    override fun removePreKey(id: Int) = Unit

    override fun loadSignedPreKey(id: Int): SignedPreKeyRecord =
      database.rawQuery(
        "SELECT ${SignedPreKeyTable.PUBLIC_KEY}, ${SignedPreKeyTable.PRIVATE_KEY}, ${SignedPreKeyTable.SIGNATURE}, ${SignedPreKeyTable.TIMESTAMP} FROM ${SignedPreKeyTable.TABLE_NAME} WHERE ${SignedPreKeyTable.ACCOUNT_ID} = ? AND ${SignedPreKeyTable.KEY_ID} = ?",
        aci.toString(),
        id
      ).use {
        if (!it.moveToFirst()) throw InvalidKeyIdException("no such key")
        SignedPreKeyRecord(id, it.getLong(3), ECKeyPair(ECPublicKey(Base64.decode(it.getString(0))), ECPrivateKey(Base64.decode(it.getString(1)))), Base64.decode(it.getString(2)))
      }

    override fun loadKyberPreKey(id: Int): KyberPreKeyRecord =
      database.blob(
        "SELECT ${KyberPreKeyTable.SERIALIZED} FROM ${KyberPreKeyTable.TABLE_NAME} WHERE ${KyberPreKeyTable.ACCOUNT_ID} = ? AND ${KyberPreKeyTable.KEY_ID} = ?",
        aci.toString(),
        id
      )?.let { KyberPreKeyRecord(it) } ?: throw InvalidKeyIdException("no such key")

    override fun markKyberPreKeyUsed(id: Int, signedPreKeyId: Int, baseKey: ECPublicKey) = Unit
    override fun clearSenderKeySharedWith(addresses: Collection<SignalProtocolAddress>) = Unit
  }
}
