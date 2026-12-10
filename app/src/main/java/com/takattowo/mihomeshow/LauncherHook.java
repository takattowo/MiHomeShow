package com.takattowo.mihomeshow;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.Toast;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class LauncherHook implements IXposedHookLoadPackage {

    private static final String TAG = "MiHomeShow";
    private static final String LAUNCHER = "com.miui.home";

    // Hail (com.aistra.hail) does the unfreeze with its own privileges. Its ApiActivity is exported
    // and reads the package from the "package" extra. Same call Hail's own launcher hook makes.
    private static final String HAIL = "com.aistra.hail";
    private static final String HAIL_UNFREEZE = "com.aistra.hail.action.UNFREEZE";
    private static final String EXTRA_PACKAGE = "package";

    // Google app. Its feed is the Google left (minus) page.
    private static final String GSA = "com.google.android.googlequicksearchbox";

    // PackageManager.MATCH_DISABLED_COMPONENTS (hidden API, not in public SDK stubs).
    private static final int MATCH_DISABLED_COMPONENTS = 0x200;

    // The launch waits without blocking the UI thread. Polls every POLL_MS until the app is clear.
    private static final long POLL_MS = 100;
    private static final long ENABLE_AFTER_MS = 1000;   // only if Hail left it disabled
    private static final long GIVE_UP_MS = 5000;        // then launch anyway, system dialog shows

    // ItemInfoWithIconAndMessage.runtimeStatusFlags. isDisabled() tests (flags & 63).
    // Bit 8 = work profile quiet mode, stays grey. Other set bits (suspended, disabled) are not grey.
    private static final int DISABLED_MASK = 63;
    private static final int QUIET_MODE = 8;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpp) {
        if (!LAUNCHER.equals(lpp.packageName)) return;
        ClassLoader cl = lpp.classLoader;

        // 1) Suspended or disabled items are not greyed out in home and all-apps.
        Class<?> item = XposedHelpers.findClass("com.miui.home.model.api.ItemInfoWithIconAndMessage", cl);
        XposedHelpers.findAndHookMethod(item, "isDisabled", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                int flags = XposedHelpers.getIntField(param.thisObject, "runtimeStatusFlags");
                if ((flags & DISABLED_MASK & ~QUIET_MODE) != 0) {
                    param.setResult(false);
                }
            }
        });

        // 2) Every app tap reaches BaseLauncher.launch(ShortcutInfo, View).
        //    Suspended or disabled app: ask Hail, then run the original launch once it is clear.
        Class<?> launcher = XposedHelpers.findClass("com.miui.home.launcher.BaseLauncher", cl);
        Class<?> shortcut = XposedHelpers.findClass("com.miui.home.launcher.ShortcutInfo", cl);
        XposedHelpers.findAndHookMethod(launcher, "launch", shortcut, View.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Context ctx = (Context) param.thisObject;
                String pkg = (String) XposedHelpers.callMethod(param.args[0], "getPackageName");
                if (pkg == null) return;
                PackageManager pm = ctx.getPackageManager();
                boolean suspended = isSuspended(pm, pkg);
                boolean disabled = isDisabled(pm, pkg);
                if (!suspended && !disabled) return;        // normal app: original launch runs now

                try {
                    ctx.startActivity(new Intent(HAIL_UNFREEZE).setPackage(HAIL).putExtra(EXTRA_PACKAGE, pkg));
                } catch (RuntimeException e) {
                    XposedBridge.log(TAG + ": Hail not reachable, launching as is: " + e);
                    return;                                 // no Hail: original launch runs now
                }
                param.setResult(null);                      // skip the original for now
                launchWhenReady(param, ctx, pkg, SystemClock.uptimeMillis());
            }
        });

        // 3) Launcher treats a disabled app as removed: it drops the home-screen icon at load
        //    (LoaderTask.loadShortcut) and flags the drawer entry (AllAppsList.onAppRemoved).
        //    Report "not disabled" so both keep it. Read-only: the launcher still never suspends or disables.
        Class<?> utils = XposedHelpers.findClass("com.miui.launcher.utils.LauncherUtils", cl);
        XposedHelpers.findAndHookMethod(utils, "isPackageDisableAsUser", Context.class, String.class, int.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        param.setResult(false);
                    }
                });

        // 4) Left (minus) page. On a non-international build, LauncherAssistantCompat.newInstance always builds the
        //    MIUI page and never reads isUseGoogleMinusScreen(). Build the Google page while the Google app is
        //    installed. isUseMiuiMinusScreen() reads isUseGoogleMinusScreen(), so report that true too.
        if (!isInternationalBuild(cl)) {
            Class<?> deviceConfig = XposedHelpers.findClass("com.miui.home.launcher.DeviceConfig", cl);
            XposedHelpers.findAndHookMethod(deviceConfig, "isUseGoogleMinusScreen", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Boolean original = (Boolean) param.getResult();
                    if (!original && isGoogleInstalled(deviceConfig)) param.setResult(true);
                }
            });
            Class<?> assistant = XposedHelpers.findClass("com.miui.home.launcher.LauncherAssistantCompat", cl);
            Class<?> googleAssistant = XposedHelpers.findClass("com.miui.home.launcher.LauncherAssistantCompatGoogle", cl);
            XposedHelpers.findAndHookMethod(assistant, "newInstance", launcher, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isGoogleInstalled(deviceConfig)) return;
                    XposedBridge.log(TAG + ": minus page -> Google");
                    param.setResult(XposedHelpers.newInstance(googleAssistant, param.args[0], GSA));
                }
            });

            // Swipe to the left page also checks com.miui.personalassistant (debloated here). Two gates: SuperDraglayer
            // builds the swipe controller only if isAssistantSupportOverlay(), and canInterceptTouch swipes only if
            // Utilities.isPersonalAssistantOn(). Report both on while the Google app is installed.
            Class<?> appConfig = XposedHelpers.findClass("com.miui.home.launcher.ApplicationConfig", cl);
            XposedHelpers.findAndHookMethod(appConfig, "isAssistantSupportOverlay", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Boolean original = (Boolean) param.getResult();
                    if (!original && isGoogleInstalled(deviceConfig)) param.setResult(true);
                }
            });
            Class<?> utilities = XposedHelpers.findClass("com.miui.home.launcher.common.Utilities", cl);
            XposedHelpers.findAndHookMethod(utilities, "isPersonalAssistantOn", Context.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Boolean original = (Boolean) param.getResult();
                    if (!original && isGoogleInstalled(deviceConfig)) param.setResult(true);
                }
            });
        }
    }

    // Non-blocking. Retries on the main thread until Hail clears the app, then runs the original launch once.
    private static void launchWhenReady(final XC_MethodHook.MethodHookParam param, final Context ctx,
                                        final String pkg, final long startMs) {
        final Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            private boolean enableTried;

            @Override
            public void run() {
                PackageManager pm = ctx.getPackageManager();
                long waited = SystemClock.uptimeMillis() - startMs;
                if (!enableTried && waited >= ENABLE_AFTER_MS && isDisabled(pm, pkg)) {
                    enableTried = true;
                    enable(pm, pkg);
                }
                boolean blocked = isSuspended(pm, pkg) || isDisabled(pm, pkg);
                if (blocked && waited < GIVE_UP_MS) {
                    handler.postDelayed(this, POLL_MS);
                    return;
                }
                report(ctx, pm, pkg);
                try {
                    XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + ": launch " + pkg + " failed: " + t);
                }
            }
        }, POLL_MS);
    }

    // Launcher holds CHANGE_COMPONENT_ENABLED_STATE. Used only as fallback if Hail left the app disabled.
    private static void enable(PackageManager pm, String pkg) {
        try {
            pm.setApplicationEnabledSetting(pkg,
                    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP);
        } catch (RuntimeException e) {
            XposedBridge.log(TAG + ": enable " + pkg + " failed: " + e);
        }
    }

    // Hail already toasts a successful unfreeze. Only a still-blocked app gets a toast here.
    private static void report(Context ctx, PackageManager pm, String pkg) {
        if (isSuspended(pm, pkg)) toast(ctx, "Still suspended: " + labelOf(pm, pkg));
        if (isDisabled(pm, pkg)) toast(ctx, "Still disabled: " + labelOf(pm, pkg));
    }

    // Launcher's own check (DeviceConfig.isGoogleAppInstalled).
    private static boolean isGoogleInstalled(Class<?> deviceConfig) {
        return (Boolean) XposedHelpers.callStaticMethod(deviceConfig, "isGoogleAppInstalled");
    }

    // miui.os.Build.IS_INTERNATIONAL_BUILD. False on Chinese ROM.
    private static boolean isInternationalBuild(ClassLoader cl) {
        try {
            return XposedHelpers.getStaticBooleanField(XposedHelpers.findClass("miui.os.Build", cl),
                    "IS_INTERNATIONAL_BUILD");
        } catch (Throwable t) {
            return true;   // unknown: leave the ROM's own choice alone
        }
    }

    private static String labelOf(PackageManager pm, String pkg) {
        try {
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, MATCH_DISABLED_COMPONENTS)));
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return pkg;
        }
    }

    private static boolean isSuspended(PackageManager pm, String pkg) {
        try {
            return pm.isPackageSuspended(pkg);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isDisabled(PackageManager pm, String pkg) {
        try {
            int state = pm.getApplicationEnabledSetting(pkg);
            return state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void toast(Context ctx, String msg) {
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
    }
}
