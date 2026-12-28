/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.spp.ui

import android.app.Application
import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import java.io.ByteArrayOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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

  private fun makePngDataUri(): String {
    val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
      setPixel(0, 0, 0xFF000000.toInt())
    }
    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
  }
}
