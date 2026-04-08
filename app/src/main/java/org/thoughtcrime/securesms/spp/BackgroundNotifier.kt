package org.thoughtcrime.securesms.spp

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.signal.core.util.PendingIntentFlags
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.notifications.NotificationChannels

/**
 * Shows notifications for messages/calls received on inactive accounts.
 */
object BackgroundNotifier {

  private val TAG = Log.tag(BackgroundNotifier::class)

  // Notification IDs for background accounts: base + hash of account id
  private const val NOTIFICATION_ID_BASE = 90000

  fun showNewMessages(context: Context, account: AccountContextManager.AccountCredentials, count: Int) {
    if (!hasNotificationPermission(context)) return

    val accountName = account.displayName.ifEmpty { account.e164 }
    val aciHash = AccountContextManager.aciHash(account.aci)
    val notificationId = NOTIFICATION_ID_BASE + aciHash.hashCode().and(0xFFFF)

    val switchIntent = Intent(context, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
      putExtra("switch_to_account", aciHash)
    }

    val notification = NotificationCompat.Builder(context, NotificationChannels.getInstance().ADDITIONAL_MESSAGE_NOTIFICATIONS)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle("Rinq — $accountName")
      .setContentText(
        if (count == 1) context.getString(R.string.FcmFetchManager__you_may_have_messages)
        else "$count new messages"
      )
      .setCategory(NotificationCompat.CATEGORY_MESSAGE)
      .setContentIntent(PendingIntent.getActivity(context, notificationId, switchIntent, PendingIntentFlags.mutable()))
      .setAutoCancel(true)
      .setVibrate(longArrayOf(0, 250))
      .setOnlyAlertOnce(false)
      .build()

    NotificationManagerCompat.from(context).notify(notificationId, notification)
    Log.i(TAG, "Notification for $accountName: $count messages")
  }

  fun showIncomingCall(context: Context, account: AccountContextManager.AccountCredentials) {
    if (!hasNotificationPermission(context)) return

    val accountName = account.displayName.ifEmpty { account.e164 }
    val aciHash = AccountContextManager.aciHash(account.aci)
    val notificationId = NOTIFICATION_ID_BASE + aciHash.hashCode().and(0xFFFF) + 1

    val switchIntent = Intent(context, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
      putExtra("switch_to_account", aciHash)
    }

    val notification = NotificationCompat.Builder(context, NotificationChannels.getInstance().CALLS)
      .setSmallIcon(R.drawable.ic_notification)
      .setContentTitle("Incoming call — $accountName")
      .setContentText("Switch to answer")
      .setCategory(NotificationCompat.CATEGORY_CALL)
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .setContentIntent(PendingIntent.getActivity(context, notificationId, switchIntent, PendingIntentFlags.mutable()))
      .setAutoCancel(true)
      .setVibrate(longArrayOf(0, 500, 200, 500))
      .setOngoing(true)
      .build()

    NotificationManagerCompat.from(context).notify(notificationId, notification)
    Log.i(TAG, "Incoming call notification for $accountName")
  }

  private fun hasNotificationPermission(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
  }
}
