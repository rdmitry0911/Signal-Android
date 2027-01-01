/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.json.JSONException
import org.json.JSONObject
import org.signal.core.models.AccountEntropyPool
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.backup.MessageBackupKey
import org.signal.core.util.crypto.KeyStoreHelper
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.NewAccount
import org.signal.storage.keyvalue.intendToRestore
import org.signal.storage.keyvalue.isWantingNewLocalBackupRestore
import org.signal.storage.protos.LocalRegistrationMetadata
import org.signal.storage.protos.RestoreDecisionState
import org.thoughtcrime.securesms.crypto.storage.PreKeyMetadataStore
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobs.PreKeysSyncJob
import org.thoughtcrime.securesms.jobs.RefreshOwnProfileJob
import org.thoughtcrime.securesms.jobs.RotateCertificateJob
import org.thoughtcrime.securesms.jobs.StorageSyncJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.registration.data.RegistrationRepository
import org.thoughtcrime.securesms.service.RotateSignedPreKeyListener
import java.io.File
import java.security.SecureRandom

/**
 * The registration of a newly linked profile. The database of a profile can only be opened while the
 * profile is mounted, so the keys wait in a sealed file in its directory. The first mount moves them
 * into the profile's own database, before anything else uses it. Until then the profile that is
 * mounted now is not touched.
 */
object PendingLinkedProfile {

  private val TAG = Log.tag(PendingLinkedProfile::class)

  private const val FILE_NAME = "pending_registration"
  private const val MAX_ATTEMPTS = 3

  private fun file(context: Context, aciHash: String) = File(AccountContextManager.accountDir(context, aciHash), FILE_NAME)

  /**
   * Makes the linked profile available. The keys are written first: once the credentials are visible,
   * the profile is complete.
   */
  fun save(context: Context, metadata: LocalRegistrationMetadata, registrationId: Int, pniRegistrationId: Int, authCredentialSalt: ByteString? = null): String {
    val aciHash = AccountContextManager.aciHash(metadata.aci)
    AccountContextManager.createAccountDir(context, metadata.aci)

    val json = JSONObject()
      .put("metadata", metadata.encode().toByteString().base64())
      .put("registration_id", registrationId)
      .put("pni_registration_id", pniRegistrationId)
      .put("auth_credential_salt", authCredentialSalt?.base64())
    val sealed = KeyStoreHelper.seal(json.toString().toByteArray()).serialize()
    AccountContextManager.writeDurably(file(context, aciHash), sealed.toByteArray())

    saveCredentials(context, metadata)
    return aciHash
  }

  private fun saveCredentials(context: Context, metadata: LocalRegistrationMetadata) {
    AccountContextManager.saveCredentials(
      context,
      AccountContextManager.AccountCredentials(
        aci = metadata.aci,
        pni = metadata.pni,
        e164 = metadata.e164,
        password = metadata.servicePassword,
        deviceId = metadata.linkedDeviceInfo?.deviceId ?: 1,
        displayName = metadata.e164
      )
    )
  }

  /** True until the profile is opened for the first time. */
  fun isWaiting(context: Context, aciHash: String): Boolean = file(context, aciHash).exists()

  /** What opens the backups of a profile that was not opened yet. */
  fun backupKey(context: Context, aciHash: String): Pair<MessageBackupKey, ACI> {
    val metadata = read(context, aciHash).metadata
    val key = metadata.linkedDeviceInfo?.accountEntropyPool ?: throw IllegalStateException("The phone did not send the backup key of this account. Nothing was imported.")
    return AccountEntropyPool(key).deriveMessageBackupKey() to ACI.parseOrThrow(metadata.aci)
  }

  /** Profiles that were linked, but not opened yet. Completes one whose linking was interrupted by a crash. */
  fun list(context: Context): List<AccountContextManager.AccountCredentials> {
    val dirs = File(context.filesDir, "accounts").listFiles()?.filter { File(it, FILE_NAME).exists() } ?: emptyList()
    return dirs.mapNotNull { dir ->
      try {
        if (AccountContextManager.getCredentials(context, dir.name) == null) {
          Log.w(TAG, "Completing the interrupted linking of ${dir.name}")
          saveCredentials(context, read(context, dir.name).metadata)
        }
        AccountContextManager.getCredentials(context, dir.name)
      } catch (e: Exception) {
        Log.w(TAG, "Failed to read the registration of ${dir.name}", e)
        null
      }
    }
  }

  private class Registration(val metadata: LocalRegistrationMetadata, val registrationId: Int, val pniRegistrationId: Int, val authCredentialSalt: ByteString?)

  private fun read(context: Context, aciHash: String): Registration {
    val sealed = KeyStoreHelper.SealedData.fromString(file(context, aciHash).readText())
    val json = try {
      JSONObject(String(KeyStoreHelper.unseal(sealed)))
    } catch (_: JSONException) {
      throw IllegalStateException("The registration is damaged") // the other exception has the keys in its message
    }
    return Registration(
      metadata = LocalRegistrationMetadata.ADAPTER.decode(json.getString("metadata").decodeBase64()!!),
      registrationId = json.getInt("registration_id"),
      pniRegistrationId = json.getInt("pni_registration_id"),
      authCredentialSalt = json.optString("auth_credential_salt").takeIf { it.isNotEmpty() }?.decodeBase64()
    )
  }

  /**
   * Called on every start, after the stores of the mounted profile are open and before jobs, migrations
   * and message retrieval. Repeats the whole step if an earlier attempt was interrupted.
   */
  @JvmStatic
  fun finishIfPending(context: Context) {
    val aciHash = AccountContextManager.getActiveAccountId(context) ?: return
    val file = file(context, aciHash)
    if (!file.exists()) return

    val attemptsFile = File(file.parentFile, "$FILE_NAME.attempts")
    val attempt = (attemptsFile.takeIf { it.exists() }?.readText()?.toIntOrNull() ?: 0) + 1
    if (attempt > MAX_ATTEMPTS) {
      Log.w(TAG, "Giving up on the registration of $aciHash")
      file.renameTo(File(file.parentFile, "$FILE_NAME.failed"))
      attemptsFile.delete()
      return
    }
    AccountContextManager.writeDurably(attemptsFile, attempt.toString().toByteArray())

    try {
      finish(context, read(context, aciHash))
    } catch (e: Exception) {
      Log.w(TAG, "Failed to finish the registration of $aciHash, attempt $attempt", e)
      return
    }

    file.delete()
    attemptsFile.delete()
    Log.i(TAG, "Linked profile $aciHash is registered")
  }

  private fun finish(context: Context, registration: Registration) {
    if (SignalStore.account.aci == null) {
      // The part of AppInitialization.onFirstEverAppLaunch() that is stored per profile.
      AppDependencies.megaphoneRepository.onFirstEverAppLaunch()
      SignalStore.onFirstEverAppLaunch()
    }

    SignalStore.account.registrationId = registration.registrationId
    SignalStore.account.pniRegistrationId = registration.pniRegistrationId
    RegistrationRepository.persistRegistration(context, registration.metadata)
    SignalStore.account.isMultiDevice = true
    registration.authCredentialSalt?.let { SignalStore.account.authCredentialSalt = it.toByteArray() }

    SignalStore.onboarding.clearAll()
    PreKeysSyncJob.enqueue()

    if (StagedBackup.isReady(context, AccountContextManager.aciHash(registration.metadata.aci))) {
      // The import replaces the whole database. This state makes Signal wait with new messages, and
      // PassphraseRequiredActivity shows RestoreLocalBackupActivity.
      SignalStore.registration.restoreDecisionState = RestoreDecisionState.intendToRestore(hasOldDevice = false, fromRemote = false, fromLocalV2 = true)
    } else {
      complete(context, RestoreDecisionState.NewAccount)
    }
    SignalStore.blockUntilAllWritesFinished()
  }

  /** True if the open profile waits for the import of a [StagedBackup]. Otherwise only a phone restores a local backup. */
  @JvmStatic
  fun isWaitingForImport(): Boolean = SignalStore.account.isLinkedDevice && !SignalStore.registration.isRegistrationComplete && SignalStore.registration.restoreDecisionState.isWantingNewLocalBackupRestore

  /** From here on the profile works like any other. */
  fun complete(context: Context, decision: RestoreDecisionState) {
    SignalStore.registration.restoreDecisionState = decision
    SignalStore.registration.markRegistrationComplete()

    // The settings of the account on the phone are newer than an imported backup. The profile job does nothing before the first sync.
    AppDependencies.jobManager.startChain(StorageSyncJob.forRemoteChange()).then(RefreshOwnProfileJob()).enqueue()
    AppDependencies.jobManager.add(RotateCertificateJob())
    RotateSignedPreKeyListener.schedule(context)
  }

  /** Key ids for a profile whose own store is not open. */
  class NewPreKeyIds : PreKeyMetadataStore {
    override var nextSignedPreKeyId: Int = randomId()
    override var activeSignedPreKeyId: Int = -1
    override var isSignedPreKeyRegistered: Boolean = false
    override var lastSignedPreKeyRotationTime: Long = 0
    override var nextEcOneTimePreKeyId: Int = randomId()
    override var nextKyberPreKeyId: Int = randomId()
    override var lastResortKyberPreKeyId: Int = -1
    override var lastResortKyberPreKeyRotationTime: Long = 0

    private fun randomId(): Int = SecureRandom().nextInt(org.signal.libsignal.protocol.util.Medium.MAX_VALUE)
  }
}
