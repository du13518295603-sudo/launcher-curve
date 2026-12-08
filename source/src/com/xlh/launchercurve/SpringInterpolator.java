package com.xlh.launchercurve;

import android.view.animation.Interpolator;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 阻尼弹簧插值器，按 Apple Spring 模型实现。
 *
 *   ofBounce(duration, bounce)   ω0 = 2π/duration, ζ = 1 - bounce
 *
 * 速度继承：同一资源在 150ms 内重新从 0 起步时，把上一段的退出速度作为初速度代入解析解。
 *
 * v2.4 性能：
 *   - getInterpolation 每帧只读 Curves.snap() 的字段，不再走 HashMap + Float.parseFloat；
 *   - 状态表换成 ConcurrentHashMap，实例缓存自己的 State 引用，去掉每帧的全局 synchronized；
 *   - 过冲上限在快照里算好，热路径无解析。
 */
public final class SpringInterpolator implements Interpolator {

    private static final long INHERIT_WINDOW_NS = 150000000L;   // 150ms
    private static final double INHERIT_CLAMP = 3.0;

    /** 每个资源一条速度状态，跨实例共享（AnimationUtils 每次都会 new 一个新的插值器） */
    private static final ConcurrentHashMap<String, State> sStates = new ConcurrentHashMap<String, State>();

    private static final class State {
        volatile long lastNs;
        volatile float lastOut;
        volatile double vel;      // 归一化输出对真实时间的导数（1/秒）
    }

    private final double mOmega;
    private final double mZeta;
    private final double mDuration;
    private final double mEndValue;
    private final String mKey;
    private volatile State mState;

    public SpringInterpolator(double response, double dampingFraction) {
        this(2.0 * Math.PI / response, clampZeta(dampingFraction), response, null);
    }

    /**
     * @param duration 感知时长（秒），stiffness = (2π/duration)²
     * @param bounce   回弹量 [-1,1]，0 = 临界阻尼
     */
    public static SpringInterpolator ofBounce(double duration, double bounce) {
        double zeta = clampZeta(1.0 - bounce);
        return new SpringInterpolator(2.0 * Math.PI / duration, zeta, duration, null);
    }

    private static double clampZeta(double z) {
        if (z < 0.05) {
            return 0.05;
        }
        if (z > 5.0) {
            return 5.0;
        }
        return z;
    }

    private SpringInterpolator(double omega, double zeta, double durationSec, String key) {
        mOmega = omega;
        mZeta = zeta;
        mDuration = durationSec;
        mKey = key;
        mEndValue = value(durationSec, 0.0);
    }

    /** 绑定资源名，用于速度继承的状态复用 */
    public SpringInterpolator key(String key) {
        if (key == null || key.equals(mKey)) {
            return this;
        }
        return new SpringInterpolator(mOmega, mZeta, mDuration, key);
    }

    public String describe() {
        double k = mOmega * mOmega;
        double c = 2.0 * mZeta * mOmega;
        return String.format(java.util.Locale.US,
                "ω0=%.3f ζ=%.3f k=%.2f c=%.2f T=%.2fs",
                mOmega, mZeta, k, c, mDuration);
    }

    // ---------------- 解析解 ----------------

    private double value(double t, double v0) {
        if (t <= 0.0) {
            return 0.0;
        }
        if (mZeta > 1.0) {
            double s = Math.sqrt(mZeta * mZeta - 1.0);
            double l1 = mOmega * (mZeta + s);
            double l2 = mOmega * (mZeta - s);
            // A + B = 1, -(l1·A + l2·B) = v0
            double denom = l1 - l2;
            double a = (v0 + l2) / denom;
            double b = 1.0 - a;
            return 1.0 - a * Math.exp(-l1 * t) - b * Math.exp(-l2 * t);
        }
        if (mZeta >= 0.9999) {
            return 1.0 - Math.exp(-mOmega * t) * (1.0 + (mOmega - v0) * t);
        }
        double wd = mOmega * Math.sqrt(1.0 - mZeta * mZeta);
        double a = mZeta * mOmega;
        return 1.0 - Math.exp(-a * t)
                * (Math.cos(wd * t) + ((a - v0) / wd) * Math.sin(wd * t));
    }

    // ---------------- 速度继承 ----------------

    private State state() {
        State st = mState;
        if (st != null) {
            return st;
        }
        if (mKey == null) {
            return null;
        }
        st = sStates.get(mKey);
        if (st == null) {
            State fresh = new State();
            State prev = sStates.putIfAbsent(mKey, fresh);
            st = (prev != null) ? prev : fresh;
        }
        mState = st;
        return st;
    }

    private double pickInitialVelocity(Curves.Snap s) {
        if (mKey == null || !s.inherit) {
            return 0.0;
        }
        State st = state();
        if (st == null) {
            return 0.0;
        }
        long now = System.nanoTime();
        if (now - st.lastNs > INHERIT_WINDOW_NS) {
            return 0.0;
        }
        double v = st.vel * s.inheritGain * mDuration;
        if (v > INHERIT_CLAMP) {
            v = INHERIT_CLAMP;
        }
        if (v < -INHERIT_CLAMP) {
            v = -INHERIT_CLAMP;
        }
        return v;
    }

    private void remember(double out) {
        State st = state();
        if (st == null) {
            return;
        }
        long now = System.nanoTime();
        long prevNs = st.lastNs;
        if (prevNs != 0L) {
            double dt = (now - prevNs) / 1e9;
            if (dt > 0.004 && dt < 0.25) {
                double v = (out - st.lastOut) / dt;
                // 一阶低通，避免单帧噪声
                st.vel = st.vel * 0.4 + v * 0.6;
            }
        }
        st.lastOut = (float) out;
        st.lastNs = now;
    }

    @Override
    public float getInterpolation(float input) {
        final Curves.Snap s = Curves.snap();

        if (input <= 0f) {
            double v0 = pickInitialVelocity(s);
            if (v0 != 0.0) {
                remember(0.0);
            }
            return 0f;
        }
        if (input >= 1f) {
            remember(1.0);
            return 1f;
        }

        double v0 = 0.0;
        if (input < 0.08f) {
            // 起步阶段才允许继承，避免中途反复叠加
            v0 = pickInitialVelocity(s);
        }
        double v = value(input * mDuration, v0);
        if (mEndValue > 1e-6) {
            v = v / mEndValue;
        }
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return input;
        }
        // 过冲上限：打开应用类资源一律钳到 1.0，否则从图标放大到全屏时会冲过头
        double cap;
        if (mKey != null && (mKey.startsWith("app_open") || mKey.startsWith("open"))) {
            cap = 1.0;
        } else {
            cap = s.overshootMax;
        }
        if (v > cap) {
            v = cap;
        }
        if (v < -cap) {
            v = -cap;
        }
        remember(v);
        return (float) v;
    }
}