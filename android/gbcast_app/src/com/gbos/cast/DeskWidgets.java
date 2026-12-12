package com.gbos.cast;

import android.app.Presentation;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.ColorDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.util.SizeF;
import android.view.MotionEvent;
import android.view.Window;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Phone widgets for the PC's own desktop. The widgets live in a window on a private virtual display that only this
 * app can see (so they are attached, tick and load their lists like on a home screen, while the phone's screen is left
 * alone). Whenever that display changes, each widget's area is cut out and sent to every paired PC as a PNG:
 * {"t":"dwidget","id":N,"w":px,"h":px,"png":base64}, at most one per widget per second.
 *
 * The PCs send {"t":"dwctl","op":...}: "providers" (answered with "dwproviders"), "add" with "provider"
 * ("package/class"), "remove" with "id", "tap" with "id" and "x"/"y" as fractions of the widget, and "list"
 * (answered with "dwlist" and every widget's latest picture).
 *
 * The display only exists while at least one widget is placed. Phone Desktop's widgets are a separate host (0x6b05).
 */
final class DeskWidgets {
    private static final String TAG = "GBDeskWidgets";
    private static final int HOST_ID = 0x6b06;
    private static final String PREFS = "desk_widgets", KEY = "widgets_v1";
    private static final int W = 1440, H = 2600;
    private static final int GAP = 32;
    private static final long MIN_INTERVAL_MS = 1000;

    private final Context ctx;
    private final Consumer<JSONObject> out;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AppWidgetHost host;
    private final AppWidgetManager awm;
    private final int dpi;

    /** Touched on the main thread only. */
    private final Map<Integer, Slot> slots = new LinkedHashMap<>();
    private VirtualDisplay vd;
    private ImageReader reader;
    private HandlerThread imgThread;
    private Handler img;
    private Presentation pres;
    private FrameLayout root;

    /** Read on the image thread: where each widget sits on the display. Replaced whole on layout changes. */
    private volatile Map<Integer, int[]> rects = Collections.emptyMap();
    /** Image thread only. */
    private final Map<Integer, Bitmap> lastSent = new HashMap<>();
    private final Map<Integer, Long> lastSentAt = new HashMap<>();
    private final Map<Integer, Bitmap> dirty = new HashMap<>();
    /** The newest PNG per widget, for "list" and new PCs. */
    private final Map<Integer, JSONObject> latest = Collections.synchronizedMap(new HashMap<>());

    private static final class Slot {
        final int id;
        final AppWidgetHostView view;
        final int w, h;

        Slot(int id, AppWidgetHostView view, int w, int h) {
            this.id = id;
            this.view = view;
            this.w = w;
            this.h = h;
        }
    }

    DeskWidgets(Context ctx, Consumer<JSONObject> out) {
        this.ctx = ctx;
        this.out = out;
        this.host = new AppWidgetHost(ctx.getApplicationContext(), HOST_ID);
        this.awm = AppWidgetManager.getInstance(ctx);
        this.dpi = ctx.getResources().getDisplayMetrics().densityDpi;
    }

    void start() {
        main.post(() -> {
            List<int[]> saved = loadSaved();
            List<Integer> keep = new ArrayList<>();
            for (int[] s : saved) keep.add(s[0]);
            try {
                int[] all = host.getAppWidgetIds();
                if (all != null) for (int id : all) if (!keep.contains(id)) host.deleteAppWidgetId(id);
            } catch (Exception e) {
                Log.w(TAG, "cleanup: " + e);
            }
            for (int[] s : saved) {
                AppWidgetProviderInfo info = awm.getAppWidgetInfo(s[0]);
                if (info == null) continue;
                place(s[0], info);
            }
        });
    }

    void stop() {
        main.post(this::teardown);
    }

    void handle(JSONObject m) {
        String op = m.optString("op");
        main.post(() -> {
            try {
                if ("providers".equals(op)) {
                    sendProviders();
                } else if ("add".equals(op)) {
                    add(m.optString("provider"));
                } else if ("remove".equals(op)) {
                    remove(m.optInt("id", -1));
                } else if ("tap".equals(op)) {
                    tap(m.optInt("id", -1), m.optDouble("x", -1), m.optDouble("y", -1));
                } else if ("list".equals(op)) {
                    sendList();
                }
            } catch (Exception e) {
                Log.w(TAG, "dwctl " + op + ": " + e);
                error(op, String.valueOf(e.getMessage()));
            }
        });
    }

    /** Every widget's newest picture, for a PC that just connected. */
    List<JSONObject> latestPictures() {
        synchronized (latest) {
            return new ArrayList<>(latest.values());
        }
    }

    // ---- commands (main thread)

    private void sendProviders() throws Exception {
        JSONArray list = new JSONArray();
        for (AppWidgetProviderInfo info : awm.getInstalledProviders()) {
            boolean optional = (info.widgetFeatures & AppWidgetProviderInfo.WIDGET_FEATURE_CONFIGURATION_OPTIONAL) != 0;
            list.put(new JSONObject()
                    .put("provider", info.provider.flattenToShortString())
                    .put("label", String.valueOf(info.loadLabel(ctx.getPackageManager())))
                    .put("cw", info.targetCellWidth).put("ch", info.targetCellHeight)
                    .put("minw", px2dp(info.minWidth)).put("minh", px2dp(info.minHeight))
                    .put("setup", info.configure != null && !optional));
        }
        out.accept(new JSONObject().put("t", "dwproviders").put("list", list));
    }

    private void add(String provider) throws Exception {
        ComponentName cn = ComponentName.unflattenFromString(provider);
        AppWidgetProviderInfo info = null;
        if (cn != null) {
            for (AppWidgetProviderInfo i : awm.getInstalledProviders()) if (i.provider.equals(cn)) info = i;
        }
        if (info == null) {
            error("add", "no such widget: " + provider);
            return;
        }
        boolean optional = (info.widgetFeatures & AppWidgetProviderInfo.WIDGET_FEATURE_CONFIGURATION_OPTIONAL) != 0;
        if (info.configure != null && !optional) {
            error("add", "this widget needs setting up on the phone first");
            return;
        }
        int id = host.allocateAppWidgetId();
        boolean ok = false;
        try {
            ok = awm.bindAppWidgetIdIfAllowed(id, info.getProfile(), info.provider, null);
        } catch (Exception e) {
            Log.w(TAG, "bind: " + e);
        }
        if (!ok) {
            host.deleteAppWidgetId(id);
            error("add", "GBOS Cast may not place widgets (re-run phone setup)");
            return;
        }
        place(id, info);
        save();
        out.accept(new JSONObject().put("t", "dwadded").put("id", id).put("provider", provider));
        Log.i(TAG, "added " + provider + " as " + id);
    }

    private void remove(int id) throws Exception {
        Slot s = slots.remove(id);
        if (s == null) return;
        if (root != null) root.removeView(s.view);
        host.deleteAppWidgetId(id);
        latest.remove(id);
        save();
        relayout();
        out.accept(new JSONObject().put("t", "dwremoved").put("id", id));
        if (slots.isEmpty()) teardown();
    }

    /** A finger tap at a fraction of the widget, delivered to the widget's own views like a touch on a home screen. */
    private void tap(int id, double fx, double fy) {
        Slot s = slots.get(id);
        if (s == null || fx < 0 || fx > 1 || fy < 0 || fy > 1) return;
        float x = (float) (fx * s.w), y = (float) (fy * s.h);
        long t = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0);
        s.view.dispatchTouchEvent(down);
        down.recycle();
        main.postDelayed(() -> {
            MotionEvent up = MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0);
            s.view.dispatchTouchEvent(up);
            up.recycle();
            Log.i(TAG, "tap " + id + " at " + Math.round(x) + "," + Math.round(y));
        }, 60);
    }

    private void sendList() throws Exception {
        JSONArray ids = new JSONArray();
        for (Slot s : slots.values()) ids.put(new JSONObject().put("id", s.id).put("w", s.w).put("h", s.h));
        out.accept(new JSONObject().put("t", "dwlist").put("widgets", ids));
        for (JSONObject pic : latestPictures()) out.accept(pic);
    }

    private void error(String op, String why) {
        try {
            out.accept(new JSONObject().put("t", "dwerror").put("op", op).put("why", why));
        } catch (Exception ignored) {
        }
        Log.w(TAG, op + ": " + why);
    }

    // ---- hosting (main thread)

    private void place(int id, AppWidgetProviderInfo info) {
        if (!ensureDisplay()) return;
        int wdp = info.targetCellWidth > 0 ? info.targetCellWidth * 96 : Math.max(px2dp(info.minWidth), 180);
        int hdp = info.targetCellHeight > 0 ? info.targetCellHeight * 100 : Math.max(px2dp(info.minHeight), 110);
        int w = Math.min(dp(wdp), W), h = Math.min(dp(hdp), H / 2);
        AppWidgetHostView v = host.createView(root.getContext(), id, info);
        try {
            v.updateAppWidgetSize(new Bundle(), Collections.singletonList(new SizeF(px2dp(w), px2dp(h))));
        } catch (Exception e) {
            Log.w(TAG, "size: " + e);
        }
        slots.put(id, new Slot(id, v, w, h));
        root.addView(v, new FrameLayout.LayoutParams(w, h));
        relayout();
    }

    /** One column, top to bottom, with a gap between widgets so a cut never takes in a neighbour. */
    private void relayout() {
        Map<Integer, int[]> r = new LinkedHashMap<>();
        int y = 0;
        for (Slot s : slots.values()) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) s.view.getLayoutParams();
            lp.leftMargin = 0;
            lp.topMargin = y;
            s.view.setLayoutParams(lp);
            r.put(s.id, new int[]{0, y, s.w, s.h});
            y += s.h + GAP;
        }
        rects = r;
    }

    private boolean ensureDisplay() {
        if (pres != null) return true;
        try {
            imgThread = new HandlerThread("gb-deskwidgets-img");
            imgThread.start();
            img = new Handler(imgThread.getLooper());
            reader = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(this::onImage, img);
            DisplayManager dm = ctx.getSystemService(DisplayManager.class);
            vd = dm.createVirtualDisplay("gbos-desk-widgets", W, H, dpi, reader.getSurface(),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
            pres = new Presentation(ctx, vd.getDisplay());
            Window win = pres.getWindow();
            if (win != null) {
                win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                win.setFormat(PixelFormat.TRANSLUCENT);
            }
            root = new FrameLayout(pres.getContext());
            root.setBackgroundColor(Color.TRANSPARENT);
            pres.setContentView(root);
            pres.show();
            host.startListening();
            Log.i(TAG, "display up: " + W + "x" + H + " @" + dpi);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "display: " + e);
            error("display", String.valueOf(e));
            teardown();
            return false;
        }
    }

    private void teardown() {
        try { host.stopListening(); } catch (Exception ignored) { }
        if (pres != null) {
            try { pres.dismiss(); } catch (Exception ignored) { }
        }
        if (vd != null) vd.release();
        if (reader != null) reader.close();
        if (imgThread != null) imgThread.quitSafely();
        pres = null;
        vd = null;
        reader = null;
        imgThread = null;
        img = null;
        root = null;
        if (!slots.isEmpty()) slots.clear();
        rects = Collections.emptyMap();
    }

    // ---- pictures (image thread)

    private void onImage(ImageReader r) {
        Image im;
        try {
            im = r.acquireLatestImage();
        } catch (Exception e) {
            return;
        }
        if (im == null) return;
        Bitmap full;
        try {
            Image.Plane p = im.getPlanes()[0];
            ByteBuffer buf = p.getBuffer();
            int stridePx = p.getRowStride() / p.getPixelStride();
            full = Bitmap.createBitmap(stridePx, H, Bitmap.Config.ARGB_8888);
            if (buf.remaining() < full.getByteCount()) {     // the last row may come without its padding
                ByteBuffer padded = ByteBuffer.allocate(full.getByteCount());
                padded.put(buf);
                padded.rewind();
                buf = padded;
            }
            full.copyPixelsFromBuffer(buf);
        } catch (Exception e) {
            Log.w(TAG, "frame: " + e);
            return;
        } finally {
            im.close();
        }
        long now = SystemClock.uptimeMillis();
        for (Map.Entry<Integer, int[]> e : rects.entrySet()) {
            int[] rc = e.getValue();
            if (rc[1] + rc[3] > H) continue;
            Bitmap cut = Bitmap.createBitmap(full, rc[0], rc[1], rc[2], rc[3]);
            Bitmap prev = lastSent.get(e.getKey());
            if (prev != null && prev.sameAs(cut)) {
                dirty.remove(e.getKey());
                continue;
            }
            dirty.put(e.getKey(), cut);
            Long at = lastSentAt.get(e.getKey());
            long wait = at == null ? 0 : at + MIN_INTERVAL_MS - now;
            if (wait <= 0) flush(e.getKey());
            else img.postDelayed(() -> flush(e.getKey()), wait);
        }
        full.recycle();
    }

    private void flush(int id) {
        Bitmap b = dirty.remove(id);
        if (b == null || !rects.containsKey(id)) return;
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, png);
        lastSent.put(id, b);
        lastSentAt.put(id, SystemClock.uptimeMillis());
        try {
            JSONObject o = new JSONObject().put("t", "dwidget").put("id", id).put("w", b.getWidth())
                    .put("h", b.getHeight()).put("png", Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP));
            latest.put(id, o);
            out.accept(o);
        } catch (Exception e) {
            Log.w(TAG, "send " + id + ": " + e);
        }
    }

    // ---- saved placement

    private List<int[]> loadSaved() {
        List<int[]> r = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs().getString(KEY, "[]"));
            for (int i = 0; i < a.length(); i++) r.add(new int[]{a.getJSONObject(i).getInt("id")});
        } catch (Exception e) {
            Log.w(TAG, "load: " + e);
        }
        return r;
    }

    private void save() throws Exception {
        JSONArray a = new JSONArray();
        for (Slot s : slots.values()) a.put(new JSONObject().put("id", s.id));
        prefs().edit().putString(KEY, a.toString()).apply();
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private int dp(int v) {
        return Math.round(v * dpi / 160f);
    }

    private int px2dp(int px) {
        return Math.round(px * 160f / dpi);
    }
}
