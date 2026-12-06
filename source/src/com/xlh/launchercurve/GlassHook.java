package com.xlh.launchercurve;

import android.animation.ValueAnimator;
import android.graphics.Color;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.util.ArrayList;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Liquid Glass 的「背景磨砂」层。
 *
 * 早期做法是截图 + 模糊贴图，但在 Launcher 上不可行：
 * root.draw(software canvas) 会撞上 "Software rendering doesn't support hardware bitmaps"
 * （图标/壁纸是 hardware bitmap）。PixelCopy 又有时序问题（回调时浮层已出现）。
 *
 * 现在的做法是实打实的实时模糊：浮层出现时，给浮层所在容器（DragLayer）里
 * 「除浮层分支之外的所有同级子 View」挂 RenderEffect.createBlurEffect，
 * 再压一层极淡的白色 tint 做磨砂质感；关闭时逐个撤销。
 * 好处：不要截图、不要时序、内容还是活的（翻页/时钟走动都是实时模糊）。
 */
public final class GlassHook {

    private static final String TAG = "XlhGlass";

    private static final ArrayList<View> sBlurred = new ArrayList<>();
    private static View sTint;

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
                    final View anchor = (View) param.thisObject;
                    anchor.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                applyGlass(anchor);
                            } catch (Throwable t) {
                                Log.w(TAG, "磨砂层失败: " + t);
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
        while (v.getParent() instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) v.getParent();
            String name = parent.getClass().getSimpleName();
            if (name.contains("DragLayer")) {
                return parent;
            }
            best = parent;
            v = parent;
            if (!(parent.getParent() instanceof ViewGroup)) {
                break;
            }
        }
        return best;
    }

    private static void applyGlass(View anchor) {
        clearGlass();

        ViewGroup container = anchor.getParent() instanceof ViewGroup
                ? (ViewGroup) anchor.getParent() : containerOf(anchor);
        if (container == null) {
            Log.w(TAG, "没找到容器");
            return;
        }
        View branch = anchor;
        while (branch.getParent() != container) {
            branch = (View) branch.getParent();
        }

        final float target = Curves.number("glass.blur", 28f);
        long fade = (long) Curves.number("glass.fade", 360f);
        int n = container.getChildCount();
        for (int i = 0; i < n; i++) {
            View child = container.getChildAt(i);
            if (child == branch || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            try {
                child.setRenderEffect(RenderEffect.createBlurEffect(0.01f, 0.01f, Shader.TileMode.CLAMP));
                sBlurred.add(child);
            } catch (Throwable ignored) {
            }
        }

        float tintAlpha = Curves.number("glass.tint", 0.06f);
        View tint = new View(container.getContext());
        tint.setBackgroundColor(Color.WHITE);
        tint.setAlpha(0f);
        int idx = container.indexOfChild(branch);
        container.addView(tint, idx < 0 ? 0 : idx, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        sTint = tint;
        tint.animate().alpha(tintAlpha).setDuration(fade).start();

        // 模糊半径缓慢渲染：0 → target 逐帧重建 RenderEffect
        ValueAnimator anim = ValueAnimator.ofFloat(0f, target);
        anim.setDuration(fade);
        anim.setInterpolator(null);
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                float r = (Float) a.getAnimatedValue();
                for (View v : sBlurred) {
                    try {
                        v.setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP));
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
        anim.start();
        sAnim = anim;

        Log.i(TAG, "磨砂层已生效 容器=" + container.getClass().getSimpleName()
                + " 虚化=" + sBlurred.size() + " 个 blur=" + target + " fade=" + fade + "ms");
    }

    private static ValueAnimator sAnim;

    private static void clearGlass() {
        ValueAnimator anim = sAnim;
        sAnim = null;
        if (anim != null) {
            try {
                anim.cancel();
            } catch (Throwable ignored) {
            }
        }
        for (View v : sBlurred) {
            try {
                v.setRenderEffect(null);
            } catch (Throwable ignored) {
            }
        }
        sBlurred.clear();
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
