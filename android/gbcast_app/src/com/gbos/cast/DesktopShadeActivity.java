package com.gbos.cast;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Native Notification & Quick Settings shade overlay rendered inside the Offstage Desktop VirtualDisplay.
 * Pixel 7 Android 17 pins SystemUI's NotificationShade to Display 0 for shell virtual displays; this provides
 * live notifications, inline reply, media playback controls, DND/Wi-Fi/Bluetooth/Settings quick tiles, and
 * volume directly inside the Desktop window.
 */
public class DesktopShadeActivity extends Activity {
    private static final String TAG = "GBDesktopShade";
    private static volatile DesktopShadeActivity openInstance;
    private static final Map<String, Bitmap> ICON_CACHE = new HashMap<>();

    private FrameLayout rootOverlay;
    private LinearLayout card;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);
        openInstance = this;

        rootOverlay = new FrameLayout(this);
        rootOverlay.setBackgroundColor(0x44000000);
        rootOverlay.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closeShade(); }
        });

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xF21B1C22);
        cardBg.setCornerRadius(dp(18));
        cardBg.setStroke(dp(1), 0x38FFFFFF);
        card.setBackground(cardBg);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setClickable(true);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                dp(420), ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.TOP | Gravity.END;
        rootOverlay.addView(card, clp);

        rootOverlay.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
                // follows the bars' real insets; a Desktop without the system bars has the top panel at the top
                int top = Math.max(sys.top + dp(46), dp(58));
                int bottom = Math.max(sys.bottom + dp(8), dp(12));
                v.setPadding(dp(16), top, dp(16), bottom);
                updateCardWidth();
                return insets;
            }
        });
        rootOverlay.setPadding(dp(16), dp(74), dp(16), dp(64));

        setContentView(rootOverlay);
        updateCardWidth();
        rebuildContent();
    }

    @Override
    protected void onPause() {
        super.onPause();
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        openInstance = this;
        rebuildContent();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("toggle", false)) {
            closeShade();
            return;
        }
        rebuildContent();
    }

    @Override
    protected void onDestroy() {
        if (openInstance == this) openInstance = null;
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0
                && (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                || event.getKeyCode() == KeyEvent.KEYCODE_ESCAPE)) {
            closeShade();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_ESCAPE || keyCode == KeyEvent.KEYCODE_BACK) {
            closeShade();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void updateCardWidth() {
        if (card == null) return;
        int wPx = getResources().getDisplayMetrics().widthPixels;
        int targetW = Math.min(dp(420), Math.max(dp(300), wPx - dp(32)));
        ViewGroup.LayoutParams lp = card.getLayoutParams();
        if (lp != null && lp.width != targetW) {
            lp.width = targetW;
            card.setLayoutParams(lp);
        }
    }

    private void closeShade() {
        finish();
        overridePendingTransition(0, 0);
    }

    private int currentDisplayId() {
        return getDisplay() != null ? getDisplay().getDisplayId() : Display.DEFAULT_DISPLAY;
    }

    private void launchOnCurrentDisplay(Intent intent) {
        if (intent == null) return;
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityOptions ao = ActivityOptions.makeBasic();
            int did = currentDisplayId();
            if (did != Display.DEFAULT_DISPLAY) ao.setLaunchDisplayId(did);
            startActivity(intent, ao.toBundle());
        } catch (Exception e) {
            Log.w(TAG, "launch failed: " + e);
        }
    }

    private void rebuildContent() {
        card.removeAllViews();
        card.addView(buildHeader());
        card.addView(buildQuickTiles());
        card.addView(buildVolumeRow());
        View mediaCard = buildMediaCard();
        if (mediaCard != null) card.addView(mediaCard);
        card.addView(buildNotificationsSection());
    }

    private View buildHeader() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(10);
        row.setLayoutParams(rlp);

        String now = new SimpleDateFormat("EEE, MMM d  •  h:mm a", Locale.getDefault()).format(new Date());
        BatteryManager bm = getSystemService(BatteryManager.class);
        int pct = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
        boolean charging = bm != null && bm.isCharging();
        String batt = pct >= 0 ? ("   " + pct + "%" + (charging ? " ⚡" : "")) : "";

        TextView title = new TextView(this);
        title.setText(now + batt);
        title.setTextColor(0xFFF2F2F7);
        title.setTextSize(14);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(title);

        row.addView(pillButton("Settings", 0xFF2D303A, new View.OnClickListener() {
            @Override public void onClick(View v) {
                launchOnCurrentDisplay(new Intent(Settings.ACTION_SETTINGS));
                closeShade();
            }
        }));

        TextView closeBtn = pillButton("✕", 0xFF2D303A, new View.OnClickListener() {
            @Override public void onClick(View v) { closeShade(); }
        });
        LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) closeBtn.getLayoutParams();
        clp.leftMargin = dp(8);
        closeBtn.setLayoutParams(clp);
        row.addView(closeBtn);
        return row;
    }

    private View buildQuickTiles() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(10);
        row.setLayoutParams(rlp);

        boolean wifiOn = false;
        try {
            WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
            wifiOn = wm != null && wm.isWifiEnabled();
        } catch (Exception ignored) {}

        NotifListener nl = NotifListener.instance;
        boolean dndOn = nl != null && nl.getCurrentInterruptionFilter() != NotificationListenerService.INTERRUPTION_FILTER_ALL;

        row.addView(tileButton("Wi-Fi", wifiOn ? "On" : "Settings", wifiOn, new View.OnClickListener() {
            @Override public void onClick(View v) {
                launchOnCurrentDisplay(new Intent(Settings.ACTION_WIFI_SETTINGS));
                closeShade();
            }
        }), tileLp(0));

        row.addView(tileButton("Bluetooth", "Manage", false, new View.OnClickListener() {
            @Override public void onClick(View v) {
                launchOnCurrentDisplay(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                closeShade();
            }
        }), tileLp(dp(6)));

        row.addView(tileButton("DND", dndOn ? "On" : "Off", dndOn, new View.OnClickListener() {
            @Override public void onClick(View v) {
                NotifListener l = NotifListener.instance;
                if (l != null) {
                    boolean currentlyOn = l.getCurrentInterruptionFilter()
                            != NotificationListenerService.INTERRUPTION_FILTER_ALL;
                    l.requestInterruptionFilter(currentlyOn
                            ? NotificationListenerService.INTERRUPTION_FILTER_ALL
                            : NotificationListenerService.INTERRUPTION_FILTER_PRIORITY);
                    card.postDelayed(new Runnable() {
                        @Override public void run() { rebuildContent(); }
                    }, 120);
                } else {
                    launchOnCurrentDisplay(new Intent(Settings.ACTION_SOUND_SETTINGS));
                    closeShade();
                }
            }
        }), tileLp(dp(6)));

        row.addView(tileButton("Desktop", "Home", false, new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent h = new Intent(DesktopShadeActivity.this, DesktopHomeActivity.class);
                launchOnCurrentDisplay(h);
                closeShade();
            }
        }), tileLp(dp(6)));

        return row;
    }

    private LinearLayout.LayoutParams tileLp(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = leftMargin;
        return lp;
    }

    private View tileButton(String title, String sub, boolean active, View.OnClickListener onClick) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(active ? 0xFF3A5FCD : 0xFF282A33);
        box.setBackground(bg);
        box.setOnClickListener(onClick);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(12);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        t.setSingleLine(true);
        box.addView(t);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(active ? 0xFFDDE6FF : 0xFF9EA4B3);
        s.setTextSize(11);
        s.setSingleLine(true);
        box.addView(s);
        return box;
    }

    private View buildVolumeRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(0xFF252730);
        row.setBackground(bg);
        row.setPadding(dp(12), dp(6), dp(12), dp(6));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(10);
        row.setLayoutParams(rlp);

        TextView lbl = new TextView(this);
        lbl.setText("Media");
        lbl.setTextColor(0xFFC5CAD6);
        lbl.setTextSize(12);
        lbl.setPadding(0, 0, dp(8), 0);
        row.addView(lbl);

        final AudioManager am = getSystemService(AudioManager.class);
        SeekBar bar = new SeekBar(this);
        if (am != null) {
            bar.setMax(Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)));
            bar.setProgress(am.getStreamVolume(AudioManager.STREAM_MUSIC));
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (fromUser) am.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0);
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {}
            });
        }
        bar.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(bar);
        return row;
    }

    private View buildMediaCard() {
        MediaController active = findMediaController();
        if (active == null) return null;
        MediaMetadata md = active.getMetadata();
        PlaybackState st = active.getPlaybackState();
        if (md == null) return null;

        String title = textOrEmpty(md.getText(MediaMetadata.METADATA_KEY_TITLE));
        if (title.isEmpty()) title = textOrEmpty(md.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE));
        String artist = textOrEmpty(md.getText(MediaMetadata.METADATA_KEY_ARTIST));
        if (title.isEmpty() && artist.isEmpty()) return null;

        final MediaController controller = active;
        final boolean playing = st != null && st.getState() == PlaybackState.STATE_PLAYING;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(0xFF252834);
        box.setBackground(bg);
        box.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = dp(10);
        box.setLayoutParams(blp);

        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.VERTICAL);
        meta.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView t = new TextView(this);
        t.setText(title.isEmpty() ? appLabel(controller.getPackageName()) : title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        meta.addView(t);

        TextView sub = new TextView(this);
        sub.setText(artist.isEmpty() ? appLabel(controller.getPackageName()) : artist);
        sub.setTextColor(0xFF9EA4B3);
        sub.setTextSize(11);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        meta.addView(sub);
        box.addView(meta);

        box.addView(mediaBtn("⏮", new View.OnClickListener() {
            @Override public void onClick(View v) { controller.getTransportControls().skipToPrevious(); }
        }));
        box.addView(mediaBtn(playing ? "⏸" : "▶", new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (playing) controller.getTransportControls().pause();
                else controller.getTransportControls().play();
                card.postDelayed(new Runnable() {
                    @Override public void run() { rebuildContent(); }
                }, 180);
            }
        }));
        box.addView(mediaBtn("⏭", new View.OnClickListener() {
            @Override public void onClick(View v) { controller.getTransportControls().skipToNext(); }
        }));
        return box;
    }

    private TextView mediaBtn(String sym, View.OnClickListener onClick) {
        TextView b = pillButton(sym, 0xFF343846, onClick);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) b.getLayoutParams();
        lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private MediaController findMediaController() {
        try {
            MediaSessionManager msm = getSystemService(MediaSessionManager.class);
            if (msm == null) return null;
            List<MediaController> list = msm.getActiveSessions(new ComponentName(this, NotifListener.class));
            if (list == null || list.isEmpty()) return null;
            for (MediaController c : list) {
                PlaybackState st = c.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) return c;
            }
            return list.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private View buildNotificationsSection() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);

        final List<StatusBarNotification> items = activeNotifications();
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(6);
        hdr.setLayoutParams(hlp);

        TextView label = new TextView(this);
        label.setText("NOTIFICATIONS (" + items.size() + ")");
        label.setTextColor(0xFF9EA4B3);
        label.setTextSize(11);
        label.setLetterSpacing(0.06f);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        label.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(label);

        if (!items.isEmpty()) {
            hdr.addView(pillButton("Clear all", 0xFF2D303A, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    NotifListener nl = NotifListener.instance;
                    if (nl == null) return;
                    for (StatusBarNotification sbn : items) {
                        if (sbn.isClearable()) {
                            try { nl.cancelNotification(sbn.getKey()); } catch (Exception ignored) {}
                        }
                    }
                    card.postDelayed(new Runnable() {
                        @Override public void run() { rebuildContent(); }
                    }, 150);
                }
            }));
        }
        wrap.addView(hdr);

        ScrollView sv = new ScrollView(this);
        int maxH = Math.max(dp(180), getResources().getDisplayMetrics().heightPixels / 2);
        sv.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, maxH));

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        if (NotifListener.instance == null) {
            TextView empty = new TextView(this);
            empty.setText("Grant Notification access to GBOS Cast on your phone to see notifications here.");
            empty.setTextColor(0xFF9EA4B3);
            empty.setTextSize(12);
            empty.setPadding(dp(4), dp(12), dp(4), dp(12));
            list.addView(empty);
        } else if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No active notifications");
            empty.setTextColor(0xFF9EA4B3);
            empty.setTextSize(12);
            empty.setPadding(dp(4), dp(14), dp(4), dp(14));
            list.addView(empty);
        } else {
            for (StatusBarNotification sbn : items) {
                list.addView(buildNotificationRow(sbn));
            }
        }
        sv.addView(list);
        wrap.addView(sv);
        return wrap;
    }

    private List<StatusBarNotification> activeNotifications() {
        List<StatusBarNotification> out = new ArrayList<>();
        NotifListener nl = NotifListener.instance;
        if (nl == null) return out;
        try {
            StatusBarNotification[] all = nl.getActiveNotifications();
            if (all == null) return out;
            Arrays.sort(all, new Comparator<StatusBarNotification>() {
                @Override public int compare(StatusBarNotification a, StatusBarNotification b) {
                    return Long.compare(b.getPostTime(), a.getPostTime());
                }
            });
            for (StatusBarNotification sbn : all) {
                if (sbn == null || sbn.getNotification() == null) continue;
                if ((sbn.getNotification().flags & Notification.FLAG_GROUP_SUMMARY) != 0) continue;
                if ("com.gbos.cast".equals(sbn.getPackageName())) continue;
                out.add(sbn);
            }
        } catch (Exception e) {
            Log.w(TAG, "getActiveNotifications failed: " + e);
        }
        return out;
    }

    private View buildNotificationRow(final StatusBarNotification sbn) {
        final Notification n = sbn.getNotification();
        final String pkg = sbn.getPackageName();

        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(0xFF262832);
        box.setBackground(bg);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = dp(8);
        box.setLayoutParams(blp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        Bitmap iconBmp = appBitmap(pkg);
        if (iconBmp != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(iconBmp);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(20), dp(20));
            ilp.rightMargin = dp(8);
            top.addView(iv, ilp);
        }

        String rel = DateUtils.getRelativeTimeSpanString(
                sbn.getPostTime(), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString();
        TextView appTv = new TextView(this);
        appTv.setText(appLabel(pkg) + "  •  " + rel);
        appTv.setTextColor(0xFF9EA4B3);
        appTv.setTextSize(11);
        appTv.setSingleLine(true);
        appTv.setEllipsize(TextUtils.TruncateAt.END);
        appTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(appTv);

        if (sbn.isClearable()) {
            TextView x = new TextView(this);
            x.setText("✕");
            x.setTextColor(0xFF9EA4B3);
            x.setTextSize(12);
            x.setPadding(dp(8), dp(2), dp(4), dp(2));
            x.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    NotifListener nl = NotifListener.instance;
                    if (nl != null) {
                        try { nl.cancelNotification(sbn.getKey()); } catch (Exception ignored) {}
                        card.postDelayed(new Runnable() {
                            @Override public void run() { rebuildContent(); }
                        }, 120);
                    }
                }
            });
            top.addView(x);
        }
        box.addView(top);

        Bundle x = n.extras;
        CharSequence titleCs = x != null ? x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) : null;
        if (titleCs == null && x != null) titleCs = x.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence bodyCs = x != null ? x.getCharSequence(Notification.EXTRA_BIG_TEXT) : null;
        if (bodyCs == null && x != null) bodyCs = x.getCharSequence(Notification.EXTRA_TEXT);

        if (titleCs != null && titleCs.length() > 0) {
            TextView tv = new TextView(this);
            tv.setText(titleCs.toString());
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(13);
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tv.setPadding(0, dp(4), 0, 0);
            tv.setMaxLines(2);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(tv);
        }
        if (bodyCs != null && bodyCs.length() > 0) {
            TextView bv = new TextView(this);
            bv.setText(bodyCs.toString());
            bv.setTextColor(0xFFD0D4DF);
            bv.setTextSize(12);
            bv.setPadding(0, dp(2), 0, 0);
            bv.setMaxLines(3);
            bv.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(bv);
        }

        box.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { fireNotification(sbn); }
        });

        final Notification.Action replyAct = findReplyAction(n);
        if (replyAct != null) {
            final LinearLayout replyRow = new LinearLayout(this);
            replyRow.setOrientation(LinearLayout.HORIZONTAL);
            replyRow.setGravity(Gravity.CENTER_VERTICAL);
            replyRow.setVisibility(View.GONE);
            LinearLayout.LayoutParams rrlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rrlp.topMargin = dp(8);
            replyRow.setLayoutParams(rrlp);

            final EditText input = new EditText(this);
            input.setHint("Reply…");
            input.setTextColor(Color.WHITE);
            input.setHintTextColor(0xFF8C92A3);
            input.setTextSize(12);
            GradientDrawable ibg = new GradientDrawable();
            ibg.setColor(0xFF1A1C22);
            ibg.setCornerRadius(dp(8));
            input.setBackground(ibg);
            input.setPadding(dp(10), dp(6), dp(10), dp(6));
            input.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            replyRow.addView(input);

            TextView sendBtn = pillButton("Send", 0xFF3A5FCD, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    String txt = input.getText().toString().trim();
                    if (txt.isEmpty()) return;
                    sendInlineReply(replyAct, txt);
                    input.setText("");
                    replyRow.setVisibility(View.GONE);
                    card.postDelayed(new Runnable() {
                        @Override public void run() { rebuildContent(); }
                    }, 250);
                }
            });
            LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) sendBtn.getLayoutParams();
            slp.leftMargin = dp(6);
            sendBtn.setLayoutParams(slp);
            replyRow.addView(sendBtn);

            TextView toggleReply = pillButton("Reply", 0xFF343846, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    replyRow.setVisibility(replyRow.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
                }
            });
            LinearLayout.LayoutParams tlp = (LinearLayout.LayoutParams) toggleReply.getLayoutParams();
            tlp.topMargin = dp(6);
            toggleReply.setLayoutParams(tlp);

            box.addView(toggleReply);
            box.addView(replyRow);
        }

        return box;
    }

    private void fireNotification(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        PendingIntent pi = n != null ? n.contentIntent : null;
        if (pi != null) {
            try {
                ActivityOptions ao = ActivityOptions.makeBasic();
                ao.setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
                int did = currentDisplayId();
                if (did != Display.DEFAULT_DISPLAY) ao.setLaunchDisplayId(did);
                pi.send(this, 0, null, null, null, null, ao.toBundle());
                if ((n.flags & Notification.FLAG_AUTO_CANCEL) != 0 && NotifListener.instance != null) {
                    try { NotifListener.instance.cancelNotification(sbn.getKey()); } catch (Exception ignored) {}
                }
                closeShade();
                return;
            } catch (Exception e) {
                Log.w(TAG, "contentIntent send failed: " + e);
            }
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(sbn.getPackageName());
        if (launch != null) launchOnCurrentDisplay(launch);
        closeShade();
    }

    private static Notification.Action findReplyAction(Notification n) {
        if (n == null || n.actions == null) return null;
        for (Notification.Action a : n.actions) {
            RemoteInput[] ri = a.getRemoteInputs();
            if (ri == null) continue;
            for (RemoteInput r : ri) if (r.getAllowFreeFormInput()) return a;
        }
        return null;
    }

    private void sendInlineReply(Notification.Action a, String text) {
        try {
            RemoteInput[] inputs = a.getRemoteInputs();
            Bundle results = new Bundle();
            for (RemoteInput r : inputs) {
                if (r.getAllowFreeFormInput()) results.putCharSequence(r.getResultKey(), text);
            }
            Intent fill = new Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            RemoteInput.addResultsToIntent(inputs, fill, results);
            RemoteInput.setResultsSource(fill, RemoteInput.SOURCE_FREE_FORM_INPUT);
            a.actionIntent.send(this, 0, fill);
        } catch (Exception e) {
            Log.w(TAG, "inline reply failed: " + e);
        }
    }

    private TextView pillButton(String text, int bgColor, View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(bgColor);
        b.setBackground(bg);
        b.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        b.setOnClickListener(onClick);
        return b;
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

    private static String textOrEmpty(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    private int dp(float dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }
}
