package org.thoughtcrime.securesms.rinq.localfixture.uiacceptance.device

import java.io.File

/**
 * Helper container for the persisted/runtime assertions in the device
 * acceptance flow.
 */
object Mp002PersistedStateProbe {
  data class Snapshot(
    val profileDirCreated: Boolean,
    val defaultProfile: String?,
    val pendingLink: Boolean,
    val activationLinkVisible: Boolean,
  )

  fun snapshot(
    profileDir: File,
    defaultProfileFile: File,
    pluginStateFile: File,
    activationLinkStateFile: File,
  ): Snapshot {
    return Snapshot(
      profileDirCreated = profileDir.exists() && profileDir.isDirectory,
      defaultProfile = defaultProfileFile.takeIf { it.exists() }?.readText()?.trim()?.ifEmpty { null },
      pendingLink = pluginStateFile.exists() && pluginStateFile.readText().contains("\"pending_link\":true"),
      activationLinkVisible = activationLinkStateFile.exists() && activationLinkStateFile.readText().isNotBlank(),
    )
  }
}
