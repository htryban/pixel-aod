package com.trydent.pixelaod;

import android.animation.ValueAnimator;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.AssetManager;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Layout;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.ForegroundColorSpan;
import android.text.format.DateFormat;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Lives in SystemUI, one per KeyguardRootView. Puts an {@link AodView} on top of the keyguard (as a view overlay, so
 * Moto's constraint layout never sees it) and fades it against Moto's clock, date and icon row, which keep running
 * underneath: the date, weather and notification icons are read from them.
 *
 * Shown only in the always-on state. When a notification lights up the lock screen (a "pulse"), or the inner screen
 * is in desk mode, everything is Moto's again, except for the desk mode's clock, see {@link Desk}. Any error turns the overlay off and brings Moto's views back.
 */
final class Overlay implements ViewTreeObserver.OnPreDrawListener, View.OnLayoutChangeListener,
        View.OnAttachStateChangeListener {
    interface Logger { void log(int priority, String msg, Throwable t); }

    /** What Moto draws in the always-on display, hidden while ours shows. */
    private static final String[] MOTO = {
            "lockscreen_clock_view", "lockscreen_clock_view_large", "keyguard_slice_view", "aod_extra_view_container"};
    /** Cards that Moto may keep in the middle of the always-on display. */
    private static final String[] CARDS = {
            "custom_keyguard_media_host", "custom_keyguard_live_content_host", "custom_keyguard_carrier_plugin_host"};
    private static final float FIRST_WAIT = 0.8f; // of WAKE_MS
    private static final int WAKE_MS = 550; // times the system's animation speed
    private static final int DRAW_WAKE_LOCK = 0x80; // PowerManager.DRAW_WAKE_LOCK: lets a dozing display take a frame

    private final ViewGroup root;
    private final Context ctx;
    private final ClassLoader cl;
    private final Logger logger;
    private final AodView view;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PowerManager.WakeLock drawLock;
    private final WeakHashMap<Drawable, Bitmap> pictures = new WeakHashMap<>();
    private final float dp;

    private Config cfg;
    private Object states;
    private Object stateListener;
    private Object aodExtras;
    private boolean started, broken, dozing, pulsing;
    private float dozeAmount;
    private float shown = -1f;
    private String signature = "";
    /** Between the always-on display and the lock screen: 0 = always-on, 1 = Moto's lock screen (awake or a pulse). */
    private float wake;
    private ValueAnimator gliding;
    private boolean back;
    /** The clock has glided back and is all there, though Moto's doze amount may still be on its way. */
    private boolean settled;
    /** The clock that was last seen on the lock screen while awake: 0 = none (unlocked). */
    private int seenAwake;
    private static final int SMALL = 1, LARGE = 2;
    private String landed = "";
    /** Where the clock is heading, and where it landed the last time on each screen (by width). */
    private AodView.Target heading;
    private final Map<Integer, AodView.Target> last = new java.util.HashMap<>();
    private BroadcastReceiver batteryReceiver;
    private ContentObserver settings;
    private DisplayManager.DisplayListener brightness;
    private float dim = 1f;
    private boolean dimFailed;
    private final Desk desk;
    private boolean deskFailed;

    Overlay(ViewGroup root, ClassLoader cl, AssetManager fonts, Logger logger) {
        this.root = root;
        this.cl = cl;
        this.logger = logger;
        ctx = root.getContext();
        dp = ctx.getResources().getDisplayMetrics().density;
        view = new AodView(ctx, fonts);
        view.setAmount(0);
        view.setOnError(e -> guard(() -> { throw e; }));
        desk = new Desk(view, this::deskFailed);
        PowerManager pm = ctx.getSystemService(PowerManager.class);
        drawLock = pm.newWakeLock(DRAW_WAKE_LOCK, "PixelAod:draw");
        drawLock.setReferenceCounted(false);
        root.addOnAttachStateChangeListener(this);
        if (root.isAttachedToWindow()) onViewAttachedToWindow(root);
    }

    // ---- lifecycle

    @Override
    public void onViewAttachedToWindow(View v) {
        // Posted: SystemUI's dependency graph is ready by the time the main thread is free again.
        main.post(() -> guard(this::start));
    }

    @Override
    public void onViewDetachedFromWindow(View v) {
        guard(this::stop);
    }

    private void start() throws Exception {
        if (started || broken || !root.isAttachedToWindow()) return;
        Class<?> dep = cl.loadClass("com.android.systemui.Dependency");
        Method get = dep.getMethod("get", Class.class);
        Class<?> type = cl.loadClass("com.android.systemui.plugins.statusbar.StatusBarStateController");
        Class<?> listener = cl.loadClass("com.android.systemui.plugins.statusbar.StatusBarStateController$StateListener");
        states = get.invoke(null, type);
        aodExtras = field(get.invoke(null, cl.loadClass("com.motorola.keyguard.clock.MotoClockFaceProvider")),
                "aodExtraViewController");
        started = true;

        settings = new ContentObserver(main) {
            @Override public void onChange(boolean self) { guard(Overlay.this::readConfig); }
        };
        ctx.getContentResolver().registerContentObserver(Settings.Global.getUriFor(Config.KEY), false, settings);
        cfg = Config.read(ctx.getContentResolver());
        view.setConfig(cfg);

        batteryReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                guard(() -> { view.setBattery(BatteryText.of(ctx, i)); keepDrawing(150); });
            }
        };
        ctx.registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));

        watchBrightness();
        root.getOverlay().add(view);
        root.addOnLayoutChangeListener(this);
        root.getViewTreeObserver().addOnPreDrawListener(this);
        place();

        stateListener = Proxy.newProxyInstance(cl, new Class<?>[] {listener}, (proxy, m, args) -> {
            switch (m.getName()) {
                case "equals": return proxy == args[0];
                case "hashCode": return System.identityHashCode(proxy);
                case "toString": return "PixelAod";
                case "onDozeAmountChanged": guard(() -> { dozeAmount = (float) args[1]; apply(); }); return null;
                case "onDozingChanged": guard(() -> setDozing((boolean) args[0])); return null;
                case "onStateChanged":
                    if (args.length > 0 && Integer.valueOf(0).equals(args[0])) seenAwake = 0; // 0 = unlocked
                    return null;
                case "onPulsingChanged": guard(() -> setPulsing((boolean) args[0])); return null;
                default: return null;
            }
        });
        type.getMethod("addCallback", listener).invoke(states, stateListener);
        dozing = (boolean) type.getMethod("isDozing").invoke(states);
        dozeAmount = (float) type.getMethod("getDozeAmount").invoke(states);
        pulsing = (boolean) type.getMethod("isPulsing").invoke(states);
        wake = pulsing ? 1 : 0;
        apply();
        logger.log(Log.INFO, "overlay ready, " + cfg + ", dozing=" + dozing, null);
    }

    private void stop() throws Exception {
        if (!started) return;
        started = false;
        stopGlide();
        settled = false;
        leaveSubject();
        desk.clear();
        shown = 0;
        view.setWake(0, null, false);
        view.setAmount(0);
        motoAlpha(1);
        root.getOverlay().remove(view);
        root.removeOnLayoutChangeListener(this);
        root.getViewTreeObserver().removeOnPreDrawListener(this);
        if (settings != null) ctx.getContentResolver().unregisterContentObserver(settings);
        if (batteryReceiver != null) ctx.unregisterReceiver(batteryReceiver);
        if (brightness != null) ctx.getSystemService(DisplayManager.class).unregisterDisplayListener(brightness);
        settings = null;
        batteryReceiver = null;
        brightness = null;
        if (states != null && stateListener != null) {
            Class<?> listener = cl.loadClass("com.android.systemui.plugins.statusbar.StatusBarStateController$StateListener");
            cl.loadClass("com.android.systemui.plugins.statusbar.StatusBarStateController")
                    .getMethod("removeCallback", listener).invoke(states, stateListener);
        }
        stateListener = null;
    }

    private interface Step { void run() throws Exception; }

    /** Nothing here may ever take SystemUI down: the first error ends the overlay for this SystemUI run. */
    private void guard(Step s) {
        if (broken) return;
        try {
            s.run();
        } catch (Throwable t) {
            broken = true;
            logger.log(Log.ERROR, "overlay off after an error; Moto's always-on display is back", t);
            try { stop(); } catch (Throwable t2) { logger.log(Log.ERROR, "cleanup failed", t2); }
        }
    }

    // ---- state

    private void readConfig() {
        cfg = Config.read(ctx.getContentResolver());
        view.setConfig(cfg);
        desk.invalidate();
        desk();
        apply();
    }

    private void setDozing(boolean d) {
        dozing = d;
        if (!d) settled = false;
        if (d && !pulsing) {
            if (gliding != null) {
                glide(true); // locked again on the way to the lock screen
            } else if (seenAwake != 0 && cfg.on && !deskMode()) {
                wake = 1;
                keepDrawing(WAKE_MS + 200);
                glide(true);
            } else {
                wake = 0; // from an app: ours fades in with the doze amount
            }
            logger.log(Log.DEBUG, "dozing, lock clock was " + seenAwake, null);
            seenAwake = 0;
        } else if (!d && (gliding != null || shown > 0.9f)) {
            glide(false);
        }
        apply();
    }

    /** A pulse is the lock screen shown without waking up, for a tap or a new notification. */
    private void setPulsing(boolean p) {
        if (p == pulsing) return;
        logger.log(Log.DEBUG, "pulse " + p + ", dozing=" + dozing + ", at " + wake, null);
        pulsing = p;
        if (!p && !dozing) return; // woke up for good
        keepDrawing(WAKE_MS + 200);
        if (p && gliding == null && shown <= 0.9f) wake = 1;
        else glide(!p);
        apply();
    }

    /** From wherever the clock is to the lock screen, or back to the always-on display. */
    private void glide(boolean toAod) {
        float end = toAod ? 0 : 1;
        if (gliding != null && back == toAod) return;
        if (wake == end) {
            // Waking up out of a pulse: Moto ends the pulse first, which has just sent the clock back. It stays here.
            stopGlide();
            return;
        }
        boolean fresh = gliding == null;
        stopGlide();
        back = toAod;
        if (fresh) heading = toAod ? leaving() : null;
        // The first time on a screen it is not known yet where to go: stand still until Moto's clock is there.
        float room = !toAod && fresh && last.get(root.getWidth()) == null ? FIRST_WAIT : 0;
        float[] held = {0};
        boolean[] waiting = {room > 0};
        ValueAnimator a = ValueAnimator.ofFloat(wake, end + room)
                .setDuration(Math.round(WAKE_MS * Math.abs(end + room - wake)));
        a.setInterpolator(null); // linear, AodView shapes the movement
        a.addUpdateListener(x -> guard(() -> {
            if (gliding != x) return;
            float now = (float) x.getAnimatedValue();
            if (toAod) {
                wake = now;
            } else {
                waiting[0] &= now < room && !known();
                if (waiting[0]) held[0] = now;
                wake = Math.min(1, now - held[0]);
            }
            if (wake == end) {
                if (!toAod) remember();
                settled = toAod;
                stopGlide();
            }
            apply();
        }));
        gliding = a;
        a.start();
    }

    private void stopGlide() {
        ValueAnimator a = gliding;
        gliding = null;
        if (a != null) a.cancel();
    }

    /** Called every minute while dozing, with the display ready to take a frame. */
    void tick() {
        guard(() -> {
            if (!started || shown <= 0) return;
            keepDrawing(150);
            readContent();
            view.setBattery(BatteryText.now(ctx));
            readBrightness();
            view.invalidate();
        });
    }

    private void keepDrawing(long ms) {
        if (dozing) drawLock.acquire(ms);
    }

    private void apply() {
        if (!started) return;
        boolean on = cfg.on && !deskMode();
        if (gliding != null && on) {
            if (!back && wake > 0) aim();
            subject();
            if (back && shown <= 0) {
                readContent();
                view.setBattery(BatteryText.now(ctx));
            }
            shown = 1 - wake;
            view.setAmount(1);
            view.setWake(wake, heading, back);
            motoAlpha();
            return;
        }
        view.setWake(0, null, false);
        float a = on && wake == 0 ? settled ? 1 : dozeAmount : 0;
        if (a > 0 && shown <= 0) {
            readContent();
            view.setBattery(BatteryText.now(ctx));
        }
        if (a > 0) readBrightness();
        shown = a;
        view.setAmount(a);
        motoAlpha();
    }

    // ---- dimming in the dark

    /**
     * While dozing the system measures the room about once a minute and sets the display brightness by it, just after
     * our own tick; the event is what tells us. Without these hidden calls the picture is simply not dimmed.
     */
    private void watchBrightness() {
        DisplayManager.DisplayListener l = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) {}
            @Override public void onDisplayRemoved(int id) {}
            @Override public void onDisplayChanged(int id) {
                guard(() -> { if (started && shown > 0) readBrightness(); });
            }
        };
        DisplayManager dm = ctx.getSystemService(DisplayManager.class);
        try {
            long event = DisplayManager.class.getField("PRIVATE_EVENT_TYPE_DISPLAY_BRIGHTNESS").getLong(null);
            DisplayManager.class.getMethod("registerDisplayListener", DisplayManager.DisplayListener.class, Handler.class,
                    long.class, long.class).invoke(dm, l, main, 0L, event);
        } catch (ReflectiveOperationException | RuntimeException e) {
            logger.log(Log.WARN, "no brightness events, dimming follows once a minute", e);
            dm.registerDisplayListener(l, main);
        }
        brightness = l;
    }

    private void readBrightness() {
        float d = 1;
        if (!cfg.night.equals("off")) {
            try {
                Object info = android.view.Display.class.getMethod("getBrightnessInfo").invoke(ctx.getDisplay());
                if (info != null) d = Dimmer.opacity(cfg.night, info.getClass().getField("adjustedBrightness").getFloat(info));
            } catch (ReflectiveOperationException | RuntimeException e) {
                if (!dimFailed) logger.log(Log.WARN, "can't read the display brightness, not dimming", e);
                dimFailed = true;
            }
        }
        if (Math.abs(d - dim) < 0.01f) return;
        dim = d;
        view.setDim(d);
        keepDrawing(150);
    }

    private void motoAlpha() {
        // On the way, Moto's clock appears once ours has all but arrived on top of it.
        float a = 1 - shown;
        if (gliding != null) {
            // On the way back it is gone at once: ours starts in the same place, and Moto is already changing to its
            // small one.
            a = back ? 0 : AodView.part(wake, AodView.MOTO_IN, AodView.MOTO_DONE);
        } else if (dozing && !pulsing && wake == 0 && cfg.on && !deskMode()) {
            a = 0; // no sight of the small one while ours fades in
        }
        motoAlpha(a);
    }

    /** Where Moto's clocks came to rest (their translation), by view, screen and pulse or awake. */
    private final Map<String, float[]> rest = new java.util.HashMap<>();

    private String restKey(View v, boolean pulse) { return v.getId() + "/" + root.getWidth() + "/" + pulse; }

    private float[] resting(View v) {
        float[] at = rest.get(restKey(v, pulsing));
        return at != null ? at : rest.get(restKey(v, !pulsing)); // only slightly different
    }

    private void remember() {
        for (String id : new String[] {"lockscreen_clock_view", "lockscreen_clock_view_large"}) {
            View v = find(id);
            if (v != null && v.getVisibility() == View.VISIBLE) {
                rest.put(restKey(v, pulsing), new float[] {v.getTranslationX(), v.getTranslationY()});
            }
        }
        if (heading != null) last.put(root.getWidth(), heading);
    }

    /**
     * Moto shows its small clock while dozing and needs a moment (longer right after a start) to bring back the large
     * one, so until its clock appears go by what is expected: the same as last time, or else the large one.
     */
    private void aim() {
        AodView.Target seen = lockClock(), known = last.get(root.getWidth());
        if (known == null) known = heading != null ? heading : largeClock(false);
        if (known != null && (seen == null || seen.oneLine() != known.oneLine())) {
            boolean wait = known.oneLine() ? wake < 0.3f : wake < AodView.MOTO_IN && !cards();
            if (wait) seen = known;
        }
        if (seen != null) heading = seen;
    }

    /** The lock clock that is about to be replaced by the always-on one. */
    private AodView.Target leaving() {
        AodView.Target known = last.get(root.getWidth());
        // Moto may have switched to its small clock already, but the large one is still laid out.
        boolean large = seenAwake != 0 ? seenAwake == LARGE : known != null && !known.oneLine();
        AodView.Target t = large ? largeClock(true) : smallClock();
        if (t != null) return t;
        return known != null ? known : lockClock();
    }

    // ---- the wallpaper's subject in front of the clock

    private static final String SUBJECT = "zz_moto_lockscreen_wallpaper_fg";
    private final Paint erase = new Paint();
    private boolean subjectFailed;

    /** A layer of the large clock. They are id namespaces of their own, which findViewById doesn't look into. */
    private View layer(String name) {
        View box = find("lockscreen_clock_view_large");
        if (!(box instanceof ViewGroup)) return null;
        int id = id(name);
        for (int i = 0; id != 0 && i < ((ViewGroup) box).getChildCount(); i++) {
            if (((ViewGroup) box).getChildAt(i).getId() == id) return ((ViewGroup) box).getChildAt(i);
        }
        return null;
    }

    private boolean behindSubject(View v) {
        View bg = layer("zz_moto_lockscreen_clock_bg");
        for (Object p = v; bg != null && p instanceof View; p = ((View) p).getParent()) if (p == bg) return true;
        return false;
    }

    /**
     * Moto paints a cut-out of the wallpaper's subject over its clock. That only looks right at full brightness, so it
     * waits for the phone to be fully awake and then fades it in, late. Here the cut-out erases the clock instead, which
     * is right at any brightness, so it can be there all the time.
     */
    private void subject() {
        if (subjectFailed) return;
        try {
            View box = find("lockscreen_clock_view_large"), fg = layer(SUBJECT);
            ImageView image = box == null || fg == null ? null : picture(fg);
            boolean on = cfg.on && image != null;
            if (fg != null && box != null) {
                int type = on ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE;
                if (fg.getLayerType() != type) {
                    erase.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
                    fg.setLayerType(type, on ? erase : null);
                    logger.log(Log.DEBUG, "wallpaper subject in front of the clock: " + on
                            + (on ? " " + image.getDrawable() : ""), null);
                    box.setLayerType(type, null); // so that only the clock is erased, not the screen behind it
                }
                // Moto sets this to 0 while dozing and animates it after waking up.
                if (on && fg.getAlpha() != 1) fg.setAlpha(1);
            }
            Matrix place = null;
            if (on) {
                // Moto cancels out the clock's movement for the cut-out, so the plain layout position is right.
                float x = image.getPaddingLeft(), y = image.getPaddingTop();
                for (View v = image; v != root; v = (View) v.getParent()) {
                    x += v.getLeft();
                    y += v.getTop();
                }
                place = new Matrix(image.getImageMatrix());
                place.postTranslate(x, y);
            }
            view.setSubject(on ? image.getDrawable() : null, place);
        } catch (RuntimeException e) {
            subjectFailed = true;
            logger.log(Log.WARN, "the wallpaper's subject is left to Moto", e);
            leaveSubject();
        }
    }

    private void leaveSubject() {
        view.setSubject(null, null);
        for (View v : new View[] {layer(SUBJECT), find("lockscreen_clock_view_large")}) {
            if (v != null) v.setLayerType(View.LAYER_TYPE_NONE, null);
        }
    }

    private static ImageView picture(View v) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof ImageView) return ((ImageView) v).getDrawable() == null ? null : (ImageView) v;
        for (int i = 0; v instanceof ViewGroup && i < ((ViewGroup) v).getChildCount(); i++) {
            ImageView found = picture(((ViewGroup) v).getChildAt(i));
            if (found != null) return found;
        }
        return null;
    }

    /** Notes which clock is on the lock screen while awake, frame by frame, as Moto swaps it before it says so. */
    private void watchLockScreen() {
        if (visible(find("lockscreen_clock_view_large"))) seenAwake = LARGE;
        else if (visible(find("lockscreen_clock_view"))) seenAwake = SMALL;
        else seenAwake = 0;
    }

    private static boolean visible(View v) {
        if (v == null || !v.isShown()) return false;
        float a = 1;
        for (Object p = v; p instanceof View; p = ((View) p).getParent()) a *= ((View) p).getAlpha();
        return a > 0.5f;
    }

    /** Whether it is clear which clock the lock screen will have. */
    private boolean known() {
        return last.get(root.getWidth()) != null || largeClock(false) != null || cards();
    }

    /** Media or other cards in the middle of the screen, which leave room for the small clock only. */
    private boolean cards() {
        for (String id : CARDS) {
            View v = find(id);
            if (v != null && v.isShown() && v.getHeight() > 0 && v.getAlpha() > 0) return true;
        }
        return false;
    }

    /**
     * The digits of the clock on Moto's lock screen: the large two-line one, or the small one at the top while media or
     * notifications need the room. Null for any other kind of clock.
     */
    private AodView.Target lockClock() {
        AodView.Target t = largeClock(false);
        String kind = "large";
        if (t == null) {
            t = smallClock();
            kind = "small";
        }
        if (t != null && !kind.equals(landed)) {
            logger.log(Log.DEBUG, kind + " lock clock at " + wake + ": " + java.util.Arrays.toString(t.digits), null);
            landed = kind;
        }
        return t;
    }

    private AodView.Target smallClock() {
        View v = find("lockscreen_clock_view");
        if (!(v instanceof TextView) || v.getVisibility() != View.VISIBLE) return null;
        TextView t = (TextView) v;
        String s = String.valueOf(t.getText());
        if (!s.matches("\\d{1,2}:\\d{2}")) return null;
        int colon = s.indexOf(':');
        RectF[] d = {colon == 1 ? null : digit(t, 0), digit(t, colon - 1), digit(t, colon + 1), digit(t, colon + 2)};
        return d[1] == null || d[2] == null || d[3] == null ? null : new AodView.Target(d, new int[4], 0);
    }

    /** It comes from a plugin, so it is recognized by what it shows: the hours above the minutes. */
    private AodView.Target largeClock(boolean evenHidden) {
        View box = find("lockscreen_clock_view_large");
        if (!(box instanceof ViewGroup) || !evenHidden && box.getVisibility() != View.VISIBLE) return null;
        List<TextView> all = new ArrayList<>();
        collectLines((ViewGroup) box, all);
        TextView hours = null, minutes = null;
        RectF h = null, m = null;
        for (TextView t : all) {
            if (t.getText() == null || !t.getText().toString().matches("\\d{1,2}")) continue;
            RectF r = digit(t, t.getText().length() - 1);
            if (r == null) continue;
            if (h == null || r.bottom < h.top) {
                if (h != null && m == null) { minutes = hours; m = h; }
                hours = t;
                h = r;
            } else if (r.top > h.bottom && m == null) {
                minutes = t;
                m = r;
            }
        }
        if (m == null || minutes.getText().length() != 2) return null;
        Paint p = minutes.getPaint();
        boolean one = hours.getText().length() == 1;
        RectF[] d = {one ? null : digit(hours, 0), h, digit(minutes, 0), m};
        center(hours, one ? null : d[0], d[1]);
        center(minutes, d[2], d[3]);
        AodView.Target t = new AodView.Target(d, new int[] {one ? 0 : color(hours, 0), color(hours, one ? 0 : 1), color(minutes, 0),
                color(minutes, 1)}, p.getStyle() == Paint.Style.FILL ? 0 : p.getStrokeWidth());
        t.hoursBehind = behindSubject(hours);
        t.minutesBehind = behindSubject(minutes);
        return t;
    }

    /** The large clock's digits have a color each. 0 if it isn't known. */
    private static int color(TextView t, int i) {
        if (!(t.getText() instanceof Spanned)) return 0;
        ForegroundColorSpan[] c = ((Spanned) t.getText()).getSpans(i, i + 1, ForegroundColorSpan.class);
        return c.length == 0 ? 0 : c[c.length - 1].getForegroundColor();
    }

    /** Centers of the digits as really drawn, by view, text and size: the layout's own positions are a little off. */
    private final Map<String, float[]> ink = new java.util.HashMap<>();

    private void center(TextView t, RectF first, RectF second) {
        int w = t.getWidth() / 2, h = t.getHeight() / 2, n = first == null ? 1 : 2;
        if (w == 0 || h == 0 || second == null) return;
        float[] at = ink.computeIfAbsent(t.getText() + "/" + w + "/" + h, k -> {
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.scale(0.5f, 0.5f);
            t.draw(c);
            int[] px = new int[w * h];
            b.getPixels(px, 0, w, 0, 0, w, h);
            List<Float> found = new ArrayList<>();
            int from = -1;
            for (int x = 0; x <= w; x++) {
                boolean any = false;
                for (int y = 0; x < w && y < h && !any; y++) any = px[y * w + x] >>> 24 > 24;
                if (any && from < 0) from = x;
                if (!any && from >= 0) {
                    found.add((from + x) / 2f * 2);
                    from = -1;
                }
            }
            return found.size() == 2 ? new float[] {found.get(0), found.get(1)}
                    : found.size() == 1 ? new float[] {found.get(0)} : new float[0];
        });
        if (ink.size() > 8) ink.clear();
        if (at.length != n) return;
        float left = 0;
        for (View v = t; v != root; v = (View) v.getParent()) left += v.getLeft() - ((View) v.getParent()).getScrollX();
        if (first != null) first.offset(left + at[0] - first.centerX(), 0);
        second.offset(left + at[n - 1] - second.centerX(), 0);
    }

    /** Where a text view will rest when Moto's own movement is over: one character, in the root's coordinates. */
    private RectF digit(TextView t, int i) {
        Layout l = t.getLayout();
        if (l == null || t.getWidth() == 0 || l.getText().length() <= i) return null;
        TextPaint p = new TextPaint(t.getPaint());
        // Letter spacing is half before and half after each character.
        float half = p.getLetterSpacing() * p.getTextSize() / 2;
        p.setLetterSpacing(0);
        Rect g = new Rect();
        p.getTextBounds(t.getText().toString(), i, i + 1, g);
        if (g.isEmpty()) return null;
        RectF r = new RectF(g);
        r.offset(t.getTotalPaddingLeft() + l.getPrimaryHorizontal(i) + half, t.getBaseline());
        for (View v = t; v != root; v = (View) v.getParent()) {
            float[] at = v.getParent() == root ? resting(v) : null;
            // The clock itself may still be sliding into place: go straight to where it came to rest the last time.
            if (at != null) r.offset(at[0], at[1]);
            else v.getMatrix().mapRect(r);
            r.offset(v.getLeft(), v.getTop());
            if (!(v.getParent() instanceof View)) return null;
            r.offset(-((View) v.getParent()).getScrollX(), -((View) v.getParent()).getScrollY());
        }
        return r;
    }

    private void motoAlpha(float a) {
        for (String id : MOTO) {
            View v = find(id);
            // transitionAlpha is separate from the alpha and visibility that Moto animates.
            if (v != null && v.getTransitionAlpha() != a) v.setTransitionAlpha(a);
        }
    }

    private boolean deskMode() {
        View v = find("desk_mode_root_view");
        return v != null && v.getVisibility() == View.VISIBLE;
    }

    /** The always-on clock for desk mode. If that fails only desk mode goes back to Moto's. */
    private void desk() {
        if (!started || deskFailed) return;
        try {
            View v = cfg.on ? find("desk_mode_root_view") : null;
            if (v != null && v.getVisibility() == View.VISIBLE) desk.update(v);
            else desk.clear();
        } catch (RuntimeException e) {
            deskFailed(e);
        }
    }

    private void deskFailed(RuntimeException e) {
        if (deskFailed) return;
        deskFailed = true;
        logger.log(Log.WARN, "the desk mode clock is left to Moto", e);
        desk.clear();
    }

    @Override
    public boolean onPreDraw() {
        desk();
        if (started && !dozing && gliding == null) guard(this::watchLockScreen);
        if (started && (!dozing || pulsing || gliding != null)) subject();
        if (started && shown > 0) {
            guard(() -> {
                if (deskMode()) {
                    apply();
                    return;
                }
                motoAlpha();
                // While fading out to the lock screen Moto's cards come back; the picture stays as it was.
                if (dozing && wake == 0) readContent();
            });
        }
        return true;
    }

    @Override
    public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
        guard(this::place);
    }

    private void place() {
        int w = root.getWidth(), h = root.getHeight();
        if (w == 0 || h == 0 || (w == view.getWidth() && h == view.getHeight())) return;
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, w, h);
    }

    // ---- content, read from Moto's (hidden) views

    private void readContent() {
        StringBuilder sig = new StringBuilder();
        AodView.Line date = null, weather = null;
        List<AodView.Line> extras = new ArrayList<>();
        View slice = find("keyguard_slice_view");
        if (slice instanceof ViewGroup) {
            List<TextView> lines = new ArrayList<>();
            collectLines((ViewGroup) slice, lines);
            for (TextView t : lines) {
                String s = t.getText() == null ? "" : t.getText().toString();
                Drawable d = t.getCompoundDrawablesRelative()[0];
                if (d == null) d = t.getCompoundDrawables()[0];
                String kind = t.getTag() instanceof Uri ? ((Uri) t.getTag()).getLastPathSegment() : "title";
                if (s.isEmpty() && d == null) continue;
                sig.append(kind).append('=').append(s).append('@').append(System.identityHashCode(d)).append('|');
                boolean isWeather = "weather".equals(kind);
                AodView.Line line = new AodView.Line(s, picture(d, !isWeather), !isWeather);
                if ("date".equals(kind)) date = line;
                else if (isWeather) weather = line;
                else extras.add(line);
            }
        }
        if (date == null) {
            Calendar now = Calendar.getInstance();
            String s = DateFormat.format(DateFormat.getBestDateTimePattern(ctx.getResources().getConfiguration()
                    .getLocales().get(0), "EEEMMMd"), now).toString();
            date = new AodView.Line(s, null, true);
            sig.append(s).append('|');
        }

        List<Bitmap> icons = new ArrayList<>();
        ViewGroup row = iconRow();
        if (row != null) {
            for (int i = 0; i < row.getChildCount(); i++) {
                View v = row.getChildAt(i);
                if (!(v instanceof ImageView) || v.getVisibility() != View.VISIBLE) continue;
                Drawable d = ((ImageView) v).getDrawable();
                Bitmap b = picture(d, true);
                if (b == null) continue;
                icons.add(b);
                sig.append(System.identityHashCode(d)).append(',');
            }
        }

        boolean crowded = cards();
        sig.append(crowded);
        if (sig.toString().equals(signature)) return;
        signature = sig.toString();
        view.setContent(date, weather, extras, icons, crowded);
        keepDrawing(150);
    }

    private static void collectLines(ViewGroup g, List<TextView> out) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.getVisibility() != View.VISIBLE) continue;
            if (v instanceof TextView) out.add((TextView) v);
            else if (v instanceof ViewGroup) collectLines((ViewGroup) v, out);
        }
    }

    /** Moto's AOD icon row. It moves between the keyguard and the clock plugin, so it is asked for, not looked up. */
    private ViewGroup iconRow() {
        try {
            Map<?, ?> views = (Map<?, ?>) aodExtras.getClass().getMethod("getViewMap").invoke(aodExtras);
            Object v = views.get(1);
            return v instanceof ViewGroup ? (ViewGroup) v : null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("icon row", e);
        }
    }

    private Bitmap picture(Drawable d, boolean silhouette) {
        if (d == null) return null;
        Bitmap b = pictures.get(d);
        if (b == null) {
            b = AodView.render(d, Math.round(26 * dp), silhouette);
            pictures.put(d, b);
        }
        return b;
    }

    // ---- lookups

    private final Map<String, Integer> ids = new java.util.HashMap<>();

    private int id(String name) {
        Integer id = ids.get(name);
        if (id == null) {
            id = ctx.getResources().getIdentifier(name, "id", "com.android.systemui");
            ids.put(name, id);
        }
        return id;
    }

    private View find(String name) {
        int id = id(name);
        return id == 0 ? null : root.findViewById(id);
    }

    private static Object field(Object o, String name) throws ReflectiveOperationException {
        java.lang.reflect.Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }
}
