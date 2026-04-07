package org.thoughtcrime.securesms.spp

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.signal.core.util.logging.Log
import org.signal.spp.host.SignalHandlers
import org.signal.spp.protocol.SignalMethods
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient

/**
 * Android implementation of signal method handlers.
 * Rinq is a donor — provides data and actions via API.
 * All business logic lives in plugins.
 */
class AndroidSignalHandlers : SignalHandlers {

  companion object {
    private val TAG = Log.tag(AndroidSignalHandlers::class)
  }

  override suspend fun handle(method: String, params: JsonElement?): JsonElement {
    return when (method) {
      SignalMethods.GET_PROFILE -> handleGetProfile()
      SignalMethods.GET_ACCOUNT_STATE -> handleGetAccountState()
      SignalMethods.SET_ACCOUNT_STATE -> handleSetAccountState(params)
      SignalMethods.LINK_DEVICE -> handleLinkDevice(params)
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

  /**
   * Returns current account state: registration status, identifiers, phone number.
   * Plugin uses this to catalog accounts and manage switching.
   */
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
      // Profile name if available
      try {
        val self = Recipient.self()
        put("profileName", self.profileName.toString())
      } catch (_: Exception) {
        put("profileName", "")
      }
    }
  }

  /**
   * Swap account state. Plugin provides credentials to load.
   * This triggers a full account context switch — databases, keys, connections.
   *
   * For now: stores account metadata for future swap. Full credential swap
   * requires app restart and is handled by the account directory swap mechanism.
   */
  private fun handleSetAccountState(params: JsonElement?): JsonElement {
    Log.i(TAG, "setAccountState requested")
    // TODO: implement full credential swap with directory-based account isolation
    // For now, acknowledge the request
    return buildJsonObject {
      put("status", "acknowledged")
      put("requiresRestart", true)
    }
  }

  /**
   * Trigger device linking flow. Returns instructions for the plugin
   * to guide the user through QR scanning.
   */
  private fun handleLinkDevice(params: JsonElement?): JsonElement {
    Log.i(TAG, "linkDevice requested")
    // The linking flow requires UI interaction (QR scanner).
    // Return the intent info so the plugin can ask Rinq to open it.
    return buildJsonObject {
      put("status", "ready")
      put("action", "org.thoughtcrime.securesms.LINK_DEVICE")
      put("message", "Open link device screen to scan QR code from primary phone")
    }
  }
}
