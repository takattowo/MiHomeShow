package com.takattowo.mihomeshow;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.SuspendDialogInfo;
import android.view.View;
import android.widget.Toast;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class LauncherHook implements IXposedHookLoadPackage {

    private static final String LAUNCHER = "com.miui.home";

    // PackageManager.MATCH_DISABLED_COMPONENTS (hidden API, not in public SDK stubs).
    private static final int MATCH_DISABLED_COMPONENTS = 0x200;

    // ItemInfoWithIconAndMessage.runtimeStatusFlags bit 4 = suspended
    // (set by Utils.updateRuntimeFlagsForActivityTarget). isDisabled() tests (flags & 63).
    private static final int FLAG_SUSPENDED = 4;
    private static final int DISABLED_MASK = 63;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpp) {
        if ("android".equals(lpp.packageName)) {
            SystemHook.install(lpp);
            return;
        }
        if (!LAUNCHER.equals(lpp.packageName)) return;
        ClassLoader cl = lpp.classLoader;

        // 1) Suspended-only items report "not disabled": no grey filter in home and all-apps.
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
        //    Fix the app's state first; the original launch then runs.
        Class<?> launcher = XposedHelpers.findClass("com.miui.home.launcher.BaseLauncher", cl);
        Class<?> shortcut = XposedHelpers.findClass("com.miui.home.launcher.ShortcutInfo", cl);
        XposedHelpers.findAndHookMethod(launcher, "launch", shortcut, View.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Context ctx = (Context) param.thisObject;
                String pkg = (String) XposedHelpers.callMethod(param.args[0], "getPackageName");
                ensureUsable(ctx, pkg);
            }
        });
    }

    private static void ensureUsable(Context ctx, String pkg) {
        PackageManager pm = ctx.getPackageManager();
        String label = pkg;
        try {
            label = String.valueOf(pm.getApplicationLabel(
                    pm.getApplicationInfo(pkg, MATCH_DISABLED_COMPONENTS)));
        } catch (PackageManager.NameNotFoundException ignored) {
        }

        // SystemHook lets this app unsuspend only. Suspend is not granted.
        try {
            if (pm.isPackageSuspended(pkg)) {
                pm.setPackagesSuspended(new String[]{pkg}, false, null, null, (SuspendDialogInfo) null);
                toast(ctx, "Unsuspended " + label);
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            XposedBridge.log("MiHomeShow: unsuspend " + pkg + " failed: " + e);
        }

        // Disabled apps reach here because SystemHook adds them to the launcher list.
        // Enable uses the launcher's own CHANGE_COMPONENT_ENABLED_STATE; no hook needed.
        try {
            int state = pm.getApplicationEnabledSetting(pkg);
            if (state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER) {
                pm.setApplicationEnabledSetting(pkg,
                        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL);
                toast(ctx, "Enabled " + label);
            }
        } catch (RuntimeException e) {
            XposedBridge.log("MiHomeShow: enable " + pkg + " failed: " + e);
        }
    }

    private static void toast(Context ctx, String msg) {
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
    }
}
