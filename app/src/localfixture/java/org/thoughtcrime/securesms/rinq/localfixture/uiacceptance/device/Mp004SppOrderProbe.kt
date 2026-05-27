package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

/**
 * Switch-order probe for MP-004.
 */
object Mp004SppOrderProbe {
  fun expectedStrictOrder(): List<String> = listOf(
    "plugin/onUIAction",
    "signal/setDefaultProfile",
    "signal/remountProfile",
    "plugin/onProfileRemountComplete",
    "signal/importPendingProfileEvents",
    "signal/updateShellState",
  )

  fun strictOrderSatisfied(lines: Iterable<String>): Boolean {
    val joined = lines.joinToString("\n")
    var index = 0
    for (needle in expectedStrictOrder()) {
      val next = joined.indexOf(needle, startIndex = index)
      if (next < 0) return false
      index = next + needle.length
    }
    return true
  }
}
