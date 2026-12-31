/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.network

import org.signal.core.util.logging.Log
import java.io.IOException

/**
 * What a linked device may change on the service: its own device, messages, calls and groups.
 *
 * The server lets every device of an account change what belongs to the whole account: the registration lock,
 * who finds it by its number, the profile, the username, the storage service, backups, even its existence.
 * Those belong to the primary device. Many of our jobs repair them from local data, which on a linked device
 * can be missing or old. All requests pass through here, so that no job has to be trusted with it.
 *
 * What does not: the servers for secure value recovery have connections of their own and ask [refusesSecureValueRecovery].
 * The typed services of libsignal do not show a method and a path. The calls that belong to the primary device ask
 * [refusesTyped] with their name; LinkedDeviceTypedRequestsTest knows every such call of the app, so that no new one gets by.
 */
object LinkedDeviceRequests {
  private val TAG = Log.tag(LinkedDeviceRequests::class)

  /** The code for a request that was not sent. */
  const val REFUSED = 405

  /** Set by the app: true if it is a linked device, or can only become one. */
  @JvmStatic
  @Volatile
  var applies: () -> Boolean = { false }

  private val WRITES = listOf(
    "PUT /v1/devices/link",
    "PUT /v1/devices/capabilities",
    "PUT /v1/accounts/gcm",
    "DELETE /v1/accounts/gcm",
    "PUT /v2/keys",
    "POST /v2/keys/check",
    "PUT /v1/messages/[^/]+",
    "POST /v1/messages/report/.+",
    "PUT /v1/challenge",
    "POST /v1/challenge/push",
    "POST /v1/profile/identity_check/batch",
    "POST /v1/call-link/create-auth",
    "PUT /v1/call_quality_survey",
    "PUT /v1/storage/read",
    "PUT /v2/groups/",
    "PATCH /v2/groups/"
  ).map { Regex(it) }

  /** They only give access to other servers: those that keep what the PIN or the backup key protects, and those that take a backup. */
  private val READS_OF_THE_PRIMARY = listOf(
    "/v2/svr/auth",
    "/v3/backup/auth",
    "/v1/archives/auth/svrb",
    "/v1/archives/upload/form",
    "/v1/archives/media/upload/form"
  )

  @JvmStatic
  fun isAllowed(method: String, pathAndQuery: String): Boolean {
    val path = pathAndQuery.substringBefore('?')
    return if (method == "GET" || method == "HEAD") path !in READS_OF_THE_PRIMARY else WRITES.any { it.matches("$method $path") }
  }

  /** True if the servers for secure value recovery must not be asked. They keep the PIN and the key of the backup. */
  @JvmStatic
  fun refusesSecureValueRecovery(): Boolean = refuses("PUT", "/svr")

  /** True if a typed service of libsignal must not be called for what only the primary device may do. */
  @JvmStatic
  fun refusesTyped(operation: String): Boolean {
    if (!applies()) return false

    Log.w(TAG, "Not sent, only the primary device may do this: $operation")
    return true
  }

  /** True if the request must not be sent. */
  @JvmStatic
  fun refuses(method: String, pathAndQuery: String): Boolean {
    if (isAllowed(method, pathAndQuery) || !applies()) return false

    // Only the start: the rest can name people.
    Log.w(TAG, "Not sent, only the primary device may do this: $method ${pathAndQuery.substringBefore('?').split('/').take(4).joinToString("/")}")
    return true
  }
}

/** A request that was not sent because only the primary device may make it. */
class PrimaryDeviceOnlyException(operation: String) : IOException("Only the primary device may do this: $operation")
