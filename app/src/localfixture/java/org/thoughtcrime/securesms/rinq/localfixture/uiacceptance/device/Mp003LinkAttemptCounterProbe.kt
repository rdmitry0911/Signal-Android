package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

/**
 * Lightweight counter for the no-relink assertion.
 */
object Mp003LinkAttemptCounterProbe {
  fun countLinkAttempts(lines: Iterable<String>): Int {
    return lines.count { line ->
      line.contains("linkDevice requested") || line.contains("signal/linkDevice")
    }
  }

  fun hasExactlyOneLinkAttempt(lines: Iterable<String>): Boolean = countLinkAttempts(lines) == 1
}
