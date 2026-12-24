package com.gbos.touch;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Privileged shell-uid (com.android.shell) screen & internal audio capture for App Cast:
 *  - Video mirrors display 0 via DisplayManager.createVirtualDisplay (no MediaProjection),
 *    so Android never shows the red status-bar timer pill or hides notification content.
 *  - Audio captures internal playback via REMOTE_SUBMIX only while the laptop's audio_relay
 *    answers "OK" (meaning an App Cast window is currently open).
 */
final class ShellCast {
    private static final int VIDEO_PORT = 8098;
    private static final int AUDIO_PORT = 8101;
    /** The laptop's discover_host.py answers "GBOSCAST?" here; the reply's source address is the laptop. */
    private static final int DISCOVER_PORT = 8096;
    /** Consecutive failed connects to hostIp before asking the network where the laptop went. */
    private static final int FAILS_BEFORE_DISCOVER = 2;
    private static final long DISCOVER_MIN_INTERVAL_MS = 8000;
    private static final String AUDIO_TOKEN = "gbos-cast-v1";

    private static final int MAX_SHORT = 720;
    private static final int MAX_LONG = 1600;
    private static final int FPS = 30;
    /** Ceiling only; each stream asks for ~0.2 bits per pixel per frame (buildVideoFormat). Was 12 Mbps, which clipped
     *  a 3000x2000 tablet stream to a third of that. MEASURED 2026-12-02: phone -> laptop over home Wi-Fi carried
     *  412 Mbps while casting, so 50 leaves the network plenty of room. */
    private static final int BITRATE = 50_000_000;
    private static final int IFRAME_SECONDS = 2;

    private static final int AUDIO_RATE = 48000;
    private static final int AUDIO_CHANNELS = 2;

    static volatile String hostIp;
    /** No encoder output for this long while the phone is awake means a wedged encoder (see videoLoop). */
    private static final long STALL_MS = 3000;
    static volatile boolean enabled;
    static volatile boolean videoActive;
    static volatile boolean audioLinked;
    static volatile boolean audioOnly;
    static volatile String activeSize = "none";
    /** Privacy: switch the phone's panel off while a cast window is open on the laptop (PanelPower). */
    static volatile boolean privacy = true;
    /**
     * Offstage (VirtualScreen): stream a virtual display of our own instead of mirroring the phone's screen. It takes
     * over only once the phone has been unlocked during this cast session (vscreenUnlocked), so a laptop can't drive the
     * phone's apps past a lock the user never opened; until then the cast mirrors as before (lock screen, PIN
     * prompt). The session ends when a window closes with the phone locked.
     */
    /**
     * Offstage is how casting works; this file (written by "cast vscreen off", for troubleshooting) turns it off and
     * survives helper restarts.
     */
    private static final String VSCREEN_OFF = "/data/local/tmp/gb-vscreen-off";
    private static final String AUDIO_OFF = "/data/local/tmp/gb-cast-audio-off";
    static volatile boolean castAudio = !new java.io.File(AUDIO_OFF).exists();
    private static final Object AUDIO_REC_LOCK = new Object();
    private static volatile AudioRecord activeRec;
    static volatile boolean vscreen = !new java.io.File(VSCREEN_OFF).exists();
    private static volatile boolean vscreenUnlocked;
    /**
     * What the last request asked to see: a specific app (the phone agent creates WANT_FILE before starting it on the
     * Offstage) or the phone itself (Open / Home removes it). Offstage is streamed only for apps; Open
     * mirrors the real phone as before.
     */
    static final String WANT_FILE = "/data/local/tmp/gb-vscreen-want";
    static final String DESKTOP_FILE = "/data/local/tmp/gb-vscreen-desktop";
    private static volatile boolean vscreenWanted = new java.io.File(WANT_FILE).exists();
    private static volatile boolean vscreenDesktop = new java.io.File(DESKTOP_FILE).exists();
    private static long lastVscreenWakeMs;
    private static volatile boolean panelOffByUs;
    private static Thread privacyThread;

    private static volatile boolean explicitStop;
    private static final Object LIFECYCLE_LOCK = new Object();
    private static Thread videoThread;
    private static Thread audioThread;
    private static volatile Socket videoSock;
    private static volatile MediaCodec videoCodec;
    private static volatile Socket audioSock;
    private static int videoConnectFails;
    /** The last pipeline ended only to switch between mirror and lock prompt: reconnect without the retry pause. */
    private static volatile boolean quickRestart;
    /** The video connection carried across an Offstage resize (see videoLoop). */
    private static volatile Socket resizeSock;
    /**
     * When the laptop last told us no cast window is open (its audio relay closes the handshake without "OK"); 0 while a
     * window is open or when we can't tell (relay unreachable). Video idles after IDLE_AFTER_MS of "no window": the
     * encoder and capture used to run nonstop, streaming to a laptop with nothing to show (battery, CPU, Wi-Fi). It
     * restarts as soon as a window opens (the audio handshake answers "OK", polled every 500 ms).
     */
    private static volatile long noWindowSince;
    private static final long IDLE_AFTER_MS = 20_000;

    private static boolean videoIdle() {
        if (audioOnly) return true;
        long since = noWindowSince;
        return since > 0 && System.currentTimeMillis() - since > IDLE_AFTER_MS;
    }
    /**
     * Away from the laptop (phone out, laptop off) every retry failed forever: video + audio reconnects every ~2 s and a
     * /24 discovery sweep every 8 s, all day (battery). Back off while unreachable, back to full speed on any success.
     */
    private static volatile long discoverIntervalMs = DISCOVER_MIN_INTERVAL_MS;
    private static volatile int audioConnectFails;

    private static long awayBackoffMs(int fails, long base) {
        if (fails <= 4) return base;
        return Math.min(30_000L, base * (1L << Math.min(6, fails - 4)));
    }

    static boolean isEnabled() {
        return enabled;
    }

    static String statusLine() {
        return "cast enabled=" + enabled
                + " video=" + (videoActive ? "on" : "off")
                + " audio=" + (audioLinked ? "linked" : "idle")
                + " host=" + (hostIp != null ? hostIp : "none")
                + " size=" + activeSize
                + " privacy=" + (privacy ? "on" : "off")
                + " panel=" + (panelOffByUs ? "dark" : "normal")
                + " pocket=" + (pocket ? "on" : "off")
                + " audioroute=" + (castAudio ? "laptop" : "phone")
                + " locked=" + (keyguardLocked() ? "yes" : "no")
                + " vscreen=" + (!vscreen ? "off" : vscreenActive() ? (vscreenDesktop ? "desktop" : "display") + VirtualScreen.id()
                        : !vscreenWanted ? "phone" : "waiting-unlock");
    }

    static void start(String host) {
        synchronized (LIFECYCLE_LOCK) {
            explicitStop = false;
            boolean hostChanged = false;
            if (host != null && !host.isEmpty() && !host.equals(hostIp)) {
                hostIp = host;
                hostChanged = true;
            }
            if (host != null && !host.isEmpty()) hostSeenMs = System.currentTimeMillis();
            enabled = true;
            videoConnectFails = 0;
            discoverIntervalMs = DISCOVER_MIN_INTERVAL_MS;
            if (hostChanged) {
                closeQuiet(videoSock);
                closeQuiet(audioSock);
            }
            if (videoThread == null || !videoThread.isAlive()) {
                videoThread = new Thread(new Runnable() {
                    public void run() { videoLoop(); }
                }, "gb-shell-video");
                videoThread.setDaemon(true);
                videoThread.start();
            }
            if (audioThread == null || !audioThread.isAlive()) {
                audioThread = new Thread(new Runnable() {
                    public void run() { audioLoop(); }
                }, "gb-shell-audio");
                audioThread.setDaemon(true);
                audioThread.start();
            }
            if (privacyThread == null || !privacyThread.isAlive()) {
                privacyThread = new Thread(new Runnable() {
                    public void run() { privacyLoop(); }
                }, "gb-shell-privacy");
                privacyThread.setDaemon(true);
                privacyThread.start();
            }
        }
    }

    /**
     * The Offstage display takes the cast window's shape: GBOS reports the window's content size and its own density
     * ("cast size W H DPI", via the relay), so the app lays out for that window - phone-like when narrow, tablet-like
     * when wide - instead of a phone screen scaled into it. Applied once the size has been stable for 250 ms (a window
     * being dragged reports many sizes), by rebuilding the encoder and resizing the display.
     */
    private static volatile int reqW, reqH, reqDpi;
    private static volatile long reqAt;
    /**
     * The last window size, kept across helper restarts: GBOS only reports a size when the window changes, so a
     * restarted helper would otherwise fall back to a phone-shaped stream in a maximized window (MEASURED 2026-11-28).
     */
    private static final String SIZE_FILE = "/data/local/tmp/gb-offstage-size";
    static {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(SIZE_FILE))) {
            String[] v = r.readLine().trim().split(" ");
            setOffstageSize(Integer.parseInt(v[0]), Integer.parseInt(v[1]), Integer.parseInt(v[2]));
        } catch (Throwable ignored) {}
    }

    /** The cast window's content size as GBOS last reported it, and when: {w, h, msSinceReport}; null before any. */
    static long[] windowRequest() {
        if (reqW <= 0 || reqH <= 0) return null;
        return new long[]{reqW, reqH, System.currentTimeMillis() - reqAt};
    }

    static void setOffstageSize(int w, int h, int dpi) {
        if (w < 200 || h < 200 || w > 4096 || h > 4096 || dpi < 80 || dpi > 640) return;
        if (w == reqW && h == reqH && dpi == reqDpi) return;
        reqW = w; reqH = h; reqDpi = dpi;
        reqAt = System.currentTimeMillis();
        // Re-decide phone size now, not up to a second later: a stale answer rebuilt the screen twice when a window
        // crossed the narrow/wide line (once at the wrong density, then again). MEASURED 2026-12-01.
        synchronized (ShellCast.class) { phoneSizeCheckedAt = 0; }
        try (java.io.FileWriter f = new java.io.FileWriter(SIZE_FILE)) {
            f.write(w + " " + h + " " + dpi + "\n");
        } catch (Throwable ignored) {}
    }

    /**
     * Offstage capture size for the requested window: the window's own size (even numbers), so the picture is never
     * stretched (MEASURED 2026-11-28: rounding a 376 px window down to 16-px blocks and nudging it away from the phone's
     * aspect squashed it 6%). Phone-shaped windows need no special case: GBOS then sends clicks in phone pixels and
     * VirtualScreen scales them, by the same aspect test. offstageAlign16 is the fallback for an encoder that refuses.
     * Null until GBOS has reported a window.
     */
    /**
     * Offstage density = GBOS's density x zoom (default 1: the same density as GBOS's own apps). "cast zoom F" changes
     * it live, kept in ZOOM_FILE across restarts. Tried 2026-11-29: 1.5x (denser, tablet-like) looked worse in use.
     */
    private static final String ZOOM_FILE = "/data/local/tmp/gb-offstage-zoom";
    private static volatile float zoom = readZoom();

    private static float readZoom() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(ZOOM_FILE))) {
            float z = Float.parseFloat(r.readLine().trim());
            if (z >= 0.75f && z <= 3f) return z;
        } catch (Throwable ignored) {}
        return 1f;
    }

    static void setZoom(float z) {
        if (z < 0.75f || z > 3f) return;
        zoom = z;
        reqAt = System.currentTimeMillis();   // re-apply to the open window after the usual settle
        try (java.io.FileWriter f = new java.io.FileWriter(ZOOM_FILE)) {
            f.write(z + "\n");
        } catch (Throwable ignored) {}
        System.out.println("VSCREEN zoom " + z);
    }

    /**
     * Supersample small Offstage windows (e.g. 376x835 portrait) up to 2x pixels and 2x DPI (capped at 900 short /
     * 1920 long and DPI <= 640), keeping the exact same dp layout while giving crisp text and healthy H.264 bitrate.
     */
    static float computeOffstageScale(int rw, int rh, int rdpi, float z) {
        if (rw <= 0 || rh <= 0) return 1f;
        int sh = Math.min(rw, rh), lg = Math.max(rw, rh);
        float maxByShort = 900f / sh;
        float maxByLong = 1920f / lg;
        float maxByDpi = (rdpi > 0) ? (640f / (rdpi * z)) : 2f;
        float s = Math.min(2f, Math.min(maxByShort, Math.min(maxByLong, maxByDpi)));
        return s > 1.05f ? s : 1f;
    }

    private static float offstageScale() {
        return computeOffstageScale(reqW, reqH, reqDpi, zoom);
    }

    private static int offstageDpi() {
        int[] phone = phoneSizeFor();
        if (phone != null) return phone[2];
        return Math.max(120, Math.min(640, Math.round(reqDpi * zoom * offstageScale())));
    }

    private static int[] offstageSize() {
        int[] phone = phoneSizeFor();
        if (phone != null) return new int[]{phone[0], phone[1]};
        if (reqW <= 0 || reqH <= 0) return null;
        float s = offstageScale();
        int w = Math.round(reqW * s), h = Math.round(reqH * s);
        return offstageAlign16 ? new int[]{w & ~15, h & ~15} : new int[]{w & ~1, h & ~1};
    }

    /**
     * "Phone size" apps: some apps size themselves from the phone's own display, not the screen they are on. MEASURED
     * 2026-11-29: Best Buy on a 180 dpi Offstage screen drew everything at 180/420 of its size (the phone is 420 dpi) in the
     * top-left corner. For packages listed in PHONE_SIZE_FILE (one per line), the Offstage screen takes the phone's exact
     * size and density, so the app sees a screen identical to the phone's; GBOS letterboxes it into the window. The
     * stream is then phone-shaped, so GBOS sends clicks in phone pixels, 1:1 here.
     * Returns {w, h, dpi} when the app on the Offstage display is listed, else null. Re-checked at most once a second.
     */
    private static final String PHONE_SIZE_FILE = "/data/local/tmp/gb-offstage-phonesize";
    private static long phoneSizeCheckedAt, phoneSizeListCheckedAt, phoneSizeFileMtime = -1;
    private static java.util.Set<String> phoneSizeApps = new java.util.HashSet<>();
    /** Listed with "narrow": phone size only while the window is phone-width (< 600 dp), for an app whose wide layout
     * renders correctly on the Offstage screen. (Tried 2026-12-01 for YT Music: no, its mini-player and nav bar use the
     * phone's density in the wide layout too, so it is listed without "narrow".) */
    private static java.util.Set<String> phoneSizeNarrowOnly = new java.util.HashSet<>();
    private static int[] phoneSizeCached;
    /** Set when a resize changes a phone-size app's density; the stream loop restarts that app after re-attaching. */
    private static volatile String restartAfterResize;

    static synchronized void invalidatePhoneSize() {
        phoneSizeCheckedAt = 0;
        phoneSizeListCheckedAt = 0;
    }

    private static void loadPhoneSizeListLocked() {
        long now = System.currentTimeMillis();
        if (now - phoneSizeListCheckedAt < 1000 && phoneSizeFileMtime >= 0) return;
        phoneSizeListCheckedAt = now;
        java.io.File f = new java.io.File(PHONE_SIZE_FILE);
        if (!f.exists()) {   // first run on this phone: start the list with the apps known to need it
            try (java.io.FileWriter w = new java.io.FileWriter(f)) {
                w.write("# Apps that size themselves from the phone's own display: Offstage gives them the phone's exact size\n"
                        + "# and density. One package per line; re-read automatically. Add \"narrow\" after the package to do\n"
                        + "# this only while the window is phone-width (the app's wide layout renders fine).\n"
                        + "com.bestbuy.android\n"
                        + "com.google.android.apps.youtube.music\n");   // 2026-12-01: its mini-player + nav use the phone density in every layout
            } catch (Throwable ignored) {
            }
        }
        long m = f.exists() ? f.lastModified() : 0;
        if (m != phoneSizeFileMtime) {
            phoneSizeFileMtime = m;
            java.util.Set<String> set = new java.util.HashSet<>();
            java.util.Set<String> narrow = new java.util.HashSet<>();
            if (m != 0) {
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
                    for (String l; (l = r.readLine()) != null; ) {
                        String[] w = l.split("#", 2)[0].trim().split("\\s+");
                        if (w[0].isEmpty()) continue;
                        set.add(w[0]);
                        if (w.length > 1 && "narrow".equals(w[1])) narrow.add(w[0]);
                    }
                } catch (Throwable ignored) {
                }
            }
            phoneSizeApps = set;
            phoneSizeNarrowOnly = narrow;
        }
    }

    static synchronized boolean isPhoneSizePackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        loadPhoneSizeListLocked();
        return phoneSizeApps.contains(pkg);
    }

    static synchronized boolean wantsPhoneDensity(String pkg, int w, int dpi) {
        if (pkg == null || pkg.isEmpty()) return false;
        loadPhoneSizeListLocked();
        if (!phoneSizeApps.contains(pkg)) return false;
        return !(phoneSizeNarrowOnly.contains(pkg) && w > 0 && dpi > 0 && w * 160f / dpi >= 600f);
    }

    static synchronized int[] phoneSizeForPackage(String pkg, int w, int dpi) {
        return wantsPhoneDensity(pkg, w, dpi) ? phoneDisplay() : null;
    }

    static int[] phoneDensityDims(int reqW, int reqH, int reqDpi, boolean align16) {
        int[] ph = phoneDisplay();
        if (ph == null || ph[2] <= 0 || reqW <= 0 || reqH <= 0 || reqDpi <= 0) return null;
        int phoneDpi = ph[2];
        float s = phoneDpi / (float) reqDpi;
        int lg = Math.max(reqW, reqH), sh = Math.min(reqW, reqH);
        float maxByLong = 2880f / lg;
        float maxByShort = 1920f / sh;
        s = Math.min(s, Math.min(maxByLong, maxByShort));
        int w = Math.round(reqW * s);
        int h = Math.round(reqH * s);
        w = align16 ? (w & ~15) : (w & ~1);
        h = align16 ? (h & ~15) : (h & ~1);
        return new int[]{Math.max(160, w), Math.max(160, h), phoneDpi};
    }

    static int[] desktopDensityDims(int reqW, int reqH, int reqDpi, boolean align16) {
        int[] ph = phoneDisplay();
        if (ph == null || ph[2] <= 0 || reqW <= 0 || reqH <= 0 || reqDpi <= 0) return null;
        int phoneDpi = ph[2];
        int lg = Math.max(reqW, reqH), sh = Math.min(reqW, reqH);
        float fullS = Math.min(phoneDpi / (float) reqDpi, Math.min(2880f / lg, 1920f / sh));
        float s = Math.min(fullS, Math.min(1920f / lg, 1200f / sh));
        int w = Math.round(reqW * s);
        int h = Math.round(reqH * s);
        w = align16 ? (w & ~15) : (w & ~1);
        h = align16 ? (h & ~15) : (h & ~1);
        int baseDpi = Math.min(300, phoneDpi);
        int deskDpi = fullS > 0f
                ? Math.max(120, Math.min(baseDpi, Math.round(baseDpi * (s / fullS))))
                : baseDpi;
        return new int[]{Math.max(160, w), Math.max(160, h), deskDpi};
    }

    private static synchronized int[] phoneSizeFor() {
        if (vscreenDesktop) return null;
        long now = System.currentTimeMillis();
        if (now - phoneSizeCheckedAt < 1000) return phoneSizeCached;
        phoneSizeCheckedAt = now;
        loadPhoneSizeListLocked();
        int id = VirtualScreen.id();
        String top = id >= 0 && !phoneSizeApps.isEmpty() ? Main.topPackageOnDisplay(id) : null;
        boolean listed = top != null && phoneSizeApps.contains(top);
        if (listed && phoneSizeNarrowOnly.contains(top) && reqW > 0 && reqDpi > 0
                && reqW * 160f / (reqDpi * zoom) >= 600f) {
            listed = false;                     // a wide window: the app's own wide layout, on the real Offstage screen
        }
        phoneSizeCached = listed ? phoneDisplay() : null;
        return phoneSizeCached;
    }

    /** The phone's own display: {width, height, dpi} in portrait. */
    private static int[] phoneDisplay() {
        try {
            Class<?> g = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = g.getMethod("getInstance").invoke(null);
            Object di = g.getMethod("getDisplayInfo", int.class).invoke(dmg, 0);
            int lw = di.getClass().getField("logicalWidth").getInt(di);
            int lh = di.getClass().getField("logicalHeight").getInt(di);
            int dpi = di.getClass().getField("logicalDensityDpi").getInt(di);
            return new int[]{Math.min(lw, lh), Math.max(lw, lh), dpi};
        } catch (Throwable t) {
            return null;
        }
    }
    private static volatile boolean offstageAlign16;

    static void setCastAudio(boolean on) {
        try {
            java.io.File f = new java.io.File(AUDIO_OFF);
            if (on) f.delete(); else f.createNewFile();
        } catch (Throwable ignored) {}
        if (castAudio == on) return;
        castAudio = on;
        System.out.println("SHELL_AUDIO route -> " + (on ? "laptop" : "phone"));
        if (!on) {
            synchronized (AUDIO_REC_LOCK) {
                if (activeRec != null) {
                    try { activeRec.stop(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    static void setVscreen(boolean on) {
        try {
            java.io.File f = new java.io.File(VSCREEN_OFF);
            if (on) f.delete(); else f.createNewFile();
        } catch (Throwable ignored) {}
        if (vscreen == on) return;
        vscreen = on;
        System.out.println("VSCREEN mode " + (on ? "on" : "off"));
        if (!on) endVscreenSession("Offstage turned off");
        closeQuiet(videoSock);   // rebuild the stream for the new mode
    }

    /** Streaming the virtual display on the primary stream right now (Offstage, unlocked this session). */
    static boolean vscreenActive() {
        return !OffstageStream.isActive() && vscreen && vscreenUnlocked && vscreenWanted;
    }

    /** True while Offstage is streaming a decorated Desktop Mode virtual display. */
    static boolean isDesktopMode() {
        return vscreenActive() && vscreenDesktop;
    }

    private static volatile long desktopTopCheckedAt;
    private static volatile boolean desktopTopIsLauncher;

    static void invalidateDesktopTop() {
        desktopTopCheckedAt = 0;
    }

    /** True while Desktop Mode is on SecondaryDisplayLauncher (empty wallpaper + taskbar, no app focused). */
    static boolean desktopLauncherFocused() {
        if (!isDesktopMode()) return false;
        long now = System.currentTimeMillis();
        if (now - desktopTopCheckedAt < 250) return desktopTopIsLauncher;
        desktopTopCheckedAt = now;
        int d = VirtualScreen.id();
        String top = d >= 0 ? Main.topPackageOnDisplay(d) : null;
        desktopTopIsLauncher = (top == null || "com.google.android.apps.nexuslauncher".equals(top)
                || "com.android.launcher3".equals(top));
        if (!desktopTopIsLauncher) DesktopSupport.noteNonLauncherTop();
        return desktopTopIsLauncher;
    }

    /** Display id for injected input: the virtual screen while it is streamed, else -1 (the phone's screen). */
    static int inputDisplayId() {
        return vscreenActive() ? VirtualScreen.id() : -1;
    }

    private static void endVscreenSession(String why) {
        boolean was = vscreenUnlocked;
        vscreenUnlocked = false;
        new java.io.File(WANT_FILE).delete();
        new java.io.File(DESKTOP_FILE).delete();
        vscreenWanted = false;
        vscreenDesktop = false;
        if (!OffstageStream.isActive()) VirtualScreen.release(why);
        if (was) {
            System.out.println("VSCREEN session ended (" + why + ")");
            closeQuiet(videoSock);
        }
    }

    /**
     * Pocket mode (GNOME extension toggle): the phone's panel dark exactly as during a mirrored cast (on this Pixel the
     * touchscreen ignores touches while the panel is powered off, so no ghost touches from a pocket), and the phone kept
     * awake so Offstage windows keep working. A lease: the laptop renews it ("cast pocket keep") while the toggle is on,
     * so a laptop that sleeps or a phone carried away returns to normal by itself. The power button ends it too.
     */
    static volatile boolean pocket;
    private static volatile long pocketUntil;
    /** The phone has been awake since pocket mode started. Only then does "asleep" mean the power button was pressed:
     * MEASURED 2026-12-01, turned on with the phone already asleep in a pocket, the first check ended it at once. */
    private static volatile boolean pocketSawAwake;
    private static volatile long pocketStartMs;
    /** Pocket mode unlocked the phone (PhoneUnlock): lock it again when pocket mode ends. */
    static volatile boolean pocketUnlocked;
    static final long POCKET_LEASE_MS = 90_000;

    static void setPocket(String how) {
        long now = System.currentTimeMillis();
        if ("on".equals(how)) {
            pocketUntil = now + POCKET_LEASE_MS;
            if (!pocket) {
                pocketSawAwake = PanelPower.isInteractive();
                pocketStartMs = now;
                pocket = true;
                System.out.println("POCKET on" + (pocketSawAwake ? "" : " (phone was asleep: waking it)"));
                if (!pocketSawAwake) Main.wakePhone("pocket mode turned on");
                ensurePanelLoop();
            }
        } else if ("keep".equals(how)) {
            if (pocket) pocketUntil = now + POCKET_LEASE_MS;    // renew only; never turns it back on
        } else {
            endPocket("turned off from the laptop");
        }
    }

    static void endPocket(String why) {
        if (!pocket) return;
        pocket = false;
        System.out.println("POCKET off (" + why + ")");
        // Unlocked only for pocket mode: put it back the way it was. (Asleep already, e.g. the power button: locked.)
        if (pocketUnlocked) {
            pocketUnlocked = false;
            if (PanelPower.isInteractive() && !keyguardLocked()) PhoneUnlock.lock("pocket mode ended");
        }
    }

    /** Pocket mode or standalone Offstage needs the panel loop even with primary casting off: start if not running. */
    static void ensurePanelLoop() {
        synchronized (LIFECYCLE_LOCK) {
            if (privacyThread == null || !privacyThread.isAlive()) {
                privacyThread = new Thread(new Runnable() {
                    public void run() { privacyLoop(); }
                }, "gb-shell-privacy");
                privacyThread.setDaemon(true);
                privacyThread.start();
            }
        }
    }

    static void setPrivacy(boolean on) {
        privacy = on;
        if (!on) restorePanel("privacy turned off");
    }

    /**
     * Panel dark while a cast window is open on the laptop. audioLinked is exactly that signal: audio_relay.py only
     * answers "OK" while an App Cast window exists. Edge-triggered on purpose: if the user wakes the phone with the
     * power button while casting, the framework turns the panel on and we leave it on (their phone, their call);
     * it goes dark again on the next window open. Turned back on only after 2 s with no window (a re-skin briefly
     * drops the audio link) and only if the phone is still awake, so a sleeping phone is never lit up.
     */
    private static void privacyLoop() {
        boolean was = false;
        long idleSince = 0;
        boolean windowWas = false;
        boolean lockedDuringWindow = false;
        long closedSince = 0;
        while (true) {
            boolean window = enabled && videoActive && audioLinked && !audioOnly;
            boolean mirrorUp = OffstageStream.isMirrorActive();
            boolean anyMirror = window || mirrorUp;
            int offstageDesktopId = OffstageStream.desktopDisplayId();
            // A cast window just opened on the laptop: its fresh decoder needs a keyframe now, not at the next interval.
            if (window && !windowWas) requestKeyframe();
            windowWas = window;
            vscreenWanted = vscreen && new java.io.File(WANT_FILE).exists();
            vscreenDesktop = vscreenWanted && new java.io.File(DESKTOP_FILE).exists();
            TabletMode.tick(window, vscreenActive());
            boolean tabletModeFlag = TabletMode.applied || new java.io.File(TabletMode.FLAG).exists();
            MirrorPortrait.tick(anyMirror, vscreenActive(), tabletModeFlag);
            if (window && isDesktopMode() && desktopLauncherFocused()) {
                DesktopSupport.maybeEnsureDesktopHome(VirtualScreen.id());
            }
            if (offstageDesktopId >= 0) {
                String dTop = Main.topPackageOnDisplay(offstageDesktopId);
                if (dTop == null || "com.google.android.apps.nexuslauncher".equals(dTop)
                        || "com.android.launcher3".equals(dTop)) {
                    DesktopSupport.maybeEnsureDesktopHome(offstageDesktopId);
                } else {
                    DesktopSupport.noteNonLauncherTop();
                }
            }
            // Offstage: the phone unlocked during the session opens it. If the app the user just unlocked into is on the
            // phone's screen (launched there through the mirror + PIN prompt), move it to the virtual screen.
            // Granted only while a cast window is open: unlocking the phone in hand hours earlier must not open a later
            // Offstage window without the PIN (a session ends whenever the phone locks with no window open, below).
            if (window && vscreen && !vscreenUnlocked && PanelPower.isInteractive() && !keyguardLocked()) {
                vscreenUnlocked = true;
                System.out.println("VSCREEN session unlocked: switching the stream to the virtual screen");
                closeQuiet(videoSock);
                if (vscreenWanted && !vscreenDesktop) {
                    final String fg = Main.foregroundOnPhone();
                    new Thread(new Runnable() {
                        public void run() {
                            for (int i = 0; i < 40 && VirtualScreen.id() < 0; i++) sleepMs(100);
                            if (fg != null && !"none".equals(fg) && !Main.isHomeOrSystem(fg)) VirtualScreen.launch(fg);
                        }
                    }, "gb-vscreen-handoff").start();
                }
            }
            // Re-lock on close: if the phone was locked at any point while the window was open (cast started from a
            // locked phone, or it locked mid-cast), closing the window puts it back to sleep, locked, instead of
            // leaving it on and unlocked until its screen timeout (in a pocket, on a desk).
            if (anyMirror) {
                closedSince = 0;
                if (!lockedDuringWindow && keyguardLocked()) {
                    lockedDuringWindow = true;
                    System.out.println("LOCK phone was locked during this cast: will re-lock when the window closes");
                }
            } else if (lockedDuringWindow || vscreenUnlocked) {
                if (closedSince == 0) closedSince = System.currentTimeMillis();
                // Offstage session ends with a window closed on a locked phone: the next window asks for the PIN again.
                if (vscreenUnlocked && System.currentTimeMillis() - closedSince >= 2000 && keyguardLocked()) {
                    endVscreenSession("window closed with the phone locked");
                }
                if (explicitStop) {
                    // Cast stopped on purpose (the phone's tile or app: the user is holding the phone) - don't lock it
                    // under their thumb; the panel restore below still applies.
                    lockedDuringWindow = false;
                } else if (lockedDuringWindow && pocket) {
                    // Pocket mode keeps the phone as it is until it's switched off, and locks it then (endPocket).
                    // Locking here put the phone to sleep, which pocket mode read as the power button and ended
                    // itself (MEASURED 2026-12-01: mirror opened, PIN typed, window closed -> pocket mode off).
                    lockedDuringWindow = false;
                    if (!keyguardLocked()) pocketUnlocked = true;
                    System.out.println("LOCK window closed in pocket mode: the phone stays as it is until pocket mode ends");
                } else if (lockedDuringWindow && System.currentTimeMillis() - closedSince >= 2000) {   // re-skins blink
                    lockedDuringWindow = false;
                    // Offstage: someone may be using the (unlocked, lit) phone itself - only re-lock if its panel is ours.
                    if (!vscreenActive() || panelOffByUs) {
                        panelOffByUs = false;
                        lockNow();
                        if (vscreenUnlocked) endVscreenSession("phone re-locked on window close");
                    }
                }
            }
            // Offstage needs the phone awake: its display joins the phone's power group, so a dozing phone stops drawing it
            // and drops its input. A locked phone dozes 10 s after the last touch, so keep it awake (panel dark) while
            // an Offstage window is open; if it slept anyway (its own timeout locked it), wake it. Unlocked = in use: leave it.
            // The mirror window needs it too while the phone is locked: a swipe up on a dozing lock screen first wakes
            // the phone, and the end of that wake resets the lock screen, so the PIN pad flashed up and closed again
            // (MEASURED 2026-12-01). Kept awake, the first swipe opens the PIN pad and it stays.
            boolean offstageUp = OffstageStream.isActive();
            boolean mirrorLocked = anyMirror && !vscreenActive() && keyguardLocked();
            if ((window && vscreenActive()) || offstageUp || mirrorLocked) {
                if (!PanelPower.isInteractive()) {
                    if (System.currentTimeMillis() - lastVscreenWakeMs > 3000) {
                        lastVscreenWakeMs = System.currentTimeMillis();
                        Main.wakePhone(mirrorLocked ? "phone dozed on the lock screen with a mirror window open"
                                : "phone dozed with an Offstage window open");
                    }
                } else if (keyguardLocked()) {
                    LockPrompt.poke();
                }
            }
            // Offstage leaves the phone's screen alone: dark only while it is locked (nobody is using it; it is awake
            // only so input reaches the virtual screen). Unlocked = someone is using the phone, so the panel comes back.
            if (pocket) {
                if (System.currentTimeMillis() > pocketUntil) {
                    endPocket("the laptop stopped renewing it");
                } else if (!PanelPower.isInteractive()) {
                    if (pocketSawAwake) {
                        endPocket("phone put to sleep (power button)"); // the escape hatch: leave it asleep
                    } else if (System.currentTimeMillis() - pocketStartMs > 15_000) {
                        endPocket("the phone would not wake");
                    } else if (System.currentTimeMillis() - lastVscreenWakeMs > 3000) {
                        lastVscreenWakeMs = System.currentTimeMillis();  // still waking from the switch-on
                        Main.wakePhone("pocket mode: phone still asleep");
                    }
                } else {
                    pocketSawAwake = true;
                    LockPrompt.poke();                                   // keep it awake: Offstage needs that
                }
            }
            boolean want = pocket || (privacy && ((window && (!vscreenActive() || keyguardLocked())) || mirrorUp));
            if (want && !was) {
                if (PanelPower.set(PanelPower.POWER_MODE_OFF)) {
                    panelOffByUs = true;
                    System.out.println("PANEL dark (" + (pocket ? "pocket mode" : "cast window open on the laptop") + ")");
                }
            }
            if (want) {
                idleSince = 0;
            } else if (panelOffByUs) {
                if (idleSince == 0) idleSince = System.currentTimeMillis();
                if (System.currentTimeMillis() - idleSince >= 2000) restorePanel("cast window closed or pocket mode off");
            }
            was = want;
            if (!enabled && !pocket && !panelOffByUs && !lockedDuringWindow && !OffstageStream.isActive()) {
                if (vscreenUnlocked || VirtualScreen.id() >= 0) endVscreenSession("cast stopped");
                return;
            }
            sleepMs(500);
        }
    }

    /** A cast window is open on the laptop (see privacyLoop). */
    static boolean windowOpen() {
        return enabled && videoActive && audioLinked;
    }

    /**
     * We just woke the phone for cast-window input: waking turns the panel back on, so if privacy is on and the window
     * is open, switch it off again once the wake has settled (twice: the framework may apply its own power state late).
     */
    static void afterWake() {
        if (!privacy || !windowOpen()) return;
        Thread t = new Thread(new Runnable() {
            public void run() {
                for (int delay : new int[]{350, 900}) {
                    sleepMs(delay);
                    if (!privacy || !windowOpen()) return;
                    if (PanelPower.set(PanelPower.POWER_MODE_OFF)) panelOffByUs = true;
                }
                System.out.println("PANEL dark again after waking the phone");
            }
        }, "gb-shell-rewake");
        t.setDaemon(true);
        t.start();
    }

    private static Object windowManager;

    private static Object windowManager() throws Exception {
        if (windowManager == null) {
            Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "window");
            windowManager = Class.forName("android.view.IWindowManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, b);
        }
        return windowManager;
    }

    private static Method isKeyguardLocked;

    static boolean keyguardLocked() {
        try {
            Object w = windowManager();
            if (isKeyguardLocked == null) isKeyguardLocked = w.getClass().getMethod("isKeyguardLocked");
            return (Boolean) isKeyguardLocked.invoke(w);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Screen off and locked now (IWindowManager.lockNow, shell holds DEVICE_POWER); no-op if already asleep. */
    static void lockNow() {
        if (!PanelPower.isInteractive()) {
            System.out.println("LOCK cast window closed; phone already asleep");
            return;
        }
        boolean locked = false;
        try {
            Object w = windowManager();
            w.getClass().getMethod("lockNow", android.os.Bundle.class).invoke(w, (Object) null);
            locked = true;
        } catch (Throwable t) {
            System.out.println("LOCK lockNow failed: " + (t.getCause() != null ? t.getCause() : t));
        }
        // lockNow() only engages the keyguard; the screen stays on (dark, panel off for privacy) until the lock
        // screen's own 10 s timeout. MEASURED 2026-11-28: window closed 16:31:44, phone slept 16:31:57. Sleep now.
        try {
            Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "power");
            Object pm = Class.forName("android.os.IPowerManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, b);
            pm.getClass().getMethod("goToSleep", long.class, int.class, int.class)
                    .invoke(pm, android.os.SystemClock.uptimeMillis(), 0 /* APPLICATION */, 0);
            System.out.println("LOCK cast window closed: phone " + (locked ? "locked and " : "") + "asleep");
            return;
        } catch (Throwable t) {
            System.out.println("LOCK goToSleep failed: " + (t.getCause() != null ? t.getCause() : t));
        }
        try {   // fallback: sleep (locks per the phone's own lock delay)
            Runtime.getRuntime().exec(new String[]{"input", "keyevent", "KEYCODE_SLEEP"}).waitFor();
            System.out.println("LOCK cast window closed: phone put to sleep");
        } catch (Throwable ignored) {}
    }

    static void requestKeyframe() {
        MediaCodec c = videoCodec;
        if (c == null) return;
        try {
            android.os.Bundle b = new android.os.Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
        } catch (Throwable t) {
            System.out.println("SHELL_VIDEO keyframe request failed: " + t);
        }
    }

    static void restorePanel(String why) {
        if (!panelOffByUs) return;
        panelOffByUs = false;
        if (!PanelPower.isInteractive()) {
            System.out.println("PANEL left as is (" + why + "; phone is asleep)");
            return;
        }
        PanelPower.set(PanelPower.POWER_MODE_NORMAL);
        System.out.println("PANEL normal (" + why + ")");
    }

    /** When the current PC (hostIp) last sent a command: while it keeps talking, the phone stays with it. */
    static volatile long hostSeenMs;
    /** A PC silent this long hands the phone over to the next paired PC that talks to it. */
    static final long HOST_STICKY_MS = 60_000L;
    /** Every paired PC that talked to the helper recently, so notifications can fan out to all of them. */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> PEER_SEEN_MS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long PEER_TTL_MS = 300_000L;

    static void notePeer(String peerIp) {
        if (peerIp == null || peerIp.isEmpty()
                || "127.0.0.1".equals(peerIp) || "::1".equals(peerIp)) {
            return;
        }
        PEER_SEEN_MS.put(peerIp, System.currentTimeMillis());
        peersWifi = wifiAddresses();
    }

    /** This phone's Wi-Fi addresses when a paired PC last talked to it. */
    private static volatile String peersWifi = "";

    /**
     * False once the phone is on another network than when a PC last talked to it: the PCs and addresses it knows are
     * then from the old network. FOUND 2026-12-07: after a move from home to work the stale address of the home PC kept
     * the PC list non-empty, so the helper never searched and the PC at work was never found.
     */
    static boolean sameNetwork() {
        return wifiAddresses().equals(peersWifi);
    }

    static java.util.List<String> activeLaptops() {
        long now = System.currentTimeMillis();
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        boolean same = sameNetwork();
        if (!same) PEER_SEEN_MS.clear();
        String h = hostIp;
        // only while it is in use: a remembered address alone (maybe another network's) must not stop the search below
        if (h != null && !h.isEmpty() && same && hostFresh()) out.add(h);
        for (java.util.Iterator<java.util.Map.Entry<String, Long>> it = PEER_SEEN_MS.entrySet().iterator(); it.hasNext(); ) {
            java.util.Map.Entry<String, Long> e = it.next();
            if (now - e.getValue() <= PEER_TTL_MS) out.add(e.getKey());
            else it.remove();
        }
        if (out.isEmpty()) {
            String one = trustedLaptop();
            if (one != null && !one.isEmpty()) out.add(one);
        }
        return new java.util.ArrayList<>(out);
    }

    /** The idle audio link to the current PC is up: it is there, even if a locked PC asks nothing for minutes. */
    private static volatile boolean audioWaiting;

    static boolean hostFresh() {
        return hostIp != null && (audioLinked || audioWaiting || OffstageStream.hasSessionForHost(hostIp)
                || System.currentTimeMillis() - hostSeenMs < HOST_STICKY_MS);
    }

    /**
     * A paired PC talked to this helper. Several PCs can be paired, and each checks in every few seconds, so a plain
     * command (status, battery, ...) only moves the phone to that PC when the current one has gone quiet; switching on
     * every command would cut the current PC's sound and picture each time. force: the PC opened something (a cast or
     * a phone window), so it becomes the current PC at once, and the phone's sound goes there.
     */
    static void updateHost(String peerIp, boolean force) {
        if (peerIp == null || peerIp.isEmpty()
                || "127.0.0.1".equals(peerIp) || "::1".equals(peerIp)) {
            return;
        }
        notePeer(peerIp);
        synchronized (LIFECYCLE_LOCK) {
            if (peerIp.equals(hostIp)) {
                hostSeenMs = System.currentTimeMillis();
                return;
            }
            if (!force && hostFresh()) return;
            if (hostIp != null) System.out.println("SHELL_VIDEO current PC: " + hostIp + " -> " + peerIp
                    + (force ? " (it opened a window)" : " (the previous one went quiet)"));
            if (!explicitStop && !enabled && hostIp == null) start(peerIp);
            else adoptHost(peerIp);
            hostSeenMs = System.currentTimeMillis();
        }
    }

    /**
     * Remember where the laptop is now, casting or not (a running cast reconnects there). Ignoring this while the cast
     * was stopped left the old network's address in place for good, and the app asks this helper where the laptop is.
     */
    private static void adoptHost(String ip) {
        synchronized (LIFECYCLE_LOCK) {
            if (ip.equals(hostIp)) return;
            hostIp = ip;
            videoConnectFails = 0;
            audioConnectFails = 0;
            closeQuiet(videoSock);
            closeQuiet(audioSock);
        }
    }

    /** All standalone Offstage windows gone: release REMOTE_SUBMIX right away instead of waiting for laptop poll. */
    static void onOffstageEmpty() {
        if (audioOnly) {
            closeQuiet(audioSock);
        }
    }

    static void stop() {
        synchronized (LIFECYCLE_LOCK) {
            explicitStop = true;
            enabled = false;
            closeQuiet(videoSock);
            closeQuiet(audioSock);
            if (videoThread != null) videoThread.interrupt();
            if (audioThread != null) audioThread.interrupt();
        }
    }

    /** virtual screen density matching the phone's own at our capture width (apps lay out as on the phone). */
    private static int vscreenDpi(int capW) {
        try {
            Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgClass.getMethod("getInstance").invoke(null);
            Object di = dmgClass.getMethod("getDisplayInfo", int.class).invoke(dmg, 0);
            int lw = di.getClass().getField("logicalWidth").getInt(di);
            int lh = di.getClass().getField("logicalHeight").getInt(di);
            int dpi = di.getClass().getField("logicalDensityDpi").getInt(di);
            return Math.max(120, Math.round(dpi * (float) capW / Math.min(lw, lh)));
        } catch (Throwable t) {
            return 320;
        }
    }

    static int[] computeCaptureSize() {
        // Tablet Mode: the phone's screen is landscape and exactly the stream size (TabletMode), so capture it 1:1.
        if (TabletMode.applied) return TabletMode.size();
        int capW = MAX_SHORT, capH = MAX_LONG;
        try {
            Class<?> dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgClass.getMethod("getInstance").invoke(null);
            Object di = dmgClass.getMethod("getDisplayInfo", int.class).invoke(dmg, 0);
            if (di != null) {
                Field fw = di.getClass().getField("logicalWidth");
                Field fh = di.getClass().getField("logicalHeight");
                int lw = fw.getInt(di);
                int lh = fh.getInt(di);
                int physW = Math.min(lw, lh);
                int physH = Math.max(lw, lh);
                if (physW > 0 && physH > 0) {
                    float scale = Math.min(1.0f, Math.min((float) MAX_SHORT / physW, (float) MAX_LONG / physH));
                    capW = Math.max(16, (Math.round(physW * scale) / 16) * 16);
                    capH = Math.max(16, (Math.round(physH * scale) / 16) * 16);
                }
            }
        } catch (Throwable t) {
            System.out.println("SHELL_VIDEO computeCaptureSize fallback: " + t);
        }
        return new int[]{capW, capH};
    }

    static MediaFormat buildVideoFormat(int w, int h, boolean highProfile) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        // ~0.2 bits per pixel per frame, 2-50 Mbps: a small window doesn't need much, and the excess only adds Wi-Fi
        // latency; a big tablet screen gets what its size calls for (3000x2000 -> ~36 Mbps).
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.max(2_000_000L, Math.min(BITRATE, (long) w * h * FPS / 5)));
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, IFRAME_SECONDS);
        fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        // Low latency: ask for frames out as soon as they're encoded, and no B-frames (which hold frames back to
        // reorder them). Hints: an encoder that doesn't know them ignores them.
        fmt.setInteger(MediaFormat.KEY_LATENCY, 1);
        fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        // A surface encoder only emits a frame when the screen changes. MEASURED 2026-11-28: a cast window opened on a
        // still home screen (panel dark for privacy) got no bytes at all, so the new decoder never saw a keyframe and
        // stayed black until a swipe changed the screen. Repeating the last frame keeps a still screen streaming
        // (tiny P-frames, plus the regular keyframe), as scrcpy does.
        fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
        if (highProfile) {
            fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            int mbs = ((w + 15) / 16) * ((h + 15) / 16);
            fmt.setInteger(MediaFormat.KEY_LEVEL, mbs > 8192
                    ? MediaCodecInfo.CodecProfileLevel.AVCLevel51
                    : MediaCodecInfo.CodecProfileLevel.AVCLevel41);
        }
        return fmt;
    }

    static VirtualDisplay createShellVirtualDisplay(int w, int h, Surface surface) throws Exception {
        Method m = DisplayManager.class.getMethod(
                "createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
        VirtualDisplay vd = (VirtualDisplay) m.invoke(null, "gbos-shell-cast", w, h, 0, surface);
        if (vd == null) throw new IllegalStateException("createVirtualDisplay returned null");
        return vd;
    }

    private static void videoLoop() {
        boolean idleLogged = false;
        while (enabled) {
            String host = hostIp;
            if (host == null || host.isEmpty() || (!videoIdle() && !onLan())) {
                sleepMs(1000);
                continue;
            }
            if (videoIdle()) {
                if (!idleLogged) { System.out.println("SHELL_VIDEO idle: no cast window on the laptop"); idleLogged = true; }
                closeQuiet(resizeSock);
                resizeSock = null;
                sleepMs(200);
                continue;
            }
            idleLogged = false;
            Socket s = null;
            MediaCodec codec = null;
            Surface inputSurface = null;
            VirtualDisplay vd = null;
            boolean keepSocket = false;
            try {
                // An Offstage resize keeps the connection: only the encoder is rebuilt and the new size arrives inside
                // the same stream (GBOS re-reads the stream header), which saves a reconnect + relay handoff.
                Socket kept = resizeSock;
                resizeSock = null;
                if (kept != null && !kept.isClosed() && host.equals(hostIp)) {
                    s = kept;
                } else {
                    closeQuiet(kept);
                    try {
                        s = LinkTls.connect(host, VIDEO_PORT, 2000);
                    } catch (IOException connectErr) {
                        // MEASURED 2026-11-28: moving from home to work Wi-Fi left this loop retrying the home
                        // laptop's address for 40 minutes; nothing told the phone the laptop's new address until
                        // the user pressed Re-arm. The laptop cannot find the phone either (it learns the phone's
                        // address from this very connection), so the phone has to look.
                        if (++videoConnectFails >= FAILS_BEFORE_DISCOVER) rediscoverHost(host);
                        throw connectErr;
                    }
                    videoConnectFails = 0;
                    discoverIntervalMs = DISCOVER_MIN_INTERVAL_MS;
                }
                videoSock = s;
                OutputStream out = s.getOutputStream();

                if (TabletMode.applied && (vscreenActive() || !new java.io.File(TabletMode.FLAG).exists())) {
                    TabletMode.ensureRestored("stream switching out of Tablet Mode");
                }
                if (MirrorPortrait.applied && (vscreenActive() || TabletMode.applied || new java.io.File(TabletMode.FLAG).exists())) {
                    MirrorPortrait.ensureRestored("stream left plain Mirror Mode");
                }
                int[] sz = computeCaptureSize();
                int capW = sz[0], capH = sz[1];
                // Offstage: the encoder must be built at the window's shape too (the display alone isn't enough -
                // MEASURED 2026-11-28: a 1920x928 display squeezed into a 720x1600 encoder came out stretched).
                final boolean vsMode = vscreenActive();
                final boolean vsDesktop = vsMode && vscreenDesktop;
                final int[] osz = vsMode ? offstageSize() : null;
                if (osz != null) { capW = osz[0]; capH = osz[1]; }
                final int dpi = (vsMode && osz != null) ? offstageDpi() : vscreenDpi(capW);
                activeSize = capW + "x" + capH;

                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                try {
                    codec.configure(buildVideoFormat(capW, capH, true),
                            null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (Exception hpErr) {
                    if (osz != null && !offstageAlign16 && (capW % 16 != 0 || capH % 16 != 0)) {
                        offstageAlign16 = true;   // this encoder wants whole macroblocks: rebuild at 16-px sizes
                        System.out.println("SHELL_VIDEO encoder refused " + capW + "x" + capH + "; using 16-px sizes");
                        throw hpErr;
                    }
                    System.out.println("SHELL_VIDEO High profile rejected (" + hpErr.getMessage() + "), retrying default");
                    try { codec.release(); } catch (Throwable ignored) {}
                    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    codec.configure(buildVideoFormat(capW, capH, false),
                            null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
                inputSurface = codec.createInputSurface();
                codec.start();
                videoCodec = codec;
                // PIN pad up: Android blanks it in our capture, so show a PIN prompt instead (LockPrompt).
                final boolean prompt = !vsMode && LockPrompt.wanted();
                final boolean streamTablet = TabletMode.applied;
                final int[] streamTabletSize = TabletMode.size();
                if (vsMode) {
                    VirtualScreen.attach(inputSurface, capW, capH, dpi, vsDesktop);
                    final String restart = restartAfterResize;
                    restartAfterResize = null;
                    if (restart != null) {
                        new Thread(new Runnable() {
                            public void run() {
                                sleepMs(300);
                                VirtualScreen.launch(restart, true);
                            }
                        }, "gb-vscreen-restart").start();
                    }
                } else if (prompt) {
                    LockPrompt.draw(inputSurface, capW, capH);
                } else {
                    vd = createShellVirtualDisplay(capW, capH, inputSurface);
                }

                videoActive = true;
                System.out.println("SHELL_VIDEO up " + capW + "x" + capH + " -> " + host + ":" + VIDEO_PORT
                        + (vsMode ? " (virtual screen " + VirtualScreen.id() + (vsDesktop ? " desktop" : "") + ")"
                                : prompt ? " (lock prompt)" : ""));
                long lastModeCheckMs = System.currentTimeMillis();

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                byte[] csd = null;
                byte[] frameBuf = new byte[256 * 1024];   // reused for every frame (grows if a frame is bigger)
                long lastOutMs = System.currentTimeMillis();
                boolean sleptDuringSilence = false;
                while (enabled && !s.isClosed()) {
                    int idx;
                    try {
                        idx = codec.dequeueOutputBuffer(info, 50_000);   // returns at once when a frame is ready
                    } catch (IllegalStateException e) {
                        break;
                    }
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastModeCheckMs >= 100) {
                        lastModeCheckMs = nowMs;
                        // The cast window was resized: rebuild at its new shape once it has settled.
                        int[] want = vsMode ? offstageSize() : null;
                        if (want != null && (want[0] != capW || want[1] != capH || offstageDpi() != dpi)
                                && nowMs - reqAt >= 250) {
                            // A phone-size app crossing between its two sizes changes density: rebuild its window
                            // once the screen has the new one (VirtualScreen.launch(pkg, true)).
                            if (offstageDpi() != dpi) {
                                String top = Main.topPackageOnDisplay(VirtualScreen.id());
                                if (top != null && phoneSizeApps.contains(top)) restartAfterResize = top;
                            }
                            System.out.println("SHELL_VIDEO Offstage window now " + want[0] + "x" + want[1]
                                    + "@" + offstageDpi() + "dpi: resizing");
                            quickRestart = true;
                            keepSocket = true;
                            break;
                        }
                        if (videoIdle()) {
                            System.out.println("SHELL_VIDEO no cast window for " + IDLE_AFTER_MS / 1000 + " s: pausing");
                            break;
                        }
                        if (vscreenActive() != vsMode) {
                            System.out.println("SHELL_VIDEO " + (vsMode ? "Offstage session over: back to mirroring"
                                    : "Offstage session open: switching to the virtual screen"));
                            quickRestart = true;
                            break;
                        }
                        if (vsMode && vscreenDesktop != vsDesktop) {
                            System.out.println("SHELL_VIDEO Offstage switching to " + (vscreenDesktop ? "Desktop" : "single-app") + " mode");
                            quickRestart = true;
                            keepSocket = true;
                            break;
                        }
                        // Tablet Mode switched the phone's screen to landscape (or back): rebuild at its new shape.
                        if (!vsMode && (TabletMode.applied != streamTablet || (streamTablet
                                && !java.util.Arrays.equals(TabletMode.size(), streamTabletSize)))) {
                            System.out.println("SHELL_VIDEO Tablet Mode " + (TabletMode.applied
                                    ? "at " + TabletMode.size()[0] + "x" + TabletMode.size()[1] : "off")
                                    + ": rebuilding the stream at the phone's new shape");
                            quickRestart = true;
                            keepSocket = true;
                            break;
                        }
                        if (!vsMode && LockPrompt.wanted() != prompt) {
                            System.out.println("SHELL_VIDEO " + (prompt ? "PIN pad gone: back to mirroring"
                                    : "PIN pad up: switching to the lock prompt"));
                            quickRestart = true;
                            keepSocket = true;
                            break;
                        }
                        if (prompt) {
                            LockPrompt.draw(inputSurface, capW, capH);
                            LockPrompt.keepAwake(audioLinked);
                        }
                    }
                    if (idx >= 0) {
                        lastOutMs = System.currentTimeMillis();
                        sleptDuringSilence = false;
                    } else if (System.currentTimeMillis() - lastOutMs > STALL_MS) {
                        // Silence is normal for a still screen. It means a wedged encoder only after the phone slept
                        // and woke in the meantime - MEASURED 2026-11-28: after a doze to the always-on display the
                        // encoder never produced another byte and the window sat on a 90-minute-old frame. Rebuild
                        // then (keeping the connection, as for a resize). Rebuilding on plain silence made still apps
                        // reconnect every few seconds (a visible blip each time).
                        if (!PanelPower.isInteractive()) {
                            sleptDuringSilence = true;
                        } else if (sleptDuringSilence) {
                            System.out.println("SHELL_VIDEO no frames since the phone woke: rebuilding the encoder");
                            sleptDuringSilence = false;
                            quickRestart = true;
                            keepSocket = true;
                            break;
                        }
                        lastOutMs = System.currentTimeMillis() - STALL_MS + 1000;   // re-check in ~1 s
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        csd = codecConfig(codec.getOutputFormat());
                        if (csd != null) {   // stream header, logged for GBOS-side parser debugging
                            StringBuilder hx = new StringBuilder();
                            for (int i = 0; i < Math.min(csd.length, 96); i++) hx.append(String.format("%02x", csd[i] & 0xff));
                            System.out.println("SHELL_VIDEO csd " + capW + "x" + capH + " " + hx);
                        }
                    } else if (idx >= 0) {
                        boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        try {
                            if (!isConfig && info.size > 0) {
                                ByteBuffer buf = codec.getOutputBuffer(idx);
                                if (buf != null) {
                                    buf.position(info.offset);
                                    buf.limit(info.offset + info.size);
                                    if (frameBuf.length < info.size) frameBuf = new byte[info.size + (info.size >> 2)];
                                    buf.get(frameBuf, 0, info.size);
                                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                                    if (key && csd != null) out.write(csd);
                                    if (isAnnexB(frameBuf)) {
                                        out.write(frameBuf, 0, info.size);   // the usual case: no copy
                                    } else {
                                        out.write(avccToAnnexB(java.util.Arrays.copyOf(frameBuf, info.size)));
                                    }
                                    out.flush();
                                }
                            }
                        } catch (IOException io) {
                            break;
                        } finally {
                            codec.releaseOutputBuffer(idx, false);
                        }
                    }
                }
            } catch (Throwable t) {
                if (enabled) System.out.println("SHELL_VIDEO waiting/retry (" + t.getMessage() + ")");
            } finally {
                videoActive = false;
                videoSock = null;
                videoCodec = null;
                if (vd != null) { try { vd.release(); } catch (Throwable ignored) {} }
                VirtualScreen.detach();   // keep the virtual screen and its apps; only the encoder goes
                if (codec != null) {
                    try { codec.stop(); } catch (Throwable ignored) {}
                    try { codec.release(); } catch (Throwable ignored) {}
                }
                if (inputSurface != null) { try { inputSurface.release(); } catch (Throwable ignored) {} }
                if (keepSocket && s != null && !s.isClosed()) resizeSock = s; else closeQuiet(s);
            }
            if (quickRestart) quickRestart = false;
            else sleepMs(awayBackoffMs(videoConnectFails, 1500));
        }
    }

    /** Ask the network for the laptop (same probe as the app's Find button) and switch to it if it moved. */
    private static void rediscoverHost(String oldHost) {
        if (sameNetwork() && (audioLinked || OffstageStream.hasSessionForHost(oldHost) || hostFresh())) return;
        String found = search(false);
        if (found == null) return;
        synchronized (LIFECYCLE_LOCK) {
            if (!enabled || explicitStop || found.equals(hostIp)) return;
            System.out.println("SHELL_VIDEO laptop moved: " + hostIp + " -> " + found + " (discovery)");
            hostIp = found;
            videoConnectFails = 0;
            closeQuiet(audioSock);
        }
    }

    /** This phone's Wi-Fi IPv4 addresses, as one string to compare. */
    private static String wifiAddresses() {
        StringBuilder sb = new StringBuilder();
        try {
            for (NetworkInterface nif : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || !nif.getName().startsWith("wlan")) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses())
                    if (ia.getAddress() instanceof Inet4Address) sb.append(ia.getAddress().getHostAddress()).append(' ');
            }
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    private static final Object FIND_LOCK = new Object();
    private static String lastFound;
    private static long lastFoundMs;
    private static String lastFoundWifi = "";

    /**
     * The laptop's address as far as this helper can vouch for it. While a cast stream is up, that is where it goes.
     * Otherwise look first (signed discovery, kept 15 s so a burst of asks probes once), because the address held may be
     * from another network; with no reply, the last one a token-carrying connection or earlier discovery gave. Null if
     * neither knows.
     * MEASURED 2026-12-04: back from work, the held work address was handed to the app for minutes.
     */
    static String trustedLaptop() {
        return trustedLaptop(false);
    }

    /** now: search even if the last searches found nothing and the next one is not due (the app's Find button). */
    static String trustedLaptop(boolean now) {
        String h = hostIp;
        if (h != null && sameNetwork() && (videoActive || audioLinked || hostFresh())) return h;
        String found = search(now);
        if (found == null) return hostIp;
        adoptHost(found);
        return found;
    }

    /**
     * The one way to search the network for the laptop, for the stream loops and the app alike: each search is a packet
     * to every address of the network. An answer is good for 15 s. With no answer the next search waits longer each time
     * (8 s up to 5 min) and callers get null at once, until the phone joins another network.
     * FOUND 2026-12-23: the app asks every 10 s while it knows no PC, and each ask searched, all day away from home.
     */
    private static String search(boolean now) {
        synchronized (FIND_LOCK) {
            String net = wifiAddresses();
            long age = System.currentTimeMillis() - lastFoundMs;
            if (!net.equals(lastFoundWifi)) discoverIntervalMs = DISCOVER_MIN_INTERVAL_MS;
            else if (lastFound != null && age < 15_000L) return lastFound;
            else if (lastFound == null && age < discoverIntervalMs && !now) return null;
            lastFound = discoverHost();
            lastFoundMs = System.currentTimeMillis();
            lastFoundWifi = net;
            if (lastFound != null) {
                discoverIntervalMs = DISCOVER_MIN_INTERVAL_MS;
            } else if (discoverIntervalMs < 300_000L) {
                discoverIntervalMs = Math.min(300_000L, discoverIntervalMs * 2);
                System.out.println("SHELL_VIDEO no PC answered on this network (next look in "
                        + discoverIntervalMs / 1000 + " s)");
            }
            return lastFound;
        }
    }

    /** False when nothing but mobile data (or a VPN) is up: no PC can be reached, and trying wakes the modem. */
    private static boolean onLan() {
        try {
            for (NetworkInterface nif : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()
                        || nif.getName().matches("(v4-)?(rmnet|ccmni|tun|ipsec|dummy|clat).*")) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses())
                    if (ia.getAddress() instanceof Inet4Address) return true;
            }
            return false;
        } catch (Throwable t) {
            return true;                // can't tell
        }
    }

    /**
     * Broadcast + /24 unicast sweep of "GBOSCAST? <challenge>" on UDP 8096 over Wi-Fi; the laptop's address, or null.
     *
     * Only a reply signed for this challenge counts: "GBOSCAST <video> <input> <hmac>", the HMAC-SHA256 under the token
     * of "GBOSCAST|<challenge>|<video>|<input>". FOUND 2026-12-03: the first reply starting "GBOSCAST" was taken, so on
     * a network without the laptop anything that answered became "the laptop" and could ask for the screen and audio.
     * The token itself never travels here; a fresh challenge per probe stops replays.
     */
    static String discoverHost() {
        List<String> found = discover(false);
        return found.isEmpty() ? null : found.get(0);
    }

    /** discoverHost's probe; all: wait the whole window and return every PC that answered with a valid signature. */
    static List<String> discover(boolean all) {
        List<String> found = new ArrayList<>();
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            ds.setBroadcast(true);
            ds.setSoTimeout(300);
            String token = Main.TOKEN;
            if (token == null || token.isEmpty()) return found;
            byte[] nb = new byte[16];
            new java.security.SecureRandom().nextBytes(nb);
            String nonce = hex(nb);
            byte[] probe = ("GBOSCAST? " + nonce + "\n").getBytes("US-ASCII");
            List<InetAddress> targets = new ArrayList<>();
            targets.add(InetAddress.getByName("255.255.255.255"));
            for (NetworkInterface nif : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
                // Wi-Fi only: never probe over mobile data (rmnet*) or VPN tunnels.
                if (!nif.isUp() || nif.isLoopback() || !nif.getName().startsWith("wlan")) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof Inet4Address)) continue;
                    if (ia.getBroadcast() != null && !targets.contains(ia.getBroadcast())) targets.add(ia.getBroadcast());
                    // Many access points drop broadcast between clients; a /24 sweep still gets through.
                    if (ia.getNetworkPrefixLength() == 24) {
                        byte[] ip = ia.getAddress().getAddress();
                        for (int h = 1; h < 255; h++) {
                            if (h == (ip[3] & 0xff)) continue;
                            targets.add(InetAddress.getByAddress(new byte[]{ip[0], ip[1], ip[2], (byte) h}));
                        }
                    }
                }
            }
            for (InetAddress t : targets) {
                try { ds.send(new DatagramPacket(probe, probe.length, t, DISCOVER_PORT)); } catch (IOException ignored) {}
            }
            long deadline = System.currentTimeMillis() + 2500;
            byte[] buf = new byte[256];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ds.receive(p);
                } catch (java.net.SocketTimeoutException te) {
                    continue;
                }
                String reply = new String(p.getData(), 0, p.getLength(), "US-ASCII").trim();
                if (!reply.startsWith("GBOSCAST ")) continue;
                String[] f = reply.split(" ");
                if (f.length == 4 && discoveryMacOk(token, nonce, f[1], f[2], f[3])) {
                    String ip = p.getAddress().getHostAddress();
                    if (!found.contains(ip)) found.add(ip);
                    if (!all) return found;
                    continue;
                }
                System.out.println("SHELL_VIDEO ignored an unsigned/forged discovery reply from "
                        + p.getAddress().getHostAddress());
            }
        } catch (Throwable t) {
            System.out.println("SHELL_VIDEO discovery failed: " + t);
        } finally {
            if (ds != null) ds.close();
        }
        return found;
    }

    private static volatile boolean peerFinderStarted;

    /**
     * Look for every paired PC on the network now and then, so each one can find the phone. A PC only learns where the
     * phone is when the phone contacts it, and the phone used to look only when it had no working PC at all.
     * FOUND 2026-12-07: at work, the phone kept serving the laptop that was already there and never looked again, so
     * the other PC on the same Wi-Fi showed the phone as unreachable all day. Each PC that answers the signed probe
     * records the phone's address (and checks it over TLS) and becomes a recent peer, so notifications reach it too.
     * Looks right after joining another Wi-Fi network, then every five minutes.
     */
    static void startPeerFinder() {
        if (peerFinderStarted) return;
        peerFinderStarted = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String lastNet = "";
                long lastLook = 0, every = PEER_LOOK_MS;
                while (true) {
                    try {
                        String net = wifiAddresses();
                        long now = System.currentTimeMillis();
                        boolean moved = !net.equals(lastNet);
                        if (!net.isEmpty() && (moved || now - lastLook >= every)) {
                            if (moved) Thread.sleep(3000);      // let the new network settle (DHCP, routes)
                            lastNet = wifiAddresses();
                            lastLook = System.currentTimeMillis();
                            List<String> here = discover(true);
                            // none here (work, a friend's): 5, 10, 20, then every 30 min
                            every = here.isEmpty() && !moved ? Math.min(every * 2, 1_800_000L) : PEER_LOOK_MS;
                            for (String ip : here) {
                                if (!PEER_SEEN_MS.containsKey(ip) && !ip.equals(hostIp))
                                    System.out.println("SHELL_VIDEO found a paired PC on this network: " + ip);
                                notePeer(ip);
                            }
                        } else if (net.isEmpty()) {
                            lastNet = "";
                        }
                        Thread.sleep(15_000);
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable t) {
                        System.out.println("SHELL_VIDEO peer search failed: " + t);
                    }
                }
            }
        }, "gb-peer-finder");
        t.setDaemon(true);
        t.start();
    }

    private static final long PEER_LOOK_MS = 300_000L;

    private static boolean discoveryMacOk(String token, String nonce, String video, String input, String macHex) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(token.getBytes("UTF-8"), "HmacSHA256"));
            byte[] want = mac.doFinal(("GBOSCAST|" + nonce + "|" + video + "|" + input).getBytes("UTF-8"));
            return java.security.MessageDigest.isEqual(hex(want).getBytes("US-ASCII"),
                    macHex.toLowerCase(java.util.Locale.ROOT).getBytes("US-ASCII"));
        } catch (Exception e) {
            return false;
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static AudioRecord createRemoteSubmixRecord() throws Exception {
        AudioAttributes.Builder ab = new AudioAttributes.Builder();
        Method setPreset = AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", int.class);
        setPreset.invoke(ab, MediaRecorder.AudioSource.REMOTE_SUBMIX);
        AudioAttributes attrs = ab.build();

        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(AUDIO_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int minBuf = AudioRecord.getMinBufferSize(
                AUDIO_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);

        AudioRecord.Builder rb = new AudioRecord.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(Math.max(minBuf * 2, 8192));
        try {
            Method setCtx = AudioRecord.Builder.class.getMethod("setContext", Context.class);
            setCtx.invoke(rb, new ShellContext());
        } catch (NoSuchMethodException ignored) {}

        AudioRecord rec = rb.build();
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            try { rec.release(); } catch (Throwable ignored) {}
            throw new IllegalStateException("AudioRecord state=" + rec.getState());
        }
        return rec;
    }

    /** Ensure Android's independent REMOTE_SUBMIX STREAM_MUSIC output volume isn't near-zero (-56 dB). */
    private static void ensureRemoteSubmixVolume() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                for (int i = 0; i < 10 && castAudio && activeRec != null; i++) {
                    try {
                        AudioManager am = (AudioManager) VirtualScreen.systemContext()
                                .getSystemService(Context.AUDIO_SERVICE);
                        if (am != null) {
                            int devs = (Integer) AudioManager.class
                                    .getMethod("getDevicesForStream", int.class)
                                    .invoke(am, AudioManager.STREAM_MUSIC);
                            if ((devs & 0x8000 /* DEVICE_OUT_REMOTE_SUBMIX */) != 0) {
                                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                                if (cur < max) {
                                    am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0);
                                    System.out.println("SHELL_AUDIO raised remote_submix volume "
                                            + cur + " -> " + max);
                                }
                                return;
                            }
                        }
                    } catch (Throwable ignored) {}
                    sleepMs(100);
                }
            }
        }, "gb-shell-audio-vol");
        t.setDaemon(true);
        t.start();
    }

    /**
     * The laptop drops the audio link the moment its cast window closes, but the audio loop only notices on its next
     * write, and with nothing playing the remote-submix read can block for a long time. MEASURED 2026-11-28: the
     * window closed at 16:28:41 and the phone found out ~45 s later, so the re-lock (and the panel restore) lagged
     * that long. The laptop never sends anything after "OK", so a read that ends means the window is gone: mark the
     * link down and close the socket (which also unblocks the writer).
     */
    private static void watchAudioClose(final Socket s, final InputStream in) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                byte[] one = new byte[1];
                long lastBeat = 0;   // the laptop's audio relay sends a heartbeat byte every second (newer hosts)
                boolean lost = false;
                while (!s.isClosed()) {
                    try {
                        if (in.read(one) < 0) break;
                        lastBeat = System.currentTimeMillis();
                    } catch (java.net.SocketTimeoutException timeout) {
                        // 3 s without a heartbeat (once they've started): the laptop slept or left the network.
                        // TCP alone would take minutes to notice, with the panel dark and the phone kept awake.
                        if (lastBeat > 0 && System.currentTimeMillis() - lastBeat > 3000) { lost = true; break; }
                    } catch (IOException e) {
                        break;
                    }
                }
                if (audioSock == s) {
                    audioLinked = false;
                    audioOnly = false;
                    System.out.println(lost ? "SHELL_AUDIO laptop went silent (no heartbeat for 3 s): window treated as closed"
                            : "SHELL_AUDIO laptop closed the link (cast window closed)");
                }
                closeQuiet(s);
                // A silent laptop also stops reading video: drop that connection too rather than block writing to it.
                if (lost) closeQuiet(videoSock);
            }
        }, "gb-shell-audio-close");
        t.setDaemon(true);
        t.start();
    }

    private static void audioLoop() {
        byte[] buf = new byte[AUDIO_RATE * AUDIO_CHANNELS * 2 / 50]; // 20 ms PCM chunks
        while (enabled) {
            String host = hostIp;
            if (host == null || host.isEmpty() || !onLan()) {
                sleepMs(1000);
                continue;
            }
            Socket s = null;
            AudioRecord rec = null;
            boolean ok = false;
            try {
                try {
                    s = LinkTls.connect(host, AUDIO_PORT, 1500);
                } catch (IOException connectErr) {
                    audioConnectFails++;
                    throw connectErr;
                }
                audioConnectFails = 0;
                s.setSoTimeout(1500);
                audioSock = s;

                OutputStream out = s.getOutputStream();
                out.write(("GBAUD1 " + AUDIO_TOKEN + " " + AUDIO_RATE + " " + AUDIO_CHANNELS + "\n")
                        .getBytes("US-ASCII"));
                out.flush();

                InputStream in = s.getInputStream();
                // The laptop answers "OK\n" for a Waydroid cast window, or "OA\n" for standalone Offstage audio
                // (audio only, no mirror privacy darkening or :8098 video wake). With none open, it sends "."
                // until one opens: every 2 s, or every 15 s once we have answered its "w" ("may I be slow?").
                int matchState = 0; // 0=idle, 1='O', 2="OK", 3="OA"
                boolean isOffstageAudio = false;
                long lastLife = System.currentTimeMillis();
                long silentMs = 6000;
                while (enabled) {
                    int b;
                    try {
                        b = in.read();
                    } catch (java.net.SocketTimeoutException te) {
                        if (System.currentTimeMillis() - lastLife > silentMs) break;   // laptop silent: reconnect
                        continue;
                    }
                    if (b < 0) {                     // closed without "OK"/"OA" (older host): no window open
                        if (noWindowSince == 0) noWindowSince = System.currentTimeMillis();
                        break;
                    }
                    lastLife = System.currentTimeMillis();
                    if (b == 'w') {
                        out.write("wwww".getBytes("US-ASCII"));
                        out.flush();
                        silentMs = 45_000;
                        audioWaiting = true;
                        s.setSoTimeout(15_000);
                        matchState = 0;
                        continue;
                    }
                    if (b == '.') {
                        if (noWindowSince == 0) noWindowSince = lastLife;
                        matchState = 0;
                        continue;
                    }
                    if (matchState == 2 && b == '\n') {
                        ok = true;
                        isOffstageAudio = false;
                        break;
                    }
                    if (matchState == 3 && b == '\n') {
                        ok = true;
                        isOffstageAudio = true;
                        break;
                    }
                    if (matchState == 1 && b == 'K') {
                        matchState = 2;
                    } else if (matchState == 1 && b == 'A') {
                        matchState = 3;
                    } else {
                        matchState = (b == 'O') ? 1 : 0;
                    }
                }
                if (ok) {
                    s.setSoTimeout(1500);
                    audioOnly = isOffstageAudio;
                    if (!isOffstageAudio) {
                        noWindowSince = 0;
                    } else if (noWindowSince == 0) {
                        noWindowSince = System.currentTimeMillis();
                    }
                    audioLinked = true;
                    audioWaiting = false;
                    System.out.println("SHELL_AUDIO linked -> " + host + ":" + AUDIO_PORT
                            + " (mode=" + (isOffstageAudio ? "offstage-audio" : "cast")
                            + " route=" + (castAudio ? "laptop" : "phone") + ")");
                    watchAudioClose(s, in);

                    while (enabled && !s.isClosed()) {
                        if (!castAudio) {
                            if (rec != null) {
                                synchronized (AUDIO_REC_LOCK) {
                                    activeRec = null;
                                    try { rec.stop(); } catch (Throwable ignored) {}
                                    try { rec.release(); } catch (Throwable ignored) {}
                                    rec = null;
                                }
                                System.out.println("SHELL_AUDIO released REMOTE_SUBMIX (audio on phone)");
                            }
                            sleepMs(150);
                            continue;
                        }
                        if (rec == null) {
                            AudioRecord created = createRemoteSubmixRecord();
                            created.startRecording();
                            synchronized (AUDIO_REC_LOCK) {
                                rec = created;
                                activeRec = created;
                            }
                            ensureRemoteSubmixVolume();
                            System.out.println("SHELL_AUDIO captured REMOTE_SUBMIX (audio on laptop)");
                        }
                        int n = rec.read(buf, 0, buf.length);
                        if (!castAudio) continue;
                        if (n < 0) {
                            System.out.println("SHELL_AUDIO AudioRecord.read -> " + n);
                            break;
                        }
                        if (n > 0) {
                            out.write(buf, 0, n);
                        }
                    }
                }
            } catch (Throwable t) {
                if (ok && enabled) System.out.println("SHELL_AUDIO stream ended: " + t.getMessage());
                if (!ok) noWindowSince = 0;   // laptop unreachable or silent: can't tell, so keep video running
            } finally {
                audioWaiting = false;
                audioLinked = false;
                audioOnly = false;
                audioSock = null;
                synchronized (AUDIO_REC_LOCK) {
                    activeRec = null;
                    if (rec != null) {
                        try { rec.stop(); } catch (Throwable ignored) {}
                        try { rec.release(); } catch (Throwable ignored) {}
                        rec = null;
                    }
                }
                closeQuiet(s);
            }
            if (host.equals(hostIp)) {
                sleepMs(ok ? 800 : awayBackoffMs(audioConnectFails, 500));   // 500 ms: a newly opened window is noticed
                                                                            // quickly; slower only while unreachable
            }
        }
    }

    static byte[] codecConfig(MediaFormat f) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        for (String key : new String[]{"csd-0", "csd-1"}) {
            ByteBuffer b = f.getByteBuffer(key);
            if (b == null) continue;
            byte[] t = new byte[b.remaining()];
            b.get(t);
            bo.write(t, 0, t.length);
        }
        return bo.toByteArray();
    }

    static boolean isAnnexB(byte[] b) {
        return b.length >= 4 && b[0] == 0 && b[1] == 0 && b[2] == 0 && b[3] == 1;
    }

    static byte[] avccToAnnexB(byte[] in) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(in.length + 32);
        int i = 0;
        while (i + 4 <= in.length) {
            int len = ((in[i] & 0xff) << 24) | ((in[i + 1] & 0xff) << 16)
                    | ((in[i + 2] & 0xff) << 8) | (in[i + 3] & 0xff);
            i += 4;
            if (len <= 0 || i + len > in.length) break;
            bo.write(0);
            bo.write(0);
            bo.write(0);
            bo.write(1);
            bo.write(in, i, len);
            i += len;
        }
        return bo.toByteArray();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        if (a == null || a.length == 0) return b;
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    static void closeQuiet(Socket s) {
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
