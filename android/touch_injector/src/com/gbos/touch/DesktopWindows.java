package com.gbos.touch;

import android.app.ActivityTaskManager;
import android.app.TaskInfo;
import android.graphics.Rect;
import android.view.KeyEvent;
import android.window.WindowContainerTransaction;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Apps on the Offstage Desktop as windows, plus desktop taskbar / nav actions (Back, Show Desktop toggle,
 * Open Windows switcher) and foreign secondary-launcher suppression.
 */
final class DesktopWindows {
    private DesktopWindows() {}

    private static final int FULLSCREEN = 1, FREEFORM = 5, TYPE_STANDARD = 1, TYPE_HOME = 2,
            TRANSIT_TO_FRONT = 3, TRANSIT_TO_BACK = 4, TRANSIT_CHANGE = 6, IME_HIDE = 2;
    private static final Set<Integer> WATCHING = new HashSet<>();
    private static final ConcurrentHashMap<Integer, DeskState> STATES = new ConcurrentHashMap<>();

    private static final class DeskState {
        final Object atm;
        final Method list;
        final Object woc;
        final Method start;
        final Map<Integer, Rect> lastWindow = new HashMap<>();
        final Map<Integer, Rect> restoreTo = new HashMap<>();
        final Map<Integer, Integer> fixes = new HashMap<>();
        final Map<Integer, Long> fixesSince = new HashMap<>();
        final List<Integer> showDesktopRestores = new ArrayList<>();
        int cascade;

        DeskState(Object atm, Method list, Object woc, Method start) {
            this.atm = atm;
            this.list = list;
            this.woc = woc;
            this.start = start;
        }
    }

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
                STATES.remove(d);
                synchronized (WATCHING) { WATCHING.remove(d); }
            }
        }, "gb-desktop-windows-" + d);
        t.setDaemon(true);
        t.start();
    }

    private static DeskState createState() throws Exception {
        Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "activity_task");
        Object atm = Class.forName("android.app.IActivityTaskManager$Stub")
                .getMethod("asInterface", android.os.IBinder.class).invoke(null, b);
        Method list = atm.getClass().getMethod("getAllRootTaskInfosOnDisplay", int.class);
        Object woc = atm.getClass().getMethod("getWindowOrganizerController").invoke(atm);
        Method start = woc.getClass().getMethod("startNewTransition", int.class, WindowContainerTransaction.class);
        return new DeskState(atm, list, woc, start);
    }

    private static DeskState stateFor(int d) {
        DeskState st = STATES.get(d);
        if (st != null) return st;
        try {
            st = createState();
            DeskState prev = STATES.putIfAbsent(d, st);
            return prev != null ? prev : st;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void run(int d) throws Exception {
        // The display is created before its Offstage session records it: wait for that, then watch while it lasts.
        for (int i = 0; i < 50 && !OffstageStream.isDesktopDisplay(d); i++) ShellCast.sleepMs(100);
        DeskState st = createState();
        STATES.put(d, st);
        try {
            Object wb = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "window");
            Object wm = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, wb);
            wm.getClass().getMethod("setWindowingMode", int.class, int.class).invoke(wm, d, FREEFORM);
        } catch (Throwable e) {
            System.out.println("DESKWIN [" + d + "] display stays fullscreen by default: " + e);
        }
        // The Desktop is typed on with the PC's keyboard, so the phone's on-screen keyboard stays off there
        // (DISPLAY_IME_POLICY_HIDE). The phone's own screen keeps its keyboard.
        try {
            Object wb = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "window");
            Object wm = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, wb);
            wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(wm, d, IME_HIDE);
        } catch (Throwable e) {
            System.out.println("DESKWIN [" + d + "] on-screen keyboard stays on: " + e);
        }
        System.out.println("DESKWIN [" + d + "] watching the Desktop's windows");

        while (OffstageStream.isDesktopDisplay(d)) {
            ShellCast.sleepMs(220);
            List<?> tasks;
            try {
                tasks = (List<?>) st.list.invoke(st.atm, d);
            } catch (Throwable e) {
                continue;
            }
            int[] size = displaySize(d);
            if (size == null) continue;
            Rect work = workArea(d, size);
            float dp = size[2] / 160f;

            boolean checkedTopHome = false;
            boolean stockHome = new File(DesktopSupport.STOCK_HOME_FLAG).exists();
            Set<Integer> now = new HashSet<>();

            synchronized (st) {
                for (Object o : tasks) {
                    TaskInfo t = (TaskInfo) o;
                    int atype = t.configuration.windowConfiguration.getActivityType();
                    String pkg = taskPackage(t);
                    boolean vis = isTaskVisible(t);

                    if (atype == TYPE_HOME && vis && !checkedTopHome) {
                        checkedTopHome = true;
                        if (!stockHome && !"com.gbos.cast".equals(pkg)) {
                            DesktopSupport.maybeEnsureDesktopHome(d);
                        }
                    }

                    if (atype != TYPE_STANDARD) continue;
                    if (pkg.isEmpty() || (t.numActivities <= 0 && !t.isRunning)) continue;
                    if ("com.google.android.apps.nexuslauncher".equals(pkg)
                            || "com.android.launcher3".equals(pkg)) {
                        if (vis && !stockHome) {
                            try { st.atm.getClass().getMethod("removeTask", int.class).invoke(st.atm, t.taskId); }
                            catch (Throwable ignored) {}
                            DesktopSupport.maybeEnsureDesktopHome(d);
                        }
                        continue;
                    }

                    int id = t.taskId;
                    now.add(id);
                    int mode = t.configuration.windowConfiguration.getWindowingMode();
                    Rect bounds = t.configuration.windowConfiguration.getBounds();
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - st.fixesSince.getOrDefault(id, 0L) > 10_000) {
                        st.fixes.put(id, 0);
                        st.fixesSince.put(id, nowMs);
                    }

                    if ("com.gbos.cast".equals(pkg)) {                  // the Desktop's own overlays/home: fullscreen
                        if (mode != FULLSCREEN && st.fixes.getOrDefault(id, 0) < 3) {
                            WindowContainerTransaction wct = new WindowContainerTransaction();
                            wct.setWindowingMode(t.token, FULLSCREEN);
                            wct.setBounds(t.token, new Rect());
                            try {
                                st.start.invoke(st.woc, TRANSIT_CHANGE, wct);
                                st.fixes.put(id, st.fixes.getOrDefault(id, 0) + 1);
                            } catch (Throwable ignored) {}
                        }
                        continue;
                    }

                    if (mode == FREEFORM) {
                        if (!st.lastWindow.containsKey(id) && !work.contains(bounds) && st.fixes.getOrDefault(id, 0) < 3) {
                            // a new window partly off the desktop (the window manager's default size): cascade it
                            Rect target = cascaded(work, dp, st.cascade++);
                            WindowContainerTransaction wct = new WindowContainerTransaction();
                            wct.setBounds(t.token, target);
                            try {
                                st.start.invoke(st.woc, TRANSIT_CHANGE, wct);
                                st.fixes.put(id, st.fixes.getOrDefault(id, 0) + 1);
                                bounds = target;
                                System.out.println("DESKWIN [" + d + "] " + pkg + " opened off the desktop: placed "
                                        + target.toShortString());
                            } catch (Throwable ignored) {}
                        }
                        st.lastWindow.put(id, new Rect(bounds));
                        continue;
                    }
                    if (mode != FULLSCREEN) continue;
                    if (st.fixes.getOrDefault(id, 0) >= 3) continue;        // it will not stay a window: leave it fullscreen
                    Rect target;
                    String what;
                    Rect was = st.lastWindow.get(id);
                    if (was == null) {
                        target = cascaded(work, dp, st.cascade++);
                        what = "opened fullscreen: made a window";
                    } else if (nearly(was, work)) {
                        Rect r = st.restoreTo.remove(id);
                        target = r != null ? r : cascaded(work, dp, st.cascade++);
                        what = "restored";
                    } else {
                        st.restoreTo.put(id, new Rect(was));
                        target = new Rect(work);
                        what = "maximized";
                    }
                    WindowContainerTransaction wct = new WindowContainerTransaction();
                    wct.setWindowingMode(t.token, FREEFORM);
                    wct.setBounds(t.token, target);
                    try {
                        st.start.invoke(st.woc, TRANSIT_CHANGE, wct);
                        st.fixes.put(id, st.fixes.getOrDefault(id, 0) + 1);
                        st.lastWindow.put(id, new Rect(target));
                        System.out.println("DESKWIN [" + d + "] " + pkg + " " + what + " " + target.toShortString());
                    } catch (Throwable e) {
                        System.out.println("DESKWIN [" + d + "] " + pkg + " could not be made a window: " + e);
                    }
                }
                st.lastWindow.keySet().retainAll(now);
                st.restoreTo.keySet().retainAll(now);
                st.fixes.keySet().retainAll(now);
                st.fixesSince.keySet().retainAll(now);
            }
        }
        System.out.println("DESKWIN [" + d + "] Desktop closed: stopped watching");
    }

    /**
     * Where windows go. With the system bars: below the status bar and the Desktop's top panel (70dp) and above the
     * taskbar (58dp). Without them: below the top panel only (10dp margin + 40dp + 4dp), down to the bottom edge.
     */
    private static Rect workArea(int d, int[] size) {
        float dp = size[2] / 160f;
        boolean bars = VirtualScreen.hasSystemBars(d);
        int top = Math.min(size[1] - 120, Math.round((bars ? 70 : 54) * dp));
        int bot = Math.max(top + 100, size[1] - Math.round((bars ? 58 : 0) * dp));
        return new Rect(0, top, size[0], bot);
    }

    private static String taskPackage(TaskInfo t) {
        if (t.topActivity != null) return t.topActivity.getPackageName();
        if (t.baseActivity != null) return t.baseActivity.getPackageName();
        if (t.baseIntent != null) {
            if (t.baseIntent.getComponent() != null) return t.baseIntent.getComponent().getPackageName();
            if (t.baseIntent.getPackage() != null) return t.baseIntent.getPackage();
        }
        return "";
    }

    private static boolean isTaskVisible(TaskInfo t) {
        if (t.isVisible) return true;
        return (t instanceof ActivityTaskManager.RootTaskInfo) && ((ActivityTaskManager.RootTaskInfo) t).visible;
    }

    private static boolean isSystemOrDesktopPkg(String pkg) {
        return pkg.isEmpty()
                || "com.gbos.cast".equals(pkg)
                || "com.google.android.apps.nexuslauncher".equals(pkg)
                || "com.android.launcher3".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || "android".equals(pkg);
    }

    /** JSON array of running/minimized app tasks on display d, ordered front-to-back. */
    static String tasksJson(int d) {
        DeskState st = stateFor(d);
        if (st == null) return "[]";
        try {
            List<?> tasks = (List<?>) st.list.invoke(st.atm, d);
            JSONArray arr = new JSONArray();
            boolean firstVisibleSeen = false;
            for (Object o : tasks) {
                TaskInfo t = (TaskInfo) o;
                if (t.configuration.windowConfiguration.getActivityType() != TYPE_STANDARD) continue;
                String pkg = taskPackage(t);
                if (isSystemOrDesktopPkg(pkg)) continue;
                if (t.numActivities <= 0 && !t.isRunning) continue;
                boolean vis = isTaskVisible(t);
                boolean top = vis && !firstVisibleSeen;
                if (top) firstVisibleSeen = true;
                JSONObject obj = new JSONObject();
                obj.put("id", t.taskId);
                obj.put("pkg", pkg);
                obj.put("visible", vis);
                obj.put("top", top);
                arr.put(obj);
            }
            return arr.toString();
        } catch (Throwable e) {
            return "[]";
        }
    }

    /** Bring a task to the front and focus it on display d (restoring freeform bounds if needed). */
    static boolean focusTask(int d, int taskId) {
        DeskState st = stateFor(d);
        if (st == null) return false;
        try {
            List<?> tasks = (List<?>) st.list.invoke(st.atm, d);
            int[] size = displaySize(d);
            Rect work = size != null ? workArea(d, size) : null;
            float dp = size != null ? size[2] / 160f : 2f;
            synchronized (st) {
                for (Object o : tasks) {
                    TaskInfo t = (TaskInfo) o;
                    if (t.taskId != taskId) continue;
                    String pkg = taskPackage(t);
                    st.showDesktopRestores.remove(Integer.valueOf(taskId));
                    WindowContainerTransaction wct = new WindowContainerTransaction();
                    if (!"com.gbos.cast".equals(pkg) && work != null) {
                        int mode = t.configuration.windowConfiguration.getWindowingMode();
                        if (mode != FREEFORM) {
                            Rect saved = st.lastWindow.get(taskId);
                            Rect target = saved != null ? saved : cascaded(work, dp, st.cascade++);
                            wct.setWindowingMode(t.token, FREEFORM);
                            wct.setBounds(t.token, target);
                            st.lastWindow.put(taskId, new Rect(target));
                        }
                    }
                    wct.reorder(t.token, true, true);
                    st.start.invoke(st.woc, TRANSIT_TO_FRONT, wct);
                    try { st.atm.getClass().getMethod("setFocusedRootTask", int.class).invoke(st.atm, taskId); }
                    catch (Throwable ignored) {}
                    return true;
                }
            }
        } catch (Throwable e) {
            System.out.println("DESKWIN [" + d + "] focusTask " + taskId + " failed: " + e);
        }
        return false;
    }

    /** Minimize (send to back) a single task on display d without killing its process or state. */
    static boolean minimizeTask(int d, int taskId) {
        DeskState st = stateFor(d);
        if (st == null) return false;
        try {
            List<?> tasks = (List<?>) st.list.invoke(st.atm, d);
            synchronized (st) {
                TaskInfo target = null;
                TaskInfo homeTask = null;
                for (Object o : tasks) {
                    TaskInfo t = (TaskInfo) o;
                    if (t.taskId == taskId) target = t;
                    if (t.configuration.windowConfiguration.getActivityType() == TYPE_HOME
                            && "com.gbos.cast".equals(taskPackage(t))) {
                        homeTask = t;
                    }
                }
                if (target == null) return false;
                if (target.configuration.windowConfiguration.getWindowingMode() == FREEFORM) {
                    st.lastWindow.put(taskId, new Rect(target.configuration.windowConfiguration.getBounds()));
                }
                WindowContainerTransaction wct = new WindowContainerTransaction();
                wct.reorder(target.token, false, true);
                if (homeTask != null) {
                    // Only bring home above minimized tasks if no other visible app task sits ahead of home.
                    boolean otherVisibleApp = false;
                    for (Object o : tasks) {
                        TaskInfo t = (TaskInfo) o;
                        if (t.taskId == taskId) continue;
                        if (t.configuration.windowConfiguration.getActivityType() != TYPE_STANDARD) continue;
                        String pkg = taskPackage(t);
                        if (isSystemOrDesktopPkg(pkg)) continue;
                        if (isTaskVisible(t) && (t.numActivities > 0 || t.isRunning)) {
                            otherVisibleApp = true;
                            break;
                        }
                    }
                    if (!otherVisibleApp) wct.reorder(homeTask.token, true, true);
                }
                st.start.invoke(st.woc, TRANSIT_TO_BACK, wct);
                return true;
            }
        } catch (Throwable e) {
            System.out.println("DESKWIN [" + d + "] minimizeTask " + taskId + " failed: " + e);
            return false;
        }
    }

    /** Toggle a taskbar chip: minimize if currently frontmost visible app, else focus/restore it. */
    static boolean toggleTask(int d, int taskId) {
        DeskState st = stateFor(d);
        if (st == null) return false;
        try {
            List<?> tasks = (List<?>) st.list.invoke(st.atm, d);
            int topAppId = -1;
            for (Object o : tasks) {
                TaskInfo t = (TaskInfo) o;
                if (t.configuration.windowConfiguration.getActivityType() != TYPE_STANDARD) continue;
                String pkg = taskPackage(t);
                if (isSystemOrDesktopPkg(pkg)) continue;
                if (isTaskVisible(t) && (t.numActivities > 0 || t.isRunning)) {
                    topAppId = t.taskId;
                    break;
                }
            }
            if (topAppId == taskId) return minimizeTask(d, taskId);
            return focusTask(d, taskId);
        } catch (Throwable e) {
            return focusTask(d, taskId);
        }
    }

    static boolean closeTask(int d, int taskId) {
        DeskState st = stateFor(d);
        if (st == null) return false;
        try {
            synchronized (st) {
                st.showDesktopRestores.remove(Integer.valueOf(taskId));
                st.lastWindow.remove(taskId);
                st.restoreTo.remove(taskId);
            }
            return Boolean.TRUE.equals(st.atm.getClass().getMethod("removeTask", int.class).invoke(st.atm, taskId));
        } catch (Throwable e) {
            System.out.println("DESKWIN [" + d + "] closeTask " + taskId + " failed: " + e);
            return false;
        }
    }

    static boolean closeAllTasks(int d) {
        DeskState st = stateFor(d);
        if (st == null) return false;
        try {
            List<?> tasks = (List<?>) st.list.invoke(st.atm, d);
            Method rem = st.atm.getClass().getMethod("removeTask", int.class);
            for (Object o : tasks) {
                TaskInfo t = (TaskInfo) o;
                if (t.configuration.windowConfiguration.getActivityType() != TYPE_STANDARD) continue;
                String pkg = taskPackage(t);
                if (isSystemOrDesktopPkg(pkg)) continue;
                try { rem.invoke(st.atm, t.taskId); } catch (Throwable ignored) {}
            }
            synchronized (st) {
                st.showDesktopRestores.clear();
            }
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** Back on Desktop: target topmost visible overlay or app task (falling back to DesktopHomeActivity). */
    static void backOnDesktop(int d) {
        DeskState st = stateFor(d);
        if (st == null) {
            Main.injectRawKeyToDisplay(d, KeyEvent.KEYCODE_BACK);
            return;
        }
        try {
            List<?> tasks = (List<?>) st.list.invoke(st.atm, d);
            TaskInfo topOverlay = null;
            TaskInfo topApp = null;
            TaskInfo homeTask = null;
            for (Object o : tasks) {
                TaskInfo t = (TaskInfo) o;
                int atype = t.configuration.windowConfiguration.getActivityType();
                String pkg = taskPackage(t);
                if (atype == TYPE_HOME && "com.gbos.cast".equals(pkg)) {
                    if (homeTask == null) homeTask = t;
                    continue;
                }
                if (atype != TYPE_STANDARD) continue;
                if (!isTaskVisible(t) || (t.numActivities <= 0 && !t.isRunning)) continue;
                if ("com.gbos.cast".equals(pkg)) {
                    if (topOverlay == null) topOverlay = t;
                } else if (!isSystemOrDesktopPkg(pkg)) {
                    if (topApp == null) topApp = t;
                }
            }
            TaskInfo target = topOverlay != null ? topOverlay : (topApp != null ? topApp : homeTask);
            if (target != null && !target.isFocused) {
                try {
                    st.atm.getClass().getMethod("setFocusedRootTask", int.class).invoke(st.atm, target.taskId);
                    ShellCast.sleepMs(15);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        Main.injectRawKeyToDisplay(d, KeyEvent.KEYCODE_BACK);
    }

    static void backOnDesktopAsync(final int d) {
        if (d < 0) return;
        Thread t = new Thread(() -> backOnDesktop(d), "gb-desk-back");
        t.setDaemon(true);
        t.start();
    }

    /** Home / Show Desktop toggle on Desktop display d. Never launches Pixel/Nova Launcher. */
    static void homeOnDesktop(int d) {
        DeskState st = stateFor(d);
        if (st == null) {
            DesktopSupport.launchDesktopHome(d);
            return;
        }
        try {
            List<?> tasks = (List<?>) st.list.invoke(st.atm, d);
            Method rem = st.atm.getClass().getMethod("removeTask", int.class);
            List<TaskInfo> visibleApps = new ArrayList<>();
            Map<Integer, TaskInfo> allById = new HashMap<>();
            TaskInfo homeTask = null;
            boolean closedOverlay = false;

            for (Object o : tasks) {
                TaskInfo t = (TaskInfo) o;
                int atype = t.configuration.windowConfiguration.getActivityType();
                String pkg = taskPackage(t);
                if (atype == TYPE_HOME && "com.gbos.cast".equals(pkg)) {
                    if (homeTask == null) homeTask = t;
                    continue;
                }
                if (atype != TYPE_STANDARD) continue;
                allById.put(t.taskId, t);
                if (!isTaskVisible(t) || (t.numActivities <= 0 && !t.isRunning)) continue;
                if ("com.gbos.cast".equals(pkg)) {
                    try {
                        rem.invoke(st.atm, t.taskId);
                        closedOverlay = true;
                    } catch (Throwable ignored) {}
                } else if (!isSystemOrDesktopPkg(pkg)) {
                    visibleApps.add(t);
                }
            }

            if (closedOverlay) {
                return;
            }

            synchronized (st) {
                if (!visibleApps.isEmpty()) {
                    st.showDesktopRestores.clear();
                    for (int i = visibleApps.size() - 1; i >= 0; i--) {
                        st.showDesktopRestores.add(visibleApps.get(i).taskId);
                    }
                    WindowContainerTransaction wct = new WindowContainerTransaction();
                    for (TaskInfo t : visibleApps) {
                        if (t.configuration.windowConfiguration.getWindowingMode() == FREEFORM) {
                            st.lastWindow.put(t.taskId, new Rect(t.configuration.windowConfiguration.getBounds()));
                        }
                        wct.reorder(t.token, false, true);
                    }
                    if (homeTask != null) wct.reorder(homeTask.token, true, true);
                    st.start.invoke(st.woc, TRANSIT_TO_BACK, wct);
                    if (homeTask != null) {
                        try { st.atm.getClass().getMethod("setFocusedRootTask", int.class).invoke(st.atm, homeTask.taskId); }
                        catch (Throwable ignored) {}
                    } else {
                        DesktopSupport.launchDesktopHome(d);
                    }
                    return;
                }

                if (!st.showDesktopRestores.isEmpty()) {
                    WindowContainerTransaction wct = new WindowContainerTransaction();
                    int topRestoreId = -1;
                    for (Integer tid : st.showDesktopRestores) {
                        TaskInfo t = allById.get(tid);
                        if (t != null) {
                            wct.reorder(t.token, true, true);
                            topRestoreId = tid;
                        }
                    }
                    st.showDesktopRestores.clear();
                    if (topRestoreId >= 0) {
                        st.start.invoke(st.woc, TRANSIT_TO_FRONT, wct);
                        try { st.atm.getClass().getMethod("setFocusedRootTask", int.class).invoke(st.atm, topRestoreId); }
                        catch (Throwable ignored) {}
                        return;
                    }
                }
            }

            if (homeTask == null) {
                DesktopSupport.launchDesktopHome(d);
            } else {
                WindowContainerTransaction wct = new WindowContainerTransaction();
                wct.reorder(homeTask.token, true, true);
                st.start.invoke(st.woc, TRANSIT_TO_FRONT, wct);
                try { st.atm.getClass().getMethod("setFocusedRootTask", int.class).invoke(st.atm, homeTask.taskId); }
                catch (Throwable ignored) {}
                Main.injectRawKeyToDisplay(d, KeyEvent.KEYCODE_BACK);
            }
        } catch (Throwable e) {
            System.out.println("DESKWIN [" + d + "] homeOnDesktop failed: " + e);
            DesktopSupport.launchDesktopHome(d);
        }
    }

    static void homeOnDesktopAsync(final int d) {
        if (d < 0) return;
        Thread t = new Thread(() -> homeOnDesktop(d), "gb-desk-home");
        t.setDaemon(true);
        t.start();
    }

    static void recentsOnDesktopAsync(final int d) {
        if (d < 0) return;
        DesktopSupport.openRecentsAsync(d, true);
    }

    /**
     * A window for a phone app on the desktop: phone-like width, most of the height, each one a step down-right, with a
     * 16dp gap above and below (without the taskbar, the work area reaches the screen's bottom edge).
     */
    static Rect cascaded(Rect work, float dp, int n) {
        int gap = Math.round(16 * dp);
        int w = Math.min(Math.round(430 * dp), Math.round(work.width() * 0.6f));
        int h = Math.min(Math.round(work.height() * 0.88f), work.height() - 2 * gap);
        int step = Math.round(40 * dp);
        int span = Math.max(1, (work.width() - w - Math.round(120 * dp)) / step);
        int k = n % Math.min(span, 8);
        int x = work.left + Math.round(120 * dp) + k * step;
        int y = work.top + gap + Math.max(0, Math.min(k * step, work.height() - h - 2 * gap));
        return new Rect(x, y, x + w, Math.min(y + h, work.bottom - gap));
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
