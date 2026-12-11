# Disabled mode (removed, kept for reference)

The module now supports suspended apps only (Hail freeze mode: suspend). Support for disabled apps
(Hail freeze mode: disable) was removed. The full working code is kept in this folder, as it was when removed:

- `SystemHook.java`: system_server hook (LSPosed scope `android`, "System Framework").
- `LauncherHook.java`: launcher hook with disabled-app support.

These files are not compiled (they sit outside `app/src`).

## Why a system hook is needed

The framework leaves disabled apps out of `LauncherApps.getActivityList`, so the launcher never sees them.
No launcher-side hook can bring them back. `SystemHook` adds `MATCH_DISABLED_COMPONENTS` (0x200) to the
launcher's `ACTION_MAIN` + `CATEGORY_LAUNCHER` query (hooks `ComputerEngine.queryIntentActivitiesInternal` and
`PackageManagerInternalImpl.queryIntentActivities`, caller uid = `com.miui.home`). After the query it drops
components that are off by themselves (runtime component setting, else manifest default), so only the
app-level disable is bypassed. Without that filter: launcher aliases show as duplicates, icons hidden by
modules come back, and icon-changer apps show their original icon.

## Launcher side for disabled apps

- `isDisabled` hook un-greys any status bit except work-profile quiet mode (`flags & 63 & ~8`).
- Launch hook treats suspended or disabled the same: Hail UNFREEZE, poll, then original launch.
  An `enable()` fallback after 1 s made the launcher enable the app itself (breaks the "launcher has no
  power" rule; drop it if restoring).
- Snowflake label: the launcher has no disabled flag, so frozen state came from PackageManager, cached per
  package and cleared on package and suspend broadcasts. That went stale sometimes (missed or late broadcast
  while screen off). Fix ideas if restoring: clear and re-label when the launcher resumes; key the cache by
  user (dual apps).

## Do not hook

`LauncherUtils.isPackageDisableAsUser` (forced false). Stock sets runtime flag 2 for a disabled app, which keeps
its home-screen row (`BaseLauncher.needRemoveFromDB`). Forcing false makes the launcher delete disabled apps'
home icons from its database.

## Restoring

1. Copy `SystemHook.java` back to `app/src/main/java/com/takattowo/mihomeshow/`.
2. In `LauncherHook.handleLoadPackage`, dispatch `"android"` to `SystemHook.install(lpp)`.
3. Add `<item>android</item>` back to `xposed_scope` in `res/values/arrays.xml`.
4. Port the disabled parts from the `LauncherHook.java` copy here.
5. Tick System Framework in LSPosed and reboot.
