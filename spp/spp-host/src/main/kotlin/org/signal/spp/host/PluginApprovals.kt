package org.signal.spp.host

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * What the user decided about each plugin. A plugin is an application package together with its signing
 * certificate: another certificate, or another package with the same plugin id, is another plugin.
 *
 * Without a decision a plugin gets nothing and is not even started.
 */
class PluginApprovals(private val file: File) : GrantPolicy {

  @Serializable
  data class Decision(
    val pluginId: String,
    val packageName: String,
    val certificate: String,
    val allowed: Boolean,
    val granted: Set<String> = emptySet(),
    /** Optional capabilities that the user switched off. */
    val denied: Set<String> = emptySet()
  )

  enum class Status {
    /** The user was not asked yet, or was asked about another package or certificate. */
    New,

    /** Allowed, but this version asks for more than the user saw. */
    MoreCapabilities,
    Allowed,
    Refused
  }

  private val _decisions = MutableStateFlow(read())
  val decisions: StateFlow<List<Decision>> = _decisions

  fun decision(plugin: PluginDiscovery.DiscoveredPlugin): Decision? = _decisions.value.firstOrNull {
    it.pluginId == plugin.manifest.plugin.id && it.packageName == plugin.packageName && it.certificate == plugin.certificate
  }

  /** The allowed plugin that [plugin] would replace. The user should know about it before they decide. */
  fun replaces(plugin: PluginDiscovery.DiscoveredPlugin): Decision? = _decisions.value.firstOrNull {
    it.allowed && isRival(it, plugin)
  }

  fun status(plugin: PluginDiscovery.DiscoveredPlugin): Status {
    val decision = decision(plugin) ?: return Status.New
    return when {
      !decision.allowed -> Status.Refused
      undecided(plugin).isNotEmpty() -> Status.MoreCapabilities
      else -> Status.Allowed
    }
  }

  /** The requested capabilities that the user has to decide about before the plugin can use them. */
  fun undecided(plugin: PluginDiscovery.DiscoveredPlugin): Set<String> {
    val decision = decision(plugin)?.takeIf { it.allowed } ?: return plugin.manifest.requests.keys
    return plugin.manifest.requests.filter { (name, request) ->
      name !in decision.granted && (request.required || name !in decision.denied)
    }.keys
  }

  /** @param switchedOff optional capabilities that the plugin does not get. Required ones are ignored here. */
  @Synchronized
  @Throws(IOException::class)
  fun allow(plugin: PluginDiscovery.DiscoveredPlugin, switchedOff: Set<String>) {
    val denied = plugin.manifest.requests.filter { (name, request) -> !request.required && name in switchedOff }.keys
    save(plugin, allowed = true, granted = plugin.manifest.requests.keys - denied, denied = denied)
  }

  @Synchronized
  @Throws(IOException::class)
  fun refuse(plugin: PluginDiscovery.DiscoveredPlugin) = save(plugin, allowed = false, granted = emptySet(), denied = emptySet())

  /** Reports each requested capability as granted or denied. Undecided means denied. */
  override fun evaluate(plugin: PluginDiscovery.DiscoveredPlugin): GrantPolicyResult {
    val decision = decision(plugin)?.takeIf { it.allowed }
    val (required, optional) = plugin.manifest.requests.entries.partition { it.value.required }

    fun granted(requests: List<Map.Entry<String, *>>) = requests.map { it.key }.filter { decision != null && it in decision.granted }.toSet()
    fun denied(requests: List<Map.Entry<String, *>>) = requests.map { it.key }.filterNot { decision != null && it in decision.granted }
      .map { DeniedCapability(it, if (decision != null && it in decision.denied) DENIED_BY_USER else NOT_APPROVED) }

    return GrantPolicyResult(
      grantedRequired = granted(required),
      grantedOptional = granted(optional),
      deniedRequired = denied(required),
      deniedOptional = denied(optional),
      approved = decision != null
    )
  }

  private fun isRival(decision: Decision, plugin: PluginDiscovery.DiscoveredPlugin): Boolean {
    val same = decision.packageName == plugin.packageName && decision.certificate == plugin.certificate && decision.pluginId == plugin.manifest.plugin.id
    return !same && (decision.packageName == plugin.packageName || decision.pluginId == plugin.manifest.plugin.id)
  }

  private fun save(plugin: PluginDiscovery.DiscoveredPlugin, allowed: Boolean, granted: Set<String>, denied: Set<String>) {
    val decision = Decision(plugin.manifest.plugin.id, plugin.packageName, plugin.certificate, allowed, granted, denied)
    // Only one plugin can be allowed under an id. A refusal does not touch the one that is allowed.
    val others = _decisions.value.filter { it != decision(plugin) && !(allowed && isRival(it, plugin)) }
    val updated = others + decision

    val temp = File(file.parentFile, ".${file.name}.tmp")
    FileOutputStream(temp).use {
      it.write(json.encodeToString(ListSerializer(Decision.serializer()), updated).toByteArray())
      it.fd.sync()
    }
    if (!temp.renameTo(file)) throw IOException("Failed to save the decision about a plugin")
    _decisions.value = updated
  }

  // An unreadable file means that the user is asked again.
  private fun read(): List<Decision> = try {
    if (file.exists()) json.decodeFromString(ListSerializer(Decision.serializer()), file.readText()) else emptyList()
  } catch (_: Exception) {
    emptyList()
  }

  companion object {
    const val DENIED_BY_USER = "denied_by_user"
    const val NOT_APPROVED = "not_approved"
    private val json = Json { ignoreUnknownKeys = true }
  }
}
