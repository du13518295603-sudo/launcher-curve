package com.xlh.launchercurve;

import android.app.Application;
import android.provider.Settings;
import android.view.animation.Interpolator;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * 场景 → 曲线 映射表（v2，对齐《iOS 26 动画曲线规范》）。
 *
 * 配置文件 /data/local/tmp/launcher_anim.conf，key=value 一行一条，带 1 秒缓存：
 *   preset=ios26            预设档
 *   tilt=1                  陀螺仪视差总开关
 *   tilt.px=8               视差平移上限（dp），规范取值 ±8pt
 *   tilt.deg=0              叠加 3D 倾斜角度上限（度），0=只平移不转
 *   reduce=auto|1|0         减弱动态效果：auto 跟随系统动画时长倍率
 *   duration.scale=1.0      全局动画时长缩放（≠1 才挂 ValueAnimator.setDuration）
 *   open.dur=0.55           打开应用主轴弹簧的感知时长
 *   open.bounce=0.0         打开应用主轴弹簧的回弹量，0=临界阻尼
 *   snappy.dur=0.50         轻量弹出/按钮弹簧时长
 *   snappy.bounce=0.15      snappy 基础 bounce
 *   curve.fast_out_slow_in=spring:0.30,0.85     单条资源覆盖
 *   curve.app_open_x=bezier:0.18,1,0.04,1
 *
 * 兼容旧写法：文件第一行只有一个词时，当作 preset。
 */
public final class Curves {

    private static final String CONF_PATH = "/data/local/tmp/launcher_anim.conf";
    private static final long CACHE_MS = 1000L;

    // ---- Core Animation 官方定值（第二部分·六） ----
    private static final Interpolator BEZIER_EASE_IN =
            new CubicBezierInterpolator(0.42f, 0.0f, 1.0f, 1.0f);
    private static final Interpolator BEZIER_EASE_OUT =
            new CubicBezierInterpolator(0.0f, 0.0f, 0.58f, 1.0f);
    private static final Interpolator BEZIER_EASE_IN_EASE_OUT =
            new CubicBezierInterpolator(0.42f, 0.0f, 0.58f, 1.0f);
    private static final Interpolator BEZIER_CA_DEFAULT =
            new CubicBezierInterpolator(0.25f, 0.1f, 0.25f, 1.0f);
    /** 非官方公开曲线，社区实测，用于手势松手回位 */
    private static final Interpolator BEZIER_FAST_LINEAR_SLOW_EASE_IN =
            new CubicBezierInterpolator(0.18f, 1.0f, 0.04f, 1.0f);

    private static Map<String, String> sConf = new HashMap<String, String>();
    private static long sReadAt = 0L;

    private Curves() {
    }

    // ---------------- 配置读取 ----------------

    public static synchronized Map<String, String> conf() {
        long now = System.nanoTime() / 1000000L;
        if (sReadAt != 0L && now - sReadAt < CACHE_MS) {
            return sConf;
        }
        sReadAt = now;

        HashMap<String, String> map = new HashMap<String, String>();
        File f = new File(CONF_PATH);
        if (f.exists() && f.canRead()) {
            BufferedReader r = null;
            try {
                r = new BufferedReader(new FileReader(f));
                String line;
                boolean firstTokenUsed = false;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.length() == 0 || line.startsWith("#")) {
                        continue;
                    }
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        map.put(line.substring(0, eq).trim().toLowerCase(),
                                line.substring(eq + 1).trim().toLowerCase());
                        firstTokenUsed = true;
                    } else if (!firstTokenUsed) {
                        map.put("preset", line.toLowerCase());
                        firstTokenUsed = true;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (r != null) {
                    try {
                        r.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        sConf = map;
        return map;
    }

    public static String preset() {
        String p = conf().get("preset");
        return (p == null || p.length() == 0) ? "ios26" : p;
    }

    public static boolean flag(String key, boolean def) {
        String v = conf().get(key);
        if (v == null) {
            return def;
        }
        return "1".equals(v) || "on".equals(v) || "true".equals(v) || "yes".equals(v);
    }

    public static float number(String key, float def) {
        String v = conf().get(key);
        if (v == null) {
            return def;
        }
        try {
            return Float.parseFloat(v);
        } catch (Throwable t) {
            return def;
        }
    }

    public static boolean tiltEnabled() {
        return flag("tilt", false);
    }

    public static float tiltMaxPx() {
        return number("tilt.px", 8f);
    }

    public static float tiltMaxDeg() {
        return number("tilt.deg", 0f);
    }

    public static float durationScale() {
        float s = number("duration.scale", 1f);
        return (s <= 0f) ? 1f : s;
    }

    /** 按时长分档开关：duration=1 开启；duration.scale≠1 也视为开启（兼容旧配置） */
    public static boolean durationEnabled() {
        return flag("duration", false) || Math.abs(durationScale() - 1f) > 0.001f;
    }

    /**
     * 某个场景的时长系数。
     * Launcher3 被 R8 混淆过，类名是单字母，按类名分档不可靠；
     * 按动画的原始毫秒值分档才是稳定的（100/150/200/250/300 这些常量不会变）。
     * 优先级：dur.<毫秒> → dur.tier.short/long → dur.default → duration.scale
     */
    public static float durationMul(long rawMs, String scene) {
        String exact = "dur." + rawMs;
        if (conf().containsKey(exact)) {
            return number(exact, 1f);
        }
        float threshold = number("dur.short.max", 200f);
        String tier = (rawMs <= threshold) ? "dur.tier.short" : "dur.tier.long";
        if (conf().containsKey(tier)) {
            return number(tier, 1f);
        }
        if (conf().containsKey("dur.default")) {
            return number("dur.default", 1f);
        }
        return durationScale();
    }

    /** 打断继承：新动画沿用上一段的退出速度 */
    public static boolean inheritEnabled() {
        return flag("inherit", true);
    }

    public static double inheritGain() {
        return number("inherit.gain", 0.5f);
    }

    // ---------------- 弹簧参数 ----------------

    public static double openDur() {
        // 规范 4.1：启动类主转场 0.30–0.45s，不建议超过 0.5s，这里做上限保护
        double d = number("open.dur", 0.55f);
        if (d > 0.6) {
            d = 0.6;
        }
        if (d < 0.2) {
            d = 0.2;
        }
        return d;
    }

    public static double openBounce() {
        double b = number("open.bounce", 0.0f);
        if (b < 0) {
            b = 0;
        }
        if (b > 0.3) {
            b = 0.3;
        }
        return b;
    }

    public static double snappyDur() {
        return number("snappy.dur", 0.50f);
    }

    public static double snappyBounce() {
        return number("snappy.bounce", 0.15f);
    }

    private static Application app() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentApplication");
            Object o = m.invoke(null);
            if (o instanceof Application) {
                return (Application) o;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 系统里开了"移除动画"（无障碍）会把两个 scale 置 0，此时动画时长本来就是 0，
     * 再换曲线没有意义，直接不干预 —— 等价于 iOS 的"减弱动态效果"降级到最朴素状态。
     */
    public static boolean reduceMotion() {
        String r = conf().get("reduce");
        if ("1".equals(r) || "on".equals(r) || "true".equals(r)) {
            return true;
        }
        if ("0".equals(r) || "off".equals(r) || "false".equals(r)) {
            return false;
        }
        Application a = app();
        if (a == null) {
            return false;
        }
        try {
            float anim = Settings.Global.getFloat(a.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            float trans = Settings.Global.getFloat(a.getContentResolver(),
                    Settings.Global.TRANSITION_ANIMATION_SCALE, 1f);
            return anim == 0f || trans == 0f;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------- 曲线分配 ----------------

    /**
     * @param resName 形如 com.android.launcher3:interpolator/app_open_x
     * @return 替换用的插值器；null 表示不干预
     */
    public static Interpolator forResource(String resName) {
        if (resName == null) {
            return null;
        }
        String entry = resName;
        int slash = resName.indexOf('/');
        if (slash >= 0 && slash + 1 < resName.length()) {
            entry = resName.substring(slash + 1);
        }
        if (entry.length() == 0) {
            return null;
        }

        String preset = preset();
        if ("off".equals(preset) || "default".equals(preset)) {
            return null;
        }

        // 单条覆盖优先
        Interpolator ov = parse(conf().get("curve." + entry));
        if (ov != null) {
            return bindKey(ov, entry);
        }
        return bindKey(build(preset, entry), entry);
    }

    /** 弹簧需要知道自己是哪条资源，才能做跨实例的速度继承 */
    private static Interpolator bindKey(Interpolator ip, String entry) {
        if (ip instanceof SpringInterpolator) {
            return ((SpringInterpolator) ip).key(entry);
        }
        return ip;
    }

    private static Interpolator parse(String spec) {
        if (spec == null || spec.length() == 0) {
            return null;
        }
        try {
            if (spec.startsWith("spring:")) {
                String[] a = spec.substring(7).split(",");
                double dur = Double.parseDouble(a[0].trim());
                double bounce = a.length > 1 ? Double.parseDouble(a[1].trim()) : 0.0;
                return SpringInterpolator.ofBounce(dur, bounce);
            }
            if (spec.startsWith("bezier:")) {
                String[] a = spec.substring(7).split(",");
                return new CubicBezierInterpolator(f(a[0]), f(a[1]), f(a[2]), f(a[3]));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static float f(String s) {
        return Float.parseFloat(s.trim());
    }

    private static SpringInterpolator springB(double duration, double bounce) {
        return SpringInterpolator.ofBounce(duration, bounce);
    }

    private static CubicBezierInterpolator bezier(float x1, float y1, float x2, float y2) {
        return new CubicBezierInterpolator(x1, y1, x2, y2);
    }

    /**
     * 桌面实际加载的插值器（logcat 实测）及归属场景：
     *   app_open_x                                    打开应用的横向位移
     *   emphasized_interpolator                       本 ROM 的打开应用主曲线
     *   three_point_fast_out_extra_slow_in            AOSP 13 原版主曲线（兼容）
     *   fast_out_slow_in                              轻量弹出/短距离
     *   linear_out_slow_in                            收起、归位、淡出
     *   fast_out_linear_in                            快速起步后线性
     *   linear_interpolator                           纯 alpha 用，不碰
     */
    private static Interpolator build(String preset, String entry) {
        boolean open = "app_open_x".equals(entry)
                || "emphasized_interpolator".equals(entry)
                || "three_point_fast_out_extra_slow_in".equals(entry);
        boolean snappy = "fast_out_slow_in".equals(entry);
        boolean settle = "linear_out_slow_in".equals(entry);
        boolean decel = "fast_out_linear_in".equals(entry);
        if (!open && !snappy && !settle && !decel) {
            return null;
        }

        // 规范 12.2：开启减弱动态效果时收紧弹簧、去掉回弹、尽量退化成缓出
        if (reduceMotion()) {
            return BEZIER_EASE_OUT;
        }

        if ("ios26".equals(preset)) {
            // 场景分配直接照规范第四部分表：
            //   打开应用/页面切换 → Animation.default（临界阻尼，无回弹）
            //   轻量弹出/按钮点按 → snappy（bounce 0.15）
            //   归位/收起       → easeOut
            //   手势松手回位     → fastLinearToSlowEaseIn
            if (open) {
                return springB(openDur(), openBounce());
            }
            if (snappy) {
                return springB(snappyDur(), snappyBounce());
            }
            if (settle) {
                return BEZIER_EASE_OUT;
            }
            return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
        }

        if ("zoom".equals(preset)) {
            // 《App 打开·卡片展开成窗口》主转场：response 0.40 / dampingFraction 0.90（bounce 0.10）
            // 按下反馈用更短更硬的弹簧，交叉淡入走 easeOut
            if (open) {
                return springB(0.40, 0.10);
            }
            if (snappy) {
                return springB(0.18, 0.12);
            }
            if (settle) {
                return BEZIER_EASE_OUT;
            }
            return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
        }

        if ("ios26-live".equals(preset)) {
            // 更"活"一点的变体：打开用 Spring() 基础档 0.5 / dampingFraction 0.825（bounce 0.175）
            if (open) {
                return springB(0.50, 0.175);
            }
            if (snappy) {
                return springB(0.50, 0.15);
            }
            if (settle) {
                return BEZIER_EASE_OUT;
            }
            return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
        }

        if ("liquid".equals(preset)) {
            // Liquid Glass 材质形变：response 0.45 / dampingFraction 0.86 → bounce 0.14
            if (open || snappy || settle) {
                return springB(0.45, 0.14);
            }
            return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
        }

        if ("interactive".equals(preset)) {
            // 交互式拖拽：response 0.15 / dampingFraction 0.86，低响应跟随手指
            if (open || snappy || settle) {
                return springB(0.15, 0.14);
            }
            return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
        }

        if ("ca-default".equals(preset)) {
            // 纯 Core Animation 档：全部走 kCAMediaTimingFunctionDefault
            return BEZIER_CA_DEFAULT;
        }

        if ("coloros".equals(preset)) {
            if (open) {
                return bezier(0.20f, 0.92f, 0.28f, 1.00f);
            }
            if (snappy) {
                return bezier(0.25f, 0.86f, 0.30f, 1.00f);
            }
            return null;
        }
        if ("bounce".equals(preset)) {
            if (open) {
                return bezier(0.20f, 0.95f, 0.18f, 1.10f);
            }
            if (snappy) {
                return bezier(0.22f, 0.90f, 0.20f, 1.08f);
            }
            return null;
        }
        if ("ios".equals(preset)) {
            if (open || snappy) {
                return bezier(0.32f, 0.72f, 0.00f, 1.00f);
            }
            return null;
        }
        if ("fast".equals(preset)) {
            if (open || snappy) {
                return bezier(0.10f, 0.95f, 0.10f, 1.00f);
            }
            return null;
        }
        if ("snappy".equals(preset)) {
            if (open) {
                return springB(0.28, 0.15);
            }
            if (snappy) {
                return springB(0.30, 0.15);
            }
            if (settle) {
                return BEZIER_EASE_OUT;
            }
            return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
        }

        // 未知预设 → 按 ios26 走
        if (open) {
            return springB(openDur(), openBounce());
        }
        if (snappy) {
            return springB(snappyDur(), snappyBounce());
        }
        if (settle) {
            return BEZIER_EASE_OUT;
        }
        return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
    }
}

