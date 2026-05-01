package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.signal.core.util.logging.Log
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.host.SignalHandlers
import org.signal.spp.protocol.PluginMethods
import org.signal.spp.protocol.SignalMethods
import org.thoughtcrime.securesms.dependencies.AppDependencies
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

    /**
     * Delay between handleLinkDevice (localfixture stub)
     * returning the synthetic URL and firing the synthetic
     * `plugin/onLinkDeviceComplete`. Long enough for the
     * plugin to render the URL and the verifier to capture a
     * pre-completion dump; short enough that the verifier
     * does not need to wait minutes. ANDROID_UI_E2E_001 A4c.2.
     */
    private const val LOCALFIXTURE_LINK_COMPLETION_DELAY_MS: Long = 1500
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
   * ANDROID_UI_E2E_001 A4c.1 — for the `localfixture` build
   * environment we short-circuit `ProvisioningSocket` and return a
   * deterministic synthetic `sgnl://linkdevice` URL so the
   * UI-to-result test can assert URL display from the rendered
   * Link control without requiring the local Signal-Server fixture
   * provisioning round-trip in this slice. A4c.3 (fixture
   * primary-device provisioning) covers the real network path.
   * The UI/SPP boundary the moderator routed (plugin → host
   * binder → AndroidSignalHandlers.handle) is exercised
   * end-to-end exactly as in production; only the network
   * call inside `LinkDeviceHandler.startLinking` is bypassed
   * for this build environment.
   */
  private suspend fun handleLinkDevice(params: JsonElement?): JsonElement {
    Log.i(TAG, "linkDevice requested")
    val cm = connectionManager
      ?: return buildJsonObject { put("error", "Plugin system not initialized") }

    if (org.thoughtcrime.securesms.BuildConfig.FLAVOR_environment == "localfixture") {
      val deviceName = params?.jsonObject?.get("device_name")?.jsonPrimitive?.content ?: "Rinq"
      val sessionId = System.currentTimeMillis().toString()
      val syntheticUrl =
        "sgnl://linkdevice?uuid=fixture-$sessionId&pub_key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
      Log.i(TAG, "linkDevice (localfixture stub): returning synthetic URL session=$sessionId device=$deviceName")

      // ANDROID_UI_E2E_001 A4c.2 — schedule a synthetic
      // plugin/onLinkDeviceComplete notification so the
      // localfixture flow exercises the donor->plugin
      // notification path AND the plugin's linked-state
      // transition end-to-end without requiring the real
      // ProvisioningSocket / Signal-Server fixture round-trip
      // (that remains A4c.3 scope). Synthetic ACI/E.164/
      // profile_name values are deterministic per fixture
      // session so verifier scripts can assert exact text
      // matches in the post-action UI dump.
      val syntheticAccountId = "fixture-$sessionId"
      val syntheticE164 = "+15555550100"
      val syntheticProfileName = "Fixture Linked Account"
      CoroutineScope(Dispatchers.IO).launch {
        delay(LOCALFIXTURE_LINK_COMPLETION_DELAY_MS)
        val notifyParams = buildJsonObject {
          put("status", "linked")
          put("account_id", syntheticAccountId)
          put("e164", syntheticE164)
          put("profile_name", syntheticProfileName)
          put("session_id", sessionId)
        }
        Log.i(TAG, "linkDevice (localfixture stub): firing synthetic onLinkDeviceComplete session=$sessionId")
        cm.notifyAllPlugins(PluginMethods.ON_LINK_DEVICE_COMPLETE, notifyParams)
      }

      return buildJsonObject {
        put("qr_url", syntheticUrl)
        put("session_id", sessionId)
      }
    }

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
