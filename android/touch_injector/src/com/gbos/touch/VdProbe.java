package com.gbos.touch;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.content.Context;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.InputStreamReader;

/**
 * Feasibility probe for Offstage casting: run a phone app on its own virtual display (not a mirror of the phone's
 * screen), the way scrcpy's --new-display does from the shell uid. Standalone; never part of the live helper.
 *
 *   CLASSPATH=gb-touch.jar app_process / com.gbos.touch.VdProbe <package> [seconds] [outdir]
 *
 * Prints the display id and where the app's task landed, saves frames before/after a tap on the virtual display,
 * then releases the display (DESTROY_CONTENT_ON_REMOVAL: the app's task goes with it, the phone screen never changes).
 */
public final class VdProbe {
    // DisplayManager.VIRTUAL_DISPLAY_FLAG_* (several are @hide)
    private static final int PUBLIC = 1, OWN_CONTENT_ONLY = 1 << 3, SUPPORTS_TOUCH = 1 << 6,
            ROTATES_WITH_CONTENT = 1 << 7, DESTROY_CONTENT_ON_REMOVAL = 1 << 8, TRUSTED = 1 << 10,
            OWN_DISPLAY_GROUP = 1 << 11, ALWAYS_UNLOCKED = 1 << 12, TOUCH_FEEDBACK_DISABLED = 1 << 13,
            OWN_FOCUS = 1 << 14, DEVICE_DISPLAY_GROUP = 1 << 15;

    private VdProbe() {}

    public static void main(String[] a) throws Exception {
        String pkg = a.length > 0 ? a[0] : "com.android.settings";
        int secs = a.length > 1 ? Integer.parseInt(a[1]) : 6;
        String out = a.length > 2 ? a[2] : "/data/local/tmp";
        int w = 720, h = 1600, dpi = 320;

        DisplayManager dm = DisplayManager.class.getDeclaredConstructor(Context.class).newInstance(shellSystemContext());
        ImageReader ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        int flags = PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | ROTATES_WITH_CONTENT | DESTROY_CONTENT_ON_REMOVAL
                | TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | TOUCH_FEEDBACK_DISABLED | OWN_FOCUS | DEVICE_DISPLAY_GROUP;
        if (a.length > 3) flags &= ~Integer.parseInt(a[3], 16);   // test hook: hex mask of flags to drop
        VirtualDisplay vd;
        try {
            vd = dm.createVirtualDisplay("gbos-vscreen-probe", w, h, dpi, ir.getSurface(), flags);
        } catch (Throwable t) {
            System.out.println("VD full flags refused: " + t + " ; retrying without the Android 14 flags");
            flags &= ~(OWN_FOCUS | DEVICE_DISPLAY_GROUP);
            vd = dm.createVirtualDisplay("gbos-vscreen-probe", w, h, dpi, ir.getSurface(), flags);
        }
        int id = vd.getDisplay().getDisplayId();
        System.out.println("VD created id=" + id + " flags=0x" + Integer.toHexString(flags));

        String comp = sh("cmd package resolve-activity --brief -a android.intent.action.MAIN"
                + " -c android.intent.category.LAUNCHER " + pkg + " | tail -n 1").trim();
        System.out.println("launch " + comp + " -> " + sh("am start --display " + id + " -n '" + comp + "' 2>&1").trim());
        Thread.sleep(secs * 1000L);
        System.out.println("task: " + sh("dumpsys activity activities | grep -E 'Display #|\\* Task\\{.*" + pkg + "' | grep -B1 "
                + pkg + " | head -4").trim().replace("\n", " | "));
        System.out.println("frame1 " + save(ir, w, h, out + "/vd-1.png"));

        boolean tap = !(a.length > 4 && "notap".equals(a[4]));
        if (tap) System.out.println("tap -> " + sh("input -d " + id + " tap " + (w / 2) + " " + (h / 3) + " 2>&1; echo rc=$?").trim());
        Thread.sleep(1500);
        if (tap) System.out.println("frame2 " + save(ir, w, h, out + "/vd-2.png"));
        System.out.println("phone focus: " + sh("dumpsys window | grep -m1 mCurrentFocus").trim());

        vd.release();
        System.out.println("VD released");
    }

    /**
     * createVirtualDisplay needs a Context that can resolve system services; ShellContext wraps null. Build the
     * system context the way scrcpy does (a fresh ActivityThread installed as current), then present it as
     * com.android.shell.
     */
    static Context shellSystemContext() throws Exception {
        if (android.os.Looper.getMainLooper() == null) android.os.Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        java.lang.reflect.Constructor<?> c = at.getDeclaredConstructor();
        c.setAccessible(true);
        Object thread = c.newInstance();
        java.lang.reflect.Field cur = at.getDeclaredField("sCurrentActivityThread");
        cur.setAccessible(true);
        cur.set(null, thread);
        java.lang.reflect.Method gsc = at.getDeclaredMethod("getSystemContext");
        gsc.setAccessible(true);
        final Context sys = (Context) gsc.invoke(thread);
        final android.content.AttributionSource src = new android.content.AttributionSource.Builder(android.os.Process.myUid())
                .setPackageName("com.android.shell").build();
        return new android.content.ContextWrapper(sys) {
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public android.content.AttributionSource getAttributionSource() { return src; }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    private static String save(ImageReader ir, int w, int h, String path) {
        Image img = ir.acquireLatestImage();
        if (img == null) return "none (no frame drawn)";
        try {
            Image.Plane p = img.getPlanes()[0];
            Bitmap bm = Bitmap.createBitmap(p.getRowStride() / 4, h, Bitmap.Config.ARGB_8888);
            bm.copyPixelsFromBuffer(p.getBuffer());
            Bitmap crop = Bitmap.createBitmap(bm, 0, 0, w, h);
            long sum = 0;
            for (int y = 0; y < h; y += 40) for (int x = 0; x < w; x += 40) {
                int c = crop.getPixel(x, y);
                sum += ((c >> 16) & 255) + ((c >> 8) & 255) + (c & 255);
            }
            try (FileOutputStream f = new FileOutputStream(path)) { crop.compress(Bitmap.CompressFormat.PNG, 100, f); }
            return path + " meanRGB=" + sum / ((h / 40) * (w / 40) * 3);
        } catch (Throwable t) {
            return "save failed: " + t;
        } finally {
            img.close();
        }
    }

    private static String sh(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String l;
                while ((l = r.readLine()) != null) sb.append(l).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }
}
