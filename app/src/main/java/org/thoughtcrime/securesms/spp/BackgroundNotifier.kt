package org.thoughtcrime.securesms.spp

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import org.signal.core.util.PendingIntentFlags
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.main.SettingsPageNavigationGlue.putPluginUiDestination
import org.thoughtcrime.securesms.notifications.NotificationChannels

/**
 * Shows notifications for messages/calls received on inactive accounts.
 */
object BackgroundNotifier {

  private val TAG = Log.tag(BackgroundNotifier::class)

  // Notification IDs for background accounts: base + hash of account id
  private const val NOTIFICATION_ID_BASE = 90000

  // A call that rings is not the notification of an earlier, missed one: the system opens the screen of a call only for a new notification.
  private const val RINGING_TAG = "ringing"

  fun showNewMessages(context: Context, account: AccountContextManager.AccountCredentials, count: Int) {
    val text = if (count == 1) context.getString(R.string.FcmFetchManager__you_may_have_messages) else "$count new messages"
    show(context, AccountContextManager.aciHash(account.aci), isCall = false, title = account.displayName.ifEmpty { account.e164 }, body = text)
  }

  /**
   * Shows what happened in a profile that is not open. A tap opens the plugin, where the user can switch
   * to it.
   *
   * @return false if the user does not allow notifications
   */
  fun show(context: Context, profileId: String, isCall: Boolean, title: String, body: String, offer: InactiveAccountCalls.Offer? = null): Boolean {
    val manager = NotificationManagerCompat.from(context)
    val channel = if (isCall) NotificationChannels.getInstance().CALLS else NotificationChannels.getInstance().ADDITIONAL_MESSAGE_NOTIFICATIONS
    if (!manager.areNotificationsEnabled() || manager.getNotificationChannelCompat(channel)?.importance == NotificationManagerCompat.IMPORTANCE_NONE) {
      Log.i(TAG, "Notifications are not allowed")
      return false
    }

    val id = notificationId(profileId, isCall)
    val intent = MainActivity.clearTop(context)
    PluginSystem.accountManagerPlugin()?.manifest?.plugin?.let { intent.putPluginUiDestination(it.id, it.name) }

    val builder = NotificationCompat.Builder(context, channel)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle(title)
      .setContentText(body)
      .setCategory(if (isCall) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_MESSAGE)
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .setContentIntent(PendingIntent.getActivity(context, id, intent, PendingIntentFlags.mutable()))
      .setAutoCancel(true)
      // Without a group the system can fold it together with others, and a tap would only open the app.
      .setGroup(profileId)
    val rings = isCall && offer != null && InactiveAccountCalls.start(context, InactiveAccountCalls.Ringing(profileId, offer, title, body))
    if (rings) ring(context, builder, id, profileId, title)

    return try {
      manager.notify(if (rings) RINGING_TAG else null, id, builder.build())
      true
    } catch (e: SecurityException) {
      Log.w(TAG, "Not allowed to post", e)
      false
    }
  }

  private fun ring(context: Context, builder: NotificationCompat.Builder, id: Int, profileId: String, title: String) {
    val show = PendingIntent.getActivity(context, id, AccountCallActivity.show(context, profileId), PendingIntentFlags.updateCurrent())
    val answer = PendingIntent.getActivity(context, id, AccountCallActivity.answer(context, profileId), PendingIntentFlags.updateCurrent())
    val ignore = PendingIntent.getBroadcast(context, id, Intent(context, AccountCallReceiver::class.java).putExtra("profile_id", profileId), PendingIntentFlags.updateCurrent())
    builder
      .setStyle(NotificationCompat.CallStyle.forIncomingCall(Person.Builder().setName(title).setImportant(true).build(), ignore, answer))
      .setFullScreenIntent(show, true)
      .setContentIntent(show)
      .setOngoing(true)
      .setAutoCancel(false)
  }

  fun cancelCall(context: Context, profileId: String) = NotificationManagerCompat.from(context).cancel(RINGING_TAG, notificationId(profileId, isCall = true))

  /** The profile is open now. */
  fun cancel(context: Context, profileId: String) {
    NotificationManagerCompat.from(context).cancel(notificationId(profileId, isCall = false))
    NotificationManagerCompat.from(context).cancel(notificationId(profileId, isCall = true))
    cancelCall(context, profileId)
  }

  private fun notificationId(profileId: String, isCall: Boolean): Int =
    NOTIFICATION_ID_BASE + profileId.hashCode().and(0xFFFF) * 2 + if (isCall) 1 else 0
}
