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
    private static final long GIVE_UP_MS = 5000;        // then launch anyway, system dialog shows

    // ItemInfoWithIconAndMessage.runtimeStatusFlags. isDisabled() tests (flags & 63).
    // Bit 4 = suspended (Utils.updateRuntimeFlagsForActivityTarget, AllAppsList.updateDisabledFlags).
    private static final int DISABLED_MASK = 63;
    private static final int FLAG_SUSPENDED = 4;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpp) {
        if (!LAUNCHER.equals(lpp.packageName)) return;
        ClassLoader cl = lpp.classLoader;

        // 1) Suspended-only items are not greyed out in home and all-apps.
        Class<?> item = XposedHelpers.findClass("com.miui.home.model.api.ItemInfoWithIconAndMessage", cl);
        XposedHelpers.findAndHookMethod(item, "isDisabled", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                int flags = XposedHelpers.getIntField(param.thisObject, "runtimeStatusFlags");
                if ((flags & DISABLED_MASK) == FLAG_SUSPENDED) {
                    param.setResult(false);
                }
            }
        });

        // 2) Every app tap reaches BaseLauncher.launch(ShortcutInfo, View).
        //    Suspended app: ask Hail, then run the original launch once it is clear.
        Class<?> launcher = XposedHelpers.findClass("com.miui.home.launcher.BaseLauncher", cl);
        Class<?> shortcut = XposedHelpers.findClass("com.miui.home.launcher.ShortcutInfo", cl);
        XposedHelpers.findAndHookMethod(launcher, "launch", shortcut, View.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Context ctx = (Context) param.thisObject;
                String pkg = (String) XposedHelpers.callMethod(param.args[0], "getPackageName");
                if (pkg == null) return;
                PackageManager pm = ctx.getPackageManager();
                if (!isSuspended(pm, pkg)) return;          // normal app: original launch runs now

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

        // 3) Left (minus) page. On a non-international build, LauncherAssistantCompat.newInstance always builds the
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

        // 4) Snowflake before the name of suspended apps: home, dock, folders, drawer.
        installFrozenLabel(cl);
    }

    // Display only: the title view text gets a prefix, the app's stored title is untouched.
    // Frozen = the launcher's own suspended flag on the icon's item. When a suspend changes, the launcher sets
    // that flag, re-applies the grey filter and calls setTitle from the same icon refill, so the label follows
    // the launcher's own refresh (no cache, no broadcast). setTag re-applies it once an icon knows its item.
    private static void installFrozenLabel(ClassLoader cl) {
        XC_MethodHook onTitle = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                CharSequence t = (CharSequence) param.args[0];
                if (t == null) return;
                String plain = stripFrozen(t.toString());
                param.args[0] = isSuspendedItem(((View) param.thisObject).getTag()) ? FROZEN_PREFIX + plain : plain;
            }
        };
        XC_MethodHook onTag = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                refreshTitle((View) param.thisObject);
            }
        };
        for (String name : new String[]{"com.miui.home.ItemIcon", "com.miui.home.launcher.ShortcutIcon"}) {
            try {
                Class<?> cls = XposedHelpers.findClass(name, cl);
                XposedHelpers.findAndHookMethod(cls, "setTitle", CharSequence.class, onTitle);
                XposedBridge.log(TAG + ": label hook on " + name);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": label hook failed on " + name + ": " + t);
            }
        }
        try {
            XposedHelpers.findAndHookMethod("com.miui.home.ItemIcon", cl, "setTag", Object.class, onTag);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": label tag hook failed: " + t);
        }
    }

    private static final String FROZEN_PREFIX = "\u2744\uFE0E ";   // snowflake, text style
    private static boolean loggedFrozenLabel;

    private static String stripFrozen(String s) {
        return s.startsWith(FROZEN_PREFIX) ? s.substring(FROZEN_PREFIX.length()) : s;
    }

    // Item behind an icon view has the launcher's suspended flag. False for folders, widgets, anything else.
    private static boolean isSuspendedItem(Object tag) {
        if (tag == null) return false;
        try {
            boolean suspended = (XposedHelpers.getIntField(tag, "runtimeStatusFlags") & FLAG_SUSPENDED) != 0;
            if (suspended && !loggedFrozenLabel) {
                loggedFrozenLabel = true;
                XposedBridge.log(TAG + ": frozen label on " + XposedHelpers.callMethod(tag, "getPackageName"));
            }
            return suspended;
        } catch (Throwable t) {
            return false;
        }
    }

    // Re-run setTitle with the current text; the setTitle hook decides the prefix.
    private static void refreshTitle(View v) {
        try {
            Object titleView = XposedHelpers.callMethod(v, "getTitleView");
            if (!(titleView instanceof android.widget.TextView)) return;
            CharSequence t = ((android.widget.TextView) titleView).getText();
            if (t != null) XposedHelpers.callMethod(v, "setTitle", t);
        } catch (Throwable ignored) {
        }
    }

    // Non-blocking. Retries on the main thread until Hail clears the app, then runs the original launch once.
    private static void launchWhenReady(final XC_MethodHook.MethodHookParam param, final Context ctx,
                                        final String pkg, final long startMs) {
        final Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                PackageManager pm = ctx.getPackageManager();
                long waited = SystemClock.uptimeMillis() - startMs;
                if (isSuspended(pm, pkg) && waited < GIVE_UP_MS) {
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

    // Hail already toasts a successful unfreeze. Only a still-blocked app gets a toast here.
    private static void report(Context ctx, PackageManager pm, String pkg) {
        if (isSuspended(pm, pkg)) toast(ctx, "Still suspended: " + labelOf(pm, pkg));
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

    private static void toast(Context ctx, String msg) {
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
    }
}
