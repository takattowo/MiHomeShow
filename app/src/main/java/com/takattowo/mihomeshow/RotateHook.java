package com.takattowo.mihomeshow;

import android.app.AndroidAppHelper;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class RotateHook implements IXposedHookLoadPackage {

    private static final String TAG = "MiHomeShow";
    // Hidden window type; SystemUI is allowed to use it and apps cannot suppress it like an overlay.
    private static final int TYPE_NAVIGATION_BAR_PANEL = 2024;
    private static final long TIMEOUT_MS = 6000;
    // Corner nearest the user's bottom right, indexed by (proposed - current) rotation.
    private static final int[] CORNERS = {
            Gravity.BOTTOM | Gravity.RIGHT,
            Gravity.BOTTOM | Gravity.LEFT,
            Gravity.TOP | Gravity.LEFT,
            Gravity.TOP | Gravity.RIGHT,
    };

    // Not created at construction: modules load before the process has a main looper.
    private Handler main;
    private final Runnable hide = this::hide;
    private View button;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpp) {
        if (!"com.android.systemui".equals(lpp.packageName)) return;
        try {
            Class<?> queue = XposedHelpers.findClass(
                    "com.android.systemui.statusbar.CommandQueue", lpp.classLoader);
            int hooked = XposedBridge.hookAllMethods(queue, "onProposedRotationChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    int n = param.args.length;
                    int rotation = (Integer) param.args[n - 2];
                    boolean valid = (Boolean) param.args[n - 1];
                    if (main == null) main = new Handler(Looper.getMainLooper());
                    main.post(() -> onProposal(rotation, valid));
                }
            }).size();
            XposedBridge.log(TAG + ": rotation hooks installed: " + hooked);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": rotation hook failed: " + t);
        }
    }

    private void onProposal(int proposed, boolean valid) {
        try {
            hide();
            Context ctx = AndroidAppHelper.currentApplication();
            ContentResolver cr = ctx.getContentResolver();
            // With the gesture line shown, the system draws its own button.
            boolean lineHidden = Settings.Global.getInt(cr, "force_fsg_nav_bar", 0) != 0
                    && Settings.Global.getInt(cr, "hide_gesture_line", 0) != 0;
            boolean locked = Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0) == 0;
            boolean wanted = Settings.Secure.getInt(cr, "show_rotation_suggestions", 1) == 1;
            int current = ctx.getSystemService(DisplayManager.class)
                    .getDisplay(Display.DEFAULT_DISPLAY).getRotation();
            XposedBridge.log(TAG + ": proposal " + proposed + " current " + current + " valid " + valid
                    + " lineHidden " + lineHidden + " locked " + locked);
            if (valid && lineHidden && locked && wanted && proposed != current) {
                show(ctx, proposed, current);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": rotation button failed: " + t);
        }
    }

    private void show(Context ctx, int proposed, int current) {
        float dp = ctx.getResources().getDisplayMetrics().density;

        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xCC303030);

        // SystemUI's own animated icon, picked the way its RotationButtonController does.
        String name = "ic_sysbar_rotate_button_"
                + (proposed == (current + 1) % 4 ? "cw" : "ccw")
                + "_start_" + (current % 2 == 0 ? "0" : "90");
        Drawable icon = ctx.getDrawable(
                ctx.getResources().getIdentifier(name, "drawable", ctx.getPackageName()));

        ImageView view = new ImageView(ctx);
        view.setImageDrawable(icon);
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setBackground(circle);
        view.setContentDescription("Rotate screen");
        view.setOnClickListener(v -> {
            Settings.System.putInt(ctx.getContentResolver(), Settings.System.USER_ROTATION, proposed);
            hide();
        });

        int size = (int) (48 * dp);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(size, size,
                TYPE_NAVIGATION_BAR_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = CORNERS[(proposed - current + 4) % 4];
        lp.x = (int) (24 * dp);
        lp.y = (int) (24 * dp);
        lp.setTitle("MiHomeShowRotate");

        ctx.getSystemService(WindowManager.class).addView(view, lp);
        button = view;
        ((Animatable) icon).start();
        main.postDelayed(hide, TIMEOUT_MS);
    }

    private void hide() {
        main.removeCallbacks(hide);
        if (button == null) return;
        button.getContext().getSystemService(WindowManager.class).removeView(button);
        button = null;
    }
}
