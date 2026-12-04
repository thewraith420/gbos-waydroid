package com.gbos.touch;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Small phone features for the laptop's Phone Hub (GNOME extension / link daemon), all from the shell uid:
 * battery level, Do Not Disturb, and "ring my phone".
 */
final class PhoneExtras {
    private PhoneExtras() {
    }

    /** Run a shell command as this (shell) user and return its output. */
    private static String exec(String... cmd) {
        try {
            java.lang.Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                for (String l; (l = r.readLine()) != null; ) sb.append(l).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** "battery level=82 charging=true plugged=ac|usb|wireless|none" (level=-1 if unknown). */
    static String battery() {
        String d = exec("dumpsys", "battery");
        int level = -1, status = 0;
        String plugged = "none";
        for (String l : d.split("\n")) {
            String t = l.trim();
            try {
                if (t.startsWith("level:")) level = Integer.parseInt(t.substring(6).trim());
                else if (t.startsWith("status:")) status = Integer.parseInt(t.substring(7).trim().split("\\D")[0]);
            } catch (NumberFormatException ignored) {
            }
            if (t.equals("AC powered: true")) plugged = "ac";
            else if (t.equals("USB powered: true") && "none".equals(plugged)) plugged = "usb";
            else if (t.equals("Wireless powered: true") && "none".equals(plugged)) plugged = "wireless";
        }
        boolean charging = status == 2 || status == 5;          // BatteryManager.BATTERY_STATUS_CHARGING / FULL
        return "battery level=" + level + " charging=" + charging + " plugged=" + plugged;
    }

    /** how = on | off | status. "dnd on|off". On = priority only (calls/alarms from priority contacts still ring). */
    static String dnd(String how) {
        if ("on".equals(how)) exec("cmd", "notification", "set_dnd", "priority");
        else if ("off".equals(how)) exec("cmd", "notification", "set_dnd", "off");
        String z = exec("settings", "get", "global", "zen_mode").trim();
        return "dnd " + ("0".equals(z) || z.isEmpty() ? "off" : "on");
    }

    // ---- ring my phone

    private static MediaPlayer player;
    private static int savedAlarmVolume = -1;
    private static Thread stopper;

    /** how = on | off. Plays the alarm sound at full alarm volume (sounds even on silent / DND) for up to 30 s. */
    static synchronized String ring(String how) {
        if ("on".equals(how)) {
            if (player == null) startRing();
        } else {
            stopRing("stopped from the laptop");
        }
        return "ring " + (player != null ? "on" : "off");
    }

    private static void startRing() {
        try {
            Context ctx = VirtualScreen.systemContext();
            Uri uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_ALARM);
            if (uri == null) uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_RINGTONE);
            if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM);
                am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            }
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            mp.setDataSource(ctx, uri);
            mp.setLooping(true);
            mp.prepare();
            mp.start();
            player = mp;
            System.out.println("RING started (" + uri + ")");
            stopper = new Thread(new Runnable() {
                public void run() {
                    try {
                        Thread.sleep(30_000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    synchronized (PhoneExtras.class) {
                        stopRing("30 s elapsed");
                    }
                }
            }, "gb-ring-stop");
            stopper.setDaemon(true);
            stopper.start();
        } catch (Throwable t) {
            System.out.println("RING failed: " + t);
            stopRing("start failed");
        }
    }

    private static void stopRing(String why) {
        if (stopper != null && stopper != Thread.currentThread()) stopper.interrupt();
        stopper = null;
        boolean was = player != null;
        if (player != null) {
            try { player.stop(); } catch (Throwable ignored) {}
            try { player.release(); } catch (Throwable ignored) {}
            player = null;
        }
        if (savedAlarmVolume >= 0) {
            try {
                AudioManager am = (AudioManager) VirtualScreen.systemContext().getSystemService(Context.AUDIO_SERVICE);
                if (am != null) am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0);
            } catch (Throwable ignored) {
            }
            savedAlarmVolume = -1;
        }
        if (was) System.out.println("RING stopped (" + why + ")");
    }
}
