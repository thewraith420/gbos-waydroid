package com.gbos.cast;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Searchable All Apps drawer ("Start Menu") overlay for the Offstage Desktop display.
 * Opens asynchronously with dark-glass styling and dark context popovers (no light AlertDialogs).
 */
public class DesktopAppsActivity extends Activity {
    private static final String TAG = "GBDesktopApps";
    private static final ExecutorService BG = Executors.newFixedThreadPool(2);

    private FrameLayout rootOverlay;
    private LinearLayout card;
    private EditText searchBox;
    private GridLayout grid;
    private FrameLayout actionPopupOverlay;
    private List<DesktopHomeActivity.AppOption> allApps = new ArrayList<>();
    private final List<DesktopHomeActivity.AppOption> filteredApps = new ArrayList<>();
    private int lastCols = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);

        rootOverlay = new FrameLayout(this);
        rootOverlay.setBackgroundColor(0x70000000);
        rootOverlay.setOnClickListener(v -> closeDrawer());

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21B1D24);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), 0x38FFFFFF);
        card.setBackground(bg);
        card.setPadding(dp(18), dp(14), dp(18), dp(16));
        card.setClickable(true);

        card.addView(buildTopRow());

        ScrollView scroll = new ScrollView(this);
        int maxH = Math.max(dp(280), Math.round(getResources().getDisplayMetrics().heightPixels * 0.72f));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, maxH);
        grid = new GridLayout(this);
        grid.setAlignmentMode(GridLayout.ALIGN_BOUNDS);
        scroll.addView(grid, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, slp);

        int wPx = getResources().getDisplayMetrics().widthPixels;
        int panelW = Math.min(dp(780), Math.max(dp(340), wPx - dp(48)));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                panelW, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.CENTER;
        rootOverlay.addView(card, clp);

        setContentView(rootOverlay);
        loadAppsAsync();
        searchBox.requestFocus();
    }

    private void loadAppsAsync() {
        BG.execute(() -> {
            final List<DesktopHomeActivity.AppOption> list =
                    DesktopHomeActivity.queryInstalledApps(getApplicationContext());
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                allApps = list;
                applyFilter(searchBox != null ? searchBox.getText().toString() : "");
            });
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("toggle", false)) {
            closeDrawer();
            return;
        }
        loadAppsAsync();
    }

    @Override
    protected void onPause() {
        super.onPause();
        overridePendingTransition(0, 0);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0
                && (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                || event.getKeyCode() == KeyEvent.KEYCODE_ESCAPE)) {
            if (closeActionPopup()) return true;
            closeDrawer();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (closeActionPopup()) return true;
            closeDrawer();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private View buildTopRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(12);
        row.setLayoutParams(rlp);

        searchBox = new EditText(this);
        searchBox.setHint("Search phone apps…");
        searchBox.setHintTextColor(0xFF9096A6);
        searchBox.setTextColor(Color.WHITE);
        searchBox.setTextSize(14);
        searchBox.setSingleLine(true);
        searchBox.setImeOptions(EditorInfo.IME_ACTION_GO);
        searchBox.setPadding(dp(14), dp(9), dp(14), dp(9));
        GradientDrawable sbg = new GradientDrawable();
        sbg.setCornerRadius(dp(12));
        sbg.setColor(0xFF282B36);
        sbg.setStroke(dp(1), 0x33FFFFFF);
        searchBox.setBackground(sbg);
        searchBox.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { applyFilter(s != null ? s.toString() : ""); }
        });
        searchBox.setOnEditorActionListener((v, actionId, event) -> {
            if (!filteredApps.isEmpty()) {
                launchApp(filteredApps.get(0).pkg);
                return true;
            }
            return false;
        });
        searchBox.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && (keyCode == KeyEvent.KEYCODE_ESCAPE || keyCode == KeyEvent.KEYCODE_BACK)) {
                if (!closeActionPopup()) closeDrawer();
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        elp.rightMargin = dp(10);
        row.addView(searchBox, elp);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setTextSize(13);
        closeBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        closeBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable cbg = new GradientDrawable();
        cbg.setCornerRadius(dp(10));
        cbg.setColor(0xFF2D313D);
        closeBtn.setBackground(cbg);
        closeBtn.setOnClickListener(v -> closeDrawer());
        row.addView(closeBtn);
        return row;
    }

    private void applyFilter(String rawQuery) {
        String q = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        filteredApps.clear();
        for (DesktopHomeActivity.AppOption opt : allApps) {
            if (q.isEmpty()
                    || opt.label.toLowerCase(Locale.ROOT).contains(q)
                    || opt.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                filteredApps.add(opt);
            }
        }
        renderGrid();
    }

    private void renderGrid() {
        if (grid == null) return;
        int panelW = Math.min(dp(780), Math.max(dp(340), getResources().getDisplayMetrics().widthPixels - dp(48)));
        int panelWDp = Math.round((panelW - dp(36)) / getResources().getDisplayMetrics().density);
        int cols = Math.max(3, Math.min(6, panelWDp / 112));
        grid.removeAllViews();
        if (cols != lastCols) {
            grid.setColumnCount(cols);
            lastCols = cols;
        }
        for (final DesktopHomeActivity.AppOption opt : filteredApps) {
            final LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(dp(6), dp(8), dp(6), dp(8));

            final ImageView iv = new ImageView(this);
            Bitmap bmp = DesktopHomeActivity.peekAppBitmap(opt.pkg);
            if (bmp != null) {
                iv.setImageBitmap(bmp);
            } else {
                iv.setImageResource(android.R.drawable.sym_def_app_icon);
                iv.setTag(opt.pkg);
                final String pkg = opt.pkg;
                BG.execute(() -> {
                    final Bitmap loaded = DesktopHomeActivity.loadAppBitmap(getApplicationContext(), pkg);
                    if (loaded == null) return;
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed() && pkg.equals(iv.getTag())) {
                            iv.setImageBitmap(loaded);
                        }
                    });
                });
            }
            cell.addView(iv, new LinearLayout.LayoutParams(dp(48), dp(48)));

            TextView lbl = new TextView(this);
            lbl.setText(opt.label);
            lbl.setTextColor(Color.WHITE);
            lbl.setTextSize(12);
            lbl.setGravity(Gravity.CENTER);
            lbl.setMaxLines(2);
            lbl.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            llp.topMargin = dp(5);
            cell.addView(lbl, llp);

            final float[] lastTouch = new float[2];
            cell.setOnTouchListener((v, e) -> {
                lastTouch[0] = e.getRawX();
                lastTouch[1] = e.getRawY();
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN
                        && (e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) {
                    showAppActions(opt, e.getRawX(), e.getRawY());
                    return true;
                }
                return false;
            });
            cell.setOnClickListener(v -> launchApp(opt.pkg));
            cell.setOnLongClickListener(v -> {
                int[] loc = new int[2];
                v.getLocationOnScreen(loc);
                float rx = lastTouch[0] > 0 ? lastTouch[0] : loc[0] + v.getWidth() * 0.5f;
                float ry = lastTouch[1] > 0 ? lastTouch[1] : loc[1] + v.getHeight() * 0.5f;
                showAppActions(opt, rx, ry);
                return true;
            });

            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = 0;
            glp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            glp.setMargins(dp(4), dp(4), dp(4), dp(8));
            grid.addView(cell, glp);
        }
    }

    private boolean closeActionPopup() {
        if (actionPopupOverlay == null) return false;
        rootOverlay.removeView(actionPopupOverlay);
        actionPopupOverlay = null;
        return true;
    }

    private void showAppActions(final DesktopHomeActivity.AppOption opt, float rawX, float rawY) {
        closeActionPopup();
        final boolean pinned = DesktopHomeActivity.isPinnedApp(this, opt.pkg);

        actionPopupOverlay = new FrameLayout(this);
        actionPopupOverlay.setOnClickListener(v -> closeActionPopup());

        LinearLayout menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(0xF61E212B);
        bg.setStroke(dp(1), 0x3AFFFFFF);
        menu.setBackground(bg);
        menu.setClickable(true);

        TextView hdr = new TextView(this);
        hdr.setText(opt.label);
        hdr.setTextColor(0xFF9EA4B3);
        hdr.setTextSize(11);
        hdr.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        hdr.setSingleLine(true);
        hdr.setEllipsize(TextUtils.TruncateAt.END);
        hdr.setPadding(dp(10), dp(4), dp(10), dp(6));
        menu.addView(hdr);

        menu.addView(menuRow("Open Window", v -> {
            closeActionPopup();
            launchApp(opt.pkg);
        }));
        menu.addView(menuRow(pinned ? "Remove from Desktop" : "Pin to Desktop", v -> {
            closeActionPopup();
            boolean nowPinned = DesktopHomeActivity.togglePinnedApp(DesktopAppsActivity.this, opt.pkg);
            Toast.makeText(DesktopAppsActivity.this,
                    nowPinned ? "Pinned to Desktop" : "Removed from Desktop",
                    Toast.LENGTH_SHORT).show();
        }));

        int menuW = dp(220);
        int wPx = getResources().getDisplayMetrics().widthPixels;
        int hPx = getResources().getDisplayMetrics().heightPixels;
        int left = Math.max(dp(12), Math.min(Math.round(rawX), wPx - menuW - dp(12)));
        int top = Math.max(dp(36), Math.min(Math.round(rawY), hPx - dp(150)));
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(menuW, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = left;
        mlp.topMargin = top;
        actionPopupOverlay.addView(menu, mlp);
        rootOverlay.addView(actionPopupOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private TextView menuRow(String label, View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(13.5f);
        tv.setPadding(dp(10), dp(9), dp(10), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(9));
        bg.setColor(0xFF282C3A);
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(onClick);
        return tv;
    }

    private void launchApp(String pkg) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) return;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions ao = ActivityOptions.makeBasic();
        int did = currentDisplayId();
        if (did != Display.DEFAULT_DISPLAY) {
            ao.setLaunchDisplayId(did);
            ao.setLaunchBounds(DesktopHomeActivity.computeNextWindowBounds(this));
        }
        try {
            startActivity(launch, ao.toBundle());
        } catch (Exception e) {
            Log.w(TAG, "launch " + pkg + " failed: " + e);
        }
        closeDrawer();
    }

    private void closeDrawer() {
        closeActionPopup();
        finish();
        overridePendingTransition(0, 0);
    }

    private int currentDisplayId() {
        return getDisplay() != null ? getDisplay().getDisplayId() : Display.DEFAULT_DISPLAY;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
