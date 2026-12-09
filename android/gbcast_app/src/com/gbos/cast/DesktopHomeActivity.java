package com.gbos.cast;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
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
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Customizable Offstage Desktop Workspace (wallpaper, folders, pinned app icons, shade shortcut).
 * Runs inside the decorated Offstage VirtualDisplay without modifying Display 0's grid or density.
 */
public class DesktopHomeActivity extends Activity {
    private static final String TAG = "GBDesktopHome";
    private static final String PREFS = "desktop_workspace";
    private static final String KEY_LAYOUT = "layout_v1";
    private static final String KEY_SEED_CACHE = "phone_seed_cache";
    private static final String SEED_FILE = "/data/local/tmp/gb-launcher-seed.json";

    private static final Map<String, Bitmap> ICON_CACHE = new HashMap<>();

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
    private TextView notifBtn;
    private GridLayout grid;
    private FrameLayout folderOverlay;
    private DesktopWidgets widgets;
    private TextView arrangeDoneBtn;
    private static int windowsOpened;      // where the next app window goes (cascade)
    private final List<DesktopItem> items = new ArrayList<>();
    private DesktopItem openFolder;
    private int lastCols = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        root = new FrameLayout(this);
        mainCol = new LinearLayout(this);
        mainCol.setOrientation(LinearLayout.VERTICAL);
        mainCol.setPadding(dp(20), dp(36), dp(20), dp(66));
        root.addView(mainCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mainCol.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
                int top = Math.max(sys.top + dp(8), dp(36));
                int bottom = Math.max(sys.bottom + dp(8), dp(66));
                v.setPadding(dp(20), top, dp(20), bottom);
                return insets;
            }
        });

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = dp(12);
        bar.setLayoutParams(blp);

        arrangeDoneBtn = topPill("Done arranging", new View.OnClickListener() {
            @Override public void onClick(View v) { widgets.setArranging(false); }
        });
        arrangeDoneBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) arrangeDoneBtn.getLayoutParams();
        dlp.rightMargin = dp(8);
        arrangeDoneBtn.setLayoutParams(dlp);
        bar.addView(arrangeDoneBtn);

        notifBtn = topPill("Notifications", new View.OnClickListener() {
            @Override public void onClick(View v) { openShade(); }
        });
        bar.addView(notifBtn);

        TextView customBtn = topPill("+ Customize", new View.OnClickListener() {
            @Override public void onClick(View v) { showCustomizeMenu(); }
        });
        LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) customBtn.getLayoutParams();
        clp.leftMargin = dp(8);
        customBtn.setLayoutParams(clp);
        bar.addView(customBtn);
        mainCol.addView(bar);

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        grid = new GridLayout(this);
        grid.setAlignmentMode(GridLayout.ALIGN_BOUNDS);
        scroll.addView(grid, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mainCol.addView(scroll);

        // The phone's widgets float above the icons (DesktopWidgets); empty parts of the layer pass touches through.
        FrameLayout widgetLayer = new FrameLayout(this);
        root.addView(widgetLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        cacheSeedExtra(getIntent());
        loadOrSeedLayout();
        renderGrid();
        widgets = new DesktopWidgets(this, widgetLayer);
        widgets.setOnArrangeChanged(new Runnable() {
            @Override public void run() {
                arrangeDoneBtn.setVisibility(widgets.isArranging() ? View.VISIBLE : View.GONE);
            }
        });
        widgets.restore();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (widgets != null) widgets.start();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (widgets != null) widgets.stop();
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
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateNotifButton();
        renderGrid();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        lastCols = -1;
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
        // Fallback: populate top launcher apps if seed has not arrived yet.
        items.clear();
        List<AppOption> all = installedApps();
        int cap = Math.min(20, all.size());
        for (int i = 0; i < cap; i++) items.add(DesktopItem.app(all.get(i).pkg));
        if (saveAfter && !items.isEmpty()) saveLayout();
    }

    private void saveLayout() {
        try {
            JSONArray arr = new JSONArray();
            for (DesktopItem it : items) {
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
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_LAYOUT, s).apply();
        } catch (Exception e) {
            Log.w(TAG, "saveLayout failed: " + e);
        }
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
        notifBtn.setText(count > 0 ? ("Notifications (" + count + ")") : "Notifications");
    }

    private void openShade() {
        Intent i = new Intent(this, DesktopShadeActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions ao = ActivityOptions.makeBasic();
        int did = currentDisplayId();
        if (did != Display.DEFAULT_DISPLAY) ao.setLaunchDisplayId(did);
        startActivity(i, ao.toBundle());
    }

    private void launchApp(String pkg) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) return;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions ao = ActivityOptions.makeBasic();
        int did = currentDisplayId();
        if (did != Display.DEFAULT_DISPLAY) {
            ao.setLaunchDisplayId(did);
            // A window, not the whole desktop (the phone helper makes this display default to windows): phone-like
            // width, most of the height, each one a step down-right. The same layout as the helper's DesktopWindows.
            ao.setLaunchBounds(nextWindowBounds());
        }
        try {
            startActivity(launch, ao.toBundle());
        } catch (Exception e) {
            Log.w(TAG, "launchApp " + pkg + " failed: " + e);
        }
    }

    private android.graphics.Rect nextWindowBounds() {
        android.graphics.Rect all = getWindowManager().getCurrentWindowMetrics().getBounds();
        android.graphics.Rect work = new android.graphics.Rect(0, dp(28), all.width(), all.height() - dp(60));
        int w = Math.min(dp(430), Math.round(work.width() * 0.6f));
        int h = Math.round(work.height() * 0.88f);
        int step = dp(40);
        int span = Math.max(1, Math.min(8, (work.width() - w - dp(120)) / step));
        int k = windowsOpened++ % span;
        int x = work.left + dp(120) + k * step;
        int y = work.top + dp(16) + Math.max(0, Math.min(k * step, work.height() - h - dp(16)));
        return new android.graphics.Rect(x, y, x + w, Math.min(y + h, work.bottom));
    }

    private void renderGrid() {
        if (grid == null) return;
        float density = getResources().getDisplayMetrics().density;
        int widthDp = Math.round(getResources().getDisplayMetrics().widthPixels / density);
        int cols = Math.max(5, Math.min(10, (widthDp - 40) / 104));
        // Children first: GridLayout throws if the column count drops below a child's column (FOUND 2026-12-09: the
        // Desktop crashed when its window got narrower).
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
            glp.setMargins(dp(4), dp(6), dp(4), dp(10));
            grid.addView(tile, glp);
        }
    }

    private View buildAppTile(final DesktopItem item) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(4), dp(6), dp(4), dp(6));

        ImageView iv = new ImageView(this);
        Bitmap bmp = appBitmap(item.pkg);
        if (bmp != null) iv.setImageBitmap(bmp);
        else iv.setImageResource(android.R.drawable.sym_def_app_icon);
        box.addView(iv, new LinearLayout.LayoutParams(dp(52), dp(52)));

        TextView lbl = styledLabel(appLabel(item.pkg));
        box.addView(lbl);

        box.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { launchApp(item.pkg); }
        });
        box.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { showAppContextMenu(item); return true; }
        });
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
        mini.setPadding(dp(6), dp(6), dp(6), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(0x55222530);
        bg.setStroke(dp(1), 0x44FFFFFF);
        mini.setBackground(bg);

        int count = Math.min(4, folder.pkgs.size());
        for (int i = 0; i < 4; i++) {
            ImageView iv = new ImageView(this);
            if (i < count) {
                Bitmap b = appBitmap(folder.pkgs.get(i));
                if (b != null) iv.setImageBitmap(b);
            }
            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = dp(18);
            glp.height = dp(18);
            glp.setMargins(dp(1), dp(1), dp(1), dp(1));
            mini.addView(iv, glp);
        }
        box.addView(mini, new LinearLayout.LayoutParams(dp(52), dp(52)));
        box.addView(styledLabel(folder.title));

        box.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showFolderOverlay(folder); }
        });
        box.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { showFolderContextMenu(folder); return true; }
        });
        return box;
    }

    private void showFolderOverlay(final DesktopItem folder) {
        closeFolderOverlay();
        openFolder = folder;

        folderOverlay = new FrameLayout(this);
        folderOverlay.setBackgroundColor(0x77000000);
        folderOverlay.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closeFolderOverlay(); }
        });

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

        hdr.addView(smallBtn("Rename", new View.OnClickListener() {
            @Override public void onClick(View v) { promptRenameFolder(folder); }
        }));
        TextView editBtn = smallBtn("Apps", new View.OnClickListener() {
            @Override public void onClick(View v) { promptEditFolderApps(folder); }
        });
        ((LinearLayout.LayoutParams) editBtn.getLayoutParams()).leftMargin = dp(6);
        hdr.addView(editBtn);

        TextView closeBtn = smallBtn("✕", new View.OnClickListener() {
            @Override public void onClick(View v) { closeFolderOverlay(); }
        });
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
            Bitmap bmp = appBitmap(pkg);
            if (bmp != null) iv.setImageBitmap(bmp);
            cell.addView(iv, new LinearLayout.LayoutParams(dp(48), dp(48)));
            cell.addView(styledLabel(appLabel(pkg)));
            cell.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    closeFolderOverlay();
                    launchApp(pkg);
                }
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
        final String[] opts = {"Pin Apps to Desktop…", "New Folder…", "Sync from Phone Home", "Add Widget…",
                "Arrange Widgets"};
        new AlertDialog.Builder(this)
                .setTitle("Customize Desktop")
                .setItems(opts, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) promptPinApps();
                        else if (which == 1) promptNewFolder();
                        else if (which == 3) widgets.showPicker();
                        else if (which == 4) widgets.setArranging(true);
                        else {
                            importFromPhoneSeed(true);
                            renderGrid();
                        }
                    }
                })
                .show();
    }

    private void showAppContextMenu(final DesktopItem appItem) {
        final String[] opts = {"Open", "Move into Folder…", "Remove from Desktop"};
        new AlertDialog.Builder(this)
                .setTitle(appLabel(appItem.pkg))
                .setItems(opts, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            launchApp(appItem.pkg);
                        } else if (which == 1) {
                            promptMoveAppToFolder(appItem);
                        } else {
                            items.remove(appItem);
                            saveLayout();
                            renderGrid();
                        }
                    }
                })
                .show();
    }

    private void showFolderContextMenu(final DesktopItem folder) {
        final String[] opts = {"Open Folder", "Rename Folder", "Edit Folder Apps…", "Delete Folder"};
        new AlertDialog.Builder(this)
                .setTitle(folder.title)
                .setItems(opts, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) showFolderOverlay(folder);
                        else if (which == 1) promptRenameFolder(folder);
                        else if (which == 2) promptEditFolderApps(folder);
                        else {
                            items.remove(folder);
                            closeFolderOverlay();
                            saveLayout();
                            renderGrid();
                        }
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
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String t = et.getText().toString().trim();
                        if (!t.isEmpty()) {
                            folder.title = t;
                            saveLayout();
                            renderGrid();
                            if (openFolder == folder) showFolderOverlay(folder);
                        }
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
                .setTitle("Move " + appLabel(appItem.pkg) + " to Folder")
                .setItems(names.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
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
                                    .setPositiveButton("Create", new DialogInterface.OnClickListener() {
                                        @Override public void onClick(DialogInterface d2, int w2) {
                                            List<String> ps = new ArrayList<>();
                                            ps.add(appItem.pkg);
                                            items.remove(appItem);
                                            items.add(0, DesktopItem.folder(et.getText().toString(), ps));
                                            saveLayout();
                                            renderGrid();
                                        }
                                    })
                                    .setNegativeButton("Cancel", null)
                                    .show();
                        }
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
                .setMultiChoiceItems(labels, checked, new DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(DialogInterface d, int which, boolean isChecked) {
                        checked[which] = isChecked;
                    }
                })
                .setPositiveButton("Apply", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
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
                    }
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
                .setPositiveButton("Pick Apps", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        final String title = et.getText().toString().trim();
                        final DesktopItem f = DesktopItem.folder(title.isEmpty() ? "Folder" : title, null);
                        promptEditFolderApps(f, true);
                    }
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
                .setMultiChoiceItems(labels, checked, new DialogInterface.OnMultiChoiceClickListener() {
                    @Override public void onClick(DialogInterface d, int which, boolean isChecked) {
                        checked[which] = isChecked;
                    }
                })
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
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
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static final class AppOption {
        final String pkg, label;
        AppOption(String pkg, String label) { this.pkg = pkg; this.label = label; }
    }

    private List<AppOption> installedApps() {
        PackageManager pm = getPackageManager();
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
        Collections.sort(out, new Comparator<AppOption>() {
            @Override public int compare(AppOption a, AppOption b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return out;
    }

    private static boolean isLaunchable(PackageManager pm, String pkg) {
        return pm.getLaunchIntentForPackage(pkg) != null;
    }

    private TextView topPill(String text, View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(0xAA1F222B);
        bg.setStroke(dp(1), 0x44FFFFFF);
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
        lbl.setTextSize(12);
        lbl.setGravity(Gravity.CENTER);
        lbl.setMaxLines(2);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        lbl.setShadowLayer(4f, 0f, 1f, 0xDD000000);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(5);
        lbl.setLayoutParams(lp);
        return lbl;
    }

    private String appLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    private Bitmap appBitmap(String pkg) {
        Bitmap cached = ICON_CACHE.get(pkg);
        if (cached != null) return cached;
        try {
            byte[] png = AppSync.render(getPackageManager().getApplicationIcon(pkg));
            if (png != null) {
                Bitmap b = BitmapFactory.decodeByteArray(png, 0, png.length);
                if (b != null) ICON_CACHE.put(pkg, b);
                return b;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private int dp(float dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }
}
