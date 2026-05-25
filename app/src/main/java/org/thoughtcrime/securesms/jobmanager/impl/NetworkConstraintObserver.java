package org.thoughtcrime.securesms.jobmanager.impl;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;

import androidx.annotation.NonNull;

import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.jobmanager.ConstraintObserver;

public class NetworkConstraintObserver implements ConstraintObserver {

  private static final String REASON = Log.tag(NetworkConstraintObserver.class);

  private final Application application;

  /**
   * MP-007 wake-trigger-routing — offline→online edge tracker for the
   * `network_online` wake reason. CONNECTIVITY_ACTION fires on EVERY
   * connectivity broadcast (including signal-strength changes and other
   * non-edge events) per the BroadcastReceiver contract, so we maintain
   * the last-observed online state and only fire `plugin/onWake({reason:
   * "network_online"})` when the prior state was offline and the current
   * state is online. `null` initial state means the first onReceive after
   * process boot is treated as a snapshot — no wake fires; the cold case
   * is already covered by `app_start` via PluginSystem.onPluginConnected.
   * `volatile` for safe publication should any non-main thread read the
   * field (the BroadcastReceiver contract dispatches onReceive on the
   * main thread, but the field is small and the volatile cost is
   * negligible).
   */
  private volatile Boolean previousOnlineSnapshot = null;

  public NetworkConstraintObserver(Application application) {
    this.application = application;
  }

  @Override
  public void register(@NonNull Notifier notifier) {
    application.registerReceiver(new BroadcastReceiver() {
      @Override
      public void onReceive(Context context, Intent intent) {
        NetworkConstraint constraint = new NetworkConstraint.Factory(application).create();

        boolean currentlyOnline = constraint.isMet();

        if (currentlyOnline) {
          notifier.onConstraintMet(REASON);
        }

        // MP-007 wake-trigger-routing: additive offline→online edge wake.
        // The existing notifier.onConstraintMet path above is UNCHANGED;
        // this hook runs after it. Fire-and-forget; the per-plugin
        // notifyOnWake hops to Dispatchers.IO inside PluginSystem.
        // No new SPP method.
        try {
          Boolean prior = previousOnlineSnapshot;
          if (prior != null && prior.equals(Boolean.FALSE) && currentlyOnline) {
            org.thoughtcrime.securesms.spp.PluginSystem.notifyAllPluginsOnWake(context, "network_online");
          }
          previousOnlineSnapshot = currentlyOnline;
        } catch (Throwable t) {
          Log.w(REASON, "MP-007 wake-trigger-routing: notifyAllPluginsOnWake(network_online) failed", t);
        }
      }
    }, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
  }
}
