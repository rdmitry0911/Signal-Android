/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import assertk.assertThat
import assertk.assertions.isEqualTo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.Executors

class LinkDeviceHandlerTest {
  @Test
  fun `a message is handled although the connection is closed right after it`() {
    Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { thread ->
      val message = CompletableDeferred<String>()
      val handled = CompletableDeferred<String>()
      val socketScope = CoroutineScope(thread)

      socketScope.launch { LinkDeviceHandler.handleOutsideScope({ message.await() }) { handled.complete(it) } }
      // On the only thread of the scope: nothing can run in it between the two.
      socketScope.launch {
        message.complete("credentials")
        socketScope.cancel()
      }

      assertThat(runBlocking { withTimeout(5_000) { handled.await() } }).isEqualTo("credentials")
    }
  }

  @Test
  fun `a code still works after it was replaced, but not after the next one`() {
    val closed = mutableListOf<Int>()
    val sockets = LinkDeviceHandler.RecentSockets()

    sockets.add { closed += 1 }
    sockets.add { closed += 2 }
    assertThat(closed).isEqualTo(listOf<Int>())
    sockets.add { closed += 3 }
    assertThat(closed).isEqualTo(listOf(1))
    sockets.closeAll()
    sockets.closeAll()
    assertThat(closed).isEqualTo(listOf(1, 2, 3))
  }
}
