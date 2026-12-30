package com.trydent.pixelaod;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.view.View;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;

import java.io.File;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Draws the whole Pixel-style always-on display. Used by the overlay in SystemUI and by the preview in the app.
 *
 * Large: date + weather and the notification icons at the top left, the two-line clock in the middle.
 * Small: one-line clock at the top left, date + weather and the icons under it.
 */
class AodView extends View {
    /** One line of the date block: text with an optional picture before it. */
    static final class Line {
        final String text;
        final Bitmap icon;
        /** Tint the picture like the text (weather keeps its colors). */
        final boolean tint;

        Line(String text, Bitmap icon, boolean tint) {
            this.text = text == null ? "" : text;
            this.icon = icon;
            this.tint = tint;
        }
    }

    /** Where the lock screen's own clock has its digits, in this view's coordinates. */
    static final class Target {
        /** Two of hours, two of minutes; the first is null when it shows 1:19 and not 01:19. */
        final RectF[] digits;
        /** Of each digit; 0 = like ours. */
        final int[] colors;
        /** Thickness of its outline in pixels, 0 if it has none. */
        final float stroke;

        /** Whether the hours and the minutes are behind the wallpaper's subject, see {@link #setSubject}. */
        boolean hoursBehind, minutesBehind;

        Target(RectF[] digits, int[] colors, float stroke) {
            this.colors = colors;
            this.digits = digits;
            this.stroke = stroke;
        }

        boolean oneLine() { return digits[2].top < digits[1].bottom; }

        boolean near(Target t, float distance) {
            return Math.abs(t.digits[1].centerX() - digits[1].centerX())
                    + Math.abs(t.digits[1].centerY() - digits[1].centerY()) < distance;
        }
    }

    private static final int MAX_ICONS = 7;
    /** The part of waking up after which the clock stands still; the lock clock's fade-in starts shortly before. */
    static final float ARRIVED = 0.75f;
    /** While the lock clock fades in. */
    static final float MOTO_IN = 0.65f, MOTO_DONE = 0.88f;
    private static final Interpolator GLIDE = new PathInterpolator(0.2f, 0, 0, 1);
    /** Motorola's clock digits, a font of the phone itself (its letters are plain Roboto, so only for the clock). */
    private static final File MOTO = new File("/product/fonts/Newfont_Regular.ttf");

    private final AssetManager fontAssets;
    private final float dp;
    private final TextPaint clock = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Paint pic = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Map<String, Typeface> faces = new HashMap<>();
    private final RectF tmp = new RectF();
    private final Rect glyph = new Rect();

    private Config cfg = new Config();
    private Line date = new Line("", null, true);
    private Line weather;
    private List<Line> extras = new ArrayList<>();
    private List<Bitmap> icons = new ArrayList<>();
    private String battery = "";
    /** Something else (media, live content) sits in the middle of the screen: use the small clock. */
    private boolean crowded;
    private float amount = 1f;
    private float dim = 1f;
    /** 0 = always-on, 1 = arrived at the lock screen. */
    private float wake;
    private Target target;
    /** Moto may switch between its large and small clock just as the phone wakes up: bend over to the new place. */
    private Target before;
    private float turned;
    private boolean back;
    private Drawable subject;
    private Matrix subjectPlace;
    private final Paint erase = new Paint();
    private long burnInMinute = -1;
    private java.util.function.Consumer<RuntimeException> onError;

    AodView(Context c, AssetManager fontAssets) {
        super(c);
        this.fontAssets = fontAssets;
        dp = c.getResources().getDisplayMetrics().density;
        clock.setTextAlign(Paint.Align.LEFT);
        erase.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
    }

    /** In SystemUI a drawing error must not take the process down: it goes here instead. */
    void setOnError(java.util.function.Consumer<RuntimeException> r) { onError = r; }

    void setConfig(Config c) {
        cfg = c;
        invalidate();
    }

    void setContent(Line date, Line weather, List<Line> extras, List<Bitmap> icons, boolean crowded) {
        this.date = date;
        this.weather = weather;
        this.extras = extras;
        this.icons = icons;
        this.crowded = crowded;
        invalidate();
    }

    void setBattery(String s) {
        if (s.equals(battery)) return;
        battery = s;
        invalidate();
    }

    /** 0 = lock screen, 1 = always-on. Fades in while the clock thins out to its always-on weight. */
    void setAmount(float a) {
        if (a == amount) return;
        amount = a;
        updateAlpha();
        invalidate();
    }

    /** Opacity of the whole picture over the black background, see {@link Dimmer}. */
    void setDim(float d) {
        if (d == dim) return;
        dim = d;
        updateAlpha();
        invalidate();
    }

    /**
     * Waking up: the clock glides to the lock screen's (or just a little up and smaller if there is no such clock)
     * while everything else fades. 0 = not waking.
     */
    void setWake(float p, Target t, boolean back) {
        if (p == wake && t == target) return;
        this.back = back;
        if (p <= 0 || t == null) {
            before = null;
        } else if (target != null && !t.near(target, 24 * dp)) {
            before = target;
            turned = p;
        }
        wake = p;
        target = t;
        updateAlpha();
        invalidate();
    }

    /**
     * The cut-out of the wallpaper's subject (a mountain, a person) that the lock clock is partly behind, or null. It
     * isn't painted but used to erase the digits: the wallpaper itself shows through, however dark it still is.
     */
    void setSubject(Drawable d, Matrix place) {
        subject = d;
        subjectPlace = place;
    }

    private void updateAlpha() {
        // Waking up takes the dimming away too.
        setAlpha(amount * (dim + (1 - dim) * part(wake, 0, 0.5f)));
    }

    /** How far p is on its way from one point to another, 0..1. */
    static float part(float p, float from, float to) {
        return Math.max(0, Math.min(1, (p - from) / (to - from)));
    }

    private static float mix(float a, float b, float p) { return a + (b - a) * p; }

    /** Fixes the burn-in position to a time (minutes); negative follows the clock. */
    void setBurnInMinute(long m) {
        burnInMinute = m;
        invalidate();
    }

    boolean small() {
        if (cfg.size.equals("small") || crowded) return true;
        return cfg.size.equals("dynamic") && !icons.isEmpty();
    }

    // ---- fonts

    private Typeface face(int weight, int opticalSize) {
        // Steps of 20 keep the number of instances made during the fade small.
        int w = Math.round(weight / 20f) * 20;
        String key = cfg.font + w + "/" + opticalSize;
        Typeface t = faces.get(key);
        if (t == null) {
            t = load(w, opticalSize);
            faces.put(key, t);
        }
        return t;
    }

    private Typeface motoFace() {
        // By file: Motorola's Android turns the font's name, moto_time, into the normal system font.
        return faces.computeIfAbsent("moto", k -> new Typeface.Builder(MOTO).build());
    }

    private Typeface load(int weight, int opticalSize) {
        String axes = "'wght' " + weight + ", 'opsz' " + opticalSize;
        Typeface t = null;
        try {
            if (cfg.font.equals("roboto")) {
                t = new Typeface.Builder(new File("/system/fonts/RobotoFlex-Regular.ttf"))
                        .setFontVariationSettings(axes).build();
            } else {
                t = new Typeface.Builder(fontAssets, "clock.ttf").setFontVariationSettings(axes).build();
            }
        } catch (RuntimeException ignored) {
            // fall through to the system font
        }
        return t != null ? t : Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), Math.max(1, weight), false);
    }

    private int color() {
        if (cfg.color.equals("accent")) return getContext().getColor(android.R.color.system_accent1_100);
        return 0xffffffff;
    }

    // ---- burn-in: the same slow zigzags as AOSP's BurnInHelper

    private static float zigzag(float x, float amplitude, float period) {
        float p = (x % period) / (period / 2f);
        return amplitude * (p <= 1 ? p : 2 - p);
    }

    // ---- drawing

    @Override
    protected void onDraw(Canvas c) {
        int saved = c.save();
        try {
            paint(c, getWidth(), getHeight());
        } catch (RuntimeException e) {
            if (onError == null) throw e;
            post(() -> onError.accept(e));
        } finally {
            c.restoreToCount(saved);
        }
    }

    private void paint(Canvas c, int w, int h) {
        if (w == 0 || h == 0) return;
        float minutes = burnInMinute >= 0 ? burnInMinute : System.currentTimeMillis() / 60000f;
        float dx = (zigzag(minutes, 16 * dp, 83) - 8 * dp) * amount;
        float dy = zigzag(minutes, 24 * dp, 521) * amount;

        int color = color();
        text.setColor(color);
        clock.setColor(color);
        float on = part(wake, 0, ARRIVED);
        float glide = back ? 1 - GLIDE.getInterpolation(1 - on) : GLIDE.getInterpolation(on);
        int weight = Math.round(cfg.weight + 160 * Math.max(1 - amount, glide));
        float outline = clockStyle(weight);

        Calendar now = Calendar.getInstance();
        boolean h24 = DateFormat.is24HourFormat(getContext());
        boolean small = small();
        boolean lands = !small && target != null;
        // The lock clock is already in place underneath when ours goes.
        int clockAlpha = back && lands ? 255 : Math.round(255 * (1 - (lands ? part(wake, 0.85f, 1) : part(wake, 0.2f, 0.9f))));
        clock.setAlpha(clockAlpha);
        int all = c.save();
        c.translate(0, -16 * dp * glide);
        float left = 28 * dp + dx;
        float y = Math.max(topInset(), 36 * dp) + 20 * dp + dy;

        if (small) {
            clock.setFontFeatureSettings("'pnum'");
            clock.setLetterSpacing(-0.02f);
            clock.setTextSize(Math.min(92 * dp, w * 0.24f));
            clock.setStrokeWidth(outline * clock.getTextSize());
            String s = DateFormat.format(h24 ? "HH:mm" : "h:mm", now).toString();
            clock.getTextBounds("0", 0, 1, glyph);
            float cap = glyph.height();
            clock.getTextBounds(s, 0, 1, glyph);
            y += cap;
            c.drawText(s, left - glyph.left, y, clock);
            y += 26 * dp;
        }

        if (wake > 0) c.saveLayerAlpha(null, Math.round(255 * (1 - part(wake, 0, 0.45f))));
        y = drawDate(c, left, y, w);
        if (!icons.isEmpty()) y = drawIcons(c, left, y + 14 * dp);

        if (cfg.battery && !battery.isEmpty()) {
            text.setTypeface(face(500, 14));
            text.setTextSize(14 * dp);
            text.setAlpha(200);
            c.drawText(battery, (w - text.measureText(battery)) / 2 + dx, h - 48 * dp - dy / 2, text);
            text.setAlpha(255);
        }
        c.restoreToCount(all);
        if (!small) drawLargeClock(c, w, h, y, dx, dy, minutes, now, h24, outline, glide);
    }

    /** Sets the clock's font. Returns the thickness of its outline in text sizes. */
    private float clockStyle(int weight) {
        boolean moto = cfg.font.equals("moto") && MOTO.canRead();
        clock.setTypeface(moto ? motoFace() : face(weight, 144));
        clock.setStyle(moto ? Paint.Style.FILL_AND_STROKE : Paint.Style.FILL);
        clock.setStrokeJoin(Paint.Join.ROUND);
        // The Moto font has one thin weight; an outline makes it thicker. 0 at weight 100.
        return moto ? Math.max(0, weight - 100) * 0.00012f : 0;
    }

    /** Hours or minutes in the look of the always-on clock, for {@link Desk}: as tall as given unless too wide. */
    void drawNumber(Canvas c, String s, float x, float top, float bottom, float maxWidth) {
        if (s.isEmpty() || bottom <= top) return;
        float outline = clockStyle(cfg.weight);
        clock.setColor(color());
        clock.setFontFeatureSettings("'tnum'");
        clock.setLetterSpacing(-0.03f);
        clock.setTextSize(200);
        clock.getTextBounds("0", 0, 1, glyph);
        // The outline adds half its thickness on each side.
        float size = 200 * (bottom - top) / (glyph.height() + 200 * outline);
        clock.setTextSize(size);
        float w = clock.measureText(s);
        if (maxWidth > 0 && w > maxWidth) clock.setTextSize(size *= maxWidth / w);
        clock.setStrokeWidth(outline * size);
        clock.getTextBounds("0", 0, 1, glyph);
        c.drawText(s, x - clock.measureText(s) / 2, (top + bottom) / 2 - glyph.exactCenterY(), clock);
    }

    private void drawLargeClock(Canvas c, int w, int h, float top, float dx, float dy, float minutes, Calendar now,
            boolean h24, float outline, float glide) {
        String hh = DateFormat.format(h24 ? "HH" : "hh", now).toString();
        String mm = DateFormat.format("mm", now).toString();
        // Equal digit widths, so the hours and minutes line up in two columns.
        clock.setFontFeatureSettings("'tnum'");
        clock.setLetterSpacing(-0.03f);
        clock.setTextSize(Math.min(Math.min(w * 0.62f, h * 0.27f), 270 * dp));
        clock.setStrokeWidth(outline * clock.getTextSize());
        clock.getTextBounds("0", 0, 1, glyph);
        float cap = glyph.height(), gap = cap * 0.15f, block = 2 * cap + gap;
        float scale = 1 - zigzag(minutes, 0.08f, 181) * amount;
        // Middle of the screen, a little high like a Pixel, but never into the icons above.
        float cy = Math.max(h * 0.485f, top + 28 * dp + block / 2) + dy - 12 * dp;
        float hidden = subject == null || target == null || target.oneLine() ? 0 : part(wake, 0.15f, 0.65f);
        for (int i = 0; i < 4; i++) {
            boolean behind = hidden > 0 && (i < 2 ? target.hoursBehind : target.minutesBehind);
            if (behind && i % 2 == 0) c.saveLayer(null, null);
            String line = i < 2 ? hh : mm;
            float left = w / 2f + dx - scale * clock.measureText(line) / 2;
            // Letter spacing is half before and half after each digit.
            float x = left + scale * (clock.measureText(line, 0, i % 2) + clock.getLetterSpacing() * clock.getTextSize() / 2);
            float base = cy + scale * (i < 2 ? -gap / 2 : gap / 2 + cap);
            drawDigit(c, line.substring(i % 2, i % 2 + 1), i, x, base, scale, glide);
            if (behind && i % 2 == 1) {
                erase.setAlpha(Math.round(255 * hidden));
                c.saveLayer(null, erase);
                c.concat(subjectPlace);
                subject.draw(c);
                c.restore();
                c.restore();
            }
        }
    }

    /** One digit, on its way from the always-on place (x, baseline, scale) to the lock clock's while waking up. */
    private void drawDigit(Canvas c, String s, int i, float left, float base, float scale, float p) {
        float spacing = clock.getLetterSpacing(), own = clock.getStrokeWidth();
        int alpha = clock.getAlpha(), paint = clock.getColor();
        clock.setLetterSpacing(0);
        clock.getTextBounds(s, 0, 1, glyph);
        float x = left + scale * glyph.exactCenterX(), bottom = base + scale * glyph.bottom, k = scale;
        if (p > 0 && target == null) {
            // Some other kind of clock is coming: just a little up and smaller, towards the middle.
            k = scale * (1 - 0.06f * p);
            x = mix(x, getWidth() / 2f, 0.06f * p);
            bottom -= 28 * dp * p;
        } else if (p > 0 && glyph.height() > 0) {
            // A leading zero that the lock clock doesn't have goes along with its neighbor, fading.
            boolean gone = target.digits[i] == null;
            int j = gone ? 1 : i;
            RectF to = target.digits[j];
            if (before != null && before.digits[j] != null) {
                RectF old = before.digits[j];
                float q = GLIDE.getInterpolation(part(wake, turned, Math.max(turned + 0.1f, ARRIVED)));
                to = new RectF(mix(old.left, to.left, q), mix(old.top, to.top, q), mix(old.right, to.right, q),
                        mix(old.bottom, to.bottom, q));
            }
            float end = to.height() / glyph.height();
            // On the way to a one-line clock, sideways first and the minutes last, so the lines don't run into each other.
            boolean oneLine = target.oneLine();
            float px = oneLine ? 1 - (1 - p) * (1 - p) : p, py = oneLine && i > 1 ? p * p * p : p;
            k = mix(scale, end, p);
            x = mix(x, to.centerX() - (gone ? to.height() * 0.85f : 0), px);
            bottom = mix(bottom, to.bottom, py);
            clock.setStrokeWidth(mix(own, target.stroke / end, p));
            int color = target.colors[i];
            if (color != 0) {
                int from = clock.getColor() | 0xff000000;
                int a = Math.round(mix(255, Color.alpha(color), p));
                clock.setColor(Color.rgb(Math.round(mix(Color.red(from), Color.red(color), p)),
                        Math.round(mix(Color.green(from), Color.green(color), p)),
                        Math.round(mix(Color.blue(from), Color.blue(color), p))));
                // A see-through digit would look too bright while both clocks show, so it swaps evenly.
                clock.setAlpha(Color.alpha(color) > 250 ? alpha
                        : Math.round(a * (back ? 1 : 1 - part(wake, MOTO_IN, MOTO_DONE))));
            }
            if (gone) clock.setAlpha(Math.round(alpha * (1 - part(wake, 0, 0.3f))));
        }
        c.save();
        c.translate(x, bottom);
        c.scale(k, k);
        c.drawText(s, -glyph.exactCenterX(), -glyph.bottom, clock);
        c.restore();
        clock.setLetterSpacing(spacing);
        clock.setStrokeWidth(own);
        clock.setColor(paint);
    }

    /** Date and weather on one line, then any other lines (alarm, media title). Returns the bottom. */
    private float drawDate(Canvas c, float left, float y, int w) {
        float size = 20 * dp;
        text.setTypeface(face(500, 20));
        text.setTextSize(size);
        float base = y + size * 0.86f, x = left, max = w - 28 * dp;
        if (!date.text.isEmpty()) {
            c.drawText(date.text, x, base, text);
            x += text.measureText(date.text) + 14 * dp;
        }
        if (weather != null) x = drawLine(c, weather, x, base, size, max);
        float bottom = y + size * 1.15f;
        for (Line l : extras) {
            text.setTypeface(face(500, 16));
            text.setTextSize(16 * dp);
            drawLine(c, l, left, bottom + 10 * dp + 14 * dp, 16 * dp, max);
            bottom += 28 * dp;
        }
        return bottom;
    }

    private float drawLine(Canvas c, Line l, float x, float base, float size, float max) {
        if (l.icon != null) {
            float ih = size * 1.15f, iw = ih * l.icon.getWidth() / l.icon.getHeight();
            float cy = base - size * 0.35f;
            tmp.set(x, cy - ih / 2, x + iw, cy + ih / 2);
            pic.setColorFilter(l.tint ? new PorterDuffColorFilter(text.getColor(), PorterDuff.Mode.SRC_IN) : null);
            c.drawBitmap(l.icon, null, tmp, pic);
            x += iw + 6 * dp;
        }
        CharSequence s = TextUtils.ellipsize(l.text, text, Math.max(0, max - x), TextUtils.TruncateAt.END);
        c.drawText(s, 0, s.length(), x, base, text);
        return x + text.measureText(s, 0, s.length()) + 14 * dp;
    }

    private float drawIcons(Canvas c, float left, float y) {
        float size = 22 * dp, step = size + 12 * dp, x = left;
        int n = icons.size() <= MAX_ICONS ? icons.size() : MAX_ICONS - 1;
        pic.setColorFilter(new PorterDuffColorFilter(color(), PorterDuff.Mode.SRC_IN));
        for (int i = 0; i < n; i++, x += step) {
            Bitmap b = icons.get(i);
            float s = size / Math.max(b.getWidth(), b.getHeight());
            float bw = b.getWidth() * s, bh = b.getHeight() * s;
            tmp.set(x + (size - bw) / 2, y + (size - bh) / 2, x + (size + bw) / 2, y + (size + bh) / 2);
            c.drawBitmap(b, null, tmp, pic);
        }
        if (n < icons.size()) {
            text.setTypeface(face(500, 16));
            text.setTextSize(16 * dp);
            c.drawText("+" + (icons.size() - n), x, y + size / 2 + 5.6f * dp, text);
        }
        return y + size;
    }

    private int topInset() {
        android.view.WindowInsets in = getRootWindowInsets();
        if (in == null) return 0;
        return in.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()
                | android.view.WindowInsets.Type.displayCutout()).top;
    }

    // ---- pictures

    /**
     * Copies a drawable that another view owns into a bitmap, without touching its bounds or tint (that would make the
     * owner redraw). Pictures that fill their whole square can't be shown as a silhouette, so those are turned into a
     * light-on-transparent version.
     */
    static Bitmap render(Drawable d, int size, boolean silhouette) {
        if (d == null) return null;
        Rect b = d.getBounds();
        int w = b.width(), h = b.height();
        boolean own = w <= 0 || h <= 0;
        if (own) {
            w = Math.max(1, d.getIntrinsicWidth());
            h = Math.max(1, d.getIntrinsicHeight());
            d.setBounds(0, 0, w, h);
            b = d.getBounds();
        }
        float s = size / (float) Math.max(w, h);
        Bitmap out = Bitmap.createBitmap(Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)),
                Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.scale(s, s);
        c.translate(-b.left, -b.top);
        d.draw(c);
        return silhouette && fillsSquare(out) ? luminanceMask(out) : out;
    }

    private static boolean fillsSquare(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight(), solid = 0, n = 0;
        for (int y = 0; y < h; y += Math.max(1, h / 16)) {
            for (int x = 0; x < w; x += Math.max(1, w / 16)) {
                n++;
                if ((b.getPixel(x, y) >>> 24) > 200) solid++;
            }
        }
        return solid > n * 0.97f;
    }

    /** Brightness becomes opacity. */
    private static Bitmap luminanceMask(Bitmap src) {
        Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
        Paint p = new Paint();
        p.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(new float[] {
                0, 0, 0, 0, 255, 0, 0, 0, 0, 255, 0, 0, 0, 0, 255, 0.3f, 0.59f, 0.11f, 0, 0})));
        new Canvas(out).drawBitmap(src, 0, 0, p);
        return out;
    }
}
