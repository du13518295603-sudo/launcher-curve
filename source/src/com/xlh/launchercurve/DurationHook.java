package com.xlh.launchercurve;

import android.util.Log;

import java.util.HashSet;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 按时长改写动画速度 —— 按「原始毫秒数」或「调用者类名」分档。
 *
 *   duration=1            打开这套逻辑（默认 0 = 不动）
 *   dur.300=0.90          精确按原始毫秒数
 *   dur.default=1.0       没匹配到的场景
 *   dur.QuickstepTransitionManager=0.85   按调用者类名（需要抓栈）
 *
 * v2.4 性能修复：
 *   2.3 每次 ValueAnimator.setDuration 都 new Throwable().getStackTrace() 抓 32 帧，
 *   这是 Launcher 主线程上最贵的一笔开销（每次几毫秒 + 几十个对象）。
 *   现在只有「配置里真的存在 dur.<类名> 键」并且「精确毫秒档没命中」时才抓栈，
 *   默认配置（只有 dur.300/350/...）下完全零抓栈。
 */
public final class DurationHook {

    private static final String TAG = "XlhDur";
    private static final HashSet<String> sSeen = new HashSet<String>();
    private static final int MAX_FRAMES = 16;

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
                                Curves.Snap snap = Curves.snap();
                                if (!snap.durationEnabled) {
                                    return;
                                }

                                float mul;
                                String scene = "-";
                                if (Curves.hasExactTier(d)) {
                                    // 精确档命中：不需要知道是谁调的
                                    mul = Curves.durationMul(d, null);
                                } else if (Curves.needsScene()) {
                                    scene = scene();
                                    mul = Curves.durationMul(d, scene);
                                } else {
                                    mul = Curves.durationMul(d, null);
                                }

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
            Log.i(TAG, "已挂 ValueAnimator.setDuration（按场景分档，抓栈="
                    + (Curves.needsScene() ? "按需" : "关闭") + "）");
        } catch (Throwable t) {
            Log.w(TAG, "时长 hook 挂载失败: " + t);
        }
    }

    /** 取第一个非框架的调用者类名作为场景标识（仅在配置出现 dur.类名 键时才会被调用） */
    private static String scene() {
        StackTraceElement[] st = new Throwable().getStackTrace();
        for (int i = 2; i < st.length && i < MAX_FRAMES; i++) {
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