/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.app.Application
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import io.mockk.every
import io.mockk.mockk
import okhttp3.Credentials
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.whispersystems.signalservice.api.push.TrustStore
import org.whispersystems.signalservice.internal.configuration.SignalServiceConfiguration
import org.whispersystems.signalservice.internal.configuration.SignalServiceUrl
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.Date
import java.util.Optional
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import kotlin.concurrent.thread

/** Against a TLS server in this process that has a certificate of its own, as Signal's server has. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF) // it does not work as a server with this JDK
@Config(manifest = Config.NONE, application = Application::class)
class ProfileServerTest {

  private val account = AccountContextManager.AccountCredentials(aci = "00000000-0000-4000-8000-000000000A01", password = "secret", deviceId = 2)
  private val identity = newIdentity()
  private val requests: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
  private var status = "204 No Content"
  private val socket = serverContext(identity).serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))

  init {
    thread(isDaemon = true) {
      while (!socket.isClosed) {
        try {
          socket.accept().use { connection ->
            requests += connection.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
            connection.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
          }
        } catch (_: Exception) {
          // The client did not accept the certificate, or the test is over.
        }
      }
    }
  }

  @After
  fun tearDown() = socket.close()

  @Test
  fun `the device removes itself, with its own name and password`() {
    assertThat(server(identity.second).use { it.removeDevice() }).isTrue()

    val request = requests.single()
    assertThat(request.first()).isEqualTo("DELETE /v1/devices/2 HTTP/1.1")
    assertThat(request.single { it.startsWith("Authorization: ") }).isEqualTo("Authorization: " + Credentials.basic("${account.aci}.2", "secret"))
  }

  @Test
  fun `a device that the server does not know is removed, any other refusal is not`() {
    val answers = listOf("401 Unauthorized", "403 Forbidden", "429 Too Many Requests", "500 Internal Server Error").associateWith {
      status = it
      server(identity.second).use { server -> server.removeDevice() }
    }
    assertThat(answers.filterValues { it }.keys.toList()).isEqualTo(listOf("401 Unauthorized"))
  }

  @Test
  fun `a server with another certificate gets nothing`() {
    assertFailure { server(newIdentity().second).use { it.removeDevice() } }.isInstanceOf(SSLException::class)
    assertThat(requests).isEmpty()
  }

  private fun server(trusted: X509Certificate): ProfileServer {
    val keyStore = KeyStore.getInstance("BKS", BouncyCastleProvider()).apply {
      load(null)
      setCertificateEntry("server", trusted)
    }
    val bytes = ByteArrayOutputStream().also { keyStore.store(it, "password".toCharArray()) }.toByteArray()
    val trustStore = object : TrustStore {
      override fun getKeyStoreInputStream() = bytes.inputStream()
      override fun getKeyStorePassword() = "password"
    }
    val configuration = mockk<SignalServiceConfiguration> {
      every { signalServiceUrls } returns arrayOf(SignalServiceUrl("https://127.0.0.1:${socket.localPort}", trustStore))
      every { dns } returns Optional.empty()
      every { signalProxy } returns Optional.empty()
      every { networkInterceptors } returns emptyList()
    }
    return ProfileServer(account, configuration)
  }

  private fun newIdentity(): Pair<PrivateKey, X509Certificate> {
    val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    val name = X500Name("CN=test")
    val now = System.currentTimeMillis()
    val builder = JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now), Date(now - 60_000), Date(now + 3_600_000), name, keys.public)
      .addExtension(Extension.subjectAlternativeName, false, GeneralNames(GeneralName(GeneralName.iPAddress, "127.0.0.1")))
    return keys.private to JcaX509CertificateConverter().getCertificate(builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private)))
  }

  private fun serverContext(identity: Pair<PrivateKey, X509Certificate>): SSLContext {
    val keyStore = KeyStore.getInstance("PKCS12").apply {
      load(null)
      setKeyEntry("server", identity.first, charArrayOf(), arrayOf(identity.second))
    }
    val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, charArrayOf()) }.keyManagers
    return SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
  }

  companion object {
    init {
      // For the "BKS" of the trust stores, which Android has.
      java.security.Security.addProvider(BouncyCastleProvider())
    }
  }
}
