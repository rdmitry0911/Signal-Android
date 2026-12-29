/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.net

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

class SelfHostedProxySelectorTest {

  private val selector = SelfHostedProxySelector("http://10.0.2.2:8080")

  @Test
  fun `requests to the own server are direct`() {
    assertThat(selector.select(URI("http://10.0.2.2:8080/v1/config")).single()).isEqualTo(Proxy.NO_PROXY)
  }

  @Test
  fun `all other requests go to a closed local port without a DNS lookup`() {
    for (url in listOf("https://chat.signal.org/", "https://updates2.signal.org/static", "socket://example.com:443")) {
      val address = selector.select(URI(url)).single().address() as InetSocketAddress
      assertThat(address.hostString).isEqualTo("127.0.0.1")
      assertThat(address.isUnresolved).isTrue()
    }
  }
}
