package com.gbos.cast;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Base64;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Open Windows switcher ("Recents") overlay for the Offstage Desktop display.
 * Replaces Pixel Launcher's Overview (which ignores non-default displays) and lets users
 * focus, un-minimize, minimize, or close any running window on the Desktop.
 */
public class DesktopRecentsActivity extends Activity {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    private static final class TaskEntry {
        final int id;
        final String pkg;
        final boolean visible;
        final boolean top;

        TaskEntry(int id, String pkg, boolean visible, boolean top) {
            this.id = id;
            this.pkg = pkg;
            this.visible = visible;
            this.top = top;
        }
    }

    private FrameLayout rootOverlay;
    private LinearLayout card;
    private LinearLayout listBox;
    private String rawJson = "[]";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);

        rootOverlay = new FrameLayout(this);
        rootOverlay.setBackgroundColor(0x70000000);
        rootOverlay.setOnClickListener(v -> closeOverlay());

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21B1D24);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), 0x38FFFFFF);
        card.setBackground(bg);
        card.setPadding(dp(18), dp(14), dp(18), dp(16));
        card.setClickable(true);

        card.addView(buildHeader());

        ScrollView scroll = new ScrollView(this);
        int maxH = Math.max(dp(240), Math.round(getResources().getDisplayMetrics().heightPixels * 0.62f));
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listBox, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.height = Math.min(maxH, dp(480));
        card.addView(scroll, slp);

        int wPx = getResources().getDisplayMetrics().widthPixels;
        int panelW = Math.min(dp(600), Math.max(dp(320), wPx - dp(48)));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                panelW, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.CENTER;
        rootOverlay.addView(card, clp);

        setContentView(rootOverlay);
        parseSeedExtra(getIntent());
        renderList();
        refreshAsync();
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("toggle", false)) {
            closeOverlay();
            return;
        }
        parseSeedExtra(intent);
        renderList();
        refreshAsync();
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
            closeOverlay();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            closeOverlay();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private View buildHeader() {
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(12);
        hdr.setLayoutParams(hlp);

        TextView title = new TextView(this);
        title.setText("Open Windows");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(title);

        hdr.addView(pillBtn("Show Desktop", 0xFF2D313D, v -> {
            int did = currentDisplayId();
            IO.execute(() -> CastControl.helperDesktop(getApplicationContext(), "desktop home " + did));
            closeOverlay();
        }));

        TextView closeAllBtn = pillBtn("Close All", 0xFF3E2930, v -> {
            int did = currentDisplayId();
            IO.execute(() -> CastControl.helperDesktop(getApplicationContext(), "desktop closeall " + did));
            closeOverlay();
        });
        ((LinearLayout.LayoutParams) closeAllBtn.getLayoutParams()).leftMargin = dp(8);
        hdr.addView(closeAllBtn);

        TextView closeBtn = pillBtn("✕", 0xFF2D313D, v -> closeOverlay());
        ((LinearLayout.LayoutParams) closeBtn.getLayoutParams()).leftMargin = dp(8);
        hdr.addView(closeBtn);
        return hdr;
    }

    private void parseSeedExtra(android.content.Intent intent) {
        if (intent == null) return;
        String b64 = intent.getStringExtra("tasks_b64");
        if (b64 == null || b64.isEmpty()) return;
        try {
            String json = new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8).trim();
            if (json.startsWith("[")) rawJson = json;
        } catch (Exception ignored) {}
    }

    private void refreshAsync() {
        final int did = currentDisplayId();
        IO.execute(() -> {
            String rep = CastControl.helperDesktop(getApplicationContext(), "desktop tasks " + did);
            if (rep == null || !rep.startsWith("desktop tasks ")) return;
            final String json = rep.substring("desktop tasks ".length()).trim();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                rawJson = json.startsWith("[") ? json : "[]";
                renderList();
            });
        });
    }

    private void renderList() {
        if (listBox == null) return;
        listBox.removeAllViews();
        List<TaskEntry> tasks = parseTasks(rawJson);
        if (tasks.isEmpty()) {
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setPadding(dp(12), dp(28), dp(12), dp(24));

            TextView msg = new TextView(this);
            msg.setText("No open windows on Desktop");
            msg.setTextColor(0xFFB3B8C6);
            msg.setTextSize(14);
            msg.setGravity(Gravity.CENTER);
            empty.addView(msg);

            TextView openApps = pillBtn("⁘ Open Apps", 0xFF2E5BCE, v -> {
                int did = currentDisplayId();
                IO.execute(() -> CastControl.helperDesktop(getApplicationContext(), "desktop apps " + did));
                closeOverlay();
            });
            LinearLayout.LayoutParams olp = (LinearLayout.LayoutParams) openApps.getLayoutParams();
            olp.topMargin = dp(14);
            openApps.setLayoutParams(olp);
            empty.addView(openApps);

            listBox.addView(empty);
            return;
        }

        for (final TaskEntry task : tasks) {
            listBox.addView(buildTaskRow(task));
        }
    }

    private View buildTaskRow(final TaskEntry task) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable rbg = new GradientDrawable();
        rbg.setCornerRadius(dp(12));
        rbg.setColor(task.top ? 0xFF253252 : 0xFF252832);
        rbg.setStroke(dp(1), task.top ? 0xFF5C8AFF : 0x26FFFFFF);
        row.setBackground(rbg);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(8);
        row.setLayoutParams(rlp);

        ImageView iv = new ImageView(this);
        Bitmap bmp = DesktopHomeActivity.loadAppBitmap(this, task.pkg);
        if (bmp != null) iv.setImageBitmap(bmp);
        else iv.setImageResource(android.R.drawable.sym_def_app_icon);
        row.addView(iv, new LinearLayout.LayoutParams(dp(36), dp(36)));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.leftMargin = dp(12);
        ilp.rightMargin = dp(8);
        info.setLayoutParams(ilp);

        TextView name = new TextView(this);
        name.setText(DesktopHomeActivity.loadAppLabel(this, task.pkg));
        name.setTextColor(task.visible ? Color.WHITE : 0xFFC5CAD6);
        name.setTextSize(14);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(name);

        TextView badge = new TextView(this);
        String stateText = task.top ? "Active" : (task.visible ? "Open" : "Minimized");
        int badgeColor = task.top ? 0xFF3A66D8 : (task.visible ? 0xFF2F3340 : 0xFF5C4A22);
        badge.setText(stateText);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(10);
        badge.setPadding(dp(7), dp(2), dp(7), dp(2));
        GradientDrawable bbg = new GradientDrawable();
        bbg.setCornerRadius(dp(6));
        bbg.setColor(badgeColor);
        badge.setBackground(bbg);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(4);
        info.addView(badge, blp);
        row.addView(info);

        if (task.visible) {
            TextView minBtn = pillBtn("—", 0xFF343846, v -> {
                int did = currentDisplayId();
                IO.execute(() -> {
                    CastControl.helperDesktop(getApplicationContext(), "desktop minimize " + did + " " + task.id);
                    try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                    refreshAsync();
                });
            });
            ((LinearLayout.LayoutParams) minBtn.getLayoutParams()).rightMargin = dp(6);
            row.addView(minBtn);
        }

        TextView closeBtn = pillBtn("✕", 0xFF4B2B33, v -> {
            int did = currentDisplayId();
            IO.execute(() -> {
                CastControl.helperDesktop(getApplicationContext(), "desktop close " + did + " " + task.id);
                try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                refreshAsync();
            });
        });
        row.addView(closeBtn);

        row.setOnClickListener(v -> {
            int did = currentDisplayId();
            IO.execute(() -> CastControl.helperDesktop(getApplicationContext(), "desktop focus " + did + " " + task.id));
            closeOverlay();
        });
        return row;
    }

    private List<TaskEntry> parseTasks(String json) {
        List<TaskEntry> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                int id = o.optInt("id", -1);
                String pkg = o.optString("pkg", "");
                if (id < 0 || pkg.isEmpty()) continue;
                out.add(new TaskEntry(id, pkg, o.optBoolean("visible", true), o.optBoolean("top", false)));
            }
        } catch (Exception ignored) {}
        return out;
    }

    private void closeOverlay() {
        finish();
        overridePendingTransition(0, 0);
    }

    private int currentDisplayId() {
        return getDisplay() != null ? getDisplay().getDisplayId() : Display.DEFAULT_DISPLAY;
    }

    private TextView pillBtn(String text, int color, View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setPadding(dp(11), dp(6), dp(11), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(color);
        b.setBackground(bg);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        b.setOnClickListener(onClick);
        return b;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
