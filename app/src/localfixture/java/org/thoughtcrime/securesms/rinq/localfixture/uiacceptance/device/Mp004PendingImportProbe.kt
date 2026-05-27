package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

import java.io.File

/**
 * Pending-import probe for MP-004 switch-profile.
 */
object Mp004PendingImportProbe {
  data class Snapshot(
    val seededCount: Int,
    val importedCount: Int,
    val remainingCount: Int,
    val activeProfileId: String? = null,
  )

  fun snapshot(pendingDir: File, importedCount: Int, remainingCount: Int, activeProfileId: String? = null): Snapshot {
    val seededCount = pendingDir.listFiles()?.count { it.isFile && it.name.endsWith(".bin") } ?: 0
    return Snapshot(
      seededCount = seededCount,
      importedCount = importedCount,
      remainingCount = remainingCount,
      activeProfileId = activeProfileId,
    )
  }

  fun importedGreaterThanZero(snapshot: Snapshot): Boolean = snapshot.importedCount > 0
}
