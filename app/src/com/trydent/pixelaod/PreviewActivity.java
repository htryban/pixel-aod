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
        // A moment of waking up (0..1) on its way to a lock clock like the Razr's: --ef wake 0.5
        float wake = getIntent().getFloatExtra("wake", 0);
        if (wake > 0) {
            v.setWake(wake, new AodView.Target(new android.graphics.RectF[] {
                    new android.graphics.RectF(771, 382, 1074, 911), new android.graphics.RectF(1199, 382, 1350, 899),
                    new android.graphics.RectF(767, 1038, 1083, 1548), new android.graphics.RectF(1159, 1038, 1472, 1548)},
                    new int[] {0x66ffffff, 0xffffffff, 0xffffffff, 0x66ffffff}, 0), false);
        }
        v.setOnClickListener(x -> finish());
        setContentView(v);
        WindowInsetsController ic = getWindow().getInsetsController();
        if (ic != null) {
            ic.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            ic.hide(WindowInsets.Type.systemBars());
        }
    }
}
