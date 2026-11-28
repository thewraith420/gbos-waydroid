package com.gbos.cast;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile: "Privacy screen" (the same setting as the app's checkbox). ON = while a cast window is open
 * on the laptop, this phone's screen is switched off; it keeps running and the laptop window stays live. Applied at
 * once to a running cast. The power button still wakes the screen.
 */
public class PrivacyTileService extends TileService {

    @Override
    public void onStartListening() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = MainActivity.privacyPref(this);
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel("Privacy screen");
        t.setSubtitle(on ? "Dark while casting" : "Off");
        t.updateTile();
    }

    @Override
    public void onClick() {
        MainActivity.setPrivacyPref(this, !MainActivity.privacyPref(this));
        onStartListening();
    }
}
