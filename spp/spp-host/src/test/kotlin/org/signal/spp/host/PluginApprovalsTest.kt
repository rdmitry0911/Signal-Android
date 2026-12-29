package org.signal.spp.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.signal.spp.host.PluginApprovals.Status
import org.signal.spp.protocol.PluginManifest
import org.signal.spp.protocol.PluginMeta
import org.signal.spp.protocol.RequestCapability
import java.io.File

class PluginApprovalsTest {

  @get:Rule
  val folder = TemporaryFolder()

  private lateinit var file: File
  private lateinit var approvals: PluginApprovals

  @Before
  fun setUp() {
    file = File(folder.root, "approvals.json")
    approvals = PluginApprovals(file)
  }

  @Test
  fun `a plugin without a decision gets nothing`() {
    val result = approvals.evaluate(plugin("read" to true, "notify" to false))
    assertFalse(result.approved)
    assertTrue((result.grantedRequired + result.grantedOptional).isEmpty())
    assertFalse("also one that asks for nothing", approvals.evaluate(plugin()).approved)
  }

  @Test
  fun `the user can switch off optional capabilities only`() {
    val plugin = plugin("read" to true, "notify" to false, "sync" to false)
    approvals.allow(plugin, switchedOff = setOf("read", "notify"))

    val result = approvals.evaluate(plugin)
    assertTrue(result.approved)
    assertEquals(setOf("read"), result.grantedRequired)
    assertEquals(setOf("sync"), result.grantedOptional)
    assertEquals(listOf(DeniedCapability("notify", PluginApprovals.DENIED_BY_USER)), result.deniedOptional)
    assertEquals(Status.Allowed, approvals.status(plugin))
  }

  @Test
  fun `the decision survives a restart`() {
    val plugin = plugin("read" to true)
    approvals.allow(plugin, emptySet())
    assertTrue(PluginApprovals(file).evaluate(plugin).approved)
  }

  @Test
  fun `another certificate or package has to be approved again`() {
    val plugin = plugin("read" to true)
    approvals.allow(plugin, emptySet())

    for (other in listOf(plugin.copy(certificate = "bb"), plugin.copy(packageName = "org.other"))) {
      assertFalse(approvals.evaluate(other).approved)
      assertEquals(Status.New, approvals.status(other))
      assertEquals("aa", approvals.replaces(other)?.certificate)
    }
  }

  @Test
  fun `refusing a changed plugin keeps the approval of the original, allowing it does not`() {
    val plugin = plugin("read" to true)
    val changed = plugin.copy(certificate = "bb")
    approvals.allow(plugin, emptySet())

    approvals.refuse(changed)
    assertEquals(Status.Refused, approvals.status(changed))
    assertTrue(approvals.evaluate(plugin).approved)

    approvals.allow(changed, emptySet())
    assertTrue(approvals.evaluate(changed).approved)
    assertFalse(approvals.evaluate(plugin).approved)
  }

  @Test
  fun `an approval can be withdrawn`() {
    val plugin = plugin("read" to true)
    approvals.allow(plugin, emptySet())
    approvals.refuse(plugin)
    assertFalse(approvals.evaluate(plugin).approved)
    assertNull(approvals.replaces(plugin))
  }

  @Test
  fun `a new version is asked about its new capabilities only`() {
    approvals.allow(plugin("read" to true, "notify" to false), switchedOff = setOf("notify"))

    val withOptional = plugin("read" to true, "notify" to false, "sync" to false)
    assertEquals(setOf("sync"), approvals.undecided(withOptional))
    assertEquals(Status.MoreCapabilities, approvals.status(withOptional))
    assertTrue("it runs without the new one", approvals.evaluate(withOptional).let { it.approved && it.deniedRequired.isEmpty() })

    val withRequired = plugin("read" to true, "notify" to false, "delete" to true)
    assertEquals(setOf("delete"), approvals.undecided(withRequired))
    assertEquals(listOf("delete"), approvals.evaluate(withRequired).deniedRequired.map { it.capability })
  }

  @Test
  fun `an optional capability that was switched off is asked for again when it becomes required`() {
    approvals.allow(plugin("notify" to false), switchedOff = setOf("notify"))
    assertEquals(setOf("notify"), approvals.undecided(plugin("notify" to true)))
  }

  @Test
  fun `a damaged file means that the user is asked again`() {
    file.writeText("{")
    assertEquals(Status.New, PluginApprovals(file).status(plugin("read" to true)))
  }

  private fun plugin(vararg requests: Pair<String, Boolean>) = PluginDiscovery.DiscoveredPlugin(
    packageName = "org.example",
    serviceName = "org.example.Service",
    manifest = PluginManifest(
      plugin = PluginMeta(id = "org.example.plugin", name = "Example", version = "1"),
      requests = requests.associate { (name, required) -> name to RequestCapability(required = required) }
    ),
    certificate = "aa"
  )
}
