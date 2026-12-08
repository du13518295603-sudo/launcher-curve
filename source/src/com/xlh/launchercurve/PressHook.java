package com.xlh.launchercurve;

import android.util.Log;
import android.view.View;

import java.util.HashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 阶段 0「按下反馈」：图标轻微下压 scale≈0.96–0.98，时长 0.1–0.15s。
 * 只对桌面图标（BubbleTextView / FolderIcon / ItemView）生效，松手立即回落。
 *
 * v2.4：
 *   - 图标判定结果按 Class 缓存，不再每次 setPressed 都 getClass().getName() 拼字符串
 *     （View#setPressed 是整个 Launcher 最热的调用点之一）；
 *   - 参数改读 Curves.snap()，reduceMotion 已带缓存。
 */
public final class PressHook {

    private static final String TAG = "XlhPress";
    private static final HashMap<Class<?>, Boolean> sIconCache = new HashMap<Class<?>, Boolean>();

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
                        if (!(param.args[0] instanceof Boolean)) {
                            return;
                        }
                        View v = (View) param.thisObject;
                        if (!isIcon(v)) {
                            return;
                        }
                        boolean pressed = (Boolean) param.args[0];
                        Curves.Snap s = Curves.snap();
                        if (pressed && s.reduceMotion) {
                            return;
                        }
                        float target = pressed ? s.pressScale : 1f;
                        long dur = s.pressDur;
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
        Class<?> c = v.getClass();
        Boolean cached = sIconCache.get(c);
        if (cached != null) {
            return cached;
        }
        String cn = c.getName();
        boolean r = cn.contains("BubbleTextView")
                || cn.contains("FolderIcon")
                || cn.endsWith("ItemView");
        if (sIconCache.size() < 200) {
            sIconCache.put(c, r);
        }
        return r;
    }
}