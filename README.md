# Pixel AOD

An LSPosed module that gives Motorola's always-on display the look of a Pixel's: a large, thin two-line
clock in Google Sans Flex, the date and weather, and a row of plain notification icons.

![Motorola's always-on display next to Pixel AOD](docs/preview.png)

## What it does

- **Pixel-style always-on display.** Large two-line clock, date and weather at the top left, notification
  icons under them, battery and charging time at the bottom. It shifts slowly to prevent burn-in.
- **Dims further in a dark room.** Auto-brightness can leave the always-on display at 15-20 nits in the
  dark, and the panel stops at about 3. Pixel AOD draws the picture in a darker gray when the display
  brightness is low, aiming for about 5 (Dim), 2 (Darker, the default) or 0.8 nits (Darkest). These are
  calculated from the Razr's display data, not measured.
- **Settings** (open from LSPosed; changes apply right away): clock size (always large, small while there
  are notifications, always small), font, thickness, color, dark-room dimming, battery line, and an off
  switch that brings back Moto's own.
- **Pixel or Moto digits.** The clock can also use Motorola's own rounded clock digits, in the style of the
  razr logo (Font > Moto). The font is read from the phone, not included here; on a phone without it the
  clock keeps Google Sans Flex.
- **The clock moves to the lock screen.** When you wake the phone, tap the screen or get a notification, the
  digits glide to Moto's lock screen clock, changing size and color on the way, and glide back afterwards.
  It works with Moto's large two-line clock and the small one at the top left; with other clock styles the
  digits just move up a little and fade.
- **The same clock in desk mode.** When the phone stands like a tent, Moto shows the time next to your calendar.
  Its striped digits there are replaced with the always-on clock's, in the same place and height.
- **Works with depth wallpapers.** If your wallpaper's subject covers part of Moto's large clock, it does so
  from the start instead of popping in once the phone is fully awake.
- **The lock screen stays Moto's** otherwise. So does the short full-screen view when a notification arrives,
  at its normal brightness.

The phone measures the room about once a minute while the always-on display is showing, so after you turn
off the lights the dimming can take that long.

![The Moto digits at Light and Regular thickness](docs/moto-font.png)

*The Moto digits at Light and Regular thickness.*

### How it works

In System UI the module adds its own view over the keyguard and fades it in with the doze state, while
Moto's clock, date and icon views are faded out and kept as the source of the content. If anything
fails, the module turns itself off and Moto's always-on display comes back.

For the glide it reads where Moto's lock screen clock draws each digit and in which color. For a depth
wallpaper it uses Moto's cut-out of the subject to erase the covered part of the clock, so the wallpaper
itself shows through at any brightness.

## Requirements

- A rooted Motorola phone with LSPosed (libxposed API 102)
- Moto's always-on display turned on
- Root (KernelSU or Magisk) for Pixel AOD if you want to change its settings
- Tested on a motorola razr fold 2026, Android 16

## Install

1. Install the APK.
2. In LSPosed, enable **Pixel AOD** with the **System UI** (`com.android.systemui`) scope.
3. Reboot (or restart System UI).
4. To change settings, grant Pixel AOD root in KernelSU (or Magisk).

The module's messages are in LSPosed's log, tag `PixelAod`.

## Building

No Gradle: `./build.sh` (JDK 17+, `aapt2`, `d8`, `zipalign`, `apksigner`; paths and the signing key are
set at the top of the script) writes `build/PixelAod.apk`.

## License

Copyright (C) 2026 Henry Tryban

Pixel AOD is free software: you can redistribute it and/or modify it under the terms of the
[GNU General Public License, version 3](LICENSE). Anyone who shares this module or a version of it
must share its full source under the same license.

The LSPosed API sources in `app/libxposed-api` are from [libxposed](https://github.com/libxposed/api),
under Apache 2.0 (see the LICENSE file there). `app/assets/clock.ttf` is a subset of Google Sans Flex,
under the SIL Open Font License (see `app/assets/OFL.txt`).

Not affiliated with Google or Motorola. Pixel is a trademark of Google LLC.

### Name and icon

The license covers the code, not the Pixel AOD name or icon. If you publish a modified version, give it a
different name, icon and app ID so it isn't mistaken for this module.
