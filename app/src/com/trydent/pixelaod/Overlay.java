package com.trydent.pixelaod;

import android.animation.ValueAnimator;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.AssetManager;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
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
 * is in desk mode, everything is Moto's again. Any error turns the overlay off and brings Moto's views back.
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
    private float unpulsed = 1f;
    private float shown = -1f;
    private String signature = "";
    private ValueAnimator fade;
    private BroadcastReceiver batteryReceiver;
    private ContentObserver settings;
    private DisplayManager.DisplayListener brightness;
    private float dim = 1f;
    private boolean dimFailed;

    Overlay(ViewGroup root, ClassLoader cl, AssetManager fonts, Logger logger) {
        this.root = root;
        this.cl = cl;
        this.logger = logger;
        ctx = root.getContext();
        dp = ctx.getResources().getDisplayMetrics().density;
        view = new AodView(ctx, fonts);
        view.setAmount(0);
        view.setOnError(e -> guard(() -> { throw e; }));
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
                case "onPulsingChanged": guard(() -> setPulsing((boolean) args[0])); return null;
                default: return null;
            }
        });
        type.getMethod("addCallback", listener).invoke(states, stateListener);
        dozing = (boolean) type.getMethod("isDozing").invoke(states);
        dozeAmount = (float) type.getMethod("getDozeAmount").invoke(states);
        pulsing = (boolean) type.getMethod("isPulsing").invoke(states);
        unpulsed = pulsing ? 0 : 1;
        apply();
        logger.log(Log.INFO, "overlay ready, " + cfg + ", dozing=" + dozing, null);
    }

    private void stop() throws Exception {
        if (!started) return;
        started = false;
        if (fade != null) fade.cancel();
        shown = 0;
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
        apply();
    }

    private void setDozing(boolean d) {
        dozing = d;
        if (!pulsing) {
            // Waking up right after a pulse: stay with Moto's lock screen instead of fading ours back in.
            if (fade != null) fade.cancel();
            if (d) unpulsed = 1;
        }
        apply();
    }

    private void setPulsing(boolean p) {
        if (p == pulsing) return;
        pulsing = p;
        if (fade != null) fade.cancel();
        if (!p && !dozing) return;
        keepDrawing(700);
        fade = ValueAnimator.ofFloat(unpulsed, p ? 0 : 1).setDuration(p ? 250 : 350);
        fade.addUpdateListener(a -> guard(() -> { unpulsed = (float) a.getAnimatedValue(); apply(); }));
        fade.start();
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
        float a = cfg.on && !deskMode() ? dozeAmount * unpulsed : 0;
        if (a > 0 && shown <= 0) {
            readContent();
            view.setBattery(BatteryText.now(ctx));
        }
        if (a > 0) readBrightness();
        shown = a;
        view.setAmount(a);
        motoAlpha(1 - a);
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

    @Override
    public boolean onPreDraw() {
        if (started && shown > 0) {
            guard(() -> {
                if (deskMode()) {
                    apply();
                    return;
                }
                motoAlpha(1 - shown);
                // While fading out to the lock screen Moto's cards come back; the picture stays as it was.
                if (dozing && !pulsing) readContent();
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

        boolean crowded = false;
        for (String id : CARDS) {
            View v = find(id);
            crowded |= v != null && v.isShown() && v.getHeight() > 0 && v.getAlpha() > 0;
        }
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

    private View find(String name) {
        Integer id = ids.get(name);
        if (id == null) {
            id = ctx.getResources().getIdentifier(name, "id", "com.android.systemui");
            ids.put(name, id);
        }
        return id == 0 ? null : root.findViewById(id);
    }

    private static Object field(Object o, String name) throws ReflectiveOperationException {
        java.lang.reflect.Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }
}
