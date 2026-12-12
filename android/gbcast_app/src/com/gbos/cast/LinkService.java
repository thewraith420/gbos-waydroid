package com.gbos.cast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.util.Log;

/**
 * Keeps GBOS Cast running while it is linked to your PCs.
 *
 * Android 17 freezes this app's process about 20 s after the last new notification, even while its notification
 * listener is bound (MEASURED 2026-12-11: process state "bound foreground service", not cached, frozen anyway). A
 * frozen process sends no heartbeats, so every PC link drops, and what a PC sends meanwhile (a call's Hang up, a widget
 * tap) is lost. A foreground service of its own keeps the process out of the freezer and keeps its network in Doze.
 * Android requires a notification for it: a silent, minimized one ("Linked to your PC") with no status bar icon.
 *
 * Started by PhoneBridge when the notification listener connects, stopped when it disconnects.
 */
public class LinkService extends Service {
    private static final String TAG = "GBLinkService";
    private static final String CHANNEL = "pc_link";
    private static final int NOTIF_ID = 43;

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, LinkService.class));
        } catch (Exception e) {
            // Android refuses a foreground-service start from the background in some states; the link still works,
            // only the process may be frozen between notifications.
            Log.w(TAG, "start: " + e);
        }
    }

    static void stop(Context c) {
        try {
            c.stopService(new Intent(c, LinkService.class));
        } catch (Exception e) {
            Log.w(TAG, "stop: " + e);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            Log.i(TAG, "linked: running in the foreground");
        } catch (Exception e) {
            Log.w(TAG, "startForeground: " + e);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Linked to your PC", NotificationManager.IMPORTANCE_MIN);
        ch.setDescription("Keeps notifications, calls and widgets reaching your PCs. Silent and minimized.");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("Linked to your PC")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentIntent(open)
                .setOngoing(true)
                .setShowWhen(false)
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
