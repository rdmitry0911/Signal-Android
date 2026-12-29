/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.util.AppForegroundObserver
import java.util.concurrent.atomic.AtomicReference

/** Something that the user has to decide before the host does what a plugin asks for. */
sealed class PluginQuestion<T : Any> {
  /** Null if the user refused. */
  val answer = CompletableDeferred<T?>()

  class ConfirmExport(val pluginName: String) : PluginQuestion<Unit>()

  /** @param accounts phone numbers by profile id; the answer is a profile id */
  class ChooseAccount(val accounts: Map<String, String>) : PluginQuestion<String>()

  class ChooseFile : PluginQuestion<Uri>()

  class ChooseTarget(val name: String) : PluginQuestion<Uri>()

  companion object {
    private const val FOREGROUND_CHECK_MS = 500L

    private val current = AtomicReference<PluginQuestion<*>?>()

    /** What [PluginQuestionActivity] shows. */
    fun current(): PluginQuestion<*>? = current.get()

    /** Waits until the app is open and unlocked, and shows one question at a time. */
    suspend fun <T : Any> ask(context: Context, question: PluginQuestion<T>): T? {
      check(current.compareAndSet(null, question)) { "another dialog is open" }
      try {
        while (!AppForegroundObserver.isForegrounded() || KeyCachingService.isLocked(context)) delay(FOREGROUND_CHECK_MS)
        context.startActivity(Intent(context, PluginQuestionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return question.answer.await()
      } finally {
        question.answer.cancel()
        current.set(null)
      }
    }
  }
}
