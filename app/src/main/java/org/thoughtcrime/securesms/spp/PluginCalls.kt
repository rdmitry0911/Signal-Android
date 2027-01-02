/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okio.ByteString
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.Base64
import org.signal.core.util.eventbus.EventBus
import org.signal.core.util.logging.Log
import org.signal.ringrtc.CallId
import org.signal.ringrtc.CallManager.CallEndReason
import org.signal.ringrtc.CallManager.CallEvent
import org.signal.ringrtc.Remote
import org.signal.spp.protocol.PluginMethods
import org.signal.spp.protocol.UiDescriptor
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.webrtc.v2.CallIntent
import org.thoughtcrime.securesms.crypto.SealedSenderAccessUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.events.WebRtcViewModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientUtil
import org.thoughtcrime.securesms.ringrtc.RemotePeer
import org.thoughtcrime.securesms.util.TelephonyUtil
import org.whispersystems.signalservice.api.messages.calls.OpaqueMessage
import org.whispersystems.signalservice.api.messages.calls.SignalServiceCallMessage
import kotlin.time.Duration.Companion.seconds

/** A call that a plugin takes part in, and what the plugin says about the other side. */
data class PluginCall(
  val pluginId: String,
  val pluginName: String,
  val recipientId: RecipientId,
  /** Null until a call that the plugin asked for has started. */
  val callId: String?,
  val name: String?,
  val number: String?,
  val subtitle: String? = null
) {
  private val labels = listOfNotNull(name, number, subtitle)
  val details: String = labels.joinToString(" · ")

  /** Who is on the other side: the name, or the number if there is no name. */
  val title: String? = labels.firstOrNull()

  /** How the call comes: a number, a network. */
  val way: String = labels.drop(1).joinToString(" · ")
}

/** What the calls need to know about the plugins. */
interface PluginCallHost {
  class Provider(val pluginId: String, val name: String)

  /** The allowed plugins that provide [method], the most important one first. */
  fun providers(method: String): List<Provider>

  fun isConnected(pluginId: String): Boolean

  /** Waits for the answer. Null if there was none. */
  fun ask(pluginId: String, method: String, params: JsonElement): JsonElement?

  fun notify(pluginId: String, method: String, params: JsonElement)

  /** The plugin that took part in the last call with a plugin that this account had. */
  fun pluginOf(recipientId: RecipientId): String?

  fun setPluginOf(recipientId: RecipientId, pluginId: String)
}

/**
 * Plugins in calls. A plugin learns only of calls that it started itself, of calls whose caller sent data for a
 * plugin just before, and of calls that the user starts to somebody with whom it has had such a call. Media and the
 * call itself stay with Signal.
 *
 * Everything that changes the state runs one after another, so a plugin gets the events of a call in their order.
 */
open class PluginCallTracker @VisibleForTesting constructor(
  private val host: PluginCallHost,
  dispatcher: CoroutineDispatcher,
  private val clock: () -> Long = SystemClock::elapsedRealtime
) {

  companion object {
    private val TAG = Log.tag(PluginCallTracker::class)

    /** The call is not shown before this, so a plugin cannot take longer. */
    private const val ANNOUNCE_TIMEOUT_MS = 1500L
    private const val CONNECTION_CHECK_MS = 50L
    private const val MESSAGE_LIFETIME_MS = 60_000L
    private const val MAX_MESSAGE_SIZE = 4096
    private const val MAX_WAITING_MESSAGES = 50
    private const val MAX_LABEL_LENGTH = 100
    private val START_TIMEOUT = 15.seconds

    /** Control characters and marks that change the direction of the text around them. */
    private val UNSAFE = Regex("[\\p{Cc}\\u061c\\u200e\\u200f\\u2028-\\u202e\\u2066-\\u2069]")

    internal fun label(params: JsonObject, name: String): String? =
      (params[name] as? JsonPrimitive)?.contentOrNull?.replace(UNSAFE, "")?.trim()?.take(MAX_LABEL_LENGTH)?.ifEmpty { null }

    /** As an unsigned number, like on other systems. */
    private fun format(callId: Long): String = java.lang.Long.toUnsignedString(callId)

    private fun reasonOf(reason: CallEndReason): String = when (reason) {
      CallEndReason.LOCAL_HANGUP -> "local_hangup"
      CallEndReason.REMOTE_HANGUP -> "remote_hangup"
      CallEndReason.REMOTE_HANGUP_DECLINED -> "declined"
      CallEndReason.REMOTE_BUSY, CallEndReason.REMOTE_HANGUP_BUSY -> "busy"
      CallEndReason.TIMEOUT -> "timeout"
      else -> "error"
    }
  }

  private class Waiting(val sender: String, val data: ByteArray, val receivedAt: Long)

  private val scope = CoroutineScope(SupervisorJob() + dispatcher)
  private val waiting = LinkedHashMap<RecipientId, Waiting>()
  private val current = MutableStateFlow<PluginCall?>(null)

  /** Calls that a plugin is being asked about. One that ends meanwhile, like an expired one, is taken out. */
  private val announcing = mutableSetOf<String>()

  @Volatile
  private var announcement: Job? = null

  val call: StateFlow<PluginCall?> = current

  /** Who calls, for a notification. Null if no plugin has said it about the call with this recipient. */
  fun callerOf(recipientId: RecipientId): String? = callWith(recipientId)?.title

  /** The line under it: how the call comes, and through which contact and plugin. */
  fun describe(context: Context, recipientId: RecipientId, contact: String): String? = callWith(recipientId)?.takeIf { it.title != null }?.let {
    listOf(it.way, context.getString(R.string.PluginCall__through, contact, it.pluginName)).filter(String::isNotEmpty).joinToString(" · ")
  }

  private fun callWith(recipientId: RecipientId): PluginCall? = current.value?.takeIf { it.recipientId == recipientId }

  /**
   * The user calls somebody. True if the plugin that had the last call with them starts a call of its own instead, for
   * which it has to ask the user.
   */
  suspend fun takesOver(recipientId: RecipientId, aci: String): Boolean {
    val pluginId = host.pluginOf(recipientId) ?: return false
    if (host.providers(PluginMethods.ON_CALL_OUTGOING).none { it.pluginId == pluginId } || !host.isConnected(pluginId)) return false
    val params = buildJsonObject {
      put("call_id", "")
      put("recipient", aci)
      put("has_video", false)
    }
    val answer = try {
      withTimeoutOrNull(ANNOUNCE_TIMEOUT_MS) { scope.async(Dispatchers.IO) { host.ask(pluginId, PluginMethods.ON_CALL_OUTGOING, params) }.await() } as? JsonObject
    } catch (e: Exception) {
      null
    }
    return answer != null && label(answer, "action") == "abort"
  }

  // ---- called by the receiver of messages

  /**
   * True if the message is for a plugin. Those are JSON objects; RingRTC's own messages are protobufs and never start
   * with a brace.
   */
  fun onOpaqueMessage(sender: Recipient, data: ByteString?): Boolean {
    val aci = sender.aci.orElse(null) ?: return false
    return onOpaqueMessage(sender.id, aci.toString(), data?.toByteArray())
  }

  @VisibleForTesting
  fun onOpaqueMessage(recipientId: RecipientId, sender: String, data: ByteArray?): Boolean {
    if (data == null || data.firstOrNull() != '{'.code.toByte()) return false
    if (data.size > MAX_MESSAGE_SIZE) {
      Log.w(TAG, "Dropping a message that is too large")
      return true
    }
    val receivedAt = clock()
    scope.launch {
      val call = current.value
      if (call?.callId != null && call.recipientId == recipientId) {
        notify(
          call.pluginId,
          PluginMethods.ON_DATA_CHANNEL_MESSAGE,
          buildJsonObject {
            put("call_id", call.callId)
            put("data", Base64.encodeWithPadding(data))
            put("label", "call_message")
          }
        )
      } else {
        waiting.remove(recipientId)
        waiting[recipientId] = Waiting(sender, data, receivedAt)
        if (waiting.size > MAX_WAITING_MESSAGES) waiting.remove(waiting.keys.first())
      }
    }
    return true
  }

  // ---- called by the call manager

  fun onIncomingCall(peer: RemotePeer, isVideo: Boolean) = onIncomingCall(peer.id, peer.callId.longValue(), isVideo)

  @VisibleForTesting
  fun onIncomingCall(recipientId: RecipientId, callId: Long, isVideo: Boolean) {
    val deadline = clock() + ANNOUNCE_TIMEOUT_MS
    announcement = scope.launch {
      val message = waiting.remove(recipientId)?.takeIf { clock() - it.receivedAt <= MESSAGE_LIFETIME_MS } ?: return@launch
      val id = format(callId)
      announcing += id
      val call = announce(recipientId, id, isVideo, message, deadline)
      val isOver = !announcing.remove(id)
      when {
        call == null -> Unit
        isOver -> report(call.pluginId, id, "ended", "error")
        else -> {
          current.value = call
          host.setPluginOf(recipientId, call.pluginId)
        }
      }
    }
  }

  /** Before an incoming call is shown. Returns at once if nobody sent anything for a plugin. */
  fun awaitAnnouncement() {
    val announcement = announcement?.takeIf { it.isActive } ?: return
    runBlocking { withTimeoutOrNull(ANNOUNCE_TIMEOUT_MS) { announcement.join() } }
  }

  /** The first plugin that answers `modify` takes part in the call. */
  private suspend fun announce(recipientId: RecipientId, callId: String, isVideo: Boolean, message: Waiting, deadline: Long): PluginCall? {
    // One after another: a plugin with a lower priority must not learn of a call that belongs to another one.
    for (plugin in host.providers(PluginMethods.ON_CALL_INCOMING)) {
      // This call may have started the app, and the plugins with it.
      while (!host.isConnected(plugin.pluginId) && clock() < deadline) delay(CONNECTION_CHECK_MS)
      val timeLeft = deadline - clock()
      if (timeLeft <= 0) break

      val params = buildJsonObject {
        put("call_id", callId)
        put("caller", message.sender)
        put("has_video", isVideo)
        put("opaque_data", Base64.encodeWithPadding(message.data))
      }
      val answer = try {
        withTimeoutOrNull(timeLeft) { scope.async(Dispatchers.IO) { host.ask(plugin.pluginId, PluginMethods.ON_CALL_INCOMING, params) }.await() } as? JsonObject
      } catch (e: Exception) {
        null
      }
      if (answer == null) {
        Log.w(TAG, "No answer about a call from ${plugin.pluginId}")
        // It may have been too late, and take the call for its own.
        report(plugin.pluginId, callId, "ended", "timeout")
      } else if (label(answer, "action") == "modify") {
        return PluginCall(
          pluginId = plugin.pluginId,
          pluginName = plugin.name,
          recipientId = recipientId,
          callId = callId,
          name = label(answer, "enriched_name"),
          number = label(answer, "enriched_number"),
          subtitle = label(answer, "enriched_subtitle")
        )
      }
    }
    return null
  }

  fun onStartCall(remote: Remote?, callId: CallId, isOutgoing: Boolean) {
    if (isOutgoing && remote is RemotePeer) onOutgoingCall(remote.id, callId.longValue())
  }

  @VisibleForTesting
  fun onOutgoingCall(recipientId: RecipientId, callId: Long) {
    scope.launch {
      val call = current.value?.takeIf { it.callId == null && it.recipientId == recipientId } ?: return@launch
      current.value = call.copy(callId = format(callId))
      host.setPluginOf(recipientId, call.pluginId)
    }
  }

  fun onCallEvent(remote: Remote?, event: CallEvent) {
    val state = when (event) {
      CallEvent.LOCAL_RINGING, CallEvent.REMOTE_RINGING -> "ringing"
      CallEvent.LOCAL_CONNECTED, CallEvent.REMOTE_CONNECTED -> "connected"
      else -> return
    }
    if (remote is RemotePeer) onState(remote.callId.longValue(), state, null)
  }

  fun onCallEnded(remote: Remote?, reason: CallEndReason) {
    if (remote is RemotePeer) onState(remote.callId.longValue(), "ended", reasonOf(reason))
  }

  /** The end of every call, also of one that failed before it began. */
  fun onCallConcluded(peer: RemotePeer) = onState(peer.callId.longValue(), "ended", "error")

  @VisibleForTesting
  fun onState(callId: Long, state: String, reason: String?) {
    scope.launch {
      if (state == "ended") announcing.remove(format(callId))
      val call = current.value?.takeIf { it.callId == format(callId) } ?: return@launch
      if (state == "ended") current.value = null
      report(call.pluginId, format(callId), state, reason)
    }
  }

  // ---- called for a call that the plugin asked for

  /** False if another call is there. */
  protected suspend fun expect(call: PluginCall): Boolean = withContext(scope.coroutineContext) {
    (current.value == null).also { if (it) current.value = call }
  }

  /** The id of the call that [expect] announced. Null if it did not start. */
  protected suspend fun awaitStart(expected: PluginCall): String? {
    val id = CompletableDeferred<String?>()
    val watcher = scope.launch {
      current.collect { call ->
        when {
          call == null || call.pluginId != expected.pluginId -> id.complete(null)
          call.callId != null -> id.complete(call.callId)
        }
      }
    }
    try {
      return withTimeoutOrNull(START_TIMEOUT) { id.await() }
    } finally {
      watcher.cancel()
      withContext(scope.coroutineContext) { current.compareAndSet(expected, null) }
    }
  }

  private fun report(pluginId: String, callId: String, state: String, reason: String?) = notify(
    pluginId,
    PluginMethods.ON_CALL_STATE_CHANGED,
    buildJsonObject {
      put("call_id", callId)
      put("state", state)
      put("reason", reason)
    }
  )

  private fun notify(pluginId: String, method: String, params: JsonObject) = try {
    host.notify(pluginId, method, params)
  } catch (e: Exception) {
    Log.w(TAG, "$method: ${e.javaClass.simpleName}")
  }
}

/** The calls of the open account. */
@OptIn(ExperimentalCoroutinesApi::class)
object PluginCalls : PluginCallTracker(PluginSystemCalls, Dispatchers.IO.limitedParallelism(1)) {

  const val CONTROLS_SLOT = "call_screen.controls"

  private val TAG = Log.tag(PluginCalls::class)
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  /** Runs [startCall] on the main thread, unless a plugin makes this call, see [takesOver]. */
  fun unlessTakenOver(recipient: Recipient, startCall: Runnable) {
    val aci = recipient.aci.orElse(null)
    val pluginId = PluginSystemCalls.pluginOf(recipient.id)
    if (aci == null || pluginId == null) return startCall.run()
    CoroutineScope(Dispatchers.Main).launch {
      // The user has clicked, so the plugin may ask.
      PluginSystem.connectionManager.noteClick(pluginId)
      if (!withContext(Dispatchers.IO) { takesOver(recipient.id, aci.toString()) }) startCall.run()
    }
  }

  /** A plugin that was started again during its call has forgotten what it showed. */
  fun onPluginConnected(pluginId: String) {
    if (call.value?.pluginId != pluginId) return
    CoroutineScope(Dispatchers.IO).launch {
      val params = buildJsonObject { put("slot", CONTROLS_SLOT) }
      val page = PluginSystemCalls.ask(pluginId, PluginMethods.REQUEST_INITIAL_UI, params) ?: return@launch
      try {
        PluginSystem.registry.updateUiSlot(pluginId, CONTROLS_SLOT, json.decodeFromJsonElement(UiDescriptor.serializer(), page))
      } catch (e: IllegalArgumentException) {
        Log.w(TAG, "The plugin sent no screen")
      }
    }
  }

  /**
   * signal/initiateCall { recipient, has_video: false, opaque_data?, display_name?, display_number? } -> { call_id }
   *   Calls one of the contacts after the user allowed it, and sends them `opaque_data` before. The plugin takes part
   *   in this call. The messages of the exceptions are meant for the user.
   */
  suspend fun initiate(context: Context, plugin: CallingPlugin, params: JsonObject, isClicked: Boolean): JsonElement {
    val aci = ACI.parseOrNull((params["recipient"] as? JsonPrimitive)?.contentOrNull)
    requireNotNull(aci) { "recipient: not an account id" }
    require((params["has_video"] as? JsonPrimitive)?.contentOrNull == "false") { "has_video: only voice calls" }
    val data = (params["opaque_data"] as? JsonPrimitive)?.contentOrNull?.let { text ->
      requireNotNull(text.takeIf { it.length <= 8192 }?.let { Base64.decodeOrNull(it) }) { "opaque_data: invalid" }
    }
    check(PluginSystemCalls.providers(PluginMethods.ON_CALL_STATE_CHANGED).any { it.pluginId == plugin.id }) { "a plugin that calls must provide plugin/onCallStateChanged" }

    val recipient = withContext(Dispatchers.IO) { SignalDatabase.recipients.getByAci(aci).orElse(null)?.let { Recipient.resolved(it) } }
    check(recipient != null && !recipient.isSelf && !recipient.isBlocked) { "this account is not among your contacts" }
    checkNotBusy(context)

    val expected = PluginCall(plugin.id, plugin.name, recipient.id, callId = null, name = label(params, "display_name"), number = label(params, "display_number"))
    val contact = recipient.getDisplayName(context)
    val answer = PluginQuestion.ask(context, PluginQuestion.StartCall(plugin.name, expected.details.ifEmpty { contact }, contact), isClicked)
    check(answer != null) { "you did not allow the call" }
    check(answer) { "Signal may not use the microphone" }
    checkNotBusy(context)

    if (data != null) {
      check(withContext(Dispatchers.IO) { send(context, recipient, data) }) { "the call request could not be sent" }
    }
    check(expect(expected)) { "another call is active" }
    AppDependencies.signalCallManager.startOutgoingAudioCall(recipient)
    context.startActivity(CallIntent.Builder(context).withIntentFlags(Intent.FLAG_ACTIVITY_NEW_TASK).build())
    val callId = awaitStart(expected)
    check(callId != null) { "the call did not start" }
    return buildJsonObject { put("call_id", callId) }
  }

  private fun checkNotBusy(context: Context) {
    val state = EventBus.default.getStickyEvent<WebRtcViewModel>()?.state
    check(state?.inOngoingCall != true && !TelephonyUtil.isAnyPstnLineBusy(context)) { "another call is active" }
  }

  private fun send(context: Context, recipient: Recipient, data: ByteArray): Boolean = try {
    AppDependencies.signalServiceMessageSender.sendCallMessage(
      RecipientUtil.toSignalServiceAddress(context, recipient),
      SealedSenderAccessUtil.getSealedSenderAccessFor(recipient),
      SignalServiceCallMessage.forOpaque(OpaqueMessage(data, OpaqueMessage.Urgency.HANDLE_IMMEDIATELY), null)
    )
    true
  } catch (e: Exception) {
    Log.w(TAG, "The data for a call was not sent", e)
    false
  }
}

/** The plugins of [PluginSystem]. */
private object PluginSystemCalls : PluginCallHost {

  override fun providers(method: String): List<PluginCallHost.Provider> = PluginSystem.connectedManifests()
    .mapNotNull { manifest -> manifest.provides.values.filter { it.method == method }.maxOfOrNull { it.priority ?: 0 }?.let { it to manifest.plugin } }
    .sortedByDescending { (priority, _) -> priority }
    .map { (_, plugin) -> PluginCallHost.Provider(plugin.id, plugin.name) }

  override fun isConnected(pluginId: String): Boolean = PluginSystem.connectionManager.isConnected(pluginId)

  override fun ask(pluginId: String, method: String, params: JsonElement): JsonElement? =
    PluginSystem.connectionManager.sendToPlugin(pluginId, method, params)?.takeIf { it.error == null }?.result

  override fun notify(pluginId: String, method: String, params: JsonElement) = PluginSystem.connectionManager.notifyPlugin(pluginId, method, params)

  private val contacts by lazy { AppDependencies.application.getSharedPreferences("plugin_call_contacts", Context.MODE_PRIVATE) }

  override fun pluginOf(recipientId: RecipientId): String? = contacts.getString(recipientId.serialize(), null)

  override fun setPluginOf(recipientId: RecipientId, pluginId: String) {
    if (pluginOf(recipientId) != pluginId) contacts.edit().putString(recipientId.serialize(), pluginId).apply()
  }
}
