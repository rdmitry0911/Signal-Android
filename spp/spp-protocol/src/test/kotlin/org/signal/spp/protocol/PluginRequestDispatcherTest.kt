package org.signal.spp.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pins the FULL plugin->donor JSON-RPC dispatcher boundary
 * (parse → MP-011 capability gate → handler invocation →
 * response encode) used by Android `PluginHostBinder.sendMessage`.
 *
 * Per audit decision
 * `commit-approval/decisions/COMMIT_DECISION_req_20260501T185300Z_android_ui_e2e_a4c_1_plugin_link_ui_v2.md`
 * finding #1: the v2 tests exercised only the
 * `SignalCapabilityGate` helper (set membership) and bypassed
 * the actual binder boundary. These tests dispatch full JSON-RPC
 * messages through the same code path
 * `PluginHostBinder.sendMessage` calls — proving allowed
 * methods reach a fake handler, denied methods short-circuit
 * with -32001 and never invoke the handler, and two plugins
 * with different approved sets cannot reuse each other's
 * authorization at the dispatcher layer.
 */
class PluginRequestDispatcherTest {

  /**
   * Fake handler that records every invocation. Tests assert
   * `calls.isEmpty()` on the denial path and `calls.size == 1`
   * on the allow path.
   */
  private class RecordingHandler : PluginRequestDispatcher.Handler {
    val calls = mutableListOf<Pair<String, JsonElement?>>()
    val invocationCount = AtomicInteger(0)
    override suspend fun handle(method: String, params: JsonElement?): JsonElement {
      invocationCount.incrementAndGet()
      calls += (method to params)
      return buildJsonObject { put("ok", true); put("echoed_method", method) }
    }
  }

  private fun encodeRequest(id: Long, method: String, paramsJson: String? = null): String {
    val params = paramsJson ?: "null"
    return """{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}"""
  }

  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun approvedSignalLinkDeviceReachesHandlerAndReturnsSuccess() {
    val handler = RecordingHandler()
    val response = PluginRequestDispatcher.dispatchBlocking(
      jsonRpcMessage = encodeRequest(7, "signal/linkDevice", """{"device_name":"Test"}"""),
      pluginId = "org.test.plugin",
      approvedMethods = setOf("signal/linkDevice", "signal/getProfile"),
      handler = handler
    )
    val obj = json.parseToJsonElement(response).jsonObject
    assertEquals(7L, obj["id"]?.jsonPrimitive?.content?.toLong())
    assertNotNull("approved method must produce result", obj["result"])
    assertNull("approved method must not produce error", obj["error"])
    val result = obj["result"]!!.jsonObject
    assertEquals("signal/linkDevice", result["echoed_method"]?.jsonPrimitive?.content)
    assertEquals(1, handler.invocationCount.get())
    assertEquals("signal/linkDevice", handler.calls[0].first)
  }

  @Test
  fun deniedSignalLinkDeviceReturnsCapabilityDeniedAndDoesNotInvokeHandler() {
    val handler = RecordingHandler()
    val response = PluginRequestDispatcher.dispatchBlocking(
      jsonRpcMessage = encodeRequest(11, "signal/linkDevice"),
      pluginId = "org.test.plugin.unprivileged",
      approvedMethods = setOf("signal/getProfile"), // signal/linkDevice NOT approved
      handler = handler
    )
    val obj = json.parseToJsonElement(response).jsonObject
    assertEquals(11L, obj["id"]?.jsonPrimitive?.content?.toLong())
    val error = obj["error"]?.jsonObject
    assertNotNull("denied method must produce error", error)
    assertEquals(
      SignalCapabilityGate.ERROR_CAPABILITY_DENIED,
      error?.get("code")?.jsonPrimitive?.content?.toInt()
    )
    val message = error?.get("message")?.jsonPrimitive?.content ?: ""
    assertTrue("denial message must include plugin id", message.contains("org.test.plugin.unprivileged"))
    assertTrue("denial message must include method", message.contains("signal/linkDevice"))
    assertEquals(
      "Method 'signal/linkDevice' not approved for plugin 'org.test.plugin.unprivileged'",
      message
    )
    assertEquals(
      "denied method must NOT reach the handler",
      0, handler.invocationCount.get()
    )
    assertTrue(handler.calls.isEmpty())
  }

  @Test
  fun emptyApprovedSetDeniesAndDoesNotInvokeHandler() {
    val handler = RecordingHandler()
    val response = PluginRequestDispatcher.dispatchBlocking(
      jsonRpcMessage = encodeRequest(3, "signal/getProfile"),
      pluginId = "org.test.plugin.empty",
      approvedMethods = emptySet(),
      handler = handler
    )
    val obj = json.parseToJsonElement(response).jsonObject
    assertEquals(
      SignalCapabilityGate.ERROR_CAPABILITY_DENIED,
      obj["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content?.toInt()
    )
    assertEquals(0, handler.invocationCount.get())
  }

  @Test
  fun crossPluginGrantInheritanceIsImpossibleAtDispatcherLayer() {
    // Plugin A approves only signal/linkDevice; Plugin B
    // approves only signal/getProfile. Each request is
    // dispatched with its own (pluginId, approvedMethods) tuple
    // — the dispatcher MUST NOT mix them. Even when two
    // dispatch calls happen sequentially, a request from
    // Plugin A asking for B's method MUST be denied, and vice
    // versa, because the dispatcher derives its decision from
    // the per-call (pluginId, approvedMethods) — never from
    // any cached state.
    val handlerA = RecordingHandler()
    val handlerB = RecordingHandler()

    val a1 = PluginRequestDispatcher.dispatchBlocking(
      encodeRequest(100, "signal/linkDevice"),
      pluginId = "org.test.plugin.A",
      approvedMethods = setOf("signal/linkDevice"),
      handler = handlerA
    )
    assertNotNull(json.parseToJsonElement(a1).jsonObject["result"])
    assertEquals(1, handlerA.invocationCount.get())

    // A asking for B's approved method while passing A's
    // capability set: denied.
    val a2 = PluginRequestDispatcher.dispatchBlocking(
      encodeRequest(101, "signal/getProfile"),
      pluginId = "org.test.plugin.A",
      approvedMethods = setOf("signal/linkDevice"),
      handler = handlerA
    )
    val a2obj = json.parseToJsonElement(a2).jsonObject
    assertEquals(
      SignalCapabilityGate.ERROR_CAPABILITY_DENIED,
      a2obj["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content?.toInt()
    )
    assertEquals("A's handler invocation count must NOT increase on denial", 1, handlerA.invocationCount.get())
    val a2msg = a2obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content ?: ""
    assertTrue("denial message must reference plugin A", a2msg.contains("org.test.plugin.A"))

    // B asking for A's approved method with B's capability
    // set: denied.
    val b1 = PluginRequestDispatcher.dispatchBlocking(
      encodeRequest(200, "signal/linkDevice"),
      pluginId = "org.test.plugin.B",
      approvedMethods = setOf("signal/getProfile"),
      handler = handlerB
    )
    val b1obj = json.parseToJsonElement(b1).jsonObject
    assertEquals(
      SignalCapabilityGate.ERROR_CAPABILITY_DENIED,
      b1obj["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content?.toInt()
    )
    assertEquals(0, handlerB.invocationCount.get())
    val b1msg = b1obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content ?: ""
    assertTrue("denial message must reference plugin B", b1msg.contains("org.test.plugin.B"))

    // B asking for B's approved method: allowed.
    val b2 = PluginRequestDispatcher.dispatchBlocking(
      encodeRequest(201, "signal/getProfile"),
      pluginId = "org.test.plugin.B",
      approvedMethods = setOf("signal/getProfile"),
      handler = handlerB
    )
    assertNotNull(json.parseToJsonElement(b2).jsonObject["result"])
    assertEquals(1, handlerB.invocationCount.get())
  }

  @Test
  fun handlerExceptionMapsToInternalErrorAndDoesNotLeakStackTrace() {
    val handler = PluginRequestDispatcher.Handler { _, _ ->
      throw RuntimeException("boom")
    }
    val response = PluginRequestDispatcher.dispatchBlocking(
      encodeRequest(99, "signal/linkDevice"),
      pluginId = "org.test.plugin",
      approvedMethods = setOf("signal/linkDevice"),
      handler = handler
    )
    val obj = json.parseToJsonElement(response).jsonObject
    val error = obj["error"]?.jsonObject
    assertNotNull(error)
    assertEquals(-32603, error?.get("code")?.jsonPrimitive?.content?.toInt())
    assertEquals("boom", error?.get("message")?.jsonPrimitive?.content)
  }

  @Test
  fun parseFailureReturnsParseErrorAndDoesNotInvokeHandler() {
    val handler = RecordingHandler()
    val response = PluginRequestDispatcher.dispatchBlocking(
      jsonRpcMessage = "not valid json",
      pluginId = "org.test.plugin",
      approvedMethods = setOf("signal/getProfile"),
      handler = handler
    )
    val obj = json.parseToJsonElement(response).jsonObject
    val error = obj["error"]?.jsonObject
    assertNotNull(error)
    assertEquals(-32700, error?.get("code")?.jsonPrimitive?.content?.toInt())
    assertEquals(0, handler.invocationCount.get())
  }

  @Test
  fun paramsAreForwardedVerbatimToHandlerOnAllowedPath() {
    val handler = RecordingHandler()
    val response = PluginRequestDispatcher.dispatchBlocking(
      jsonRpcMessage = encodeRequest(
        42,
        "signal/linkDevice",
        """{"device_name":"Phone","extra":{"k":"v"}}"""
      ),
      pluginId = "org.test.plugin",
      approvedMethods = setOf("signal/linkDevice"),
      handler = handler
    )
    val obj = json.parseToJsonElement(response).jsonObject
    assertNotNull(obj["result"])
    assertEquals(1, handler.invocationCount.get())
    val (method, params) = handler.calls[0]
    assertEquals("signal/linkDevice", method)
    assertNotNull("params must be forwarded as a JsonElement", params)
    val paramsObj = params!!.jsonObject
    assertEquals("Phone", paramsObj["device_name"]?.jsonPrimitive?.content)
    assertEquals("v", paramsObj["extra"]?.jsonObject?.get("k")?.jsonPrimitive?.content)
  }
}
