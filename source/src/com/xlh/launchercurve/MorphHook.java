package com.xlh.launchercurve;

import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.lang.reflect.Method;
import java.util.HashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 「卡片逐渐展开成窗口」的桌面侧视觉复刻（实验，默认关）。
 *
 * 真正的窗口几何由系统 RemoteAnimation + SurfaceControl 完成，模块层不碰。
 * 这里只是在图标位置叠一张卡片做视觉展开。
 *
 * v2.4：
 *   - getIcon 的 Method 按 Class 缓存，不再每次点击反射查找；
 *   - 参数改读 Curves.snap()；
 *   - 尺寸变化小于 2px 时不重新 setLayoutParams，减少展开期间的布局次数。
 */
public final class MorphHook {

    private static final String TAG = "XlhMorph";
    private static final HashMap<Class<?>, Method> sIconMethods = new HashMap<Class<?>, Method>();

    private MorphHook() {
    }

    public static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!Curves.flag("morph", false)) {
            Log.i(TAG, "morph=0，卡片展开未启用");
            return;
        }
        try {
            Class<?> c = XposedHelpers.findClass("com.android.launcher3.touch.ItemClickHandler",
                    lpparam.classLoader);
            XposedBridge.hookAllMethods(c, "startAppShortcutOrInfoActivity", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (Curves.snap().reduceMotion) {
                            return;
                        }
                        if (!(param.args[0] instanceof View)) {
                            return;
                        }
                        play((View) param.args[0]);
                    } catch (Throwable t) {
                        Log.w(TAG, "展开异常: " + t);
                    }
                }
            });
            Log.i(TAG, "已挂 ItemClickHandler#startAppShortcutOrInfoActivity");
        } catch (Throwable t) {
            Log.w(TAG, "挂钩失败: " + t);
        }
    }

    private static Drawable iconOf(View v) {
        try {
            Class<?> c = v.getClass();
            Method m = sIconMethods.get(c);
            if (m == null) {
                m = c.getMethod("getIcon");
                m.setAccessible(true);
                sIconMethods.put(c, m);
            }
            Object o = m.invoke(v);
            if (o instanceof Drawable) {
                return (Drawable) o;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void play(final View icon) {
        final View root = icon.getRootView();
        if (!(root instanceof ViewGroup)) {
            return;
        }
        final ViewGroup container = (ViewGroup) root;
        final int rootW = container.getWidth();
        final int rootH = container.getHeight();
        if (rootW <= 0 || rootH <= 0) {
            return;
        }

        int[] loc = new int[2];
        icon.getLocationOnScreen(loc);
        final int l = loc[0];
        final int t = loc[1];
        final int w = icon.getWidth();
        final int h = icon.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }

        final float startRadius = Math.min(w, h) / 2f;
        float density = icon.getResources().getDisplayMetrics().density;
        Curves.Snap s = Curves.snap();
        final float endRadius = Curves.number("morph.radius", 26f) * density;

        final GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(startRadius);

        final FrameLayout card = new FrameLayout(icon.getContext());
        card.setBackground(bg);

        final ImageView iv = new ImageView(icon.getContext());
        Drawable d = iconOf(icon);
        if (d != null) {
            iv.setImageDrawable(d);
        }
        card.addView(iv, new FrameLayout.LayoutParams(w, h, Gravity.CENTER));
        card.setAlpha(0.98f);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        container.addView(card, lp);
        card.setX(l);
        card.setY(t);

        final double durSec = Curves.number("morph.dur", 0.42f);
        Interpolator ip = SpringInterpolator.ofBounce(
                durSec, Curves.number("morph.bounce", 0.10f));
        long dur = (long) (durSec * 1000f);

        android.animation.ValueAnimator anim =
                android.animation.ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(dur);
        anim.setInterpolator(ip);
        anim.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            private int lastW = w;
            private int lastH = h;

            @Override
            public void onAnimationUpdate(android.animation.ValueAnimator a) {
                float p = (Float) a.getAnimatedValue();
                float px = Math.max(0f, Math.min(1f, p));
                int cw = (int) (w + (rootW - w) * px);
                int ch = (int) (h + (rootH - h) * px);
                if (Math.abs(cw - lastW) >= 2 || Math.abs(ch - lastH) >= 2) {
                    ViewGroup.LayoutParams p2 = card.getLayoutParams();
                    p2.width = cw;
                    p2.height = ch;
                    card.setLayoutParams(p2);
                    lastW = cw;
                    lastH = ch;
                }
                card.setX(l * (1f - px));
                card.setY(t * (1f - px));
                bg.setCornerRadius(startRadius + (endRadius - startRadius) * px);

                // 图标前段放大、随后淡出
                float iconAlpha = px < 0.45f ? 1f : Math.max(0f, 1f - (px - 0.45f) / 0.35f);
                iv.setAlpha(iconAlpha);
                // 卡片后段整体淡出，交还给系统窗口
                card.setAlpha(px > 0.72f ? Math.max(0f, 1f - (px - 0.72f) / 0.28f) * 0.98f : 0.98f);
            }
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator a) {
                try {
                    container.removeView(card);
                } catch (Throwable ignored) {
                }
            }
        });
        anim.start();
    }
}