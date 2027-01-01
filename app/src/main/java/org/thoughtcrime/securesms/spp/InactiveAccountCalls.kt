/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.signal.core.util.eventbus.EventBus
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.events.WebRtcViewModel
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.webrtc.audio.IncomingRinger
import java.io.File
import kotlin.time.Duration.Companion.seconds

/** A call to an account that is not open. It rings like any other; answering it opens the account. */
object InactiveAccountCalls {

  private val TAG = Log.tag(InactiveAccountCalls::class)

  // Nobody can answer it later.
  private val RING_TIME = 60.seconds

  /** @param sentAt the time of the server */
  data class Offer(val callId: String, val sentAt: Long)

  data class Ringing(val profileId: String, val offer: Offer, val title: String, val body: String)

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private val current = MutableStateFlow<Ringing?>(null)
  private var ringer: IncomingRinger? = null
  private var timeout: Job? = null

  val ringing: StateFlow<Ringing?> = current

  /** The calls that can still be answered: by profile and by event. */
  private val offers = HashMap<String, MutableMap<String, Offer>>()

  /** A call has arrived. Whether the user hears of it is decided later, when its event is to be shown. */
  @Synchronized
  fun offered(profileId: String, eventId: String, offer: Offer) {
    if (System.currentTimeMillis() - offer.sentAt < RING_TIME.inWholeMilliseconds) {
      offers.getOrPut(profileId) { HashMap() }[eventId] = offer
    }
  }

  /** @return null for a missed call, which is shown as a call, too */
  @Synchronized
  fun answerable(profileId: String, eventId: String): Offer? = offers[profileId]?.get(eventId)

  @Synchronized
  fun ended(context: Context, profileId: String, callId: String) {
    offers[profileId]?.values?.removeAll { it.callId == callId }
    if (current.value?.offer?.callId == callId) stop(context, profileId)
  }

  @Synchronized
  fun deleted(context: Context, profileId: String) {
    offers.remove(profileId)
    stop(context, profileId)
  }

  private fun answeredFile(context: Context) = File(context.filesDir, ".answered_call")

  /** For the process that opens the account. */
  fun saveAnswered(context: Context, offer: Offer) = answeredFile(context).writeText(offer.sentAt.toString())

  private val answeredAt: Long by lazy {
    val file = answeredFile(AppDependencies.application)
    file.takeIf { it.exists() }?.readText()?.toLongOrNull().also { file.delete() } ?: 0
  }

  /**
   * An account that is opened to answer a call gets the earlier ones, too. Those have ended or are not the one
   * that the user has answered, and if they rang now, they would disturb it.
   */
  fun isBeforeAnswered(sentAt: Long): Boolean = sentAt < answeredAt

  fun isInCall(): Boolean = EventBus.default.getStickyEvent<WebRtcViewModel>()?.state?.inOngoingCall == true

  /** @return false if it is only to be mentioned: the user is in a call, or another account rings already */
  @Synchronized
  fun start(context: Context, call: Ringing): Boolean {
    if (isInCall() || current.value.let { it != null && it.profileId != call.profileId }) return false
    if (current.value == null) {
      Log.i(TAG, "${call.profileId}: rings")
      ringer = IncomingRinger(context).apply { start(SignalStore.settings.callRingtone, SignalStore.settings.isCallVibrateEnabled) }
    }
    current.value = call
    timeout?.cancel()
    timeout = scope.launch {
      delay(RING_TIME)
      stop(context, call.profileId)
    }
    return true
  }

  /** The call ended, nobody answered, or the user does not want it. */
  @Synchronized
  fun stop(context: Context, profileId: String) {
    if (current.value?.profileId != profileId) return
    Log.i(TAG, "$profileId: does not ring any more")
    timeout?.cancel()
    ringer?.stop()
    ringer = null
    current.value = null
    BackgroundNotifier.cancelCall(context, profileId)
  }
}
