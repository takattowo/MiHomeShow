package com.takattowo.mihomeshow;

import android.content.Context;
import android.content.Intent;
import android.os.Binder;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// system_server (scope "android"). The framework leaves disabled components out of the launcher's
// ACTION_MAIN + CATEGORY_LAUNCHER query, so disabled apps never reach the launcher. This adds
// MATCH_DISABLED_COMPONENTS to that query only when the caller is the launcher. Nothing is suspended,
// enabled or disabled here.
final class SystemHook {

    private static final String TAG = "MiHomeShow";
    private static final String LAUNCHER = "com.miui.home";
    private static final long MATCH_DISABLED_COMPONENTS = 0x200L;   // PackageManager, hidden API
    private static final int FIRST_APP_UID = 10000;

    // Class and method names change between Android versions. Hook whichever exist. The log says which.
    private static final String[][] QUERY_TARGETS = {
            {"com.android.server.pm.ComputerEngine", "queryIntentActivitiesInternal"},
            {"com.android.server.pm.PackageManagerService$ComputerEngine", "queryIntentActivitiesInternal"},
            {"com.android.server.pm.PackageManagerService$PackageManagerInternalImpl", "queryIntentActivities"},
    };

    private static final ConcurrentHashMap<Integer, Boolean> uidIsLauncher = new ConcurrentHashMap<>();
    private static volatile boolean loggedQuery;

    static void install(XC_LoadPackage.LoadPackageParam lpp) {
        ClassLoader cl = lpp.classLoader;
        for (String[] target : QUERY_TARGETS) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(target[0], cl);
                if (cls == null) {
                    XposedBridge.log(TAG + ": no class " + target[0]);
                    continue;
                }
                int overloads = 0;
                for (Method m : cls.getDeclaredMethods()) {
                    if (m.getName().equals(target[1])) overloads++;
                }
                if (overloads == 0) {
                    XposedBridge.log(TAG + ": no " + target[1] + " in " + target[0]);
                    continue;
                }
                XposedBridge.hookAllMethods(cls, target[1], new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        addDisabledFlag(param);
                    }
                });
                XposedBridge.log(TAG + ": list hook on " + target[0] + "." + target[1] + " x" + overloads);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": list hook failed on " + target[0] + ": " + t);
            }
        }
    }

    private static void addDisabledFlag(XC_MethodHook.MethodHookParam param) {
        Intent intent = null;
        for (Object a : param.args) {
            if (a instanceof Intent) {
                intent = (Intent) a;
                break;
            }
        }
        if (intent == null || !Intent.ACTION_MAIN.equals(intent.getAction())
                || !intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            return;
        }

        // Flags is the first long argument. The caller uid is the framework's explicit uid argument.
        int flagsAt = -1;
        boolean fromLauncher = false;
        for (int i = 0; i < param.args.length; i++) {
            Object a = param.args[i];
            if (a instanceof Long && flagsAt < 0) {
                flagsAt = i;
            } else if (a instanceof Integer && (Integer) a >= FIRST_APP_UID && isLauncher((Integer) a)) {
                fromLauncher = true;
            }
        }
        if (flagsAt < 0 || !fromLauncher) return;

        long flags = (Long) param.args[flagsAt];
        if (!loggedQuery) {
            loggedQuery = true;
            XposedBridge.log(TAG + ": launcher list query, flags=0x" + Long.toHexString(flags));
        }
        param.args[flagsAt] = flags | MATCH_DISABLED_COMPONENTS;
    }

    // uid -> package names, cached. Identity is cleared so the lookup is not limited by the caller's visibility.
    private static boolean isLauncher(int uid) {
        Boolean known = uidIsLauncher.get(uid);
        if (known != null) return known;
        long token = Binder.clearCallingIdentity();
        try {
            Object activityThread = XposedHelpers.callStaticMethod(
                    Class.forName("android.app.ActivityThread"), "currentActivityThread");
            Context ctx = (Context) XposedHelpers.callMethod(activityThread, "getSystemContext");
            String[] names = ctx.getPackageManager().getPackagesForUid(uid);
            boolean launcher = names != null && Arrays.asList(names).contains(LAUNCHER);
            uidIsLauncher.put(uid, launcher);
            return launcher;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": uid lookup failed: " + t);
            uidIsLauncher.put(uid, false);
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }
}
