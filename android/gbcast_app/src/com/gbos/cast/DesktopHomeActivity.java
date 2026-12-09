package com.gbos.cast;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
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
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Specialized DeX-style Offstage Desktop Workspace:
 * - Persistent 40dp top panel (All Apps, Open Windows, live running/minimized window chips,
 *   Widget/Customize tools, Notifications/Battery/Clock status pill) sitting above maximized windows.
 * - Left-aligned desktop icon & folder workspace leaving an open right-side Widget Canvas.
 */
public class DesktopHomeActivity extends Activity {
    private static final String TAG = "GBDesktopHome";
    private static final String PREFS = "desktop_workspace";
    private static final String KEY_LAYOUT = "layout_v1";
    private static final String KEY_SEED_CACHE = "phone_seed_cache";
    private static final String SEED_FILE = "/data/local/tmp/gb-launcher-seed.json";

    private static final Map<String, Bitmap> ICON_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final ExecutorService HELPER_IO = Executors.newSingleThreadExecutor();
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

    private FrameLayout root;
    private LinearLayout mainCol;
    private LinearLayout iconZone;
    private GridLayout grid;
    private LinearLayout taskChipsRow;
    private TextView notifBtn;
    private TextView arrangeDoneBtn;
    private FrameLayout folderOverlay;
    private DesktopWidgets widgets;

    private final List<DesktopItem> items = new ArrayList<>();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private DesktopItem openFolder;
    private int lastCols = -1;
    private String lastTasksJson = "";
    private boolean pollingStarted;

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
        mainCol.setPadding(dp(14), dp(28), dp(14), dp(58));
        root.addView(mainCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mainCol.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            int top = Math.max(sys.top + dp(2), dp(28));
            int bottom = Math.max(sys.bottom + dp(2), dp(58));
            v.setPadding(dp(14), top, dp(14), bottom);
            return insets;
        });

        mainCol.addView(buildTopPanel());

        LinearLayout canvasRow = new LinearLayout(this);
        canvasRow.setOrientation(LinearLayout.HORIZONTAL);
        canvasRow.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        iconZone = new LinearLayout(this);
        iconZone.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        grid = new GridLayout(this);
        grid.setAlignmentMode(GridLayout.ALIGN_BOUNDS);
        scroll.addView(grid, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        iconZone.addView(scroll);
        canvasRow.addView(iconZone, new LinearLayout.LayoutParams(
                iconZoneWidthPx(), ViewGroup.LayoutParams.MATCH_PARENT));

        View rightSpacer = new View(this);
        rightSpacer.setClickable(true);
        rightSpacer.setOnLongClickListener(v -> { showCustomizeMenu(); return true; });
        scroll.setOnLongClickListener(v -> { showCustomizeMenu(); return true; });
        grid.setOnLongClickListener(v -> { showCustomizeMenu(); return true; });
        canvasRow.addView(rightSpacer, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        mainCol.addView(canvasRow);

        // The phone's widgets float above the canvas (DesktopWidgets); empty parts of the layer pass touches through.
        FrameLayout widgetLayer = new FrameLayout(this);
        root.addView(widgetLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        cacheSeedExtra(getIntent());
        loadOrSeedLayout();
        renderGrid();
        widgets = new DesktopWidgets(this, widgetLayer);
        widgets.setOnArrangeChanged(() ->
                arrangeDoneBtn.setVisibility(widgets.isArranging() ? View.VISIBLE : View.GONE));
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

        arrangeDoneBtn = panelPill("Done arranging", 0xFF2E5BCE, v -> widgets.setArranging(false));
        arrangeDoneBtn.setVisibility(View.GONE);
        ((LinearLayout.LayoutParams) arrangeDoneBtn.getLayoutParams()).rightMargin = dp(6);
        panel.addView(arrangeDoneBtn);

        TextView widgetBtn = panelPill("+ Widget", 0xFF282C3A, v -> widgets.showPicker());
        ((LinearLayout.LayoutParams) widgetBtn.getLayoutParams()).rightMargin = dp(6);
        panel.addView(widgetBtn);

        TextView customBtn = panelPill("⚙ Customize", 0xFF282C3A, v -> showCustomizeMenu());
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
        lastCols = -1;
        if (iconZone != null && iconZone.getLayoutParams() != null) {
            ViewGroup.LayoutParams lp = iconZone.getLayoutParams();
            lp.width = iconZoneWidthPx();
            iconZone.setLayoutParams(lp);
        }
        renderGrid();
        if (openFolder != null) showFolderOverlay(openFolder);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if ((keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) && folderOverlay != null) {
            closeFolderOverlay();
            return true;
        }
        if ((keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE)
                && widgets != null && widgets.isArranging()) {
            widgets.setArranging(false);
            return true;
        }
        return super.onKeyDown(keyCode, event);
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

                chip.setOnClickListener(v -> {
                    final int did = currentDisplayId();
                    HELPER_IO.execute(() -> {
                        CastControl.helperDesktop(getApplicationContext(), "desktop toggle " + did + " " + id);
                        try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                        refreshRunningTasksAsync();
                    });
                });
                chip.setOnLongClickListener(v -> {
                    showTaskChipMenu(id, pkg, vis);
                    return true;
                });
                taskChipsRow.addView(chip);
            }
        } catch (Exception ignored) {}
    }

    private void showTaskChipMenu(final int taskId, final String pkg, final boolean vis) {
        final int did = currentDisplayId();
        final String[] opts = {vis ? "Focus" : "Restore", "Minimize", "Close Window"};
        new AlertDialog.Builder(this)
                .setTitle(loadAppLabel(this, pkg))
                .setItems(opts, (d, which) -> HELPER_IO.execute(() -> {
                    String cmd = which == 0 ? ("desktop focus " + did + " " + taskId)
                            : (which == 1 ? ("desktop minimize " + did + " " + taskId)
                            : ("desktop close " + did + " " + taskId));
                    CastControl.helperDesktop(getApplicationContext(), cmd);
                    try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                    refreshRunningTasksAsync();
                }))
                .show();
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
                    if (!list.isEmpty()) parsed.add(DesktopItem.folder(o.optString("title"), list));
                } else if ("app".equals(type)) {
                    String pkg = o.optString("pkg");
                    if (pkg.isEmpty() || "com.gbos.cast".equals(pkg)) continue;
                    if (!filterInstalled || isLaunchable(pm, pkg)) parsed.add(DesktopItem.app(pkg));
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
                        if ("folder".equals(type)) {
                            JSONArray pa = o.optJSONArray("pkgs");
                            List<String> ps = new ArrayList<>();
                            if (pa != null) for (int j = 0; j < pa.length(); j++) ps.add(pa.optString(j));
                            list.add(DesktopItem.folder(o.optString("title"), ps));
                        } else if ("app".equals(type)) {
                            String p = o.optString("pkg");
                            if (pkg.equals(p)) removed = true;
                            else if (!p.isEmpty()) list.add(DesktopItem.app(p));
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
        Rect work = new Rect(0, Math.round(70 * dens), all.width(), all.height() - Math.round(58 * dens));
        int w = Math.min(Math.round(430 * dens), Math.round(work.width() * 0.6f));
        int h = Math.round(work.height() * 0.88f);
        int step = Math.round(40 * dens);
        int span = Math.max(1, Math.min(8, (work.width() - w - Math.round(120 * dens)) / step));
        int k = windowsOpened++ % span;
        int x = work.left + Math.round(120 * dens) + k * step;
        int y = work.top + Math.round(16 * dens) + Math.max(0, Math.min(k * step, work.height() - h - Math.round(16 * dens)));
        return new Rect(x, y, x + w, Math.min(y + h, work.bottom));
    }

    private int iconZoneWidthPx() {
        int totalW = getResources().getDisplayMetrics().widthPixels - dp(28);
        return Math.max(dp(280), Math.min(dp(800), Math.round(totalW * 0.54f)));
    }

    private void renderGrid() {
        if (grid == null) return;
        float density = getResources().getDisplayMetrics().density;
        int zoneDp = Math.round(iconZoneWidthPx() / density);
        int cols = Math.max(4, Math.min(6, zoneDp / 96));
        grid.removeAllViews();
        if (cols != lastCols) {
            grid.setColumnCount(cols);
            lastCols = cols;
        }

        for (final DesktopItem item : items) {
            View tile = item.isFolder ? buildFolderTile(item) : buildAppTile(item);
            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = 0;
            glp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            glp.setMargins(dp(4), dp(6), dp(4), dp(8));
            grid.addView(tile, glp);
        }
    }

    private View buildAppTile(final DesktopItem item) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(4), dp(6), dp(4), dp(6));

        ImageView iv = new ImageView(this);
        Bitmap bmp = loadAppBitmap(this, item.pkg);
        if (bmp != null) iv.setImageBitmap(bmp);
        else iv.setImageResource(android.R.drawable.sym_def_app_icon);
        box.addView(iv, new LinearLayout.LayoutParams(dp(48), dp(48)));

        TextView lbl = styledLabel(loadAppLabel(this, item.pkg));
        box.addView(lbl);

        box.setOnClickListener(v -> launchApp(item.pkg));
        box.setOnLongClickListener(v -> { showAppContextMenu(item); return true; });
        return box;
    }

    private View buildFolderTile(final DesktopItem folder) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(4), dp(6), dp(4), dp(6));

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
            ImageView iv = new ImageView(this);
            if (i < count) {
                Bitmap b = loadAppBitmap(this, folder.pkgs.get(i));
                if (b != null) iv.setImageBitmap(b);
            }
            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = dp(17);
            glp.height = dp(17);
            glp.setMargins(dp(1), dp(1), dp(1), dp(1));
            mini.addView(iv, glp);
        }
        box.addView(mini, new LinearLayout.LayoutParams(dp(48), dp(48)));
        box.addView(styledLabel(folder.title));

        box.setOnClickListener(v -> showFolderOverlay(folder));
        box.setOnLongClickListener(v -> { showFolderContextMenu(folder); return true; });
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
        root.addView(folderOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void closeFolderOverlay() {
        if (folderOverlay != null) {
            root.removeView(folderOverlay);
            folderOverlay = null;
        }
        openFolder = null;
    }

    private void showCustomizeMenu() {
        final String[] opts = {"Add Widget…", "Arrange Widgets", "Pin Apps to Desktop…", "New Folder…",
                "Sync from Phone Home"};
        new AlertDialog.Builder(this)
                .setTitle("Customize Desktop")
                .setItems(opts, (dialog, which) -> {
                    if (which == 0) widgets.showPicker();
                    else if (which == 1) widgets.setArranging(true);
                    else if (which == 2) promptPinApps();
                    else if (which == 3) promptNewFolder();
                    else {
                        importFromPhoneSeed(true);
                        renderGrid();
                    }
                })
                .show();
    }

    private void showAppContextMenu(final DesktopItem appItem) {
        final String[] opts = {"Open", "Move into Folder…", "Remove from Desktop"};
        new AlertDialog.Builder(this)
                .setTitle(loadAppLabel(this, appItem.pkg))
                .setItems(opts, (dialog, which) -> {
                    if (which == 0) {
                        launchApp(appItem.pkg);
                    } else if (which == 1) {
                        promptMoveAppToFolder(appItem);
                    } else {
                        items.remove(appItem);
                        saveLayout();
                        renderGrid();
                    }
                })
                .show();
    }

    private void showFolderContextMenu(final DesktopItem folder) {
        final String[] opts = {"Open Folder", "Rename Folder", "Edit Folder Apps…", "Delete Folder"};
        new AlertDialog.Builder(this)
                .setTitle(folder.title)
                .setItems(opts, (dialog, which) -> {
                    if (which == 0) showFolderOverlay(folder);
                    else if (which == 1) promptRenameFolder(folder);
                    else if (which == 2) promptEditFolderApps(folder);
                    else {
                        items.remove(folder);
                        closeFolderOverlay();
                        saveLayout();
                        renderGrid();
                    }
                })
                .show();
    }

    private void promptRenameFolder(final DesktopItem folder) {
        final EditText et = new EditText(this);
        et.setText(folder.title);
        et.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("Rename Folder")
                .setView(et)
                .setPositiveButton("Save", (dialog, which) -> {
                    String t = et.getText().toString().trim();
                    if (!t.isEmpty()) {
                        folder.title = t;
                        saveLayout();
                        renderGrid();
                        if (openFolder == folder) showFolderOverlay(folder);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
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
        new AlertDialog.Builder(this)
                .setTitle("Move " + loadAppLabel(this, appItem.pkg) + " to Folder")
                .setItems(names.toArray(new String[0]), (dialog, which) -> {
                    if (which < folders.size()) {
                        DesktopItem f = folders.get(which);
                        if (!f.pkgs.contains(appItem.pkg)) f.pkgs.add(appItem.pkg);
                        items.remove(appItem);
                        saveLayout();
                        renderGrid();
                    } else {
                        final EditText et = new EditText(DesktopHomeActivity.this);
                        et.setHint("Folder name");
                        et.setSingleLine(true);
                        new AlertDialog.Builder(DesktopHomeActivity.this)
                                .setTitle("New Folder")
                                .setView(et)
                                .setPositiveButton("Create", (d2, w2) -> {
                                    List<String> ps = new ArrayList<>();
                                    ps.add(appItem.pkg);
                                    items.remove(appItem);
                                    items.add(0, DesktopItem.folder(et.getText().toString(), ps));
                                    saveLayout();
                                    renderGrid();
                                })
                                .setNegativeButton("Cancel", null)
                                .show();
                    }
                })
                .show();
    }

    private void promptPinApps() {
        final List<AppOption> all = installedApps();
        final Set<String> pinned = new HashSet<>();
        for (DesktopItem it : items) if (!it.isFolder) pinned.add(it.pkg);

        final CharSequence[] labels = new CharSequence[all.size()];
        final boolean[] checked = new boolean[all.size()];
        for (int i = 0; i < all.size(); i++) {
            labels[i] = all.get(i).label;
            checked[i] = pinned.contains(all.get(i).pkg);
        }

        new AlertDialog.Builder(this)
                .setTitle("Pin Apps to Desktop")
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("Apply", (d, w) -> {
                    Set<String> keep = new LinkedHashSet<>();
                    for (int i = 0; i < all.size(); i++) {
                        if (checked[i]) keep.add(all.get(i).pkg);
                    }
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
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void promptNewFolder() {
        final EditText et = new EditText(this);
        et.setHint("Folder name");
        et.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("New Folder")
                .setView(et)
                .setPositiveButton("Pick Apps", (d, w) -> {
                    final String title = et.getText().toString().trim();
                    final DesktopItem f = DesktopItem.folder(title.isEmpty() ? "Folder" : title, null);
                    promptEditFolderApps(f, true);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void promptEditFolderApps(DesktopItem folder) {
        promptEditFolderApps(folder, false);
    }

    private void promptEditFolderApps(final DesktopItem folder, final boolean addIfNonEmpty) {
        final List<AppOption> all = installedApps();
        final Set<String> cur = new HashSet<>(folder.pkgs);
        final CharSequence[] labels = new CharSequence[all.size()];
        final boolean[] checked = new boolean[all.size()];
        for (int i = 0; i < all.size(); i++) {
            labels[i] = all.get(i).label;
            checked[i] = cur.contains(all.get(i).pkg);
        }
        new AlertDialog.Builder(this)
                .setTitle(folder.title + " — Select Apps")
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("Save", (d, w) -> {
                    folder.pkgs.clear();
                    for (int i = 0; i < all.size(); i++) {
                        if (checked[i]) folder.pkgs.add(all.get(i).pkg);
                    }
                    if (addIfNonEmpty && !folder.pkgs.isEmpty() && !items.contains(folder)) {
                        items.add(0, folder);
                    } else if (!addIfNonEmpty && folder.pkgs.isEmpty()) {
                        items.remove(folder);
                        closeFolderOverlay();
                    }
                    saveLayout();
                    renderGrid();
                    if (openFolder == folder && items.contains(folder)) showFolderOverlay(folder);
                })
                .setNegativeButton("Cancel", null)
                .show();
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
            android.graphics.drawable.Drawable d = ctx.getPackageManager().getApplicationIcon(pkg);
            if (d == null) return null;
            int sz = 96;
            Bitmap b = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(b);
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
