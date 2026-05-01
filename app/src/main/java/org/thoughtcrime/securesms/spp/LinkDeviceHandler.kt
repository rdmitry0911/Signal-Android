package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.signal.core.util.logging.Log
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.protocol.PluginMethods
import org.thoughtcrime.securesms.database.model.databaseprotos.LinkedDeviceInfo
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.gcm.FcmUtil
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.registration.data.LocalRegistrationMetadataUtil
import org.thoughtcrime.securesms.registration.data.RegistrationData
import org.thoughtcrime.securesms.registration.data.RegistrationRepository
import org.whispersystems.signalservice.api.provisioning.ProvisioningSocket
import org.whispersystems.signalservice.internal.crypto.SecondaryProvisioningCipher
import org.whispersystems.signalservice.internal.push.ProvisionMessage
import java.io.Closeable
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
 * 8. Save credentials to AccountContextManager
 * 9. Notify plugin via plugin/onLinkDeviceComplete
 */
object LinkDeviceHandler {

  private val TAG = Log.tag(LinkDeviceHandler::class)

  private val activeSession = AtomicReference<LinkSession?>(null)

  private class LinkSession(
    val socketHandle: Closeable,
    val qrUrlDeferred: CompletableDeferred<String>,
    val deviceName: String
  )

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

    // Cancel any existing session
    activeSession.getAndSet(null)?.socketHandle?.close()

    val qrUrlDeferred = CompletableDeferred<String>()
    val configuration = AppDependencies.signalServiceNetworkAccess.getConfiguration()

    val socketHandle = ProvisioningSocket.start<ProvisionMessage>(
      mode = ProvisioningSocket.Mode.LINK,
      identityKeyPair = IdentityKeyPair.generate(),
      configuration = configuration,
      handler = { id, throwable ->
        Log.w(TAG, "ProvisioningSocket [$id] failed", throwable)
        qrUrlDeferred.completeExceptionally(throwable)
        notifyPluginLinkResult(connectionManager, status = "failed", error = throwable.message)
      }
    ) { socket ->
      // Step 1: Get provisioning URL (blocks until server assigns address)
      val url = socket.getProvisioningUrl()
      Log.i(TAG, "Got provisioning URL from socket [${socket.id}]")
      qrUrlDeferred.complete(url)

      // Step 2: Wait for primary device to scan QR and send credentials
      val decryptResult = socket.getProvisioningMessageDecryptResult()

      if (decryptResult is SecondaryProvisioningCipher.ProvisioningDecryptResult.Success) {
        val message = decryptResult.message
        Log.i(TAG, "Received provisioning message, registering as linked device...")

        // ANDROID_UI_E2E_001 A4c.5 — detach the registration
        // work to a fresh CoroutineScope. ProvisioningSocket's
        // own scope cancels in `onClosing` after the server
        // delivers `PUT /v1/message` and closes the WebSocket
        // (normal close code 1000), so any long-running work
        // started inside the original socket block — notably
        // the new `registerAccountLocally` call which calls
        // `AppDependencies.startNetwork()` and runs
        // `RefreshOwnProfileJob` to a 30 s deadline — gets
        // cancelled mid-flight as a `JobCancellationException`.
        // Detaching to a new IO scope lets the registration
        // chain finish (registerAsLinkedDevice +
        // registerAccountLocally + AccountContextManager
        // saveCredentials + notifyPluginLinkResult) regardless
        // of socket-side teardown.
        CoroutineScope(Dispatchers.IO).launch {
          try {
            registerLinkedDevice(context, deviceName, message)
            // ANDROID_UI_E2E_001 A4c.5 — `registerLinkedDevice`
            // calls both
            // `RegistrationRepository.registerAsLinkedDevice`
            // (the `PUT /v1/devices/link` write) and
            // `RegistrationRepository.registerAccountLocally`
            // (populates
            // `SignalStore.account.{aci,pni,e164,registered}`
            // and creates the self-recipient via
            // `Recipient.trustedPush(...)`). After this
            // returns, `Recipient.self()` and
            // `signal/getProfile` resolve without throwing.
            val aci = message.aci ?: ""
            val aciHash = AccountContextManager.aciHash(aci)

            // Save credentials for multi-account management
            AccountContextManager.saveCredentials(
              context,
              AccountContextManager.AccountCredentials(
                aci = aci,
                pni = message.pni ?: "",
                e164 = message.number ?: "",
                password = SignalStore.account.servicePassword ?: "",
                deviceId = SignalStore.account.deviceId,
                displayName = message.number ?: ""
              )
            )

            // Set as active account if first account
            if (AccountContextManager.getActiveAccountId(context) == null) {
              AccountContextManager.setActiveAccountId(context, aciHash)
            }

            notifyPluginLinkResult(
              connectionManager,
              status = "linked",
              accountId = aciHash,
              e164 = message.number,
              profileName = ""
            )
          } catch (e: Exception) {
            Log.e(TAG, "Registration failed", e)
            notifyPluginLinkResult(connectionManager, status = "failed", error = e.message)
          }
        }
      } else {
        Log.w(TAG, "Provisioning decryption failed")
        notifyPluginLinkResult(connectionManager, status = "failed", error = "Decryption failed")
      }
    }

    val session = LinkSession(socketHandle, qrUrlDeferred, deviceName)
    activeSession.set(session)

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
   * Drive the secondary-side linked-device registration end-to-end.
   *
   * 1. Decode the provisioning identity keys from the
   *    `ProvisionMessage` the primary forwarded.
   * 2. Build a `RegistrationData` with a fresh service password
   *    and the FCM token (or `null` on emulator builds without
   *    Google Play services).
   * 3. Call `RegistrationRepository.registerAsLinkedDevice`
   *    (`PUT /v1/devices/link`) to create the secondary device on
   *    the server; this is the network write.
   * 4. ANDROID_UI_E2E_001 A4c.5 — bridge the registration result
   *    into local SignalStore + self-recipient creation by
   *    calling `RegistrationRepository.registerAccountLocally`,
   *    mirroring the canonical pattern in
   *    `RegistrationViewModel.registerAsLinkedDeviceInternal`.
   *    Pre-A4c.5, the SPP linked-device path skipped this call,
   *    so `SignalStore.account.{aci,pni,e164,registered}` were
   *    not populated and `Recipient.self()` threw. Plugins
   *    calling `signal/getProfile` immediately after
   *    `plugin/onLinkDeviceComplete` got the empty fallback —
   *    the A4c.4 status-doc residual.
   *
   * Generic linked-device substrate. No multi-profile policy
   * lands in this method.
   */
  private suspend fun registerLinkedDevice(
    context: Context,
    deviceName: String,
    message: ProvisionMessage
  ) {
    val aciIdentityKeyPair = IdentityKeyPair(IdentityKey(message.aciIdentityKeyPublic!!.toByteArray()), ECPrivateKey(message.aciIdentityKeyPrivate!!.toByteArray()))
    val pniIdentityKeyPair = IdentityKeyPair(IdentityKey(message.pniIdentityKeyPublic!!.toByteArray()), ECPrivateKey(message.pniIdentityKeyPrivate!!.toByteArray()))

    val fcmToken = FcmUtil.getToken(context).orElse(null)
    val password = org.signal.core.util.Util.getSecret(18)

    val registrationData = RegistrationData(
      code = "",
      e164 = message.number!!,
      password = password,
      registrationId = SignalStore.account.registrationId,
      profileKey = ProfileKey(message.profileKey!!.toByteArray()),
      fcmToken = fcmToken,
      pniRegistrationId = SignalStore.account.pniRegistrationId,
      recoveryPassword = null
    )

    val result = RegistrationRepository.registerAsLinkedDevice(
      context = context,
      deviceName = deviceName,
      message = message,
      registrationData = registrationData,
      aciIdentityKeyPair = aciIdentityKeyPair,
      pniIdentityKeyPair = pniIdentityKeyPair
    )

    val response = result.successOrThrow()

    // ANDROID_UI_E2E_001 A4c.5 — populate SignalStore.account +
    // self-recipient via the canonical `registerAccountLocally`
    // path. Without this, `Recipient.self()` throws on the
    // secondary post-link and `signal/getProfile` returns the
    // empty fallback. Pattern mirrors
    // `RegistrationViewModel.registerAsLinkedDeviceInternal`
    // (registration/ui/RegistrationViewModel.kt around line
    // 1140–1159), which is the canonical caller for the regular
    // (non-SPP) linked-device flow.
    val localMetadata = LocalRegistrationMetadataUtil.createLocalRegistrationMetadata(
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
    RegistrationRepository.registerAccountLocally(context, localMetadata)
    Log.i(TAG, "registerAccountLocally completed; SignalStore.account populated, self-recipient created")
  }

  private fun notifyPluginLinkResult(
    connectionManager: PluginConnectionManager,
    status: String,
    accountId: String? = null,
    e164: String? = null,
    profileName: String? = null,
    error: String? = null
  ) {
    val params = buildJsonObject {
      put("status", status)
      accountId?.let { put("account_id", it) }
      e164?.let { put("e164", it) }
      profileName?.let { put("profile_name", it) }
      error?.let { put("error", it) }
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
    activeSession.getAndSet(null)?.socketHandle?.close()
  }
}
