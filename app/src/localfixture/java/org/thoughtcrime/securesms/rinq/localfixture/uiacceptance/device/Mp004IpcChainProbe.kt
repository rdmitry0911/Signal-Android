package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

/**
 * Expected donor-rendered IPC chain for MP-004 switch-profile.
 */
object Mp004IpcChainProbe {
  const val UI_OBJECT_ID = "plugin.switch_profile.action.org.rinq.multi-profile"

  fun expectedSwitchChain(): List<String> = listOf(
    "plugin/renderUI",
    "plugin/onUIAction",
    "signal/setDefaultProfile",
    "signal/remountProfile",
    "plugin/onProfileRemountComplete",
    "signal/importPendingProfileEvents",
    "signal/updateShellState",
  )

  fun containsExpectedSwitchChain(lines: Iterable<String>): Boolean {
    val joined = lines.joinToString("\n")
    var index = 0
    for (needle in expectedSwitchChain()) {
      val next = joined.indexOf(needle, startIndex = index)
      if (next < 0) return false
      index = next + needle.length
    }
    return true
  }
}
