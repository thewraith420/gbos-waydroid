package com.gbos.cast;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Shows a desktop widget's own settings screen (its configure activity) in the phone window the PC opened for it, then
 * places the widget (Done) or drops it (Back). Started by OpenNotifActivity for a "dws|pkg|token" key; the widget
 * waits in DeskWidgets under that token. Translucent and without a view: only the settings screen is seen.
 */
public class WidgetSetupActivity extends Activity {
    private String token;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        token = getIntent().getStringExtra("token");
        if (saved != null) return;          // recreated while the settings screen is up: its result still comes here
        if (token == null || !DeskWidgets.configure(token, this)) finish();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != DeskWidgets.REQ_SETUP) return;
        DeskWidgets.setupDone(token, resultCode == RESULT_OK);
        finish();
        overridePendingTransition(0, 0);
    }
}
