package com.trydent.cameratweaks;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

/**
 * Timer burst: when a self-timer countdown ends in photo mode, the camera takes {@code camera_tweaks_timer_burst}
 * photos (default 5) instead of one, then a second after the last one the rear torch blinks twice
 * ({@code camera_tweaks_done_flash}, default 1).
 *
 * How: every FSM trigger goes through CameraKpi.sendTrigger, which is watched here. TIMER_COMPLETE in a photo mode
 * starts a burst. Each CAPTURE_COMPLETE (the shot is taken and the camera is going back to idle) fires the next shot
 * by sending the same SHUTTER_BUTTON_CLICKED the shutter button sends, with TIMER = 0 in its bundle, so the camera does
 * not count down again and the timer setting itself is never touched. If the click is not picked up (the camera is
 * not idle yet) it is repeated. Anything that interrupts the camera (pause, back, mode or camera switch, failure, a
 * user shutter press, ...) ends the burst without the finish blink.
 */
final class Burst {
    static final String KEY_COUNT = "camera_tweaks_timer_burst";
    static final String KEY_DONE_FLASH = "camera_tweaks_done_flash";
    private static final String PKG = "com.motorola.camera.";

    private static final long SETTLE_MS = 150;     // after CAPTURE_COMPLETE, before the next click
    private static final long ACCEPT_MS = 1500;    // a click should start a capture (MEMORY_AVAILABLE ...) within this
    private static final int MAX_CLICKS = 8;       // per shot
    private static final long SHOT_TIMEOUT_MS = 30000;
    private static final long DONE_DELAY_MS = 1000;

    private static final Set<String> ABORT = new HashSet<>(Arrays.asList(
            "ON_PAUSE", "CLOSE_APP", "BACK_KEY", "CAPTURE_CANCEL", "CAPTURE_FAILED", "MEMORY_NOT_AVAILABLE",
            "SWITCH_MODE", "CAMERA_SWITCH", "INTENT_EXTRA_SWITCH", "VOICE_ASSISTANT_SWITCH", "DISPLAY_CHANGED",
            "SAME_FACING_SWITCH", "ERROR", "SHUTTER_BUTTON_CLICKED", "VOICE_ASSISTANT_CAPTURE", "LONG_PRESS",
            "VIDEO_CAPTURE"));
    /** Signs that the camera started a capture after our click. */
    private static final Set<String> STARTED = new HashSet<>(Arrays.asList("MEMORY_AVAILABLE", "AE_READY", "LOCK_COMPLETE"));

    private final Hook mod;
    private final TimerFlash flash;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadLocal<Boolean> ours = new ThreadLocal<>();

    private ClassLoader cl;
    private Field fEvent, fData;
    private Object kpi;
    private Class<?> triggerCls;

    // Burst state: only touched on the main thread.
    private boolean active;
    private int shot;          // photos completed in this burst
    private int total;
    private boolean doneFlash;
    private boolean fired;     // a click was sent and the capture has not started yet
    private int clicks;
    private int token;         // invalidates delayed work of an earlier burst/shot
    private long lastDone;

    Burst(Hook mod, TimerFlash flash) { this.mod = mod; this.flash = flash; }

    void install(ClassLoader cl) throws Throwable {
        this.cl = cl;
        triggerCls = cl.loadClass(PKG + "fsm.camera.Trigger");
        fEvent = triggerCls.getDeclaredField("mEvent");
        fData = triggerCls.getDeclaredField("mData");
        Method send = cl.loadClass(PKG + "CameraKpi").getDeclaredMethod("sendTrigger", triggerCls);
        mod.hook(send).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            try {
                String ev = String.valueOf(fEvent.get(chain.getArg(0)));
                boolean mine = ours.get() != null;
                Object self = chain.getThisObject();
                main.post(() -> onEvent(ev, mine, self));
            } catch (Throwable t) {
                mod.log(Log.WARN, Hook.TAG, "burst: trigger watch failed", t);
            }
            return chain.proceed();
        });
    }

    // ---------------------------------------------------------------- event handling (main thread)

    private void onEvent(String ev, boolean mine, Object kpiObj) {
        try {
            if (!active) {
                if (ev.equals("TIMER_COMPLETE")) begin(kpiObj);
                return;
            }
            if (mine) return;
            if (ABORT.contains(ev)) { abort(ev); return; }
            if (fired && STARTED.contains(ev)) { fired = false; return; }
            if (ev.equals("CAPTURE_COMPLETE")) {
                shot++;
                long now = SystemClock.uptimeMillis();
                mod.log(Log.INFO, Hook.TAG, "burst: photo " + shot + "/" + total + " captured"
                        + (lastDone != 0 ? " (+" + (now - lastDone) + " ms)" : ""));
                lastDone = now;
                fired = false;
                int t = ++token;
                if (shot < total) {
                    main.postDelayed(() -> fire(t), SETTLE_MS);
                    watch(t);
                } else {
                    finishSoon(t);
                }
            } else if (ev.equals("MCF_PROCESSING_COMPLETE") && shot >= total) {
                finishSoon(++token); // the last photo is processed: count the second from here
            }
        } catch (Throwable t) {
            mod.log(Log.WARN, Hook.TAG, "burst: event handling failed", t);
            end();
        }
    }

    private void begin(Object kpiObj) throws Throwable {
        int n = Math.min(setting(KEY_COUNT, 5), 30);
        if (n < 2) return;
        if (!isPhotoMode()) return;
        kpi = kpiObj;
        total = n;
        shot = 0;
        clicks = 0;
        fired = false;
        lastDone = 0;
        doneFlash = setting(KEY_DONE_FLASH, 1) != 0;
        active = true;
        int t = ++token;
        mod.log(Log.INFO, Hook.TAG, "burst: timer finished, taking " + n + " photos");
        watch(t);
    }

    /** Gives up when the next capture does not complete in time. */
    private void watch(int t) {
        main.postDelayed(() -> { if (active && t == token) abort("timed out"); }, SHOT_TIMEOUT_MS);
    }

    /** Sends the shutter click for the next photo. */
    private void fire(int t) {
        if (!active || t != token) return;
        try {
            if (!fired) clicks = 0;
            if (clicks >= MAX_CLICKS) { abort("camera never became ready"); return; }
            clicks++;
            fired = true;
            Class<?> evCls = cl.loadClass(PKG + "fsm.camera.Trigger$Event");
            Object trig = triggerCls.getConstructor(evCls, Object.class, boolean.class)
                    .newInstance(staticField(evCls, "SHUTTER_BUTTON_CLICKED"), bundle(), false);
            ours.set(Boolean.TRUE);
            try {
                kpi.getClass().getMethod("sendTrigger", triggerCls).invoke(kpi, trig);
            } finally {
                ours.remove();
            }
            mod.log(Log.INFO, Hook.TAG, "burst: shutter click " + clicks + " for photo " + (shot + 1));
            // Not picked up (camera not idle yet)? Click again. A pickup clears `fired`.
            main.postDelayed(() -> {
                if (active && t == token && fired) fire(t);
            }, ACCEPT_MS);
        } catch (Throwable e) {
            mod.log(Log.WARN, Hook.TAG, "burst: click failed", e);
            abort("click failed");
        }
    }

    private Object bundle() throws Throwable {
        long now = SystemClock.uptimeMillis();
        Bundle b = new Bundle();
        b.putLong("ON_DOWN", now);
        b.putLong("ON_UP", now);
        b.putLong("ON_DOWN_DURATION", 0);
        b.putInt("ON_DOWN_COUNT", 1);
        b.putSerializable("CAPTURE_TRIGGER", (java.io.Serializable) staticField(cl.loadClass(PKG + "fsm.camera.Trigger$TriggerType"), "SHUTTER_BTN"));
        b.putBoolean("IS_SPLIT_SCREEN", false);
        b.putInt("TIMER", 0); // no countdown for this one
        return b;
    }

    private void finishSoon(int t) {
        main.postDelayed(() -> {
            if (!active || t != token) return;
            mod.log(Log.INFO, Hook.TAG, "burst: done, " + shot + " photos");
            boolean f = doneFlash;
            end();
            if (f) flash.blink(2, 150, 150);
        }, DONE_DELAY_MS);
    }

    private void abort(String why) {
        if (active) mod.log(Log.INFO, Hook.TAG, "burst: stopped after " + shot + "/" + total + " (" + why + ")");
        end();
    }

    private void end() {
        active = false;
        fired = false;
        token++;
    }

    // ---------------------------------------------------------------- helpers

    private boolean isPhotoMode() {
        try {
            Class<?> helper = cl.loadClass(PKG + "settings.SettingsHelper");
            int mode = (Integer) helper.getMethod("getCurrentMode").invoke(null);
            Field f = cl.loadClass(PKG + "fsm.camera.states.SingleShotStates").getDeclaredField("PHOTO_MODES");
            f.setAccessible(true);
            boolean photo = ((List<?>) f.get(null)).contains(mode);
            boolean booth = (Boolean) helper.getMethod("isPhotoBoothMode").invoke(null);
            if (!photo || booth) mod.log(Log.INFO, Hook.TAG, "burst: not a plain photo mode (" + mode + "), skipped");
            return photo && !booth;
        } catch (Throwable t) {
            mod.log(Log.WARN, Hook.TAG, "burst: mode check failed", t);
            return false;
        }
    }

    private static Object staticField(Class<?> c, String name) throws Throwable {
        return c.getField(name).get(null);
    }

    static int setting(String key, int def) {
        try {
            android.app.Application app = (android.app.Application) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            return Settings.Global.getInt(app.getContentResolver(), key, def);
        } catch (Throwable t) {
            return def;
        }
    }
}
