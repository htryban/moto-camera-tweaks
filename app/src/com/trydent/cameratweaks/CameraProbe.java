package com.trydent.cameratweaks;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.Size;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;

/**
 * Reaches into the camera for two things Watch Shutter needs: where the viewfinder is on the screen, and the zoom
 * presets (set through the same code the zoom pill uses).
 *
 * The preview is one full-window GLSurfaceView with the viewfinder drawn inside it, so no View has the viewfinder's
 * bounds. The camera computes them in CameraSurfaceViewComponent.applyPreviewChange from LayoutManager
 * (getPreviewFitTransform + getYOffsetIfNotWideScreen); {@link #viewfinder} repeats that arithmetic with the live
 * LayoutManager, so it follows every layout (folded, unfolded, tented "Quick review" split) and aspect ratio.
 */
final class CameraProbe {
    private static final String PKG = "com.motorola.camera.";
    private final Hook module;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile WeakReference<Object> controller = new WeakReference<>(null);
    private final java.util.List<WeakReference<Object>> zooms = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile WeakReference<Activity> activity = new WeakReference<>(null);
    private ClassLoader cl;
    private String lastRect = "";
    private boolean watching;

    CameraProbe(Hook module) { this.module = module; }

    void install(ClassLoader cl) throws Throwable {
        this.cl = cl;
        for (Constructor<?> c : cl.loadClass(PKG + "Controller").getDeclaredConstructors())
            module.hook(c).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object r = chain.proceed();
                controller = new WeakReference<>(chain.getThisObject());
                module.log(Log.INFO, Hook.TAG, "controller created");
                return r;
            });
        for (Constructor<?> c : cl.loadClass(PKG + "ui.widgets.gl.BaseZoomComponent").getDeclaredConstructors())
            module.hook(c).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object r = chain.proceed();
                zooms.add(new WeakReference<>(chain.getThisObject()));
                module.log(Log.INFO, Hook.TAG, "zoom component created: " + chain.getThisObject().getClass().getSimpleName());
                return r;
            });
    }

    // ---------------------------------------------------------------- viewfinder

    /** Called from Activity.onResume/onPause (main thread). Starts/stops watching for layout changes. */
    void onResumed(Activity a) {
        if (!a.getClass().getName().startsWith(PKG)) return;
        activity = new WeakReference<>(a);
        if (watching) return;
        watching = true;
        View decor = a.getWindow().getDecorView();
        ViewTreeObserver.OnGlobalLayoutListener l = this::schedule;
        decor.getViewTreeObserver().addOnGlobalLayoutListener(l);
        // The GL layer can change its viewfinder (aspect ratio, mode) without any View layout: also look twice a second.
        main.post(new Runnable() {
            @Override public void run() {
                if (activity.get() == null) { watching = false; return; }
                check();
                main.postDelayed(this, 500);
            }
        });
    }

    private final Runnable checkLater = this::check;
    private void schedule() { main.removeCallbacks(checkLater); main.postDelayed(checkLater, 120); }

    private void check() {
        Activity a = activity.get();
        if (a == null || !a.hasWindowFocus()) return;
        String r = viewfinder();
        if (r == null || r.equals(lastRect)) return;
        lastRect = r;
        Remote.sendToListener(a, "com.trydent.cameratweaks.VIEWFINDER_CHANGED", r);
    }

    /** "left,top,right,bottom,displayW,displayH" in pixels of the display the camera window is on, or null. Main thread. */
    String viewfinder() {
        try {
            Activity a = activity.get();
            Object ctl = controller.get();
            if (a == null || ctl == null) return null;
            Rect win = a.getWindowManager().getCurrentWindowMetrics().getBounds();
            Object lm = field(ctl.getClass(), "mLayoutManager").get(ctl);
            if (lm == null) return null;
            Class<?> sm = cl.loadClass(PKG + "settings.SettingsManager");
            Class<?> keyCls = cl.loadClass(PKG + "settings.SettingsManager$Key");
            Object setting = sm.getMethod("get", keyCls).invoke(null, sm.getField("PREVIEW_SIZE").get(null));
            Size sensor = (Size) field(setting.getClass(), "mValue").get(setting);
            Class<?> ps = cl.loadClass(PKG + "PreviewSize");
            Object viewSize = ps.getConstructor(int.class, int.class).newInstance(win.width(), win.height());
            Object sensorSize = ps.getConstructor(Size.class).newInstance(sensor);
            Object res = lm.getClass().getMethod("getPreviewFitTransform", ps, ps).invoke(lm, viewSize, sensorSize);
            Object pts = field(res.getClass(), "resultPoints").get(res);
            float hw = field(pts.getClass(), "x").getFloat(pts), hh = field(pts.getClass(), "y").getFloat(pts);
            float yOff = (Float) lm.getClass().getMethod("getYOffsetIfNotWideScreen").invoke(lm);
            Rect area = (Rect) field(lm.getClass(), "mPreviewArea").get(lm);
            float w = hw * 2, h = hh * 2;
            float left = area != null ? area.left + (area.width() - w) / 2f : (win.width() - w) / 2f;
            float top = (win.height() - h) / 2f - yOff;
            int l = Math.round(left), t = Math.round(top);
            return l + "," + t + "," + Math.round(left + w) + "," + Math.round(top + h) + "," + win.width() + "," + win.height();
        } catch (Throwable t) {
            module.log(Log.WARN, Hook.TAG, "viewfinder rect failed", t);
            return null;
        }
    }

    // ---------------------------------------------------------------- zoom

    /** Preset segments of the current camera: value, enum constant, camera type. Main thread. */
    private static final class Preset { float value; Object segment, camera; }

    private java.util.List<Preset> presets(Object z) throws Throwable {
        float[] values = (float[]) field(z.getClass(), "mZoomSegments").get(z);
        Object model = field(z.getClass(), "mZoomModel").get(z);
        Map<?, ?> active = (Map<?, ?>) model.getClass().getMethod("getActiveZoomEntityMap").invoke(model);
        java.util.List<Preset> out = new java.util.ArrayList<>();
        for (Map.Entry<?, ?> e : active.entrySet()) {
            int ord = ((Enum<?>) e.getKey()).ordinal();
            if (values == null || ord >= values.length || values[ord] <= 0f) continue;
            // Macro sits at 1.0 too, but it's a different lens, not a zoom step: leave it to the camera's own button.
            if (((Enum<?>) e.getKey()).name().equals("M")) continue;
            Preset p = new Preset();
            p.value = values[ord]; p.segment = e.getKey();
            p.camera = field(e.getValue().getClass(), "mCameraType").get(e.getValue());
            out.add(p);
        }
        out.sort((x, y) -> Float.compare(x.value, y.value));
        return out;
    }

    /**
     * Sets the zoom (when [value] > 0) and returns "current;min;max;preset,preset,..." (current is the UI ratio, e.g.
     * 2.0), or null when the camera has no zoom control right now. Calls the pill's own handleJump, on the camera's
     * FSM thread like the pill does. Runs the setting on the main thread and answers after the camera has applied it.
     */
    void zoom(float value, java.util.function.Consumer<String> reply) {
        main.post(() -> {
            try {
                Object z = activeZoom();
                if (z == null) { reply.accept(null); return; }
                if (value > 0) {
                    java.util.List<Preset> ps = presets(z);
                    Preset best = null;
                    for (Preset p : ps) if (best == null || Math.abs(p.value - value) < Math.abs(best.value - value)) best = p;
                    if (best == null) { reply.accept(null); return; }
                    final Preset target = best;
                    Object fsm = field(z.getClass(), "mFsmContext").get(z);
                    if (fsm == null) { reply.accept(null); return; }
                    Handler h = (Handler) field(fsm.getClass(), "mHandler").get(fsm);
                    h.post(() -> {
                        try {
                            for (Method m : z.getClass().getMethods()) {
                                if (m.getName().equals("handleJump") && m.getParameterCount() == 3) {
                                    m.invoke(z, target.camera, target.segment, true);
                                    break;
                                }
                            }
                            Object toggle = field(z.getClass(), "mToggleTexture").get(z);
                            if (toggle != null) for (Method m : toggle.getClass().getMethods()) {
                                if (m.getName().equals("onZoomChanged") && m.getParameterCount() == 3) {
                                    m.invoke(toggle, target.segment, target.value, true);
                                    break;
                                }
                            }
                            module.log(Log.INFO, Hook.TAG, "remote: zoom jump to " + target.value + " (" + target.segment + ")");
                        } catch (Throwable t) {
                            module.log(Log.WARN, Hook.TAG, "remote zoom jump failed", t);
                        }
                    });
                    main.postDelayed(() -> reply.accept(describe(z)), 700);
                } else {
                    reply.accept(describe(z));
                }
            } catch (Throwable t) {
                module.log(Log.WARN, Hook.TAG, "remote zoom failed", t);
                reply.accept(null);
            }
        });
    }

    /** The live zoom component that has presets for the current camera (the camera creates one per camera role). */
    private Object activeZoom() {
        // The camera builds a new component for each layout (fold, unfold, Quick review) and the old ones linger:
        // take the newest one that is wired to the camera (FSM context and pill present) and has presets.
        Object fallback = null;
        for (int i = zooms.size() - 1; i >= 0; i--) {
            Object z = zooms.get(i).get();
            if (z == null) { zooms.remove(i); continue; }
            try {
                boolean wired = field(z.getClass(), "mFsmContext").get(z) != null;
                boolean hasPill = field(z.getClass(), "mToggleTexture").get(z) != null;
                boolean hasPresets = !presets(z).isEmpty();
                if (wired && hasPill && hasPresets) return z;
                if (wired && hasPresets && fallback == null) fallback = z;
            } catch (Throwable ignored) { }
        }
        return fallback;
    }

    private String describe(Object z) {
        try {
            java.util.List<Preset> ps = presets(z);
            if (ps.isEmpty()) { module.log(Log.INFO, Hook.TAG, "zoom: no active presets"); return null; }
            float cur = field(z.getClass(), "mCurrentRatio").getInt(z) / 100f;
            StringBuilder sb = new StringBuilder();
            String prev = "";
            for (Preset p : ps) { String f = fmt(p.value); if (f.equals(prev)) continue; prev = f; if (sb.length() > 0) sb.append(','); sb.append(f); }
            return fmt(cur) + ";" + fmt(ps.get(0).value) + ";" + fmt(ps.get(ps.size() - 1).value) + ";" + sb;
        } catch (Throwable t) {
            module.log(Log.WARN, Hook.TAG, "describe zoom failed", t);
            return null;
        }
    }

    private static String fmt(float f) { return String.format(java.util.Locale.US, "%.2f", f); }

    private static Field field(Class<?> c, String name) throws NoSuchFieldException {
        for (; c != null; c = c.getSuperclass()) {
            try { Field f = c.getDeclaredField(name); f.setAccessible(true); return f; } catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }
}
