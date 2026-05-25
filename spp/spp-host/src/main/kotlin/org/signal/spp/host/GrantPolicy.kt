package org.signal.spp.host

import androidx.annotation.VisibleForTesting
import org.signal.spp.protocol.PluginManifest
import java.util.concurrent.ConcurrentHashMap

/**
 * SPP grant-model extension (closure
 * rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection v4).
 *
 * The host-side abstraction that classifies each plugin-manifest-declared
 * `requests[cap]` entry into one of four buckets at handshake time:
 *   - grantedRequired   — declared with `required: true` AND policy granted.
 *   - grantedOptional   — declared with `required: false` (default) AND granted.
 *   - deniedRequired    — declared required AND policy denied. Per
 *     [PluginConnectionManager.connectPlugin], any non-empty `deniedRequired`
 *     REJECTS the handshake before bind completes — the plugin never receives
 *     a host binder and downstream callbacks never fire.
 *   - deniedOptional    — declared optional AND denied. Plugin still binds;
 *     plugin policy is responsible for short-circuiting the dependent feature
 *     (e.g. donor `signal/showNotification` denied → plugin's notification
 *     entry-guard logs `MP011_PREREQ_FEATURE_DEGRADED_<cap>_denied_*` and
 *     returns without invoking the donor surface).
 *
 * Production wiring uses [DefaultGrantPolicy] which grants every
 * manifest-declared capability and reports the manifest classification
 * verbatim. Localfixture tests substitute a `TestGrantPolicy` (defined in
 * the localfixture sourceSet's `LocalfixtureSeedReceiver`) that respects
 * the manifest-driven classification but applies a deny-list from a seed
 * action so the verifier can exercise the four-bucket outcomes
 * deterministically.
 *
 * The closure forbids policy-driven reclassification of a manifest-required
 * capability as optional — the bucket assignment derives from
 * `manifest.requests[cap].required` ALONE. Mutation of that flag for tests
 * goes through [ManifestMutationCacheForTest] (applied at PluginSystem.init
 * BEFORE registry.register AND BEFORE connectionManager.connectPlugin) so
 * BOTH paths see the same mutated PluginManifest.
 */
interface GrantPolicy {
  fun evaluate(pluginId: String, manifest: PluginManifest): GrantPolicyResult
}

data class GrantPolicyResult(
  val grantedRequired: Set<String>,
  val grantedOptional: Set<String>,
  val deniedRequired: List<DeniedCapability>,
  val deniedOptional: List<DeniedCapability>
)

data class DeniedCapability(val capability: String, val denialReason: String)

/**
 * Production default: grant every manifest-declared request; classify each
 * by `manifest.requests[cap].required` (true → grantedRequired, false →
 * grantedOptional). Denial sets are always empty.
 */
object DefaultGrantPolicy : GrantPolicy {
  override fun evaluate(pluginId: String, manifest: PluginManifest): GrantPolicyResult {
    val required = manifest.requests.filterValues { it.required }.keys.toSet()
    val optional = manifest.requests.filterValues { !it.required }.keys.toSet()
    return GrantPolicyResult(
      grantedRequired = required,
      grantedOptional = optional,
      deniedRequired = emptyList(),
      deniedOptional = emptyList()
    )
  }
}

/**
 * Localfixture-only manifest-mutation cache (closure
 * rinq-spp-grant-model-extension-required-vs-optional-and-handshake-rejection v4
 * §1.5.3 finding-#1 resolution).
 *
 * Holds per-plugin per-capability `required: Boolean` overrides applied by
 * [PluginSystem.init] (and the localfixture-only `restartPluginForTest`
 * path) to each `DiscoveredPlugin.manifest` BEFORE both
 * `registry.register` AND `connectionManager.connectPlugin` so the SAME
 * mutated `PluginManifest` instance reaches grant-policy evaluation AND
 * registry storage. This eliminates the v3 data-path mismatch where
 * registry-side mutation could not affect `GrantPolicy.evaluate`'s view
 * (since the evaluator reads `discovered.manifest`).
 *
 * Production builds never invoke [setOverrides]; the cache is empty in
 * production and [apply] returns the input `PluginManifest` reference
 * unchanged (same object reference, fast-path `===` check downstream).
 *
 * Test usage:
 *   - Localfixture seed action `ACTION_MUTATE_PARSED_MANIFEST_FOR_TEST`
 *     calls [setOverrides] for a plugin id with per-capability boolean
 *     overrides.
 *   - Localfixture seed action `ACTION_RESTART_PLUGIN_FOR_TEST` forces a
 *     fresh handshake so the mutation takes effect (a single
 *     `disconnectPlugin → register-with-apply → connectPlugin(copy)` cycle).
 *
 * No write-back to plugin APK / JSON manifest file — mutations live only in
 * this in-memory singleton for the localfixture process lifetime.
 */
@VisibleForTesting
object ManifestMutationCacheForTest {
  private val overrides: MutableMap<String, Map<String, Boolean>> = ConcurrentHashMap()

  /**
   * Replace the override map for [pluginId]. An empty map removes any prior
   * overrides for that plugin (subsequent [apply] returns the input manifest
   * unchanged).
   */
  fun setOverrides(pluginId: String, capabilityRequiredOverrides: Map<String, Boolean>) {
    if (capabilityRequiredOverrides.isEmpty()) {
      overrides.remove(pluginId)
    } else {
      overrides[pluginId] = capabilityRequiredOverrides.toMap()
    }
  }

  fun clearAll() {
    overrides.clear()
  }

  /**
   * Returns a (possibly new) [PluginManifest] with `requests[cap].required`
   * overridden per the cache for [pluginId]. If no overrides exist for
   * [pluginId], returns the input manifest unchanged (same reference — the
   * caller can fast-path with `===` to skip the `.copy(manifest = ...)`).
   *
   * Only known capability keys are overridden; unknown override entries are
   * silently ignored (production-neutral: a missing capability override in a
   * fresh APK build should not crash the plugin handshake).
   */
  fun apply(manifest: PluginManifest, pluginId: String): PluginManifest {
    val perPlugin = overrides[pluginId] ?: return manifest
    if (perPlugin.isEmpty()) return manifest
    var anyChange = false
    val newRequests = manifest.requests.mapValues { (cap, rc) ->
      val override = perPlugin[cap] ?: return@mapValues rc
      if (rc.required == override) {
        rc
      } else {
        anyChange = true
        rc.copy(required = override)
      }
    }
    return if (anyChange) manifest.copy(requests = newRequests) else manifest
  }
}
