package org.signal.spp.host

import kotlinx.serialization.json.JsonElement

/**
 * Interface for signal method handlers.
 * Platform-specific implementation calls real Signal APIs.
 */
interface SignalHandlers {
  /** Handle a signal method call. Returns result or throws. */
  suspend fun handle(method: String, params: JsonElement?): JsonElement

  /** For methods that treat each plugin differently. */
  suspend fun handle(pluginId: String, method: String, params: JsonElement?): JsonElement = handle(method, params)
}
