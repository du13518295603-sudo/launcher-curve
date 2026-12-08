package com.xlh.launchercurve;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.ArrayMap;
import android.util.Log;
import android.view.animation.DecelerateInterpolator;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * v3.2：打断转场接管（真正从当前进度缩回）。
 *
 * <p>v3.1 的教训：把 surface 立刻交还系统，系统会先把它摆成全屏再缩，
 * 于是"打开到一半打断"看起来还是"全屏闪一下再退"。
 *
 * <p>这一版不再交还：接管 {@code mergeAnimation} 后扣住 leash，
 * 读 {@code RectFSpringAnim} 的 {@code mCurrentRect}（打开动画当前展开到哪）
 * 和 {@code mStartRect}（图标原位），自己用 {@code SurfaceControl.Transaction}
 * 把它从当前 rect 缩回图标 rect，缩完再 release 并补完系统收尾。
 *
 * <p>四个关键反射点（都是 @hide，只能反射）：
 * <ul>
 *   <li>{@code SurfaceControl.Transaction#setPosition(SurfaceControl, float, float)}</li>
 *   <li>{@code SurfaceControl.Transaction#setMatrix(SurfaceControl, float, float, float, float)}</li>
 *   <li>{@code SurfaceControl.Transaction#apply()} / {@code close()}</li>
 *   <li>{@code TransitionInfo#releaseAllSurfaces()}</li>
 * </ul>
 *
 * <p>兜底：拿不到 rect、拿不到 leash、或者动画对象缺失，一律立刻走默认收尾，
 * 表现得和 v3.1 一样，不会卡住。
 */
public final class ReversibleHook {

    private static final String TAG = "XlhRev";
    private static final String CLS = "com.android.systemui.animation.RemoteAnimationRunnerCompat$1";

    private static final int MAX_LOG = 30;

    /** 设备全屏尺寸，用来把 rect 换算成 matrix 缩放 */
    private static final float SCREEN_W = 1080f;
    private static final float SCREEN_H = 2340f;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static boolean sHooked;
    private static int sTaken;

    /**
     * launcher 摆 app surface 的最后一次位置/缩放。
     * 读不到系统的 transform，就只能自己记：每次 setPosition / setScale 都存一份。
     * 桌面的窗口动画期间，唯一在动的就是 app 那条 leash，所以"最后一次"就是它。
     */
    private static volatile float sPosX, sPosY;
    private static volatile float sScaleX = 1f, sScaleY = 1f;
    private static volatile long sPosTime;

    /** 图标位置与尺寸，从 onAnimationStart 的 RemoteAnimationTarget.position 拿 */
    private static volatile int sIconX = -1, sIconY = -1;
    private static volatile int sIconW, sIconH;

    /** 打开动画的图标起点矩形，来自 createWallpaperOpenAnimations 的第 4 个参数 */
    private static volatile RectF sIconRect;

    /** 自绘缩回进行中时，每帧覆写系统动画的 rect */
    private static volatile boolean sCtrl;
    private static volatile Object sCtrlLeash;
    private static volatile float sCtrlL, sCtrlT, sCtrlR, sCtrlB;
    private static volatile float sCtrlAlpha = 1f;

    /** 上一次自绘缩回收尾的时刻，用于压掉紧随其后的系统关闭动画 */
    private static volatile long sLastDone;

    private static int sApplyOk = 0;
    private static int sApplyErr = 0;

    /**
     * 刚做完一次自绘缩回（450ms 内）。
     *
     * <p>收尾后系统还会再建一条关闭动画，从全屏重缩一遍，
     * 用户看到的就是"回到桌面又顿一下"。这条要直接掐掉。
     */
    static boolean recentlyReversed() {
        long t = sLastDone;
        return t != 0L && android.os.SystemClock.uptimeMillis() - t < 450L;
    }

    private ReversibleHook() {
    }

    public static void install(ClassLoader cl) {
        if (sHooked) {
            return;
        }
        if (!Curves.flag("rev.enable", false)) {
            Log.i(TAG, "rev.enable=0，不接管打断转场");
            return;
        }
        try {
            Class<?> c = Class.forName(CLS, false, cl);
            XposedBridge.hookAllMethods(c, "mergeAnimation", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        takeOver(param);
                    } catch (Throwable t) {
                        Log.w(TAG, "接管异常，放行走默认: " + t);
                    }
                }
            });
            sHooked = true;
            Log.i(TAG, "已挂 mergeAnimation（v3.2 原地缩回，dur=" + dur() + "ms）");

            trackGeometry(cl);
        } catch (Throwable t) {
            Log.w(TAG, "挂 mergeAnimation 失败: " + t);
        }
    }

    /** 记录 launcher 每次摆 surface 的位置和缩放 */
    private static void trackGeometry(ClassLoader cl) {
        try {
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction", false, cl);

            XposedBridge.hookAllMethods(txCls, "setPosition", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object[] a = p.args;
                        if (a != null && a.length >= 3) {
                            sPosX = (Float) a[1];
                            sPosY = (Float) a[2];
                            sPosTime = SystemClock.uptimeMillis();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            XposedBridge.hookAllMethods(txCls, "setScale", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object[] a = p.args;
                        if (a != null && a.length >= 3) {
                            sScaleX = (Float) a[1];
                            sScaleY = (Float) a[2];
                            sPosTime = SystemClock.uptimeMillis();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            XposedBridge.hookAllMethods(txCls, "setMatrix", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object[] a = p.args;
                        if (a != null && a.length >= 5) {
                            sScaleX = (Float) a[1];
                            sScaleY = (Float) a[4];
                            sPosTime = SystemClock.uptimeMillis();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            Log.i(TAG, "已挂 SurfaceControl.Transaction 几何追踪");
        } catch (Throwable t) {
            Log.w(TAG, "挂几何追踪失败（回退到动画实例）: " + t);
        }

        // 图标位置：从 onAnimationStart 的 target.position 直接取
        try {
            Class<?> runnerCls = Class.forName("com.android.launcher3.LauncherAnimationRunner", false, cl);
            XposedBridge.hookAllMethods(runnerCls, "onAnimationStart", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object[] a = p.args;
                        Log.i(TAG, "onAnimationStart argc=" + (a == null ? -1 : a.length)
                                + " appsArr=" + (a != null && a.length > 1 && a[1] != null
                                ? ((Object[]) a[1]).length : -1));
                        if (a == null || a.length < 2 || !(a[1] instanceof Object[])) {
                            return;
                        }
                        Object[] apps = (Object[]) a[1];
                        for (Object t : apps) {
                            if (t == null) {
                                continue;
                            }
                            Object pos = t.getClass().getField("position").get(t);
                            Object lb = null;
                            try {
                                lb = t.getClass().getField("localBounds").get(t);
                            } catch (Throwable ignored) {
                            }
                            Log.i(TAG, "target pos=" + pos + " localBounds=" + lb);
                            if (pos instanceof android.graphics.Point) {
                                android.graphics.Point pt = (android.graphics.Point) pos;
                                sIconX = pt.x;
                                sIconY = pt.y;
                                if (lb instanceof android.graphics.Rect) {
                                    sIconW = ((android.graphics.Rect) lb).width();
                                    sIconH = ((android.graphics.Rect) lb).height();
                                }
                                Log.i(TAG, "图标位 " + sIconX + "," + sIconY
                                        + " " + sIconW + "x" + sIconH);
                                return;
                            }
                        }
                    } catch (Throwable ex) {
                        Log.w(TAG, "读 target 失败: " + ex);
                    }
                }
            });
            Log.i(TAG, "已挂 LauncherAnimationRunner.onAnimationStart（取图标位置）");
        } catch (Throwable t) {
            Log.w(TAG, "挂 onAnimationStart 失败: " + t);
        }

        // 图标起点矩形：createWallpaperOpenAnimations 的第 4 个参数就是它
        try {
            Class<?> qmCls = Class.forName("com.android.launcher3.QuickstepTransitionManager", false, cl);
            XposedBridge.hookAllMethods(qmCls, "createWallpaperOpenAnimations", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object[] a = p.args;
                        if (a != null && a.length > 3 && a[3] instanceof RectF) {
                            RectF r = (RectF) a[3];
                            if (r.width() > 0 && r.width() < SCREEN_W * 0.6f) {
                                sIconRect = new RectF(r);
                                Log.i(TAG, "图标起点(壁纸路径) " + sIconRect);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            Log.i(TAG, "已挂 createWallpaperOpenAnimations（取图标起点）");

            // 真正靠谱的：createAppLaunchRunner 的入参就是被点的图标 View
            XposedBridge.hookAllMethods(qmCls, "createAppLaunchRunner", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object[] a = p.args;
                        if (a == null || a.length < 1 || !(a[0] instanceof android.view.View)) {
                            return;
                        }
                        android.view.View v = (android.view.View) a[0];
                        if (v.getWidth() <= 0 || v.getHeight() <= 0) {
                            return;
                        }
                        int[] xy = new int[2];
                        v.getLocationOnScreen(xy);
                        if (xy[0] < 0 || xy[1] < 0) {
                            return;
                        }
                        // 图标本体是正方形，view 高度含文字标签，取宽做边长
                        int side = Math.min(v.getWidth(), v.getHeight());
                        sIconRect = new RectF(xy[0], xy[1],
                                xy[0] + side, xy[1] + side);
                        Log.i(TAG, "图标起点(view) " + sIconRect + " view=" + v.getClass().getSimpleName());
                    } catch (Throwable ex) {
                        Log.w(TAG, "取图标 view 失败: " + ex);
                    }
                }
            });
            Log.i(TAG, "已挂 createAppLaunchRunner（取图标 View 坐标）");

            // 系统动画每帧会自己写 surface，我们在它之后覆写回缩回的进度
            Class<?> animCls = Class.forName("com.android.quickstep.util.RectFSpringAnim", false, cl);
            XposedBridge.hookAllMethods(animCls, "onUpdate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!sCtrl || sCtrlLeash == null) {
                        return;
                    }
                    try {
                        applyRect(sCtrlLeash, sCtrlL, sCtrlT,
                                sCtrlR - sCtrlL, sCtrlB - sCtrlT, sCtrlAlpha);
                    } catch (Throwable ignored) {
                    }
                }
            });
            Log.i(TAG, "已挂 RectFSpringAnim.onUpdate（覆写系统每帧几何）");
        } catch (Throwable t) {
            Log.w(TAG, "挂 QuickstepTransitionManager 失败: " + t);
        }
    }

    private static void takeOver(XC_MethodHook.MethodHookParam param) {
        Object[] args = param.args;
        if (args == null || args.length < 5) {
            return;
        }

        Object self = param.thisObject;
        Object info = args[1];
        Object mergeTarget = args[3];
        if (self == null || info == null || mergeTarget == null) {
            return;
        }

        Object mapObj = getField(self, "mFinishRunnables");
        Object runner = getField(self, "val$runner");
        if (!(mapObj instanceof ArrayMap) || runner == null) {
            return;
        }

        Runnable finish;
        synchronized (mapObj) {
            Object v = ((ArrayMap<?, ?>) mapObj).remove(mergeTarget);
            finish = v instanceof Runnable ? (Runnable) v : null;
        }

        // 挑一条要驱动的 leash：优先 mode=3（退往后台的 app）
        Object leash = pickLeash(info);
        // 5.3：单条 leash 写不进去（画面毫无反应），改成把所有 change 的 leash 一起驱动
        final List<Object> fAll = pickAllLeashes(info);

        // 跳过默认实现：不 close、不 release、不 cancel、不 finish
        param.setResult(null);

        sTaken++;
        final int id = sTaken;
        final Object fInfo = info;
        final Object fRunner = runner;
        final Runnable fFinish = finish;
        final Object fLeash = leash;

        MAIN.post(new Runnable() {
            @Override
            public void run() {
                begin(fLeash, fInfo, fRunner, fFinish, id, fAll);
            }
        });
    }

    /** 主线程：读进度并启动缩回 */
    private static void begin(final Object leash, final Object info, final Object runner,
                              final Runnable finish, final int id, final java.util.List<Object> all) {
        long t0 = SystemClock.uptimeMillis();

        // 最近一次 start 的实例就是当前正在跑的那条动画，mCurrentRect 是实时展开度
        Object anim = CloseSpringHook.sLastAnim;
        RectF from = readRect(anim, "mCurrentRect");
        if (from == null) {
            anim = CloseSpringHook.sOpenAnim;
            from = readRect(anim, "mCurrentRect");
        }
        RectF to = readRect(anim, "mStartRect");

        // 5.6：系统的打开弹簧还在跑，每帧都把 leash 写成放大值，
        // 我们写的缩回值立刻被盖掉，所以画面里根本看不到缩回。
        // 把它的目标 rect 改成当前 rect，它就当场收敛、不再写，
        // 之后这条 leash 才轮得到我们驱动。
        if (anim != null && from != null) {
            Object cur = getField(anim, "mCurrentRect");
            if (cur instanceof RectF) {
                boolean ok = setField(anim, "mTargetRect", cur);
                Log.i(TAG, "弹簧就地收敛 target=" + brief((RectF) cur) + " ok=" + ok);
            }
        }

        // 动画实例还没起来（打断得太早）时，退回自己记录的最后一次几何状态
        if (from == null && sPosTime > 0) {
            from = new RectF(sPosX, sPosY,
                    sPosX + SCREEN_W * sScaleX,
                    sPosY + SCREEN_H * sScaleY);
        }
        // 图标位置：优先用上一次关闭动画的目标 rect，它落在图标上
        // 图标位置：createWallpaperOpenAnimations 传来的起点矩形最准
        if (sIconRect != null) {
            to = new RectF(sIconRect);
        }
        if (to == null && sIconX >= 0 && sIconY >= 0 && sIconW > 0 && sIconH > 0) {
            to = new RectF(sIconX, sIconY, sIconX + sIconW, sIconY + sIconH);
        }
        // 退而求其次：上一次关闭动画的目标 rect（它落在图标上）
        if (to == null) {
            to = readRect(CloseSpringHook.sLastAnim, "mTargetRect");
        }
        if (to == null) {
            to = readRect(anim, "mStartRect");
        }
        // 最后兜底：任何等于/接近全屏的 to 都不可信，说明拿错了实例
        if (to != null && to.width() > SCREEN_W * 0.9f && to.height() > SCREEN_H * 0.9f) {
            Log.i(TAG, "to 疑似全屏，丢弃: " + to);
            to = null;
        }

        boolean usable = leash != null
                && from != null && to != null
                && from.width() > 1f && from.height() > 1f
                && to.width() > 1f && to.height() > 1f;

        if (!usable) {
            sCtrl = false;
            sCtrlLeash = null;
            if (id <= MAX_LOG) {
                Log.i(TAG, "接管 #" + id + " 状态不全（leash=" + (leash != null)
                        + " from=" + from + " to=" + to + "），立刻收尾");
            }
            restore(info, runner, finish, id, t0);
            return;
        }

        if (id <= MAX_LOG) {
            Log.i(TAG, "接管 #" + id + " 从 " + brief(from) + " 缩到 " + brief(to)
                    + " dur=" + dur() + "ms");
        }

        final Object sc = leash;
        final RectF f0 = new RectF(from);
        final RectF t1 = new RectF(to);
        final long tStart = t0;

        sCtrlLeash = sc;
        sCtrlL = f0.left;
        sCtrlT = f0.top;
        sCtrlR = f0.right;
        sCtrlB = f0.bottom;
        sCtrl = true;

        final ValueAnimator va = ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(dur());
        va.setInterpolator(new DecelerateInterpolator(1.35f));
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                try {
                    float t = (Float) a.getAnimatedValue();
                    // 注意：t 是插值后的值，减速曲线前段冲得快，
                    // 用它判断"快结束了"会把 surface 提前藏掉，画面直接从半展开跳到桌面。
                    // 判断收尾必须用真实进度。
                    float frac = a.getAnimatedFraction();
                    float l = f0.left + (t1.left - f0.left) * t;
                    float tp = f0.top + (t1.top - f0.top) * t;
                    float r = f0.right + (t1.right - f0.right) * t;
                    float b = f0.bottom + (t1.bottom - f0.bottom) * t;
                    sCtrlL = l;
                    sCtrlT = tp;
                    sCtrlR = r;
                    sCtrlB = b;
                    // 最后 25% 淡出，交还给桌面上的真实图标
                    float alpha = 1f;
                    if (t > 0.75f) {
                        alpha = 1f - (t - 0.75f) / 0.25f;
                    }
                    sCtrlAlpha = alpha;
                    // 画面由 SpringOverrideHook 改写 onUpdate 的 rect 来驱动，
                    // 这里只维护目标几何，避免两套写法互相覆盖
                    if (!Curves.flag("rev.via.spring", false)) {
                        applyRects(all, l, tp, r - l, b - tp, alpha);
                    }
                    // setAlpha 在 master leash 上不一定生效，最后一段直接隐藏，
                    // 让桌面上的真实图标立刻接管，避免绿色启动图盖在图标上
                    if (t >= 0.88f) {
                        hideSurfaces(all);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        va.addListener(new AnimatorListenerAdapter() {
            private boolean done;

            @Override
            public void onAnimationEnd(Animator a) {
                if (done) {
                    return;
                }
                done = true;
                sCtrl = false;
                sCtrlLeash = null;
                restore(info, runner, finish, id, tStart);
            }
        });
        va.start();

        // 超时兜底：动画卡住也必须把 surface 还回去
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (va.isRunning()) {
                        Log.w(TAG, "缩回超时，强制收尾 #" + id);
                        va.cancel();
                    }
                } catch (Throwable ignored) {
                }
            }
        }, dur() + 400L);
    }

    /**
     *     /** 供 SpringOverrideHook 每帧改写系统动画要用的 rect；true 表示这一帧由我们接管 */
    static boolean overrideRect(RectF out) {
        if (!sCtrl) {
            return false;
        }
        out.set(sCtrlL, sCtrlT, sCtrlR, sCtrlB);
        return true;
    }

    /** 系统刚写完这一帧，紧接着用我们自己的几何再写一次，抢在它后面生效 */
    static boolean reapplyLastFrame() {
        if (!sCtrl || sCtrlLeash == null) {
            return false;
        }
        applyRect(sCtrlLeash, sCtrlL, sCtrlT, sCtrlR - sCtrlL, sCtrlB - sCtrlT, sCtrlAlpha);
        return true;
    }

    /** 缩回末段直接隐藏 leash，交还桌面 */
    /** 只驱动其中一条：三条 leash 在同一个变换链上，全打会叠加成三重缩放 */
    private static java.util.List<Object> only(java.util.List<Object> scs) {
        if (scs == null || scs.isEmpty()) {
            return scs;
        }
        int idx = (int) Curves.number("rev.leash.idx", 0f);
        if (idx < 0 || idx >= scs.size()) {
            return scs;
        }
        java.util.List<Object> one = new java.util.ArrayList<Object>(1);
        one.add(scs.get(idx));
        return one;
    }

    private static void hideSurfaces(java.util.List<Object> scs) {
        scs = only(scs);
        if (scs == null || scs.isEmpty()) {
            return;
        }
        try {
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Constructor<?> ctor = txCls.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object tx = ctor.newInstance();
            Method hide = txCls.getMethod("hide", scCls);
            for (Object sc : scs) {
                if (sc != null) {
                    hide.invoke(tx, sc);
                }
            }
            txCls.getMethod("apply").invoke(tx);
            txCls.getMethod("close").invoke(tx);
        } catch (Throwable ignored) {
        }
    }

    /** 对本次 transition 的每一条 leash 写同一组 rect */
    private static void applyRects(java.util.List<Object> scs, float left, float top,
                                   float w, float h, float alpha) {
        scs = only(scs);
        if (scs == null || scs.isEmpty()) {
            return;
        }
        try {
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Constructor<?> ctor = txCls.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object tx = ctor.newInstance();

            Method setPos = txCls.getMethod("setPosition", scCls, float.class, float.class);
            Method setMat = txCls.getDeclaredMethod("setMatrix", scCls,
                    float.class, float.class, float.class, float.class);
            setMat.setAccessible(true);
            float sx = w / SCREEN_W;
            float sy = h / SCREEN_H;
            for (Object sc : scs) {
                if (sc == null) {
                    continue;
                }
                setPos.invoke(tx, sc, left, top);
                setMat.invoke(tx, sc, sx, 0f, 0f, sy);
            }
            if (alpha < 0.999f) {
                Method setAlpha = txCls.getMethod("setAlpha", scCls, float.class);
                for (Object sc : scs) {
                    if (sc != null) {
                        setAlpha.invoke(tx, sc, Math.max(0f, alpha));
                    }
                }
            }
            txCls.getMethod("apply").invoke(tx);
            txCls.getMethod("close").invoke(tx);
            if (sApplyOk++ < 3) {
                Log.i(TAG, "applyRects ok n=" + scs.size() + " @" + (int) w + "x" + (int) h);
            }
        } catch (Throwable t) {
            if (sApplyErr++ < 5) {
                Log.w(TAG, "applyRects 失败: " + t);
            }
        }
    }

    private static void hideSurface(Object sc) {
        try {
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Constructor<?> ctor = txCls.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object tx = ctor.newInstance();
            Method hide = txCls.getMethod("hide", scCls);
            hide.invoke(tx, sc);
            txCls.getMethod("apply").invoke(tx);
            txCls.getMethod("close").invoke(tx);
        } catch (Throwable ignored) {
        }
    }

    /** 每帧把一个 rect 写成 surface 的 position + matrix 缩放 */
    private static void applyRect(Object sc, float left, float top, float w, float h) {
        applyRect(sc, left, top, w, h, 1f);
    }

    /**
     * 同上，带 alpha。
     *
     * <p>缩回最后一段必须把 app 的 surface 淡掉：此时它已经缩到图标大小，
     * 里面还是启动图（微信是绿底），而桌面上真实图标已经就位，
     * 两张图叠在一起会闪一下重影，观感就是"回到桌面卡了一下"。
     */
    private static void applyRect(Object sc, float left, float top, float w, float h, float alpha) {
        try {
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Constructor<?> ctor = txCls.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object tx = ctor.newInstance();

            Method setPos = txCls.getMethod("setPosition", scCls, float.class, float.class);
            setPos.invoke(tx, sc, left, top);

            Method setMat = txCls.getDeclaredMethod("setMatrix", scCls,
                    float.class, float.class, float.class, float.class);
            setMat.setAccessible(true);
            float sx = w / SCREEN_W;
            float sy = h / SCREEN_H;
            setMat.invoke(tx, sc, sx, 0f, 0f, sy);

            if (alpha < 0.999f) {
                Method setAlpha = txCls.getMethod("setAlpha", scCls, float.class);
                setAlpha.invoke(tx, sc, Math.max(0f, alpha));
            }

            Method apply = txCls.getMethod("apply");
            apply.invoke(tx);

            Method close = txCls.getMethod("close");
            close.invoke(tx);
            if (sApplyOk++ < 3) {
                Log.i(TAG, "applyRect ok sc=" + (sc != null) + " @" + (int) w + "x" + (int) h);
            }
        } catch (Throwable t) {
            if (sApplyErr++ < 5) {
                Log.w(TAG, "applyRect 失败 sc=" + (sc != null) + ": " + t);
            }
        }
    }

    /** 按系统默认顺序补完收尾（幂等） */
    private static void restore(Object info, Object runner, Runnable finish, int id, long t0) {
        long dt = SystemClock.uptimeMillis() - t0;

        try {
            info.getClass().getMethod("releaseAllSurfaces").invoke(info);
        } catch (Throwable t) {
            Log.w(TAG, "releaseAllSurfaces 失败: " + t);
        }

        if (finish != null) {
            // v4.3：自己已经画完缩回，再让 launcher 播一次关闭动画会在交接处抢
            // surface，表现为"回到桌面卡一下"。默认跳过，留开关以防桌面不恢复。
            if (Curves.flag("rev.cancel", false)) {
                try {
                    runner.getClass().getMethod("onAnimationCancelled").invoke(runner);
                } catch (Throwable t) {
                    Log.w(TAG, "onAnimationCancelled 失败: " + t);
                }
            }
            try {
                finish.run();
            } catch (Throwable t) {
                Log.w(TAG, "finish.run 失败: " + t);
            }
        }

        if (id <= MAX_LOG) {
            Log.i(TAG, "收尾 #" + id + " 用时 " + dt + "ms");
        }
        sLastDone = SystemClock.uptimeMillis();
    }

    /** 收集本次 transition 里所有 change 的 leash：不确定哪条才是画面上的那一层，就全驱动 */
    private static List<Object> pickAllLeashes(Object info) {
        List<Object> out = new java.util.ArrayList<Object>();
        try {
            Object raw = info.getClass().getMethod("getChanges").invoke(info);
            if (!(raw instanceof List)) {
                return out;
            }
            // mode=3 的排最前面，它才是那条 app 任务 leash
            for (int pass = 0; pass < 2; pass++) {
                for (Object ch : (List<?>) raw) {
                    if (ch == null) {
                        continue;
                    }
                    int mode = -1;
                    try {
                        mode = ((Integer) ch.getClass().getMethod("getMode").invoke(ch)).intValue();
                    } catch (Throwable ignored) {
                    }
                    if ((pass == 0) != (mode == 3)) {
                        continue;
                    }
                    Object leash = ch.getClass().getMethod("getLeash").invoke(ch);
                    if (leash != null && !out.contains(leash)) {
                        out.add(leash);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static Object pickLeash(Object info) {
        try {
            Object raw = info.getClass().getMethod("getChanges").invoke(info);
            if (!(raw instanceof List)) {
                return null;
            }
            Object fallback = null;
            for (Object ch : (List<?>) raw) {
                if (ch == null) {
                    continue;
                }
                Object leash = ch.getClass().getMethod("getLeash").invoke(ch);
                if (leash == null) {
                    continue;
                }
                int mode = -1;
                try {
                    mode = ((Integer) ch.getClass().getMethod("getMode").invoke(ch)).intValue();
                } catch (Throwable ignored) {
                }
                if (mode == 3) {
                    return leash;
                }
                if (fallback == null) {
                    fallback = leash;
                }
            }
            return fallback;
        } catch (Throwable t) {
            return null;
        }
    }

    private static RectF readRect(Object anim, String field) {
        if (anim == null) {
            return null;
        }
        Object v = getField(anim, field);
        if (v instanceof RectF) {
            RectF r = (RectF) v;
            if (r.width() > 0 && r.height() > 0) {
                return r;
            }
        }
        return null;
    }

    private static String brief(RectF r) {
        return String.format("[%.0f,%.0f,%.0f,%.0f]", r.left, r.top, r.right, r.bottom);
    }

    private static long dur() {
        return (long) Curves.number("rev.dur", 300f);
    }

    private static boolean setField(Object o, String name, Object val) {
        if (o == null) {
            return false;
        }
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(o, val);
                return true;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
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
}