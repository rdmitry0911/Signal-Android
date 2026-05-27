package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

import java.io.File

/**
 * Persisted-state snapshot for MP-003 link completion.
 */
object Mp003PersistedStateProbe {
  data class Snapshot(
    val profileDirCreated: Boolean,
    val pendingLink: Boolean,
    val linkedMetadataVisible: Boolean,
    val displayNamePersisted: Boolean,
  )

  fun snapshot(
    profileDir: File,
    pluginStateFile: File,
    configFile: File,
    linkedMetadataFile: File,
  ): Snapshot {
    return Snapshot(
      profileDirCreated = profileDir.exists() && profileDir.isDirectory,
      pendingLink = pluginStateFile.exists() && pluginStateFile.readText().contains("\"pending_link\":true"),
      linkedMetadataVisible = linkedMetadataFile.exists() && linkedMetadataFile.readText().isNotBlank(),
      displayNamePersisted = configFile.exists() && configFile.readText().contains("\"display_name\""),
    )
  }
}
