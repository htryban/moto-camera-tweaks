package com.trydent.cameratweaks;

import android.util.Log;

import java.lang.reflect.Constructor;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * Moto camera (com.motorola.camera5): picking 3 s / 10 s (or any other value) in the control panel does nothing when
 * the phone's animator duration scale is below 1x.
 *
 * Why: tapping an option collapses the row and launches a coroutine, in the row's own composition scope, that waits the
 * collapse animation's duration (an unscaled integer resource) and only then calls ControlPanelViewModel.onClickSetting.
 * With animations sped up, the collapse finishes early, the row leaves the composition, its scope is cancelled, and the
 * coroutine dies before it applies the value. (Verified with a probe: setControlPanelItemExpanded(false) followed by no
 * onClickSetting at all.)
 *
 * Fix: the coroutine's constructor gets a delay of 0, so the value is applied right away, while the row still exists.
 *
 * Also adds an iPhone-style blinking flash during the self-timer countdown ({@link TimerFlash}), and a root-only
 * broadcast to read and set the flash mode ({@link Remote}).
 */
public class Hook extends XposedModule {
    static final String TAG = "CameraTweaks";
    static final String EXPAND_JOB =
            "com.motorola.camera.ui.controls_2020.controlpanel.ControlPanelComposeItemKt$ControlPanelSettingExpand$2$1$1$1$1$1$1$1";

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!param.getPackageName().equals("com.motorola.camera5") || !param.isFirstPackage()) return;
        try {
            install(param.getClassLoader());
        } catch (Throwable t) {
            log(Log.WARN, TAG, "install failed", t);
        }
    }

    private void install(ClassLoader cl) throws Throwable {
        Class<?> job = cl.loadClass(EXPAND_JOB);
        int hooked = 0;
        for (Constructor<?> c : job.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            // (int animDuration, ControlPanelViewModel, ControlPanelSettingItem, int index, Continuation)
            if (p.length != 5 || p[0] != int.class) continue;
            hook(c).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object[] args = chain.getArgs().toArray();
                args[0] = 0;
                return chain.proceed(args);
            });
            hooked++;
        }
        log(Log.INFO, TAG, hooked == 1 ? "control panel delay hook installed" : "control panel delay hook: " + hooked + " constructors hooked");
        TimerFlash flash = new TimerFlash(this);
        try {
            flash.install(cl);
            log(Log.INFO, TAG, "timer flash hooks installed");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "timer flash install failed", t);
        }
        try {
            new Burst(this, flash).install(cl);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "burst install failed", t);
        }
        try {
            new Remote(this).install(cl);
            log(Log.INFO, TAG, "remote control hooks installed");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "remote control install failed", t);
        }
    }
}
