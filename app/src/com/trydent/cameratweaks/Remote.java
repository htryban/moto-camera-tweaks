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
 * Also VIEWFINDER (reply "l,t,r,b,dispW,dispH"), ZOOM (optional float extra value; reply "cur;min;max;presets"), and a
 * VIEWFINDER_CHANGED push to Watch Shutter, see {@link CameraProbe}.
 *
 * The receiver requires android.permission.DUMP, which only the shell and root hold.
 */
final class Remote {
    static final String ACTION_FLASH = "com.trydent.cameratweaks.FLASH";
    static final String ACTION_PAUSED = "com.trydent.cameratweaks.CAMERA_PAUSED";
    static final String ACTION_RESUMED = "com.trydent.cameratweaks.CAMERA_RESUMED";
    /** The only listener (Watch Shutter's live preview); sent explicitly, and dropped when it isn't listening. */
    private static final String LISTENER = "com.trydent.watchshutter";
    private static final String SETTINGS = "com.motorola.camera.settings.SettingsManager";

    static final String ACTION_VIEWFINDER = "com.trydent.cameratweaks.VIEWFINDER";
    static final String ACTION_VIEWFINDER_CHANGED = "com.trydent.cameratweaks.VIEWFINDER_CHANGED";
    static final String ACTION_ZOOM = "com.trydent.cameratweaks.ZOOM";

    private final Hook module;
    private final CameraProbe probe;
    private boolean registered;
    private Object flashKey;
    private Method get, set;
    private Field value;

    Remote(Hook module) { this.module = module; this.probe = new CameraProbe(module); }

    void install(ClassLoader cl) throws Throwable {
        try { probe.install(cl); } catch (Throwable t) { module.log(Log.WARN, Hook.TAG, "probe install failed", t); }
        // SettingsManager is only touched later, from onResume: initializing it here, before the app has set
        // itself up, breaks its static initializer. Register once, from the first activity that resumes (the app context exists by then).
        module.hook(Activity.class.getDeclaredMethod("onResume"))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object r = chain.proceed();
                    Activity a = (Activity) chain.getThisObject();
                    if (!registered) register(a.getApplicationContext(), cl);
                    notifyState(a, ACTION_RESUMED);
                    probe.onResumed(a);
                    return r;
                });
        // Tell the preview remote BEFORE the camera goes away, so it can stop streaming the screen before another app
        // appears on it.
        module.hook(Activity.class.getDeclaredMethod("onPause"))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    notifyState((Activity) chain.getThisObject(), ACTION_PAUSED);
                    return chain.proceed();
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
        // VIEWFINDER: reply "left,top,right,bottom,displayW,displayH". ZOOM: optional float "value"; reply "cur;min;max;presets".
        app.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                String r = probe.viewfinder();
                setResultCode(r != null ? 1 : 0);
                setResultData(r != null ? r : "no viewfinder");
            }
        }, new IntentFilter(ACTION_VIEWFINDER), "android.permission.DUMP", null, Context.RECEIVER_EXPORTED);
        app.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                final PendingResult pr = goAsync();
                float v = i.hasExtra("value") ? i.getFloatExtra("value", 0f) : 0f;
                probe.zoom(v, s -> {
                    pr.setResultCode(s != null ? 1 : 0);
                    pr.setResultData(s != null ? s : "no zoom control");
                    pr.finish();
                });
            }
        }, new IntentFilter(ACTION_ZOOM), "android.permission.DUMP", null, Context.RECEIVER_EXPORTED);
        module.log(Log.INFO, Hook.TAG, "remote flash receiver registered");
    }

    /** Explicit broadcast to the preview remote with the rect as extra "rect" (see {@link CameraProbe#viewfinder}). */
    static void sendToListener(Context c, String action, String rect) {
        try {
            c.sendBroadcast(new Intent(action).setPackage(LISTENER).putExtra("rect", rect).addFlags(Intent.FLAG_RECEIVER_FOREGROUND));
        } catch (Throwable ignored) { }
    }

    private void notifyState(Activity a, String action) {
        try {
            a.sendBroadcast(new Intent(action).setPackage(LISTENER).addFlags(Intent.FLAG_RECEIVER_FOREGROUND));
        } catch (Throwable t) {
            module.log(Log.WARN, Hook.TAG, "state broadcast failed", t);
        }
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
