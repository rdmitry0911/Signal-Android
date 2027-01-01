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
import org.signal.core.util.AppForegroundObserver
import org.thoughtcrime.securesms.service.KeyCachingService
import java.util.concurrent.atomic.AtomicReference

/** Something that the user has to decide before the host does what a plugin asks for. */
sealed class PluginQuestion<T : Any> {
  /** Null if the user refused. */
  val answer = CompletableDeferred<T?>()

  class ConfirmExport(val pluginName: String) : PluginQuestion<Unit>()

  /** @param id a profile id */
  class Account(val id: String, val number: String, val state: AccountState)

  enum class AccountState { OPEN, CLOSED, NEW }

  /**
   * Which account gets a backup, and whether the user wants that. The answer is the id of an account.
   *
   * @param backupTime null if it is not known
   */
  class ChooseAccount(val pluginName: String, val backupTime: Long?, val accounts: List<Account>) : PluginQuestion<String>()

  class ChooseFile : PluginQuestion<Uri>()

  class ChooseTarget(val name: String) : PluginQuestion<Uri>()

  /**
   * The plugin wants to call [target] through [contact]. The answer says whether this app may use the microphone.
   */
  class StartCall(val pluginName: String, val target: String, val contact: String) : PluginQuestion<Boolean>()

  enum class AddressScope { INTERNET, LOCAL_NETWORK, THIS_DEVICE }

  /** @param reason what the plugin says about it */
  class UseAddress(val pluginName: String, val address: String, val scope: AddressScope, val reason: String?) : PluginQuestion<Unit>()

  companion object {
    private const val FOREGROUND_CHECK_MS = 500L

    private val current = AtomicReference<PluginQuestion<*>?>()

    /** What [PluginQuestionActivity] shows. */
    fun current(): PluginQuestion<*>? = current.get()

    /**
     * Waits until the app is open and unlocked, and shows one question at a time.
     *
     * @param isClicked what [org.signal.spp.host.PluginConnectionManager.takeClick] says: a plugin gets one question for
     *   a click, so that it cannot pester the user
     */
    suspend fun <T : Any> ask(context: Context, question: PluginQuestion<T>, isClicked: Boolean): T? {
      check(isClicked) { "Signal asks the user only after a click in the plugin" }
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
