package com.gbos.cast;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Quick Settings tile: tap to start or stop casting to the Googlebook; hold to open the app (MainActivity's
 * QS_TILE_PREFERENCES filter). A tap never opens a screen: what went wrong shows under the tile's name.
 */
public class CastTileService extends TileService {

    /** Last known ShellCast state. */
    static volatile boolean SHELL_ACTIVE;

    /** One thread, so a stop tapped during a start runs after it and wins. */
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    /** Counts taps: an answer from before the latest tap no longer describes what the user asked for. */
    private static final AtomicInteger TAPS = new AtomicInteger();

    private final Handler main = new Handler(Looper.getMainLooper());

    /** Ask Android to re-read the tiles (cast started/stopped, audio link changed, mute toggled). */
    static void refreshTiles(Context c) {
        try {
            TileService.requestListeningState(c, new ComponentName(c, CastTileService.class));
            TileService.requestListeningState(c, new ComponentName(c, SoundTileService.class));
            TileService.requestListeningState(c, new ComponentName(c, PrivacyTileService.class));
        } catch (Exception ignored) {
        }
    }

    private void show(boolean active, String subtitle) {
        Tile t = getQsTile();
        if (t == null) return;
        t.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel("GBOS Cast");
        t.setSubtitle(subtitle != null ? subtitle : active ? "Casting" : "Off");
        t.updateTile();
    }

    private void showFrom(int tap, boolean active, String subtitle) {
        main.post(() -> {
            if (tap != TAPS.get()) return;
            SHELL_ACTIVE = active;
            show(active || CaptureService.ACTIVE, subtitle);
        });
    }

    @Override
    public void onStartListening() {
        show(CaptureService.ACTIVE || SHELL_ACTIVE, null);
        final int tap = TAPS.get();
        WORK.execute(() -> {
            String local = CastControl.helper(this, "cast status");
            if (local != null) {
                boolean on = local.contains("enabled=true");
                showFrom(tap, on, null);
                if (on && MainActivity.askLaptop(this, "CAST_STATUS", 1500).startsWith("ERR"))
                    showFrom(tap, true, "Waiting for laptop");
                return;
            }
            String rep = MainActivity.askLaptop(this, "CAST_STATUS", 1500);
            showFrom(tap, rep.startsWith("SHELL_CAST") && rep.contains("enabled=true"), null);
        });
    }

    @Override
    public void onClick() {
        Tile tile = getQsTile();
        if (tile == null) return;
        // The tap means "the opposite of what the tile shows".
        final boolean turnOff = tile.getState() == Tile.STATE_ACTIVE;
        final int tap = TAPS.incrementAndGet();
        stopService(new Intent(this, CaptureService.class));
        SHELL_ACTIVE = !turnOff;
        show(!turnOff, turnOff ? "Off" : "Starting…");
        WORK.execute(() -> {
            if (turnOff) {
                boolean stopped = CastControl.stop(this);
                showFrom(tap, !stopped, stopped ? null : "Couldn't stop");
            } else {
                String problem = CastControl.start(this, () -> showFrom(tap, true, "Re-arming…"));
                if (problem != null) {
                    showFrom(tap, false, problem);
                    return;
                }
                showFrom(tap, true, null);
                AppSync.pushAsync(this);
                MainActivity.pushPrivacy(this);
                if (MainActivity.askLaptop(this, "CAST_STATUS", 1500).startsWith("ERR"))
                    showFrom(tap, true, "Waiting for laptop");
            }
            main.post(() -> {
                try {
                    TileService.requestListeningState(this, new ComponentName(this, SoundTileService.class));
                    TileService.requestListeningState(this, new ComponentName(this, PrivacyTileService.class));
                } catch (Exception ignored) {
                }
            });
        });
    }
}
