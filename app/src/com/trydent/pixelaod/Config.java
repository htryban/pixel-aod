package com.trydent.pixelaod;

import android.content.ContentResolver;
import android.provider.Settings;

/**
 * The look, stored as one string in Settings.Global ("on=1;size=large;...") so SystemUI can read it and is told of
 * changes at once. Missing or unknown values fall back to the defaults.
 */
final class Config {
    static final String KEY = "trydent_pixel_aod";

    boolean on = true;
    /** large | dynamic (small while notifications are waiting) | small */
    String size = "large";
    /** gsf (Google Sans Flex) | roboto | moto (Motorola's rounded clock digits, clock only) */
    String font = "gsf";
    int weight = 200;
    /** white | accent */
    String color = "white";
    boolean battery = true;
    /** How far the picture is dimmed in a dark room: off | dim | darker | darkest */
    String night = "darker";

    static Config read(ContentResolver cr) {
        return parse(Settings.Global.getString(cr, KEY));
    }

    static Config parse(String s) {
        Config c = new Config();
        if (s == null) return c;
        for (String kv : s.split(";")) {
            int i = kv.indexOf('=');
            if (i < 0) continue;
            String k = kv.substring(0, i), v = kv.substring(i + 1);
            switch (k) {
                case "on": c.on = !v.equals("0"); break;
                case "size": if (v.equals("large") || v.equals("dynamic") || v.equals("small")) c.size = v; break;
                case "font": if (v.equals("gsf") || v.equals("roboto") || v.equals("moto")) c.font = v; break;
                case "weight":
                    try { c.weight = Math.max(100, Math.min(700, Integer.parseInt(v))); } catch (NumberFormatException ignored) {}
                    break;
                case "color": if (v.equals("white") || v.equals("accent")) c.color = v; break;
                case "night":
                    if (v.equals("off") || v.equals("dim") || v.equals("darker") || v.equals("darkest")) c.night = v;
                    break;
                case "battery": c.battery = !v.equals("0"); break;
                default:
            }
        }
        return c;
    }

    @Override
    public String toString() {
        return "on=" + (on ? 1 : 0) + ";size=" + size + ";font=" + font + ";weight=" + weight + ";color=" + color
                + ";battery=" + (battery ? 1 : 0) + ";night=" + night;
    }
}
