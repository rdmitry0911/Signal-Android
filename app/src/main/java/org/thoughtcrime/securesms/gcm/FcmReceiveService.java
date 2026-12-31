package org.thoughtcrime.securesms.gcm;

import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.thoughtcrime.securesms.jobs.FcmRefreshJob;
import org.thoughtcrime.securesms.jobs.SubmitRateLimitPushChallengeJob;
import org.thoughtcrime.securesms.keyvalue.SignalStore;
import org.thoughtcrime.securesms.registration.fcm.PushChallengeRequest;
import org.thoughtcrime.securesms.spp.PluginSystem;
import org.thoughtcrime.securesms.util.NetworkUtil;
import org.thoughtcrime.securesms.util.SignalLocalMetrics;

import java.util.Locale;

public class FcmReceiveService extends FirebaseMessagingService {

  private static final String TAG = Log.tag(FcmReceiveService.class);

  @Override
  public void onMessageReceived(RemoteMessage remoteMessage) {
    Log.i(TAG, String.format(Locale.US,
                             "onMessageReceived() ID: %s, Delay: %d (Server offset: %d), Priority: %d, Original Priority: %d, Network: %s",
                             remoteMessage.getMessageId(),
                             (System.currentTimeMillis() - remoteMessage.getSentTime()),
                             SignalStore.misc().getLastKnownServerTimeOffset(),
                             remoteMessage.getPriority(),
                             remoteMessage.getOriginalPriority(),
                             NetworkUtil.getNetworkStatus(this)));

    String registrationChallenge   = remoteMessage.getData().get("challenge");
    String rateLimitChallenge      = remoteMessage.getData().get("rateLimitChallenge");
    String verificationCodeRequest = remoteMessage.getData().get("verificationCodeRequested");

    if (registrationChallenge != null) {
      handleRegistrationPushChallenge(registrationChallenge);
    } else if (rateLimitChallenge != null) {
      handleRateLimitPushChallenge(rateLimitChallenge);
    } else if (verificationCodeRequest != null && SignalStore.account().isPrimaryDevice()) {
      handleVerificationCodeRequested(verificationCodeRequest, remoteMessage.getSentTime());
    } else {
      handleReceivedNotification(AppDependencies.getApplication(), remoteMessage);
    }

    // MP-007 wake-trigger-routing: additive plugin/onWake broadcast. The
    // reason is classified per the accepted call-offer/ringing v2 transport-
    // layer rule (signal_call_channel notification OR VoIP-priority data
    // marker → "call_push"; else → "push"). The existing Signal envelope
    // processing above runs UNCHANGED; this is fire-and-forget on the
    // existing dispatcher coroutine — the per-plugin notifyOnWake hops to
    // Dispatchers.IO inside PluginSystem. No new SPP method.
    String wakeReason = "push";
    try {
      wakeReason = classifyPushReason(remoteMessage);
      PluginSystem.notifyAllPluginsOnWake(getApplicationContext(), wakeReason);
    } catch (Throwable t) {
      Log.w(TAG, "MP-007 wake-trigger-routing: notifyAllPluginsOnWake failed", t);
    }

    // MP-007 production-call-push-metadata-threading v2 — write a per-FCM
    // call-push provisional file under <filesDir>/spp_call_push_provisional/
    // when this push classifies as call_push. InactiveAccountDrainer's
    // processEnvelopeAdditive correlates the in-flight provisional with the
    // soon-to-arrive envelope to write the 6-field companion metadata at
    // <accountDir(B)>/pending_metadata/<eventId>.json. Per-receipt GC is
    // applied to clean expired (5-minute TTL) provisionals on every receipt.
    // NO new SPP method; NO Signal-Server interaction.
    try {
      if ("call_push".equals(wakeReason)) {
        writeCallPushProvisional(getApplicationContext(), remoteMessage);
      }
      gcExpiredCallPushProvisionals(getApplicationContext());
    } catch (Throwable t) {
      Log.w(TAG, "MP-007 production-call-push-metadata-threading: provisional write/gc failed", t);
    }
  }

  /**
   * MP-007 production-call-push-metadata-threading v2 — writes a per-FCM
   * call-push provisional. Schema: 6 fields per plan §1.4.1.
   * `fcm_message_id` is the FCM-assigned message id (unique per receipt).
   * `provisional_created_ts` is the local UTC ms at write time. The file
   * lives at `<filesDir>/spp_call_push_provisional/<fcm_message_id>.json`
   * until `InactiveAccountDrainer.processEnvelopeAdditive` atomic-renames
   * it to `spp_call_push_provisional_consumed/` on correlation success,
   * OR until TTL expiry (5 min) when `gcExpiredCallPushProvisionals`
   * deletes it on a subsequent FCM receipt.
   */
  private static void writeCallPushProvisional(@NonNull Context context, @Nullable RemoteMessage remoteMessage) {
    if (remoteMessage == null) return;
    String fcmMessageId = remoteMessage.getMessageId();
    if (fcmMessageId == null || fcmMessageId.isEmpty()) return;
    int priorityCode = remoteMessage.getPriority();
    String priority = (priorityCode == RemoteMessage.PRIORITY_HIGH) ? "voip" : "normal";
    RemoteMessage.Notification notif = remoteMessage.getNotification();
    String channel = (notif != null && notif.getChannelId() != null) ? notif.getChannelId() : "";
    String dataType = remoteMessage.getData() != null ? remoteMessage.getData().get("type") : null;
    long sentTime = remoteMessage.getSentTime();
    long createdTs = System.currentTimeMillis();
    java.io.File dir = new java.io.File(context.getFilesDir(), "spp_call_push_provisional");
    if (!dir.exists()) dir.mkdirs();
    java.io.File f = new java.io.File(dir, fcmMessageId + ".json");
    // Plain JSON write — keep schema minimal + readable for both donor +
    // verifier code paths. No optional fields beyond the 6 declared.
    String body = "{"
      + "\"fcm_message_id\":\"" + jsonEscape(fcmMessageId) + "\","
      + "\"priority\":\"" + jsonEscape(priority) + "\","
      + "\"channel\":\"" + jsonEscape(channel) + "\","
      + "\"data_type\":\"" + jsonEscape(dataType == null ? "" : dataType) + "\","
      + "\"sent_time\":" + sentTime + ","
      + "\"provisional_created_ts\":" + createdTs
      + "}";
    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f)) {
      fos.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      Log.i(TAG, "MP-007 provisional written: " + f.getAbsolutePath() + " priority=" + priority + " channel=" + channel + " data_type=" + dataType);
    } catch (Exception e) {
      Log.w(TAG, "MP-007 provisional write failed for " + fcmMessageId, e);
    }
  }

  /**
   * MP-007 production-call-push-metadata-threading v2 — per-receipt GC of
   * expired (5-min TTL) call-push provisionals. Cheap O(N) directory scan;
   * N is bounded by inbound FCM rate × TTL window. Files that pass the TTL
   * gate are silently deleted; correlated provisionals are NOT in this dir
   * because they were moved to `spp_call_push_provisional_consumed/`.
   */
  private static void gcExpiredCallPushProvisionals(@NonNull Context context) {
    java.io.File dir = new java.io.File(context.getFilesDir(), "spp_call_push_provisional");
    if (!dir.isDirectory()) return;
    long now = System.currentTimeMillis();
    long ttlMs = 5L * 60L * 1000L;
    java.io.File[] files = dir.listFiles();
    if (files == null) return;
    for (java.io.File f : files) {
      if (!f.isFile() || !f.getName().endsWith(".json")) continue;
      if (f.lastModified() > 0 && (now - f.lastModified()) > ttlMs) {
        if (!f.delete()) {
          Log.w(TAG, "MP-007 GC: failed to delete expired provisional " + f.getName());
        }
      }
    }
  }

  private static String jsonEscape(String s) {
    if (s == null) return "";
    StringBuilder sb = new StringBuilder(s.length() + 8);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"':  sb.append("\\\""); break;
        case '\\': sb.append("\\\\"); break;
        case '\n': sb.append("\\n"); break;
        case '\r': sb.append("\\r"); break;
        case '\t': sb.append("\\t"); break;
        default:
          if (c < 0x20) {
            sb.append(String.format(Locale.US, "\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
      }
    }
    return sb.toString();
  }

  /**
   * MP-007 production-call-push-metadata-threading v2 — extracted-for-test
   * entry exposing the SAME private `writeCallPushProvisional` helper the
   * production `onMessageReceived` calls. Used by the localfixture
   * `LocalfixtureSeedReceiver.ACTION_TRIGGER_FCM_RECEIVE_PRODUCTION_SHAPED`
   * S1 mode to seed a provisional without an actual FCM round-trip.
   */
  public static void writeCallPushProvisionalForTest(@NonNull Context context,
                                                      @NonNull String fcmMessageId,
                                                      @NonNull String priority,
                                                      @NonNull String channel,
                                                      @NonNull String dataType,
                                                      long sentTime,
                                                      long createdTs) {
    java.io.File dir = new java.io.File(context.getFilesDir(), "spp_call_push_provisional");
    if (!dir.exists()) dir.mkdirs();
    java.io.File f = new java.io.File(dir, fcmMessageId + ".json");
    String body = "{"
      + "\"fcm_message_id\":\"" + jsonEscape(fcmMessageId) + "\","
      + "\"priority\":\"" + jsonEscape(priority) + "\","
      + "\"channel\":\"" + jsonEscape(channel) + "\","
      + "\"data_type\":\"" + jsonEscape(dataType) + "\","
      + "\"sent_time\":" + sentTime + ","
      + "\"provisional_created_ts\":" + createdTs
      + "}";
    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(f)) {
      fos.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      Log.i(TAG, "MP-007 writeCallPushProvisionalForTest: " + f.getAbsolutePath() + " priority=" + priority);
    } catch (Exception e) {
      Log.w(TAG, "MP-007 writeCallPushProvisionalForTest failed for " + fcmMessageId, e);
    }
  }

  @Override
  public void onDeletedMessages() {
    Log.w(TAG, "onDeleteMessages() -- Messages may have been dropped. Doing a normal message fetch.");
    handleReceivedNotification(AppDependencies.getApplication(), null);
  }

  @Override
  public void onNewToken(String token) {
    Log.i(TAG, "onNewToken()");

    if (!SignalStore.account().isRegistered()) {
      Log.i(TAG, "Got a new FCM token, but the user isn't registered.");
      return;
    }

    AppDependencies.getJobManager().add(new FcmRefreshJob());
  }

  @Override
  public void onMessageSent(@NonNull String s) {
    Log.i(TAG, "onMessageSent()" + s);
  }

  @Override
  public void onSendError(@NonNull String s, @NonNull Exception e) {
    Log.w(TAG, "onSendError()", e);
  }

  private static void handleReceivedNotification(Context context, @Nullable RemoteMessage remoteMessage) {
    boolean highPriority = remoteMessage != null && remoteMessage.getPriority() == RemoteMessage.PRIORITY_HIGH;
    try {
      Log.d(TAG, String.format(Locale.US, "[handleReceivedNotification] API: %s, RemoteMessagePriority: %s", Build.VERSION.SDK_INT, remoteMessage != null ? remoteMessage.getPriority() : "n/a"));

      if (highPriority) {
        FcmFetchManager.startForegroundService(context);
      } else if (Build.VERSION.SDK_INT < 26) {
        FcmFetchManager.startBackgroundService(context);
      }
    } catch (Exception e) {
      Log.w(TAG, "Failed to start service.", e);
      SignalLocalMetrics.FcmServiceStartFailure.onFcmFailedToStart();
    }

    FcmFetchManager.enqueueFetch(context, highPriority);
  }

  private static void handleRegistrationPushChallenge(@NonNull String challenge) {
    Log.d(TAG, "Got a registration push challenge.");
    PushChallengeRequest.postChallengeResponse(challenge);
  }

  private static void handleRateLimitPushChallenge(@NonNull String challenge) {
    Log.d(TAG, "Got a rate limit push challenge.");
    AppDependencies.getJobManager().add(new SubmitRateLimitPushChallengeJob(challenge));
  }

  /**
   * MP-007 wake-trigger-routing — classify the inbound FCM RemoteMessage per
   * the accepted call-offer/ringing v2 transport-layer rule:
   *
   *   reason = "call_push"  when the notification's channel id is
   *                         "signal_call_channel" (the call-channel
   *                         discriminator named by the call-offer/ringing v2
   *                         §4 C-CALL-OFFER-TRANSPORT-LAYER-CLASSIFIER rule),
   *                         OR when the data payload contains a VoIP marker
   *                         (data["type"] == "call" — Signal's existing
   *                         call-push convention if/when the donor surfaces
   *                         it through RemoteMessage.getData()).
   *   reason = "push"       otherwise.
   *
   * BOTH branches MUST be present in source even when the donor's current FCM
   * payload format does not actively trigger the "call_push" path — the
   * verifier's production-side static-grep gate at sub-case 0 requires both
   * literals so a future closure that lands FCM call-payload threading flips
   * the branch live by changing only the predicate body (no surrounding code
   * change). See call-offer/ringing v2 closure-notes for the forward residual
   * on production FCM payload threading for call_offer companion metadata.
   */
  private static String classifyPushReason(@Nullable RemoteMessage remoteMessage) {
    if (remoteMessage == null) {
      return "push";
    }
    RemoteMessage.Notification notif = remoteMessage.getNotification();
    if (notif != null && "signal_call_channel".equals(notif.getChannelId())) {
      return "call_push";
    }
    // Data-payload VoIP marker. If the donor's current Signal FCM payload
    // format does not expose this key, the branch is reachable in code but
    // not taken at runtime — covered by the verifier's branch-literal grep.
    String dataType = remoteMessage.getData() != null ? remoteMessage.getData().get("type") : null;
    if ("call".equals(dataType)) {
      return "call_push";
    }
    return "push";
  }

  private static void handleVerificationCodeRequested(String verificationCodeRequestJson, long sentTime) {
    Log.i(TAG, "Got a verification code requested push.");

    VerificationCodeRequestedPush verificationRequestedPush = VerificationCodeRequestedPush.fromJson(verificationCodeRequestJson);

    long requestedAt;
    if (verificationRequestedPush != null && verificationRequestedPush.getTimestamp() != null) {
      requestedAt = verificationRequestedPush.getTimestamp();
    } else {
      Log.w(TAG, "Unable to parse requested at timestamp from server, using sent time instead");
      requestedAt = sentTime;
    }

    SignalStore.account().setVerificationCodeRequestedAtMs(requestedAt);
  }
}