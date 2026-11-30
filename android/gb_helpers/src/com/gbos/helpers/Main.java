package com.gbos.helpers;

import android.app.ActivityThread;
import android.content.Context;
import android.os.Looper;
import android.util.Log;

/**
 * gb-helpers: GBOS's small always-on Java helpers in ONE process (init service gb-helpers).
 *
 * Each helper used to be its own app_process, i.e. its own ART VM: ~30-45 MB each in real memory (PSS + swap, measured
 * 2026-11-29). Sharing one VM saves ~70 MB for these three:
 *   --platform                        waydroidplatform service + user monitor (com.gbos.waydroidplatform.Main.start)
 *   --continuity HOST PORT USER       Continue On transport bridge          (com.gbos.continuity.Main.main)
 *   --hold IFACE CONF                 keeps Android's network on the LAN NIC (com.gbos.ethcfg.Main.holdManaged)
 * The Bluetooth and Wi-Fi HALs (bthal, fakewifi) stay separate on purpose: Android expects HALs in processes of their own,
 * and a HAL dying takes its whole stack down with it.
 *
 * Isolation inside the process: this launcher owns the once-per-process setup (main looper, ActivityThread.systemMain())
 * and gives each helper its own thread, restarted with back-off (5 s .. 2 min) if it throws or returns. The default
 * uncaught-exception handler is replaced so a stray exception on a helper's own background thread is logged instead of
 * killing the other helpers; only the main thread dying ends the process (init then restarts the service).
 */
public final class Main {
    private static final String TAG = "gb-helpers";

    private Main() {}

    interface Body {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        final Thread mainThread = Thread.currentThread();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            Log.e(TAG, "uncaught exception on thread " + t.getName(), e);
            System.err.println("[gb-helpers] uncaught on " + t.getName() + ": " + e);
            if (t == mainThread) System.exit(1);
        });
        final Context ctx = ActivityThread.systemMain().getSystemContext();
        if (ctx == null) throw new IllegalStateException("no system context");

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--platform":
                    supervise("platform", true, () -> com.gbos.waydroidplatform.Main.start(ctx));
                    break;
                case "--continuity": {
                    final String[] a = {args[i + 1], args[i + 2], args[i + 3]};
                    i += 3;
                    supervise("continuity", false, () -> com.gbos.continuity.Main.main(a));
                    break;
                }
                case "--hold": {
                    final String iface = args[i + 1], conf = args[i + 2];
                    i += 2;
                    supervise("hold-" + iface, false, () -> com.gbos.ethcfg.Main.holdManaged(ctx, iface, conf));
                    break;
                }
                default:
                    Log.w(TAG, "unknown argument " + args[i]);
            }
        }
        Log.i(TAG, "started");
        System.out.println("[gb-helpers] started");
        Looper.loop();
    }

    /**
     * Run body on its own thread. once=true: body starts things and returns (success = done, failure = retry); once=false:
     * body is a loop that should never return, so returning or throwing both mean restart.
     */
    private static void supervise(final String name, final boolean once, final Body body) {
        Thread t = new Thread(() -> {
            long backoff = 5000;
            while (true) {
                try {
                    System.out.println("[gb-helpers] " + name + ": starting");
                    body.run();
                    if (once) {
                        System.out.println("[gb-helpers] " + name + ": up");
                        return;
                    }
                    System.out.println("[gb-helpers] " + name + ": returned; restarting in " + backoff / 1000 + " s");
                } catch (Throwable e) {
                    Log.e(TAG, name + " failed", e);
                    System.err.println("[gb-helpers] " + name + " failed: " + e + "; restarting in " + backoff / 1000 + " s");
                }
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ignored) {
                }
                backoff = Math.min(backoff * 2, 120_000);
            }
        }, "gb-helper-" + name);
        t.setDaemon(true);
        t.start();
    }
}
