package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

/**
 * Expected donor-rendered IPC chain for MP-003 Activate/Link.
 */
object Mp003IpcChainProbe {
  const val UI_OBJECT_ID = "plugin.activate_link_device.flow.org.rinq.multi-profile"

  fun expectedLinkChain(): List<String> = listOf(
    "plugin/renderUI",
    "plugin/onUIAction",
    "signal/linkDevice",
    "plugin/onDeviceLinked",
    "signal/getProfile",
    "signal/updateProfileConfig",
  )

  fun containsExpectedLinkChain(lines: Iterable<String>): Boolean {
    val joined = lines.joinToString("\n")
    var index = 0
    for (needle in expectedLinkChain()) {
      val next = joined.indexOf(needle, startIndex = index)
      if (next < 0) return false
      index = next + needle.length
    }
    return true
  }
}
