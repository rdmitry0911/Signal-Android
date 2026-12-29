/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.net

import org.signal.core.util.logging.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Default proxy selector of builds with BuildConfig.SELF_HOSTED_SERVICE. Requests to the self-hosted
 * server go out directly. Everything else goes to a closed local port, so that it fails without even a
 * DNS lookup.
 */
class SelfHostedProxySelector(serviceUrl: String) : ProxySelector() {

  private val allowedHosts = setOf(URI(serviceUrl).host, "localhost", "127.0.0.1")

  override fun select(uri: URI): List<Proxy> {
    if (uri.host in allowedHosts) {
      return listOf(Proxy.NO_PROXY)
    }
    Log.w(TAG, "Blocked a request to ${uri.host}")
    return listOf(BLOCKED)
  }

  override fun connectFailed(uri: URI?, address: SocketAddress?, e: IOException?) = Unit

  companion object {
    private val TAG = Log.tag(SelfHostedProxySelector::class)
    private val BLOCKED = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 1))
  }
}
