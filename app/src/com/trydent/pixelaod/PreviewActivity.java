package com.trydent.pixelaod;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowInsetsController;

/** The always-on display at full size with example content. Tap to close. */
public class PreviewActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // Test hooks for `am start` as root (the activity isn't exported): show over the lock screen, try a look.
        if (getIntent().getBooleanExtra("locked", false)) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        String look = getIntent().getStringExtra("look");
        AodView v = Sample.view(this, look != null ? Config.parse(look) : Config.read(getContentResolver()));
        v.setOnClickListener(x -> finish());
        setContentView(v);
        WindowInsetsController ic = getWindow().getInsetsController();
        if (ic != null) {
            ic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            ic.hide(WindowInsets.Type.systemBars());
        }
    }
}
