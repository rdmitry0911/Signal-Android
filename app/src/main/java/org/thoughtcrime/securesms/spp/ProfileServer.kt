/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import okhttp3.ConnectionSpec
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.whispersystems.signalservice.api.util.Tls12SocketFactory
import org.whispersystems.signalservice.api.util.TlsProxySocketFactory
import org.whispersystems.signalservice.internal.configuration.SignalServiceConfiguration
import org.whispersystems.signalservice.internal.util.BlacklistingTrustManager
import java.io.Closeable
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Signal's server for an account that is not open. Signal's own clients know only the open account. This one
 * connects as they do: it trusts only Signal's certificates and uses the same proxy and DNS.
 */
internal class ProfileServer(
  private val account: AccountContextManager.AccountCredentials,
  configuration: SignalServiceConfiguration = AppDependencies.signalServiceNetworkAccess.getConfiguration()
) : Closeable {

  companion object {
    private const val REMOVE_TIMEOUT_SECONDS = 10L
  }

  private val url = configuration.signalServiceUrls.first()

  val client: OkHttpClient = run {
    val trustManagers = BlacklistingTrustManager.createFor(url.trustStore)
    val sslContext = SSLContext.getInstance("TLS").apply { init(null, trustManagers, null) }

    OkHttpClient.Builder()
      .sslSocketFactory(Tls12SocketFactory(sslContext.socketFactory), trustManagers[0] as X509TrustManager)
      .connectionSpecs(url.connectionSpecs.orElse(listOf(ConnectionSpec.RESTRICTED_TLS)))
      .dns(configuration.dns.orElse(Dns.SYSTEM))
      .readTimeout(30, TimeUnit.SECONDS)
      .connectTimeout(15, TimeUnit.SECONDS)
      .apply {
        configuration.signalProxy.ifPresent { socketFactory(TlsProxySocketFactory(it.host, it.port, configuration.dns)) }
        configuration.networkInterceptors.forEach { addInterceptor(it) }
      }
      .build()
  }

  fun request(path: String): Request.Builder = Request.Builder()
    .url(url.url + path)
    .header("Authorization", Credentials.basic("${account.aci}.${account.deviceId}", account.password))
    .apply { url.hostHeader.ifPresent { header("Host", it) } }

  /**
   * Removes this device from the account, as "Unlink" on the phone does. Not possible for the phone itself.
   *
   * @return true if the server does not know the device any more
   */
  fun removeDevice(): Boolean =
    client.newBuilder().callTimeout(REMOVE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
      .newCall(request("/v1/devices/${account.deviceId}").delete().build())
      .execute()
      .use { it.isSuccessful || it.code == 401 }

  override fun close() {
    client.dispatcher.executorService.shutdown()
    client.connectionPool.evictAll()
  }
}
