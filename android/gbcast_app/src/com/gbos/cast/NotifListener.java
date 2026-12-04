package com.gbos.cast;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * Lets GBOS Cast look up this phone's live notifications by key, so a notification tapped on GBOS
 * can fire the phone notification's own tap action (see OpenNotifActivity), and streams them to the
 * laptop as GNOME notifications (PhoneBridge). The system binds it once Notification access is granted, either in Settings or with
 * `cmd notification allow_listener com.gbos.cast/com.gbos.cast.NotifListener`.
 */
public class NotifListener extends NotificationListenerService {
    private static final String TAG = "GBNotif";
    static volatile NotifListener instance;

    @Override
    public void onListenerConnected() {
        instance = this;
        Log.i(TAG, "notification listener connected");
        PhoneBridge.start(this);
        AppSync.watchPackages(this);
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        PhoneBridge.posted(sbn);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        PhoneBridge.removed(sbn);
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) instance = null;
        PhoneBridge.shutdown();
        AppSync.unwatchPackages(this);
        Log.i(TAG, "notification listener disconnected");
    }
}
