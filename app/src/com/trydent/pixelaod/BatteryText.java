package com.trydent.pixelaod;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

/** "64%", or "64% • Charging • Full in 48 min" while plugged in, like the line at the bottom of a Pixel's AOD. */
final class BatteryText {
    private BatteryText() {}

    static String now(Context c) {
        Intent i = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        return i == null ? "" : of(c, i);
    }

    static String of(Context c, Intent i) {
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level < 0 || scale <= 0) return "";
        int pct = Math.round(100f * level / scale);
        String s = pct + "%";
        if (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == 0) return s;
        int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
        if (status == BatteryManager.BATTERY_STATUS_FULL || pct >= 100) return s + " • Charged";
        if (status != BatteryManager.BATTERY_STATUS_CHARGING) return s + " • Plugged in";
        s += " • Charging";
        BatteryManager bm = c.getSystemService(BatteryManager.class);
        long ms = bm == null ? -1 : bm.computeChargeTimeRemaining();
        if (ms > 0) {
            long min = Math.max(1, Math.round(ms / 60000.0));
            // Rounded to 5 minutes so the line isn't redrawn for every small change.
            if (min > 10) min = Math.round(min / 5.0) * 5;
            s += " • Full in " + (min >= 60 ? min / 60 + " hr" + (min % 60 > 0 ? " " + min % 60 + " min" : "") : min + " min");
        }
        return s;
    }
}
