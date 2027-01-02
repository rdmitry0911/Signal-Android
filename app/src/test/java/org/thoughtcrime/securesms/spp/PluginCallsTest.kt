/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.app.Application
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isBetween
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isLessThan
import assertk.assertions.isNull
import assertk.assertions.isTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.Base64
import org.signal.spp.protocol.PluginMethods
import org.thoughtcrime.securesms.spp.PluginQuestion.AddressScope
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class PluginCallsTest {

  private val gateway = RecipientId.from(5)
  private val friend = RecipientId.from(6)
  private val data = """{"caller":"Alice"}""".toByteArray()
  private var now = 1_000_000L

  /** What the plugins got: plugin, method, and the state or the data. */
  private val received = CopyOnWriteArrayList<String>()
  private val answers = mutableMapOf<String, () -> String?>()
  private var connected = setOf("first", "second")
  private val contacts = ConcurrentHashMap<RecipientId, String>()

  private val host = object : PluginCallHost {
    override fun providers(method: String) = answers.keys.map { PluginCallHost.Provider(it, it.uppercase()) }
    override fun isConnected(pluginId: String) = pluginId in connected
    override fun ask(pluginId: String, method: String, params: JsonElement): JsonElement? {
      record(pluginId, method, params)
      return answers.getValue(pluginId)()?.let(Json::parseToJsonElement)
    }

    override fun notify(pluginId: String, method: String, params: JsonElement) = record(pluginId, method, params)
    override fun pluginOf(recipientId: RecipientId) = contacts[recipientId]
    override fun setPluginOf(recipientId: RecipientId, pluginId: String) {
      contacts[recipientId] = pluginId
    }
  }

  private class Tracker(host: PluginCallHost, clock: () -> Long) : PluginCallTracker(host, Dispatchers.IO.limitedParallelism(1), clock) {
    suspend fun begin(call: PluginCall) = expect(call)
    suspend fun started(call: PluginCall) = awaitStart(call)
  }

  private val calls = Tracker(host) { now + System.nanoTime() / 1_000_000 }

  private fun record(pluginId: String, method: String, params: JsonElement) {
    val fields = params.jsonObject
    val detail = (fields["opaque_data"] ?: fields["data"])?.let { String(Base64.decode(it.jsonPrimitive.content)) }
      ?: listOfNotNull(fields["state"], fields["reason"]).joinToString(" ") { it.jsonPrimitive.content }
    received += "$pluginId ${method.substringAfter('/')} ${fields["call_id"]?.jsonPrimitive?.content} $detail"
  }

  private fun settle() = runBlocking {
    calls.awaitAnnouncement()
    // The queue is in order, so this is the last one.
    calls.begin(PluginCall("nobody", "", RecipientId.from(99), "0", null, null)).also { if (it) calls.onState(0, "ended", "") }
    Thread.sleep(50)
    received.removeIf { it.startsWith("nobody") }
  }

  private fun ring(callId: Long = 7, from: RecipientId = gateway) {
    calls.onIncomingCall(from, callId, isVideo = false)
    calls.awaitAnnouncement()
  }

  @Test
  fun `only the plugin that had a call with somebody is asked when the user calls them`() {
    fun takesOver(recipientId: RecipientId) = runBlocking { calls.takesOver(recipientId, "aci") }
    answers["first"] = { """{"action":"pass"}""" }
    answers["second"] = { """{"action":"modify"}""" }
    assertThat(takesOver(gateway)).isFalse()
    calls.onOpaqueMessage(gateway, "aci", data)
    ring()
    calls.onState(7, "ended", "remote_hangup")
    settle()
    received.clear()

    answers["second"] = { """{"action":"abort"}""" }
    assertThat(takesOver(gateway)).isTrue()
    assertThat(takesOver(friend)).isFalse()
    assertThat(received.map { it.trim() }).containsExactly("second onCallOutgoing")
    answers["second"] = { """{"action":"pass"}""" }
    assertThat(takesOver(gateway)).isFalse()
    answers["second"] = { null }
    assertThat(takesOver(gateway)).isFalse()
    connected = setOf("first")
    answers["second"] = { """{"action":"abort"}""" }
    assertThat(takesOver(gateway)).isFalse()
  }

  @Test
  fun `a call is announced with the data that came before it, and the plugin follows it to the end`() {
    answers["first"] = { """{"action":"modify","enriched_name":"Alice","enriched_number":"+1202","enriched_subtitle":"to 101"}""" }
    assertThat(calls.onOpaqueMessage(gateway, "aci", data)).isTrue()
    ring(callId = -1)

    val call = calls.call.value!!
    assertThat(call.recipientId).isEqualTo(gateway)
    assertThat(call.pluginName).isEqualTo("FIRST")
    assertThat(call.details).isEqualTo("Alice · +1202 · to 101")
    assertThat(calls.callerOf(gateway)).isEqualTo("Alice")
    assertThat(call.way).isEqualTo("+1202 · to 101")
    assertThat(calls.callerOf(friend)).isNull()

    calls.onState(-1, "ringing", null)
    calls.onState(-1, "connected", null)
    calls.onOpaqueMessage(gateway, "aci", """{"more":1}""".toByteArray())
    calls.onState(8, "ended", "error")
    calls.onState(-1, "ended", "remote_hangup")
    calls.onState(-1, "ended", "error")
    settle()
    val id = "18446744073709551615"
    assertThat(received).containsExactly(
      "first onCallIncoming $id ${String(data)}",
      "first onCallStateChanged $id ringing null",
      "first onCallStateChanged $id connected null",
      """first onDataChannelMessage $id {"more":1}""",
      "first onCallStateChanged $id ended remote_hangup"
    )
    assertThat(calls.call.value).isNull()
  }

  @Test
  fun `a plugin learns nothing of calls without data for plugins`() {
    answers["first"] = { """{"action":"modify"}""" }
    assertThat(calls.onOpaqueMessage(gateway, "aci", byteArrayOf(10, 2, 3))).isFalse()
    assertThat(calls.onOpaqueMessage(gateway, "aci", null)).isFalse()
    ring()
    // From somebody else, or too long ago.
    calls.onOpaqueMessage(gateway, "aci", data)
    ring(from = friend)
    now += 61_000
    ring()
    // Too large: dropped, and not passed to Signal either.
    assertThat(calls.onOpaqueMessage(gateway, "aci", "{".repeat(4097).toByteArray())).isTrue()
    ring()
    settle()
    assertThat(received).isEmpty()
    assertThat(calls.call.value).isNull()
  }

  @Test
  fun `the data is used for one call only`() {
    answers["first"] = { """{"action":"pass"}""" }
    calls.onOpaqueMessage(gateway, "aci", data)
    ring()
    ring(callId = 8)
    assertThat(received).containsExactly("first onCallIncoming 7 ${String(data)}")
  }

  @Test
  fun `a call that ends while the plugin is asked about it does not get the data of the next one`() {
    answers["first"] = { Thread.sleep(300); """{"action":"modify"}""" }
    calls.onOpaqueMessage(gateway, "aci", data)
    calls.onIncomingCall(gateway, 7, isVideo = false)
    Thread.sleep(50)
    calls.onState(7, "ended", "error")
    calls.onOpaqueMessage(gateway, "aci", """{"caller":"Bob"}""".toByteArray())
    Thread.sleep(500)
    assertThat(calls.call.value).isNull()
    ring(callId = 8)
    assertThat(calls.call.value?.callId).isEqualTo("8")
    assertThat(received).containsExactly(
      "first onCallIncoming 7 ${String(data)}",
      "first onCallStateChanged 7 ended error",
      """first onCallIncoming 8 {"caller":"Bob"}"""
    )
  }

  @Test
  fun `the next plugin is asked only when the one before does not take the call`() {
    answers["first"] = { """{"action":"pass"}""" }
    answers["second"] = { """{"action":"modify","enriched_name":"Bob"}""" }
    calls.onOpaqueMessage(gateway, "aci", data)
    ring()
    assertThat(calls.call.value?.pluginId).isEqualTo("second")

    received.clear()
    calls.onState(7, "ended", "declined")
    answers["first"] = { """{"action":"modify"}""" }
    calls.onOpaqueMessage(gateway, "aci", data)
    ring(callId = 8)
    assertThat(received).containsExactly("second onCallStateChanged 7 ended declined", "first onCallIncoming 8 ${String(data)}")
    assertThat(calls.call.value?.pluginId).isEqualTo("first")
  }

  @Test
  fun `a plugin that does not answer delays the call for a short time and is told that it is over`() {
    answers["first"] = { Thread.sleep(4000); """{"action":"modify"}""" }
    calls.onOpaqueMessage(gateway, "aci", data)
    val start = System.nanoTime()
    ring()
    assertThat((System.nanoTime() - start) / 1_000_000).isBetween(1000, 2500)
    settle()
    assertThat(calls.call.value).isNull()
    assertThat(received).containsExactly("first onCallIncoming 7 ${String(data)}", "first onCallStateChanged 7 ended timeout")
  }

  @Test
  fun `a plugin that is still starting is waited for`() {
    answers["first"] = { """{"action":"modify"}""" }
    connected = emptySet()
    calls.onOpaqueMessage(gateway, "aci", data)
    calls.onIncomingCall(gateway, 7, isVideo = false)
    Thread.sleep(300)
    connected = setOf("first")
    calls.awaitAnnouncement()
    assertThat(calls.call.value?.callId).isEqualTo("7")
  }

  @Test
  fun `nothing waits when there is no plugin`() {
    calls.onOpaqueMessage(gateway, "aci", data)
    val start = System.nanoTime()
    ring()
    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(500)
    assertThat(calls.call.value).isNull()
  }

  @Test
  fun `what a plugin says about the caller cannot change the text around it`() {
    answers["first"] = { """{"action":"modify","enriched_name":"\u202eecilA\n","enriched_number":"${"1".repeat(300)}","enriched_subtitle":" \u200f "}""" }
    calls.onOpaqueMessage(gateway, "aci", data)
    ring()
    assertThat(calls.call.value?.name).isEqualTo("ecilA")
    assertThat(calls.call.value?.number?.length).isEqualTo(100)
    assertThat(calls.call.value?.subtitle).isNull()
  }

  @Test
  fun `a call that a plugin asked for gets its id when it starts`() = runBlocking {
    val expected = PluginCall("first", "FIRST", gateway, callId = null, name = null, number = "100")
    assertThat(calls.begin(expected)).isTrue()
    assertThat(calls.begin(expected)).isFalse()
    val id = CoroutineScope(Dispatchers.IO).async { calls.started(expected) }
    // Another call is not the one.
    calls.onOutgoingCall(friend, 4)
    Thread.sleep(100)
    assertThat(id.isActive).isTrue()
    calls.onOutgoingCall(gateway, -2)
    assertThat(id.await()).isEqualTo("18446744073709551614")
    calls.onState(-2, "ended", "busy")
    settle()
    assertThat(received).containsExactly("first onCallStateChanged 18446744073709551614 ended busy")
  }

  @Test
  fun `addresses are told apart`() {
    fun scope(vararg addresses: String) = PluginNetwork.scopeOf(addresses.map(InetAddress::getByName))
    assertThat(scope("203.0.113.5")).isEqualTo(AddressScope.INTERNET)
    assertThat(scope("203.0.113.5", "10.0.0.1")).isEqualTo(AddressScope.LOCAL_NETWORK)
    assertThat(scope("192.168.1.2")).isEqualTo(AddressScope.LOCAL_NETWORK)
    assertThat(scope("fd00::1")).isEqualTo(AddressScope.LOCAL_NETWORK)
    assertThat(scope("2001:db8::1")).isEqualTo(AddressScope.INTERNET)
    assertThat(scope("127.0.0.1")).isEqualTo(AddressScope.THIS_DEVICE)
    assertThat(scope("203.0.113.5", "::1")).isEqualTo(AddressScope.THIS_DEVICE)
    assertThat(scope("0.0.0.0")).isEqualTo(AddressScope.THIS_DEVICE)
    assertThat(PluginMethods.ON_CALL_INCOMING).isEqualTo("plugin/onCallIncoming")
  }
}
