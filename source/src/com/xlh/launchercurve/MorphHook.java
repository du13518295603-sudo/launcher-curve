package com.xlh.launchercurve;

import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.util.Log;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 「卡片逐渐展开成窗口」的桌面侧视觉复刻（实验，默认关）。
 *
 * 说明：真正的窗口几何（窗口矩形、圆角、内容交叉淡入）由系统 RemoteAnimation +
 * SurfaceControl 变换完成，属于系统私有实现，模块层改它风险极高（黑屏/花屏）。
 * 这里做的是视觉层：点击图标瞬间在原位置叠一张「图标卡片」，
 * 按规范做几何插值展开到全屏 —— 位置、尺寸、圆角同步插值，图标随之放大淡出，
 * 卡片最后淡掉，露出系统已经就位的窗口。
 *
 * 参数（conf）：
 *   morph=0|1            开关
 *   morph.dur=0.42       主转场时长（规范 0.30–0.45）
 *   morph.bounce=0.10    回弹量（dampingFraction 0.90）
 *   morph.radius=26      终点圆角 dp
 */
public final class MorphHook {

    private static final String TAG = "XlhMorph";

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
                        if (Curves.reduceMotion()) {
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
            Method m = v.getClass().getMethod("getIcon");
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

        Interpolator ip = SpringInterpolator.ofBounce(
                Curves.number("morph.dur", 0.42f), Curves.number("morph.bounce", 0.10f));
        long dur = (long) (Curves.number("morph.dur", 0.42f) * 1000f);

        android.animation.ValueAnimator anim =
                android.animation.ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(dur);
        anim.setInterpolator(ip);
        anim.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(android.animation.ValueAnimator a) {
                float p = (Float) a.getAnimatedValue();
                float px = Math.max(0f, Math.min(1f, p));
                int cw = (int) (w + (rootW - w) * px);
                int ch = (int) (h + (rootH - h) * px);
                ViewGroup.LayoutParams p2 = card.getLayoutParams();
                if (p2.width != cw || p2.height != ch) {
                    p2.width = cw;
                    p2.height = ch;
                    card.setLayoutParams(p2);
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