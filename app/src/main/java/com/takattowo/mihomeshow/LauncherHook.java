package com.takattowo.mihomeshow;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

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
        if ("android".equals(lpp.packageName)) {   // system_server (scope "android")
            SystemHook.install(lpp);
            return;
        }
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

        // 4) Snowflake badge on frozen (suspended or disabled) icons: home, dock, folders, drawer.
        installFrozenBadge(cl, item);
    }

    // ItemIcon is the base view of every app icon. Its dispatchDraw draws the icon, then the message badge.
    // Our badge goes on top, bottom-right of the icon image. Draw-only: taps and state are untouched.
    private static void installFrozenBadge(ClassLoader cl, final Class<?> itemInfo) {
        try {
            Class<?> itemIcon = XposedHelpers.findClass("com.miui.home.ItemIcon", cl);
            XposedHelpers.findAndHookMethod(itemIcon, "dispatchDraw", Canvas.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    View v = (View) param.thisObject;
                    Object tag = v.getTag();
                    if (tag == null || !itemInfo.isInstance(tag)) return;
                    String pkg = (String) XposedHelpers.callMethod(tag, "getPackageName");
                    if (pkg == null) return;
                    registerFrozenReceiver(v.getContext().getApplicationContext());
                    drawnIcons.add(v);
                    int flags = XposedHelpers.getIntField(tag, "runtimeStatusFlags");
                    if ((flags & FLAG_SUSPENDED) == 0 && !disabledCached(v.getContext(), pkg)) return;
                    Rect r = BADGE_RECT;
                    XposedHelpers.callMethod(v, "getIconBounds", r);
                    if (r.width() <= 0) return;
                    drawSnowflakeBadge((Canvas) param.args[0], r);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": badge hook failed: " + t);
        }
    }

    private static final int FLAG_SUSPENDED = 4;   // runtimeStatusFlags bit, set by updateRuntimeFlagsForActivityTarget
    private static final int BADGE_BLUE = 0xFF378ADD;
    private static final Map<String, Boolean> disabledCache = new ConcurrentHashMap<>();
    private static final Set<View> drawnIcons = Collections.newSetFromMap(new WeakHashMap<View, Boolean>());
    private static boolean receiverRegistered;
    private static final Rect BADGE_RECT = new Rect();                          // main thread only
    private static final Paint BADGE_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);  // main thread only

    // The launcher has no disabled flag, so ask PackageManager once per package; cleared on package changes.
    private static boolean disabledCached(Context ctx, String pkg) {
        Boolean d = disabledCache.get(pkg);
        if (d == null) {
            d = isDisabled(ctx.getPackageManager(), pkg);
            disabledCache.put(pkg, d);
        }
        return d;
    }

    // Main thread (draw). On a freeze or unfreeze: forget cached state, redraw icons we have drawn.
    private static void registerFrozenReceiver(Context app) {
        if (receiverRegistered) return;
        receiverRegistered = true;
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                disabledCache.clear();
                for (View v : new ArrayList<>(drawnIcons)) {
                    if (v != null) v.invalidate();
                }
            }
        };
        IntentFilter pkgFilter = new IntentFilter();
        pkgFilter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pkgFilter.addDataScheme("package");
        IntentFilter suspendFilter = new IntentFilter();
        suspendFilter.addAction(Intent.ACTION_PACKAGES_SUSPENDED);
        suspendFilter.addAction(Intent.ACTION_PACKAGES_UNSUSPENDED);
        try {
            app.registerReceiver(r, pkgFilter, Context.RECEIVER_EXPORTED);
            app.registerReceiver(r, suspendFilter, Context.RECEIVER_EXPORTED);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": badge receiver failed: " + t);
        }
    }

    // Blue circle with a white ring and a white six-spoke snowflake, centred near the icon's bottom-right corner.
    private static void drawSnowflakeBadge(Canvas c, Rect icon) {
        float rad = icon.width() * 0.18f;
        float cx = icon.right - rad * 0.55f;
        float cy = icon.bottom - rad * 0.55f;

        Paint p = BADGE_PAINT;
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.WHITE);
        c.drawCircle(cx, cy, rad, p);
        p.setColor(BADGE_BLUE);
        c.drawCircle(cx, cy, rad * 0.86f, p);

        p.setColor(Color.WHITE);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(rad * 0.13f);
        float arm = rad * 0.58f;
        float branch = arm * 0.32f;
        for (int k = 0; k < 6; k++) {
            double a = Math.PI / 3 * k;
            c.drawLine(cx, cy, cx + (float) (Math.cos(a) * arm), cy + (float) (Math.sin(a) * arm), p);
            float bx = cx + (float) (Math.cos(a) * arm * 0.6f);
            float by = cy + (float) (Math.sin(a) * arm * 0.6f);
            for (int s = -1; s <= 1; s += 2) {
                double b = a + s * Math.PI / 4;
                c.drawLine(bx, by, bx + (float) (Math.cos(b) * branch), by + (float) (Math.sin(b) * branch), p);
            }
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
