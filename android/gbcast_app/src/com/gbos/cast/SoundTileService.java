package com.gbos.cast;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile: "Cast audio" (the same setting as the app's checkbox and the GNOME toggle).
 * ON = play cast audio on the laptop; OFF = keep audio on the phone.
 */
public class SoundTileService extends TileService {

    @Override
    public void onStartListening() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean toLaptop = MainActivity.audioToLaptopPref(this);
        t.setState(toLaptop ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel("Cast audio");
        t.setSubtitle(toLaptop ? "Laptop" : "Phone");
        t.updateTile();
    }

    @Override
    public void onClick() {
        MainActivity.setAudioToLaptopPref(this, !MainActivity.audioToLaptopPref(this));
        onStartListening();
    }
}
