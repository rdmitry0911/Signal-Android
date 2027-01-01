package org.signal.spp.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.signal.spp.protocol.ButtonStyle
import org.signal.spp.protocol.InputType
import org.signal.spp.protocol.TextStyle
import org.signal.spp.protocol.UiAction
import org.signal.spp.protocol.UiComponent
import org.signal.spp.protocol.UiDescriptor
import org.signal.spp.protocol.inputValues

/**
 * Renders a UiDescriptor tree as Jetpack Compose components.
 * Wire-compatible with the React renderer on desktop.
 *
 * [inputs] holds the typed values by the name of the input. The caller keeps it only in memory: it can
 * contain passwords.
 */
@Composable
fun PluginUiRenderer(
  descriptor: UiDescriptor,
  onAction: (UiAction) -> Unit,
  modifier: Modifier = Modifier,
  inputs: MutableMap<String, String> = remember(descriptor) { mutableStateMapOf<String, String>().apply { putAll(descriptor.root.inputValues()) } }
) {
  Column(modifier = modifier.padding(16.dp)) {
    RenderComponent(descriptor.root, inputs, onAction)
  }
}

@Composable
private fun RenderComponent(component: UiComponent, inputs: MutableMap<String, String>, onAction: (UiAction) -> Unit) {
  when (component) {
    is UiComponent.Vstack -> {
      Column(verticalArrangement = Arrangement.spacedBy((component.spacing ?: 8).dp)) {
        component.children.forEach { child -> RenderComponent(child, inputs, onAction) }
      }
    }

    is UiComponent.Hstack -> {
      Row(horizontalArrangement = Arrangement.spacedBy((component.spacing ?: 8).dp)) {
        component.children.forEach { child ->
          // A wide child takes what the others leave, and does not push them off the screen.
          val isWide = child is UiComponent.Input ||
            (child is UiComponent.Button && (child.style == ButtonStyle.Primary || child.style == ButtonStyle.Danger))
          if (isWide) {
            Box(modifier = Modifier.weight(1f)) { RenderComponent(child, inputs, onAction) }
          } else {
            RenderComponent(child, inputs, onAction)
          }
        }
      }
    }

    is UiComponent.Text -> {
      val style = when (component.style) {
        TextStyle.Title -> MaterialTheme.typography.titleLarge
        TextStyle.Subtitle -> MaterialTheme.typography.titleMedium
        TextStyle.Body -> MaterialTheme.typography.bodyLarge
        TextStyle.Caption -> MaterialTheme.typography.bodySmall
        TextStyle.Monospace -> MaterialTheme.typography.bodyMedium
        null -> MaterialTheme.typography.bodyLarge
      }
      val color = component.color?.let { parseColor(it) } ?: Color.Unspecified
      Text(text = component.value, style = style, color = color)
    }

    is UiComponent.Button -> {
      when (component.style) {
        ButtonStyle.Primary -> {
          Button(onClick = { onAction(component.action) }, modifier = Modifier.fillMaxWidth()) {
            Text(component.title)
          }
        }
        ButtonStyle.Danger -> {
          Button(
            onClick = { onAction(component.action) },
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth()
          ) {
            Text(component.title)
          }
        }
        ButtonStyle.Ghost -> {
          TextButton(onClick = { onAction(component.action) }) {
            Text(component.title)
          }
        }
        ButtonStyle.Secondary, null -> {
          OutlinedButton(onClick = { onAction(component.action) }) {
            Text(component.title)
          }
        }
      }
    }

    is UiComponent.Input -> {
      val name = component.name
      val isPassword = component.inputType == InputType.Password
      TextField(
        value = if (name != null) inputs[name].orEmpty() else component.value.orEmpty(),
        onValueChange = { if (name != null) inputs[name] = it },
        readOnly = name == null,
        singleLine = true,
        placeholder = { Text(component.placeholder) },
        visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
          autoCorrectEnabled = false,
          keyboardType = when (component.inputType) {
            InputType.Phone -> KeyboardType.Phone
            InputType.Number -> KeyboardType.Number
            InputType.Password -> KeyboardType.Password
            InputType.Text, null -> KeyboardType.Text
          }
        ),
        modifier = Modifier.fillMaxWidth()
      )
    }

    is UiComponent.ComponentList -> {
      Column {
        component.items.forEach { item ->
          ListItem(
            headlineContent = { Text(item.title) },
            supportingContent = item.subtitle?.let { { Text(it) } },
            trailingContent = item.indicator?.let { { Text("●", color = parseColor(it)) } },
            modifier = Modifier.then(
              if (item.action != null) Modifier.clickable { onAction(item.action!!) }
              else Modifier
            )
          )
        }
      }
    }

    is UiComponent.Divider -> {
      HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    }

    is UiComponent.Spacer -> {
      Spacer(modifier = Modifier.height((component.size ?: 16).dp))
    }

    is UiComponent.Grid -> {
      val columns = component.columns.coerceIn(1, 12)
      Column {
        component.children.chunked(columns).forEach { row ->
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            row.forEach { child ->
              Box(modifier = Modifier.weight(1f), propagateMinConstraints = true) { RenderComponent(child, inputs, onAction) }
            }
            repeat(columns - row.size) { Spacer(modifier = Modifier.weight(1f)) }
          }
        }
      }
    }

    is UiComponent.Image -> {
      val bitmap = decodeDataUriBitmap(component.src)
      if (bitmap != null) {
        Image(
          bitmap = bitmap.asImageBitmap(),
          contentDescription = "Plugin image",
          modifier = Modifier.size((component.width ?: 240).dp, (component.height ?: 240).dp)
        )
      } else {
        Text("[Image: ${component.src}]", style = MaterialTheme.typography.bodySmall)
      }
    }

    is UiComponent.Indicator -> {
      val progress = component.progress
      if (progress == null) {
        Text("● ${component.label ?: ""}", color = parseColor(component.color))
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(component.label ?: "", style = MaterialTheme.typography.bodyMedium)
          LinearProgressIndicator(
            progress = { progress.coerceIn(0, 100) / 100f },
            // Gray is ordinary work.
            color = if (component.color == "gray") MaterialTheme.colorScheme.primary else parseColor(component.color),
            // The label is read instead.
            modifier = Modifier.fillMaxWidth().clearAndSetSemantics { testTag = "progress" }
          )
        }
      }
    }
  }
}

private fun decodeDataUriBitmap(src: String): android.graphics.Bitmap? {
  if (!src.startsWith("data:image/")) {
    return null
  }
  val payload = src.substringAfter("base64,", missingDelimiterValue = "")
  if (payload.isEmpty()) {
    return null
  }

  return try {
    val bytes = Base64.decode(payload, Base64.DEFAULT)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
  } catch (_: Exception) {
    null
  }
}

private fun parseColor(hex: String): Color {
  return try {
    // Also names like "green".
    if (!hex.startsWith("#")) return Color(android.graphics.Color.parseColor(hex))
    val cleaned = hex.removePrefix("#")
    val colorLong = cleaned.toLong(16)
    when (cleaned.length) {
      6 -> Color(0xFF000000 or colorLong)
      8 -> Color(colorLong)
      else -> Color.Unspecified
    }
  } catch (_: Exception) {
    Color.Unspecified
  }
}
