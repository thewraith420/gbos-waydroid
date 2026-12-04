package com.gbos.cast;

import android.content.ComponentName;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.function.Consumer;

/**
 * Now playing on the phone, for the laptop's media controls (gb-phone-bridge shows it as an MPRIS player in GNOME).
 *
 * Follows the phone's active media session (the notification listener grant is what allows reading sessions), sends
 * {"t":"media", ...} on every track / play-state change, the album art once per track, and carries out
 * {"t":"mediactl","cmd":"play|pause|playpause|next|previous|stop"} from the laptop.
 */
final class PhoneMedia {
    private static final String TAG = "GBPhoneMedia";

    private final NotificationListenerService listener;
    private final Consumer<JSONObject> sink;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaSessionManager msm;
    private MediaSessionManager.OnActiveSessionsChangedListener sessionsListener;
    private MediaController current;
    private String lastTrack = "";

    private final MediaController.Callback callback = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            push();
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            push();
        }

        @Override
        public void onSessionDestroyed() {
            main.post(() -> pick(msm != null ? sessions() : null));
        }
    };

    PhoneMedia(NotificationListenerService l, Consumer<JSONObject> sink) {
        listener = l;
        this.sink = sink;
    }

    void start() {
        main.post(() -> {
            try {
                msm = listener.getSystemService(MediaSessionManager.class);
                sessionsListener = this::pick;
                msm.addOnActiveSessionsChangedListener(sessionsListener, component(), main);
                pick(sessions());
            } catch (Exception e) {
                Log.w(TAG, "media sessions unavailable: " + e);
            }
        });
    }

    void stop() {
        main.post(() -> {
            try {
                if (msm != null && sessionsListener != null) msm.removeOnActiveSessionsChangedListener(sessionsListener);
            } catch (Exception ignored) {
            }
            if (current != null) current.unregisterCallback(callback);
            current = null;
        });
    }

    /** After a (re)connection: send the current state again, art included. */
    void resend() {
        main.post(() -> {
            lastTrack = "";
            push();
        });
    }

    void control(String cmd) {
        main.post(() -> {
            MediaController c = current;
            if (c == null) return;
            MediaController.TransportControls t = c.getTransportControls();
            PlaybackState st = c.getPlaybackState();
            boolean playing = st != null && st.getState() == PlaybackState.STATE_PLAYING;
            switch (cmd) {
                case "play": t.play(); break;
                case "pause": t.pause(); break;
                case "playpause": if (playing) t.pause(); else t.play(); break;
                case "next": t.skipToNext(); break;
                case "previous": t.skipToPrevious(); break;
                case "stop": t.stop(); break;
                default: Log.i(TAG, "unknown media command " + cmd);
            }
        });
    }

    // ---- internals (main thread)

    private ComponentName component() {
        return new ComponentName(listener, NotifListener.class);
    }

    private List<MediaController> sessions() {
        try {
            return msm.getActiveSessions(component());
        } catch (Exception e) {
            return null;
        }
    }

    /** The session to show: a playing one if any, else the most recent (first) one. */
    private void pick(List<MediaController> list) {
        MediaController best = null;
        if (list != null) {
            for (MediaController c : list) {
                PlaybackState st = c.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) { best = c; break; }
            }
            if (best == null && !list.isEmpty()) best = list.get(0);
        }
        if (best == current || (best != null && current != null && best.getSessionToken().equals(current.getSessionToken()))) {
            push();
            return;
        }
        if (current != null) current.unregisterCallback(callback);
        current = best;
        lastTrack = "";
        if (current != null) current.registerCallback(callback, main);
        push();
    }

    private void push() {
        try {
            JSONObject o = new JSONObject().put("t", "media");
            MediaController c = current;
            PlaybackState st = c != null ? c.getPlaybackState() : null;
            MediaMetadata md = c != null ? c.getMetadata() : null;
            if (c == null || md == null) {
                sink.accept(o.put("state", "none"));
                return;
            }
            String title = str(md, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
            String artist = str(md, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            String album = str(md, MediaMetadata.METADATA_KEY_ALBUM, null);
            String state = "paused";
            if (st != null) {
                switch (st.getState()) {
                    case PlaybackState.STATE_PLAYING:
                    case PlaybackState.STATE_BUFFERING:
                        state = "playing"; break;
                    case PlaybackState.STATE_STOPPED:
                    case PlaybackState.STATE_NONE:
                    case PlaybackState.STATE_ERROR:
                        state = "stopped"; break;
                    default:
                        state = "paused";
                }
            }
            long actions = st != null ? st.getActions() : 0;
            o.put("pkg", c.getPackageName()).put("title", title).put("artist", artist).put("album", album)
                    .put("state", state)
                    .put("duration_ms", md.getLong(MediaMetadata.METADATA_KEY_DURATION))
                    .put("position_ms", st != null ? st.getPosition() : 0)
                    .put("speed", st != null ? st.getPlaybackSpeed() : 0)
                    .put("can_next", (actions & PlaybackState.ACTION_SKIP_TO_NEXT) != 0)
                    .put("can_prev", (actions & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0);
            String track = c.getPackageName() + "|" + title + "|" + artist + "|" + album;
            o.put("track", Integer.toHexString(track.hashCode()));
            if (!track.equals(lastTrack)) {
                lastTrack = track;
                String art = art(md);
                if (art != null) o.put("art", art);
            }
            sink.accept(o);
        } catch (Exception e) {
            Log.w(TAG, "push: " + e);
        }
    }

    private static String str(MediaMetadata md, String key, String fallback) {
        CharSequence v = md.getText(key);
        if ((v == null || v.length() == 0) && fallback != null) v = md.getText(fallback);
        return v == null ? "" : v.toString();
    }

    /** Album art as a base64 JPEG, at most 300 px. */
    private static String art(MediaMetadata md) {
        Bitmap b = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (b == null) b = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        if (b == null) return null;
        int w = b.getWidth(), h = b.getHeight();
        float k = Math.min(1f, 300f / Math.max(w, h));
        Bitmap s = k < 1f ? Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)), true) : b;
        ByteArrayOutputStream bo = new ByteArrayOutputStream(32 * 1024);
        s.compress(Bitmap.CompressFormat.JPEG, 85, bo);
        return Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
    }
}
