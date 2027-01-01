package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.Util
import org.signal.core.util.logging.Log
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.util.KeyHelper
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.protocol.PluginMethods
import org.signal.storage.protos.LinkedDeviceInfo
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.gcm.FcmUtil
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.registration.data.LocalRegistrationMetadataUtil
import org.thoughtcrime.securesms.registration.data.RegistrationData
import org.thoughtcrime.securesms.registration.data.RegistrationRepository
import org.thoughtcrime.securesms.service.InactiveAccountFetchListener
import org.whispersystems.signalservice.api.provisioning.ProvisioningSocket
import org.whispersystems.signalservice.internal.crypto.SecondaryProvisioningCipher
import org.whispersystems.signalservice.internal.push.ProvisionMessage
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * Orchestrates the device-linking flow programmatically.
 *
 * Flow:
 * 1. Plugin calls signal/linkDevice
 * 2. We start ProvisioningSocket, wait for QR URL
 * 3. Return QR URL to plugin immediately
 * 4. Plugin displays QR to user
 * 5. User scans QR on primary device
 * 6. ProvisioningSocket receives ProvisionMessage
 * 7. We call RegistrationRepository.registerAsLinkedDevice()
 * 8. Save the new profile in its own directory, see PendingLinkedProfile
 * 9. Notify plugin via plugin/onLinkDeviceComplete
 * 10. The first mount of the profile moves the registration into its database
 */
object LinkDeviceHandler {

  private val TAG = Log.tag(LinkDeviceHandler::class)

  private val activeSession = AtomicReference<LinkSession?>(null)
  private val openSockets = RecentSockets()

  private class LinkSession(val qrUrlDeferred: CompletableDeferred<String>)

  /**
   * The sockets of the newest code and of the one before. A phone may have scanned a code just before it
   * was replaced, and its user still has to answer a question, so that one has to work for a while, too.
   */
  internal class RecentSockets {
    private val sockets = ArrayDeque<Closeable>()

    @Synchronized
    fun add(socket: Closeable) {
      sockets.addLast(socket)
      while (sockets.size > 2) sockets.removeFirst().close()
    }

    @Synchronized
    fun closeAll() {
      while (sockets.isNotEmpty()) sockets.removeFirst().close()
    }
  }

  /**
   * Start the linking flow. Returns QR URL for the plugin to display.
   * After the primary device scans, registration happens asynchronously
   * and plugin is notified via plugin/onLinkDeviceComplete.
   */
  suspend fun startLinking(
    context: Context,
    params: JsonElement?,
    connectionManager: PluginConnectionManager
  ): JsonElement {
    val deviceName = params?.jsonObject?.get("device_name")?.jsonPrimitive?.content ?: "Rinq"

    val qrUrlDeferred = CompletableDeferred<String>()
    val configuration = AppDependencies.signalServiceNetworkAccess.getConfiguration()

    val socketHandle = ProvisioningSocket.start<ProvisionMessage>(
      mode = ProvisioningSocket.Mode.Link(linkAndSyncCapable = true),
      configuration = configuration,
      handler = { id, throwable ->
        Log.w(TAG, "ProvisioningSocket [$id] failed", throwable)
        qrUrlDeferred.completeExceptionally(throwable)
        // A session that was replaced by a newer one is of no interest any more.
        if (activeSession.get()?.qrUrlDeferred === qrUrlDeferred) {
          notifyPluginLinkResult(connectionManager, status = "failed", error = throwable.message)
        }
      }
    ) { socket ->
      // Step 1: Get provisioning URL (blocks until server assigns address)
      val url = socket.getProvisioningUrl()
      Log.i(TAG, "Got provisioning URL from socket [${socket.id}]")
      qrUrlDeferred.complete(url)

      // Step 2: Wait for primary device to scan QR and send credentials
      handleOutsideScope({ socket.getProvisioningMessageDecryptResult() }) { decryptResult ->
        if (decryptResult is SecondaryProvisioningCipher.ProvisioningDecryptResult.Success) {
          val message = decryptResult.message
          Log.i(TAG, "Received provisioning message, registering as linked device...")

          try {
            val aciHash = registerLinkedDevice(context, deviceName, message)
            openSockets.closeAll()

            // With no registered account to keep open, the new one becomes the default.
            val isFirstAccount = !SignalStore.account.isRegistered
            if (isFirstAccount) {
              AccountContextManager.setActiveAccountId(context, aciHash)
            }

            notifyPluginLinkResult(
              connectionManager,
              status = "linked",
              accountId = aciHash,
              e164 = message.number,
              profileName = "",
              remountRequired = isFirstAccount
            )
          } catch (e: Exception) {
            Log.e(TAG, "Registration failed", e)
            notifyPluginLinkResult(connectionManager, status = "failed", error = e.message)
          }
        } else {
          Log.w(TAG, "Provisioning decryption failed")
          notifyPluginLinkResult(connectionManager, status = "failed", error = "Decryption failed")
        }
      }
    }

    activeSession.set(LinkSession(qrUrlDeferred))
    openSockets.add(socketHandle)

    // Wait for QR URL (should be fast, ~1-2 seconds)
    val qrUrl = withTimeout(30.seconds) {
      qrUrlDeferred.await()
    }

    return buildJsonObject {
      put("qr_url", qrUrl)
      put("session_id", System.currentTimeMillis().toString())
    }
  }

  /**
   * The scope of the socket is cancelled as soon as the server closes the connection, which it does
   * right after it delivered the message. A message that is only awaited there can be lost.
   */
  internal suspend fun <T : Any> handleOutsideScope(receive: suspend () -> T, handle: suspend (T) -> Unit) {
    CoroutineScope(Dispatchers.IO).launch {
      withTimeoutOrNull(ProvisioningSocket.LIFESPAN) { receive() }?.let { handle(it) }
    }
    // Keeps the socket open until then.
    receive()
  }

  /**
   * Registers the new device and stores the result for the first mount of the new profile, see
   * [PendingLinkedProfile]. Nothing is written before the server accepted the device, and nothing is
   * written to the profile that is mounted now.
   *
   * @return the id of the new profile
   */
  private suspend fun registerLinkedDevice(
    context: Context,
    deviceName: String,
    message: ProvisionMessage
  ): String {
    val aci = message.aciBinary?.let { ACI.parseOrThrow(it) } ?: ACI.parseOrThrow(message.aci)
    if (SignalStore.account.isRegistered && SignalStore.account.aci == aci) {
      throw IOException("This account is already open in this app.")
    }

    // The profiles are told apart by their number, and the plugin shows it.
    if (message.number.isNullOrEmpty() || message.pniIdentityKeyPublic == null || message.pniIdentityKeyPrivate == null) {
      throw IOException("Accounts without a phone number are not supported here.")
    }

    val aciIdentityKeyPair = IdentityKeyPair(IdentityKey(message.aciIdentityKeyPublic!!.toByteArray()), ECPrivateKey(message.aciIdentityKeyPrivate!!.toByteArray()))
    val pniIdentityKeyPair = IdentityKeyPair(IdentityKey(message.pniIdentityKeyPublic!!.toByteArray()), ECPrivateKey(message.pniIdentityKeyPrivate!!.toByteArray()))

    val registrationData = RegistrationData(
      code = "",
      e164 = message.number!!,
      password = Util.getSecret(18),
      registrationId = KeyHelper.generateRegistrationId(false),
      profileKey = ProfileKey(message.profileKey!!.toByteArray()),
      fcmToken = FcmUtil.getToken(context).orElse(null),
      pniRegistrationId = KeyHelper.generateRegistrationId(false),
      recoveryPassword = null
    )

    val response = RegistrationRepository.registerAsLinkedDevice(
      context = context,
      deviceName = deviceName,
      message = message,
      registrationData = registrationData,
      aciIdentityKeyPair = aciIdentityKeyPair,
      pniIdentityKeyPair = pniIdentityKeyPair,
      aciPreKeyMetadataStore = PendingLinkedProfile.NewPreKeyIds(),
      pniPreKeyMetadataStore = PendingLinkedProfile.NewPreKeyIds()
    ).successOrThrow()

    val metadata = LocalRegistrationMetadataUtil.createLocalRegistrationMetadata(
      localAciIdentityKeyPair = aciIdentityKeyPair,
      localPniIdentityKeyPair = pniIdentityKeyPair,
      registrationData = registrationData,
      remoteResult = response.accountRegistrationResult,
      reglockEnabled = false,
      linkedDeviceInfo = LinkedDeviceInfo(
        deviceId = response.deviceId,
        deviceName = deviceName,
        ephemeralBackupKey = message.ephemeralBackupKey,
        accountEntropyPool = message.accountEntropyPool,
        mediaRootBackupKey = message.mediaRootBackupKey
      )
    )
    val profileId = PendingLinkedProfile.save(context, metadata, registrationData.registrationId, registrationData.pniRegistrationId, message.authCredentialSalt)
    InactiveAccountFetchListener.schedule(context)
    InactiveAccountConnections.update(context)
    return profileId
  }

  /** Repeats the result of a linking whose notification may not have reached the plugin. */
  fun notifyPluginsOfPendingProfiles(context: Context, connectionManager: PluginConnectionManager) {
    CoroutineScope(Dispatchers.IO).launch {
      for (account in PendingLinkedProfile.list(context)) {
        notifyPluginLinkResult(
          connectionManager,
          status = "linked",
          accountId = AccountContextManager.aciHash(account.aci),
          e164 = account.e164,
          profileName = ""
        )
      }
    }
  }

  private fun notifyPluginLinkResult(
    connectionManager: PluginConnectionManager,
    status: String,
    accountId: String? = null,
    e164: String? = null,
    profileName: String? = null,
    error: String? = null,
    remountRequired: Boolean = false
  ) {
    val params = buildJsonObject {
      put("status", status)
      accountId?.let { put("account_id", it) }
      e164?.let { put("e164", it) }
      profileName?.let { put("profile_name", it) }
      error?.let { put("error", it) }
      if (remountRequired) put("remount_required", true)
    }

    // Notify all connected plugins
    CoroutineScope(Dispatchers.IO).launch {
      try {
        connectionManager.notifyAllPlugins(PluginMethods.ON_LINK_DEVICE_COMPLETE, params)
      } catch (e: Exception) {
        Log.w(TAG, "Failed to notify plugins of link result", e)
      }
    }
  }

  fun cancelActiveSession() {
    activeSession.set(null)
    openSockets.closeAll()
  }
}
