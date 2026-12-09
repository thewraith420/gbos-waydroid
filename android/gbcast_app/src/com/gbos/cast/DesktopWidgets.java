package com.gbos.cast;

import android.app.Activity;
import android.app.AlertDialog;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.util.SizeF;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The phone's widgets on the Offstage Desktop. GBOS Cast hosts them (AppWidgetHost) in a layer above the Desktop's
 * icons; each is placed freely and kept in preferences as {id, x, y, w, h} in dp. "Arrange widgets" shows a frame on
 * each: drag it to move, the corner handle to resize, the cross to remove.
 *
 * Binding a widget needs the widget bind permission, which the phone helper grants GBOS Cast at its start (the shell
 * may); without it Android's own "allow" dialog is asked once per widget instead.
 */
final class DesktopWidgets {
    private static final String TAG = "GBDesktopWidgets";
    private static final int HOST_ID = 0x6b05;
    static final int REQ_BIND = 901, REQ_CONFIG = 902;
    private static final String PREFS = "desktop_workspace", KEY = "widgets_v1";

    private final Activity act;
    private final AppWidgetHost host;
    private final AppWidgetManager awm;
    private final FrameLayout layer;
    private final List<Frame> frames = new ArrayList<>();
    private boolean arranging;
    private int pendingId = -1;
    private AppWidgetProviderInfo pendingInfo;
    private Runnable onArrangeChanged;

    private final class Frame extends FrameLayout {
        final int id;
        final AppWidgetHostView view;
        final FrameLayout chrome;

        Frame(int id, AppWidgetHostView view) {
            super(act);
            this.id = id;
            this.view = view;
            addView(view, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            chrome = new FrameLayout(act);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(14));
            bg.setColor(0x332F6FE4);
            bg.setStroke(dp(2), 0xFF8AB4F8);
            chrome.setBackground(bg);
            chrome.setOnTouchListener(new Mover(this, false));
            TextView close = handle("✕");
            close.setOnClickListener(v -> remove(this));
            chrome.addView(close, new LayoutParams(dp(30), dp(30), Gravity.TOP | Gravity.END));
            TextView grip = handle("⇲");
            grip.setOnTouchListener(new Mover(this, true));
            chrome.addView(grip, new LayoutParams(dp(30), dp(30), Gravity.BOTTOM | Gravity.END));
            chrome.setVisibility(arranging ? VISIBLE : GONE);
            addView(chrome, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        }
    }

    /** Drags a frame (move) or its corner (resize); saves when let go. */
    private final class Mover implements View.OnTouchListener {
        private final Frame f;
        private final boolean resize;
        private float x0, y0;
        private int a0, b0;

        Mover(Frame f, boolean resize) {
            this.f = f;
            this.resize = resize;
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) f.getLayoutParams();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    x0 = e.getRawX();
                    y0 = e.getRawY();
                    a0 = resize ? lp.width : lp.leftMargin;
                    b0 = resize ? lp.height : lp.topMargin;
                    f.bringToFront();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int dx = Math.round(e.getRawX() - x0), dy = Math.round(e.getRawY() - y0);
                    int minTop = dp(72);
                    int maxBot = Math.max(minTop + dp(60), layer.getHeight() - dp(58));
                    if (resize) {
                        lp.width = clamp(a0 + dx, dp(80), layer.getWidth() - lp.leftMargin);
                        lp.height = clamp(b0 + dy, dp(60), maxBot - lp.topMargin);
                    } else {
                        lp.leftMargin = clamp(a0 + dx, 0, layer.getWidth() - lp.width);
                        lp.topMargin = clamp(a0 + dy, minTop, maxBot - lp.height);
                    }
                    f.setLayoutParams(lp);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (resize) reportSize(f);
                    save();
                    return true;
            }
            return false;
        }
    }

    DesktopWidgets(Activity act, FrameLayout layer) {
        this.act = act;
        this.layer = layer;
        this.host = new AppWidgetHost(act.getApplicationContext(), HOST_ID);
        this.awm = AppWidgetManager.getInstance(act);
    }

    void setOnArrangeChanged(Runnable r) {
        onArrangeChanged = r;
    }

    boolean isArranging() {
        return arranging;
    }

    void start() {
        try { host.startListening(); } catch (Exception e) { Log.w(TAG, "startListening: " + e); }
    }

    void stop() {
        try { host.stopListening(); } catch (Exception e) { Log.w(TAG, "stopListening: " + e); }
    }

    /** Put back the widgets saved last time (ones whose app went away are dropped). */
    void restore() {
        try {
            JSONArray arr = new JSONArray(act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).getString(KEY, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                int id = o.getInt("id");
                AppWidgetProviderInfo info = awm.getAppWidgetInfo(id);
                if (info == null) {
                    host.deleteAppWidgetId(id);
                    continue;
                }
                add(id, info, dp(o.getInt("x")), dp(o.getInt("y")), dp(o.getInt("w")), dp(o.getInt("h")));
            }
        } catch (Exception e) {
            Log.w(TAG, "restore: " + e);
        }
    }

    void setArranging(boolean on) {
        arranging = on;
        for (Frame f : frames) f.chrome.setVisibility(on ? View.VISIBLE : View.GONE);
        if (onArrangeChanged != null) onArrangeChanged.run();
    }

    /** The phone's widgets, by app, to pick one from. */
    void showPicker() {
        final PackageManager pm = act.getPackageManager();
        final List<AppWidgetProviderInfo> all = new ArrayList<>(awm.getInstalledProviders());
        final List<String> labels = new ArrayList<>();
        final List<Integer> order = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) order.add(i);
        final String[] names = new String[all.size()];
        for (int i = 0; i < all.size(); i++) {
            AppWidgetProviderInfo w = all.get(i);
            String app;
            try {
                app = pm.getApplicationLabel(pm.getApplicationInfo(w.provider.getPackageName(), 0)).toString();
            } catch (Exception e) {
                app = w.provider.getPackageName();
            }
            String label = w.loadLabel(pm);
            names[i] = app + (label != null && !label.isEmpty() && !label.equals(app) ? " — " + label : "");
        }
        Collections.sort(order, (a, b) -> names[a].compareToIgnoreCase(names[b]));
        for (int i : order) labels.add(names[i]);
        if (order.isEmpty()) {
            Toast.makeText(act, "No widgets on this phone", Toast.LENGTH_SHORT).show();
            return;
        }
        final int dpi = act.getResources().getDisplayMetrics().densityDpi;
        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return order.size(); }
            @Override public Object getItem(int p) { return all.get(order.get(p)); }
            @Override public long getItemId(int p) { return p; }
            @Override public View getView(int p, View cv, ViewGroup parent) {
                LinearLayout row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(18), dp(10), dp(18), dp(10));
                ImageView iv = new ImageView(act);
                Drawable icon = null;
                try { icon = all.get(order.get(p)).loadIcon(act, dpi); } catch (Exception ignored) { }
                if (icon != null) iv.setImageDrawable(icon);
                row.addView(iv, new LinearLayout.LayoutParams(dp(32), dp(32)));
                TextView tv = new TextView(act);
                tv.setText(labels.get(p));
                tv.setTextSize(15);
                tv.setPadding(dp(14), 0, 0, 0);
                row.addView(tv);
                return row;
            }
        };
        new AlertDialog.Builder(act)
                .setTitle("Add a widget")
                .setAdapter(adapter, (d, which) -> addNew(all.get(order.get(which))))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void addNew(AppWidgetProviderInfo info) {
        int id = host.allocateAppWidgetId();
        boolean ok = false;
        try {
            ok = awm.bindAppWidgetIdIfAllowed(id, info.getProfile(), info.provider, null);
        } catch (Exception e) {
            Log.w(TAG, "bind: " + e);
        }
        pendingId = id;
        pendingInfo = info;
        if (!ok) {
            Intent i = new Intent(AppWidgetManager.ACTION_APPWIDGET_BIND);
            i.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id);
            i.putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider);
            i.putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, info.getProfile());
            try {
                act.startActivityForResult(i, REQ_BIND);
            } catch (Exception e) {
                cancelPending("This widget could not be added");
            }
            return;
        }
        configureOrPlace();
    }

    private void configureOrPlace() {
        AppWidgetProviderInfo info = pendingInfo;
        boolean optional = (info.widgetFeatures & AppWidgetProviderInfo.WIDGET_FEATURE_CONFIGURATION_OPTIONAL) != 0;
        if (info.configure != null && !optional) {
            try {
                host.startAppWidgetConfigureActivityForResult(act, pendingId, 0, REQ_CONFIG, null);
                return;
            } catch (Exception e) {
                Log.w(TAG, "configure: " + e);
            }
        }
        placePending();
    }

    /** From the activity's onActivityResult. True if it was ours. */
    boolean onActivityResult(int req, int res) {
        if (req != REQ_BIND && req != REQ_CONFIG) return false;
        if (pendingId < 0) return true;
        if (res != Activity.RESULT_OK) {
            cancelPending(null);
        } else if (req == REQ_BIND) {
            configureOrPlace();
        } else {
            placePending();
        }
        return true;
    }

    private void cancelPending(String why) {
        if (pendingId >= 0) host.deleteAppWidgetId(pendingId);
        pendingId = -1;
        pendingInfo = null;
        if (why != null) Toast.makeText(act, why, Toast.LENGTH_SHORT).show();
    }

    /** A new widget: placed in the first non-overlapping slot inside the right-side Widget Canvas. */
    private void placePending() {
        AppWidgetProviderInfo info = pendingInfo;
        int id = pendingId;
        pendingId = -1;
        pendingInfo = null;
        int w = info.targetCellWidth > 0 ? dp(info.targetCellWidth * 96) : Math.max(info.minWidth, dp(180));
        int h = info.targetCellHeight > 0 ? dp(info.targetCellHeight * 100) : Math.max(info.minHeight, dp(110));
        int lw = layer.getWidth() > 0 ? layer.getWidth() : act.getResources().getDisplayMetrics().widthPixels;
        int lh = layer.getHeight() > 0 ? layer.getHeight() : act.getResources().getDisplayMetrics().heightPixels;
        w = clamp(w, dp(120), Math.max(dp(120), lw * 42 / 100));
        h = clamp(h, dp(80), Math.max(dp(80), lh / 2));

        int xZone = Math.min(Math.max(dp(20), Math.round(lw * 0.55f)), Math.max(dp(20), lw - w - dp(20)));
        int xMax = Math.max(xZone, lw - w - dp(20));
        int yTop = dp(78);
        int yMax = Math.max(yTop, lh - dp(62) - h);
        int step = dp(24);
        int chosenX = -1, chosenY = -1;

        for (int cy = yTop; cy <= yMax && chosenX < 0; cy += step) {
            for (int cx = xZone; cx <= xMax; cx += step) {
                Rect cand = new Rect(cx, cy, cx + w, cy + h);
                boolean hit = false;
                for (Frame f : frames) {
                    FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) f.getLayoutParams();
                    Rect existing = new Rect(flp.leftMargin, flp.topMargin,
                            flp.leftMargin + flp.width, flp.topMargin + flp.height);
                    if (Rect.intersects(cand, existing)) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) {
                    chosenX = cx;
                    chosenY = cy;
                    break;
                }
            }
        }
        if (chosenX < 0) {
            int n = frames.size() % 6;
            chosenX = clamp(xMax - n * dp(24), xZone, xMax);
            chosenY = clamp(yTop + n * dp(28), yTop, yMax);
        }
        add(id, info, chosenX, chosenY, w, h);
        save();
    }

    private void add(int id, AppWidgetProviderInfo info, int x, int y, int w, int h) {
        AppWidgetHostView v = host.createView(act, id, info);
        v.setPadding(0, 0, 0, 0);
        Frame f = new Frame(id, v);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = x;
        lp.topMargin = y;
        layer.addView(f, lp);
        frames.add(f);
        reportSize(f);
    }

    private void remove(Frame f) {
        host.deleteAppWidgetId(f.id);
        layer.removeView(f);
        frames.remove(f);
        save();
    }

    /** Tell the widget the size it has (in dp), so it lays itself out for it. */
    private void reportSize(Frame f) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) f.getLayoutParams();
        float d = act.getResources().getDisplayMetrics().density;
        try {
            f.view.updateAppWidgetSize(new Bundle(),
                    Collections.singletonList(new SizeF(lp.width / d, lp.height / d)));
        } catch (Exception e) {
            Log.w(TAG, "size: " + e);
        }
    }

    private void save() {
        try {
            float d = act.getResources().getDisplayMetrics().density;
            JSONArray arr = new JSONArray();
            for (Frame f : frames) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) f.getLayoutParams();
                arr.put(new JSONObject().put("id", f.id)
                        .put("x", Math.round(lp.leftMargin / d)).put("y", Math.round(lp.topMargin / d))
                        .put("w", Math.round(lp.width / d)).put("h", Math.round(lp.height / d)));
            }
            act.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "save: " + e);
        }
    }

    private TextView handle(String s) {
        TextView t = new TextView(act);
        t.setText(s);
        t.setTextColor(Color.WHITE);
        t.setTextSize(14);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xFF1A73E8);
        t.setBackground(bg);
        return t;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(Math.max(lo, hi), v));
    }

    private int dp(float v) {
        return Math.round(v * act.getResources().getDisplayMetrics().density);
    }
}
