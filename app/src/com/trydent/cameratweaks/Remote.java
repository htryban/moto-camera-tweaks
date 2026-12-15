package com.trydent.cameratweaks;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * Lets root (or adb shell) read and change the camera's flash mode while the camera is running, for remotes such as
 * Watch Shutter:
 * <pre>
 *   am broadcast --user 0 -a com.trydent.cameratweaks.FLASH -p com.motorola.camera5 [--ei value N]
 * </pre>
 * N: 0 off, 1 on, 2 auto, 3 torch. The reply is result code 1 with the current value as data; without the module, or
 * with the camera not running, the result is 0.
 *
 * The receiver requires android.permission.DUMP, which only the shell and root hold.
 */
final class Remote {
    static final String ACTION_FLASH = "com.trydent.cameratweaks.FLASH";
    private static final String SETTINGS = "com.motorola.camera.settings.SettingsManager";

    private final Hook module;
    private boolean registered;
    private Object flashKey;
    private Method get, set;
    private Field value;

    Remote(Hook module) { this.module = module; }

    void install(ClassLoader cl) throws NoSuchMethodException {
        // SettingsManager is only touched later, from onResume: initializing it here, before the app has set
        // itself up, breaks its static initializer. Register once, from the first activity that resumes (the app context exists by then).
        module.hook(Activity.class.getDeclaredMethod("onResume"))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object r = chain.proceed();
                    if (!registered) register(((Activity) chain.getThisObject()).getApplicationContext(), cl);
                    return r;
                });
    }

    private synchronized void register(Context app, ClassLoader cl) {
        if (registered) return;
        registered = true;
        try {
            Class<?> sm = cl.loadClass(SETTINGS);
            Class<?> keyCls = cl.loadClass(SETTINGS + "$Key");
            flashKey = sm.getField("FLASH").get(null);
            get = sm.getMethod("get", keyCls);
            set = sm.getMethod("set", keyCls, Object.class);
        } catch (Throwable t) {
            module.log(Log.WARN, Hook.TAG, "remote: SettingsManager not found", t);
            return;
        }
        app.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                try {
                    if (i.hasExtra("value")) {
                        int v = i.getIntExtra("value", 0);
                        if (v < 0 || v > 3) { setResultCode(0); setResultData("bad value " + v); return; }
                        set.invoke(null, flashKey, v);
                        module.log(Log.INFO, Hook.TAG, "remote: flash set to " + v);
                    }
                    setResultCode(1);
                    setResultData(String.valueOf(current()));
                } catch (Throwable t) {
                    module.log(Log.WARN, Hook.TAG, "remote flash failed", t);
                    setResultCode(0);
                    setResultData(String.valueOf(t));
                }
            }
        }, new IntentFilter(ACTION_FLASH), "android.permission.DUMP", null, Context.RECEIVER_EXPORTED);
        module.log(Log.INFO, Hook.TAG, "remote flash receiver registered");
    }

    private int current() throws Throwable {
        Object setting = get.invoke(null, flashKey);
        if (value == null) value = findField(setting.getClass(), "mValue");
        return (Integer) value.get(setting);
    }

    private static Field findField(Class<?> c, String name) throws NoSuchFieldException {
        for (; c != null; c = c.getSuperclass()) {
            try { Field f = c.getDeclaredField(name); f.setAccessible(true); return f; } catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }
}
