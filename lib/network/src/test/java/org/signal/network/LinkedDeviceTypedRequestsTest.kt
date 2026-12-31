/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The typed services of libsignal show no method and no path, so [LinkedDeviceRequests] cannot look at what they send.
 * This looks at the sources instead: a call that is not known to be harmless must be guarded. If this fails after an
 * update, either guard the new call or, if a linked device may make it, add it to [ofTheDevice].
 */
class LinkedDeviceTypedRequestsTest {

  /** Calls that only read, or that change what belongs to the device itself. */
  private val ofTheDevice = setOf(
    "AuthDevicesService.clearPushToken",
    "AuthDevicesService.getDevices",
    "AuthDevicesService.setPushToken",
    "AuthKeysService.getPreKeyCount",
    "AuthKeysService.setLastResortKemPreKey",
    "AuthKeysService.setOneTimeEcPreKeys",
    "AuthKeysService.setOneTimeKemPreKeys",
    "AuthKeysService.setSignedEcPreKey",
    "AuthMessagesService.getUploadForm",
    "AuthMessagesService.sendMessage",
    "AuthMessagesService.sendSyncMessage",
    "AuthProfilesService.getProfile",
    "AuthRemoteConfigurationService.getBadges",
    "UnauthBackupsService.getCdnCredentials",
    "UnauthBackupsService.getMediaBackupInfo",
    "UnauthBackupsService.getMessageBackupInfo",
    "UnauthKeysService.getPreKeys",
    "UnauthMessagesService.sendMessage",
    "UnauthMessagesService.sendMultiRecipientMessage",
    "UnauthProfilesService.accountExists",
    "UnauthProfilesService.getCapabilities",
    "UnauthProfilesService.getProfile",
    "UnauthProfilesService.getProfileKeyCredential",
    "UnauthUsernamesService.lookUpUsernameHash",
    "UnauthUsernamesService.lookUpUsernameLink"
  )

  private val construction = Regex("""\b((?:Una|A)uth[A-Za-z]*Service)\(\w+\)""")
  private val method = Regex("""^\s*\.(\w+)""")
  private val function = Regex("""\n {2,4}(?:\w+ )*fun """)
  private val guard = Regex("""runCatchingOnPrimaryDevice\("|primaryOnly = """")

  private data class Call(val name: String, val isGuarded: Boolean, val file: String)

  private fun sources(): List<File> {
    val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
    return listOf("app/src", "core", "feature", "lib").flatMap { directory ->
      File(root, directory).walkTopDown()
        .onEnter { it.name != "build" && it.name != "test" && it.name != "androidTest" }
        .filter { it.extension == "kt" || it.extension == "java" }
        .toList()
    }
  }

  private fun calls(): List<Call> = sources().flatMap { file ->
    val text = file.readText()
    if ("org.signal.libsignal.net" !in text) return@flatMap emptyList()

    construction.findAll(text).map { found ->
      val called = method.find(text.substring(found.range.last + 1))?.groupValues?.get(1) ?: "?"
      val start = function.findAll(text.substring(0, found.range.first)).lastOrNull()?.range?.first ?: 0
      Call("${found.groupValues[1]}.$called", guard.containsMatchIn(text.substring(start, found.range.first)), file.name)
    }.toList()
  }

  @Test
  fun `every typed call is harmless or guarded`() {
    val calls = calls()

    assertTrue("The calls were not found", calls.size > 40)
    assertEquals(emptyList<Call>(), calls.filter { it.name !in ofTheDevice && !it.isGuarded })
  }

  @Test
  fun `what a linked device needs is not guarded`() {
    assertEquals(emptyList<Call>(), calls().filter { it.name in ofTheDevice && it.isGuarded })
  }
}
