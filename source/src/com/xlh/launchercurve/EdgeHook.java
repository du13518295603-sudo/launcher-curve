package com.xlh.launchercurve;

import android.content.Context;
import android.graphics.RectF;
import android.util.Log;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 曲面屏边缘保护。
 *
 * 问题：从最左/最右一列的图标打开应用时，动画里那张卡片贴着屏幕边缘长出来
 * （实测卡片左边缘离屏幕边 12dp，比图标本身还靠边），曲面屏上边缘会被弯折，看着别扭。
 *
 * 做法：Launcher 计算"图标在屏幕上的矩形"时（FloatingIconView.getLocationBoundsForView），
 * 如果这个矩形离屏幕左右边缘不足 margin，就整体往里挪一点。只挪不够的那一侧，
 * 中间列的图标完全不受影响；挪动量通常只有一二十像素，肉眼仍是从图标位置长出来。
 */
public final class EdgeHook {

    private static final String TAG = "XlhEdge";

    /** 边缘留白占屏幕宽度的默认比例（≈60px @1080） */
    private static final float DEFAULT_MARGIN = 0.055f;

    private static float sMargin = -1f;
    private static long sMarginAt = 0L;
    private static int sFixes = 0;

    private EdgeHook() {
    }

    private static float margin() {
        long now = System.currentTimeMillis();
        if (sMargin < 0f || now - sMarginAt > 1000L) {
            sMarginAt = now;
            try {
                sMargin = Curves.number("edge.margin", DEFAULT_MARGIN);
            } catch (Throwable t) {
                sMargin = DEFAULT_MARGIN;
            }
            if (sMargin < 0f) {
                sMargin = 0f;
            } else if (sMargin > 0.2f) {
                sMargin = 0.2f;
            }
        }
        return sMargin;
    }

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!Curves.flag("edge", true)) {
            Log.i(TAG, "edge=0，边缘保护未启用");
            return;
        }
        try {
            Class<?> c = XposedHelpers.findClass("com.android.launcher3.views.FloatingIconView",
                    lpparam.classLoader);
            XposedBridge.hookAllMethods(c, "getLocationBoundsForView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        fix(param.args);
                    } catch (Throwable ignored) {
                    }
                }
            });
            Log.i(TAG, "已挂 FloatingIconView#getLocationBoundsForView（边缘保护 margin=" + margin() + "）");
        } catch (Throwable t) {
            Log.w(TAG, "挂边缘保护失败: " + t);
        }
    }

    private static void fix(Object[] args) {
        float ratio = margin();
        if (ratio <= 0f || args == null) {
            return;
        }
        int width = 0;
        if (args.length > 0 && args[0] instanceof Context) {
            try {
                width = ((Context) args[0]).getResources().getDisplayMetrics().widthPixels;
            } catch (Throwable ignored) {
            }
        }
        if (width <= 0) {
            return;
        }
        float margin = ratio * width;

        for (Object a : args) {
            if (!(a instanceof RectF)) {
                continue;
            }
            RectF r = (RectF) a;
            if (r.isEmpty() || r.width() <= 0f) {
                continue;
            }
            // 卡片已经比"屏宽减两边留白"还宽（接近满屏），推不动也别硬推
            if (r.width() >= width - 2f * margin) {
                continue;
            }
            float dx = 0f;
            if (r.left < margin) {
                dx = margin - r.left;
            } else if (r.right > width - margin) {
                dx = (width - margin) - r.right;
            }
            if (Math.abs(dx) < 0.5f) {
                continue;
            }
            r.offset(dx, 0f);
            if (sFixes < 3) {
                Log.i(TAG, "边缘修正 dx=" + dx + " 现左=" + r.left + " 右=" + r.right);
            }
            sFixes++;
        }
    }
}
