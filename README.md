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

- **Flash control for remotes.** Root (or adb shell) can read and change the camera's flash mode while
  the camera is open, which [Watch Shutter](https://github.com/htryban/watch-shutter) uses:
  `am broadcast --user 0 -a com.trydent.cameratweaks.FLASH -p com.motorola.camera5 --ei value N`
  with N = 0 off, 1 on, 2 auto, 3 torch (leave out `--ei value N` to just read it). The reply is
  `result=1` with the current value; ordinary apps can't send it (it requires a permission only the
  shell and root hold).

- **Camera pause/resume notice** for Watch Shutter's live preview: the camera tells it (by an explicit
  broadcast to `com.trydent.watchshutter`, nothing else receives it) when it pauses or resumes, so the
  preview stops before another app is shown on the screen.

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

### Name

The license covers the code, not the Moto Camera Tweaks name. If you publish a modified version, give
it a different name and module ID so it isn't mistaken for this module.
