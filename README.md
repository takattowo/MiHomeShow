# MiHomeShow

Xiaomi launcher module (com.miui.home, HyperOS 3).

Disabled and suspended apps show up in the launcher as normal icons. Tap one and it gets enabled or unsuspended first, a toast shows up, then the app opens.

Source only. Not built or tested on a phone yet.

## Build

- JDK 17 and Android SDK 35, or open the folder in Android Studio
- `gradle assembleDebug`
- APK ends up in `app/build/outputs/apk/debug/`
- GitHub Actions builds debug and release APKs on pushes to `main`. Configure
  `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`,
  and `ANDROID_KEY_PASSWORD` as repository secrets, using the existing release
  signing key. The workflow intentionally fails if these secrets are missing;
  it does not generate or replace a signing key.

## Install

1. Install the APK.
2. In LSPosed, turn it on. Scope: `com.miui.home` and `System Framework` (android).
3. Reboot.
4. Something off? `adb logcat | grep MiHomeShow`

## What it does

- Launcher side: no grey on suspended apps. On tap it fixes the app state, then the normal launch runs.
- System side: lets the launcher see disabled apps and unsuspend. Only for `com.miui.home`, checked by package name.
- The launcher still can't suspend. Enabling uses a permission it already had.
- Hail and other apps keep working as before.

## Heads up

- The stock launcher can already disable apps. This module doesn't change that.
- Not checked yet: whether apps you hid from the launcher come back in the list.
- If the phone boot-loops, turn the module off in LSPosed or boot into safe mode. Try it on a spare phone first.
- Written for launcher build 6.01.06.2494. HyperOS updates can rename classes.
