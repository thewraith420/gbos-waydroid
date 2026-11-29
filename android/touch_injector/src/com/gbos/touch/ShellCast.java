package com.gbos.touch;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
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
    private static final int BITRATE = 12_000_000;
    private static final int IFRAME_SECONDS = 2;

    private static final int AUDIO_RATE = 48000;
    private static final int AUDIO_CHANNELS = 2;

    static volatile String hostIp;
    /** No encoder output for this long while the phone is awake means a wedged encoder (see videoLoop). */
    private static final long STALL_MS = 3000;
    static volatile boolean enabled;
    static volatile boolean videoActive;
    static volatile boolean audioLinked;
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
    static volatile boolean vscreen = !new java.io.File(VSCREEN_OFF).exists();
    private static volatile boolean vscreenUnlocked;
    /**
     * What the last request asked to see: a specific app (the phone agent creates WANT_FILE before starting it on the
     * Offstage) or the phone itself (Open / Home removes it). Offstage is streamed only for apps; Open
     * mirrors the real phone as before.
     */
    static final String WANT_FILE = "/data/local/tmp/gb-vscreen-want";
    private static volatile boolean vscreenWanted = new java.io.File(WANT_FILE).exists();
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
    /** Encoder-stall rebuild back-off (see videoLoop). */
    private static long stallBackoffMs, lastStallRebuildMs;
    private static long lastDiscoverMs;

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
                + " vscreen=" + (!vscreen ? "off" : vscreenActive() ? "display" + VirtualScreen.id()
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
            enabled = true;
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

    static void setOffstageSize(int w, int h, int dpi) {
        if (w < 200 || h < 200 || w > 4096 || h > 4096 || dpi < 80 || dpi > 640) return;
        if (w == reqW && h == reqH && dpi == reqDpi) return;
        reqW = w; reqH = h; reqDpi = dpi;
        reqAt = System.currentTimeMillis();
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
    private static int[] offstageSize() {
        int w = reqW, h = reqH;
        if (w <= 0 || h <= 0) return null;
        return offstageAlign16 ? new int[]{w & ~15, h & ~15} : new int[]{w & ~1, h & ~1};
    }
    private static volatile boolean offstageAlign16;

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

    /** Streaming the virtual display right now (Offstage, unlocked this session). */
    static boolean vscreenActive() {
        return vscreen && vscreenUnlocked && vscreenWanted;
    }

    /** Display id for injected input: the virtual screen while it is streamed, else -1 (the phone's screen). */
    static int inputDisplayId() {
        return vscreenActive() ? VirtualScreen.id() : -1;
    }

    private static void endVscreenSession(String why) {
        boolean was = vscreenUnlocked;
        vscreenUnlocked = false;
        new java.io.File(WANT_FILE).delete();
        vscreenWanted = false;
        VirtualScreen.release(why);
        if (was) {
            System.out.println("VSCREEN session ended (" + why + ")");
            closeQuiet(videoSock);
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
            boolean window = enabled && videoActive && audioLinked;
            // A cast window just opened on the laptop: its fresh decoder needs a keyframe now, not at the next interval.
            if (window && !windowWas) requestKeyframe();
            windowWas = window;
            vscreenWanted = vscreen && new java.io.File(WANT_FILE).exists();
            // Offstage: the phone unlocked during the session opens it. If the app the user just unlocked into is on the
            // phone's screen (launched there through the mirror + PIN prompt), move it to the virtual screen.
            if (enabled && vscreen && !vscreenUnlocked && PanelPower.isInteractive() && !keyguardLocked()) {
                vscreenUnlocked = true;
                System.out.println("VSCREEN session unlocked: switching the stream to the virtual screen");
                closeQuiet(videoSock);
                if (window && vscreenWanted) {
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
            if (window) {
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
            if (window && vscreenActive()) {
                if (!PanelPower.isInteractive()) {
                    if (System.currentTimeMillis() - lastVscreenWakeMs > 3000) {
                        lastVscreenWakeMs = System.currentTimeMillis();
                        Main.wakePhone("phone dozed with an Offstage window open");
                    }
                } else if (keyguardLocked()) {
                    LockPrompt.poke();
                }
            }
            // Offstage leaves the phone's screen alone: dark only while it is locked (nobody is using it; it is awake
            // only so input reaches the virtual screen). Unlocked = someone is using the phone, so the panel comes back.
            boolean want = privacy && window && (!vscreenActive() || keyguardLocked());
            if (want && !was) {
                if (PanelPower.set(PanelPower.POWER_MODE_OFF)) {
                    panelOffByUs = true;
                    System.out.println("PANEL dark (cast window open on the laptop)");
                }
            }
            if (want) {
                idleSince = 0;
            } else if (panelOffByUs) {
                if (idleSince == 0) idleSince = System.currentTimeMillis();
                if (System.currentTimeMillis() - idleSince >= 2000) restorePanel("cast window closed");
            }
            was = want;
            if (!enabled && !panelOffByUs && !lockedDuringWindow) {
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

    static boolean keyguardLocked() {
        try {
            Object w = windowManager();
            return (Boolean) w.getClass().getMethod("isKeyguardLocked").invoke(w);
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

    static void updateHost(String peerIp) {
        if (peerIp == null || peerIp.isEmpty()
                || "127.0.0.1".equals(peerIp) || "::1".equals(peerIp)) {
            return;
        }
        synchronized (LIFECYCLE_LOCK) {
            if (explicitStop) return;
            if (!enabled && hostIp == null) {
                start(peerIp);
            } else if (enabled && !peerIp.equals(hostIp)) {
                hostIp = peerIp;
                closeQuiet(videoSock);
                closeQuiet(audioSock);
            }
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

    private static int[] computeCaptureSize() {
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

    private static MediaFormat buildVideoFormat(int w, int h, boolean highProfile) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, IFRAME_SECONDS);
        fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        // A surface encoder only emits a frame when the screen changes. MEASURED 2026-11-28: a cast window opened on a
        // still home screen (panel dark for privacy) got no bytes at all, so the new decoder never saw a keyframe and
        // stayed black until a swipe changed the screen. Repeating the last frame keeps a still screen streaming
        // (tiny P-frames, plus the regular keyframe), as scrcpy does.
        fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
        if (highProfile) {
            fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            fmt.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41);
        }
        return fmt;
    }

    private static VirtualDisplay createShellVirtualDisplay(int w, int h, Surface surface) throws Exception {
        Method m = DisplayManager.class.getMethod(
                "createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
        VirtualDisplay vd = (VirtualDisplay) m.invoke(null, "gbos-shell-cast", w, h, 0, surface);
        if (vd == null) throw new IllegalStateException("createVirtualDisplay returned null");
        return vd;
    }

    private static void videoLoop() {
        while (enabled) {
            String host = hostIp;
            if (host == null || host.isEmpty()) {
                sleepMs(1000);
                continue;
            }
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
                    s = new Socket();
                    try {
                        s.connect(new InetSocketAddress(host, VIDEO_PORT), 2000);
                    } catch (IOException connectErr) {
                        // MEASURED 2026-11-28: moving from home to work Wi-Fi left this loop retrying the home
                        // laptop's address for 40 minutes; nothing told the phone the laptop's new address until
                        // the user pressed Re-arm. The laptop cannot find the phone either (it learns the phone's
                        // address from this very connection), so the phone has to look.
                        if (++videoConnectFails >= FAILS_BEFORE_DISCOVER) rediscoverHost(host);
                        throw connectErr;
                    }
                    videoConnectFails = 0;
                    s.setTcpNoDelay(true);
                }
                videoSock = s;
                OutputStream out = s.getOutputStream();

                int[] sz = computeCaptureSize();
                int capW = sz[0], capH = sz[1];
                // Offstage: the encoder must be built at the window's shape too (the display alone isn't enough -
                // MEASURED 2026-11-28: a 1920x928 display squeezed into a 720x1600 encoder came out stretched).
                final boolean vsMode = vscreenActive();
                final int[] osz = vsMode ? offstageSize() : null;
                if (osz != null) { capW = osz[0]; capH = osz[1]; }
                final int dpi = (vsMode && osz != null) ? reqDpi : vscreenDpi(capW);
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
                if (vsMode) VirtualScreen.attach(inputSurface, capW, capH, dpi);
                else if (prompt) LockPrompt.draw(inputSurface, capW, capH);
                else vd = createShellVirtualDisplay(capW, capH, inputSurface);

                videoActive = true;
                System.out.println("SHELL_VIDEO up " + capW + "x" + capH + " -> " + host + ":" + VIDEO_PORT
                        + (vsMode ? " (virtual screen " + VirtualScreen.id() + ")" : prompt ? " (lock prompt)" : ""));
                long lastModeCheckMs = System.currentTimeMillis();

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                byte[] csd = null;
                long lastOutMs = System.currentTimeMillis();
                while (enabled && !s.isClosed()) {
                    int idx;
                    try {
                        idx = codec.dequeueOutputBuffer(info, 10000);
                    } catch (IllegalStateException e) {
                        break;
                    }
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastModeCheckMs >= 100) {
                        lastModeCheckMs = nowMs;
                        // The cast window was resized: rebuild at its new shape once it has settled.
                        int[] want = vsMode ? offstageSize() : null;
                        if (want != null && (want[0] != capW || want[1] != capH || reqDpi != dpi)
                                && nowMs - reqAt >= 250) {
                            System.out.println("SHELL_VIDEO Offstage window now " + want[0] + "x" + want[1]
                                    + "@" + reqDpi + "dpi: resizing");
                            quickRestart = true;
                            keepSocket = true;
                            break;
                        }
                        if (vscreenActive() != vsMode) {
                            System.out.println("SHELL_VIDEO " + (vsMode ? "Offstage session over: back to mirroring"
                                    : "Offstage session open: switching to the virtual screen"));
                            quickRestart = true;
                            break;
                        }
                        if (!vsMode && LockPrompt.wanted() != prompt) {
                            System.out.println("SHELL_VIDEO " + (prompt ? "PIN pad gone: back to mirroring"
                                    : "PIN pad up: switching to the lock prompt"));
                            quickRestart = true;
                            break;
                        }
                        if (prompt) {
                            LockPrompt.draw(inputSurface, capW, capH);
                            LockPrompt.keepAwake(audioLinked);
                        }
                    }
                    if (idx >= 0) {
                        lastOutMs = System.currentTimeMillis();
                        // A stream that has kept flowing for a minute since the last rebuild: back to a fresh budget.
                        if (stallBackoffMs > 0 && lastOutMs - lastStallRebuildMs > 60_000) stallBackoffMs = 0;
                    } else if (System.currentTimeMillis() - lastOutMs > STALL_MS) {
                        // MEASURED 2026-11-28: the phone dozed (always-on display) and then woke to the lock screen;
                        // the encoder never produced another byte, so the cast window sat on a 90-minute-old frame
                        // with the socket still open. With frame repeat on, a healthy encoder emits ~10 frames a second,
                        // so silence means it is wedged. Rebuild (fresh encoder + capture + keyframe) once the phone is
                        // awake; while it sleeps there is nothing to show, so just keep waiting.
                        // Back off when silence comes straight back after a rebuild. MEASURED 2026-11-28: a locked
                        // phone with its panel dark went silent every few seconds, and rebuilding each time just
                        // looped (a new stream every ~5 s). A genuine wedge is cured by the first rebuild.
                        long sinceLast = System.currentTimeMillis() - lastStallRebuildMs;
                        if (PanelPower.isInteractive() && sinceLast > stallBackoffMs) {
                            System.out.println("SHELL_VIDEO encoder stalled " + (System.currentTimeMillis() - lastOutMs)
                                    + " ms with the phone awake; rebuilding (next rebuild no sooner than "
                                    + Math.min(Math.max(stallBackoffMs * 2, 15_000), 120_000) / 1000 + " s)");
                            stallBackoffMs = Math.min(Math.max(stallBackoffMs * 2, 15_000), 120_000);
                            lastStallRebuildMs = System.currentTimeMillis();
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
                                    byte[] data = new byte[info.size];
                                    buf.get(data);
                                    byte[] nal = isAnnexB(data) ? data : avccToAnnexB(data);
                                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                                    byte[] frame = key ? concat(csd, nal) : nal;
                                    out.write(frame);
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
            else sleepMs(1500);
        }
    }

    /** Ask the network for the laptop (same probe as the app's Find button) and switch to it if it moved. */
    private static void rediscoverHost(String oldHost) {
        long now = System.currentTimeMillis();
        if (now - lastDiscoverMs < DISCOVER_MIN_INTERVAL_MS) return;
        lastDiscoverMs = now;
        String found = discoverHost();
        if (found == null) {
            System.out.println("SHELL_VIDEO laptop not at " + oldHost + " and no discovery reply on this network");
            return;
        }
        synchronized (LIFECYCLE_LOCK) {
            if (!enabled || explicitStop || found.equals(hostIp)) return;
            System.out.println("SHELL_VIDEO laptop moved: " + hostIp + " -> " + found + " (discovery)");
            hostIp = found;
            videoConnectFails = 0;
            closeQuiet(audioSock);
        }
    }

    /** Broadcast + /24 unicast sweep of "GBOSCAST?" on UDP 8096 over Wi-Fi; the laptop's address, or null. */
    static String discoverHost() {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket();
            ds.setBroadcast(true);
            ds.setSoTimeout(300);
            byte[] probe = "GBOSCAST?\n".getBytes("US-ASCII");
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
                if (reply.toUpperCase().startsWith("GBOSCAST")) return p.getAddress().getHostAddress();
            }
        } catch (Throwable t) {
            System.out.println("SHELL_VIDEO discovery failed: " + t);
        } finally {
            if (ds != null) ds.close();
        }
        return null;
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
                while (!s.isClosed()) {
                    try {
                        if (in.read(one) < 0) break;
                    } catch (java.net.SocketTimeoutException timeout) {
                        // soTimeout (1.5 s) just bounds the wait; keep listening
                    } catch (IOException e) {
                        break;
                    }
                }
                if (audioSock == s) {
                    audioLinked = false;
                    System.out.println("SHELL_AUDIO laptop closed the link (cast window closed)");
                }
                closeQuiet(s);
            }
        }, "gb-shell-audio-close");
        t.setDaemon(true);
        t.start();
    }

    private static void audioLoop() {
        byte[] buf = new byte[AUDIO_RATE * AUDIO_CHANNELS * 2 / 50]; // 20 ms PCM chunks
        while (enabled) {
            String host = hostIp;
            if (host == null || host.isEmpty()) {
                sleepMs(1000);
                continue;
            }
            Socket s = null;
            AudioRecord rec = null;
            boolean ok = false;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress(host, AUDIO_PORT), 1500);
                s.setTcpNoDelay(true);
                s.setSoTimeout(1500);
                audioSock = s;

                OutputStream out = s.getOutputStream();
                out.write(("GBAUD1 " + AUDIO_TOKEN + " " + AUDIO_RATE + " " + AUDIO_CHANNELS + "\n")
                        .getBytes("US-ASCII"));
                out.flush();

                InputStream in = s.getInputStream();
                byte[] ack = new byte[3];
                int got = 0;
                while (got < 3) {
                    int n = in.read(ack, got, 3 - got);
                    if (n < 0) break;
                    got += n;
                }
                if (got == 3 && ack[0] == 'O' && ack[1] == 'K' && ack[2] == '\n') {
                    ok = true;
                    rec = createRemoteSubmixRecord();
                    rec.startRecording();
                    audioLinked = true;
                    System.out.println("SHELL_AUDIO linked -> " + host + ":" + AUDIO_PORT);
                    watchAudioClose(s, in);

                    while (enabled && !s.isClosed()) {
                        int n = rec.read(buf, 0, buf.length);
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
            } finally {
                audioLinked = false;
                audioSock = null;
                if (rec != null) {
                    try { rec.stop(); } catch (Throwable ignored) {}
                    try { rec.release(); } catch (Throwable ignored) {}
                }
                closeQuiet(s);
            }
            sleepMs(ok ? 800 : 1200);
        }
    }

    private static byte[] codecConfig(MediaFormat f) {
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

    private static boolean isAnnexB(byte[] b) {
        return b.length >= 4 && b[0] == 0 && b[1] == 0 && b[2] == 0 && b[3] == 1;
    }

    private static byte[] avccToAnnexB(byte[] in) {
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

    private static void closeQuiet(Socket s) {
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
