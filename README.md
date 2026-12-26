<img src="docs/icon.png" width="128" alt="Moto Camera Tweaks icon">

# Moto Camera Tweaks

An LSPosed module for the stock Motorola camera app (`com.motorola.camera5`).

## What it does

- **Fixes the self-timer (and other control panel choices) with fast animations.** With the system
  animation scale below 1x (Developer options › Animator duration scale 0.5x), picking 3 s or 10 s in
  the camera's control panel does nothing: the panel closes, the timer stays off and the shutter fires
  immediately. The camera waits a fixed 200 ms for the row's closing animation before applying the
  choice, but at 0.5x the row is gone before then, and the pending change is dropped. The module
  applies the choice immediately instead. Details in [MOTOROLA-BUG-REPORT.md](MOTOROLA-BUG-REPORT.md),
  written to send to Motorola.
- **Blinks the flash during the self-timer countdown,** like the iPhone: once a second, faster in the
  last three seconds, and dark again before the photo is taken so the exposure isn't affected. The
  camera app holds the camera, so the module lights the torch through the camera's own preview
  request. Turn it off with `adb shell settings put global camera_tweaks_timer_flash 0` (`1` turns it
  back on). It uses the rear flash; the front camera has none.

- **Timer burst.** When a self-timer countdown ends in a photo mode (from the timer button, or from
  Watch Shutter / the assistant with a timer), the camera takes 5 photos instead of one, then a second
  after the last one the rear flash blinks twice to say it's finished. The extra shots are the
  shutter's own click with the countdown switched off for that click, so the timer setting is never
  touched and each shot is a normal photo. Anything that interrupts the camera (back, pause, mode or
  camera switch, a failed capture, a manual shutter press) ends the burst without the finish blink.
  Video, plain shutter presses and Photo Booth are unaffected. Settings (`adb shell settings put global
  ...`): `camera_tweaks_timer_burst` = number of photos (default 5; `1` or `0` = off, one photo as
  before) and `camera_tweaks_done_flash` (default `1`; `0` = no finish blink, and the front camera has
  no flash to blink).

- **Flash control for remotes.** Root (or adb shell) can read and change the camera's flash mode while
  the camera is open, which [Watch Shutter](https://github.com/htryban/watch-shutter) uses:
  `am broadcast --user 0 -a com.trydent.cameratweaks.FLASH -p com.motorola.camera5 --ei value N`
  with N = 0 off, 1 on, 2 auto, 3 torch (leave out `--ei value N` to just read it). The reply is
  `result=1` with the current value; ordinary apps can't send it (it requires a permission only the
  shell and root hold).

- **Camera pause/resume notice** for Watch Shutter's live preview: the camera tells it (by an explicit
  broadcast to `com.trydent.watchshutter`, nothing else receives it) when it pauses or resumes, so the
  preview stops before another app is shown on the screen.

- **Viewfinder rectangle** for remotes. The camera draws the viewfinder inside one full-window GL surface, so no
  view has its bounds (and in the half-opened "Quick review" layout it is only the right half, in the
  landscape layout it is narrower than the screen). The module repeats the camera's own arithmetic
  (`LayoutManager.getPreviewFitTransform` + `getYOffsetIfNotWideScreen`, as in `CameraSurfaceViewComponent`) with the live
  layout manager. `am broadcast --user 0 -a com.trydent.cameratweaks.VIEWFINDER -p com.motorola.camera5` replies
  `result=1, data="left,top,right,bottom,displayW,displayH"` in pixels of the display the camera is on (for example
  `1116,304,2232,1793,2232,2484` in Quick review). It is also pushed (explicit broadcast
  `com.trydent.cameratweaks.VIEWFINDER_CHANGED`, extra `rect`, same format, only to `com.trydent.watchshutter`) when it changes: the
  window layout listener plus a 500 ms check while the camera is resumed, debounced.

- **Zoom control for remotes.** `am broadcast --user 0 -a com.trydent.cameratweaks.ZOOM -p com.motorola.camera5 [--ef value 2.0]`
  replies `result=1, data="current;min;max;preset,preset,..."` (e.g. `1.00;0.50;6.00;0.50,1.00,2.00,3.00,6.00`). With `value`, it
  presses the nearest preset of the zoom pill: the pill's `handleJump` runs on the camera's FSM thread exactly as for a tap, so
  the lens switch, the pill highlight and the preview all follow; the reply comes about 0.7 s later with the camera's actual
  zoom. Only the pill's presets are reachable (not arbitrary values).

## Requirements

- A rooted Motorola phone with LSPosed (libxposed API 102)
- Moto Camera 10.0.65.58; other versions may differ (the module logs and skips hooks it can't find)
- Tested on a motorola razr fold 2026, Android 16

## Install

1. Install the APK.
2. In LSPosed, enable **Moto Camera Tweaks** with the **Moto Camera** (`com.motorola.camera5`) scope.
3. Force-stop the camera (or reboot) so it loads the module.

The module's messages are in LSPosed's log, tag `CameraTweaks`.

## Building

No Gradle: `./build.sh` (JDK 17+, `aapt2`, `d8`, `zipalign`, `apksigner`; paths and the signing key are
set at the top of the script) writes `build/CameraTweaks.apk`.

## License

Copyright (C) 2026 Henry Tryban

Moto Camera Tweaks is free software: you can redistribute it and/or modify it under the terms of the
[GNU General Public License, version 3](LICENSE). Anyone who shares this module or a version of it
must share its full source under the same license.

The LSPosed API sources in `app/libxposed-api` are from [libxposed](https://github.com/libxposed/api),
under Apache 2.0 (see the LICENSE file there).

### Name and icon

The license covers the code, not the Moto Camera Tweaks name or its icon. If you publish a modified
version, give it a different name, icon and module ID so it isn't mistaken for this module.
