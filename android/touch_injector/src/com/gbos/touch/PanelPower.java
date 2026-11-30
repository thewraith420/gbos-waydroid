package com.gbos.touch;

import android.os.IBinder;

import java.lang.reflect.Method;

/**
 * Switch the phone's physical panel off while the display stays logically on, so apps keep running and the
 * ShellCast mirror keeps capturing the real picture: privacy while the phone is used from the laptop.
 *
 * Same technique as scrcpy's --turn-screen-off, done from the shell uid through hidden APIs:
 *  - SurfaceControl.setDisplayPowerMode(token, mode) changes the panel's power, not the display state the
 *    framework sees (it still thinks the screen is on, so nothing goes to sleep).
 *  - The physical display token: up to Android 13 from SurfaceControl itself; from Android 14 those methods moved
 *    to com.android.server.display.DisplayControl in services.jar, which a shell process has to load with its own
 *    class loader plus libandroid_servers.
 * Pressing the power button or anything else that wakes the screen turns the panel back on; ShellCast re-applies.
 */
final class PanelPower {
    static final int POWER_MODE_OFF = 0;
    static final int POWER_MODE_DOZE = 1;
    static final int POWER_MODE_NORMAL = 2;

    /**
     * Present while we hold the panel off. MEASURED 2026-11-28: the helper was killed (-9, by a restart) mid-cast with
     * the panel off; Android still believed the screen was in its always-on state, never re-applied power, and the
     * phone sat on a black panel (no AOD) until something woke it. The next helper start repairs it (recoverAfterKill).
     */
    private static final String MARKER = "/data/local/tmp/gb-panel-dark";

    private static Class<?> displayControl;     // Android 14+
    private static boolean displayControlTried;

    private PanelPower() {}

    private static synchronized Class<?> displayControl() {
        if (displayControlTried) return displayControl;
        displayControlTried = true;
        try {
            Class<?> f = Class.forName("com.android.internal.os.ClassLoaderFactory");
            Method create = f.getDeclaredMethod("createClassLoader", String.class, String.class, String.class,
                    ClassLoader.class, int.class, boolean.class, String.class);
            ClassLoader cl = (ClassLoader) create.invoke(null, "/system/framework/services.jar", null, null,
                    ClassLoader.getSystemClassLoader(), 0, true, null);
            Class<?> dc = cl.loadClass("com.android.server.display.DisplayControl");
            Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
            load.setAccessible(true);
            load.invoke(Runtime.getRuntime(), dc, "android_servers");
            displayControl = dc;
        } catch (Throwable t) {
            System.out.println("PANEL DisplayControl unavailable: " + t);
        }
        return displayControl;
    }

    private static long[] physicalIds() throws Exception {
        Class<?> dc = displayControl();
        if (dc != null) return (long[]) dc.getMethod("getPhysicalDisplayIds").invoke(null);
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        return (long[]) sc.getMethod("getPhysicalDisplayIds").invoke(null);
    }

    private static IBinder token(long id) throws Exception {
        Class<?> dc = displayControl();
        if (dc != null) return (IBinder) dc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, id);
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        return (IBinder) sc.getMethod("getPhysicalDisplayToken", long.class).invoke(null, id);
    }

    /** Set every physical panel's power mode. True if at least one panel took it. */
    static boolean set(int mode) {
        boolean any = false;
        try {
            Method setMode = Class.forName("android.view.SurfaceControl")
                    .getMethod("setDisplayPowerMode", IBinder.class, int.class);
            for (long id : physicalIds()) {
                IBinder t = token(id);
                if (t == null) continue;
                setMode.invoke(null, t, mode);
                any = true;
            }
        } catch (Throwable t) {
            System.out.println("PANEL set " + mode + " failed: " + t);
        }
        if (any) {
            java.io.File m = new java.io.File(MARKER);
            if (mode == POWER_MODE_OFF) {
                try { m.createNewFile(); } catch (Throwable ignored) {}
            } else {
                m.delete();
            }
        }
        return any;
    }

    /** Whether the phone is awake (screen on as far as the framework knows). True if it cannot tell. */
    private static Object powerManager;
    private static Method isInteractiveM;

    /** Cached: called on every touch-down and key press while a cast window is open, and twice a second besides. */
    static boolean isInteractive() {
        try {
            if (isInteractiveM == null) {
                Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                        .invoke(null, "power");
                powerManager = Class.forName("android.os.IPowerManager$Stub").getMethod("asInterface", IBinder.class)
                        .invoke(null, b);
                isInteractiveM = powerManager.getClass().getMethod("isInteractive");
            }
            return (Boolean) isInteractiveM.invoke(powerManager);
        } catch (Throwable t) {
            isInteractiveM = null;   // service restarted? look it up again next time
            return true;
        }
    }

    /** At helper start: if a previous helper died holding the panel off, put it back the way Android expects. */
    static void recoverAfterKill() {
        java.io.File m = new java.io.File(MARKER);
        if (!m.exists()) return;
        m.delete();
        String wake = "";
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "dumpsys power | grep -m1 mWakefulness="});
            try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                String l = r.readLine();
                if (l != null) wake = l.trim();
            }
            p.waitFor();
        } catch (Throwable ignored) {}
        if (wake.contains("Awake")) set(POWER_MODE_NORMAL);
        else if (wake.contains("Dozing")) set(POWER_MODE_DOZE);   // always-on display
        // Asleep: the panel is meant to be off; Android powers it on at the next wake.
        new java.io.File(MARKER).delete();
        System.out.println("PANEL recovered after a helper restart (" + wake + ")");
    }

    /** Standalone check: panel off for N seconds (default 4), then on. */
    public static void main(String[] a) throws Exception {
        int secs = a.length > 0 ? Integer.parseInt(a[0]) : 4;
        System.out.println("PANEL off -> " + set(POWER_MODE_OFF));
        Thread.sleep(secs * 1000L);
        System.out.println("PANEL on -> " + set(POWER_MODE_NORMAL));
    }
}
