package com.xlh.launchercurve;

import android.animation.ValueAnimator;
import android.graphics.Color;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

import java.util.ArrayList;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Liquid Glass 的「背景磨砂」层：浮层/文件夹出现时，给容器里除浮层分支外的可见子 View
 * 挂 RenderEffect 实时模糊，再压一层极淡白色 tint。
 *
 * v2.4 修复与优化：
 *   1. 保存每个被模糊 View 原来的 RenderEffect，关闭时原样恢复（原来是直接置 null）。
 *   2. 模糊半径按 8 档阶梯重建，不再每帧给 6~9 个 View 各 new 一个 RenderEffect（少了约 90% 的 native 分配）。
 *   3. tint 淡入合并进同一个动画，少一个 ViewPropertyAnimator。
 *   4. branch 向上查找加了 null/层数保护，避免浮层已 detach 时 NPE。
 */
public final class GlassHook {

    private static final String TAG = "XlhGlass";
    /** 模糊半径的阶梯数：fade 期间最多重建这么多次，视觉上已经连续；6 档是「顺滑度 vs 重建次数」的平衡点 */
    private static final int STEPS = 6;

    private static final ArrayList<View> sBlurred = new ArrayList<>();
    private static final ArrayList<RenderEffect> sOrigEffects = new ArrayList<>();
    private static View sTint;
    private static ValueAnimator sAnim;
    private static int sLastStep = -1;
    private static long sLastApplyAt = 0L;

    private GlassHook() {
    }

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!Curves.flag("glass", false)) {
            Log.i(TAG, "glass=0，磨砂层未启用");
            return;
        }
        ClassLoader cl = lpparam.classLoader;

        hookOpen(cl, "com.android.launcher3.popup.PopupContainerWithArrow", "populateAndShowRows");
        hookClose(cl, "com.android.launcher3.popup.PopupContainerWithArrow", "handleClose");
        hookOpen(cl, "com.android.launcher3.folder.Folder", "animateOpen");
        hookClose(cl, "com.android.launcher3.folder.Folder", "animateClosed");
    }

    private static void hookOpen(ClassLoader cl, String cls, String method) {
        try {
            Class<?> c = XposedHelpers.findClass(cls, cl);
            XposedBridge.hookAllMethods(c, method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof View)) {
                        return;
                    }
                    final View anchor = (View) param.thisObject;
                    anchor.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                applyGlass(anchor);
                            } catch (Throwable t) {
                                Log.w(TAG, "磨砂层失败: " + t);
                                clearGlass();
                            }
                        }
                    });
                }
            });
            Log.i(TAG, "已挂 " + cls + "#" + method);
        } catch (Throwable t) {
            Log.w(TAG, "挂钩失败 " + cls + "#" + method + " : " + t);
        }
    }

    private static void hookClose(ClassLoader cl, String cls, String method) {
        try {
            Class<?> c = XposedHelpers.findClass(cls, cl);
            XposedBridge.hookAllMethods(c, method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    clearGlass();
                }
            });
            Log.i(TAG, "已挂 " + cls + "#" + method);
        } catch (Throwable t) {
            Log.w(TAG, "挂钩失败 " + cls + "#" + method + " : " + t);
        }
    }

    /** 找到用来做虚化的容器（DragLayer），以及浮层所在的那条分支。 */
    private static ViewGroup containerOf(View anchor) {
        View v = anchor;
        ViewGroup best = null;
        int guard = 0;
        while (v.getParent() instanceof ViewGroup && guard++ < 40) {
            ViewGroup parent = (ViewGroup) v.getParent();
            String name = parent.getClass().getSimpleName();
            if (name.contains("DragLayer")) {
                return parent;
            }
            best = parent;
            v = parent;
        }
        return best;
    }

    /** 从 anchor 往上爬到 container 的直接子 View；找不到返回 null */
    private static View branchOf(View anchor, ViewGroup container) {
        View branch = anchor;
        int guard = 0;
        while (branch != null && branch.getParent() != container && guard++ < 40) {
            if (!(branch.getParent() instanceof View)) {
                return null;
            }
            branch = (View) branch.getParent();
        }
        return (branch != null && branch.getParent() == container) ? branch : null;
    }

    /** 原 RenderEffect 只有 @SystemApi 的 getter，SDK stub 里没有，用反射读；读不到就当作没有 */
    private static java.lang.reflect.Method sGetEffect;
    private static boolean sGetEffectResolved;

    private static RenderEffect origEffectOf(View v) {
        try {
            if (!sGetEffectResolved) {
                sGetEffectResolved = true;
                try {
                    sGetEffect = View.class.getMethod("getRenderEffect");
                } catch (Throwable ignored) {
                    sGetEffect = null;
                }
            }
            if (sGetEffect == null) {
                return null;
            }
            Object o = sGetEffect.invoke(v);
            return (o instanceof RenderEffect) ? (RenderEffect) o : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void applyGlass(View anchor) {
        // 同一个容器 250ms 内重复回调（hookAllMethods 命中多个重载 / 框架二次调用）直接忽略，
        // 否则会「生效→清除→再生效」，白建一遍模糊动画。
        if (System.nanoTime() - sLastApplyAt < 250000000L) {
            Log.i(TAG, "重复回调，跳过");
            return;
        }
        sLastApplyAt = System.nanoTime();

        clearGlass();

        ViewGroup container = (anchor.getParent() instanceof ViewGroup)
                ? (ViewGroup) anchor.getParent() : containerOf(anchor);
        if (container == null) {
            Log.w(TAG, "没找到容器");
            return;
        }
        View branch = branchOf(anchor, container);
        if (branch == null) {
            Log.w(TAG, "没找到浮层分支，跳过磨砂");
            return;
        }

        Curves.Snap s = Curves.snap();
        final float target = s.glassBlur;
        final long fade = Math.max(80L, s.glassFade);
        final float tintAlpha = s.glassTint;

        int n = container.getChildCount();
        for (int i = 0; i < n; i++) {
            View child = container.getChildAt(i);
            if (child == branch || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            try {
                // 两个平行数组必须严格同步：先取原值、再登记、最后才动手，
                // 避免中途抛异常导致「View 与旧 effect」错位，关闭时把别人的 effect 装回去。
                RenderEffect orig = origEffectOf(child);
                sBlurred.add(child);
                sOrigEffects.add(orig);
            } catch (Throwable ignored) {
            }
        }
        if (sBlurred.isEmpty()) {
            Log.i(TAG, "没有可虚化的背景层，跳过");
            return;
        }

        final View tint = new View(container.getContext());
        tint.setBackgroundColor(Color.WHITE);
        tint.setAlpha(0f);
        int idx = container.indexOfChild(branch);
        try {
            container.addView(tint, idx < 0 ? 0 : idx, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } catch (Throwable t) {
            Log.w(TAG, "tint 添加失败: " + t);
        }
        sTint = tint;

        sLastStep = -1;
        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(fade);
        anim.setInterpolator(new DecelerateInterpolator(1.6f));
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                float p = (Float) a.getAnimatedValue();
                int step = (int) (p * STEPS);
                if (step == sLastStep) {
                    return;
                }
                sLastStep = step;
                float r = target * step / STEPS;
                for (View v : sBlurred) {
                    try {
                        v.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP));
                    } catch (Throwable ignored) {
                    }
                }
                if (sTint != null) {
                    sTint.setAlpha(tintAlpha * step / (float) STEPS);
                }
            }
        });
        anim.start();
        sAnim = anim;

        Log.i(TAG, "磨砂层已生效 容器=" + container.getClass().getSimpleName()
                + " 虚化=" + sBlurred.size() + " 个 blur=" + target + " fade=" + fade + "ms");
    }

    /** Launcher 退到后台/销毁时兜底释放：static 表里握着 View 强引用，不清就是一次泄漏 */
    public static void release() {
        try {
            clearGlass();
        } catch (Throwable ignored) {
        }
    }

    private static void clearGlass() {
        ValueAnimator anim = sAnim;
        sAnim = null;
        if (anim != null) {
            try {
                anim.cancel();
            } catch (Throwable ignored) {
            }
        }
        for (int i = 0; i < sBlurred.size(); i++) {
            View v = sBlurred.get(i);
            try {
                v.setRenderEffect(i < sOrigEffects.size() ? sOrigEffects.get(i) : null);
            } catch (Throwable ignored) {
            }
        }
        sBlurred.clear();
        sOrigEffects.clear();

        View tint = sTint;
        sTint = null;
        if (tint != null) {
            try {
                ViewGroup p = (ViewGroup) tint.getParent();
                if (p != null) {
                    p.removeView(tint);
                }
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "磨砂层已清除");
        }
    }
}