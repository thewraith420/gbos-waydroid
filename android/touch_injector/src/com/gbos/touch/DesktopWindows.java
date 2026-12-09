package com.gbos.touch;

import android.app.TaskInfo;
import android.graphics.Rect;
import android.window.WindowContainerTransaction;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Apps on the Offstage Desktop as windows. With the phone's "freeform windows" setting on (Phone setup), an app on the
 * Desktop display can be a movable, resizable window with Android's caption bar (back, minimize, maximize, close). That
 * caption is the basic one: on a Pixel 7 the full desktop windowing is not available (MEASURED 2026-12-09: the
 * desktop-mode overrides change nothing on this model), and its maximize turns the window fullscreen, where it has no
 * caption and no way back. While a Desktop display is up, this watches its tasks and:
 *
 *  - makes the display default to windows, so whatever opens there (the Desktop's icons, the taskbar, a notification)
 *    opens as a window; one that still opens fullscreen, or partly off the desktop, is made a cascaded window;
 *  - turns maximize into a toggle: a window that went fullscreen comes back as a window filling the desktop above the
 *    taskbar (caption kept); maximize on that restores the size it had before;
 *  - keeps GBOS Cast's own Desktop screens (home, notification shade) fullscreen. The home runs as the display's home
 *    (DesktopSupport.launchDesktopHome), which keeps it behind the windows.
 *
 * Changes go through the window manager's transition system (startNewTransition): a plain applyTransaction moved the
 * task but left SystemUI's caption and crop behind (MEASURED: window clipped to its old size, no caption).
 */
final class DesktopWindows {
    private DesktopWindows() {}

    private static final int FULLSCREEN = 1, FREEFORM = 5, TYPE_STANDARD = 1, TRANSIT_CHANGE = 6;
    private static final Set<Integer> WATCHING = new HashSet<>();

    /** Start watching display d (no-op if already watching). Ends by itself once d is no longer a Desktop display. */
    static void watch(final int d) {
        synchronized (WATCHING) {
            if (d < 0 || !WATCHING.add(d)) return;
        }
        Thread t = new Thread(() -> {
            try {
                run(d);
            } catch (Throwable e) {
                System.out.println("DESKWIN [" + d + "] stopped: " + e);
            } finally {
                synchronized (WATCHING) { WATCHING.remove(d); }
            }
        }, "gb-desktop-windows-" + d);
        t.setDaemon(true);
        t.start();
    }

    private static void run(int d) throws Exception {
        // The display is created before its Offstage session records it: wait for that, then watch while it lasts.
        for (int i = 0; i < 50 && !OffstageStream.isDesktopDisplay(d); i++) ShellCast.sleepMs(100);
        Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "activity_task");
        Object atm = Class.forName("android.app.IActivityTaskManager$Stub")
                .getMethod("asInterface", android.os.IBinder.class).invoke(null, b);
        Method list = atm.getClass().getMethod("getAllRootTaskInfosOnDisplay", int.class);
        Object woc = atm.getClass().getMethod("getWindowOrganizerController").invoke(atm);
        Method start = woc.getClass().getMethod("startNewTransition", int.class, WindowContainerTransaction.class);
        try {
            Object wb = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "window");
            Object wm = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, wb);
            wm.getClass().getMethod("setWindowingMode", int.class, int.class).invoke(wm, d, FREEFORM);
        } catch (Throwable e) {
            System.out.println("DESKWIN [" + d + "] display stays fullscreen by default: " + e);
        }
        System.out.println("DESKWIN [" + d + "] watching the Desktop's windows");

        Map<Integer, Rect> lastWindow = new HashMap<>();     // last bounds seen as a window
        Map<Integer, Rect> restoreTo = new HashMap<>();      // size before we maximized it
        Map<Integer, Integer> fixes = new HashMap<>();       // conversions per task (an app that keeps refusing)
        Map<Integer, Long> fixesSince = new HashMap<>();
        int cascade = 0;

        while (OffstageStream.isDesktopDisplay(d)) {
            ShellCast.sleepMs(350);
            List<?> tasks;
            try {
                tasks = (List<?>) list.invoke(atm, d);
            } catch (Throwable e) {
                continue;
            }
            int[] size = displaySize(d);
            if (size == null) continue;
            float dp = size[2] / 160f;
            Rect work = new Rect(0, Math.round(28 * dp), size[0], size[1] - Math.round(60 * dp));
            Set<Integer> now = new HashSet<>();
            for (Object o : tasks) {
                TaskInfo t = (TaskInfo) o;
                if (t.configuration.windowConfiguration.getActivityType() != TYPE_STANDARD) continue;
                String pkg = t.baseActivity != null ? t.baseActivity.getPackageName()
                        : (t.topActivity != null ? t.topActivity.getPackageName() : "");
                int id = t.taskId;
                now.add(id);
                int mode = t.configuration.windowConfiguration.getWindowingMode();
                Rect bounds = t.configuration.windowConfiguration.getBounds();
                long nowMs = System.currentTimeMillis();
                if (nowMs - fixesSince.getOrDefault(id, 0L) > 10_000) { fixes.put(id, 0); fixesSince.put(id, nowMs); }
                if ("com.gbos.cast".equals(pkg)) {                  // the Desktop's own screens: fullscreen
                    if (mode != FULLSCREEN && fixes.getOrDefault(id, 0) < 3) {
                        WindowContainerTransaction wct = new WindowContainerTransaction();
                        wct.setWindowingMode(t.token, FULLSCREEN);
                        wct.setBounds(t.token, new Rect());
                        try {
                            start.invoke(woc, TRANSIT_CHANGE, wct);
                            fixes.put(id, fixes.getOrDefault(id, 0) + 1);
                        } catch (Throwable ignored) {
                        }
                    }
                    continue;
                }
                if (mode == FREEFORM) {
                    if (!lastWindow.containsKey(id) && !work.contains(bounds) && fixes.getOrDefault(id, 0) < 3) {
                        // a new window partly off the desktop (the window manager's default size): cascade it
                        Rect target = cascaded(work, dp, cascade++);
                        WindowContainerTransaction wct = new WindowContainerTransaction();
                        wct.setBounds(t.token, target);
                        try {
                            start.invoke(woc, TRANSIT_CHANGE, wct);
                            fixes.put(id, fixes.getOrDefault(id, 0) + 1);
                            bounds = target;
                            System.out.println("DESKWIN [" + d + "] " + pkg + " opened off the desktop: placed "
                                    + target.toShortString());
                        } catch (Throwable ignored) {
                        }
                    }
                    lastWindow.put(id, new Rect(bounds));
                    continue;
                }
                if (mode != FULLSCREEN) continue;
                if (fixes.getOrDefault(id, 0) >= 3) continue;        // it will not stay a window: leave it fullscreen
                Rect target;
                String what;
                Rect was = lastWindow.get(id);
                if (was == null) {
                    target = cascaded(work, dp, cascade++);
                    what = "opened fullscreen: made a window";
                } else if (nearly(was, work)) {
                    Rect r = restoreTo.remove(id);
                    target = r != null ? r : cascaded(work, dp, cascade++);
                    what = "restored";
                } else {
                    restoreTo.put(id, new Rect(was));
                    target = new Rect(work);
                    what = "maximized";
                }
                WindowContainerTransaction wct = new WindowContainerTransaction();
                wct.setWindowingMode(t.token, FREEFORM);
                wct.setBounds(t.token, target);
                try {
                    start.invoke(woc, TRANSIT_CHANGE, wct);
                    fixes.put(id, fixes.getOrDefault(id, 0) + 1);
                    lastWindow.put(id, new Rect(target));
                    System.out.println("DESKWIN [" + d + "] " + pkg + " " + what + " " + target.toShortString());
                } catch (Throwable e) {
                    System.out.println("DESKWIN [" + d + "] " + pkg + " could not be made a window: " + e);
                }
            }
            lastWindow.keySet().retainAll(now);
            restoreTo.keySet().retainAll(now);
            fixes.keySet().retainAll(now);
            fixesSince.keySet().retainAll(now);
        }
        System.out.println("DESKWIN [" + d + "] Desktop closed: stopped watching");
    }

    /** A window for a phone app on the desktop: phone-like width, most of the height, each one a step down-right. */
    static Rect cascaded(Rect work, float dp, int n) {
        int w = Math.min(Math.round(430 * dp), Math.round(work.width() * 0.6f));
        int h = Math.round(work.height() * 0.88f);
        int step = Math.round(40 * dp);
        int span = Math.max(1, (work.width() - w - Math.round(120 * dp)) / step);
        int k = n % Math.min(span, 8);
        int x = work.left + Math.round(120 * dp) + k * step;
        int y = work.top + Math.round(16 * dp) + Math.max(0, Math.min(k * step, work.height() - h - Math.round(16 * dp)));
        return new Rect(x, y, x + w, Math.min(y + h, work.bottom));
    }

    private static boolean nearly(Rect a, Rect b) {
        return Math.abs(a.left - b.left) < 8 && Math.abs(a.top - b.top) < 8
                && Math.abs(a.right - b.right) < 8 && Math.abs(a.bottom - b.bottom) < 8;
    }

    /** {width, height, dpi} of display d, or null. */
    private static int[] displaySize(int d) {
        try {
            Class<?> g = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = g.getMethod("getInstance").invoke(null);
            Object di = g.getMethod("getDisplayInfo", int.class).invoke(dmg, d);
            if (di == null) return null;
            return new int[]{di.getClass().getField("logicalWidth").getInt(di),
                    di.getClass().getField("logicalHeight").getInt(di),
                    di.getClass().getField("logicalDensityDpi").getInt(di)};
        } catch (Throwable t) {
            return null;
        }
    }
}
