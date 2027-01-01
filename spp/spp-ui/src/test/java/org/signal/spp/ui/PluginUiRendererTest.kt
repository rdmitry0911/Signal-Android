/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.spp.ui

import android.app.Application
import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.spp.protocol.ButtonStyle
import org.signal.spp.protocol.InputType
import org.signal.spp.protocol.UiAction
import org.signal.spp.protocol.UiComponent
import org.signal.spp.protocol.UiDescriptor

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PluginUiRendererTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `data uri image renders as an actual image`() {
    val descriptor = UiDescriptor(
      root = UiComponent.Image(src = makePngDataUri(), width = 64, height = 64)
    )

    composeTestRule.setContent {
      MaterialTheme {
        PluginUiRenderer(descriptor = descriptor, onAction = {})
      }
    }

    composeTestRule.onNodeWithContentDescription("Plugin image").assertIsDisplayed()
  }

  @Test
  fun `typed text goes to the inputs and a password is masked`() {
    val inputs = mutableStateMapOf<String, String>()
    val descriptor = UiDescriptor(
      root = UiComponent.Vstack(
        children = listOf(
          UiComponent.Input(name = "server", placeholder = "Server"),
          UiComponent.Input(name = "key", placeholder = "Key", inputType = InputType.Password)
        )
      )
    )

    composeTestRule.setContent {
      MaterialTheme {
        PluginUiRenderer(descriptor = descriptor, onAction = {}, inputs = inputs)
      }
    }
    composeTestRule.onNodeWithText("Server").performTextInput("https://a.example")
    composeTestRule.onNodeWithText("Key").performTextInput("secret")

    assertEquals(mapOf("server" to "https://a.example", "key" to "secret"), inputs.toMap())
    composeTestRule.onNodeWithText("https://a.example").assertExists()
    composeTestRule.onNode(hasSetTextAction() and isFocused()).assertTextEquals("••••••")
  }

  @Test
  fun `a wide button leaves room for its neighbours`() {
    val action = UiAction.Submit("x")
    val descriptor = UiDescriptor(
      root = UiComponent.Hstack(
        children = listOf(
          UiComponent.Button(title = "Wide", style = ButtonStyle.Primary, action = action),
          UiComponent.Button(title = "Small", style = ButtonStyle.Ghost, action = action)
        )
      )
    )

    composeTestRule.setContent {
      MaterialTheme {
        PluginUiRenderer(descriptor = descriptor, onAction = {})
      }
    }

    composeTestRule.onNodeWithText("Small").assertIsDisplayed()
  }

  @Test
  fun `a grid has columns of the same width`() {
    val keys = listOf("1", "2", "3", "4")
    composeTestRule.setContent {
      MaterialTheme {
        PluginUiRenderer(
          descriptor = UiDescriptor(root = UiComponent.Grid(columns = 3, children = keys.map { UiComponent.Button(title = it, action = UiAction.Submit(it)) })),
          onAction = {}
        )
      }
    }

    val bounds = keys.map { composeTestRule.onNodeWithText(it).fetchSemanticsNode().boundsInRoot }
    assertEquals(bounds[0].top, bounds[2].top)
    assertEquals(bounds[0].left, bounds[3].left)
    assertEquals(true, bounds[3].top >= bounds[0].bottom)
    for (it in bounds) assertEquals(bounds[0].width, it.width, 1f)
  }

  @Test
  fun `an indicator with progress is a bar, and its label is read`() {
    composeTestRule.setContent {
      MaterialTheme {
        PluginUiRenderer(
          descriptor = UiDescriptor(
            root = UiComponent.Vstack(
              children = listOf(
                UiComponent.Indicator(color = "gray", label = "Step 1 of 4, 40%", progress = 40),
                UiComponent.Indicator(color = "green", label = "Ready")
              )
            )
          ),
          onAction = {}
        )
      }
    }

    composeTestRule.onNodeWithText("Step 1 of 4, 40%").assertIsDisplayed()
    composeTestRule.onNodeWithTag("progress").assertIsDisplayed()
    composeTestRule.onNodeWithText("● Ready").assertIsDisplayed()
  }

  private fun makePngDataUri(): String {
    val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
      setPixel(0, 0, 0xFF000000.toInt())
    }
    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
  }
}
