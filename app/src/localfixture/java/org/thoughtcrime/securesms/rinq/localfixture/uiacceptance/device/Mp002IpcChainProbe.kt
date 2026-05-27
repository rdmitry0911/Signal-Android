package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

/**
 * Helper vocabulary for the MP-002 donor-rendered-via-ipc chain.
 *
 * The installed-APK verifier captures the actual logs; this probe keeps the
 * expected chain labels in one place for reuse by tests and shell-driven
 * evidence generation.
 */
object Mp002IpcChainProbe {
  const val UI_OBJECT_ID = "plugin.add_profile.flow.org.rinq.multi-profile"

  fun expectedRenderChain(): List<String> = listOf(
    "plugin/renderUI",
    "plugin/onUIAction",
    "signal/createProfile",
    "signal/setDefaultProfile",
    "signal/remountProfile(reason=create_profile)",
  )

  fun containsExpectedRenderChain(lines: Iterable<String>): Boolean {
    val joined = lines.joinToString("\n")
    var index = 0
    for (needle in expectedRenderChain()) {
      val next = joined.indexOf(needle, startIndex = index)
      if (next < 0) {
        return false
      }
      index = next + needle.length
    }
    return true
  }
}
