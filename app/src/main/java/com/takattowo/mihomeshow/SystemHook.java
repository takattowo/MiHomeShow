package com.takattowo.mihomeshow;

import android.content.Context;
import android.content.Intent;
import android.content.pm.SuspendDialogInfo;
import android.os.Binder;
import android.os.PersistableBundle;

import java.util.Arrays;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// system_server (scope "android"). Both hooks act only when the caller is the launcher.
final class SystemHook {

    private static final String TAG = "MiHomeShow";
    private static final String LAUNCHER = "com.miui.home";
    private static final long LAUNCHER_LIST_FLAGS = 786432L;     // flags LauncherAppsImpl passes
    private static final long MATCH_DISABLED_COMPONENTS = 0x200L;

    private static final ThreadLocal<Long> savedIdentity = new ThreadLocal<>();

    static void install(XC_LoadPackage.LoadPackageParam lpp) {
        ClassLoader cl = lpp.classLoader;

        // 1) Launcher app list includes disabled components. Read-only.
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
                            }
                        }
                    });
            XposedBridge.log(TAG + ": list hook installed");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": list hook failed: " + t);
        }

        // 2) Launcher may unsuspend, never suspend. Unsuspend runs with system identity
        //    so the SUSPEND_APPS check in enforceCanSetPackagesSuspendedAsUser passes.
        try {
            XposedHelpers.findAndHookMethod("com.android.server.pm.PackageManagerService$IPackageManagerImpl", cl,
                    "setPackagesSuspendedAsUser",
                    String[].class, boolean.class, PersistableBundle.class, PersistableBundle.class,
                    SuspendDialogInfo.class, int.class, String.class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            boolean suspended = (Boolean) param.args[1];
                            if (!suspended && isLauncher(Binder.getCallingUid())) {
                                savedIdentity.set(Binder.clearCallingIdentity());
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Long token = savedIdentity.get();
                            if (token != null) {
                                savedIdentity.remove();
                                Binder.restoreCallingIdentity(token);
                            }
                        }
                    });
            XposedBridge.log(TAG + ": unsuspend hook installed");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": unsuspend hook failed: " + t);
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
