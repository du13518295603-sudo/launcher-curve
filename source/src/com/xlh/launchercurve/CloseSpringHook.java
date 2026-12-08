package com.xlh.launchercurve;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import android.os.SystemClock;
import android.util.Log;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * v2.7：应用打开 / 关闭的窗口动画（卡片从图标长成全屏、从全屏收回图标）
 * 走的是 {@code RectFSpringAnim}，内部三条独立弹簧：
 * scale（尺寸）、x（水平位移）、y（垂直位移）。
 *
 * <p>录屏逆向结论（vivo OriginOS，支付宝关闭段）：
 * 350 ms 收敛、无回弹、慢启动快收尾。对应临界阻尼弹簧
 * stiffness≈450 / dampingRatio≈1.0。
 *
 * <p>系统默认的 rectStiffness 更高、damping 略低，所以原厂动画
 * 起手更快、尾巴短。这里在 {@code start()} 之后把三条 SpringForce
 * 的参数改掉，尺寸和位移保持同步，避免"缩得慢、飞得快"的割裂感。
 *
 * <p>纯反射实现，不引 androidx 依赖；SpringForce 每帧读取参数，
 * 改完当帧生效。
 */
public final class CloseSpringHook {

    private static final String TAG = "XlhClose";
    private static final String CLS = "com.android.quickstep.util.RectFSpringAnim";

    private static boolean sHooked;
    private static int sLogs;

    /** 上一次窗口动画的启动时刻，用来识别"打断"（上一条还没播完就来了下一条） */
    private static long sLastStart;
    private static int sRapid;
    private static int sSkip;

    /**
     * 最近一次窗口动画实例。v3.2 起 ReversibleHook 要读它的
     * mCurrentRect（当前展开进度）和 mStartRect（图标原始位置），
     * 才能做到"从打开的进度原地缩回"。
     */
    static volatile Object sLastAnim;

    /**
     * 其中"打开"那一条（start 小、target 大）。打断时要用它读当前展开进度，
     * 不能拿关闭动画的实例 —— 那个的 start 是全屏，方向正好反。
     */
    static volatile Object sOpenAnim;

    private CloseSpringHook() {
    }

    public static void install(ClassLoader cl) {
        if (sHooked) {
            return;
        }
        if (!Curves.flag("close.spring", true)) {
            Log.i(TAG, "close.spring=0，不接管窗口弹簧");
            return;
        }
        try {
            Class<?> cls = Class.forName(CLS, false, cl);
            XposedBridge.hookAllMethods(cls, "start", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        apply(param.thisObject);
                    } catch (Throwable ignored) {
                    }
                }
            });
            sHooked = true;
            Log.i(TAG, "已挂 " + CLS + "#start");
        } catch (Throwable t) {
            Log.w(TAG, "挂窗口弹簧失败: " + t);
        }
    }

    private static void apply(Object anim) {
        if (anim == null) {
            return;
        }
        // v7.0：回到 2.7 的行为，不再拦截尾随关闭动画
        // 存一份给后续读取
        sLastAnim = anim;
        markIfOpening(anim);
        // 打断判定：上一条窗口动画启动不到 280ms 就来了下一条，
        // 说明是"打开途中按 Home / 关闭途中又点开"这类连击。
        // 这种时候用户已经不看动画了，只想要尽快到位，
        // 所以换一套更硬的弹簧，把拖沓的尾巴直接压掉。
        long now = SystemClock.uptimeMillis();
        boolean rapid = false;
        sLastStart = now;

        float st = rapid
                ? Curves.number("close.stiffness.fast", 1100f)
                : Curves.number("close.stiffness", 560f);
        float dp = Curves.number("close.damping", 1.0f);
        boolean xy = Curves.flag("close.spring.xy", true);

        String a = tune(anim, "mRectScaleAnim", st, dp);
        String b = xy ? tune(anim, "mRectXSpring", st, dp) : "";
        String c = xy ? tune(anim, "mRectYSpring", st, dp) : "";

        if (rapid && sRapid < 3) {
            sRapid++;
            Log.i(TAG, "打断收敛 #" + sRapid + " stiffness=" + st + " scale=" + a);
        } else if (!rapid && sLogs < 3) {
            sLogs++;
            Log.i(TAG, "窗口弹簧已改 #" + sLogs + " stiffness=" + st + " damping=" + dp
                    + " scale=" + a + " x=" + b + " y=" + c);
        }
    }

    private static String tune(Object anim, String field, float stiffness, float damping) {
        Object springAnim = getField(anim, field);
        if (springAnim == null) {
            return "null";
        }
        try {
            Method gs = springAnim.getClass().getMethod("getSpring");
            Object force = gs.invoke(springAnim);
            if (force == null) {
                return "noforce";
            }
            Method ss = force.getClass().getMethod("setStiffness", float.class);
            Method sd = force.getClass().getMethod("setDampingRatio", float.class);
            ss.invoke(force, stiffness);
            sd.invoke(force, damping);
            Object actual = force.getClass().getMethod("getStiffness").invoke(force);
            return String.valueOf(actual);
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        }
    }

    private static Object getField(Object o, String name) {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /**
     * 判断这次 start 是"打开"还是"关闭"：打开动画从图标长到全屏，
     * 所以 startRect 比 targetRect 小；关闭反过来。
     * 只有打开那一条的 mCurrentRect 才代表"现在展开到哪"。
     */
    private static void markIfOpening(Object anim) {
        try {
            Object s = getField(anim, "mStartRect");
            Object t = getField(anim, "mTargetRect");
            if (!(s instanceof android.graphics.RectF) || !(t instanceof android.graphics.RectF)) {
                return;
            }
            float sw = ((android.graphics.RectF) s).width();
            float tw = ((android.graphics.RectF) t).width();
            if (sw > 0 && tw > 0 && sw < tw) {
                sOpenAnim = anim;
            }
        } catch (Throwable ignored) {
        }
    }

}