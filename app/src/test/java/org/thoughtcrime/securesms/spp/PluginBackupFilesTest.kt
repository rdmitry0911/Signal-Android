/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.signal.archive.local.ArchivedFilesWriter
import org.signal.archive.local.proto.FilesFrame
import org.signal.archive.local.proto.Metadata
import org.signal.core.models.AccountEntropyPool
import org.signal.core.models.ServiceId.ACI
import org.signal.spp.host.PluginConnectionManager
import org.signal.spp.host.PluginStateFiles
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.time.Duration
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** What a plugin gives and gets through its content provider, and the copy that waits for a linked account. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class PluginBackupFilesTest {

  /** The state directory of a plugin. */
  class TestProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
      val path = uri.getQueryParameter("path")!!
      onOpen(path)
      val file = File(root, path)
      if (mode == "r") return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
      file.parentFile!!.mkdirs()
      if (!file.createNewFile()) throw FileNotFoundException()
      return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY)
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
  }

  private companion object {
    const val PLUGIN = "org.example.plugin"
    const val PROFILE = "0123456789abcdef"
    const val SNAPSHOT = "/work/SignalBackups/signal-backup-2026-12-29-10-00-00"
    val MEDIA = listOf("aa", "bb").map { it.repeat(32) }
    lateinit var root: File
    var onOpen: (path: String) -> Unit = {}
  }

  @get:Rule
  val signalStore = MockSignalStoreRule()

  private val context: Application = ApplicationProvider.getApplicationContext()
  private val key = AccountEntropyPool("a".repeat(64)).deriveMessageBackupKey()
  private val aci = ACI.from(UUID.randomUUID())
  private var isAllowed = true
  private val plugin = CallingPlugin(PLUGIN, "Plugin", PluginStateFiles(context) { if (isAllowed) PLUGIN else throw IllegalStateException("not allowed") })
  private val copy = File(context.filesDir, "accounts/$PROFILE/backup_import")

  @Before
  fun setUp() {
    root = File(context.cacheDir, "plugin-state").apply { mkdirs() }
    onOpen = {}
    File(context.filesDir, "accounts/$PROFILE").mkdirs()
    AccountContextManager.mountedId = null
    register(PLUGIN, "$PLUGIN.spp.files")

    mockkObject(PendingLinkedProfile)
    every { PendingLinkedProfile.backupKey(any(), PROFILE) } returns (key to aci)
    every { PendingLinkedProfile.isWaiting(any(), PROFILE) } returns true
    mockkObject(SignalDatabase.Companion)
    mockkObject(PluginCopy)
    every { PluginCopy.requireSpace(any(), any()) } returns Unit
  }

  @After
  fun tearDown() {
    unmockkObject(PendingLinkedProfile, SignalDatabase.Companion, PluginCopy)
    File(context.filesDir, "accounts").deleteRecursively()
    root.deleteRecursively()
  }

  private fun register(packageName: String, authority: String) {
    val info = ProviderInfo().apply {
      this.packageName = packageName
      this.authority = authority
      name = TestProvider::class.java.name
    }
    shadowOf(context.packageManager).addOrUpdateProvider(info)
    Robolectric.buildContentProvider(TestProvider::class.java).create(info)
  }

  private fun seedBackup(owner: ACI = aci, version: Int = 1, media: List<String> = MEDIA, stored: List<String> = media) {
    val iv = ByteArray(12) { it.toByte() }
    val cipher = Cipher.getInstance("AES/CTR/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.deriveLocalBackupMetadataKey(), "AES"), IvParameterSpec(iv + ByteArray(4)))
    val id = Metadata.EncryptedBackupId(iv = iv.toByteString(), encryptedId = cipher.doFinal(key.deriveBackupId(owner).value).toByteString())
    val list = ByteArrayOutputStream().also { out -> ArchivedFilesWriter(out).use { writer -> media.forEach { writer.write(FilesFrame(mediaName = it)) } } }

    val snapshot = File(root, SNAPSHOT).apply { mkdirs() }
    File(snapshot, "metadata").writeBytes(Metadata(version = version, backupId = id).encode())
    File(snapshot, "main").writeText("messages")
    File(snapshot, "files").writeBytes(list.toByteArray())
    for (name in stored) File(root, "work/SignalBackups/files/${name.take(2)}/$name").apply { parentFile!!.mkdirs() }.writeText("media $name")
  }

  private fun stage(owner: String? = null) = runBlocking { StagedBackup.stage(context, PROFILE, SNAPSHOT, plugin, owner) }

  private fun toRestore(bytes: Long) {
    every { SignalDatabase.attachments.getRemainingRestorableAttachmentSize() } returns bytes
  }

  private fun copied() = copy.walk().filter { it.isFile }.map { it.relativeTo(copy).path }.toList()

  @Test
  fun `a backup waits in the directory of the account`() {
    seedBackup()
    stage()
    assertThat(copied()).containsExactlyInAnyOrder(
      "state",
      "SignalBackups/signal-backup/metadata",
      "SignalBackups/signal-backup/main",
      "SignalBackups/signal-backup/files",
      "SignalBackups/files/aa/${MEDIA[0]}",
      "SignalBackups/files/bb/${MEDIA[1]}"
    )
    assertThat(File(copy, "SignalBackups/files/aa/${MEDIA[0]}").readText()).isEqualTo("media ${MEDIA[0]}")
    assertThat(StagedBackup.isReady(context, PROFILE)).isTrue()
  }

  @Test
  fun `the backup of another account is refused and deleted at once`() {
    val other = ACI.from(UUID.randomUUID())
    seedBackup(owner = other)
    val opened = mutableListOf<String>()
    onOpen = { opened += it }
    assertFailure { stage(other.toString()) }.messageContains("It belongs to another account. This device is linked without the old messages.")
    assertThat(copy.exists()).isFalse()
    assertThat(opened).isEqualTo(listOf("$SNAPSHOT/metadata"))
  }

  @Test
  fun `a backup from before a change of the recovery key says so`() {
    seedBackup()
    every { PendingLinkedProfile.backupKey(any(), PROFILE) } returns (AccountEntropyPool("b".repeat(64)).deriveMessageBackupKey() to aci)
    assertFailure { stage(aci.toString()) }.messageContains("The recovery key of this account was changed after the backup was made")
    assertFailure { stage() }.messageContains("It belongs to another account, or the recovery key of this account was changed")
    assertThat(copy.exists()).isFalse()
  }

  @Test
  fun `the plugin cannot make a backup fit by naming the account`() {
    seedBackup(owner = ACI.from(UUID.randomUUID()))
    assertFailure { stage(aci.toString()) }.messageContains("was not imported")
    seedBackup()
    assertFailure { stage(UUID.randomUUID().toString()) }.messageContains("It belongs to another account.")
    stage(aci.toString().uppercase())
    assertThat(StagedBackup.isReady(context, PROFILE)).isTrue()
  }

  @Test
  fun `the list of an export has every file as it was handed over`() {
    val snapshot = "signal-backup-2027-01-01-00-00-00"
    val backups = File(context.cacheDir, "export/SignalBackups")
    val files = mapOf("$snapshot/metadata" to "metadata", "$snapshot/main.bin" to "main", "$snapshot/files" to "files", "files/aa/${MEDIA[0]}" to "one", "files/0b/${"0b".repeat(32)}" to "", ".nomedia" to "", ".nomedia.bin" to "")
    for ((path, text) in files) File(backups, path).apply { parentFile!!.mkdirs() }.writeText(text)
    val reports = mutableListOf<JsonObject>()

    val contents = runBlocking { PluginBackups(context) { _, _ -> true }.handOver(backups, "/work/SignalBackups", plugin, HostProgress("signal/exportLocalBackup") { reports += it }) }

    // The same as in the plugin and in the desktop app.
    assertThat(contents.text()).isEqualTo(
      """
      e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855  SignalBackups/files/0b/${"0b".repeat(32)}
      7692c3ad3540bb803c020b3aee66cd8887123234ea0c6e7143c0add73ff431ed  SignalBackups/files/aa/${"aa".repeat(32)}
      3d7db37d08f9140fd09f12b9621cd0954b6d56a9d2f357fb2c7f5d62636d2fd1  SignalBackups/$snapshot/files
      0d6e4079e36703ebd37c00722f5891d28b0e2811dc114b129215123adcce3605  SignalBackups/$snapshot/main
      45447b7afbd5e544f7d0f1df0fccd26014d9850130abd3f020b89ff96b82079f  SignalBackups/$snapshot/metadata

      """.trimIndent()
    )
    assertThat(contents.sha256()).isEqualTo("3507ecf96d546b48181acb97a6e5b871b8986dbce532e9c07154f2c343106b77")
    assertThat(File(root, "work/SignalBackups/$snapshot/main").readText()).isEqualTo("main")
    assertThat(reports.last().toString()).isEqualTo("""{"method":"signal/exportLocalBackup","done":40,"total":40}""")
  }

  @Test
  fun `the backup of a newer version is refused`() {
    seedBackup(version = 2)
    assertFailure { stage() }.messageContains("newer version")
    assertThat(copy.exists()).isFalse()
  }

  @Test
  fun `a media file that the backup never had does not stop the import`() {
    seedBackup(stored = MEDIA.take(1))
    stage()
    assertThat(StagedBackup.isReady(context, PROFILE)).isTrue()
  }

  @Test
  fun `nothing stays when the plugin removes its files during the copy`() {
    seedBackup()
    onOpen = { if (it.contains("/files/aa/")) File(root, "work").deleteRecursively() }
    assertFailure { stage() }.isInstanceOf(FileNotFoundException::class)
    assertThat(copy.exists()).isFalse()
  }

  @Test
  fun `nothing stays when the user withdraws the permission during the copy`() {
    seedBackup()
    onOpen = { if (it.endsWith("/main")) isAllowed = false }
    assertFailure { stage() }.messageContains("not allowed")
    assertThat(copy.exists()).isFalse()
  }

  @Test
  fun `nothing stays when the account is opened during the copy`() {
    seedBackup()
    every { PendingLinkedProfile.isWaiting(any(), PROFILE) } returnsMany listOf(true, false)
    assertFailure { stage() }.messageContains("was opened or deleted meanwhile")
    assertThat(copy.exists()).isFalse()
  }

  @Test
  fun `a backup for the open account is checked with its own key`() {
    every { PendingLinkedProfile.isWaiting(any(), PROFILE) } returns false
    AccountContextManager.mountedId = PROFILE
    every { SignalStore.backup.messageBackupKey } returns key
    every { SignalStore.account.requireAci() } returns aci

    seedBackup(owner = ACI.from(UUID.randomUUID()))
    assertFailure { stage() }.messageContains("Nothing was changed.")
    assertThat(copy.exists()).isFalse()

    seedBackup()
    stage()
    assertThat(StagedBackup.isReady(context, PROFILE)).isTrue()
  }

  @Test
  fun `a backup for an account that is not open now waits, unless it says that it is of another account`() {
    val profile = AccountContextManager.aciHash(aci.toString())
    AccountContextManager.saveCredentials(context, AccountContextManager.AccountCredentials(aci = aci.toString()))
    every { PendingLinkedProfile.isWaiting(any(), profile) } returns false
    seedBackup()
    fun stageThere(owner: String) = runBlocking { StagedBackup.stage(context, profile, SNAPSHOT, plugin, owner) }

    assertFailure { stageThere(UUID.randomUUID().toString()) }.messageContains("It belongs to another account. Nothing was changed.")
    stageThere(aci.toString())
    assertThat(StagedBackup.isReady(context, profile)).isTrue()

    // The same limit as for an account that was never opened.
    val state = File(context.filesDir, "accounts/$profile/backup_import/state")
    state.writeText(state.readText().replace(Regex("\"staged_at\":\\d+"), "\"staged_at\":1"))
    StagedBackup.deleteUnused(context)
    assertThat(StagedBackup.isReady(context, profile)).isFalse()
  }

  @Test
  fun `the copy whose files are still restored is not replaced`() {
    seedBackup()
    stage()
    AccountContextManager.mountedId = PROFILE
    toRestore(bytes = 1)
    StagedBackup.onMessagesImported(context)
    every { PendingLinkedProfile.isWaiting(any(), PROFILE) } returns false
    every { SignalStore.backup.messageBackupKey } returns key
    every { SignalStore.account.requireAci() } returns aci

    assertFailure { stage() }.messageContains("still being restored")
    assertThat(copied().size).isEqualTo(6)
  }

  @Test
  fun `the copy is deleted when the media was restored before the messages were noted as imported`() {
    seedBackup()
    stage()
    AccountContextManager.mountedId = PROFILE
    toRestore(bytes = 0)
    StagedBackup.deleteIfRestored(context)
    assertThat(copied().size).isEqualTo(6)

    StagedBackup.onMessagesImported(context)
    assertThat(copied()).isEmpty()
  }

  @Test
  fun `a list with a path in it is refused`() {
    seedBackup(media = listOf("../../../../shared_prefs/x"), stored = emptyList())
    assertFailure { stage() }.messageContains("not a backup")
    assertThat(copy.exists()).isFalse()
  }

  @Test
  fun `the start removes what was not finished and keeps what is`() {
    seedBackup()
    stage()
    StagedBackup.cleanUp(context)
    assertThat(StagedBackup.isReady(context, PROFILE)).isTrue()

    File(copy, "state").delete()
    assertThat(StagedBackup.isReady(context, PROFILE)).isFalse()
    StagedBackup.cleanUp(context)
    assertThat(copy.exists()).isFalse()
  }

  @Test
  fun `a copy that is not used within an hour is deleted`() {
    seedBackup()
    stage()
    fun age(minutes: Int) {
      val state = File(copy, "state")
      state.writeText(state.readText().replace(Regex("\"staged_at\":\\d+"), "\"staged_at\":${System.currentTimeMillis() - minutes * 60_000L}"))
      StagedBackup.deleteUnused(context)
    }

    age(59)
    assertThat(StagedBackup.isReady(context, PROFILE)).isTrue()
    age(61)
    assertThat(StagedBackup.isReady(context, PROFILE)).isFalse()
    assertThat(copy.exists()).isFalse()
  }

  @Test
  fun `a copy in use is not deleted after an hour, and is tried three times`() {
    seedBackup()
    stage()
    AccountContextManager.mountedId = PROFILE
    val state = File(copy, "state")
    state.writeText(state.readText().replace(Regex("\"staged_at\":\\d+"), "\"staged_at\":1"))
    StagedBackup.deleteUnused(context)
    repeat(3) { assertThat(StagedBackup.nextAttempt(context)).isNotNull() }
    assertThat(StagedBackup.nextAttempt(context)).isNull()
  }

  @Test
  fun `a provider of another app is not used`() {
    val other = PluginStateFiles(context) { "org.example.other" }
    register("org.example.thief", "org.example.other.spp.files")
    File(root, "a").writeText("one")
    assertFailure { other.read("a") }.isInstanceOf(FileNotFoundException::class)
    assertFailure { other.create("b") }.isInstanceOf(FileNotFoundException::class)
    assertThat(root.list()!!.toList()).isEqualTo(listOf("a"))
  }

  @Test
  fun `the plugin cannot name other files, and gets a dialog only after a click`() {
    var clicks = 0
    val files = PluginFiles(context) { clicks-- > 0 }
    fun params(text: String) = Json.parseToJsonElement(text).jsonObject

    for (name in listOf("../secret", "/etc/hosts", ".hidden", "a/b", "", "x".repeat(201))) {
      assertFailure { runBlocking { files.save(plugin, params("""{"name":"$name"}""")) } }.messageContains("name: not a file name")
    }
    assertFailure { runBlocking { files.save(plugin, params("""{"name":"missing.tar"}""")) } }.messageContains("no such file")
    for (extensions in listOf("\"tar\"", "[\"*\"]", "[\"tar/..\"]", "[1.5, null, \"\"]")) {
      assertFailure { runBlocking { files.open(plugin, params("""{"extensions":$extensions}""")) } }.messageContains("extensions: invalid")
    }
    assertFailure { runBlocking { files.open(plugin, params("{}")) } }.messageContains("only after a click")
    assertFailure { runBlocking { files.open(plugin, params("""{"done":"../x"}""")) } }.messageContains("unknown file")
    assertThat(runBlocking { files.open(plugin, params("""{"done":"${"0".repeat(32)}.tar"}""")) }.jsonObject["file"]).isEqualTo(JsonNull)
    assertThat(copied()).isEmpty()
  }

  /** What the user is asked, or why not. */
  private fun questionOf(call: suspend () -> Unit): String = runBlocking {
    val result = async(Dispatchers.Default) { runCatching { call() } }
    while (!result.isCompleted) {
      PluginQuestion.current()?.let {
        result.cancelAndJoin()
        return@runBlocking it.javaClass.simpleName
      }
      Thread.sleep(5) // The clock of Robolectric stands still, also for delay().
    }
    result.await().exceptionOrNull()!!.message!!
  }

  @Test
  fun `a click in the plugin allows one question about a backup`() {
    val refused = "Signal asks the user only after a click in the plugin"
    val clicks = PluginConnectionManager(context, grantPolicy = mockk())
    val backups = PluginBackups(context) { pluginId, maxAge -> clicks.takeClick(pluginId, maxAge) }
    val params = Json.parseToJsonElement("""{"directory":"/work"}""").jsonObject
    every { signalStore.account.isRegistered } returns true
    every { signalStore.account.isLinkedDevice } returns false
    every { PendingLinkedProfile.list(any()) } returns listOf(AccountContextManager.AccountCredentials(aci = aci.toString(), e164 = "+12025550100"))
    fun export() = questionOf { backups.export(plugin, params) }
    fun import() = questionOf { backups.import(plugin, params) }

    for ((question, ask) in mapOf("ConfirmExport" to ::export, "ChooseAccount" to ::import)) {
      assertThat(ask()).isEqualTo(refused)
      clicks.noteClick("org.example.other")
      assertThat(ask()).isEqualTo(refused)
      clicks.noteClick(PLUGIN)
      assertThat(ask()).isEqualTo(question)
      assertThat(ask()).isEqualTo(refused)
    }

    // The plugin checks the whole backup between the click and the question about an import.
    clicks.noteClick(PLUGIN)
    ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
    assertThat(export()).isEqualTo(refused)
    clicks.noteClick(PLUGIN)
    ShadowSystemClock.advanceBy(Duration.ofMinutes(9))
    assertThat(import()).isEqualTo("ChooseAccount")
    clicks.noteClick(PLUGIN)
    ShadowSystemClock.advanceBy(Duration.ofMinutes(11))
    assertThat(import()).isEqualTo(refused)
  }
}
