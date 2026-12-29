/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.spp.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.spp.host.PluginApprovals
import org.signal.spp.host.PluginDiscovery
import org.signal.spp.protocol.PluginManifest
import org.signal.spp.protocol.PluginMeta
import org.signal.spp.protocol.RequestCapability
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PluginConsentScreenTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @get:Rule
  val folder = TemporaryFolder()

  private val plugin = PluginDiscovery.DiscoveredPlugin(
    packageName = "org.example",
    serviceName = "org.example.Service",
    manifest = PluginManifest(
      plugin = PluginMeta(id = "org.example.plugin", name = "Example", version = "1"),
      requests = mapOf(
        "signal/read" to RequestCapability(description = "Read the list", reason = "Show the list", required = true),
        "signal/notify" to RequestCapability(description = "Notify", reason = "Tell you about news")
      )
    ),
    certificate = "aabbccdd"
  )

  @Test
  fun `shows who asks for what, and only an optional capability has a switch`() {
    var switchedOff: Set<String>? = null
    show(PluginApprovals(File(folder.root, "a"))) { switchedOff = it }

    val texts = listOf("Allow Example to run?", "1", "org.example", "aabb ccdd", "Example asks for:", "Read the list", "Show the list", "Required", "Notify")
    for (text in texts + listOf("Don't allow", "Not now")) {
      composeTestRule.onNodeWithText(text).assertExists()
    }
    composeTestRule.onNodeWithText("Allow it only if you trust the developer.", substring = true).assertExists()
    composeTestRule.onNodeWithContentDescription("Allow: Read the list").assertDoesNotExist()

    composeTestRule.onNodeWithContentDescription("Allow: Notify").performScrollTo().performClick()
    composeTestRule.onNodeWithText("Allow").performScrollTo().performClick()
    assertEquals(setOf("signal/notify"), switchedOff)
  }

  @Test
  fun `warns about a changed certificate`() {
    val approvals = PluginApprovals(File(folder.root, "a"))
    approvals.allow(plugin.copy(certificate = "11112222"), emptySet())
    show(approvals) {}
    composeTestRule.onNodeWithText("1111 2222", substring = true).assertExists()
  }

  @Test
  fun `an update asks for the new capabilities only`() {
    val approvals = PluginApprovals(File(folder.root, "a"))
    approvals.allow(plugin.copy(manifest = plugin.manifest.copy(requests = plugin.manifest.requests.filterKeys { it == "signal/read" })), emptySet())
    show(approvals) {}
    composeTestRule.onNodeWithText("The new version of Example also asks for:").assertExists()
    composeTestRule.onNodeWithText("Notify").assertExists()
    composeTestRule.onNodeWithText("Read the list").assertDoesNotExist()
  }

  @Test
  fun `an allowed plugin can be changed or withdrawn`() {
    val approvals = PluginApprovals(File(folder.root, "a"))
    approvals.allow(plugin, setOf("signal/notify"))
    var switchedOff: Set<String>? = null
    show(approvals) { switchedOff = it }
    composeTestRule.onNodeWithText("Withdraw permission").assertExists()
    composeTestRule.onNodeWithText("Don't allow").assertDoesNotExist()
    composeTestRule.onNodeWithContentDescription("Allow: Notify").performScrollTo().performClick()
    composeTestRule.onNodeWithText("Save").performScrollTo().performClick()
    assertEquals(emptySet<String>(), switchedOff)
  }

  private fun show(approvals: PluginApprovals, onAllow: (Set<String>) -> Unit) {
    composeTestRule.setContent {
      MaterialTheme {
        PluginConsentScreen(plugin = plugin, approvals = approvals, onAllow = onAllow, onRefuse = {}, onDismiss = {})
      }
    }
  }
}
