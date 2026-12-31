/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2

import androidx.test.ext.junit.runners.AndroidJUnit4
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.database.forceForeignKeyConstraintsEnabled
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.crypto.ProfileKeyUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientIds
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The jobs of the app run while a backup is imported, and see the old database until the import is done. */
@RunWith(AndroidJUnit4::class)
class ImportBesideOtherThreadsTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 1)

  private val selfData by lazy {
    BackupRepository.SelfData(SignalStore.account.requireAci(), SignalStore.account.requirePni(), SignalStore.account.requireE164(), ProfileKeyUtil.getSelfProfileKey())
  }

  private lateinit var oldId: RecipientId

  /** A backup with a message of the user, and a database where the user has another id than after the import. */
  private fun backup(): ByteArray {
    val friend = Recipient.resolved(harness.others[0])
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(friend)
    val messageId = SignalDatabase.messages.insertMessageOutbox(OutgoingMessage.text(friend, "from me", 0), threadId, false, null).messageId
    SignalDatabase.messages.markAsSent(messageId, true)
    val backup = BackupRepository.exportInMemoryForTests(plaintext = true)

    val before = Recipient.self().id
    // The tests share a database.
    oldId = RecipientId.from(before.toLong() + 50)
    val database = SignalDatabase.rawDatabase
    database.forceForeignKeyConstraintsEnabled(false)
    database.execSQL("DELETE FROM message")
    database.execSQL("UPDATE recipient SET _id = ${oldId.toLong()} WHERE _id = ${before.toLong()}")
    database.forceForeignKeyConstraintsEnabled(true)
    clearCaches()
    assertThat(Recipient.self().id).isEqualTo(oldId)
    return backup
  }

  private fun clearCaches() {
    RecipientIds.clearCache()
    AppDependencies.recipientCache.clear()
    AppDependencies.recipientCache.clearSelf()
  }

  private fun <T> besideAJob(block: () -> T): T {
    val isDone = AtomicBoolean()
    val job = thread {
      while (!isDone.get()) Recipient.self().id
    }
    return try {
      block()
    } finally {
      isDone.set(true)
      job.join()
    }
  }

  private fun import(backup: ByteArray, stream: InputStream = ByteArrayInputStream(backup)): ImportResult = BackupRepository.importPlaintextTest(backup.size.toLong(), { stream }, selfData)

  @Test
  fun theMessagesOfTheUserAreImported() {
    val backup = backup()

    assertThat(besideAJob { import(backup) }).isInstanceOf(ImportResult.Success::class)

    val self = Recipient.self().id
    assertThat(self).isNotEqualTo(oldId)
    assertThat(SignalDatabase.recipients.getByAci(selfData.aci).get()).isEqualTo(self)
    assertThat(SignalDatabase.messages.getMessageRecord(1).fromRecipient.id).isEqualTo(self)
  }

  @Test
  fun afterAFailedImportTheOldIdsAreValid() {
    val backup = backup()

    // The disk fails at the last frame.
    val broken = object : InputStream() {
      override fun read(): Int = throw IOException("broken")
    }
    val stream = SequenceInputStream(ByteArrayInputStream(backup, 0, backup.size - 10), broken)
    assertFailure { import(backup, stream) }.hasMessage("broken")

    assertThat(Recipient.self().id).isEqualTo(oldId)
  }
}
