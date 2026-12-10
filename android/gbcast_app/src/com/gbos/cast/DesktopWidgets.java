package com.gbos.cast;

import android.app.Activity;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.SizeF;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Widgets on the Offstage Desktop:
 * - Always directly draggable via 1-finger click-and-drag.
 * - Selected by two-finger tap (right-click) or 380 ms long-press, showing 4-edge + 4-corner
 *   resize handles and a floating Remove pill.
 * - Dark-glass searchable Add Widget sheet (zero legacy light AlertDialogs).
 */
final class DesktopWidgets {
    private static final String TAG = "GBDesktopWidgets";
    private static final int HOST_ID = 0x6b05;
    static final int REQ_BIND = 901, REQ_CONFIG = 902;
    private static final String PREFS = "desktop_workspace", KEY = "widgets_v1";
    private static final ExecutorService PREVIEW_IO = Executors.newFixedThreadPool(2);

    private static final int EDGE_L = 1, EDGE_T = 2, EDGE_R = 4, EDGE_B = 8;

    private final Activity act;
    private final AppWidgetHost host;
    private final AppWidgetManager awm;
    private final FrameLayout layer;
    private final FrameLayout modalLayer;
    private final List<Frame> frames = new ArrayList<>();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private Frame selected;
    private SelectionChrome selectionChrome;
    private TextView removePill;
    private FrameLayout pickerOverlay;

    private int pendingId = -1;
    private AppWidgetProviderInfo pendingInfo;

    private final class Frame extends FrameLayout {
        final int id;
        final AppWidgetHostView view;

        private float downRawX, downRawY;
        private int origLeft, origTop;
        private boolean dragging;
        private boolean longPressed;
        private boolean consumingRightClick;

        private final Runnable longPressTask;

        Frame(int id, AppWidgetHostView view) {
            super(act);
            this.id = id;
            this.view = view;
            this.longPressTask = () -> {
                longPressed = true;
                long now = SystemClock.uptimeMillis();
                MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0);
                this.view.dispatchTouchEvent(cancel);
                cancel.recycle();
                select(Frame.this);
            };
            addView(view, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN
                    && (e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) {
                consumingRightClick = true;
                uiHandler.removeCallbacks(longPressTask);
                select(this);
                return true;
            }
            if (consumingRightClick) {
                int actMask = e.getActionMasked();
                if (actMask == MotionEvent.ACTION_UP || actMask == MotionEvent.ACTION_CANCEL) {
                    consumingRightClick = false;
                }
                return true;
            }
            return super.dispatchTouchEvent(e);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent e) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    uiHandler.removeCallbacks(longPressTask);
                    downRawX = e.getRawX();
                    downRawY = e.getRawY();
                    origLeft = lp.leftMargin;
                    origTop = lp.topMargin;
                    dragging = false;
                    longPressed = false;
                    uiHandler.postDelayed(longPressTask, 380);
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (longPressed || Math.hypot(e.getRawX() - downRawX, e.getRawY() - downRawY) > dp(10)) {
                        uiHandler.removeCallbacks(longPressTask);
                        dragging = true;
                        bringToFront();
                        if (selected == this) bringSelectionToFront();
                        return true;
                    }
                    return false;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    uiHandler.removeCallbacks(longPressTask);
                    return dragging || longPressed;
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    int dx = Math.round(e.getRawX() - downRawX);
                    int dy = Math.round(e.getRawY() - downRawY);
                    if (!dragging && Math.hypot(dx, dy) > dp(4)) dragging = true;
                    if (dragging || longPressed) {
                        int maxLeft = Math.max(dp(6), layerW() - lp.width - dp(6));
                        int minTop = topLimit();
                        int maxTop = Math.max(minTop, layerH() - bottomGap() - lp.height);
                        lp.leftMargin = clamp(origLeft + dx, dp(6), maxLeft);
                        lp.topMargin = clamp(origTop + dy, minTop, maxTop);
                        setLayoutParams(lp);
                        if (selected == this) syncSelectionChrome();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    uiHandler.removeCallbacks(longPressTask);
                    boolean wasDrag = dragging;
                    dragging = false;
                    longPressed = false;
                    if (wasDrag) save();
                    return true;
            }
            return super.onTouchEvent(e);
        }
    }

    /** 4-edge + 4-corner resize border drawn around the currently selected widget. */
    private final class SelectionChrome extends View {
        private final int pad = dp(14);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        private int edgeMask;
        private int origL, origT, origR, origB;
        private float downRawX, downRawY;
        private boolean moved;
        private long lastResizeReportMs;

        SelectionChrome() {
            super(act);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(dp(2));
            borderPaint.setColor(0xFF6EA8FE);

            pillFill.setStyle(Paint.Style.FILL);
            pillFill.setColor(Color.WHITE);

            pillStroke.setStyle(Paint.Style.STROKE);
            pillStroke.setStrokeWidth(dp(2));
            pillStroke.setColor(0xFF3B82F6);
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= pad * 2 || h <= pad * 2) return;
            rect.set(pad, pad, w - pad, h - pad);
            float rad = dp(14);
            c.drawRoundRect(rect, rad, rad, borderPaint);

            float cx = w * 0.5f, cy = h * 0.5f;
            float longSide = dp(28), shortSide = dp(7);
            // Edge pill handles: top, bottom, left, right
            drawPill(c, cx - longSide * 0.5f, pad - shortSide * 0.5f, longSide, shortSide, dp(4));
            drawPill(c, cx - longSide * 0.5f, h - pad - shortSide * 0.5f, longSide, shortSide, dp(4));
            drawPill(c, pad - shortSide * 0.5f, cy - longSide * 0.5f, shortSide, longSide, dp(4));
            drawPill(c, w - pad - shortSide * 0.5f, cy - longSide * 0.5f, shortSide, longSide, dp(4));

            // 4 circular corner grips
            float cr = dp(5);
            drawCorner(c, pad, pad, cr);
            drawCorner(c, w - pad, pad, cr);
            drawCorner(c, pad, h - pad, cr);
            drawCorner(c, w - pad, h - pad, cr);
        }

        private void drawPill(Canvas c, float x, float y, float w, float h, float r) {
            RectF p = new RectF(x, y, x + w, y + h);
            c.drawRoundRect(p, r, r, pillFill);
            c.drawRoundRect(p, r, r, pillStroke);
        }

        private void drawCorner(Canvas c, float x, float y, float r) {
            c.drawCircle(x, y, r, pillFill);
            c.drawCircle(x, y, r, pillStroke);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            Frame f = selected;
            if (f == null) return false;
            FrameLayout.LayoutParams fLp = (FrameLayout.LayoutParams) f.getLayoutParams();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if ((e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) {
                        clearSelection();
                        return true;
                    }
                    int inward = Math.min(dp(18), Math.min(fLp.width, fLp.height) / 4);
                    float lx = e.getX(), ly = e.getY();
                    edgeMask = 0;
                    if (lx <= pad + inward) edgeMask |= EDGE_L;
                    else if (lx >= getWidth() - pad - inward) edgeMask |= EDGE_R;
                    if (ly <= pad + inward) edgeMask |= EDGE_T;
                    else if (ly >= getHeight() - pad - inward) edgeMask |= EDGE_B;
                    origL = fLp.leftMargin;
                    origT = fLp.topMargin;
                    origR = origL + fLp.width;
                    origB = origT + fLp.height;
                    downRawX = e.getRawX();
                    downRawY = e.getRawY();
                    moved = false;
                    lastResizeReportMs = 0L;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    int dx = Math.round(e.getRawX() - downRawX);
                    int dy = Math.round(e.getRawY() - downRawY);
                    int minX = dp(6), maxX = Math.max(minX + dp(96), layerW() - dp(6));
                    int minY = topLimit(), maxY = Math.max(minY + dp(72), layerH() - bottomGap());
                    int minW = dp(96), minH = dp(72);
                    if (edgeMask != 0) {
                        int nl = origL, nt = origT, nr = origR, nb = origB;
                        if ((edgeMask & EDGE_L) != 0) nl = clamp(origL + dx, minX, origR - minW);
                        if ((edgeMask & EDGE_R) != 0) nr = clamp(origR + dx, origL + minW, maxX);
                        if ((edgeMask & EDGE_T) != 0) nt = clamp(origT + dy, minY, origB - minH);
                        if ((edgeMask & EDGE_B) != 0) nb = clamp(origB + dy, origT + minH, maxY);
                        fLp.leftMargin = nl;
                        fLp.topMargin = nt;
                        fLp.width = nr - nl;
                        fLp.height = nb - nt;
                        f.setLayoutParams(fLp);
                        syncSelectionChrome();
                        long now = SystemClock.uptimeMillis();
                        if (now - lastResizeReportMs >= 60) {
                            lastResizeReportMs = now;
                            reportSize(f);
                        }
                    } else {
                        if (!moved && Math.hypot(dx, dy) > dp(6)) moved = true;
                        if (moved) {
                            fLp.leftMargin = clamp(origL + dx, minX, Math.max(minX, maxX - fLp.width));
                            fLp.topMargin = clamp(origT + dy, minY, Math.max(minY, maxY - fLp.height));
                            f.setLayoutParams(fLp);
                            syncSelectionChrome();
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (edgeMask != 0) {
                        reportSize(f);
                        save();
                    } else if (moved) {
                        save();
                    } else {
                        clearSelection();
                    }
                    return true;
            }
            return false;
        }
    }

    DesktopWidgets(Activity act, FrameLayout layer, FrameLayout modalLayer) {
        this.act = act;
        this.layer = layer;
        this.modalLayer = modalLayer;
        this.host = new AppWidgetHost(act.getApplicationContext(), HOST_ID);
        this.awm = AppWidgetManager.getInstance(act);
    }

    boolean hasSelection() {
        return selected != null;
    }

    boolean clearSelection() {
        if (selected == null && selectionChrome == null && removePill == null) return false;
        selected = null;
        if (selectionChrome != null) {
            layer.removeView(selectionChrome);
            selectionChrome = null;
        }
        if (removePill != null) {
            layer.removeView(removePill);
            removePill = null;
        }
        return true;
    }

    boolean isTouchInsideSelection(float rawX, float rawY) {
        if (selected == null) return false;
        if (inViewRaw(selected, dp(22), rawX, rawY)) return true;
        return removePill != null && inViewRaw(removePill, dp(6), rawX, rawY);
    }

    private static boolean inViewRaw(View v, int padPx, float rawX, float rawY) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return rawX >= loc[0] - padPx && rawX <= loc[0] + v.getWidth() + padPx
                && rawY >= loc[1] - padPx && rawY <= loc[1] + v.getHeight() + padPx;
    }

    private void select(final Frame f) {
        if (f == null) return;
        selected = f;
        f.bringToFront();
        if (selectionChrome == null) {
            selectionChrome = new SelectionChrome();
            layer.addView(selectionChrome);
        }
        if (removePill == null) {
            removePill = new TextView(act);
            removePill.setText("✕ Remove");
            removePill.setTextColor(0xFFFF8B8B);
            removePill.setTextSize(11.5f);
            removePill.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            removePill.setPadding(dp(11), dp(5), dp(11), dp(5));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(10));
            bg.setColor(0xEE222530);
            bg.setStroke(dp(1), 0x44FFFFFF);
            removePill.setBackground(bg);
            layer.addView(removePill);
        }
        removePill.setOnClickListener(v -> {
            Frame target = selected;
            clearSelection();
            if (target != null) remove(target);
        });
        syncSelectionChrome();
        bringSelectionToFront();
    }

    private void bringSelectionToFront() {
        if (selectionChrome != null) selectionChrome.bringToFront();
        if (removePill != null) removePill.bringToFront();
    }

    private void syncSelectionChrome() {
        if (selected == null || selectionChrome == null) return;
        FrameLayout.LayoutParams fLp = (FrameLayout.LayoutParams) selected.getLayoutParams();
        int pad = dp(14);
        FrameLayout.LayoutParams cLp = new FrameLayout.LayoutParams(
                fLp.width + pad * 2, fLp.height + pad * 2);
        cLp.leftMargin = fLp.leftMargin - pad;
        cLp.topMargin = fLp.topMargin - pad;
        selectionChrome.setLayoutParams(cLp);
        selectionChrome.invalidate();

        if (removePill != null) {
            removePill.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int pw = Math.max(dp(84), removePill.getMeasuredWidth());
            int ph = Math.max(dp(28), removePill.getMeasuredHeight());
            int maxLeft = Math.max(dp(8), layerW() - pw - dp(8));
            int rx = clamp(fLp.leftMargin + fLp.width - pw, dp(8), maxLeft);
            int ry = fLp.topMargin >= dp(112)
                    ? (fLp.topMargin - ph - dp(8))
                    : Math.min(layerH() - bottomGap() - ph, fLp.topMargin + fLp.height + dp(8));
            FrameLayout.LayoutParams rLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.leftMargin = rx;
            rLp.topMargin = Math.max(topLimit(), ry);
            removePill.setLayoutParams(rLp);
        }
    }

    void start() {
        try { host.startListening(); } catch (Exception e) { Log.w(TAG, "startListening: " + e); }
    }

    void stop() {
        try { host.stopListening(); } catch (Exception e) { Log.w(TAG, "stopListening: " + e); }
    }

    /** Put back saved widgets (dropping any whose app was uninstalled). */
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

    boolean closePickerIfOpen() {
        if (pickerOverlay == null) return false;
        modalLayer.removeView(pickerOverlay);
        pickerOverlay = null;
        return true;
    }

    private static final class PickerEntry {
        final AppWidgetProviderInfo info;
        final String pkg;
        final String appName;
        final String widgetLabel;
        final String sizeBadge;

        PickerEntry(AppWidgetProviderInfo info, String pkg, String appName, String widgetLabel, String sizeBadge) {
            this.info = info;
            this.pkg = pkg;
            this.appName = appName;
            this.widgetLabel = widgetLabel;
            this.sizeBadge = sizeBadge;
        }
    }

    /** Sleek dark-glass searchable widget picker rendered in modalLayer. */
    void showPicker() {
        closePickerIfOpen();
        clearSelection();
        final PackageManager pm = act.getPackageManager();
        final List<AppWidgetProviderInfo> raw = awm.getInstalledProviders();
        final List<PickerEntry> entries = new ArrayList<>(raw.size());
        for (AppWidgetProviderInfo w : raw) {
            String pkg = w.provider.getPackageName();
            String app;
            try {
                app = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            } catch (Exception e) {
                app = pkg;
            }
            String lbl = w.loadLabel(pm);
            if (lbl == null) lbl = "";
            int cw = w.targetCellWidth > 0 ? w.targetCellWidth
                    : Math.max(1, Math.round(Math.max(w.minWidth, dp(140)) / (float) dp(86)));
            int ch = w.targetCellHeight > 0 ? w.targetCellHeight
                    : Math.max(1, Math.round(Math.max(w.minHeight, dp(90)) / (float) dp(86)));
            entries.add(new PickerEntry(w, pkg, app, lbl, cw + " × " + ch));
        }
        Collections.sort(entries, (a, b) -> {
            int c = a.appName.compareToIgnoreCase(b.appName);
            return c != 0 ? c : a.widgetLabel.compareToIgnoreCase(b.widgetLabel);
        });
        if (entries.isEmpty()) {
            Toast.makeText(act, "No widgets on this phone", Toast.LENGTH_SHORT).show();
            return;
        }

        pickerOverlay = new FrameLayout(act);
        pickerOverlay.setBackgroundColor(0x72000000);
        pickerOverlay.setOnClickListener(v -> closePickerIfOpen());

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cbg = new GradientDrawable();
        cbg.setCornerRadius(dp(20));
        cbg.setColor(0xF41B1D24);
        cbg.setStroke(dp(1), 0x38FFFFFF);
        card.setBackground(cbg);
        card.setPadding(dp(18), dp(14), dp(18), dp(16));
        card.setClickable(true);

        // Header: Add Widget + Search + Close
        LinearLayout hdr = new LinearLayout(act);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(12);
        hdr.setLayoutParams(hlp);

        TextView title = new TextView(act);
        title.setText("Add Widget");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        hdr.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        EditText search = new EditText(act);
        search.setHint("Search widgets…");
        search.setHintTextColor(0xFF9096A6);
        search.setTextColor(Color.WHITE);
        search.setTextSize(13.5f);
        search.setSingleLine(true);
        search.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable sbg = new GradientDrawable();
        sbg.setCornerRadius(dp(12));
        sbg.setColor(0xFF282B36);
        sbg.setStroke(dp(1), 0x33FFFFFF);
        search.setBackground(sbg);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = dp(14);
        slp.rightMargin = dp(10);
        hdr.addView(search, slp);

        TextView closeBtn = new TextView(act);
        closeBtn.setText("✕");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setTextSize(13);
        closeBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        closeBtn.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable clbg = new GradientDrawable();
        clbg.setCornerRadius(dp(10));
        clbg.setColor(0xFF2D313D);
        closeBtn.setBackground(clbg);
        closeBtn.setOnClickListener(v -> closePickerIfOpen());
        hdr.addView(closeBtn);
        card.addView(hdr);

        ScrollView sv = new ScrollView(act);
        final GridLayout grid = new GridLayout(act);
        grid.setColumnCount(2);
        sv.addView(grid, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int wPx = act.getResources().getDisplayMetrics().widthPixels;
        int hPx = act.getResources().getDisplayMetrics().heightPixels;
        int cardW = Math.min(dp(680), Math.max(dp(340), wPx - dp(48)));
        int cardH = Math.min(dp(560), Math.max(dp(280), Math.round(hPx * 0.78f)));
        card.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardH - dp(76)));

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.CENTER;
        pickerOverlay.addView(card, plp);
        modalLayer.addView(pickerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final Runnable renderCards = new Runnable() {
            @Override
            public void run() {
                String q = search.getText() != null ? search.getText().toString().trim().toLowerCase(Locale.ROOT) : "";
                grid.removeAllViews();
                final int dpi = act.getResources().getDisplayMetrics().densityDpi;
                for (final PickerEntry pe : entries) {
                    if (!q.isEmpty()
                            && !pe.appName.toLowerCase(Locale.ROOT).contains(q)
                            && !pe.widgetLabel.toLowerCase(Locale.ROOT).contains(q)
                            && !pe.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                        continue;
                    }
                    LinearLayout itemCard = new LinearLayout(act);
                    itemCard.setOrientation(LinearLayout.VERTICAL);
                    itemCard.setPadding(dp(12), dp(10), dp(12), dp(10));
                    GradientDrawable ibg = new GradientDrawable();
                    ibg.setCornerRadius(dp(14));
                    ibg.setColor(0xFF252834);
                    ibg.setStroke(dp(1), 0x24FFFFFF);
                    itemCard.setBackground(ibg);

                    LinearLayout topRow = new LinearLayout(act);
                    topRow.setOrientation(LinearLayout.HORIZONTAL);
                    topRow.setGravity(Gravity.CENTER_VERTICAL);

                    final ImageView iv = new ImageView(act);
                    Bitmap cached = DesktopHomeActivity.peekAppBitmap(pe.pkg);
                    if (cached != null) {
                        iv.setImageBitmap(cached);
                    } else {
                        iv.setImageResource(android.R.drawable.sym_def_app_icon);
                        iv.setTag(pe.pkg);
                        PREVIEW_IO.execute(() -> {
                            final Bitmap bmp = DesktopHomeActivity.loadAppBitmap(act.getApplicationContext(), pe.pkg);
                            if (bmp == null) return;
                            uiHandler.post(() -> {
                                if (pickerOverlay != null && pe.pkg.equals(iv.getTag())) iv.setImageBitmap(bmp);
                            });
                        });
                    }
                    topRow.addView(iv, new LinearLayout.LayoutParams(dp(32), dp(32)));

                    LinearLayout texts = new LinearLayout(act);
                    texts.setOrientation(LinearLayout.VERTICAL);
                    LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    tlp.leftMargin = dp(10);
                    tlp.rightMargin = dp(8);
                    texts.setLayoutParams(tlp);

                    TextView appTv = new TextView(act);
                    appTv.setText(pe.appName);
                    appTv.setTextColor(Color.WHITE);
                    appTv.setTextSize(13);
                    appTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                    appTv.setSingleLine(true);
                    appTv.setEllipsize(TextUtils.TruncateAt.END);
                    texts.addView(appTv);

                    if (!pe.widgetLabel.isEmpty() && !pe.widgetLabel.equals(pe.appName)) {
                        TextView subTv = new TextView(act);
                        subTv.setText(pe.widgetLabel);
                        subTv.setTextColor(0xFFAEB4C4);
                        subTv.setTextSize(11.5f);
                        subTv.setSingleLine(true);
                        subTv.setEllipsize(TextUtils.TruncateAt.END);
                        texts.addView(subTv);
                    }
                    topRow.addView(texts);

                    TextView sizePill = new TextView(act);
                    sizePill.setText(pe.sizeBadge);
                    sizePill.setTextColor(0xFFD5DCF0);
                    sizePill.setTextSize(10.5f);
                    sizePill.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                    sizePill.setPadding(dp(7), dp(3), dp(7), dp(3));
                    GradientDrawable szBg = new GradientDrawable();
                    szBg.setCornerRadius(dp(6));
                    szBg.setColor(0xFF32384A);
                    sizePill.setBackground(szBg);
                    topRow.addView(sizePill);

                    itemCard.addView(topRow);

                    final ImageView previewIv = new ImageView(act);
                    previewIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    previewIv.setVisibility(View.GONE);
                    LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(86));
                    prLp.topMargin = dp(8);
                    itemCard.addView(previewIv, prLp);

                    PREVIEW_IO.execute(() -> {
                        Drawable prev = null;
                        try { prev = pe.info.loadPreviewImage(act, dpi); } catch (Throwable ignored) {}
                        if (prev == null) return;
                        final Drawable finalPrev = prev;
                        uiHandler.post(() -> {
                            if (pickerOverlay == null) return;
                            previewIv.setImageDrawable(finalPrev);
                            previewIv.setVisibility(View.VISIBLE);
                        });
                    });

                    itemCard.setOnClickListener(v -> {
                        closePickerIfOpen();
                        addNew(pe.info);
                    });

                    GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
                    glp.width = 0;
                    glp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
                    glp.setMargins(dp(5), dp(5), dp(5), dp(5));
                    grid.addView(itemCard, glp);
                }
            }
        };

        renderCards.run();
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { renderCards.run(); }
        });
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

    /** Place a new widget in the first non-overlapping right-side slot and select it for easy resizing. */
    private void placePending() {
        AppWidgetProviderInfo info = pendingInfo;
        int id = pendingId;
        pendingId = -1;
        pendingInfo = null;
        int w = info.targetCellWidth > 0 ? dp(info.targetCellWidth * 96) : Math.max(info.minWidth, dp(180));
        int h = info.targetCellHeight > 0 ? dp(info.targetCellHeight * 100) : Math.max(info.minHeight, dp(110));
        int lw = layerW(), lh = layerH();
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
        Frame placed = add(id, info, chosenX, chosenY, w, h);
        save();
        if (placed != null) {
            layer.post(() -> select(placed));
        }
    }

    private Frame add(int id, AppWidgetProviderInfo info, int x, int y, int w, int h) {
        AppWidgetHostView v = host.createView(act, id, info);
        v.setPadding(0, 0, 0, 0);
        Frame f = new Frame(id, v);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = clamp(x, dp(6), Math.max(dp(6), layerW() - w - dp(6)));
        lp.topMargin = clamp(y, topLimit(), Math.max(topLimit(), layerH() - bottomGap() - h));
        layer.addView(f, lp);
        frames.add(f);
        reportSize(f);
        return f;
    }

    private void remove(Frame f) {
        if (selected == f) clearSelection();
        host.deleteAppWidgetId(f.id);
        layer.removeView(f);
        frames.remove(f);
        save();
    }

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

    private int layerW() {
        return layer.getWidth() > 0 ? layer.getWidth() : act.getResources().getDisplayMetrics().widthPixels;
    }

    /** Widgets stay below the top panel, and above the taskbar when the Desktop has one. */
    private int topLimit() {
        return dp(DesktopHomeActivity.systemBars ? 72 : 56);
    }

    private int bottomGap() {
        return dp(DesktopHomeActivity.systemBars ? 58 : 12);
    }

    private int layerH() {
        return layer.getHeight() > 0 ? layer.getHeight() : act.getResources().getDisplayMetrics().heightPixels;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(Math.max(lo, hi), v));
    }

    private int dp(float v) {
        return Math.round(v * act.getResources().getDisplayMetrics().density);
    }
}
