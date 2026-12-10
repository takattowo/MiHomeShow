package com.takattowo.mihomeshow;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.os.Binder;

import java.util.Arrays;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// system_server. Read-only: only widens the launcher's app list.
// No suspend or unsuspend here. Hail does the unfreeze, see LauncherHook.
final class SystemHook {

    private static final String TAG = "MiHomeShow";
    private static final String LAUNCHER = "com.miui.home";
    private static final long LAUNCHER_LIST_FLAGS = 786432L;     // flags LauncherAppsImpl passes
    private static final long MATCH_DISABLED_COMPONENTS = 0x200L;

    private static final ThreadLocal<Boolean> widened = new ThreadLocal<>();
    private static boolean installed;

    static void install(XC_LoadPackage.LoadPackageParam lpp) {
        if (installed) return;                  // "android" and "system" may both be in scope
        ClassLoader cl = lpp.classLoader;
        try {
            XposedHelpers.findAndHookMethod("com.android.server.pm.PackageManagerInternalBase", cl,
                    "queryIntentActivities",
                    Intent.class, String.class, long.class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            long flags = (Long) param.args[2];
                            if (flags == LAUNCHER_LIST_FLAGS && isLauncher((Integer) param.args[3])) {
                                param.args[2] = flags | MATCH_DISABLED_COMPONENTS;
                                widened.set(Boolean.TRUE);
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (widened.get() == null) return;
                            widened.remove();
                            logDisabled(param.getResult());
                        }
                    });
            installed = true;
            XposedBridge.log(TAG + ": list hook installed via " + lpp.packageName);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": list hook failed: " + t);
        }
    }

    // Logs which launcher-list entries are disabled, so a missing app can be traced in LSPosed logs.
    private static void logDisabled(Object result) {
        try {
            if (!(result instanceof List)) return;
            int total = 0;
            StringBuilder disabled = new StringBuilder();
            for (Object o : (List<?>) result) {
                if (!(o instanceof ResolveInfo) || ((ResolveInfo) o).activityInfo == null) continue;
                total++;
                ApplicationInfo app = ((ResolveInfo) o).activityInfo.applicationInfo;
                if (app != null && !app.enabled) disabled.append(app.packageName).append(' ');
            }
            XposedBridge.log(TAG + ": launcher list total=" + total
                    + " disabled=[" + disabled.toString().trim() + "]");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": list log failed: " + t);
        }
    }

    // uid -> package names via PackageManager. The OS reports the caller's uid,
    // so an app cannot claim to be the launcher. Identity is cleared so the
    // lookup is not hidden by the caller's package visibility.
    private static boolean isLauncher(int uid) {
        long token = Binder.clearCallingIdentity();
        try {
            Object activityThread = XposedHelpers.callStaticMethod(
                    Class.forName("android.app.ActivityThread"), "currentActivityThread");
            Context ctx = (Context) XposedHelpers.callMethod(activityThread, "getSystemContext");
            String[] names = ctx.getPackageManager().getPackagesForUid(uid);
            return names != null && Arrays.asList(names).contains(LAUNCHER);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": uid lookup failed: " + t);
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }
}
