package org.signal.spp.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the SPP capability gate enforcement contract used by
 * Android `PluginHostBinder` (ANDROID_UI_E2E_001 A4c.1 v2 host
 * authorization layer). Per audit decision
 * `commit-approval/decisions/COMMIT_DECISION_req_20260501T180700Z_android_ui_e2e_a4c_1_plugin_link_ui.md`
 * blocking findings #1 and #2: the host-side binder must be
 * scoped to the connected plugin identity and reject
 * unauthorized methods with a permission error before reaching
 * the platform handler.
 */
class SignalCapabilityGateTest {

  @Test
  fun approvedMethodIsAllowed() {
    val decision = SignalCapabilityGate.evaluate(
      pluginId = "org.test.plugin",
      method = "signal/linkDevice",
      approvedMethods = setOf("signal/linkDevice", "signal/getProfile")
    )
    assertEquals(SignalCapabilityGate.Decision.Allow, decision)
  }

  @Test
  fun unapprovedMethodIsDeniedWithPluginIdAndMethodInMessage() {
    val decision = SignalCapabilityGate.evaluate(
      pluginId = "org.test.plugin",
      method = "signal/linkDevice",
      approvedMethods = setOf("signal/getProfile") // signal/linkDevice NOT approved
    )
    assertTrue(decision is SignalCapabilityGate.Decision.Deny)
    val deny = decision as SignalCapabilityGate.Decision.Deny
    assertEquals("org.test.plugin", deny.pluginId)
    assertEquals("signal/linkDevice", deny.method)
    assertTrue(
      "denial message must mention the plugin id",
      deny.message.contains("org.test.plugin")
    )
    assertTrue(
      "denial message must mention the method",
      deny.message.contains("signal/linkDevice")
    )
    // Message format is part of the contract — verifier scripts
    // grep for it.
    assertEquals(
      "Method 'signal/linkDevice' not approved for plugin 'org.test.plugin'",
      deny.message
    )
  }

  @Test
  fun signingABackupNeedsThePermissionToExportOne() {
    fun decide(vararg approved: String) = SignalCapabilityGate.evaluate("org.test.plugin", "signal/signBackupStatement", approved.toSet())
    assertEquals(SignalCapabilityGate.Decision.Allow, decide("signal/exportLocalBackup"))
    assertTrue(decide("signal/importLocalBackup", "signal/signBackupStatement") is SignalCapabilityGate.Decision.Deny)
  }

  @Test
  fun emptyApprovedSetDeniesAnyMethod() {
    val decision = SignalCapabilityGate.evaluate(
      pluginId = "org.test.plugin.empty",
      method = "signal/getProfile",
      approvedMethods = emptySet()
    )
    assertTrue(decision is SignalCapabilityGate.Decision.Deny)
  }

  @Test
  fun pluginsHaveIndependentCapabilitySets() {
    // Plugin A approves signal/linkDevice; Plugin B approves
    // signal/getProfile. Each plugin's capability set is
    // independently checked; cross-plugin grant inheritance
    // must NOT happen.
    val approvedA = setOf("signal/linkDevice")
    val approvedB = setOf("signal/getProfile")

    // A calling its own approved method: Allow.
    assertEquals(
      SignalCapabilityGate.Decision.Allow,
      SignalCapabilityGate.evaluate("org.test.plugin.A", "signal/linkDevice", approvedA)
    )
    // A calling B's approved method: Deny — does not inherit.
    val aCallsB = SignalCapabilityGate.evaluate(
      "org.test.plugin.A", "signal/getProfile", approvedA
    )
    assertTrue(aCallsB is SignalCapabilityGate.Decision.Deny)
    assertEquals("org.test.plugin.A", (aCallsB as SignalCapabilityGate.Decision.Deny).pluginId)

    // B calling A's approved method: Deny — does not inherit.
    val bCallsA = SignalCapabilityGate.evaluate(
      "org.test.plugin.B", "signal/linkDevice", approvedB
    )
    assertTrue(bCallsA is SignalCapabilityGate.Decision.Deny)
    assertEquals("org.test.plugin.B", (bCallsA as SignalCapabilityGate.Decision.Deny).pluginId)

    // B calling its own approved method: Allow.
    assertEquals(
      SignalCapabilityGate.Decision.Allow,
      SignalCapabilityGate.evaluate("org.test.plugin.B", "signal/getProfile", approvedB)
    )
  }

  @Test
  fun denialResponseUsesCanonicalErrorCode() {
    val deny = SignalCapabilityGate.Decision.Deny(
      pluginId = "org.test.plugin",
      method = "signal/linkDevice",
      message = "Method 'signal/linkDevice' not approved for plugin 'org.test.plugin'"
    )
    val response = SignalCapabilityGate.denialResponse(id = 42, deny = deny)
    assertEquals(42L, response.id)
    assertNull("denial response must not have a result", response.result)
    val error = response.error
    assertNotNull(error)
    assertEquals(SignalCapabilityGate.ERROR_CAPABILITY_DENIED, error?.code)
    assertEquals(deny.message, error?.message)
  }

  @Test
  fun errorCapabilityDeniedConstantIsStable() {
    // -32001 is reserved for the SPP capability-denied semantic
    // and must not collide with kotlinx serializer codes
    // (-32700 parse error, -32600 invalid request, -32601
    // method not found, -32602 invalid params, -32603 internal
    // error). Verifier scripts assert this code.
    assertEquals(-32001, SignalCapabilityGate.ERROR_CAPABILITY_DENIED)
  }
}
