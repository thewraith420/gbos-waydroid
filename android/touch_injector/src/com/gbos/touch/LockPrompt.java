package com.gbos.touch;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.IBinder;
import android.view.KeyEvent;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * Stand-in picture for the cast while the phone sits at a secure lock screen.
 *
 * MEASURED 2026-11-28: Android keeps the PIN/pattern screen out of any capture a shell process can make (a non-secure
 * virtual display gets black where the bouncer is; Android 12+ refuses secure displays to shell, scrcpy has the same
 * limit). The keys still reach it, so the cast window shows this prompt instead: a dot per digit typed, nothing else.
 * The PIN itself only ever exists as key events from the laptop keyboard to the phone, as before.
 *
 * Shown only while the real PIN pad is on screen (pinPadUp); the lock screen itself, the fingerprint overlay and
 * show-when-locked apps (the Pixel Calculator, the camera) are not secure and mirror normally.
 */
final class LockPrompt {
    private LockPrompt() {}

    /** Digits typed since the prompt appeared (just a count; the digits are never stored). */
    private static volatile int dots;
    /** A number-pad key arrived with Num Lock off (it navigates instead of typing a digit): warn on the prompt. */
    private static volatile boolean numLockOff;
    private static boolean numLockLogged;
    /** Shown "Checking…" after Enter until the lock state answers. */
    private static volatile long submittedAt;
    /** Test hook: "cast lockprompt on" forces the prompt without locking the phone. */
    static volatile boolean forced;

    private static Object wm;
    private static long lastCheckMs;
    private static boolean lastWant;

    private static synchronized Object wm() {
        if (wm != null) return wm;
        try {
            Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "window");
            wm = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", IBinder.class)
                    .invoke(null, b);
        } catch (Throwable t) {
            System.out.println("LOCK no window manager: " + t);
        }
        return wm;
    }

    private static boolean keyguardLocked() {
        try {
            Object w = wm();
            return w != null && (Boolean) w.getClass().getMethod("isKeyguardLocked").invoke(w);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The real PIN/password pad is on screen. MEASURED 2026-11-28 (Pixel 7, Android 17): SystemUI marks its shade
     * layer secure exactly while the PIN pad is up ("Layer [99] (Secure) VRI-NotificationShade" in SurfaceFlinger's
     * frontend dump) and that flag is what blacks out our capture. The fingerprint lock screen and the "touch the
     * sensor" overlay are not secure and mirror fine, so they get no prompt. ~30 ms; only run while locked.
     */
    private static boolean pinPadUp() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"dumpsys", "SurfaceFlinger", "--frontend"});
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            boolean up = false;
            while ((line = r.readLine()) != null) {
                if (!up && line.contains("(Secure)") && line.contains("NotificationShade")) up = true;
            }
            return up;
        } catch (Throwable t) {
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    /** Whether the cast should show the prompt instead of the mirror. Cheap: re-evaluated at most every 500 ms. */
    static synchronized boolean wanted() {
        long now = System.currentTimeMillis();
        if (now - lastCheckMs < 500) return lastWant;
        lastCheckMs = now;
        boolean want = forced
                || (keyguardLocked() && PanelPower.isInteractive() && pinPadUp());
        if (!want && lastWant) {
            dots = 0;
            submittedAt = 0;
            numLockOff = false;
        }
        lastWant = want;
        return want;
    }

    static boolean active() {
        return lastWant;
    }

    private static volatile long lastKeyMs;
    private static long promptSinceMs;
    private static long lastPokeMs;
    private static Object pm;

    /**
     * MEASURED 2026-11-28: the PIN pad came up, the user started typing, and the phone dozed off a few seconds later
     * (a locked Pixel's lock screen times out fast without touches), so the rest of the PIN went nowhere. While the
     * prompt is on an open cast window, report user activity every few seconds so the PIN pad stays up; stop after
     * two idle minutes so a forgotten window still lets the phone sleep. Panel power is untouched (privacy holds).
     */
    static void keepAwake(boolean windowOpen) {
        long now = System.currentTimeMillis();
        if (!lastWant || !windowOpen) { promptSinceMs = 0; return; }
        if (promptSinceMs == 0) promptSinceMs = now;
        if (now - Math.max(promptSinceMs, lastKeyMs) > 120_000) return;
        poke();
    }

    /** Report user activity (at most every 3 s) so a locked phone's 10 s lock-screen timeout doesn't fire. */
    static synchronized void poke() {
        long now = System.currentTimeMillis();
        if (now - lastPokeMs < 3000) return;
        lastPokeMs = now;
        try {
            if (pm == null) {
                Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                        .invoke(null, "power");
                pm = Class.forName("android.os.IPowerManager$Stub").getMethod("asInterface", IBinder.class)
                        .invoke(null, b);
            }
            long t = android.os.SystemClock.uptimeMillis();
            for (Method m : pm.getClass().getMethods()) {
                if (!m.getName().equals("userActivity")) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 4) { m.invoke(pm, 0, t, 0, 0); return; }        // (displayId, time, event, flags)
                if (ps.length == 3) { m.invoke(pm, t, 0, 0); return; }           // older: (time, event, flags)
            }
        } catch (Throwable e) {
            System.out.println("LOCK keep-awake failed: " + (e.getCause() != null ? e.getCause() : e));
            lastPokeMs = now + 60_000;   // don't spam the log
        }
    }

    /**
     * Called for every key the laptop sends, before it is injected: keeps the dot count for the prompt. It does not
     * open the PIN pad: `wm dismiss-keyguard` (and IWindowManager.dismissKeyguard) only brings up the fingerprint
     * "touch the sensor" overlay on a phone with a fingerprint enrolled (MEASURED 2026-11-28), so the prompt showed
     * while nothing on the phone took the PIN. The user swipes up on the mirrored lock screen instead.
     */
    static void beforeKey(int action, int keyCode, int metaState) {
        if (!lastWant || action != KeyEvent.ACTION_DOWN) return;
        long now = System.currentTimeMillis();
        lastKeyMs = now;
        // Every key carries the keyboard's lock state. With Num Lock off a number-pad key is Home/arrows/PgUp to
        // Android, not a digit: say so on the prompt, and don't count a dot the phone never got.
        boolean numLockOn = (metaState & KeyEvent.META_NUM_LOCK_ON) != 0;
        boolean numpadDigit = keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9;
        if (numLockOn) numLockOff = false;
        else if (numpadDigit) numLockOff = true;
        if (numpadDigit && !numLockLogged) {
            numLockLogged = true;
            System.out.println("LOCK number pad in use, Num Lock " + (numLockOn ? "on" : "off"));
        }
        if ((keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9)
                || (numpadDigit && numLockOn)
                || (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z)) {
            dots = Math.min(dots + 1, 16);
            submittedAt = 0;
        } else if (keyCode == KeyEvent.KEYCODE_DEL) {
            dots = Math.max(0, dots - 1);
        } else if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            dots = 0;
            submittedAt = now;
        } else if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            dots = 0;
        }
    }

    private static final android.graphics.Bitmap TEXT;
    private static final android.graphics.Bitmap TEXT_CHECKING;
    private static final android.graphics.Bitmap TEXT_NUMLOCK;

    private static android.graphics.Bitmap loadArt(String name) {
        try (java.io.InputStream in = LockPrompt.class.getClassLoader().getResourceAsStream(name)) {
            return in == null ? null : android.graphics.BitmapFactory.decodeStream(in);
        } catch (Throwable t) {
            System.out.println("LOCK art " + name + " unavailable: " + t);
            return null;
        }
    }
    private static final Paint BG = new Paint();
    private static final Paint ART = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final Paint DOT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint RING = new Paint(Paint.ANTI_ALIAS_FLAG);
    static {
        // No Typeface in a bare app_process: Android never initialises it there, drawText aborts the whole process
        // ("Assertion failed: src == nullptr && gDefaultTypeface == nullptr") and every Typeface/Font builder refuses
        // ("not fully initialized"), MEASURED 2026-11-28. So the words are pre-rendered images (art/make_lock_prompt.py).
        TEXT = loadArt("lock_prompt.png");
        TEXT_CHECKING = loadArt("lock_prompt_checking.png");
        TEXT_NUMLOCK = loadArt("lock_prompt_numlock.png");
        BG.setColor(Color.rgb(18, 18, 22));
        DOT.setColor(Color.rgb(236, 236, 240));
        RING.setColor(Color.rgb(120, 120, 132));
        RING.setStyle(Paint.Style.STROKE);
    }

    /** Draw one frame of the prompt into the encoder's input surface. */
    static void draw(Surface s, int w, int h) {
        Canvas c = null;
        boolean hw = true;
        try {
            try {
                c = s.lockHardwareCanvas();
            } catch (Throwable t) {
                hw = false;
                c = s.lockCanvas(null);
            }
            float u = w / 720f;
            c.drawRect(0, 0, w, h, BG);
            float cx = w / 2f, y = h * 0.30f;

            // padlock
            RING.setStrokeWidth(9 * u);
            c.drawArc(new RectF(cx - 38 * u, y - 70 * u, cx + 38 * u, y + 6 * u), 180, 180, false, RING);
            c.drawLine(cx - 38 * u, y - 32 * u, cx - 38 * u, y + 2 * u, RING);
            c.drawLine(cx + 38 * u, y - 32 * u, cx + 38 * u, y + 2 * u, RING);
            c.drawRoundRect(new RectF(cx - 60 * u, y, cx + 60 * u, y + 92 * u), 14 * u, 14 * u, DOT);
            c.drawCircle(cx, y + 42 * u, 11 * u, BG);

            boolean checking = submittedAt != 0 && System.currentTimeMillis() - submittedAt < 4000;
            android.graphics.Bitmap art = checking ? TEXT_CHECKING : TEXT;
            if (art != null) c.drawBitmap(art, null, new RectF(0, 0, w, h), ART);
            if (numLockOff && TEXT_NUMLOCK != null) c.drawBitmap(TEXT_NUMLOCK, null, new RectF(0, 0, w, h), ART);

            float dy = y + 400 * u;
            int n = Math.max(dots, 0);
            int slots = Math.max(4, n);
            float gap = 44 * u, r = 11 * u;
            float x0 = cx - (slots - 1) * gap / 2f;
            RING.setStrokeWidth(3 * u);
            for (int i = 0; i < slots; i++) {
                if (i < n) c.drawCircle(x0 + i * gap, dy, r, DOT);
                else c.drawCircle(x0 + i * gap, dy, r, RING);
            }

        } catch (Throwable t) {
            System.out.println("LOCK draw failed (" + (hw ? "hw" : "sw") + "): " + t);
        } finally {
            if (c != null) {
                try { s.unlockCanvasAndPost(c); } catch (Throwable ignored) {}
            }
        }
    }

    /** Standalone check (own process, never the live helper): render the prompt to a PNG. */
    public static void main(String[] a) throws Exception {
        int w = 720, h = 1600;
        dots = a.length > 0 ? Integer.parseInt(a[0]) : 3;
        numLockOff = a.length > 2 && "numlock".equals(a[2]);
        android.media.ImageReader ir = android.media.ImageReader.newInstance(w, h,
                android.graphics.PixelFormat.RGBA_8888, 2);
        draw(ir.getSurface(), w, h);
        Thread.sleep(300);
        android.media.Image img = ir.acquireLatestImage();
        if (img == null) { System.out.println("LOCK test: no frame"); return; }
        android.media.Image.Plane pl = img.getPlanes()[0];
        int stride = pl.getRowStride() / 4;
        android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(stride, h, android.graphics.Bitmap.Config.ARGB_8888);
        bm.copyPixelsFromBuffer(pl.getBuffer());
        try (java.io.FileOutputStream f = new java.io.FileOutputStream(a.length > 1 ? a[1] : "/data/local/tmp/lockprompt.png")) {
            android.graphics.Bitmap.createBitmap(bm, 0, 0, w, h).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, f);
        }
        System.out.println("LOCK test: wrote png, art=" + (TEXT != null));
    }
}
