package com.gbos.cast;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Has a paired PC start the phone helper again when it has stopped, without anyone pressing Re-arm. FOUND 2026-12-30:
 * the helper was gone after a night, and with the PC and the phone both at work nothing asked for a new one for 26
 * minutes, until casting was switched on by hand: RearmJob ran at boot only.
 *
 * tick() is called every 10 s by PhoneBridge with the PCs it reaches. A phone that joins a Wi-Fi network also gets a
 * fresh RearmJob (networkUp), which searches for the PC at a new address: only the helper knows it otherwise.
 */
final class HelperKeeper {
    private static final String TAG = "GBOSCast";

    private HelperKeeper() {}

    private static final HelperPace PACE = new HelperPace();
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static int turn;
    /** What tick() last waited for: logged once, not every 10 s. */
    private static String waiting = "";

    /** True when this phone is set up for the helper and none is running. Blocks for up to 0.5 s. */
    static boolean gone(Context c) {
        return Link.paired(c) && !CastControl.helperListening();
    }

    /** Whether we may switch wireless debugging on, without which no PC can start a helper. */
    static boolean allowed(Context c) {
        return c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * The PC's answer when USB debugging is off: Android then stops a helper as soon as wireless debugging goes off, and
     * an owner who switched debugging off does not want it back on every half hour. Only the PC can tell: Android 17
     * tells an app that USB debugging is off when it is on (MEASURED 2026-12-30: 0 here, 1 in adb shell).
     */
    static final String USB_DEBUGGING_OFF = "ERR usb-debugging-off";

    /** pcs: the addresses at which a paired PC answered just now (its certificate checked). */
    static void tick(Context c, List<String> pcs) {
        if (BUSY.get()) return;
        boolean gone = gone(c);
        String wait = !gone ? "" : pcs.isEmpty() ? "no paired PC answers"
                : allowed(c) ? null : "GBOS Cast may not switch wireless debugging on (run phone setup on the PC)";
        if (wait != null && !wait.isEmpty() && !wait.equals(waiting)) Log.i(TAG, "the phone helper is not running: " + wait);
        waiting = wait;
        if (!PACE.due(SystemClock.elapsedRealtime(), gone, wait == null)) return;
        if (!BUSY.compareAndSet(false, true)) return;
        final String host = pcs.get((turn++ & 0xffff) % pcs.size());      // the next one each time: one may lack adb access
        new Thread(() -> {
            try {
                Log.i(TAG, "the phone helper is not running: asking " + host + " to start it");
                if (CastControl.rearm(c, host)) {
                    Log.i(TAG, "phone helper started by " + host);
                } else {
                    String why = CastControl.rearmReply;
                    Log.i(TAG, "the phone helper did not start: " + why);
                    if (why.startsWith(USB_DEBUGGING_OFF)) PACE.giveUp();
                }
            } finally {
                PACE.tried(SystemClock.elapsedRealtime());
                BUSY.set(false);
            }
        }, "gb-helper-keeper").start();
    }

    /** The phone joined a Wi-Fi network (or this process started on one). Not for the main thread. */
    static void networkUp(Context c) {
        PACE.fresh();
        if (gone(c)) RearmJob.schedule(c);
    }
}
