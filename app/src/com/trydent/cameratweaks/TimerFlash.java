package com.trydent.cameratweaks;

import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import io.github.libxposed.api.XposedInterface;

/**
 * iPhone-style self-timer flash: while the Moto camera counts down, the rear flash blinks once a second, then faster
 * in the last three seconds, and is off again before the photo is taken.
 *
 * The camera app holds the camera, so CameraManager.setTorchMode is refused. Instead this remembers the app's own
 * preview (its last setRepeatingRequest), and for each blink submits a copy of that request with FLASH_MODE_TORCH,
 * then puts the original back. Off with `settings put global camera_tweaks_timer_flash 0`.
 */
final class TimerFlash {
    static final String KEY_ENABLED = "camera_tweaks_timer_flash";

    private final Hook mod;
    private final Handler main = new Handler(Looper.getMainLooper());

    // The app's current preview, as it last set it.
    private volatile CameraCaptureSession session;
    private volatile CaptureRequest request;
    private volatile CameraCaptureSession.CaptureCallback callback;
    private volatile Handler handler;

    private final ThreadLocal<Boolean> ours = new ThreadLocal<>();
    private boolean lit;
    private boolean loggedOk;
    private int generation;

    private Constructor<CaptureRequest> copyCtor;
    private Field settingsField;
    private Method metadataSet;

    TimerFlash(Hook mod) {
        this.mod = mod;
    }

    void install(ClassLoader cl) throws Throwable {
        copyCtor = CaptureRequest.class.getDeclaredConstructor(CaptureRequest.class);
        copyCtor.setAccessible(true);
        settingsField = CaptureRequest.class.getDeclaredField("mLogicalCameraSettings");
        settingsField.setAccessible(true);
        metadataSet = settingsField.getType().getMethod("set", CaptureRequest.Key.class, Object.class);

        // Remember the app's preview request (every session implementation that the app might get).
        for (String impl : new String[]{
                "android.hardware.camera2.impl.CameraCaptureSessionImpl",
                "android.hardware.camera2.impl.CameraConstrainedHighSpeedCaptureSessionImpl"}) {
            Class<?> c;
            try {
                c = Class.forName(impl);
            } catch (ClassNotFoundException e) {
                continue;
            }
            Method m = c.getDeclaredMethod("setRepeatingRequest", CaptureRequest.class,
                    CameraCaptureSession.CaptureCallback.class, Handler.class);
            mod.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (ours.get() == null) {
                    session = (CameraCaptureSession) chain.getThisObject();
                    request = (CaptureRequest) chain.getArg(0);
                    callback = (CameraCaptureSession.CaptureCallback) chain.getArg(1);
                    handler = (Handler) chain.getArg(2);
                    lit = false; // the app replaced the preview: whatever we had lit is gone
                }
                return chain.proceed();
            });
        }

        // Follow the countdown: register our own callback each time a countdown starts.
        Class<?> mgr = cl.loadClass("com.motorola.camera.countdown.TimerCountdownManager");
        Class<?> cbIface = cl.loadClass("com.motorola.camera.countdown.TimerCountdownCallback");
        Method register = mgr.getDeclaredMethod("registerCallback", cbIface);
        Object cb = Proxy.newProxyInstance(cl, new Class<?>[]{cbIface}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "onCountdown": onTick((Integer) args[1]); return null;
                case "onCountDownFinish":
                case "onCountDownCancel": main.post(this::stop); return null;
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                case "toString": return "CameraTweaks.TimerFlash";
                default: return null;
            }
        });
        mod.hook(mgr.getDeclaredMethod("start", int.class)).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object r = chain.proceed();
                    if (enabled()) register.invoke(null, cb);
                    return r;
                });
    }

    private boolean enabled() {
        try {
            android.app.Application app = (android.app.Application) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            return Settings.Global.getInt(app.getContentResolver(), KEY_ENABLED, 1) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

    /** One countdown second: [secondsLeft] is what the camera shows (…, 3, 2, 1). */
    private void onTick(int secondsLeft) {
        mod.log(Log.INFO, Hook.TAG, "timer flash: " + secondsLeft + " s left, preview " + (request != null ? "known" : "UNKNOWN"));
        main.post(() -> {
            int gen = ++generation;
            long[] on; // offsets (ms) of each blink within this second
            if (secondsLeft > 3) on = new long[]{0};
            else if (secondsLeft > 1) on = new long[]{0, 500};
            else on = new long[]{0, 180, 360}; // last second: quick, and dark again well before the shot
            for (long t : on) {
                main.postDelayed(() -> { if (gen == generation) set(true); }, t);
                main.postDelayed(() -> { if (gen == generation) set(false); }, t + 110);
            }
        });
    }

    private void stop() {
        generation++;
        set(false);
    }

    private void set(boolean on) {
        CameraCaptureSession s = session;
        CaptureRequest base = request;
        if (s == null || base == null || on == lit) return;
        try {
            CaptureRequest r = base;
            if (on) {
                r = copyCtor.newInstance(base);
                Object meta = settingsField.get(r);
                // Torch only lights with AE in plain ON (not the auto/always flash modes).
                metadataSet.invoke(meta, CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                metadataSet.invoke(meta, CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
            }
            ours.set(Boolean.TRUE);
            try {
                s.setRepeatingRequest(r, callback, handler);
            } finally {
                ours.remove();
            }
            lit = on;
            if (on && !loggedOk) { loggedOk = true; mod.log(Log.INFO, Hook.TAG, "timer flash: torch request accepted"); }
        } catch (Throwable t) {
            mod.log(Log.WARN, Hook.TAG, "timer flash " + (on ? "on" : "off") + " failed: " + t);
            lit = false;
        }
    }
}
