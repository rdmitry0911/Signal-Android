package org.signal.spp.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Plugin manifest — wire-compatible with signal-plugin.toml from desktop.
 * On Android, stored as JSON resource in plugin APK's meta-data.
 */

@Serializable
data class PluginManifest(
  val plugin: PluginMeta,
  val requests: Map<String, RequestCapability> = emptyMap(),
  val provides: Map<String, ProvideDeclaration> = emptyMap(),
  val lifecycle: LifecycleConfig = LifecycleConfig()
)

@Serializable
data class PluginMeta(
  val id: String,
  val name: String,
  val version: String,
  @SerialName("spp_version") val sppVersion: String = "^2.0",
  val type: String = "daemon",
  val description: String? = null,
  val author: String? = null,
  val icon: String? = null
)

@Serializable
data class RequestCapability(
  val description: String? = null,
  val reason: String? = null,
  val required: Boolean = false
)

@Serializable
data class ProvideDeclaration(
  val method: String,
  val description: String? = null,
  val slot: String? = null,
  val trigger: String? = null,
  val priority: Int? = null
)

@Serializable
data class LifecycleConfig(
  @SerialName("start_on") val startOn: List<String> = emptyList(),
  @SerialName("keep_alive") val keepAlive: Boolean = false,
  @SerialName("restart_on_crash") val restartOnCrash: Boolean = true,
  @SerialName("max_restart_attempts") val maxRestartAttempts: Int = 3
)
