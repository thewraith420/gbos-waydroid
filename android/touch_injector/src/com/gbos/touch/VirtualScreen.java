package com.gbos.touch;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Looper;
import android.os.Process;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Offstage casting: phone apps run on a virtual display of their own instead of on the phone's screen, which stays
 * untouched (and usable by whoever holds the phone). Same technique as scrcpy's --new-display, from the shell uid.
 *
 * MEASURED 2026-11-28 on the Pixel 7 (Android 17), VdProbe: the shell may create a trusted, always-unlocked,
 * app-hosting display (flags 0xfdc9); Settings, Reddit, Facebook, Messenger, Discord, X, Messages and YouTube all ran
 * and drew there with the phone locked. Input to it only lands while the phone is awake (the display joins the phone's
 * power group whatever the flags say), so a dozing phone is woken first (Main.wakeIfDozing, panel kept dark).
 *
 * The display outlives encoder rebuilds (setSurface swaps the encoder in and out); releasing it closes its apps
 * (DESTROY_CONTENT_ON_REMOVAL), never moving them onto the phone's screen.
 */
final class VirtualScreen {
    // DisplayManager.VIRTUAL_DISPLAY_FLAG_* (several are @hide)
    private static final int PUBLIC = 1, OWN_CONTENT_ONLY = 1 << 3, SUPPORTS_TOUCH = 1 << 6,
            ROTATES_WITH_CONTENT = 1 << 7, DESTROY_CONTENT_ON_REMOVAL = 1 << 8, TRUSTED = 1 << 10,
            OWN_DISPLAY_GROUP = 1 << 11, ALWAYS_UNLOCKED = 1 << 12, TOUCH_FEEDBACK_DISABLED = 1 << 13,
            OWN_FOCUS = 1 << 14, DEVICE_DISPLAY_GROUP = 1 << 15;

    /** The phone agent reads this to start apps (and notification taps) on our display. */
    static final String ID_FILE = "/data/local/tmp/gb-vscreen-display";
    static final String SCALE_FILE = "/data/local/tmp/gb-vscreen-scale";

    private static VirtualDisplay vd;
    private static volatile int id = -1;
    private static int curW, curH, curDpi;
    /** Laptop touches arrive in the phone screen's pixels; times this gives virtual screen pixels. */
    static volatile float inputScale = 1f;
    private static Context context;

    private VirtualScreen() {}

    /** The display id while it exists, else -1. */
    static int id() {
        return id;
    }

    /** Create the display (once) or point it at a new encoder surface. */
    static synchronized int attach(Surface surface, int w, int h, int dpi) throws Exception {
        if (vd == null) {
            DisplayManager dm = DisplayManager.class.getDeclaredConstructor(Context.class).newInstance(context());
            // No ROTATES_WITH_CONTENT: the display keeps the cast window's shape. With it, a portrait-locked app
            // (Facebook) rotated a wide 1920x930 display to portrait and the picture came out squeezed sideways,
            // with touches mapped through the rotation (MEASURED 2026-11-28). Without it, such apps are letterboxed.
            int flags = PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT_ON_REMOVAL
                    | TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | TOUCH_FEEDBACK_DISABLED | OWN_FOCUS
                    | DEVICE_DISPLAY_GROUP;
            vd = dm.createVirtualDisplay("gbos-vscreen", w, h, dpi, surface, flags);
            id = vd.getDisplay().getDisplayId();
            curW = w; curH = h; curDpi = dpi;
            writeIdFile(String.valueOf(id));
            System.out.println("VSCREEN display " + id + " created " + w + "x" + h + "@" + dpi + "dpi");
        } else {
            // New encoder surface first, then the new shape: resizing a display that has no surface left it never
            // drawing into the next one (MEASURED 2026-11-28: every stream after the first resize sent no frames).
            vd.setSurface(surface);
            if (w != curW || h != curH || dpi != curDpi) {
                // Same display, new shape: the app stays running and relayouts (phone <-> tablet layout).
                vd.resize(w, h, dpi);
                curW = w; curH = h; curDpi = dpi;
                System.out.println("VSCREEN display " + id + " resized to " + w + "x" + h + "@" + dpi + "dpi");
            }
        }
        // GBOS sends click coordinates in phone pixels for a phone-shaped stream and in stream pixels for a
        // window-shaped one (it tells them apart by aspect; ShellCast.offstageSize keeps the two distinct).
        int[] ph = phoneSize();
        boolean phoneShaped = Math.abs(w / (float) h - ph[0] / (float) ph[1]) < 0.01f;
        inputScale = phoneShaped ? w / (float) ph[0] : 1f;
        // Same scale for the phone agent's plain taps and swipes (it has only integer maths): "numerator denominator".
        try (FileOutputStream o = new FileOutputStream(SCALE_FILE)) {
            o.write(((phoneShaped ? w + " " + ph[0] : "1 1") + "\n").getBytes());
        } catch (Throwable ignored) {}
        return id;
    }

    /** Encoder going away: keep the display (and its apps), just stop drawing into the dead surface. */
    static synchronized void detach() {
        if (vd != null) {
            try { vd.setSurface(null); } catch (Throwable ignored) {}
        }
    }

    /** End of an Offstage session: close the display and the apps on it. */
    static synchronized void release(String why) {
        writeIdFile(null);
        if (vd == null) return;
        try { vd.release(); } catch (Throwable ignored) {}
        System.out.println("VSCREEN display " + id + " released (" + why + ")");
        vd = null;
        id = -1;
    }

    /** The phone's screen in portrait pixels (the coordinate space of a mirrored cast). */
    private static int[] phoneSize() {
        try {
            Class<?> g = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = g.getMethod("getInstance").invoke(null);
            Object di = g.getMethod("getDisplayInfo", int.class).invoke(dmg, 0);
            int lw = di.getClass().getField("logicalWidth").getInt(di);
            int lh = di.getClass().getField("logicalHeight").getInt(di);
            return new int[]{Math.min(lw, lh), Math.max(lw, lh)};
        } catch (Throwable t) {
            return new int[]{1080, 2400};
        }
    }

    private static void writeIdFile(String v) {
        File f = new File(ID_FILE);
        if (v == null) { f.delete(); return; }
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write((v + "\n").getBytes());
        } catch (Throwable t) {
            System.out.println("VSCREEN id file: " + t);
        }
    }

    /**
     * createVirtualDisplay needs a Context that resolves system services (ShellContext wraps null). Build the system
     * context the way scrcpy does: a fresh ActivityThread installed as current, presented as com.android.shell.
     */
    private static Context context() throws Exception {
        if (context != null) return context;
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        else if (Looper.myLooper() == null) Looper.prepare();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Constructor<?> c = at.getDeclaredConstructor();
        c.setAccessible(true);
        Object thread = c.newInstance();
        Field cur = at.getDeclaredField("sCurrentActivityThread");
        cur.setAccessible(true);
        if (cur.get(null) == null) cur.set(null, thread);
        Method gsc = at.getDeclaredMethod("getSystemContext");
        gsc.setAccessible(true);
        final Context sys = (Context) gsc.invoke(thread);
        final AttributionSource src = new AttributionSource.Builder(Process.myUid())
                .setPackageName("com.android.shell").build();
        context = new ContextWrapper(sys) {
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public AttributionSource getAttributionSource() { return src; }
            @Override public Context getApplicationContext() { return this; }
        };
        return context;
    }

    /** Start pkg's launcher activity on our display (moves its task here if it already runs on the phone). */
    static void launch(String pkg) {
        int d = id;
        if (d < 0 || pkg == null || !pkg.matches("[A-Za-z0-9._]{1,256}")) return;
        try {
            java.lang.Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c",
                    "c=$(cmd package resolve-activity --brief -a android.intent.action.MAIN"
                            + " -c android.intent.category.LAUNCHER " + pkg + " | tail -n 1);"
                            + " case \"$c\" in */*) am start --display " + d + " -n \"$c\" >/dev/null 2>&1 ;; esac"});
            p.waitFor();
            System.out.println("VSCREEN launched " + pkg + " on display " + d);
        } catch (Throwable t) {
            System.out.println("VSCREEN launch " + pkg + " failed: " + t);
        }
    }
}
