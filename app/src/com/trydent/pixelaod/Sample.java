package com.trydent.pixelaod;

import android.content.Context;
import android.graphics.Bitmap;
import android.text.format.DateFormat;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/** Fills an {@link AodView} with example weather and notifications for the in-app preview. */
final class Sample {
    private static final int[] ICONS = {R.drawable.s_chat, R.drawable.s_mail, R.drawable.s_calendar};

    private Sample() {}

    static AodView view(Context c, Config cfg) {
        AodView v = new AodView(c, c.getAssets());
        int px = Math.round(26 * c.getResources().getDisplayMetrics().density);
        List<Bitmap> icons = new ArrayList<>();
        for (int id : ICONS) icons.add(AodView.render(c.getDrawable(id), px, true));
        String date = DateFormat.format(DateFormat.getBestDateTimePattern(
                c.getResources().getConfiguration().getLocales().get(0), "EEEMMMd"), Calendar.getInstance()).toString();
        v.setConfig(cfg);
        v.setContent(new AodView.Line(date, null, true),
                new AodView.Line("72°", AodView.render(c.getDrawable(R.drawable.s_sun), px, false), false),
                new ArrayList<>(), icons, false);
        v.setBattery(BatteryText.now(c));
        return v;
    }
}
