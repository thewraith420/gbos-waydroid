package com.gbos.cast;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.StatusBarNotification;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The Offstage Phone Desktop workspace:
 * - Persistent 40dp top panel (All Apps, Open Windows, live clickable/minimizable running-window chips,
 *   + Widget, Customize, Notifications/Battery/Clock pill) visible above maximized windows.
 * - Full-workspace 2D desktop grid with direct 1-finger click-and-drag icons/folders (drop app onto folder to merge).
 * - Direct draggable + two-finger-tap/long-press 4-edge resizable widgets (DesktopWidgets).
 * - Dark-glass popovers and modal sheets everywhere (zero legacy light AlertDialogs).
 */
public class DesktopHomeActivity extends Activity {
    private static final String TAG = "GBDesktopHome";
    private static final String PREFS = "desktop_workspace";
    private static final String KEY_LAYOUT = "layout_v1";
    private static final String KEY_SEED_CACHE = "phone_seed_cache";
    private static final String SEED_FILE = "/data/local/tmp/gb-launcher-seed.json";

    private static final Map<String, Bitmap> ICON_CACHE = new ConcurrentHashMap<>();
    private static final ExecutorService HELPER_IO = Executors.newSingleThreadExecutor();
    private static final ExecutorService SHEET_IO = Executors.newFixedThreadPool(2);
    private static volatile DesktopHomeActivity activeInstance;
    private static int windowsOpened;

    static final class AppOption {
        final String pkg, label;
        AppOption(String pkg, String label) { this.pkg = pkg; this.label = label; }
    }

    private static final class DesktopItem {
        final boolean isFolder;
        String title;
        String pkg;
        int col = -1;
        int row = -1;
        final List<String> pkgs = new ArrayList<>();

        static DesktopItem app(String pkg) {
            DesktopItem d = new DesktopItem(false);
            d.pkg = pkg;
            return d;
        }

        static DesktopItem folder(String title, List<String> pkgs) {
            DesktopItem d = new DesktopItem(true);
            d.title = (title == null || title.trim().isEmpty()) ? "Folder" : title.trim();
            if (pkgs != null) d.pkgs.addAll(pkgs);
            return d;
        }

        private DesktopItem(boolean isFolder) {
            this.isFolder = isFolder;
        }
    }

    private static final class TileBox extends LinearLayout {
        TileBox(Context ctx) {
            super(ctx);
            setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            return true;
        }
    }

    private FrameLayout root;
    private LinearLayout mainCol;
    private FrameLayout workspaceCanvas;
    private View dropHighlightView;
    private FrameLayout widgetLayer;
    private FrameLayout modalLayer;
    private LinearLayout taskChipsRow;
    private TextView notifBtn;
    private FrameLayout folderOverlay;
    private DesktopWidgets widgets;

    private final List<DesktopItem> items = new ArrayList<>();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private DesktopItem openFolder;
    private String lastTasksJson = "";
    private boolean pollingStarted;

    private int gridCols = 10, gridRows = 7;
    private float cellW = 100f, cellH = 100f;
    private int lastCanvasW = -1, lastCanvasH = -1;

    private final Runnable pollTasksRunnable = new Runnable() {
        @Override
        public void run() {
            if (!pollingStarted || isFinishing() || isDestroyed()) return;
            refreshRunningTasksAsync();
            uiHandler.postDelayed(this, 1500);
        }
    };

    private final Runnable pollStatusRunnable = new Runnable() {
        @Override
        public void run() {
            if (!pollingStarted || isFinishing() || isDestroyed()) return;
            updateNotifButton();
            uiHandler.postDelayed(this, 15_000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);
        activeInstance = this;

        root = new FrameLayout(this);
        mainCol = new LinearLayout(this);
        mainCol.setOrientation(LinearLayout.VERTICAL);
        mainCol.setPadding(dp(14), dp(10), dp(14), dp(12));
        root.addView(mainCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mainCol.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            // The status bar and taskbar report their real height (35px and 71px at 202dpi); a Phone Desktop made
            // without them (VirtualScreen.systemDesktop in the helper) reports none and gets the space back.
            systemBars = sys.top > 0 || sys.bottom > 0;
            int top = Math.max(sys.top + dp(2), dp(10));
            int bottom = Math.max(sys.bottom + dp(2), dp(12));
            v.setPadding(dp(14), top, dp(14), bottom);
            return insets;
        });

        mainCol.addView(buildTopPanel());

        workspaceCanvas = new FrameLayout(this);
        workspaceCanvas.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        dropHighlightView = new View(this);
        dropHighlightView.setVisibility(View.GONE);
        workspaceCanvas.addView(dropHighlightView);
        attachCanvasTouch(workspaceCanvas);
        workspaceCanvas.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int nw = r - l, nh = b - t;
            if (nw > 0 && nh > 0 && (nw != lastCanvasW || nh != lastCanvasH)) {
                workspaceCanvas.post(this::renderGrid);
            }
        });
        mainCol.addView(workspaceCanvas);

        widgetLayer = new FrameLayout(this);
        root.addView(widgetLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        modalLayer = new FrameLayout(this);
        root.addView(modalLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        cacheSeedExtra(getIntent());
        loadOrSeedLayout();
        renderGrid();
        widgets = new DesktopWidgets(this, widgetLayer, modalLayer);
        widgets.restore();
    }

    private View buildTopPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.HORIZONTAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable pbg = new GradientDrawable();
        pbg.setCornerRadius(dp(14));
        pbg.setColor(0xCC171922);
        pbg.setStroke(dp(1), 0x38FFFFFF);
        panel.setBackground(pbg);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        plp.bottomMargin = dp(8);
        panel.setLayoutParams(plp);

        TextView appsBtn = panelPill("⁘ Apps", 0xFF2E5BCE, v -> openAppsDrawer());
        panel.addView(appsBtn);

        TextView winBtn = panelPill("▢ Windows", 0xFF282C3A, v -> openRecentsOverlay());
        ((LinearLayout.LayoutParams) winBtn.getLayoutParams()).leftMargin = dp(6);
        panel.addView(winBtn);

        HorizontalScrollView chipsScroll = new HorizontalScrollView(this);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        cslp.leftMargin = dp(8);
        cslp.rightMargin = dp(8);
        chipsScroll.setLayoutParams(cslp);
        taskChipsRow = new LinearLayout(this);
        taskChipsRow.setOrientation(LinearLayout.HORIZONTAL);
        taskChipsRow.setGravity(Gravity.CENTER_VERTICAL);
        chipsScroll.addView(taskChipsRow, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        panel.addView(chipsScroll);

        TextView widgetBtn = panelPill("+ Widget", 0xFF282C3A, v -> widgets.showPicker());
        ((LinearLayout.LayoutParams) widgetBtn.getLayoutParams()).rightMargin = dp(6);
        panel.addView(widgetBtn);

        final TextView customBtn = panelPill("⚙ Customize", 0xFF282C3A, v -> {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            showCustomizeMenu(loc[0], loc[1] + v.getHeight() + dp(6));
        });
        ((LinearLayout.LayoutParams) customBtn.getLayoutParams()).rightMargin = dp(6);
        panel.addView(customBtn);

        notifBtn = panelPill("Notifications", 0xFF282C3A, v -> openShade());
        panel.addView(notifBtn);

        return panel;
    }

    @Override
    protected void onStart() {
        super.onStart();
        activeInstance = this;
        if (widgets != null) widgets.start();
        pollingStarted = true;
        uiHandler.removeCallbacks(pollTasksRunnable);
        uiHandler.removeCallbacks(pollStatusRunnable);
        uiHandler.post(pollTasksRunnable);
        uiHandler.post(pollStatusRunnable);
    }

    @Override
    protected void onStop() {
        super.onStop();
        pollingStarted = false;
        uiHandler.removeCallbacks(pollTasksRunnable);
        uiHandler.removeCallbacks(pollStatusRunnable);
        if (widgets != null) widgets.stop();
    }

    @Override
    protected void onDestroy() {
        if (activeInstance == this) activeInstance = null;
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (widgets != null && widgets.onActivityResult(requestCode, resultCode)) return;
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        cacheSeedExtra(intent);
        refreshRunningTasksAsync();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeInstance = this;
        updateNotifButton();
        loadOrSeedLayout();
        renderGrid();
        refreshRunningTasksAsync();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        lastCanvasW = -1;
        lastCanvasH = -1;
        renderGrid();
        if (openFolder != null) showFolderOverlay(openFolder);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN
                && widgets != null && widgets.hasSelection()
                && !widgets.isTouchInsideSelection(ev.getRawX(), ev.getRawY())) {
            widgets.clearSelection();
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0
                && (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                || event.getKeyCode() == KeyEvent.KEYCODE_ESCAPE)) {
            if (handleDismissKey()) return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if ((keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) && handleDismissKey()) {
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private boolean handleDismissKey() {
        if (closeTopModal()) return true;
        if (widgets != null && widgets.closePickerIfOpen()) return true;
        if (folderOverlay != null) {
            closeFolderOverlay();
            return true;
        }
        return widgets != null && widgets.clearSelection();
    }

    private boolean closeTopModal() {
        if (modalLayer == null) return false;
        int n = modalLayer.getChildCount();
        if (n <= 0) return false;
        View top = modalLayer.getChildAt(n - 1);
        modalLayer.removeView(top);
        if (top == folderOverlay) {
            folderOverlay = null;
            openFolder = null;
        }
        return true;
    }

    private void clearModals() {
        if (modalLayer != null) modalLayer.removeAllViews();
        folderOverlay = null;
        openFolder = null;
        if (widgets != null) widgets.closePickerIfOpen();
    }

    static void notifyLayoutChanged() {
        DesktopHomeActivity inst = activeInstance;
        if (inst == null || inst.isFinishing() || inst.isDestroyed()) return;
        inst.runOnUiThread(() -> {
            inst.loadOrSeedLayout();
            inst.renderGrid();
        });
    }

    private void refreshRunningTasksAsync() {
        final int did = currentDisplayId();
        HELPER_IO.execute(() -> {
            String rep = CastControl.helperDesktop(getApplicationContext(), "desktop tasks " + did);
            if (rep == null || !rep.startsWith("desktop tasks ")) return;
            final String json = rep.substring("desktop tasks ".length()).trim();
            if (json.equals(lastTasksJson)) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                lastTasksJson = json;
                renderTaskChips(json);
            });
        });
    }

    private void renderTaskChips(String json) {
        if (taskChipsRow == null) return;
        taskChipsRow.removeAllViews();
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                final int id = o.optInt("id", -1);
                final String pkg = o.optString("pkg", "");
                final boolean vis = o.optBoolean("visible", true);
                final boolean top = o.optBoolean("top", false);
                if (id < 0 || pkg.isEmpty()) continue;

                LinearLayout chip = new LinearLayout(this);
                chip.setOrientation(LinearLayout.HORIZONTAL);
                chip.setGravity(Gravity.CENTER_VERTICAL);
                chip.setPadding(dp(8), dp(4), dp(10), dp(4));
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(10));
                bg.setColor(top ? 0xE6263A66 : (vis ? 0xCC282C3A : 0x8820232E));
                bg.setStroke(dp(1), top ? 0xFF5C8AFF : (vis ? 0x38FFFFFF : 0x22FFFFFF));
                chip.setBackground(bg);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(28));
                clp.rightMargin = dp(6);
                chip.setLayoutParams(clp);

                ImageView iv = new ImageView(this);
                Bitmap bmp = loadAppBitmap(this, pkg);
                if (bmp != null) iv.setImageBitmap(bmp);
                else iv.setImageResource(android.R.drawable.sym_def_app_icon);
                iv.setAlpha(vis ? 1f : 0.65f);
                chip.addView(iv, new LinearLayout.LayoutParams(dp(18), dp(18)));

                TextView tv = new TextView(this);
                String lbl = loadAppLabel(this, pkg);
                if (lbl.length() > 16) lbl = lbl.substring(0, 15) + "…";
                tv.setText(lbl);
                tv.setTextColor(vis ? Color.WHITE : 0xFF9EA4B3);
                tv.setTextSize(11);
                tv.setTypeface(Typeface.create("sans-serif-medium", top ? Typeface.BOLD : Typeface.NORMAL));
                tv.setSingleLine(true);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tlp.leftMargin = dp(6);
                chip.addView(tv, tlp);

                chip.setOnTouchListener((v, e) -> {
                    if (e.getActionMasked() == MotionEvent.ACTION_DOWN
                            && (e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) {
                        showTaskChipMenu(id, pkg, vis, e.getRawX(), e.getRawY());
                        return true;
                    }
                    return false;
                });
                chip.setOnClickListener(v -> {
                    final int did = currentDisplayId();
                    HELPER_IO.execute(() -> {
                        CastControl.helperDesktop(getApplicationContext(), "desktop toggle " + did + " " + id);
                        try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                        refreshRunningTasksAsync();
                    });
                });
                chip.setOnLongClickListener(v -> {
                    int[] loc = new int[2];
                    v.getLocationOnScreen(loc);
                    showTaskChipMenu(id, pkg, vis, loc[0], loc[1] + v.getHeight() + dp(4));
                    return true;
                });
                taskChipsRow.addView(chip);
            }
        } catch (Exception ignored) {}
    }

    private void showTaskChipMenu(final int taskId, final String pkg, final boolean vis, float rawX, float rawY) {
        final int did = currentDisplayId();
        showContextPopover(rawX, rawY, loadAppLabel(this, pkg),
                new String[]{vis ? "Focus" : "Restore", "Minimize", "Close Window"},
                new Runnable[]{
                        () -> runTaskCmd("desktop focus " + did + " " + taskId),
                        () -> runTaskCmd("desktop minimize " + did + " " + taskId),
                        () -> runTaskCmd("desktop close " + did + " " + taskId)
                });
    }

    private void runTaskCmd(final String cmd) {
        HELPER_IO.execute(() -> {
            CastControl.helperDesktop(getApplicationContext(), cmd);
            try { Thread.sleep(80); } catch (InterruptedException ignored) {}
            refreshRunningTasksAsync();
        });
    }

    private void cacheSeedExtra(Intent intent) {
        if (intent == null) return;
        String b64 = intent.getStringExtra("seed_b64");
        if (b64 == null || b64.isEmpty()) return;
        try {
            String json = new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8);
            if (!json.trim().isEmpty()) {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(KEY_SEED_CACHE, json).apply();
            }
        } catch (Exception e) {
            Log.w(TAG, "seed_b64 decode failed: " + e);
        }
    }

    private String readSeedJson() {
        try {
            File f = new File(SEED_FILE);
            if (f.exists() && f.canRead() && f.length() > 0 && f.length() < 128_000) {
                try (FileInputStream fis = new FileInputStream(f)) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = fis.read(buf)) > 0) bo.write(buf, 0, n);
                    String s = bo.toString(StandardCharsets.UTF_8.name());
                    if (!s.trim().isEmpty()) return s;
                }
            }
        } catch (Exception ignored) {}
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_SEED_CACHE, null);
    }

    private void loadOrSeedLayout() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        String saved = sp.getString(KEY_LAYOUT, null);
        if (saved != null && parseLayoutJson(saved, false)) return;
        importFromPhoneSeed(true);
    }

    private boolean parseLayoutJson(String jsonStr, boolean filterInstalled) {
        try {
            JSONObject rootObj = new JSONObject(jsonStr);
            JSONArray arr = rootObj.optJSONArray("items");
            if (arr == null) return false;
            PackageManager pm = getPackageManager();
            List<DesktopItem> parsed = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String type = o.optString("type");
                DesktopItem di = null;
                if ("folder".equals(type)) {
                    JSONArray pa = o.optJSONArray("pkgs");
                    List<String> list = new ArrayList<>();
                    if (pa != null) {
                        for (int j = 0; j < pa.length(); j++) {
                            String pkg = pa.optString(j);
                            if (pkg.isEmpty() || "com.gbos.cast".equals(pkg)) continue;
                            if (!filterInstalled || isLaunchable(pm, pkg)) list.add(pkg);
                        }
                    }
                    if (!list.isEmpty()) di = DesktopItem.folder(o.optString("title"), list);
                } else if ("app".equals(type)) {
                    String pkg = o.optString("pkg");
                    if (pkg.isEmpty() || "com.gbos.cast".equals(pkg)) continue;
                    if (!filterInstalled || isLaunchable(pm, pkg)) di = DesktopItem.app(pkg);
                }
                if (di != null) {
                    di.col = o.optInt("col", -1);
                    di.row = o.optInt("row", -1);
                    parsed.add(di);
                }
            }
            if (parsed.isEmpty()) return false;
            items.clear();
            items.addAll(parsed);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "parseLayoutJson failed: " + e);
            return false;
        }
    }

    private void importFromPhoneSeed(boolean saveAfter) {
        String seed = readSeedJson();
        if (seed != null && parseLayoutJson(seed, true)) {
            if (saveAfter) saveLayout();
            return;
        }
        items.clear();
        List<AppOption> all = installedApps();
        int cap = Math.min(20, all.size());
        for (int i = 0; i < cap; i++) items.add(DesktopItem.app(all.get(i).pkg));
        if (saveAfter && !items.isEmpty()) saveLayout();
    }

    private void saveLayout() {
        saveLayoutList(this, items);
    }

    private static void saveLayoutList(Context ctx, List<DesktopItem> list) {
        try {
            JSONArray arr = new JSONArray();
            for (DesktopItem it : list) {
                JSONObject o = new JSONObject();
                if (it.isFolder) {
                    o.put("type", "folder");
                    o.put("title", it.title);
                    JSONArray pa = new JSONArray();
                    for (String p : it.pkgs) pa.put(p);
                    o.put("pkgs", pa);
                } else {
                    o.put("type", "app");
                    o.put("pkg", it.pkg);
                }
                if (it.col >= 0 && it.row >= 0) {
                    o.put("col", it.col);
                    o.put("row", it.row);
                }
                arr.put(o);
            }
            String s = new JSONObject().put("items", arr).toString();
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_LAYOUT, s).apply();
        } catch (Exception e) {
            Log.w(TAG, "saveLayout failed: " + e);
        }
    }

    static boolean isPinnedApp(Context ctx, String pkg) {
        String saved = ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_LAYOUT, null);
        if (saved == null) return false;
        try {
            JSONArray arr = new JSONObject(saved).optJSONArray("items");
            if (arr == null) return false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && "app".equals(o.optString("type")) && pkg.equals(o.optString("pkg"))) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    static boolean togglePinnedApp(Context ctx, String pkg) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
        String saved = sp.getString(KEY_LAYOUT, null);
        List<DesktopItem> list = new ArrayList<>();
        boolean removed = false;
        if (saved != null) {
            try {
                JSONArray arr = new JSONObject(saved).optJSONArray("items");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String type = o.optString("type");
                        DesktopItem di = null;
                        if ("folder".equals(type)) {
                            JSONArray pa = o.optJSONArray("pkgs");
                            List<String> ps = new ArrayList<>();
                            if (pa != null) for (int j = 0; j < pa.length(); j++) ps.add(pa.optString(j));
                            di = DesktopItem.folder(o.optString("title"), ps);
                        } else if ("app".equals(type)) {
                            String p = o.optString("pkg");
                            if (pkg.equals(p)) removed = true;
                            else if (!p.isEmpty()) di = DesktopItem.app(p);
                        }
                        if (di != null) {
                            di.col = o.optInt("col", -1);
                            di.row = o.optInt("row", -1);
                            list.add(di);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        if (!removed) list.add(DesktopItem.app(pkg));
        saveLayoutList(ctx, list);
        notifyLayoutChanged();
        return !removed;
    }

    private int currentDisplayId() {
        return getDisplay() != null ? getDisplay().getDisplayId() : Display.DEFAULT_DISPLAY;
    }

    private void updateNotifButton() {
        if (notifBtn == null) return;
        int count = 0;
        NotifListener nl = NotifListener.instance;
        if (nl != null) {
            try {
                StatusBarNotification[] all = nl.getActiveNotifications();
                if (all != null) {
                    for (StatusBarNotification sbn : all) {
                        if (sbn == null || sbn.getNotification() == null) continue;
                        if ((sbn.getNotification().flags & android.app.Notification.FLAG_GROUP_SUMMARY) != 0) continue;
                        if (!"com.gbos.cast".equals(sbn.getPackageName())) count++;
                    }
                }
            } catch (Exception ignored) {}
        }
        BatteryManager bm = getSystemService(BatteryManager.class);
        int pct = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
        String now = new SimpleDateFormat("h:mm a", Locale.getDefault()).format(new Date());
        StringBuilder sb = new StringBuilder();
        sb.append(count > 0 ? ("🔔 " + count) : "🔔");
        if (pct >= 0) sb.append("  •  ").append(pct).append("%");
        sb.append("  •  ").append(now);
        notifBtn.setText(sb.toString());
    }

    private void openShade() {
        final int did = currentDisplayId();
        HELPER_IO.execute(() -> {
            if (CastControl.helperDesktop(getApplicationContext(), "desktop shade " + did) == null) {
                runOnUiThread(() -> startOverlayFallback(DesktopShadeActivity.class));
            }
        });
    }

    private void openAppsDrawer() {
        final int did = currentDisplayId();
        HELPER_IO.execute(() -> {
            if (CastControl.helperDesktop(getApplicationContext(), "desktop apps " + did) == null) {
                runOnUiThread(() -> startOverlayFallback(DesktopAppsActivity.class));
            }
        });
    }

    private void openRecentsOverlay() {
        final int did = currentDisplayId();
        HELPER_IO.execute(() -> {
            if (CastControl.helperDesktop(getApplicationContext(), "desktop recents " + did) == null) {
                runOnUiThread(() -> startOverlayFallback(DesktopRecentsActivity.class));
            }
        });
    }

    private void startOverlayFallback(Class<?> cls) {
        Intent i = new Intent(this, cls);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        ActivityOptions ao = ActivityOptions.makeBasic();
        int did = currentDisplayId();
        if (did != Display.DEFAULT_DISPLAY) ao.setLaunchDisplayId(did);
        try { startActivity(i, ao.toBundle()); } catch (Exception ignored) {}
    }

    private void launchApp(String pkg) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) return;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions ao = ActivityOptions.makeBasic();
        int did = currentDisplayId();
        if (did != Display.DEFAULT_DISPLAY) {
            ao.setLaunchDisplayId(did);
            ao.setLaunchBounds(computeNextWindowBounds(this));
        }
        try {
            startActivity(launch, ao.toBundle());
        } catch (Exception e) {
            Log.w(TAG, "launchApp " + pkg + " failed: " + e);
        }
    }

    /** Whether this Desktop has the system's status bar and taskbar (from the insets; until they arrive, assume so). */
    static volatile boolean systemBars = true;

    static Rect computeNextWindowBounds(Context ctx) {
        Rect all;
        try {
            WindowManager wm = ctx.getSystemService(WindowManager.class);
            all = wm.getCurrentWindowMetrics().getBounds();
        } catch (Exception e) {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            all = new Rect(0, 0, dm.widthPixels, dm.heightPixels);
        }
        float dens = ctx.getResources().getDisplayMetrics().density;
        Rect work = new Rect(0, Math.round((systemBars ? 70 : 54) * dens), all.width(),
                all.height() - Math.round((systemBars ? 58 : 0) * dens));
        int gap = Math.round(16 * dens);                // above and below, as in the helper's DesktopWindows.cascaded
        int w = Math.min(Math.round(430 * dens), Math.round(work.width() * 0.6f));
        int h = Math.min(Math.round(work.height() * 0.88f), work.height() - 2 * gap);
        int step = Math.round(40 * dens);
        int span = Math.max(1, Math.min(8, (work.width() - w - Math.round(120 * dens)) / step));
        int k = windowsOpened++ % span;
        int x = work.left + Math.round(120 * dens) + k * step;
        int y = work.top + gap + Math.max(0, Math.min(k * step, work.height() - h - 2 * gap));
        return new Rect(x, y, x + w, Math.min(y + h, work.bottom - gap));
    }

    /** 2D desktop grid placement: keep valid coordinates, clamp displaced ones, seed remaining on left half. */
    private void ensureGridPositions(int cols, int rows) {
        DesktopItem[][] occ = new DesktopItem[cols][rows];
        List<DesktopItem> needPlace = new ArrayList<>();
        for (DesktopItem it : items) {
            if (it.col >= 0 && it.row >= 0) {
                int c = Math.max(0, Math.min(cols - 1, it.col));
                int r = Math.max(0, Math.min(rows - 1, it.row));
                if (occ[c][r] == null) {
                    it.col = c;
                    it.row = r;
                    occ[c][r] = it;
                    continue;
                }
            }
            needPlace.add(it);
        }
        int seedCols = Math.max(4, Math.min(6, cols / 2));
        for (DesktopItem it : needPlace) {
            int fc = -1, fr = -1;
            for (int r = 0; r < rows && fc < 0; r++) {
                for (int c = 0; c < seedCols; c++) {
                    if (occ[c][r] == null) { fc = c; fr = r; break; }
                }
            }
            if (fc < 0) {
                for (int r = 0; r < rows && fc < 0; r++) {
                    for (int c = seedCols; c < cols; c++) {
                        if (occ[c][r] == null) { fc = c; fr = r; break; }
                    }
                }
            }
            if (fc < 0) {
                fc = Math.max(0, Math.min(cols - 1, needPlace.indexOf(it) % cols));
                fr = Math.max(0, Math.min(rows - 1, needPlace.indexOf(it) / cols));
            }
            it.col = fc;
            it.row = fr;
            if (occ[fc][fr] == null) occ[fc][fr] = it;
        }
    }

    private DesktopItem itemAtCell(int col, int row) {
        for (DesktopItem it : items) {
            if (it.col == col && it.row == row) return it;
        }
        return null;
    }

    private void renderGrid() {
        if (workspaceCanvas == null) return;
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int cw = workspaceCanvas.getWidth() > 0 ? workspaceCanvas.getWidth() : Math.max(dp(400), dm.widthPixels - dp(28));
        int ch = workspaceCanvas.getHeight() > 0 ? workspaceCanvas.getHeight() : Math.max(dp(300), dm.heightPixels - dp(134));
        lastCanvasW = cw;
        lastCanvasH = ch;

        float dens = dm.density;
        gridCols = Math.max(6, Math.min(16, Math.round(cw / dens / 96f)));
        gridRows = Math.max(4, Math.min(10, Math.round(ch / dens / 98f)));
        cellW = cw / (float) gridCols;
        cellH = ch / (float) gridRows;

        ensureGridPositions(gridCols, gridRows);

        workspaceCanvas.removeAllViews();
        dropHighlightView.setVisibility(View.GONE);
        workspaceCanvas.addView(dropHighlightView);

        int pad = dp(3);
        int tileW = Math.max(dp(64), Math.round(cellW) - pad * 2);
        int tileH = Math.max(dp(64), Math.round(cellH) - pad * 2);
        for (final DesktopItem item : items) {
            View tile = item.isFolder ? buildFolderTile(item) : buildAppTile(item);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(tileW, tileH);
            lp.leftMargin = Math.round(item.col * cellW) + pad;
            lp.topMargin = Math.round(item.row * cellH) + pad;
            attachTileTouch(tile, item);
            workspaceCanvas.addView(tile, lp);
        }
    }

    private void updateDropHighlight(DesktopItem dragged, int col, int row, boolean show) {
        if (!show || dropHighlightView == null) {
            if (dropHighlightView != null) dropHighlightView.setVisibility(View.GONE);
            return;
        }
        DesktopItem occ = itemAtCell(col, row);
        boolean intoFolder = occ != null && occ != dragged && occ.isFolder && !dragged.isFolder;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(intoFolder ? 0x4436C98E : 0x336EA8FE);
        bg.setStroke(dp(2), intoFolder ? 0xCC5FE8AF : 0xCC8AB4F8);
        dropHighlightView.setBackground(bg);
        int pad = dp(3);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.max(dp(64), Math.round(cellW) - pad * 2),
                Math.max(dp(64), Math.round(cellH) - pad * 2));
        lp.leftMargin = Math.round(col * cellW) + pad;
        lp.topMargin = Math.round(row * cellH) + pad;
        dropHighlightView.setLayoutParams(lp);
        dropHighlightView.setVisibility(View.VISIBLE);
    }

    private void attachTileTouch(final View tile, final DesktopItem item) {
        final int[] canvasOrigin = new int[2];
        final float[] state = new float[2]; // downRawX, downRawY
        final boolean[] flags = new boolean[3]; // dragging, contextOpened, rightConsumed
        final Runnable longPress = () -> {
            flags[1] = true;
            if (item.isFolder) showFolderContextMenu(item, state[0], state[1]);
            else showAppContextMenu(item, state[0], state[1]);
        };

        tile.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    uiHandler.removeCallbacks(longPress);
                    if ((e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) {
                        flags[2] = true;
                        flags[1] = true;
                        if (item.isFolder) showFolderContextMenu(item, e.getRawX(), e.getRawY());
                        else showAppContextMenu(item, e.getRawX(), e.getRawY());
                        return true;
                    }
                    if (tile.getParent() != null) tile.getParent().requestDisallowInterceptTouchEvent(true);
                    flags[0] = false;
                    flags[1] = false;
                    flags[2] = false;
                    state[0] = e.getRawX();
                    state[1] = e.getRawY();
                    workspaceCanvas.getLocationOnScreen(canvasOrigin);
                    uiHandler.postDelayed(longPress, 500);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (flags[2]) return true;
                    float dx = e.getRawX() - state[0];
                    float dy = e.getRawY() - state[1];
                    if (!flags[0] && Math.hypot(dx, dy) > dp(6)) {
                        uiHandler.removeCallbacks(longPress);
                        if (flags[1]) {
                            clearModals();
                            flags[1] = false;
                        }
                        flags[0] = true;
                        tile.bringToFront();
                        tile.setScaleX(1.06f);
                        tile.setScaleY(1.06f);
                        tile.setAlpha(0.92f);
                    }
                    if (flags[0]) {
                        tile.setTranslationX(dx);
                        tile.setTranslationY(dy);
                        float lx = e.getRawX() - canvasOrigin[0];
                        float ly = e.getRawY() - canvasOrigin[1];
                        int hc = Math.max(0, Math.min(gridCols - 1, (int) (lx / cellW)));
                        int hr = Math.max(0, Math.min(gridRows - 1, (int) (ly / cellH)));
                        updateDropHighlight(item, hc, hr, true);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    uiHandler.removeCallbacks(longPress);
                    if (flags[2]) {
                        flags[2] = false;
                        return true;
                    }
                    if (flags[0]) {
                        flags[0] = false;
                        tile.setScaleX(1f);
                        tile.setScaleY(1f);
                        tile.setAlpha(1f);
                        tile.setTranslationX(0f);
                        tile.setTranslationY(0f);
                        updateDropHighlight(item, 0, 0, false);
                        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                            float lx = e.getRawX() - canvasOrigin[0];
                            float ly = e.getRawY() - canvasOrigin[1];
                            int tc = Math.max(0, Math.min(gridCols - 1, (int) (lx / cellW)));
                            int tr = Math.max(0, Math.min(gridRows - 1, (int) (ly / cellH)));
                            DesktopItem occ = itemAtCell(tc, tr);
                            if (occ == null) {
                                item.col = tc;
                                item.row = tr;
                            } else if (occ != item) {
                                if (occ.isFolder && !item.isFolder) {
                                    if (!occ.pkgs.contains(item.pkg)) occ.pkgs.add(item.pkg);
                                    items.remove(item);
                                } else {
                                    int oc = item.col, or = item.row;
                                    item.col = occ.col;
                                    item.row = occ.row;
                                    occ.col = oc;
                                    occ.row = or;
                                }
                            }
                            saveLayout();
                            renderGrid();
                        }
                    } else if (!flags[1] && e.getActionMasked() == MotionEvent.ACTION_UP) {
                        if (item.isFolder) showFolderOverlay(item);
                        else launchApp(item.pkg);
                    }
                    return true;
            }
            return false;
        });
    }

    private void attachCanvasTouch(View canvas) {
        final float[] down = new float[2];
        final boolean[] suppressed = new boolean[1];
        final Runnable longPress = () -> {
            if (!suppressed[0]) {
                suppressed[0] = true;
                showCustomizeMenu(down[0], down[1]);
            }
        };
        canvas.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    uiHandler.removeCallbacks(longPress);
                    if ((e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) {
                        suppressed[0] = true;
                        showCustomizeMenu(e.getRawX(), e.getRawY());
                        return true;
                    }
                    down[0] = e.getRawX();
                    down[1] = e.getRawY();
                    suppressed[0] = false;
                    uiHandler.postDelayed(longPress, 420);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!suppressed[0] && Math.hypot(e.getRawX() - down[0], e.getRawY() - down[1]) > dp(12)) {
                        suppressed[0] = true;
                        uiHandler.removeCallbacks(longPress);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    uiHandler.removeCallbacks(longPress);
                    return true;
            }
            return false;
        });
    }

    private View buildAppTile(final DesktopItem item) {
        TileBox box = new TileBox(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        box.setPadding(dp(4), dp(6), dp(4), dp(4));

        final ImageView iv = new ImageView(this);
        Bitmap bmp = peekAppBitmap(item.pkg);
        if (bmp != null) {
            iv.setImageBitmap(bmp);
        } else {
            iv.setImageResource(android.R.drawable.sym_def_app_icon);
            iv.setTag(item.pkg);
            final String pkg = item.pkg;
            SHEET_IO.execute(() -> {
                final Bitmap loaded = loadAppBitmap(getApplicationContext(), pkg);
                if (loaded == null) return;
                uiHandler.post(() -> {
                    if (!isFinishing() && !isDestroyed() && pkg.equals(iv.getTag())) {
                        iv.setImageBitmap(loaded);
                    }
                });
            });
        }
        box.addView(iv, new LinearLayout.LayoutParams(dp(48), dp(48)));

        box.addView(styledLabel(loadAppLabel(this, item.pkg)));
        return box;
    }

    private View buildFolderTile(final DesktopItem folder) {
        TileBox box = new TileBox(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        box.setPadding(dp(4), dp(6), dp(4), dp(4));

        GridLayout mini = new GridLayout(this);
        mini.setColumnCount(2);
        mini.setRowCount(2);
        mini.setPadding(dp(5), dp(5), dp(5), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(0x55222530);
        bg.setStroke(dp(1), 0x44FFFFFF);
        mini.setBackground(bg);

        int count = Math.min(4, folder.pkgs.size());
        for (int i = 0; i < 4; i++) {
            final ImageView iv = new ImageView(this);
            if (i < count) {
                final String pkg = folder.pkgs.get(i);
                Bitmap b = peekAppBitmap(pkg);
                if (b != null) {
                    iv.setImageBitmap(b);
                } else {
                    iv.setTag(pkg);
                    SHEET_IO.execute(() -> {
                        final Bitmap loaded = loadAppBitmap(getApplicationContext(), pkg);
                        if (loaded == null) return;
                        uiHandler.post(() -> {
                            if (!isFinishing() && !isDestroyed() && pkg.equals(iv.getTag())) {
                                iv.setImageBitmap(loaded);
                            }
                        });
                    });
                }
            }
            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = dp(17);
            glp.height = dp(17);
            glp.setMargins(dp(1), dp(1), dp(1), dp(1));
            mini.addView(iv, glp);
        }
        box.addView(mini, new LinearLayout.LayoutParams(dp(48), dp(48)));
        box.addView(styledLabel(folder.title));
        return box;
    }

    private void showFolderOverlay(final DesktopItem folder) {
        closeFolderOverlay();
        openFolder = folder;

        folderOverlay = new FrameLayout(this);
        folderOverlay.setBackgroundColor(0x77000000);
        folderOverlay.setOnClickListener(v -> closeFolderOverlay());

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable pbg = new GradientDrawable();
        pbg.setCornerRadius(dp(20));
        pbg.setColor(0xF21E2028);
        pbg.setStroke(dp(1), 0x44FFFFFF);
        panel.setBackground(pbg);
        panel.setPadding(dp(18), dp(14), dp(18), dp(16));
        panel.setClickable(true);

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(12);
        hdr.setLayoutParams(hlp);

        TextView title = new TextView(this);
        title.setText(folder.title);
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(title);

        hdr.addView(smallBtn("Rename", v -> promptRenameFolder(folder)));
        TextView editBtn = smallBtn("Apps", v -> promptEditFolderApps(folder));
        ((LinearLayout.LayoutParams) editBtn.getLayoutParams()).leftMargin = dp(6);
        hdr.addView(editBtn);

        TextView closeBtn = smallBtn("✕", v -> closeFolderOverlay());
        ((LinearLayout.LayoutParams) closeBtn.getLayoutParams()).leftMargin = dp(6);
        hdr.addView(closeBtn);
        panel.addView(hdr);

        ScrollView sv = new ScrollView(this);
        int maxH = Math.max(dp(200), getResources().getDisplayMetrics().heightPixels / 2);
        sv.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        GridLayout fg = new GridLayout(this);
        int cols = Math.max(4, Math.min(6, folder.pkgs.size()));
        fg.setColumnCount(cols);
        for (final String pkg : folder.pkgs) {
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(dp(6), dp(8), dp(6), dp(8));

            ImageView iv = new ImageView(this);
            Bitmap bmp = loadAppBitmap(this, pkg);
            if (bmp != null) iv.setImageBitmap(bmp);
            cell.addView(iv, new LinearLayout.LayoutParams(dp(48), dp(48)));
            cell.addView(styledLabel(loadAppLabel(this, pkg)));
            cell.setOnClickListener(v -> {
                closeFolderOverlay();
                launchApp(pkg);
            });

            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = 0;
            glp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            fg.addView(cell, glp);
        }
        sv.addView(fg);
        panel.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.min(maxH, dp(360))));

        int wPx = getResources().getDisplayMetrics().widthPixels;
        int panelW = Math.min(dp(560), Math.max(dp(300), wPx - dp(48)));
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                panelW, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.CENTER;
        folderOverlay.addView(panel, plp);
        modalLayer.addView(folderOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void closeFolderOverlay() {
        if (folderOverlay != null) {
            modalLayer.removeView(folderOverlay);
            folderOverlay = null;
        }
        openFolder = null;
    }

    /** Floating dark-glass context popover in modalLayer (zero legacy light dialogs). */
    private void showContextPopover(float rawX, float rawY, String title, String[] labels, Runnable[] actions) {
        clearModals();
        final FrameLayout overlay = new FrameLayout(this);
        overlay.setOnClickListener(v -> modalLayer.removeView(overlay));

        LinearLayout menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(0xF61E212B);
        bg.setStroke(dp(1), 0x3AFFFFFF);
        menu.setBackground(bg);
        menu.setClickable(true);

        if (title != null && !title.isEmpty()) {
            TextView hdr = new TextView(this);
            hdr.setText(title);
            hdr.setTextColor(0xFF9EA4B3);
            hdr.setTextSize(11);
            hdr.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            hdr.setSingleLine(true);
            hdr.setEllipsize(TextUtils.TruncateAt.END);
            hdr.setPadding(dp(10), dp(4), dp(10), dp(6));
            menu.addView(hdr);
        }

        for (int i = 0; i < labels.length; i++) {
            final Runnable act = actions[i];
            TextView row = new TextView(this);
            row.setText(labels[i]);
            row.setTextColor(Color.WHITE);
            row.setTextSize(13.5f);
            row.setPadding(dp(10), dp(9), dp(10), dp(9));
            GradientDrawable rbg = new GradientDrawable();
            rbg.setCornerRadius(dp(9));
            rbg.setColor(0xFF282C3A);
            row.setBackground(rbg);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(4);
            row.setLayoutParams(rlp);
            row.setOnClickListener(v -> {
                modalLayer.removeView(overlay);
                act.run();
            });
            menu.addView(row);
        }

        int menuW = dp(224);
        menu.measure(
                View.MeasureSpec.makeMeasureSpec(menuW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int menuH = Math.max(dp(100), menu.getMeasuredHeight());
        int wPx = getResources().getDisplayMetrics().widthPixels;
        int hPx = getResources().getDisplayMetrics().heightPixels;
        int left = Math.max(dp(12), Math.min(Math.round(rawX), wPx - menuW - dp(12)));
        int top = Math.max(dp(36), Math.min(Math.round(rawY), hPx - menuH - dp(64)));

        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(menuW, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = left;
        mlp.topMargin = top;
        overlay.addView(menu, mlp);
        modalLayer.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void showInputSheet(String title, String initialText, String hint, String positiveLabel,
                                final Consumer<String> onConfirm) {
        clearModals();
        final FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0x72000000);
        overlay.setOnClickListener(v -> modalLayer.removeView(overlay));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(0xF41B1D24);
        bg.setStroke(dp(1), 0x38FFFFFF);
        card.setBackground(bg);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.setClickable(true);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(16.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        card.addView(tv);

        final EditText et = new EditText(this);
        if (initialText != null) et.setText(initialText);
        if (hint != null) et.setHint(hint);
        et.setHintTextColor(0xFF9096A6);
        et.setTextColor(Color.WHITE);
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setPadding(dp(12), dp(9), dp(12), dp(9));
        GradientDrawable ebg = new GradientDrawable();
        ebg.setCornerRadius(dp(12));
        ebg.setColor(0xFF282B36);
        ebg.setStroke(dp(1), 0x33FFFFFF);
        et.setBackground(ebg);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = dp(12);
        elp.bottomMargin = dp(16);
        card.addView(et, elp);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.END);
        TextView cancel = panelPill("Cancel", 0xFF2D313D, v -> modalLayer.removeView(overlay));
        TextView ok = panelPill(positiveLabel, 0xFF2E5BCE, v -> {
            String val = et.getText() != null ? et.getText().toString().trim() : "";
            modalLayer.removeView(overlay);
            onConfirm.accept(val);
        });
        ((LinearLayout.LayoutParams) ok.getLayoutParams()).leftMargin = dp(8);
        btns.addView(cancel);
        btns.addView(ok);
        card.addView(btns);

        int wPx = getResources().getDisplayMetrics().widthPixels;
        int cardW = Math.min(dp(380), Math.max(dp(280), wPx - dp(48)));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.CENTER;
        overlay.addView(card, clp);
        modalLayer.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        et.requestFocus();
    }

    private void showAppMultiSelectSheet(String title, Set<String> preselected, final Consumer<Set<String>> onApply) {
        clearModals();
        final Set<String> selected = new LinkedHashSet<>(preselected);
        final List<AppOption> all = installedApps();

        final FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0x72000000);
        overlay.setOnClickListener(v -> modalLayer.removeView(overlay));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(20));
        bg.setColor(0xF41B1D24);
        bg.setStroke(dp(1), 0x38FFFFFF);
        card.setBackground(bg);
        card.setPadding(dp(18), dp(14), dp(18), dp(16));
        card.setClickable(true);

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(16.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(tv);
        hdr.addView(smallBtn("✕", v -> modalLayer.removeView(overlay)));
        card.addView(hdr);

        final EditText search = new EditText(this);
        search.setHint("Search apps…");
        search.setHintTextColor(0xFF9096A6);
        search.setTextColor(Color.WHITE);
        search.setTextSize(13.5f);
        search.setSingleLine(true);
        search.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable sbg = new GradientDrawable();
        sbg.setCornerRadius(dp(12));
        sbg.setColor(0xFF282B36);
        sbg.setStroke(dp(1), 0x33FFFFFF);
        search.setBackground(sbg);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(10);
        slp.bottomMargin = dp(10);
        card.addView(search, slp);

        ScrollView sv = new ScrollView(this);
        final LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(listBox, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int listH = Math.min(dp(380), Math.round(getResources().getDisplayMetrics().heightPixels * 0.52f));
        card.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listH));

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = dp(12);
        footer.setLayoutParams(flp);
        TextView cancel = panelPill("Cancel", 0xFF2D313D, v -> modalLayer.removeView(overlay));
        TextView apply = panelPill("Apply", 0xFF2E5BCE, v -> {
            modalLayer.removeView(overlay);
            onApply.accept(selected);
        });
        ((LinearLayout.LayoutParams) apply.getLayoutParams()).leftMargin = dp(8);
        footer.addView(cancel);
        footer.addView(apply);
        card.addView(footer);

        final Runnable renderRows = new Runnable() {
            @Override
            public void run() {
                String q = search.getText() != null ? search.getText().toString().trim().toLowerCase(Locale.ROOT) : "";
                listBox.removeAllViews();
                for (final AppOption opt : all) {
                    if (!q.isEmpty()
                            && !opt.label.toLowerCase(Locale.ROOT).contains(q)
                            && !opt.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                        continue;
                    }
                    final LinearLayout row = new LinearLayout(DesktopHomeActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(10), dp(8), dp(10), dp(8));
                    boolean isSel = selected.contains(opt.pkg);
                    final GradientDrawable rbg = new GradientDrawable();
                    rbg.setCornerRadius(dp(10));
                    rbg.setColor(isSel ? 0xFF253252 : 0xFF252834);
                    rbg.setStroke(dp(1), isSel ? 0xFF5C8AFF : 0x20FFFFFF);
                    row.setBackground(rbg);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rlp.bottomMargin = dp(5);
                    row.setLayoutParams(rlp);

                    final ImageView iv = new ImageView(DesktopHomeActivity.this);
                    Bitmap bmp = peekAppBitmap(opt.pkg);
                    if (bmp != null) iv.setImageBitmap(bmp);
                    else {
                        iv.setImageResource(android.R.drawable.sym_def_app_icon);
                        iv.setTag(opt.pkg);
                        SHEET_IO.execute(() -> {
                            Bitmap b = loadAppBitmap(getApplicationContext(), opt.pkg);
                            if (b != null) runOnUiThread(() -> {
                                if (opt.pkg.equals(iv.getTag())) iv.setImageBitmap(b);
                            });
                        });
                    }
                    row.addView(iv, new LinearLayout.LayoutParams(dp(28), dp(28)));

                    TextView name = new TextView(DesktopHomeActivity.this);
                    name.setText(opt.label);
                    name.setTextColor(Color.WHITE);
                    name.setTextSize(13.5f);
                    name.setSingleLine(true);
                    name.setEllipsize(TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    nlp.leftMargin = dp(10);
                    row.addView(name, nlp);

                    final TextView checkPill = new TextView(DesktopHomeActivity.this);
                    checkPill.setText(isSel ? "✓" : "");
                    checkPill.setTextColor(Color.WHITE);
                    checkPill.setTextSize(12);
                    checkPill.setGravity(Gravity.CENTER);
                    final GradientDrawable chkBg = new GradientDrawable();
                    chkBg.setCornerRadius(dp(7));
                    chkBg.setColor(isSel ? 0xFF2E5BCE : 0xFF343846);
                    checkPill.setBackground(chkBg);
                    row.addView(checkPill, new LinearLayout.LayoutParams(dp(24), dp(24)));

                    row.setOnClickListener(v -> {
                        boolean nowSel;
                        if (selected.contains(opt.pkg)) {
                            selected.remove(opt.pkg);
                            nowSel = false;
                        } else {
                            selected.add(opt.pkg);
                            nowSel = true;
                        }
                        rbg.setColor(nowSel ? 0xFF253252 : 0xFF252834);
                        rbg.setStroke(dp(1), nowSel ? 0xFF5C8AFF : 0x20FFFFFF);
                        checkPill.setText(nowSel ? "✓" : "");
                        chkBg.setColor(nowSel ? 0xFF2E5BCE : 0xFF343846);
                    });
                    listBox.addView(row);
                }
            }
        };
        renderRows.run();
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { renderRows.run(); }
        });

        int wPx = getResources().getDisplayMetrics().widthPixels;
        int cardW = Math.min(dp(500), Math.max(dp(320), wPx - dp(48)));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.CENTER;
        overlay.addView(card, clp);
        modalLayer.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void showCustomizeMenu(float rawX, float rawY) {
        showContextPopover(rawX, rawY, "Desktop",
                new String[]{"Add Widget…", "All Apps", "New Folder…", "Pin Apps to Desktop…", "Sync from Phone Home"},
                new Runnable[]{
                        () -> widgets.showPicker(),
                        this::openAppsDrawer,
                        this::promptNewFolder,
                        this::promptPinApps,
                        () -> { importFromPhoneSeed(true); renderGrid(); }
                });
    }

    private void showAppContextMenu(final DesktopItem appItem, float rawX, float rawY) {
        showContextPopover(rawX, rawY, loadAppLabel(this, appItem.pkg),
                new String[]{"Open", "Move into Folder…", "Remove from Desktop"},
                new Runnable[]{
                        () -> launchApp(appItem.pkg),
                        () -> promptMoveAppToFolder(appItem),
                        () -> { items.remove(appItem); saveLayout(); renderGrid(); }
                });
    }

    private void showFolderContextMenu(final DesktopItem folder, float rawX, float rawY) {
        showContextPopover(rawX, rawY, folder.title,
                new String[]{"Open Folder", "Rename Folder", "Edit Folder Apps…", "Delete Folder"},
                new Runnable[]{
                        () -> showFolderOverlay(folder),
                        () -> promptRenameFolder(folder),
                        () -> promptEditFolderApps(folder),
                        () -> { items.remove(folder); closeFolderOverlay(); saveLayout(); renderGrid(); }
                });
    }

    private void promptRenameFolder(final DesktopItem folder) {
        showInputSheet("Rename Folder", folder.title, "Folder name", "Save", t -> {
            if (!t.isEmpty()) {
                folder.title = t;
                saveLayout();
                renderGrid();
                if (openFolder == folder) showFolderOverlay(folder);
            }
        });
    }

    private void promptMoveAppToFolder(final DesktopItem appItem) {
        final List<DesktopItem> folders = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (DesktopItem it : items) {
            if (it.isFolder) {
                folders.add(it);
                names.add(it.title);
            }
        }
        names.add("+ New Folder…");
        Runnable[] acts = new Runnable[names.size()];
        for (int i = 0; i < folders.size(); i++) {
            final DesktopItem f = folders.get(i);
            acts[i] = () -> {
                if (!f.pkgs.contains(appItem.pkg)) f.pkgs.add(appItem.pkg);
                items.remove(appItem);
                saveLayout();
                renderGrid();
            };
        }
        acts[acts.length - 1] = () -> showInputSheet("New Folder", "", "Folder name", "Create", title -> {
            List<String> ps = new ArrayList<>();
            ps.add(appItem.pkg);
            items.remove(appItem);
            DesktopItem nf = DesktopItem.folder(title.isEmpty() ? "Folder" : title, ps);
            nf.col = appItem.col;
            nf.row = appItem.row;
            items.add(0, nf);
            saveLayout();
            renderGrid();
        });

        int wPx = getResources().getDisplayMetrics().widthPixels;
        int hPx = getResources().getDisplayMetrics().heightPixels;
        showContextPopover(wPx * 0.5f - dp(112), hPx * 0.35f,
                "Move " + loadAppLabel(this, appItem.pkg),
                names.toArray(new String[0]), acts);
    }

    private void promptPinApps() {
        final Set<String> pinned = new HashSet<>();
        for (DesktopItem it : items) if (!it.isFolder) pinned.add(it.pkg);
        showAppMultiSelectSheet("Pin Apps to Desktop", pinned, keep -> {
            List<DesktopItem> next = new ArrayList<>();
            Set<String> already = new HashSet<>();
            for (DesktopItem it : items) {
                if (it.isFolder) next.add(it);
                else if (keep.contains(it.pkg) && already.add(it.pkg)) next.add(it);
            }
            for (String p : keep) {
                if (already.add(p)) next.add(DesktopItem.app(p));
            }
            items.clear();
            items.addAll(next);
            saveLayout();
            renderGrid();
        });
    }

    private void promptNewFolder() {
        showInputSheet("New Folder", "", "Folder name", "Pick Apps", title -> {
            final DesktopItem f = DesktopItem.folder(title.isEmpty() ? "Folder" : title, null);
            promptEditFolderApps(f, true);
        });
    }

    private void promptEditFolderApps(DesktopItem folder) {
        promptEditFolderApps(folder, false);
    }

    private void promptEditFolderApps(final DesktopItem folder, final boolean addIfNonEmpty) {
        showAppMultiSelectSheet(folder.title + " — Select Apps", new HashSet<>(folder.pkgs), keep -> {
            folder.pkgs.clear();
            folder.pkgs.addAll(keep);
            if (addIfNonEmpty && !folder.pkgs.isEmpty() && !items.contains(folder)) {
                items.add(0, folder);
            } else if (!addIfNonEmpty && folder.pkgs.isEmpty()) {
                items.remove(folder);
                closeFolderOverlay();
            }
            saveLayout();
            renderGrid();
            if (openFolder == folder && items.contains(folder)) showFolderOverlay(folder);
        });
    }

    private List<AppOption> installedApps() {
        return queryInstalledApps(this);
    }

    static List<AppOption> queryInstalledApps(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris = pm.queryIntentActivities(q, 0);
        Set<String> seen = new HashSet<>();
        List<AppOption> out = new ArrayList<>();
        for (ResolveInfo ri : ris) {
            String pkg = ri.activityInfo.packageName;
            if ("com.gbos.cast".equals(pkg) || !seen.add(pkg)) continue;
            CharSequence l = ri.loadLabel(pm);
            String label = (l == null || l.length() == 0) ? pkg : l.toString();
            out.add(new AppOption(pkg, label));
        }
        Collections.sort(out, (a, b) -> a.label.compareToIgnoreCase(b.label));
        return out;
    }

    private static boolean isLaunchable(PackageManager pm, String pkg) {
        return pm.getLaunchIntentForPackage(pkg) != null;
    }

    private TextView panelPill(String text, int bgColor, View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setSingleLine(true);
        b.setPadding(dp(11), dp(5), dp(11), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(bgColor);
        b.setBackground(bg);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        b.setOnClickListener(onClick);
        return b;
    }

    private TextView smallBtn(String text, View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(0xFF323542);
        b.setBackground(bg);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        b.setOnClickListener(onClick);
        return b;
    }

    private TextView styledLabel(String text) {
        TextView lbl = new TextView(this);
        lbl.setText(text);
        lbl.setTextColor(Color.WHITE);
        lbl.setTextSize(11.5f);
        lbl.setGravity(Gravity.CENTER);
        lbl.setMaxLines(2);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        lbl.setShadowLayer(4f, 0f, 1f, 0xDD000000);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        lbl.setLayoutParams(lp);
        return lbl;
    }

    static String loadAppLabel(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    static Bitmap peekAppBitmap(String pkg) {
        return ICON_CACHE.get(pkg);
    }

    static Bitmap loadAppBitmap(Context ctx, String pkg) {
        Bitmap cached = ICON_CACHE.get(pkg);
        if (cached != null) return cached;
        try {
            Drawable d = ctx.getPackageManager().getApplicationIcon(pkg);
            if (d == null) return null;
            int sz = 96;
            Bitmap b = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            d.setBounds(0, 0, sz, sz);
            d.draw(c);
            ICON_CACHE.put(pkg, b);
            return b;
        } catch (Exception ignored) {}
        return null;
    }

    private int dp(float dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }
}
