package com.gbos.cast;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Brings the phone link back by itself after a phone restart: schedules RearmJob, which has the paired PC start the
 * phone helper again once the phone is on Wi-Fi (what the Re-arm button does by hand). The helper does the casting,
 * Offstage, touch and everything else the PC asks of the phone, and it does not survive a restart.
 *
 * Earlier versions started MainActivity here for the old in-app screen capture and posted a "Casting is off, tap to
 * resume" notification for when Android blocked that background activity start. The helper replaced that capture.
 *
 * "com.gbos.cast.TEST_BOOT" exercises this without a restart:  adb shell am broadcast -a com.gbos.cast.TEST_BOOT -n com.gbos.cast/.BootReceiver
 */
public class BootReceiver extends BroadcastReceiver {
    static final String ACTION_TEST = "com.gbos.cast.TEST_BOOT";
    /** The old "Casting is off" notification's id: still cancelled when casting starts, in case one is left. */
    static final int NOTIF_ID = 42;

    @Override
    public void onReceive(Context c, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !ACTION_TEST.equals(action)) return;
        // Not gated on "Start casting after reboot": that switch belonged to the old in-app capture, while the helper
        // carries the whole phone link (Phone Hub, Offstage, notifications). FOUND 2026-12-08: it was off on the
        // phone this was made for, so the restart fix did nothing there.
        RearmJob.schedule(c);
    }
}
