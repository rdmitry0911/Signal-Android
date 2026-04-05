package org.thoughtcrime.securesms.spp

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.signal.spp.host.SignalHandlers
import org.signal.spp.protocol.SignalMethods
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient

/**
 * Android implementation of signal method handlers.
 * Reads real data from Signal's internal APIs.
 */
class AndroidSignalHandlers : SignalHandlers {

  override suspend fun handle(method: String, params: JsonElement?): JsonElement {
    return when (method) {
      SignalMethods.GET_PROFILE -> handleGetProfile()
      else -> throw UnsupportedOperationException("Unknown method: $method")
    }
  }

  private fun handleGetProfile(): JsonElement {
    val self = Recipient.self()
    val profileName = self.profileName

    return buildJsonObject {
      put("name", profileName.toString())
      put("givenName", profileName.givenName)
      put("familyName", profileName.familyName)
      put("e164", SignalStore.account.e164 ?: "")
      put("hasAvatar", self.hasAvatar)
    }
  }
}
