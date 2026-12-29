package com.trydent.pixelaod;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Outline;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.function.Consumer;

/** Opened from LSPosed's module list: a live preview and the few choices there are. */
public class SettingsActivity extends Activity {
    private Config cfg;
    private float dp;
    private FrameLayout preview;
    private LinearLayout list;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        dp = getResources().getDisplayMetrics().density;
        cfg = Config.read(getContentResolver());

        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * dp);
        l.setPadding(pad, pad, pad, pad);

        preview = new FrameLayout(this);
        preview.setBackgroundColor(Color.BLACK);
        preview.setClipToOutline(true);
        preview.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), 24 * dp); }
        });
        preview.setContentDescription(getString(R.string.preview));
        preview.setOnClickListener(v -> startActivity(new Intent(this, PreviewActivity.class)));
        int pw = Math.round(170 * dp);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(pw, Math.round(pw * 2520f / 1080f));
        plp.gravity = Gravity.CENTER_HORIZONTAL;
        l.addView(preview, plp);
        TextView hint = note(getString(R.string.preview));
        hint.setGravity(Gravity.CENTER_HORIZONTAL);
        l.addView(hint);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        l.addView(list);
        l.addView(note(getString(R.string.help)));

        ScrollView sv = new ScrollView(this);
        sv.setFitsSystemWindows(true);
        sv.addView(l);
        setContentView(sv);
        fill();
    }

    private void fill() {
        preview.removeAllViews();
        // Laid out at the real screen size, then scaled down, so the proportions are true.
        AodView v = Sample.view(this, cfg);
        float s = 170 * dp / 1080f;
        v.setPivotX(0);
        v.setPivotY(0);
        v.setScaleX(s);
        v.setScaleY(s);
        preview.addView(v, new FrameLayout.LayoutParams(1080, 2520));
        preview.setAlpha(cfg.on ? 1 : 0.35f);

        list.removeAllViews();
        toggle(R.string.enabled, R.string.enabled_sum, cfg.on, x -> cfg.on = x);
        choice(R.string.size, new int[] {R.string.size_large, R.string.size_dynamic, R.string.size_small},
                new String[] {"large", "dynamic", "small"}, cfg.size, x -> cfg.size = x);
        choice(R.string.font, new int[] {R.string.font_gsf, R.string.font_roboto, R.string.font_moto},
                new String[] {"gsf", "roboto", "moto"}, cfg.font, x -> cfg.font = x);
        choice(R.string.weight, new int[] {R.string.weight_thin, R.string.weight_light, R.string.weight_regular},
                new String[] {"100", "200", "400"}, String.valueOf(cfg.weight), x -> cfg.weight = Integer.parseInt(x));
        choice(R.string.color, new int[] {R.string.color_white, R.string.color_accent},
                new String[] {"white", "accent"}, cfg.color, x -> cfg.color = x);
        choice(R.string.night, new int[] {R.string.night_off, R.string.night_dim, R.string.night_darker, R.string.night_darkest},
                new String[] {"off", "dim", "darker", "darkest"}, cfg.night, x -> cfg.night = x);
        toggle(R.string.battery, 0, cfg.battery, x -> cfg.battery = x);
    }

    private void toggle(int title, int sum, boolean on, Consumer<Boolean> set) {
        Switch s = new Switch(this);
        s.setText(title);
        s.setTextSize(17);
        s.setMinHeight(Math.round(56 * dp));
        s.setChecked(on);
        s.setOnCheckedChangeListener((b, v) -> { set.accept(v); save(); });
        list.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (sum != 0) list.addView(note(getString(sum)));
    }

    private void choice(int title, int[] labels, String[] values, String now, Consumer<String> set) {
        String[] names = new String[labels.length];
        int sel = -1;
        for (int i = 0; i < labels.length; i++) {
            names[i] = getString(labels[i]);
            if (values[i].equals(now)) sel = i;
        }
        int checked = sel;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Math.round(64 * dp));
        TypedValue bg = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, bg, true);
        row.setBackgroundResource(bg.resourceId);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(17);
        t.setTextColor(new Switch(this).getTextColors());
        row.addView(t);
        row.addView(note(checked < 0 ? now : names[checked]));
        row.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle(title)
                .setSingleChoiceItems(names, checked, (d, i) -> { set.accept(values[i]); d.dismiss(); save(); }).show());
        list.addView(row);
    }

    private TextView note(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(14);
        t.setAlpha(0.7f);
        t.setPadding(0, Math.round(4 * dp), 0, Math.round(4 * dp));
        return t;
    }

    /** Written directly when WRITE_SECURE_SETTINGS is granted, with root otherwise. */
    private void save() {
        String value = cfg.toString();
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = Settings.Global.putString(getContentResolver(), Config.KEY, value);
            } catch (SecurityException e) {
                try {
                    ok = new ProcessBuilder("su", "-c", "settings put global " + Config.KEY + " '" + value + "'")
                            .start().waitFor() == 0;
                } catch (java.io.IOException | InterruptedException ignored) {
                    // reported below
                }
            }
            boolean saved = ok;
            runOnUiThread(() -> {
                if (!saved) {
                    Toast.makeText(this, R.string.not_saved, Toast.LENGTH_LONG).show();
                    cfg = Config.read(getContentResolver());
                }
                fill();
            });
        }).start();
    }
}
