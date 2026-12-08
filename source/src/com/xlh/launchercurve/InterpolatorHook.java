package com.xlh.launchercurve;

import java.lang.reflect.Field;

import android.animation.Animator;
import android.animation.AnimatorSet;
import android.animation.ValueAnimator;
import android.util.Log;
import android.view.animation.Interpolator;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * v2.5：接上 {@code com.android.app.animation.Interpolators} 里的标准曲线。
 *
 * <p>为什么之前的资源名 hook 改不到 app 打开 / 关闭的过渡：
 * A17 把这些曲线定义成 Interpolators 的 public static final 字段，
 * QuickstepTransitionManager 是直接 sget-object 读出来塞给 Animator 的，
 * 既不经过 AnimationUtils.loadInterpolator，也不走资源 id。
 *
 * <p>为什么不用反射直接写字段：实测（小米 10 / A17）四个字段全部写不进去——
 * 类在 boot classpath，ART 对 static final 的写保护，
 * Field.set 和清 modifiers 都会被拒。所以改用「按引用比对拦截」：
 * 反射读出字段的**原实例**做哨兵，在 Animator 设置插值器和启动时
 * 发现传进来的就是这枚原件，就换成当前预设的曲线。
 *
 * <p>开销：每次只是两次引用比较，命中才走替换（替换结果按 preset 缓存）。
 */
public final class InterpolatorHook {

    private static final String TAG = "XlhCurve";
    private static final String CLS = "com.android.app.animation.Interpolators";

    // 系统原件（哨兵），只读一次
    private static Interpolator sAggressive;
    private static Interpolator sDecel15;
    private static Interpolator sFastOutSlowIn;
    private static Interpolator sEmphasized;

    // 当前 preset 对应的替换曲线
    private static String sCurPreset = "";
    private static Interpolator sOpenCurve;
    private static Interpolator sSnappyCurve;
    private static Interpolator sEmphCurve;

    private static int sHits;
    private static int sOpenLogged;
    private static boolean sHooked;
    private static boolean sDisabled;

    private InterpolatorHook() {
    }

    public static void applyIfNeeded(ClassLoader cl) {
        if (sDisabled) {
            return;
        }
        if (!Curves.flag("curve.static", false)) {
            return;
        }
        if (Curves.reduceMotion()) {
            return;
        }
        String preset = Curves.preset();
        if ("off".equals(preset) || "default".equals(preset)) {
            return;
        }

        if (sAggressive == null) {
            try {
                Class<?> cls = Class.forName(CLS, true, cl);
                sAggressive = read(cls, "AGGRESSIVE_EASE");
                sDecel15 = read(cls, "DECELERATE_1_5");
                sFastOutSlowIn = read(cls, "FAST_OUT_SLOW_IN");
                sEmphasized = read(cls, "EMPHASIZED");
                if (sAggressive == null && sFastOutSlowIn == null) {
                    sDisabled = true;
                    Log.w(TAG, "Interpolators 拿不到原件，曲线接管关闭");
                    return;
                }
            } catch (Throwable t) {
                sDisabled = true;
                Log.w(TAG, "无法接入 " + CLS + ": " + t);
                return;
            }
        }

        if (!sHooked) {
            sHooked = true;
            installHooks(cl);
        }

        if (!preset.equals(sCurPreset)) {
            sCurPreset = preset;
            sOpenCurve = Curves.forResource("app_open_x");
            sSnappyCurve = Curves.forResource("fast_out_slow_in");
            sEmphCurve = Curves.forResource("emphasized_interpolator");
            Log.i(TAG, "曲线接管就绪(" + preset + "): open=" + sOpenCurve
                    + " snappy=" + sSnappyCurve + " emph=" + sEmphCurve);
        }
    }

    private static void installHooks(ClassLoader cl) {
        XC_MethodHook replacer = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    android.animation.TimeInterpolator orig = (android.animation.TimeInterpolator) param.args[0];
                    Interpolator next = map(orig);
                    if (next != null && next != orig) {
                        param.args[0] = next;
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        hook("android.animation.Animator", "setInterpolator", replacer);
        hook("android.animation.AnimatorSet", "setInterpolator", replacer);
        hook("android.animation.ValueAnimator", "setInterpolator", replacer);
        // 兜底：有些路径是先 setInterpolator 再被 AnimatorSet 覆盖，start 时再确认一次
        try {
            XposedHelpers.findAndHookMethod(ValueAnimator.class, "start", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        ValueAnimator va = (ValueAnimator) param.thisObject;
                        android.view.animation.Interpolator next = map(va.getInterpolator());
                        if (next != null) {
                            va.setInterpolator(next);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "挂 ValueAnimator.start 失败: " + t);
        }
        installWindowHooks(cl);
    }

    /**
     * 打开 app 的窗口动画是 launcher 进程里 QuickstepTransitionManager 现场 new 出来的
     * AnimatorSet，子动画没有单独设曲线（用 AnimatorSet 默认的加速-减速），
     * 所以直接接手返回值，把整棵动画树的曲线换成当前预设。
     */
    private static void installWindowHooks(ClassLoader cl) {
        try {
            Class<?> qtm = Class.forName("com.android.launcher3.QuickstepTransitionManager", false, cl);
            XC_MethodHook h = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object r = param.getResult();
                        if (!(r instanceof Animator)) {
                            return;
                        }
                        Interpolator ip = Curves.forResource("app_open_x");
                        if (ip == null) {
                            return;
                        }
                        applyCurve((Animator) r, ip);
                        if (sOpenLogged < 3) {
                            sOpenLogged++;
                            Log.i(TAG, "打开动画已套曲线 #" + sOpenLogged + " "
                                    + ip.getClass().getSimpleName());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            XposedBridge.hookAllMethods(qtm, "getOpeningWindowAnimators", h);
            XposedBridge.hookAllMethods(qtm, "getOpeningWindowAnimatorsForWidget", h);
            Log.i(TAG, "已挂 QuickstepTransitionManager 打开动画");
        } catch (Throwable t) {
            Log.w(TAG, "挂打开动画失败: " + t);
        }
    }

    private static void applyCurve(Animator a, Interpolator ip) {
        try {
            if (a instanceof AnimatorSet) {
                AnimatorSet set = (AnimatorSet) a;
                for (Animator c : set.getChildAnimations()) {
                    applyCurve(c, ip);
                }
                set.setInterpolator(ip);
            } else {
                a.setInterpolator(ip);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void hook(String clsName, String method, XC_MethodHook cb) {
        try {
            Class<?> c = Class.forName(clsName);
            XposedHelpers.findAndHookMethod(c, method, android.animation.TimeInterpolator.class, cb);
        } catch (Throwable t) {
            Log.w(TAG, "挂 " + clsName + "#" + method + " 失败: " + t);
        }
    }

    private static Interpolator map(android.animation.TimeInterpolator ip) {
        if (ip == null) {
            return null;
        }
        if (ip == sAggressive || ip == sDecel15) {
            hit("open");
            return sOpenCurve;
        }
        if (ip == sFastOutSlowIn) {
            hit("snappy");
            return sSnappyCurve;
        }
        if (ip == sEmphasized) {
            hit("emph");
            return sEmphCurve;
        }
        return null;
    }

    /** 只打印前几条，确认链路真的通了；之后完全静默 */    private static void hit(String which) {
        if (sHits < 3) {
            sHits++;
            Log.i(TAG, "曲线命中 #" + sHits + " " + which);
        }
    }

    private static Interpolator read(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            Object o = f.get(null);
            return (o instanceof Interpolator) ? (Interpolator) o : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** preset 热更新后强制重算曲线 */
    public static void invalidate() {
        sCurPreset = "";
    }
}






