package com.gbos.touch;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;

/**
 * Tablet Mode: the phone's own screen switched to a landscape tablet layout (Pixel Launcher's real home screen, icons,
 * the notification shade, native gestures) and mirrored with its panel dark, like the plain mirror.
 *
 * Why the phone's own screen and not an Offstage display: on this phone the notification shade and the full home
 * screen exist only on display 0 (MEASURED 2026-12-01: the shade can't move displays without root, and other displays
 * get only the bare SecondaryDisplayLauncher).
 *
 * Resolution follows the cast window: the phone's screen is the window's own size (one phone pixel per laptop pixel), so
 * a bigger window shows more and a maximized one is pixel-sharp, while text keeps its size. The stream is the same size,
 * so it is 1:1 with the screen and clicks need no scaling. Resized only after the window has been still for a moment.
 * Limits: the short side stays at least 600 dp (smaller and Android drops to the phone layout), so a small window gets a
 * slightly larger screen scaled down into it; at most 1920x1200 (encoder load), scaled up into a bigger window.
 * Density: DEFAULT_DPI, or a number in DPI_FILE (120-320), read when the mode starts. 150 chosen 2026-12-01.
 *
 * On while the phone agent's flag file is there (the "tablet" request) and a mirror window is open; the phone gets its
 * own size back 2 s after that stops (a window re-skin blinks for less), and at helper start if a killed helper left the
 * switch on (the APPLIED file holds the overrides to restore).
 */
final class TabletMode {
    private TabletMode() {}

    static final String FLAG = "/data/local/tmp/gb-tablet";
    private static final String APPLIED = "/data/local/tmp/gb-tablet-applied";
    /** Before GBOS has reported the window's size. */
    private static final int W = 1600, H = 896, DEFAULT_DPI = 150;
    private static final int MAX_LONG = 1920, MAX_SHORT = 1200, MIN_SHORT_DP = 620;
    private static final long SETTLE_MS = 600;
    private static final String DPI_FILE = "/data/local/tmp/gb-tablet-dpi";
    /** Optional fixed screen size "WxH" (e.g. 1800x1200): used instead of following the window, and not capped. */
    private static final String SIZE_FILE = "/data/local/tmp/gb-tablet-size";
    private static final long RESTORE_AFTER_MS = 2000;

    static volatile boolean applied = new File(APPLIED).exists();
    private static volatile int curW = W, curH = H, curDpi = DEFAULT_DPI;

    /** The phone screen's size while the mode is on (= the stream size). */
    static int[] size() {
        return new int[]{curW, curH};
    }

    /** The phone screen size for the cast window as it is now, at density dpi. */
    private static int[] target(int dpi) {
        try {
            String[] p = new String(Files.readAllBytes(new File(SIZE_FILE).toPath())).trim().split("x");
            int fw = Integer.parseInt(p[0]) & ~15, fh = Integer.parseInt(p[1]) & ~15;
            if (fw >= 320 && fh >= 320 && fw <= 4096 && fh <= 4096) return new int[]{fw, fh};
        } catch (Exception ignored) {
        }
        long[] r = ShellCast.windowRequest();
        if (r == null) return new int[]{W, H};
        double w = r[0], h = r[1];
        // 1:1 with the window; scaled up to keep the tablet layout in a small window, down past the encoder's limit.
        double minShort = Math.ceil(MIN_SHORT_DP * dpi / 160.0);
        double s = Math.max(1, minShort / Math.min(w, h));
        s = Math.min(s, Math.min(MAX_LONG / Math.max(w, h), MAX_SHORT / Math.min(w, h)));
        // Whole 16-px blocks: some encoders refuse other sizes, and the mirror path has no fallback size.
        int tw = (int) Math.round(w * s) & ~15, th = (int) Math.round(h * s) & ~15;
        return new int[]{Math.max(320, tw), Math.max(320, th)};
    }
    private static long offSince, windowSince;
    private static volatile int restoreGen;

    /** A helper killed while the tablet layout was on left the phone in it: put the phone's own size back. */
    static void recoverAfterKill() {
        if (new File(APPLIED).exists()) restore("helper restarted", true);
    }

    /** Called from the JVM shutdown hook: restore immediately without blocking exit. */
    static void shutdownRestore() {
        if (new File(APPLIED).exists()) restore("touch injector exiting", false);
    }

    /** Ensure any lingering Tablet Mode override is cleared immediately before entering another mode. */
    static synchronized void ensureRestored(String why) {
        if (applied) restore(why, true);
    }

    /** Called on every privacy-loop tick. offstage = an Offstage display is being streamed instead of the phone. */
    static void tick(boolean window, boolean offstage) {
        boolean flagExists = new File(FLAG).exists();
        boolean want = window && !offstage && flagExists && !ShellCast.keyguardLocked();
        long now = System.currentTimeMillis();
        if (!want) windowSince = 0;
        else if (windowSince == 0) windowSince = now;
        if (want) {
            offSince = 0;
            if (!applied) {
                // A new window opens phone-shaped and is made landscape a moment later (AppCast's resize): switch once
                // it has settled, not first at the phone shape and again at the real one (MEASURED 2026-12-01).
                long[] r = ShellCast.windowRequest();
                if (now - windowSince >= 1500 && (r == null || r[2] >= SETTLE_MS)) apply();
            } else {
                // The window was resized: follow it once it has been still for a moment.
                long[] r = ShellCast.windowRequest();
                int[] t = target(curDpi);
                if (r != null && r[2] >= SETTLE_MS && (t[0] != curW || t[1] != curH)) resize(t);
            }
        } else if (applied) {
            if (offstage || !flagExists) {
                // Explicit switch to Offstage or Mirror: restore Display 0 at once so VirtualScreen never reads tablet dims.
                offSince = 0;
                restore("another mode took over", true);
                return;
            }
            if (offSince == 0) offSince = now;
            if (now - offSince >= RESTORE_AFTER_MS) {
                if (!window) {
                    new File(FLAG).delete();
                    restore("cast window closed", true);
                } else {
                    restore("phone locked", true);
                }
            }
        }
    }

    private static synchronized void apply() {
        if (applied) return;
        restoreGen++;
        // Remember the user's own overrides (normally none) so restore puts back exactly what was there.
        String size = override(exec("wm", "size"), "Override size:");
        String density = override(exec("wm", "density"), "Override density:");
        try (FileOutputStream f = new FileOutputStream(APPLIED)) {
            f.write(((size == null ? "-" : size) + " " + (density == null ? "-" : density) + "\n").getBytes());
        } catch (Exception e) {
            System.out.println("TABLET can't record the phone's size (" + e + "): not switching");
            return;
        }
        int dpi = dpi();
        int[] t = target(dpi);
        exec("wm", "size", t[0] + "x" + t[1]);
        exec("wm", "density", "" + dpi);
        curW = t[0]; curH = t[1]; curDpi = dpi;
        applied = true;
        System.out.println("TABLET on: phone screen " + t[0] + "x" + t[1] + " @" + dpi + "dpi");
    }

    private static synchronized void resize(int[] t) {
        if (!applied) return;
        exec("wm", "size", t[0] + "x" + t[1]);
        curW = t[0]; curH = t[1];
        System.out.println("TABLET window resized: phone screen now " + t[0] + "x" + t[1]);
    }

    private static synchronized void restore(String why, boolean asyncNudge) {
        restoreGen++;
        String size = "-", density = "-";
        try {
            String[] p = new String(Files.readAllBytes(new File(APPLIED).toPath())).trim().split("\\s+");
            if (p.length >= 2) { size = p[0]; density = p[1]; }
        } catch (Exception ignored) {
        }
        if (size.matches("\\d+x\\d+")) exec("wm", "size", size); else exec("wm", "size", "reset");
        if (density.matches("\\d+")) exec("wm", "density", density); else exec("wm", "density", "reset");
        new File(APPLIED).delete();
        applied = false;
        offSince = 0;
        ShellCast.invalidatePhoneSize();
        System.out.println("TABLET off: phone screen back to its own size (" + why + ")");
        if (!asyncNudge) return;
        // SystemUI kept the notification icons in the status bar at the tablet size after the switch back (MEASURED
        // 2026-12-01); a second, brief density change on a background thread makes it redraw them without blocking ticks.
        final String own = density.matches("\\d+") ? density : physicalDensity();
        final String fDensity = density;
        final int gen = restoreGen;
        if (own != null) {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try { Thread.sleep(1000); } catch (InterruptedException ignored) { return; }
                    if (applied || gen != restoreGen) return;
                    exec("wm", "density", "" + (Integer.parseInt(own) + 1));
                    try { Thread.sleep(1000); } catch (InterruptedException ignored) { return; }
                    if (applied || gen != restoreGen) return;
                    if (fDensity.matches("\\d+")) exec("wm", "density", fDensity); else exec("wm", "density", "reset");
                }
            }, "gb-tablet-icon-fix");
            t.setDaemon(true);
            t.start();
        }
    }

    private static String physicalDensity() {
        String v = override(exec("wm", "density"), "Physical density:");
        return v != null && v.matches("\\d+") ? v : null;
    }

    private static int dpi() {
        try {
            int d = Integer.parseInt(new String(Files.readAllBytes(new File(DPI_FILE).toPath())).trim());
            if (d >= 120 && d <= 320) return d;
        } catch (Exception ignored) {
        }
        return DEFAULT_DPI;
    }

    /** The value after `label` in wm's output ("Override size: 1080x2400"), or null if there is no override. */
    private static String override(String out, String label) {
        for (String l : out.split("\n")) {
            int i = l.indexOf(label);
            if (i >= 0) return l.substring(i + label.length()).trim();
        }
        return null;
    }

    private static String exec(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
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
}
