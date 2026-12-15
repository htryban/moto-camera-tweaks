# Moto Camera: control panel timer (3 s / 10 s) is ignored when animations are sped up

## Summary

In the Moto Camera app, choosing a self-timer value (3 s or 10 s) from the control panel does nothing when the
system animation scale is below 1x (Developer options › Animator duration scale = 0.5x). The panel closes as if
the choice was accepted, but the timer stays Off and the shutter fires immediately. Other control panel options
that use the same expandable row are probably affected the same way.

## Device

| | |
|---|---|
| Phone | motorola razr fold 2026 (blanc) |
| Build | W3WBS36.36-123-2-1 (Android 16, security patch 2026-12-01) |
| Fingerprint | motorola/blanc_gu/blanc:16/W3WBS36.36-123-2-1/3dff0b-f0285d:user/release-keys |
| Moto Camera | com.motorola.camera5 10.0.65.58 (versionCode 10006558) |

## Steps to reproduce

1. Settings › System › Developer options: set **Animator duration scale** (and/or Transition and Window animation
   scale) to **0.5x**.
2. Open Moto Camera in Photo mode.
3. Tap the control panel button (top right), then **Timer**, then **3** (or **10**).
4. Tap the shutter.

**Expected:** the Timer tile shows 3 s, and the shutter starts a 3-2-1 countdown.
**Actual:** the panel collapses, the Timer tile still shows Off, and the photo is taken immediately. Repeating the
selection never changes the value.

With the timer started another way (for example a voice / assistant capture with a timer duration), the countdown
works normally, so only the control panel selection is affected.

## Analysis

Tapping an option in the expanded control panel row:

1. calls `ControlPanelViewModel.setControlPanelItemExpanded(false)`, which starts collapsing the row, then
2. launches a coroutine in the row's own composition scope (`rememberCoroutineScope`) that first waits
   `integer/scale_anim_duration` (200 ms) and only then calls `ControlPanelViewModel.onClickSetting(item, index)`,
   which applies the value.

That 200 ms wait is a fixed value, but the row's exit animation runs with the system animator scale. At 0.5x the
row finishes its exit and leaves the composition before the 200 ms are up, so its coroutine scope is cancelled and
`onClickSetting` never runs. Instrumenting the app confirmed it: each tap logged `setControlPanelItemExpanded(false)`
and no `onClickSetting` call, and no change was made to the `timer` setting.

Making the coroutine's wait 0 (so `onClickSetting` runs while the row still exists) fixes it completely at 0.5x.

## Suggested fix

Any of these would do:

- Apply the selection first (call `onClickSetting` immediately) and collapse the row afterwards, or
- launch the delayed call in a scope that outlives the row (for example the view model's scope) instead of the row's
  `rememberCoroutineScope`, or
- scale the wait by `ValueAnimator.getDurationScale()` (and handle a scale of 0, "animations off", too).

The first option is the simplest and also makes the choice feel faster.
