package com.trydent.pixelaod;

import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextClock;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The clock of Moto's desk mode, the always-on display of a phone that stands like a tent: the time on the left, the
 * calendar on the right. Its hours and minutes are text clocks from Moto's clock face plugin. They stay where they are,
 * unseen, and the always-on clock's digits are drawn in their place at the same height, so the rest of the page doesn't
 * move. Moto's analog clock and its other desk pages have no such views and are left alone.
 */
final class Desk {
    private final AodView look;
    private final Consumer<RuntimeException> onError;
    private final List<Digits> shown = new ArrayList<>();

    Desk(AodView look, Consumer<RuntimeException> onError) {
        this.look = look;
        this.onError = onError;
    }

    /** Before each frame of desk mode. Moto makes new views when its settings change, so they are looked up again. */
    void update(View root) {
        List<TextClock> found = new ArrayList<>();
        collect(root, found);
        for (int i = shown.size() - 1; i >= 0; i--) {
            if (!found.contains(shown.get(i).clock)) shown.remove(i).leave();
        }
        for (TextClock t : found) {
            Digits d = null;
            for (Digits x : shown) if (x.clock == t) d = x;
            if (d == null) {
                d = new Digits(t);
                shown.add(d);
            }
            d.update(center(t, found));
        }
    }

    /** Gives Moto its clock back. */
    void clear() {
        for (Digits d : shown) d.leave();
        shown.clear();
    }

    /** For a new look. */
    void invalidate() {
        for (Digits d : shown) d.invalidateSelf();
    }

    private static void collect(View v, List<TextClock> out) {
        if (v instanceof TextClock) {
            if (v.getVisibility() == View.VISIBLE && v.getParent() instanceof ViewGroup && isTime(v)) out.add((TextClock) v);
        } else if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
        }
    }

    private static boolean isTime(View v) {
        if (v.getId() == View.NO_ID) return false;
        try {
            String name = v.getResources().getResourceEntryName(v.getId());
            return name.equals("hour") || name.equals("minute");
        } catch (Resources.NotFoundException e) {
            return false;
        }
    }

    /** Hours above minutes share the middle of the wider one, so that their digits line up. */
    private static float center(TextClock t, List<TextClock> all) {
        TextClock widest = t;
        for (TextClock o : all) {
            boolean stacked = o.getParent() == t.getParent() && (o.getTop() >= t.getBottom() || o.getBottom() <= t.getTop());
            if (stacked && o.getWidth() > widest.getWidth()) widest = o;
        }
        return (widest.getLeft() + widest.getRight()) / 2f;
    }

    /** One of the two numbers, drawn in the overlay of the view that holds Moto's. */
    private final class Digits extends Drawable {
        final TextClock clock;
        private final ViewGroup parent;
        private final Rect zero = new Rect();
        private String text = "";
        private float x, top, bottom, width;

        Digits(TextClock clock) {
            this.clock = clock;
            parent = (ViewGroup) clock.getParent();
            parent.getOverlay().add(this);
        }

        void leave() {
            parent.getOverlay().remove(this);
            clock.setTransitionAlpha(1);
        }

        void update(float center) {
            // Not the alpha, which Moto may animate.
            if (clock.getTransitionAlpha() != 0) clock.setTransitionAlpha(0);
            setBounds(0, 0, parent.getWidth(), parent.getHeight());
            String s = String.valueOf(clock.getText());
            clock.getPaint().getTextBounds("0", 0, 1, zero);
            float base = clock.getTop() + clock.getBaseline();
            float t = base + zero.top, b = base + zero.bottom, w = clock.getWidth();
            if (s.equals(text) && center == x && t == top && b == bottom && w == width) return;
            text = s;
            x = center;
            top = t;
            bottom = b;
            width = w;
            invalidateSelf();
        }

        @Override
        public void draw(Canvas c) {
            int saved = c.save();
            try {
                look.drawNumber(c, text, x, top, bottom, width);
            } catch (RuntimeException e) {
                parent.post(() -> onError.accept(e));
            } finally {
                c.restoreToCount(saved);
            }
        }

        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(ColorFilter f) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
