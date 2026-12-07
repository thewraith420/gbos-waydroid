package com.gbos.cast;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Takes the pairing with the PC: the fingerprint of its certificate and the link secret (Link). The PC sends it with
 * "am broadcast" from adb's shell. The manifest requires the DUMP permission of the sender, which the shell holds and
 * ordinary apps do not, so no other app can re-point this one at another computer.
 */
public class ProvisionReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String pin = i.getStringExtra("pin");
        String secret = i.getStringExtra("secret");
        if (pin == null || secret == null || !pin.matches("[0-9a-f]{64}") || !secret.matches("[0-9a-f]{64}")) {
            setResultData("rejected");
            return;
        }
        // A PC is added to the paired ones. A different secret means a fresh pairing (the PCs share one secret, which
        // a joining PC takes from the phone), so the PCs paired under the old one are dropped.
        android.content.SharedPreferences prefs = c.getSharedPreferences(Link.PREFS, Context.MODE_PRIVATE);
        java.util.Set<String> pins = secret.equals(prefs.getString("secret", ""))
                ? Link.pins(prefs) : new java.util.LinkedHashSet<String>();
        pins.add(pin);
        prefs.edit().putString("pins", String.join(",", pins)).remove("pin").putString("secret", secret).commit();
        Log.i(CaptureService.TAG, "paired with a PC (" + pins.size() + " paired)");
        setResultData("paired");
    }
}
