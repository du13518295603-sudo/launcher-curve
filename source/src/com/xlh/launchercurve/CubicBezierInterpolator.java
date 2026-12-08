package com.xlh.launchercurve;

import android.view.animation.Interpolator;

/**
 * 自实现的 cubic-bezier 插值器（y 允许 >1 做轻微回弹）。
 *
 * v2.4：原来是每帧 20 次二分求解 x(u)=t，现在构造时把曲线采样成 129 点查找表，
 * 运行期只在表上二分（log2 129 ≈ 7 次比较）+ 一次线性插值，精度 ~0.0005 足够视觉使用。
 */
public final class CubicBezierInterpolator implements Interpolator {

    private static final int SEG = 128;

    private final float x1, y1, x2, y2;
    private final float[] mXS = new float[SEG + 1];
    private final float[] mYS = new float[SEG + 1];

    public CubicBezierInterpolator(float x1, float y1, float x2, float y2) {
        this.x1 = x1;
        this.y1 = y1;
        this.x2 = x2;
        this.y2 = y2;
        for (int i = 0; i <= SEG; i++) {
            float u = (float) i / SEG;
            mXS[i] = bezier(u, x1, x2);
            mYS[i] = bezier(u, y1, y2);
        }
    }

    @Override
    public float getInterpolation(float t) {
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;

        // 在单调递增的 mXS 上找到 t 所在的区间
        int lo = 0;
        int hi = SEG;
        while (hi - lo > 1) {
            int mid = (lo + hi) >>> 1;
            if (mXS[mid] <= t) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        float xa = mXS[lo];
        float xb = mXS[hi];
        float d = xb - xa;
        float f = (d > 1e-6f) ? (t - xa) / d : 0f;
        float ya = mYS[lo];
        float yb = mYS[hi];
        float y = ya + (yb - ya) * f;
        if (Float.isNaN(y) || Float.isInfinite(y)) return t;
        return y;
    }

    private static float bezier(float u, float c1, float c2) {
        float v = 1f - u;
        return 3f * v * v * u * c1 + 3f * v * u * u * c2 + u * u * u;
    }
}