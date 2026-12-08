package com.xlh.launchercurve;

import android.util.Log;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 抢在系统每一帧之后写 surface。
 *
 * <p>打断时画面之所以一直放大到全屏、看不到缩回，是因为
 * {@code RectFSpringAnim#onUpdate()} 每帧算完 rect 就交给 listener 去写 app leash；
 * 我们另外开一个 ValueAnimator 写同一批 leash，时序上常常早于它，于是每帧都被盖掉
 * （5.0–5.7 全部复现）。
 *
 * <p>这里挂在 {@code onUpdate} 的 after：系统刚写完，我们紧接着用自己的几何再写一次，
 * 这一帧的最终结果就是缩回。
 */
public final class SpringOverrideHook {

    private static final String TAG = "XlhSpring";

    private SpringOverrideHook() {
    }

    public static void install(ClassLoader cl) {
        try {
            Class<?> anim = Class.forName(
                    "com.android.quickstep.util.RectFSpringAnim", false, cl);
            XposedBridge.hookAllMethods(anim, "onUpdate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    boolean hit = ReversibleHook.reapplyLastFrame();
                    if (sCall++ < 3) {
                        Log.i(TAG, "onUpdate 之后重写 hit=" + hit);
                    }
                    if (hit) {
                        sUsed++;
                    }
                }
            });
            Log.i(TAG, "已挂 RectFSpringAnim#onUpdate(after)");
        } catch (Throwable t) {
            Log.w(TAG, "挂 onUpdate 失败: " + t);
        }
    }

    static int sUsed;
    static int sCall;
}