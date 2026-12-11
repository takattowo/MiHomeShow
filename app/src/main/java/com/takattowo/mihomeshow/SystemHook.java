package com.takattowo.mihomeshow;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// system_server (scope "android"). The framework leaves disabled components out of the launcher's
// ACTION_MAIN + CATEGORY_LAUNCHER query, so disabled apps never reach the launcher. Before the query:
// add MATCH_DISABLED_COMPONENTS, only when the caller is the launcher. After it: drop components that
// are off by themselves (runtime component setting, else manifest default), so only the app-level
// disable is bypassed. Nothing is suspended, enabled or disabled here.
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
    private static volatile boolean loggedDrop;
    private static volatile boolean loggedStateError;
    private static final int PER_USER_RANGE = 100000;   // UserHandle.PER_USER_RANGE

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

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        dropManifestDisabled(param);
                    }
                });
                XposedBridge.log(TAG + ": list hook on " + target[0] + "." + target[1] + " x" + overloads);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": list hook failed on " + target[0] + ": " + t);
            }
        }
    }

    // Index of the flags argument if this is the launcher's ACTION_MAIN + CATEGORY_LAUNCHER query, else -1.
    private static int launcherFlagsIndex(Object[] args) {
        Intent intent = null;
        for (Object a : args) {
            if (a instanceof Intent) {
                intent = (Intent) a;
                break;
            }
        }
        if (intent == null || !Intent.ACTION_MAIN.equals(intent.getAction())
                || !intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            return -1;
        }

        // Flags is the first long argument. The caller uid is the framework's explicit uid argument.
        int flagsAt = -1;
        boolean fromLauncher = false;
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a instanceof Long && flagsAt < 0) {
                flagsAt = i;
            } else if (a instanceof Integer && (Integer) a >= FIRST_APP_UID && isLauncher((Integer) a)) {
                fromLauncher = true;
            }
        }
        return fromLauncher ? flagsAt : -1;
    }

    private static void addDisabledFlag(XC_MethodHook.MethodHookParam param) {
        int flagsAt = launcherFlagsIndex(param.args);
        if (flagsAt < 0) return;

        long flags = (Long) param.args[flagsAt];
        if (!loggedQuery) {
            loggedQuery = true;
            XposedBridge.log(TAG + ": launcher list query, flags=0x" + Long.toHexString(flags));
        }
        param.args[flagsAt] = flags | MATCH_DISABLED_COMPONENTS;
    }

    // The flags were raised before the query, so disabled-by-user apps are listed. The framework also lists
    // components that are off by manifest default, in every app. Drop those from enabled apps, so every other
    // app keeps the list it had before. Components of disabled-by-user apps are kept.
    private static void dropManifestDisabled(XC_MethodHook.MethodHookParam param) {
        if (launcherFlagsIndex(param.args) < 0 || !(param.getResult() instanceof List)) return;

        List<?> all = (List<?>) param.getResult();
        List<Object> kept = new ArrayList<>(all.size());
        for (Object o : all) {
            if (!(o instanceof ResolveInfo) || keep((ResolveInfo) o)) kept.add(o);
        }
        if (kept.size() == all.size()) return;

        if (!loggedDrop) {
            loggedDrop = true;
            XposedBridge.log(TAG + ": launcher list dropped " + (all.size() - kept.size()) + " of " + all.size());
        }
        param.setResult(kept);
    }

    // Keep a component only if it is on by itself, app-level state ignored: a runtime setting
    // (setComponentEnabledSetting: icon changers, "hide icon" in modules) wins, else the manifest default.
    // A disabled app then shows the same icons it shows when enabled.
    private static boolean keep(ResolveInfo ri) {
        ActivityInfo ai = ri.activityInfo;
        if (ai == null || ai.applicationInfo == null) return true;
        try {
            Object ipm = XposedHelpers.callStaticMethod(Class.forName("android.app.ActivityThread"), "getPackageManager");
            int userId = ai.applicationInfo.uid / PER_USER_RANGE;
            long token = Binder.clearCallingIdentity();
            int state;
            try {
                state = (Integer) XposedHelpers.callMethod(ipm, "getComponentEnabledSetting",
                        new ComponentName(ai.packageName, ai.name), userId);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return true;
            if (state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) return false;
            return ai.enabled;
        } catch (Throwable t) {
            if (!loggedStateError) {
                loggedStateError = true;
                XposedBridge.log(TAG + ": component state lookup failed: " + t);
            }
            return ai.enabled || !ai.applicationInfo.enabled;   // previous rule
        }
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
