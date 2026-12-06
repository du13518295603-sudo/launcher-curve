package com.xlh.launchercurve;

import android.util.Log;

import java.util.HashSet;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 按时长改写动画速度 —— 不再是全局一个系数。
 *
 * Launcher3 的时长是编译期常量（方法里直接 ldc 一个 int 传给 setDuration），
 * 常量本身改不了，但所有动画最终都会经过 ValueAnimator.setDuration(long)，
 * 所以在这一层按「谁调的」区分场景，再乘各自的系数：
 *
 *   duration=1            打开这套逻辑（默认 0 = 不动）
 *   dur.default=1.0       没匹配到的场景
 *   dur.QuickstepTransitionManager=0.85
 *   dur.AllAppsTransitionController=1.0
 *   dur.FolderAnimationManager=0.9
 *
 * duration=1 但先不写系数时，logcat（tag XlhDur）会把实际出现的场景名全打出来，
 * 照着日志里的类名补 dur.<类名>=x 就行，改配置不用重编译。
 */
public final class DurationHook {

    private static final String TAG = "XlhDur";
    private static final HashSet<String> sSeen = new HashSet<String>();

    private DurationHook() {
    }

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!Curves.durationEnabled()) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod("android.animation.ValueAnimator",
                    lpparam.classLoader, "setDuration", long.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                long d = ((Long) param.args[0]).longValue();
                                if (d <= 0) {
                                    return;
                                }
                                String scene = scene();
                                float mul = Curves.durationMul(d, scene);
                                long out = d;
                                if (Math.abs(mul - 1f) > 0.001f) {
                                    out = (long) (d * mul);
                                    param.args[0] = Long.valueOf(out);
                                }
                                if (sSeen.size() < 60 && sSeen.add(d + "|" + mul)) {
                                    Log.i(TAG, "档位 " + d + "ms ×" + mul + " → " + out
                                            + "ms  (" + scene + ")");
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            Log.i(TAG, "已挂 ValueAnimator.setDuration（按场景分档）");
        } catch (Throwable t) {
            Log.w(TAG, "时长 hook 挂载失败: " + t);
        }
    }

    /** 取第一个非框架的调用者类名作为场景标识 */
    private static String scene() {
        StackTraceElement[] st = new Throwable().getStackTrace();
        for (int i = 2; i < st.length && i < 32; i++) {
            String c = st[i].getClassName();
            if (c.startsWith("com.xlh.") || c.startsWith("android.animation.")
                    || c.startsWith("android.view.animation.") || c.startsWith("java.")
                    || c.startsWith("de.robv.") || c.startsWith("android.os.Handler")
                    || c.startsWith("android.view.ViewPropertyAnimator")
                    || c.startsWith("android.database.")
                    || c.contains("XposedBridge") || c.contains("XposedHelpers")
                    || c.contains("xposed") || c.contains("lspd") || c.contains("LSPosed")
                    || c.contains("Hooker") || c.contains("Bridge")) {
                continue;
            }
            int dot = c.lastIndexOf('.');
            return (dot >= 0) ? c.substring(dot + 1) : c;
        }
        return "unknown";
    }
}