/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.thoughtcrime.securesms.spp.PluginQuestion.AddressScope
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.experimental.and

/**
 * signal/requestNetworkAccess { host, port, reason? } -> { allowed }
 *   A plugin asks for an address that the user has entered in it, such as the server of their company. Android gives an
 *   app with the permission for the Internet all of it, so this host can only ask; the plugin has to keep to the answer.
 *   The question says so.
 */
internal object PluginNetwork {

  private val HOST = Regex("[A-Za-z0-9._:-]{1,253}")

  suspend fun request(context: Context, plugin: CallingPlugin, params: JsonObject, isClicked: Boolean): JsonElement {
    val host = (params["host"] as? JsonPrimitive)?.contentOrNull.orEmpty().removeSurrounding("[", "]")
    val port = (params["port"] as? JsonPrimitive)?.intOrNull ?: 0
    require(HOST.matches(host) && port in 1..65535) { "host, port: not an address" }

    val addresses = withContext(Dispatchers.IO) {
      try {
        InetAddress.getAllByName(host).toList()
      } catch (_: UnknownHostException) {
        emptyList()
      }
    }
    check(addresses.isNotEmpty()) { "the address was not found" }
    val scope = scopeOf(addresses)
    // Whoever owns the name could lead anywhere.
    check(scope != AddressScope.THIS_DEVICE || isLiteral(host)) { "this name leads to your own device; enter its address instead" }

    val address = if (':' in host) "[$host]:$port" else "$host:$port"
    val question = PluginQuestion.UseAddress(plugin.name, address, scope, PluginCallTracker.label(params, "reason"))
    val isAllowed = PluginQuestion.ask(context, question, isClicked) != null
    return buildJsonObject { put("allowed", isAllowed) }
  }

  private fun isLiteral(host: String): Boolean = host == "localhost" || ':' in host || host.all { it.isDigit() || it == '.' }

  internal fun scopeOf(addresses: List<InetAddress>): AddressScope = when {
    addresses.any { it.isLoopbackAddress || it.isAnyLocalAddress } -> AddressScope.THIS_DEVICE
    addresses.any { it.isSiteLocalAddress || it.isLinkLocalAddress || isUniqueLocal(it) } -> AddressScope.LOCAL_NETWORK
    else -> AddressScope.INTERNET
  }

  /** fc00::/7 */
  private fun isUniqueLocal(address: InetAddress): Boolean = address is Inet6Address && (address.address[0] and 0xFE.toByte()) == 0xFC.toByte()
}
