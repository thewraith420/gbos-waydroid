package com.gbos.cast;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.app.Presentation;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.util.SizeF;
import android.view.Display;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Phone widgets for the PC's own desktop. Each widget lives in a window on its own private virtual display, sized to
 * it, that only this app can see (so it is attached, ticks and loads its lists like on a home screen, while the phone's
 * screen is left alone). Whenever that display changes, its picture is sent as a PNG to the PC the widget belongs to:
 * {"t":"dwidget","id":N,"w":px,"h":px,"png":base64}, at most one per widget per second.
 *
 * Each widget belongs to the paired PC that added it (by its certificate fingerprint), like a widget on one home
 * screen: only that PC gets its pictures and its list entry, and only that PC may tap, scroll, resize or remove it.
 * Another PC adds its own copy, with its own size. Widgets without a PC (placed by GBOS Cast 1.33 and older, or whose
 * PC was unpaired) show on every PC until one sends a "dwctl": they become that PC's, and the others get a fresh
 * "dwlist" without them. A PC also gets its "dwlist" each time it connects, so it drops pictures that are not its own.
 *
 * The PCs send {"t":"dwctl","op":...}: "providers" (answered with "dwproviders"), "add" with "provider"
 * ("package/class"), "remove" with "id", "tap" with "id" and "x"/"y" as fractions of the widget, "scroll" with "id",
 * "x"/"y" and "dy" in mouse-wheel notches (positive: further down the list), "resize" with "id" and "cw"/"ch", the new
 * size in home-screen cells, and "list" (answered with "dwlist" and the latest picture of each of that PC's widgets).
 * For a few seconds after a tap, scroll or resize, pictures are sent up to four times a second.
 *
 * For the PC's "Add widget" picker, "previews" with "providers" (a list of "package/class") draws each one's preview,
 * like a launcher's widget picker shows it, and sends them one at a time:
 * {"t":"dwpreview","provider":...,"v":...,"w":px,"h":px,"png":base64}, without "png" when it has none to show. "v" is
 * the provider's "v" in "dwproviders" (GBOS Cast 1.39 and newer), which changes when its app is updated or the phone's
 * look does (dark mode, wallpaper colours), so a PC can keep the previews it has and ask only for new ones.
 *
 * Resizing works like on a home screen: the widget is told its new size and lays itself out again, so a bigger one can
 * show more (not just the same thing larger). The size is kept within what the widget allows; afterwards the PC gets a
 * fresh "dwlist", whose entries carry each widget's "cw"/"ch" and its limits "mincw"/"maxcw"/"minch"/"maxch".
 *
 * A tap that would open an app: Android refuses activities on our private display, so the launch is held under a
 * one-time token and the PC that tapped gets {"t":"dwopen","pkg":...,"key":"dw|pkg|token"}. It opens a phone window
 * for that app the way it opens a clicked notification, and OpenNotifActivity, started inside that window, fires the
 * held launch there (launchPending).
 *
 * A widget that asks for its settings when added (a configure activity) is bound, then opened the same way with the
 * key "dws|pkg|token": OpenNotifActivity starts WidgetSetupActivity in that phone window, which shows the widget's own
 * settings screen (configure). Done places the widget, Back drops it (setupDone); either way the PC that added it
 * gets {"t":"dwsetup","pkg":...,"ok":bool} so it can close a window it opened only for this.
 *
 * At most MAX_WIDGETS widgets in all (every PC's together). Phone Desktop's widgets are a separate host (0x6b05).
 */
final class DeskWidgets {
    private static final String TAG = "GBDeskWidgets";
    private static final int HOST_ID = 0x6b06;
    private static final String PREFS = "desk_widgets", KEY = "widgets_v1";
    private static final int W = 1440;                      // the widest a widget gets, in pixels
    private static final int MAX_WIDGETS = 16;              // each has two picture buffers of its size on the phone
    private static final int MAX_COLS = 5, MAX_ROWS = 6;     // a phone home screen's grid, at most
    private static final int SPACING_DP = 16;                // between home-screen cells
    private static final String TOO_MANY = "the phone already shows " + MAX_WIDGETS
            + " widgets on your PCs: remove one first";
    private static final long MIN_INTERVAL_MS = 1000;
    private static final long FAST_INTERVAL_MS = 250;   // just after a tap or scroll, so the PC sees the result soon
    private static final long FAST_FOR_MS = 3000;
    private static final long TAP_REPLY_MS = 1500;      // a tap's click runs within this; its app opens on that PC
    private static final long PENDING_MS = 60_000;      // a held launch waits this long for its phone window
    private static final long SETUP_MS = 10 * 60_000;   // an unfinished widget setup is dropped after this
    private static final String DWM_PREFIX = "64776d6f76650000";
    private static final long WATCH_POLL_MS = 75;
    private static final long WATCH_TOTAL_MS = 1500;
    static final int REQ_SETUP = 1;
    private static final int PREVIEW_MAX_W = 480, PREVIEW_MAX_H = 400;   // previews are scaled down to fit this
    private static final long PREVIEW_GAP_MS = 30;     // between two previews, so the phone stays smooth meanwhile
    private static final int MAX_PREVIEW_JOBS = 400;
    private static final int PREVIEW_STYLE = 2;        // raise when previews are drawn differently: PCs ask again

    /** Launches held for a phone window, by token. Shared with OpenNotifActivity (same process). */
    private static final Map<String, Launch> PENDING = new HashMap<>();
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Widgets waiting for their settings screen, by token. Shared with WidgetSetupActivity (same process). */
    private static final Map<String, Setup> SETUPS = new HashMap<>();

    private static final class Setup {
        final DeskWidgets owner;
        final int id;
        final AppWidgetProviderInfo info;
        final String provider, pkg, pc;
        final Consumer<JSONObject> reply;

        Setup(DeskWidgets owner, int id, AppWidgetProviderInfo info, String provider, String pkg, String pc,
                Consumer<JSONObject> reply) {
            this.owner = owner;
            this.id = id;
            this.info = info;
            this.provider = provider;
            this.pkg = pkg;
            this.pc = pc;
            this.reply = reply;
        }
    }

    private static final class Launch {
        final PendingIntent pi;
        final Intent fillIn;
        final long at;

        Launch(PendingIntent pi, Intent fillIn, long at) {
            this.pi = pi;
            this.fillIn = fillIn;
            this.at = at;
        }
    }

    private final Context ctx;
    /** One home-screen cell, in dp. */
    private final int cellW, cellH;
    /** (PC fingerprint, message): to that paired PC only ("": to every connected PC). */
    private final BiConsumer<String, JSONObject> toPc;
    /** The fingerprints of the PCs connected now. */
    private final Supplier<Collection<String>> connectedPcs;
    /** Main thread: the PC whose request is being handled, for errors. */
    private Consumer<JSONObject> current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AppWidgetHost host;
    private final AppWidgetManager awm;
    private final int dpi;

    /** Touched on the main thread only. */
    private final Map<Integer, Slot> slots = new LinkedHashMap<>();
    private boolean listening;
    /** Every widget's pictures are read on this thread (made with the first widget). */
    private HandlerThread imgThread;
    private Handler img;
    /** Main thread: the PC whose tap is being delivered, until tapReplyUntil. */
    private Consumer<JSONObject> tapReply;
    private long tapReplyUntil;
    private final AtomicLong tapGen = new AtomicLong();
    private volatile CompletableFuture<String> preTapD0;
    private volatile long preTapGen = -1;

    /** Until when pictures go out at FAST_INTERVAL_MS (set on the main thread, read on the image thread). */
    private volatile long fastUntil;
    /** Read on the image thread: each placed widget's PC and size. Replaced whole when they change (noteLive). */
    private volatile Map<Integer, Live> live = Collections.emptyMap();

    private static final class Live {
        final String pc;
        final int w, h;

        Live(String pc, int w, int h) {
            this.pc = pc;
            this.w = w;
            this.h = h;
        }
    }
    /** Image thread only. */
    private final Map<Integer, Bitmap> lastSent = new HashMap<>();
    private final Map<Integer, Long> lastSentAt = new HashMap<>();
    private final Map<Integer, Bitmap> dirty = new HashMap<>();
    /** That PC ("": every PC) is locked: its widgets' newest pictures stay in `dirty` until release(). */
    private final Predicate<String> nobodyLooking;
    /** The newest PNG per widget, for "list" and new PCs. */
    private final Map<Integer, JSONObject> latest = Collections.synchronizedMap(new HashMap<>());

    /** A placed widget (main thread). */
    private static final class Slot {
        final int id;
        final AppWidgetProviderInfo info;
        String pc;              // the PC it belongs to (certificate fingerprint; "" = none yet)
        int cw, ch;             // its size in home-screen cells
        int w, h;               // and in pixels
        // while shown: its own display, the reader of that display's pictures, and the view in a presentation there
        VirtualDisplay vd;
        ImageReader reader;
        Presentation pres;
        AppWidgetHostView view;

        Slot(int id, AppWidgetProviderInfo info, String pc) {
            this.id = id;
            this.info = info;
            this.pc = pc;
        }
    }

    DeskWidgets(Context ctx, BiConsumer<String, JSONObject> toPc, Supplier<Collection<String>> connectedPcs,
                Predicate<String> nobodyLooking) {
        this.ctx = ctx;
        this.nobodyLooking = nobodyLooking;
        this.toPc = toPc;
        this.connectedPcs = connectedPcs;
        this.host = new AppWidgetHost(ctx.getApplicationContext(), HOST_ID);
        this.awm = AppWidgetManager.getInstance(ctx);
        this.dpi = ctx.getResources().getDisplayMetrics().densityDpi;
        // One home-screen cell with its spacing, from the phone's screen like a launcher's grid: 5 columns inside the
        // side margins, rows about an eighth of the height. On a Pixel 7 a full-width widget 3 rows tall comes out at
        // about 439 x 389 dp, against 440 x 382 on its own launcher.
        int shortDp = 400, longDp = 860;
        try {
            Display.Mode mode = ctx.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getMode();
            shortDp = px2dp(Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight()));
            longDp = px2dp(Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight()));
        } catch (Exception e) {
            Log.w(TAG, "screen size: " + e);
        }
        this.cellW = Math.max(70, Math.round((shortDp - 32) / 5f));
        this.cellH = Math.max(80, Math.round(longDp / 8f));
    }

    void start() {
        main.post(() -> {
            List<JSONObject> saved = loadSaved();
            List<Integer> keep = new ArrayList<>();
            for (JSONObject s : saved) keep.add(s.optInt("id"));
            synchronized (SETUPS) {
                for (Setup st : SETUPS.values()) keep.add(st.id);     // its settings screen may still be open
            }
            try {
                int[] all = host.getAppWidgetIds();
                if (all != null) for (int id : all) if (!keep.contains(id)) host.deleteAppWidgetId(id);
            } catch (Exception e) {
                Log.w(TAG, "cleanup: " + e);
            }
            List<Slot> found = new ArrayList<>();
            for (JSONObject s : saved) {
                int id = s.optInt("id");
                AppWidgetProviderInfo info = awm.getAppWidgetInfo(id);
                if (info != null) found.add(sized(new Slot(id, info, s.optString("pc")), s.optInt("cw"), s.optInt("ch")));
            }
            java.util.Set<String> paired = pairedPcs();
            for (Slot s : found) {
                if (!paired.contains(s.pc)) s.pc = "";      // its PC was unpaired
                attach(s);
            }
        });
    }

    void stop() {
        main.post(this::teardown);
    }

    /** One "dwctl" from the paired PC `pc` (certificate fingerprint); `reply` reaches only that PC. */
    void handle(JSONObject m, String pc, Consumer<JSONObject> reply) {
        String op = m.optString("op");
        main.post(() -> {
            current = reply;
            try {
                adoptOrphans(pc);
                int id = m.optInt("id", -1);
                if ("providers".equals(op)) {
                    sendProviders(reply);
                } else if ("add".equals(op)) {
                    add(m.optString("provider"), pc, reply);
                } else if ("list".equals(op)) {
                    sendList(pc, true);
                } else if ("previews".equals(op)) {
                    queuePreviews(m.optJSONArray("providers"), pc);
                } else if (!ownedBy(id, pc)) {
                    Log.w(TAG, "dwctl " + op + ": widget " + id + " is not that PC's");
                } else if ("remove".equals(op)) {
                    remove(id, reply);
                } else if ("tap".equals(op)) {
                    tap(id, m.optDouble("x", -1), m.optDouble("y", -1), reply);
                } else if ("scroll".equals(op)) {
                    scroll(id, m.optDouble("x", -1), m.optDouble("y", -1), m.optDouble("dy", 0));
                } else if ("resize".equals(op)) {
                    resize(id, m.optInt("cw", 0), m.optInt("ch", 0));
                }
            } catch (Exception e) {
                Log.w(TAG, "dwctl " + op + ": " + e);
                error(op, String.valueOf(e.getMessage()));
            } finally {
                current = null;
            }
        });
    }

    private boolean ownedBy(int id, String pc) {
        Slot s = slots.get(id);
        return s != null && s.pc.equals(pc);
    }

    private java.util.Set<String> pairedPcs() {
        return Link.pins(ctx.getSharedPreferences(Link.PREFS, Context.MODE_PRIVATE));
    }

    /** Widgets with no PC, or whose PC is no longer paired, become `pc`'s; the other PCs are told they are gone. */
    private void adoptOrphans(String pc) throws Exception {
        java.util.Set<String> paired = pairedPcs();
        boolean changed = false;
        for (Slot s : slots.values()) {
            if (s.pc.isEmpty() || !paired.contains(s.pc)) {
                s.pc = pc;
                changed = true;
            }
        }
        if (!changed) return;
        noteLive();
        save();
        Log.i(TAG, "widgets without a PC now belong to the PC that asked");
        for (String other : new java.util.HashSet<>(connectedPcs.get())) {
            if (!other.isEmpty() && !other.equals(pc)) sendList(other, false);
        }
    }

    /** A PC just connected: its widget list, so it drops pictures it should not show (its pictures follow). */
    void connected(String pc) {
        if (pc.isEmpty()) return;
        release();                      // pictures held for it before the link dropped
        main.post(() -> {
            try {
                sendList(pc, false);
            } catch (Exception e) {
                Log.w(TAG, "list for a new PC: " + e);
            }
        });
    }

    /** Its own widgets, and those of no PC yet. */
    private static boolean shownOn(String owner, String pc) {
        return owner == null || owner.isEmpty() || owner.equals(pc);
    }

    /** Main thread: publish each placed widget's PC and size for the image thread. */
    private void noteLive() {
        Map<Integer, Live> m = new HashMap<>();
        for (Slot s : slots.values()) m.put(s.id, new Live(s.pc, s.w, s.h));
        live = m;
    }

    /** The newest picture of each of `pc`'s widgets, for that PC just connected. */
    List<JSONObject> latestPictures(String pc) {
        Map<Integer, Live> o = live;
        List<JSONObject> r = new ArrayList<>();
        synchronized (latest) {
            for (Map.Entry<Integer, JSONObject> e : latest.entrySet()) {
                Live l = o.get(e.getKey());
                if (l != null && shownOn(l.pc, pc)) r.add(e.getValue());
            }
        }
        return r;
    }

    // ---- commands (main thread)

    private void sendProviders(Consumer<JSONObject> reply) throws Exception {
        JSONArray list = new JSONArray();
        String look = previewLook();
        Map<String, String> versions = new HashMap<>();
        for (AppWidgetProviderInfo info : awm.getInstalledProviders()) {
            boolean optional = (info.widgetFeatures & AppWidgetProviderInfo.WIDGET_FEATURE_CONFIGURATION_OPTIONAL) != 0;
            // "cw"/"ch": the size it is placed at (GBOS Cast 1.38 and older sent 0 x 0 unless the widget names one)
            Slot size = sized(new Slot(-1, info, ""), 0, 0);
            list.put(new JSONObject()
                    .put("provider", info.provider.flattenToShortString())
                    .put("label", String.valueOf(info.loadLabel(ctx.getPackageManager())))
                    .put("cw", size.cw).put("ch", size.ch)
                    .put("minw", px2dp(info.minWidth)).put("minh", px2dp(info.minHeight))
                    .put("setup", info.configure != null && !optional)
                    .put("v", previewVersion(info.provider.getPackageName(), versions, look)));
        }
        reply.accept(new JSONObject().put("t", "dwproviders").put("list", list));
    }

    // ---- previews for the PC's "Add widget" picker (main thread, unless said otherwise)

    /** A preview to draw, and the PCs that asked for it. */
    private static final class PreviewJob {
        final AppWidgetProviderInfo info;
        final String v;
        final java.util.Set<String> pcs = new java.util.HashSet<>();

        PreviewJob(AppWidgetProviderInfo info, String v) {
            this.info = info;
            this.v = v;
        }
    }

    private final Map<String, PreviewJob> previewJobs = new LinkedHashMap<>();
    private final Runnable nextPreview = this::nextPreview;
    private boolean previewing;
    private int previewsDrawn;
    /** Main thread: what the last drawPreview drew from, and how many of the batch came from each. */
    private String previewFrom;
    private final Map<String, Integer> previewsFrom = new java.util.TreeMap<>();
    private long previewsSince;
    /** The previews are compressed and sent on this thread (made with the first request). */
    private HandlerThread previewThread;
    private Handler previewOut;
    /** While previews are being drawn: a window on a tiny private display that they are drawn in (previewStage). */
    private VirtualDisplay stageVd;
    private ImageReader stageReader;
    private Presentation stage;
    private FrameLayout stageRoot;

    /** "v" of a provider's preview: changes with its app's last update and with the phone's look (previewLook). */
    private String previewVersion(String pkg, Map<String, String> byPkg, String look) {
        String v = byPkg.get(pkg);
        if (v == null) {
            long t = 0;
            try {
                t = ctx.getPackageManager().getPackageInfo(pkg, 0).lastUpdateTime;
            } catch (Exception ignored) {
            }
            v = Long.toString(t, 36) + "." + look;
            byPkg.put(pkg, v);
        }
        return v;
    }

    /** What every preview depends on besides its app: dark mode, the wallpaper's colours, density and grid. */
    private String previewLook() {
        int night = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        int a1 = 0, a2 = 0;
        try {
            a1 = ctx.getColor(android.R.color.system_accent1_500);
            a2 = ctx.getColor(android.R.color.system_accent2_500);
        } catch (Exception ignored) {
        }
        return Integer.toString(java.util.Objects.hash(PREVIEW_STYLE, night, a1, a2, dpi, cellW, cellH) & 0x7fffffff, 36);
    }

    /** "previews": draws each listed provider's preview, one at a time, for `pc` ("dwpreview"). */
    private void queuePreviews(JSONArray list, String pc) {
        if (list == null || list.length() == 0) return;
        Map<String, AppWidgetProviderInfo> installed = new HashMap<>();
        for (AppWidgetProviderInfo i : awm.getInstalledProviders()) installed.put(i.provider.flattenToShortString(), i);
        String look = previewLook();
        Map<String, String> versions = new HashMap<>();
        for (int i = 0; i < list.length(); i++) {
            String provider = list.optString(i, "");
            AppWidgetProviderInfo info = installed.get(provider);
            if (info == null) continue;
            PreviewJob job = previewJobs.get(provider);
            if (job == null) {
                if (previewJobs.size() >= MAX_PREVIEW_JOBS) break;
                job = new PreviewJob(info, previewVersion(info.provider.getPackageName(), versions, look));
                previewJobs.put(provider, job);
            }
            job.pcs.add(pc);
        }
        if (previewing || previewJobs.isEmpty()) return;
        if (previewThread == null) {
            previewThread = new HandlerThread("gb-deskwidgets-preview");
            previewThread.start();
            previewOut = new Handler(previewThread.getLooper());
        }
        previewing = true;
        previewsDrawn = 0;
        previewsFrom.clear();
        previewsSince = SystemClock.uptimeMillis();
        main.post(nextPreview);
    }

    private void nextPreview() {
        Iterator<Map.Entry<String, PreviewJob>> it = previewJobs.entrySet().iterator();
        if (!it.hasNext() || previewOut == null) {
            if (previewing) {
                Log.i(TAG, "drew " + previewsDrawn + " widget previews in "
                        + (SystemClock.uptimeMillis() - previewsSince) + " ms " + previewsFrom);
            }
            previewing = false;
            closeStage();
            return;
        }
        Map.Entry<String, PreviewJob> e = it.next();
        it.remove();
        final String provider = e.getKey();
        final PreviewJob job = e.getValue();
        Bitmap b = null;
        previewFrom = "none";
        try {
            b = drawPreview(job.info);
        } catch (Throwable t) {         // the widget app's own layout runs here, and its preview image may be huge
            Log.w(TAG, "preview of " + provider + ": " + t);
            previewFrom = "failed";
        }
        if (b != null) previewsDrawn++;
        previewsFrom.merge(previewFrom, 1, Integer::sum);
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "preview of " + provider + ": " + previewFrom + (b != null ? " " + b.getWidth() + "x"
                    + b.getHeight() : "") + (job.info.previewImage != 0 ? " (has an image)" : ""));
        }
        final Bitmap pic = b;
        previewOut.post(() -> sendPreview(provider, job, pic));
        main.postDelayed(nextPreview, PREVIEW_GAP_MS);
    }

    /**
     * The preview a launcher's widget picker shows, drawn at the widget's default size on this phone: its generated
     * preview (Android 15 and newer), else its preview layout, else its preview image; null if it has none. Scaled
     * down to fit PREVIEW_MAX_W x PREVIEW_MAX_H.
     */
    private Bitmap drawPreview(AppWidgetProviderInfo info) {
        Slot size = sized(new Slot(-1, info, ""), 0, 0);
        RemoteViews rv = null;
        String from = "generated";
        if ((info.generatedPreviewCategories & AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) != 0) {
            try {
                rv = awm.getWidgetPreview(info.provider, info.getProfile(),
                        AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN);
            } catch (Exception e) {
                Log.w(TAG, "generated preview of " + info.provider.flattenToShortString() + ": " + e);
            }
        }
        if (rv == null && info.previewLayout != 0) {
            rv = new RemoteViews(info.provider.getPackageName(), info.previewLayout);
            from = "layout";
        }
        if (rv != null) {
            Bitmap b = drawRemoteViews(info, rv, size.w, size.h);
            if (b != null) {
                previewFrom = from;
                return b;
            }
        }
        Drawable d = info.loadPreviewImage(ctx, dpi);
        if (d == null) return null;
        previewFrom = "image";
        int w = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : size.w;
        int h = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : size.h;
        float k = fitScale(w, h);
        int bw = Math.max(1, Math.round(w * k)), bh = Math.max(1, Math.round(h * k));
        Bitmap b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        d.setBounds(0, 0, bw, bh);
        d.draw(new Canvas(b));
        return b;
    }

    private static float fitScale(int w, int h) {
        return Math.min(1f, Math.min(PREVIEW_MAX_W / (float) w, PREVIEW_MAX_H / (float) h));
    }

    /**
     * Lays the preview out in a widget host view w x h pixels, the way Launcher3's picker does (a host view without a
     * widget id), and draws it scaled down. Null if the widget's layout could not be shown.
     *
     * The view is in a window while it is drawn (previewStage): clocks and timers set their time only once they are
     * in one, and drawn without one, Clock's widgets came out as empty shapes (2026-12-20). An analog clock face still
     * comes out wrong (Clock's: a dark bar with one hand, also drawn with the GPU), so a widget with one shows its
     * preview image instead when it has one (null here).
     */
    private Bitmap drawRemoteViews(AppWidgetProviderInfo info, RemoteViews rv, int w, int h) {
        final boolean[] failed = {false};
        FrameLayout root = previewStage();
        AppWidgetHostView v = new AppWidgetHostView(root != null ? root.getContext() : ctx) {
            @Override
            protected View getErrorView() {
                failed[0] = true;
                return super.getErrorView();
            }
        };
        v.setAppWidget(-1, info);
        if (root != null) root.addView(v, new FrameLayout.LayoutParams(w, h));
        try {
            v.updateAppWidget(rv);
            // a preview with a layout per size picks one in onLayout, once it knows its size
            v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            v.layout(0, 0, w, h);
            if (failed[0] || v.getChildCount() == 0) return null;
            if (info.previewImage != 0 && contains(v, android.widget.AnalogClock.class)) return null;
            float k = fitScale(w, h);
            int bw = Math.max(1, Math.round(w * k)), bh = Math.max(1, Math.round(h * k));
            Bitmap b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.scale(bw / (float) w, bh / (float) h);
            v.draw(c);
            return b;
        } finally {
            if (root != null) root.removeView(v);
        }
    }

    private static boolean contains(View v, Class<?> kind) {
        if (kind.isInstance(v)) return true;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) if (contains(g.getChildAt(i), kind)) return true;
        }
        return false;
    }

    /**
     * The window previews are drawn in: on a private display of its own, 64 px square (the previews are drawn into
     * bitmaps, not shown, so the display's pictures are dropped), kept while a batch of previews is drawn. Null if it
     * could not be made: previews are then drawn without a window.
     */
    private FrameLayout previewStage() {
        if (stageRoot != null) return stageRoot;
        try {
            stageReader = ImageReader.newInstance(64, 64, PixelFormat.RGBA_8888, 2);
            stageReader.setOnImageAvailableListener(r -> {
                try (Image i = r.acquireLatestImage()) {
                    // dropped
                } catch (Exception ignored) {
                }
            }, previewOut);
            stageVd = ctx.getSystemService(DisplayManager.class).createVirtualDisplay("gbos-desk-widget-previews",
                    64, 64, dpi, stageReader.getSurface(), DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
            stage = new Presentation(ctx, stageVd.getDisplay());
            stageRoot = new FrameLayout(stage.getContext());
            stage.setContentView(stageRoot);
            stage.show();
        } catch (Exception e) {
            Log.w(TAG, "preview window: " + e);
            closeStage();
        }
        return stageRoot;
    }

    private void closeStage() {
        if (stage != null) {
            try { stage.dismiss(); } catch (Exception ignored) { }
        }
        if (stageVd != null) stageVd.release();
        if (stageReader != null) stageReader.close();
        stage = null;
        stageVd = null;
        stageReader = null;
        stageRoot = null;
    }

    /** Preview thread: one "dwpreview" to each PC that asked, without "png" when the widget has no preview. */
    private void sendPreview(String provider, PreviewJob job, Bitmap b) {
        try {
            JSONObject o = new JSONObject().put("t", "dwpreview").put("provider", provider).put("v", job.v);
            if (b != null) {
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                b.compress(Bitmap.CompressFormat.PNG, 100, png);
                o.put("w", b.getWidth()).put("h", b.getHeight())
                        .put("png", Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP));
                b.recycle();
            }
            for (String pc : job.pcs) toPc.accept(pc, o);
        } catch (Exception e) {
            Log.w(TAG, "send preview of " + provider + ": " + e);
        }
    }

    private void add(String provider, String pc, Consumer<JSONObject> reply) throws Exception {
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
        boolean needsSetup = info.configure != null && !optional;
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
        if (needsSetup) {
            beginSetup(id, info, provider, pc, reply);
            return;
        }
        if (!place(id, info, pc)) {
            host.deleteAppWidgetId(id);
            return;
        }
        save();
        reply.accept(new JSONObject().put("t", "dwadded").put("id", id).put("provider", provider));
        Log.i(TAG, "added " + provider + " as " + id);
    }

    /** Main thread: ask the PC that added it to open a phone window for the widget's settings screen. */
    private void beginSetup(int id, AppWidgetProviderInfo info, String provider, String pc,
            Consumer<JSONObject> reply) throws Exception {
        String pkg = info.configure.getPackageName();
        String token = newToken();
        Setup st = new Setup(this, id, info, provider, pkg, pc, reply);
        synchronized (SETUPS) {
            SETUPS.put(token, st);
        }
        reply.accept(new JSONObject().put("t", "dwopen").put("pkg", pkg).put("key", "dws|" + pkg + "|" + token));
        main.postDelayed(() -> {
            boolean expired;
            synchronized (SETUPS) {
                expired = SETUPS.remove(token, st);
            }
            if (expired) finishSetup(st, false);
        }, SETUP_MS);
        Log.i(TAG, "widget " + id + " (" + provider + ") opens its settings in a phone window");
    }

    /** From WidgetSetupActivity, in the phone window: show the widget's settings screen (false: unknown token). */
    static boolean configure(String token, Activity from) {
        Setup st;
        synchronized (SETUPS) {
            st = SETUPS.get(token);
        }
        if (st == null) return false;
        try {
            st.owner.host.startAppWidgetConfigureActivityForResult(from, st.id, 0, REQ_SETUP, null);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "configure " + st.id + ": " + e);
            setupDone(token, false);
            return false;
        }
    }

    /** The settings screen closed: Done (ok) places the widget, anything else drops it. */
    static void setupDone(String token, boolean ok) {
        Setup st;
        synchronized (SETUPS) {
            st = SETUPS.remove(token);
        }
        if (st != null) st.owner.main.post(() -> st.owner.finishSetup(st, ok));
    }

    /** Main thread. */
    private void finishSetup(Setup st, boolean ok) {
        current = st.reply;
        try {
            boolean placed = ok && place(st.id, st.info, st.pc);
            if (placed) {
                save();
                st.reply.accept(new JSONObject().put("t", "dwadded").put("id", st.id).put("provider", st.provider));
                Log.i(TAG, "added " + st.provider + " as " + st.id + " after its settings");
            } else {
                host.deleteAppWidgetId(st.id);
                if (!ok) Log.i(TAG, "widget " + st.id + " dropped: its settings were not finished");
            }
            st.reply.accept(new JSONObject().put("t", "dwsetup").put("pkg", st.pkg).put("ok", placed));
        } catch (Exception e) {
            Log.w(TAG, "setup " + st.id + ": " + e);
        } finally {
            current = null;
        }
    }

    private static String newToken() {
        byte[] b = new byte[16];
        for (;;) {
            RANDOM.nextBytes(b);
            StringBuilder t = new StringBuilder();
            for (byte x : b) t.append(String.format("%02x", x));
            String s = t.toString();
            if (!s.startsWith(DWM_PREFIX)) return s;
        }
    }

    private void remove(int id, Consumer<JSONObject> reply) throws Exception {
        Slot s = slots.remove(id);
        if (s == null) return;
        detach(s);
        host.deleteAppWidgetId(id);
        latest.remove(id);
        noteLive();
        Handler h = img;
        if (h != null) {
            h.post(() -> {                              // its last pictures, kept on the image thread
                lastSent.remove(id);
                lastSentAt.remove(id);
                dirty.remove(id);
            });
        }
        save();
        reply.accept(new JSONObject().put("t", "dwremoved").put("id", id));
        if (slots.isEmpty()) teardown();
    }

    /** A finger tap at a fraction of the widget, delivered to the widget's own views like a touch on a home screen. */
    private void tap(int id, double fx, double fy, Consumer<JSONObject> reply) {
        Slot s = slots.get(id);
        if (s == null || s.view == null || fx < 0 || fx > 1 || fy < 0 || fy > 1) return;
        AppWidgetHostView v = s.view;
        float x = (float) (fx * s.w), y = (float) (fy * s.h);
        long t = SystemClock.uptimeMillis();
        tapReply = reply;
        tapReplyUntil = t + TAP_REPLY_MS;
        fastUntil = t + FAST_FOR_MS;
        final long gen = tapGen.incrementAndGet();
        final CompletableFuture<String> snap = new CompletableFuture<>();
        preTapD0 = snap;
        preTapGen = gen;
        Thread snapThread = new Thread(() -> snap.complete(CastControl.helperD0Top(ctx)), "gb-dw-snap-" + gen);
        snapThread.setDaemon(true);
        snapThread.start();
        MotionEvent down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0);
        v.dispatchTouchEvent(down);
        down.recycle();
        main.postDelayed(() -> {
            MotionEvent up = MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0);
            v.dispatchTouchEvent(up);
            up.recycle();
            Log.i(TAG, "tap " + id + " at " + Math.round(x) + "," + Math.round(y));
        }, 60);
    }

    /** Mouse-wheel notches at a fraction of the widget: lists (and anything else that scrolls) move like on a PC. */
    private void scroll(int id, double fx, double fy, double dy) {
        Slot s = slots.get(id);
        if (s == null || s.view == null || fx < 0 || fx > 1 || fy < 0 || fy > 1 || dy == 0 || Double.isNaN(dy)) return;
        long t = SystemClock.uptimeMillis();
        fastUntil = t + FAST_FOR_MS;
        MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
        pp[0].id = 0;
        pp[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
        pc[0].x = (float) (fx * s.w);
        pc[0].y = (float) (fy * s.h);
        pc[0].setAxisValue(MotionEvent.AXIS_VSCROLL, (float) -Math.max(-10, Math.min(10, dy)));   // wheel down < 0
        MotionEvent e = MotionEvent.obtain(t, t, MotionEvent.ACTION_SCROLL, 1, pp, pc, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_MOUSE, 0);
        s.view.dispatchGenericMotionEvent(e);
        e.recycle();
    }

    /** A new size in cells: the widget lays itself out again for it, like when resized on a home screen. */
    private void resize(int id, int cw, int ch) throws Exception {
        Slot s = slots.get(id);
        if (s == null) return;
        int[] lim = limits(s.info, s.cw, s.ch);
        cw = Math.max(lim[0], Math.min(lim[1], cw));
        ch = Math.max(lim[2], Math.min(lim[3], ch));
        if (cw != s.cw || ch != s.ch) {
            sized(s, cw, ch);
            detach(s);                      // a presentation cannot follow a resized display: a new one, the new size
            fastUntil = SystemClock.uptimeMillis() + FAST_FOR_MS;
            if (!attach(s)) {
                slots.remove(id);
                noteLive();
                sendList(s.pc, false);
                return;
            }
            save();
            Log.i(TAG, "widget " + id + " resized to " + s.cw + "x" + s.ch + " cells");
        }
        sendList(s.pc, false);
    }

    /** `pc`'s widgets (and their latest pictures), to that PC. */
    private void sendList(String pc, boolean pictures) throws Exception {
        JSONArray ids = new JSONArray();
        for (Slot s : slots.values()) {
            if (!shownOn(s.pc, pc)) continue;
            int[] lim = limits(s.info, s.cw, s.ch);
            ids.put(new JSONObject().put("id", s.id).put("w", s.w).put("h", s.h).put("cw", s.cw).put("ch", s.ch)
                    .put("mincw", lim[0]).put("maxcw", lim[1]).put("minch", lim[2]).put("maxch", lim[3]));
        }
        toPc.accept(pc, new JSONObject().put("t", "dwlist").put("widgets", ids));
        if (pictures) for (JSONObject pic : latestPictures(pc)) toPc.accept(pc, pic);
    }

    /** To the PC whose request is being handled (only logged when there is none). */
    private void error(String op, String why) {
        Consumer<JSONObject> to = current;
        if (to != null) {
            try {
                to.accept(new JSONObject().put("t", "dwerror").put("op", op).put("why", why));
            } catch (Exception ignored) {
            }
        }
        Log.w(TAG, op + ": " + why);
    }

    // ---- hosting (main thread)

    /** A new widget at its default size (false: not placed; the PC has been told why). */
    private boolean place(int id, AppWidgetProviderInfo info, String pc) {
        if (slots.size() >= MAX_WIDGETS) {
            error("add", TOO_MANY);
            return false;
        }
        return attach(sized(new Slot(id, info, pc), 0, 0));
    }

    /**
     * Shows the widget on a private display of its own, exactly its size, in a presentation there; its pictures are
     * read on the image thread (onImage). False if that failed (the PC that asked has been told).
     */
    private boolean attach(Slot s) {
        try {
            if (imgThread == null) {
                imgThread = new HandlerThread("gb-deskwidgets-img");
                imgThread.start();
                img = new Handler(imgThread.getLooper());
            }
            if (!listening) {
                host.startListening();
                listening = true;
            }
            final int id = s.id;
            s.reader = ImageReader.newInstance(s.w, s.h, PixelFormat.RGBA_8888, 2);
            s.reader.setOnImageAvailableListener(r -> onImage(id, r), img);
            s.vd = ctx.getSystemService(DisplayManager.class).createVirtualDisplay("gbos-desk-widget-" + id, s.w, s.h,
                    dpi, s.reader.getSurface(), DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
            s.pres = new Presentation(ctx, s.vd.getDisplay());
            Window win = s.pres.getWindow();
            if (win != null) {
                win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                win.setFormat(PixelFormat.TRANSLUCENT);
            }
            FrameLayout root = new FrameLayout(s.pres.getContext());
            root.setBackgroundColor(Color.TRANSPARENT);
            s.view = host.createView(new LaunchCatcher(root.getContext()), id, s.info);
            tellSize(s);
            root.addView(s.view, new FrameLayout.LayoutParams(s.w, s.h));
            s.pres.setContentView(root);
            s.pres.show();
            slots.put(id, s);
            noteLive();
            Log.i(TAG, "widget " + id + " shown at " + s.w + "x" + s.h + " @" + dpi + " (cell " + cellW + "x" + cellH
                    + " dp)");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "display for widget " + s.id + ": " + e);
            error("display", String.valueOf(e));
            detach(s);
            return false;
        }
    }

    /** Takes the widget's display down; the widget itself stays bound (remove deletes it). */
    private void detach(Slot s) {
        if (s.pres != null) {
            try { s.pres.dismiss(); } catch (Exception ignored) { }
        }
        if (s.vd != null) s.vd.release();
        if (s.reader != null) s.reader.close();     // a picture being read now fails, which onImage allows for
        s.pres = null;
        s.vd = null;
        s.reader = null;
        s.view = null;
    }

    /** Tells the widget the size it has, so it picks the layout for it. */
    private void tellSize(Slot s) {
        try {
            s.view.updateAppWidgetSize(new Bundle(),
                    Collections.singletonList(new SizeF(px2dp(s.w), px2dp(s.h))));
        } catch (Exception e) {
            Log.w(TAG, "size: " + e);
        }
    }

    /** Sets the slot to cw x ch cells (0: the widget's own default), kept within what the widget allows. */
    private Slot sized(Slot s, int cw, int ch) {
        AppWidgetProviderInfo info = s.info;
        if (cw <= 0) {
            cw = info.targetCellWidth > 0 ? info.targetCellWidth
                    : cellsFor(Math.max(px2dp(info.minWidth), 180), cellW);
        }
        if (ch <= 0) {
            ch = info.targetCellHeight > 0 ? info.targetCellHeight
                    : cellsFor(Math.max(px2dp(info.minHeight), 110), cellH);
        }
        cw = Math.max(1, Math.min(maxCellsWide(), cw));
        ch = Math.max(1, Math.min(MAX_ROWS, ch));
        s.cw = cw;
        s.ch = ch;
        // whole cells, like a launcher: the widget gets all of them, even a little past its own maximum size
        s.w = Math.min(dp(cw * cellW - SPACING_DP), W);
        s.h = dp(ch * cellH - SPACING_DP);
        return s;
    }

    /**
     * {mincw, maxcw, minch, maxch}: how far the widget lets itself be resized, in cells, from its resize mode and
     * minimum and maximum resize sizes, rounded up to whole cells like a launcher does. The current size (cw x ch)
     * always stays within them.
     */
    private int[] limits(AppWidgetProviderInfo info, int cw, int ch) {
        boolean rx = (info.resizeMode & AppWidgetProviderInfo.RESIZE_HORIZONTAL) != 0;
        boolean ry = (info.resizeMode & AppWidgetProviderInfo.RESIZE_VERTICAL) != 0;
        int minw = cw, maxw = cw, minh = ch, maxh = ch;
        if (rx) {
            minw = cellsFor(px2dp(info.minResizeWidth > 0 ? info.minResizeWidth : info.minWidth), cellW);
            maxw = maxCellsWide();
            if (info.maxResizeWidth > 0) maxw = Math.min(maxw, cellsFor(px2dp(info.maxResizeWidth), cellW));
        }
        if (ry) {
            minh = cellsFor(px2dp(info.minResizeHeight > 0 ? info.minResizeHeight : info.minHeight), cellH);
            maxh = MAX_ROWS;
            if (info.maxResizeHeight > 0) maxh = Math.min(maxh, cellsFor(px2dp(info.maxResizeHeight), cellH));
        }
        return new int[]{Math.min(minw, cw), Math.max(maxw, cw), Math.min(minh, ch), Math.max(maxh, ch)};
    }

    /** The fewest cells that hold `sizeDp` (a few dp over still counts as fitting). */
    private static int cellsFor(int sizeDp, int cellDp) {
        return Math.max(1, (int) Math.ceil((sizeDp + SPACING_DP - 4) / (double) cellDp));     // as Launcher3 counts
    }

    private int maxCellsWide() {
        return Math.max(1, Math.min(MAX_COLS, px2dp(W) / cellW));
    }

    private void teardown() {
        for (Slot s : slots.values()) detach(s);
        slots.clear();
        noteLive();
        if (listening) {
            try { host.stopListening(); } catch (Exception ignored) { }
            listening = false;
        }
        if (imgThread != null) {
            imgThread.quitSafely();
            try {
                imgThread.join(500);    // its maps are reused by the next image thread
            } catch (InterruptedException ignored) {
            }
        }
        imgThread = null;
        img = null;
        main.removeCallbacks(nextPreview);
        previewJobs.clear();
        previewing = false;
        closeStage();
        if (previewThread != null) previewThread.quitSafely();
        previewThread = null;
        previewOut = null;
    }

    // ---- taps that open an app

    /**
     * The widgets' context. A widget click sends its PendingIntent with the clicked view's context, which passes it on
     * to this one: an activity goes to a phone window on the PC that tapped (see openOnPc); anything else (a broadcast
     * or service: refresh, toggles, list paging) is sent as usual.
     */
    private final class LaunchCatcher extends ContextWrapper {
        LaunchCatcher(Context base) {
            super(base);
        }

        @Override
        public void startIntentSender(IntentSender sender, Intent fillIn, int flagsMask, int flagsValues,
                int extraFlags) throws IntentSender.SendIntentException {
            startIntentSender(sender, fillIn, flagsMask, flagsValues, extraFlags, null);
        }

        @Override
        public void startIntentSender(IntentSender sender, Intent fillIn, int flagsMask, int flagsValues,
                int extraFlags, Bundle options) throws IntentSender.SendIntentException {
            PendingIntent pi = asPendingIntent(sender);
            if (pi != null && pi.isActivity() && openOnPc(pi, fillIn)) return;
            Consumer<JSONObject> watchReply = null;
            CompletableFuture<String> watchSnap = null;
            long watchGen = -1;
            if (pi != null && !pi.isActivity() && tapReply != null && SystemClock.uptimeMillis() <= tapReplyUntil) {
                watchReply = tapReply;
                tapReply = null;
                watchSnap = preTapD0;
                watchGen = preTapGen;
            }
            super.startIntentSender(sender, fillIn, flagsMask, flagsValues, extraFlags, options);
            if (watchReply != null) watchBroadcastLaunch(watchReply, watchSnap, watchGen);
        }
    }

    private static final class D0Top {
        final int tid, atype;
        final String pkg, comp;
        final long lastActive;

        D0Top(int tid, int atype, String pkg, String comp, long lastActive) {
            this.tid = tid;
            this.atype = atype;
            this.pkg = pkg;
            this.comp = comp;
            this.lastActive = lastActive;
        }

        static D0Top parse(String line) {
            if (line == null || !line.startsWith("d0top ")) return null;
            String[] p = line.split(" ", 6);
            if (p.length != 6) return null;
            try {
                return new D0Top(Integer.parseInt(p[1]), Integer.parseInt(p[2]), p[3], p[4], Long.parseLong(p[5]));
            } catch (NumberFormatException e) {
                return null;
            }
        }

        static boolean isHomeOrSystem(String pkg) {
            return "android".equals(pkg) || "com.android.systemui".equals(pkg) || "com.gbos.cast".equals(pkg)
                    || "com.google.android.apps.nexuslauncher".equals(pkg) || "com.android.launcher3".equals(pkg);
        }
    }

    /**
     * A non-Activity PendingIntent (e.g. a BroadcastReceiver widget trampoline) ran on Display 0 after a tap: watch
     * briefly for a newly opened standard task there so the tapping PC opens an Offstage window and moves it over.
     */
    private void watchBroadcastLaunch(Consumer<JSONObject> reply, CompletableFuture<String> snap, long gen) {
        Thread t = new Thread(() -> {
            String before = null;
            try {
                if (snap != null) before = snap.get(150, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
            }
            if (before == null || "d0top err".equals(before)) return;
            D0Top beforeTop = D0Top.parse(before);
            for (long elapsed = 0; elapsed < WATCH_TOTAL_MS; elapsed += WATCH_POLL_MS) {
                try {
                    Thread.sleep(WATCH_POLL_MS);
                } catch (InterruptedException e) {
                    return;
                }
                if (tapGen.get() != gen) return;
                String curLine = CastControl.helperD0Top(ctx);
                if (curLine == null || curLine.equals(before)) continue;
                D0Top cur = D0Top.parse(curLine);
                if (cur == null || cur.tid <= 0 || cur.atype != 1) continue;
                if (!cur.pkg.matches("[A-Za-z0-9._]{1,256}") || D0Top.isHomeOrSystem(cur.pkg)) continue;
                boolean changed = (beforeTop == null) || (cur.tid != beforeTop.tid)
                        || !cur.comp.equals(beforeTop.comp) || (cur.lastActive > beforeTop.lastActive);
                if (!changed) continue;
                String token = String.format(Locale.US, DWM_PREFIX + "%016x", cur.tid & 0xffffffffL);
                try {
                    reply.accept(new JSONObject().put("t", "dwopen").put("pkg", cur.pkg)
                            .put("key", "dw|" + cur.pkg + "|" + token));
                    Log.i(TAG, "widget broadcast opened " + cur.pkg + " (task " + cur.tid
                            + ") on display 0 -> opening on PC");
                } catch (Exception ignored) {
                }
                return;
            }
        }, "gb-dw-watch-" + gen);
        t.setDaemon(true);
        t.start();
    }

    /** The same sender as a PendingIntent (both travel as the one binder), to ask what it starts. */
    private static PendingIntent asPendingIntent(IntentSender sender) {
        if (sender == null) return null;
        Parcel p = Parcel.obtain();
        try {
            sender.writeToParcel(p, 0);
            p.setDataPosition(0);
            return PendingIntent.readPendingIntentOrNullFromParcel(p);
        } catch (Exception e) {
            return null;
        } finally {
            p.recycle();
        }
    }

    /** Main thread, inside a tap's click: hold the launch and ask the PC that tapped to open a phone window for it. */
    private boolean openOnPc(PendingIntent pi, Intent fillIn) {
        Consumer<JSONObject> reply = tapReply;
        if (reply == null || SystemClock.uptimeMillis() > tapReplyUntil) return false;
        tapReply = null;                                // one tap opens one window
        String pkg = pi.getCreatorPackage();
        if (pkg == null || !pkg.matches("[A-Za-z0-9._]{1,256}")) return false;
        String token = newToken();
        long now = SystemClock.uptimeMillis();
        synchronized (PENDING) {
            PENDING.values().removeIf(l -> now - l.at > PENDING_MS);
            PENDING.put(token, new Launch(pi, fillIn == null ? null : new Intent(fillIn), now));
        }
        try {
            reply.accept(new JSONObject().put("t", "dwopen").put("pkg", pkg).put("key", "dw|" + pkg + "|" + token));
        } catch (Exception e) {
            return false;
        }
        Log.i(TAG, "tap opens " + pkg + " in a phone window");
        return true;
    }

    /**
     * Fire a held launch from `from` (OpenNotifActivity, resumed in the phone window the PC opened for it), so the app
     * opens in that window. False if the token is unknown or too old.
     */
    static boolean launchPending(String token, Activity from) {
        Launch l;
        synchronized (PENDING) {
            l = PENDING.remove(token);
        }
        if (l == null || SystemClock.uptimeMillis() - l.at > PENDING_MS) return false;
        ActivityOptions o = ActivityOptions.makeBasic();
        o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
        Display d = from.getDisplay();
        if (d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY) o.setLaunchDisplayId(d.getDisplayId());
        try {
            l.pi.send(from, 0, l.fillIn, null, null, null, o.toBundle());
            Log.i(TAG, "opened a widget's app on display " + (d != null ? d.getDisplayId() : -1));
            return true;
        } catch (PendingIntent.CanceledException e) {
            Log.w(TAG, "widget launch: " + e);
            return false;
        }
    }

    // ---- pictures (image thread)

    /** One widget's display changed: send its picture if it differs from the last one sent (rate-limited). */
    private void onImage(int id, ImageReader r) {
        Image im;
        try {
            im = r.acquireLatestImage();
        } catch (Exception e) {
            return;                                     // its reader was just closed (widget resized or removed)
        }
        if (im == null) return;
        Bitmap pic;
        try {
            Live l = live.get(id);
            if (l == null || im.getWidth() != l.w || im.getHeight() != l.h) return;   // from before a resize
            Image.Plane p = im.getPlanes()[0];
            ByteBuffer buf = p.getBuffer();
            int stridePx = p.getRowStride() / p.getPixelStride();
            Bitmap full = Bitmap.createBitmap(stridePx, im.getHeight(), Bitmap.Config.ARGB_8888);
            if (buf.remaining() < full.getByteCount()) {     // the last row may come without its padding
                ByteBuffer padded = ByteBuffer.allocate(full.getByteCount());
                padded.put(buf);
                padded.rewind();
                buf = padded;
            }
            full.copyPixelsFromBuffer(buf);
            if (stridePx == l.w) {
                pic = full;
            } else {
                pic = Bitmap.createBitmap(full, 0, 0, l.w, l.h);
                full.recycle();
            }
        } catch (Exception e) {
            Log.w(TAG, "frame " + id + ": " + e);
            return;
        } finally {
            im.close();
        }
        Bitmap prev = lastSent.get(id);
        if (prev != null && prev.sameAs(pic)) {
            dirty.remove(id);
            return;
        }
        dirty.put(id, pic);
        long now = SystemClock.uptimeMillis();
        Long at = lastSentAt.get(id);
        long wait = at == null ? 0 : at + (now < fastUntil ? FAST_INTERVAL_MS : MIN_INTERVAL_MS) - now;
        if (wait <= 0) flush(id);
        else img.postDelayed(() -> flush(id), wait);
    }

    /** A PC was unlocked: send what was held back for it. */
    void release() {
        Handler h = img;
        if (h != null) h.post(() -> {
            for (Integer id : new ArrayList<>(dirty.keySet())) flush(id);
        });
    }

    private void flush(int id) {
        Live l = live.get(id);
        if (l != null && nobodyLooking.test(l.pc)) return;      // the clock alone is about 50 KB a minute
        Bitmap b = dirty.remove(id);
        if (b == null || l == null) return;
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, png);
        lastSent.put(id, b);
        lastSentAt.put(id, SystemClock.uptimeMillis());
        try {
            JSONObject o = new JSONObject().put("t", "dwidget").put("id", id).put("w", b.getWidth())
                    .put("h", b.getHeight()).put("png", Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP));
            latest.put(id, o);
            toPc.accept(l.pc, o);                       // "": a widget of no PC yet goes to every PC
        } catch (Exception e) {
            Log.w(TAG, "send " + id + ": " + e);
        }
    }

    // ---- saved placement

    /** Each placed widget: {"id", "cw", "ch", "pc"} (cells 0 or missing: its default size; "pc" missing: none). */
    private List<JSONObject> loadSaved() {
        List<JSONObject> r = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs().getString(KEY, "[]"));
            for (int i = 0; i < a.length(); i++) r.add(a.getJSONObject(i));
        } catch (Exception e) {
            Log.w(TAG, "load: " + e);
        }
        return r;
    }

    private void save() throws Exception {
        JSONArray a = new JSONArray();
        for (Slot s : slots.values()) {
            a.put(new JSONObject().put("id", s.id).put("cw", s.cw).put("ch", s.ch).put("pc", s.pc));
        }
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
