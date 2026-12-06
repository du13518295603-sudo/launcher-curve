package com.xlh.launchercurve;

import android.util.Log;
import android.view.View;
import android.view.animation.Interpolator;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 阶段 0「按下反馈」：源卡片/图标轻微下压 scale≈0.96–0.98，时长 0.1–0.15s。
 * 依据《App 打开 · 卡片逐渐展开成窗口 转场实现规范》阶段 0【社区参考】。
 *
 * 只对桌面的图标 View（BubbleTextView / FolderIcon / ItemView 子类）生效，
 * 松手立即回落；Reduce Motion 开启时整段跳过（规范五：不做按下弹跳）。
 */
public final class PressHook {

    private static final String TAG = "XlhPress";

    private PressHook() {
    }

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!Curves.flag("press", false)) {
            Log.i(TAG, "press=0，按下反馈未启用");
            return;
        }
        try {
            XposedBridge.hookAllMethods(View.class, "setPressed", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        View v = (View) param.thisObject;
                        if (!(param.args[0] instanceof Boolean)) {
                            return;
                        }
                        if (!isIcon(v)) {
                            return;
                        }
                        boolean pressed = (Boolean) param.args[0];
                        if (pressed && Curves.reduceMotion()) {
                            return;
                        }
                        float target = pressed ? Curves.number("press.scale", 0.97f) : 1f;
                        long dur = (long) (Curves.number("press.dur", 0.12f) * 1000f);
                        if (!pressed) {
                            dur = Math.max(120L, dur + 60L);
                        }
                        v.animate().scaleX(target).scaleY(target).setDuration(dur).start();
                    } catch (Throwable t) {
                        Log.w(TAG, "按下反馈异常: " + t);
                    }
                }
            });
            Log.i(TAG, "已挂 View#setPressed（press.scale="
                    + Curves.number("press.scale", 0.97f) + "）");
        } catch (Throwable t) {
            Log.w(TAG, "挂 setPressed 失败: " + t);
        }
    }

    private static boolean isIcon(View v) {
        String cn = v.getClass().getName();
        return cn.contains("BubbleTextView")
                || cn.contains("FolderIcon")
                || cn.endsWith("ItemView");
    }
}
