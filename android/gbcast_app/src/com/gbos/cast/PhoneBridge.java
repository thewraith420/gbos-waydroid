package com.gbos.cast;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * This phone's notifications on the laptop, kept in sync both ways (host side: host/phonehub/gb-phone-bridge.py).
 *
 * One connection to the laptop on TCP 8093, held for as long as the notification listener is bound (the system keeps it
 * alive). After "GBPHONE1 <token>" / "OK" both sides exchange JSON lines: this side sends every posted / removed
 * notification plus, after each connect, a snapshot of the keys still active (so the laptop drops anything cleared while
 * they were apart); the laptop sends "dismiss" (cleared there -> cancel here) and "reply" (text for the notification's
 * own reply action - the same RemoteInput mechanism a watch or Android Auto uses). Heartbeats both ways every 2 s; a
 * silent laptop for 10 s means reconnect. Reconnects back off 2 s -> 30 s while the laptop is unreachable.
 */
final class PhoneBridge {
    private static final String TAG = "GBPhoneBridge";
    static final int PORT = 8093;
    private static final int TEXT_MAX = 2000;

    private static PhoneBridge instance;

    private final NotificationListenerService listener;
    private final LinkedBlockingQueue<String> out = new LinkedBlockingQueue<>(500);
    private final Set<String> iconsSent = new HashSet<>();
    private volatile boolean running = true;
    private volatile Socket sock;

    private final PhoneMedia media;

    private PhoneBridge(NotificationListenerService l) {
        listener = l;
        media = new PhoneMedia(l, this::queue);
    }

    static synchronized void start(NotificationListenerService l) {
        if (instance != null) instance.stop();
        instance = new PhoneBridge(l);
        instance.media.start();
        Thread t = new Thread(instance::run, "gb-phone-bridge");
        t.setDaemon(true);
        t.start();
    }

    static synchronized void shutdown() {
        if (instance != null) instance.stop();
        instance = null;
    }

    static void posted(StatusBarNotification sbn) {
        PhoneBridge b = instance;
        if (b != null) b.queueNotif(sbn);
    }

    static void removed(StatusBarNotification sbn) {
        PhoneBridge b = instance;
        if (b == null || sbn == null) return;
        try {
            b.queue(new JSONObject().put("t", "removed").put("key", sbn.getKey()));
        } catch (Exception ignored) {
        }
    }

    private void stop() {
        running = false;
        media.stop();
        try { if (sock != null) sock.close(); } catch (Exception ignored) { }
    }

    private void queue(JSONObject o) {
        if (!out.offer(o.toString())) {          // laptop away long enough to fill the queue: drop the oldest
            out.poll();
            out.offer(o.toString());
        }
    }

    // ---- what we send

    /** Group summaries repeat their children, so they're skipped; everything else goes (the laptop applies the blocklist). */
    private void queueNotif(StatusBarNotification sbn) {
        if (sbn == null) return;
        Notification n = sbn.getNotification();
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        try {
            String pkg = sbn.getPackageName();
            synchronized (iconsSent) {
                if (iconsSent.add(pkg)) queueIcon(pkg);
            }
            Bundle x = n.extras;
            CharSequence title = x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);
            if (title == null) title = x.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence text = lastMessage(x);
            if (text == null) text = x.getCharSequence(Notification.EXTRA_BIG_TEXT);
            if (text == null) text = x.getCharSequence(Notification.EXTRA_TEXT);
            JSONObject o = new JSONObject()
                    .put("t", "notif").put("key", sbn.getKey()).put("pkg", pkg).put("app", label(pkg))
                    .put("title", clip(title)).put("text", clip(text))
                    .put("reply", replyAction(n) != null)
                    .put("silent", isSilent(sbn))
                    .put("ongoing", (n.flags & Notification.FLAG_ONGOING_EVENT) != 0);
            queue(o);
        } catch (Exception e) {
            Log.w(TAG, "notif " + sbn.getKey() + ": " + e);
        }
    }

    private static CharSequence lastMessage(Bundle x) {
        Parcelable[] msgs = x.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable.class);
        if (msgs == null || msgs.length == 0) return null;
        Object last = msgs[msgs.length - 1];
        if (!(last instanceof Bundle)) return null;
        Bundle m = (Bundle) last;
        CharSequence body = m.getCharSequence("text");
        CharSequence sender = m.getCharSequence("sender");
        return sender != null && body != null ? sender + ": " + body : body;
    }

    private boolean isSilent(StatusBarNotification sbn) {
        try {
            NotificationListenerService.Ranking r = new NotificationListenerService.Ranking();
            if (listener.getCurrentRanking().getRanking(sbn.getKey(), r)) {
                return r.getImportance() <= android.app.NotificationManager.IMPORTANCE_LOW;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private String label(String pkg) {
        try {
            PackageManager pm = listener.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    private void queueIcon(String pkg) {
        try {
            byte[] png = AppSync.render(listener.getPackageManager().getApplicationIcon(pkg));
            if (png != null) {
                queue(new JSONObject().put("t", "icon").put("pkg", pkg)
                        .put("png", Base64.encodeToString(png, Base64.NO_WRAP)));
            }
        } catch (Exception ignored) {
        }
    }

    private static String clip(CharSequence s) {
        if (s == null) return "";
        String v = s.toString();
        return v.length() > TEXT_MAX ? v.substring(0, TEXT_MAX) + "…" : v;
    }

    // ---- what we receive

    private static Notification.Action replyAction(Notification n) {
        if (n.actions == null) return null;
        for (Notification.Action a : n.actions) {
            RemoteInput[] ri = a.getRemoteInputs();
            if (ri == null) continue;
            for (RemoteInput r : ri) if (r.getAllowFreeFormInput()) return a;
        }
        return null;
    }

    private void handle(JSONObject m) {
        String t = m.optString("t"), key = m.optString("key");
        if ("dismiss".equals(t) && !key.isEmpty()) {
            try {
                listener.cancelNotification(key);   // also clears GBOS's mirror of it
            } catch (Exception e) {
                Log.w(TAG, "dismiss " + key + ": " + e);
            }
        } else if ("reply".equals(t) && !key.isEmpty()) {
            reply(key, m.optString("text"));
        } else if ("mediactl".equals(t)) {
            media.control(m.optString("cmd"));
        }
    }

    private void reply(String key, String text) {
        if (text == null || text.isEmpty()) return;
        try {
            StatusBarNotification[] found = listener.getActiveNotifications(new String[]{key});
            if (found == null || found.length == 0) {
                Log.i(TAG, "reply: notification gone " + key);
                return;
            }
            Notification.Action a = replyAction(found[0].getNotification());
            if (a == null) {
                Log.i(TAG, "reply: no reply action on " + key);
                return;
            }
            RemoteInput[] inputs = a.getRemoteInputs();
            Bundle results = new Bundle();
            for (RemoteInput r : inputs) if (r.getAllowFreeFormInput()) results.putCharSequence(r.getResultKey(), text);
            Intent fill = new Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            RemoteInput.addResultsToIntent(inputs, fill, results);
            RemoteInput.setResultsSource(fill, RemoteInput.SOURCE_FREE_FORM_INPUT);
            a.actionIntent.send(listener, 0, fill);
            Log.i(TAG, "reply sent to " + found[0].getPackageName());
        } catch (PendingIntent.CanceledException e) {
            Log.w(TAG, "reply: action cancelled " + key);
        } catch (Exception e) {
            Log.w(TAG, "reply " + key + ": " + e);
        }
    }

    // ---- connection

    private void run() {
        long backoff = 2000;
        int fails = 0;
        while (running) {
            String host = CaptureService.host(listener);
            if (host == null || host.isEmpty()) {
                sleep(5000);
                continue;
            }
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, PORT), 3000);
                s.setSoTimeout(10_000);              // the laptop heartbeats every 2 s
                s.setTcpNoDelay(true);
                sock = s;
                OutputStream o = s.getOutputStream();
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                o.write(("GBPHONE1 " + CaptureService.INPUT_TOKEN + "\n").getBytes(StandardCharsets.UTF_8));
                o.flush();
                if (!"OK".equals(in.readLine())) throw new java.io.IOException("refused");
                Log.i(TAG, "connected to " + host);
                backoff = 2000;
                fails = 0;
                synchronized (iconsSent) { iconsSent.clear(); }
                out.clear();
                sendSnapshot();
                media.resend();
                AppSync.pushIfStale(listener);
                Thread reader = new Thread(() -> readLoop(in, s), "gb-phone-bridge-in");
                reader.setDaemon(true);
                reader.start();
                long lastBeat = 0;
                while (running && !s.isClosed()) {
                    String line = out.poll(500, TimeUnit.MILLISECONDS);
                    long now = System.currentTimeMillis();
                    if (line == null && now - lastBeat >= 2000) line = "{\"t\":\"hb\"}";
                    if (line == null) continue;
                    if (line.startsWith("{\"t\":\"hb\"")) lastBeat = now;
                    o.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    o.flush();
                }
            } catch (Exception e) {
                if (running) Log.i(TAG, "link to " + host + " ended: " + e.getMessage());
                fails++;
            } finally {
                sock = null;
            }
            // The saved address is the laptop of the network the app was set up on. MEASURED 2026-11-30: at work the
            // notification link kept dialling the home address while App Cast (whose helper looks again) worked.
            // After two failures, ask this network where the laptop is (at most once a minute) and switch to it.
            if (running && fails >= 2 && Discovery.relocate(listener, host) != null) {
                fails = 0;
                backoff = 2000;
                continue;
            }
            if (running) {
                sleep(backoff);
                backoff = Math.min(backoff * 2, 30_000);
            }
        }
    }

    private void readLoop(BufferedReader in, Socket s) {
        try {
            String line;
            while ((line = in.readLine()) != null) {
                try {
                    handle(new JSONObject(line));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        } finally {
            try { s.close(); } catch (Exception ignored) { }   // also ends the writer loop
        }
    }

    /** Every active notification, then the full key list so the laptop can drop what was cleared meanwhile. */
    private void sendSnapshot() {
        try {
            StatusBarNotification[] all = listener.getActiveNotifications();
            JSONArray keys = new JSONArray();
            if (all != null) {
                for (StatusBarNotification sbn : all) {
                    queueNotif(sbn);
                    keys.put(sbn.getKey());
                }
            }
            queue(new JSONObject().put("t", "snapshot").put("keys", keys));
        } catch (Exception e) {
            Log.w(TAG, "snapshot: " + e);
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
