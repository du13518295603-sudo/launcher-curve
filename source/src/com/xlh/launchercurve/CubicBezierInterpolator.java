package com.xlh.launchercurve;

import android.view.animation.Interpolator;

/**
 * 自实现的 cubic-bezier 插值器，避免依赖 PathInterpolator（API 21+ 才有，且这里需要允许 y 越界做回弹）。
 * 输入输出都是 0..1 的时间进度，y 允许略大于 1 形成轻微 overshoot。
 */
public final class CubicBezierInterpolator implements Interpolator {

    private final float x1, y1, x2, y2;

    public CubicBezierInterpolator(float x1, float y1, float x2, float y2) {
        this.x1 = x1;
        this.y1 = y1;
        this.x2 = x2;
        this.y2 = y2;
    }

    @Override
    public float getInterpolation(float t) {
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;

        // 二分求 x(u) = t 的 u，再取 y(u)
        float lo = 0f, hi = 1f, u = t;
        for (int i = 0; i < 20; i++) {
            u = (lo + hi) * 0.5f;
            float x = bezier(u, x1, x2);
            if (x < t) {
                lo = u;
            } else {
                hi = u;
            }
        }
        float y = bezier(u, y1, y2);
        if (Float.isNaN(y) || Float.isInfinite(y)) return t;
        return y;
    }

    private static float bezier(float u, float c1, float c2) {
        float v = 1f - u;
        return 3f * v * v * u * c1 + 3f * v * u * u * c2 + u * u * u;
    }
}