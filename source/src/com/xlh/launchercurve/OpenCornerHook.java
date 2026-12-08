package com.xlh.launchercurve;

import android.util.Log;

import java.lang.reflect.Method;
import java.util.IdentityHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 打开应用时那张展开卡片的圆角。
 *
 * <p>A17 的 app launch 走 {@code createAppLaunchRemoteTransition} 新路径，
 * {@code SpringAnimRunner#getCornerRadius} 在展开过程中根本没被调用（实测日志为空），
 * 所以真正要拦的是最后落到 surface 上的那一步：
 * {@code SurfaceControl.Transaction#setCornerRadius(SurfaceControl, float)}。
 *
 * <p>放大必须跟着卡片宽度走：半径一旦超过卡片半宽，四角会糊成一个胶囊。
 * 这里先从同一事务的 setMatrix 记下缩放，把半径压在卡片宽度的三分之一以内；
 * 铺满屏幕时卡片够宽，半径就能保持住，四角依然是圆弧。
 */
public final class OpenCornerHook {

    private static final String TAG = "XlhCorner";

    /** 圆角上限 */
    private static final float MAX_RADIUS = 360f;
    /** 只处理卡片级半径，图标那种小值不碰 */
    private static final float LO = 8f;
    private static final float HI = 160f;
    /** 半径最多占卡片宽度的这个比例 */
    private static final float WIDTH_RATIO = 0.34f;

    private static final IdentityHashMap<Object, Float> WIDTHS = new IdentityHashMap<Object, Float>();
    private static float sScreenW;

    private OpenCornerHook() {
    }

    public static void install(ClassLoader cl) {
        try {
            sScreenW = android.content.res.Resources.getSystem()
                    .getDisplayMetrics().widthPixels;
        } catch (Throwable ignored) {
            sScreenW = 1080f;
        }
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl", false, cl);
            Class<?> tx = Class.forName("android.view.SurfaceControl$Transaction", false, cl);

            Method setMat = tx.getDeclaredMethod("setMatrix", sc,
                    float.class, float.class, float.class, float.class);
            XposedBridge.hookMethod(setMat, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 5) {
                            return;
                        }
                        float sx = (Float) p.args[1];
                        if (sx > 0f && sx <= 1.01f) {
                            WIDTHS.put(p.args[0], sx * sScreenW);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            Method setCorner = tx.getMethod("setCornerRadius", sc, float.class);
            XposedBridge.hookMethod(setCorner, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 2) {
                            return;
                        }
                        Object a = p.args[1];
                        if (!(a instanceof Float)) {
                            return;
                        }
                        float v = (Float) a;
                        if (v < LO || v > HI) {
                            return;
                        }
                        float scale = Curves.number("open.corner.scale", 2.0f);
                        if (scale <= 1.001f) {
                            return;
                        }
                        float out = Math.min(v * scale, MAX_RADIUS);
                        Float w = WIDTHS.get(p.args[0]);
                        if (w != null && w > 1f) {
                            float cap = w * WIDTH_RATIO;
                            if (out > cap) {
                                out = cap;
                            }
                        }
                        p.args[1] = out;
                        if (sLog < 6) {
                            sLog++;
                            Log.i(TAG, "圆角 " + (int) v + " → " + (int) out
                                    + " 卡片宽=" + (w == null ? -1 : (int) (float) w));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            Log.i(TAG, "已挂 Transaction#setCornerRadius（带宽度限幅）");
        } catch (Throwable t) {
            Log.w(TAG, "挂圆角失败: " + t);
        }
    }

    private static int sLog;
}