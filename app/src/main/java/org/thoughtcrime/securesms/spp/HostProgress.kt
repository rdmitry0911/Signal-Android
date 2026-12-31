/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.os.SystemClock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Tells the plugin that called [method] how far the call is, with `plugin/onHostProgress`. */
internal class HostProgress(private val method: String, private val send: (JsonObject) -> Unit) {

  private companion object {
    const val INTERVAL_MS = 250L
  }

  private var lastSent = 0L

  fun waitForUser() = send(buildJsonObject {
    put("method", method)
    put("waiting_for", "user")
  })

  /** The work goes on, but nobody knows yet how much it is. */
  fun work() = send(buildJsonObject { put("method", method) })

  /** In bytes. Not every report is sent. Without [total] nobody knows it yet. */
  @Synchronized
  fun report(done: Long, total: Long?) {
    val now = SystemClock.elapsedRealtime()
    if (total != null && total <= 0) return
    if (done != total && now - lastSent < INTERVAL_MS && lastSent != 0L) return
    lastSent = now
    send(buildJsonObject {
      put("method", method)
      put("done", if (total == null) done else done.coerceIn(0, total))
      if (total != null) put("total", total)
    })
  }
}
