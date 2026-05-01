package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.signal.core.util.logging.Log
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.host.SignalHandlers
import org.signal.spp.protocol.SignalMethods
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient

/**
 * Android implementation of signal method handlers.
 * Rinq is a donor — provides data and actions via API.
 * All business logic lives in plugins.
 */
class AndroidSignalHandlers(
  private val appContext: Context
) : SignalHandlers {

  companion object {
    private val TAG = Log.tag(AndroidSignalHandlers::class)
  }

  /** Set after PluginSystem.init() creates the connection manager. */
  var connectionManager: PluginConnectionManager? = null

  override suspend fun handle(method: String, params: JsonElement?): JsonElement {
    return when (method) {
      SignalMethods.GET_PROFILE -> handleGetProfile()
      SignalMethods.GET_ACCOUNT_STATE -> handleGetAccountState()
      SignalMethods.SWITCH_ACCOUNT -> handleSwitchAccount(params)
      SignalMethods.LINK_DEVICE -> handleLinkDevice(params)
      SignalMethods.LIST_ACCOUNTS -> handleListAccounts()
      else -> throw UnsupportedOperationException("Unknown method: $method")
    }
  }

  private fun handleGetProfile(): JsonElement {
    return try {
      val self = Recipient.self()
      val profileName = self.profileName
      buildJsonObject {
        put("name", profileName.toString())
        put("givenName", profileName.givenName)
        put("familyName", profileName.familyName)
        put("e164", SignalStore.account.e164 ?: "")
        put("hasAvatar", self.hasAvatar)
      }
    } catch (e: Exception) {
      Log.w(TAG, "getProfile failed (not registered?)", e)
      buildJsonObject {
        put("name", "")
        put("e164", "")
        put("registered", false)
      }
    }
  }

  private fun handleGetAccountState(): JsonElement {
    val account = SignalStore.account
    return buildJsonObject {
      put("registered", account.isRegistered)
      put("e164", account.e164 ?: "")
      put("aci", account.aci?.toString() ?: "")
      put("pni", account.pni?.toString() ?: "")
      put("deviceId", account.deviceId)
      put("isPrimaryDevice", account.isPrimaryDevice)
      put("isLinkedDevice", account.isLinkedDevice)
      put("activeAccountId", AccountContextManager.getActiveAccountId(appContext) ?: "")
      try {
        val self = Recipient.self()
        put("profileName", self.profileName.toString())
      } catch (_: Exception) {
        put("profileName", "")
      }
    }
  }

  /**
   * List all configured accounts with metadata.
   */
  private fun handleListAccounts(): JsonElement {
    val accounts = AccountContextManager.listAccounts(appContext)
    val activeId = AccountContextManager.getActiveAccountId(appContext)

    return buildJsonObject {
      put("accounts", buildJsonArray {
        for (account in accounts) {
          add(buildJsonObject {
            val hash = AccountContextManager.aciHash(account.aci)
            put("account_id", hash)
            put("aci", account.aci)
            put("e164", account.e164)
            put("display_name", account.displayName)
            put("is_active", hash == activeId)
            put("pending_count", AccountContextManager.getPendingCount(appContext, hash))
          })
        }
      })
    }
  }

  /**
   * Switch to a different account. Zero-copy: writes active_account file + cold restart.
   */
  private fun handleSwitchAccount(params: JsonElement?): JsonElement {
    val accountId = params?.jsonObject?.get("account_id")?.jsonPrimitive?.content
      ?: return buildJsonObject { put("error", "account_id required") }

    val credentials = AccountContextManager.getCredentials(appContext, accountId)
      ?: return buildJsonObject { put("error", "Account not found: $accountId") }

    Log.i(TAG, "Switching to account $accountId (${credentials.e164})")

    // Write new active account
    AccountContextManager.setActiveAccountId(appContext, accountId)

    // Cold restart the app
    val intent = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
    if (intent != null) {
      intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
      appContext.startActivity(intent)
    }
    Runtime.getRuntime().exit(0)

    // This line is unreachable, but the compiler needs it
    return buildJsonObject { put("status", "switching") }
  }

  /**
   * Start device linking flow. Returns QR URL for plugin to display.
   * Registration happens asynchronously; plugin notified via plugin/onLinkDeviceComplete.
   *
   * All build flavors take the same path: `LinkDeviceHandler.startLinking`
   * opens a `ProvisioningSocket` against the configured Signal service
   * URL, waits for the server-issued `sgnl://linkdevice` URL, and
   * returns it to the plugin. Localfixture-flavor builds resolve to
   * `BuildConfig.SIGNAL_URL = http://10.0.2.2:8080` (Android emulator's
   * host-loopback alias to the local Java `-Ptest-server` fixture);
   * production/staging flavors resolve to real Signal infrastructure.
   *
   * ANDROID_UI_E2E_001 A4c.3b — the localfixture-flavor synthetic-URL
   * short-circuit (returning a deterministic `sgnl://linkdevice?uuid=
   * fixture-<sessionId>&pub_key=AAAA...` and a coroutine-launched
   * synthetic `plugin/onLinkDeviceComplete`) was removed in this slice
   * so the localfixture flavor exercises the real ProvisioningSocket +
   * `RegistrationRepository.registerAsLinkedDevice` path against the
   * Java fixture. A4c.3a's committed orchestrator/verifier substrate
   * (`Signal-Desktop/ts/test-helpers/signalServerFixture/a4c3aFixtureOrchestrator.node.ts`
   * and `Signal-Server/service/scripts/verify-android-localfixture-a4c3a-fixture-orchestrator.sh`)
   * provides the primary-device side of the round-trip.
   */
  private suspend fun handleLinkDevice(params: JsonElement?): JsonElement {
    Log.i(TAG, "linkDevice requested")
    val cm = connectionManager
      ?: return buildJsonObject { put("error", "Plugin system not initialized") }

    return try {
      LinkDeviceHandler.startLinking(appContext, params, cm)
    } catch (e: Exception) {
      Log.e(TAG, "linkDevice failed", e)
      buildJsonObject {
        put("error", e.message ?: "Unknown error")
      }
    }
  }
}
