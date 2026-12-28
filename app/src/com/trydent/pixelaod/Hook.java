package com.trydent.pixelaod;

import android.app.Application;
import android.content.Context;
import android.content.res.AssetManager;
import android.util.AttributeSet;
import android.util.Log;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * SystemUI: attaches an {@link Overlay} to every KeyguardRootView (the view that holds Moto's lock screen and always-on
 * display) and forwards the once-a-minute doze tick to it.
 */
public class Hook extends XposedModule {
    static final String TAG = "PixelAod";
    static final String SYSTEMUI = "com.android.systemui";
    private WeakReference<Overlay> current = new WeakReference<>(null);

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage() || !param.getPackageName().equals(SYSTEMUI)) return;
        if (!SYSTEMUI.equals(Application.getProcessName())) return;
        ClassLoader cl = param.getClassLoader();
        try {
            Constructor<?> root = cl.loadClass("com.android.systemui.keyguard.ui.view.KeyguardRootView")
                    .getDeclaredConstructor(Context.class, AttributeSet.class);
            Method tick = cl.loadClass("com.android.systemui.statusbar.phone.DozeServiceHost")
                    .getDeclaredMethod("dozeTimeTick");
            hook(root).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object r = chain.proceed();
                attach((ViewGroup) chain.getThisObject(), cl);
                return r;
            });
            hook(tick).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object r = chain.proceed();
                Overlay o = current.get();
                if (o != null) o.tick();
                return r;
            });
            log(Log.INFO, TAG, "hooks installed");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "install failed, always-on display unchanged", t);
        }
    }

    private void attach(ViewGroup root, ClassLoader cl) {
        try {
            AssetManager fonts = root.getContext().getPackageManager()
                    .getResourcesForApplication(getModuleApplicationInfo()).getAssets();
            Overlay o = new Overlay(root, cl, fonts, (p, msg, t) -> log(p, TAG, msg, t));
            current = new WeakReference<>(o); // the root holds it as its attach listener
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "attach failed, always-on display unchanged", t);
        }
    }
}
