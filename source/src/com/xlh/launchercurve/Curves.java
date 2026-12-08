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
 * 场景 → 曲线 映射表（v2.4，对齐《iOS 26 动画曲线规范》）。
 *
 * 配置文件 /data/local/tmp/launcher_anim.conf，key=value 一行一条，带 1 秒缓存。
 *
 * v2.4 只做性能改造，手感与 2.3 完全一致：
 *   1. Snap 快照：热路径用到的配置一秒刷新一次并归一化，插值器/传感器每帧只读 volatile 字段，
 *      不再每帧 HashMap 查询 + Float.parseFloat。
 *   2. conf() 用 lastModified+size 判断文件是否变化，没变直接复用，省掉每秒的读盘。
 *   3. reduceMotion() 结果缓存 2 秒，currentApplication 的 Method 只反射解析一次。
 *   4. forResource() 缓存插值器实例，同一资源不再每次 new。
 */
public final class Curves {

    private static final String CONF_PATH = "/data/local/tmp/launcher_anim.conf";
    private static final long CACHE_MS = 1000L;

    // ---- Core Animation 官方定值 ----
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
    private static long sFileStamp = -1L;

    // ---- 一秒刷新的配置快照 ----
    private static volatile Snap sSnap;
    private static long sSnapAt = 0L;

    // ---- 插值器实例缓存：key = preset|entry ----
    private static final HashMap<String, Interpolator> sIpcCache = new HashMap<String, Interpolator>();
    private static String sIpcPreset = "";

    // ---- reduceMotion 缓存 ----
    private static boolean sReduceCached;
    private static long sReduceAt = 0L;
    private static Method sCurrentAppMethod;
    private static boolean sCurrentAppResolved;

    private Curves() {
    }

    /**
     * 热路径用的只读快照。字段全 final，重建时整体替换引用（volatile 发布）。
     * 每秒最多重建一次，与配置文件的 1 秒缓存语义一致。
     */
    public static final class Snap {
        public final String preset;
        public final boolean reduceMotion;
        public final boolean tilt;
        public final boolean inherit;
        public final boolean durationEnabled;
        public final boolean glass;
        public final boolean press;
        public final boolean morph;

        public final double openDur;
        public final double openBounce;
        public final double snappyDur;
        public final double snappyBounce;
        public final double inheritGain;

        public final float tiltPx;
        public final float tiltDeg;
        public final float overshootMax;
        public final float glassBlur;
        public final long glassFade;
        public final float glassTint;
        public final float pressScale;
        public final long pressDur;
        public final float durationScale;

        Snap(Map<String, String> c) {
            String p = c.get("preset");
            preset = (p == null || p.length() == 0) ? "ios26" : p;

            reduceMotion = calcReduceMotion(c);
            tilt = bool(c, "tilt", false);
            inherit = bool(c, "inherit", true);
            glass = bool(c, "glass", false);
            press = bool(c, "press", false);
            morph = bool(c, "morph", false);

            double od = num(c, "open.dur", 0.55f);
            if (od > 0.6) {
                od = 0.6;
            }
            if (od < 0.2) {
                od = 0.2;
            }
            openDur = od;

            double ob = num(c, "open.bounce", 0.0f);
            if (ob < 0) {
                ob = 0;
            }
            if (ob > 0.3) {
                ob = 0.3;
            }
            openBounce = ob;

            snappyDur = num(c, "snappy.dur", 0.50f);
            snappyBounce = num(c, "snappy.bounce", 0.15f);
            inheritGain = num(c, "inherit.gain", 0.5f);

            tiltPx = num(c, "tilt.px", 8f);
            tiltDeg = num(c, "tilt.deg", 0f);
            overshootMax = Math.max(1.0f, num(c, "overshoot.max", 1.0f));

            glassBlur = num(c, "glass.blur", 28f);
            glassFade = (long) num(c, "glass.fade", 360f);
            glassTint = num(c, "glass.tint", 0.06f);

            pressScale = num(c, "press.scale", 0.97f);
            pressDur = (long) (num(c, "press.dur", 0.12f) * 1000f);

            float ds = num(c, "duration.scale", 1f);
            durationScale = (ds <= 0f) ? 1f : ds;
            durationEnabled = bool(c, "duration", false)
                    || Math.abs(durationScale - 1f) > 0.001f;
        }
    }

    /** 热路径入口：绝大多数调用只做一次 volatile 读 + 一次减法。 */
    public static Snap snap() {
        long now = System.nanoTime() / 1000000L;
        Snap s = sSnap;
        if (s != null && now - sSnapAt < CACHE_MS) {
            return s;
        }
        synchronized (Curves.class) {
            s = sSnap;
            if (s != null && now - sSnapAt < CACHE_MS) {
                return s;
            }
            s = new Snap(confLocked());
            sSnap = s;
            sSnapAt = now;
            return s;
        }
    }

    // ---------------- 配置读取 ----------------

    public static synchronized Map<String, String> conf() {
        return confLocked();
    }

    private static Map<String, String> confLocked() {
        long now = System.nanoTime() / 1000000L;
        if (sReadAt != 0L && now - sReadAt < CACHE_MS) {
            return sConf;
        }
        sReadAt = now;

        File f = new File(CONF_PATH);
        long stamp = -1L;
        try {
            if (f.exists() && f.canRead()) {
                stamp = (f.lastModified() << 20) ^ f.length();
            }
        } catch (Throwable ignored) {
        }
        // 文件没变就直接复用旧表，省掉一次 open/read
        if (stamp != -1L && stamp == sFileStamp) {
            return sConf;
        }
        sFileStamp = stamp;

        HashMap<String, String> map = new HashMap<String, String>(24);
        if (stamp != -1L) {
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
        return snap().preset;
    }

    public static boolean flag(String key, boolean def) {
        return bool(conf(), key, def);
    }

    public static float number(String key, float def) {
        return num(conf(), key, def);
    }

    private static boolean bool(Map<String, String> c, String key, boolean def) {
        String v = c.get(key);
        return (v == null) ? def : boolVal(v);
    }

    private static boolean boolVal(String v) {
        return "1".equals(v) || "on".equals(v) || "true".equals(v) || "yes".equals(v);
    }

    private static float num(Map<String, String> c, String key, float def) {
        String v = c.get(key);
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
        return snap().tilt;
    }

    public static float tiltMaxPx() {
        return snap().tiltPx;
    }

    public static float tiltMaxDeg() {
        return snap().tiltDeg;
    }

    public static float durationScale() {
        return snap().durationScale;
    }

    public static boolean durationEnabled() {
        return snap().durationEnabled;
    }

    /**
     * 某个场景的时长系数。
     * 优先级：dur.<毫秒> → dur.range.* → dur.tier.short/long → dur.<调用者类名> → dur.default → duration.scale
     *
     * v2.5：加区间档。实测桌面过渡档位是 322~448ms 这种连续值且每次都不完全一样，
     * 靠 dur.300 / dur.350 精确匹配永远命中不了，配置等于空转。
     */
    public static float durationMul(long rawMs, String scene) {
        Map<String, String> c = conf();
        String exact = "dur." + rawMs;
        if (c.containsKey(exact)) {
            return num(c, exact, 1f);
        }
        float rmin = num(c, "dur.range.min", -1f);
        if (rmin >= 0f && rawMs >= rmin) {
            float rmax = num(c, "dur.range.max", 100000f);
            if (rawMs <= rmax) {
                return num(c, "dur.range.mul", 1f);
            }
        }
        float threshold = num(c, "dur.short.max", 200f);
        String tier = (rawMs <= threshold) ? "dur.tier.short" : "dur.tier.long";
        if (c.containsKey(tier)) {
            return num(c, tier, 1f);
        }
        if (scene != null) {
            String byScene = c.get("dur." + scene);
            if (byScene != null) {
                try {
                    return Float.parseFloat(byScene);
                } catch (Throwable ignored) {
                }
            }
        }
        if (c.containsKey("dur.default")) {
            return num(c, "dur.default", 1f);
        }
        return durationScale();
    }

    /** 这一档毫秒值是否有精确覆盖，有的话根本不需要抓调用栈 */
    public static boolean hasExactTier(long rawMs) {
        return conf().containsKey("dur." + rawMs);
    }

    /**
     * 配置里是否存在按「调用者类名」分档的键（dur.QuickstepTransitionManager 这种，D 后首字母大写）。
     * 没有的话 DurationHook 完全不用抓调用栈 —— v2.4 去卡顿的关键。
     */
    public static boolean needsScene() {
        for (String k : conf().keySet()) {
            if (k.length() > 5 && k.startsWith("dur.")) {
                char c = k.charAt(4);
                if (c >= 'A' && c <= 'Z') {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean inheritEnabled() {
        return snap().inherit;
    }

    public static double inheritGain() {
        return snap().inheritGain;
    }

    public static double openDur() {
        return snap().openDur;
    }

    public static double openBounce() {
        return snap().openBounce;
    }

    public static double snappyDur() {
        return snap().snappyDur;
    }

    public static double snappyBounce() {
        return snap().snappyBounce;
    }

    private static Method currentAppMethod() {
        if (sCurrentAppResolved) {
            return sCurrentAppMethod;
        }
        sCurrentAppResolved = true;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            sCurrentAppMethod = at.getMethod("currentApplication");
        } catch (Throwable ignored) {
            sCurrentAppMethod = null;
        }
        return sCurrentAppMethod;
    }

    private static Application app() {
        Method m = currentAppMethod();
        if (m == null) {
            return null;
        }
        try {
            Object o = m.invoke(null);
            if (o instanceof Application) {
                return (Application) o;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 系统开了"移除动画"时两个 scale 会置 0，此时再换曲线没有意义，直接不干预。
     * v2.4：结果缓存 2 秒。原来每次调用都要两次 binder（Settings.Global.getFloat），
     * 而它是曲线构建、按压、传感器注册共同调用的热点。
     */
    public static boolean reduceMotion() {
        long now = System.nanoTime() / 1000000L;
        if (sReduceAt != 0L && now - sReduceAt < 2000L) {
            return sReduceCached;
        }
        sReduceAt = now;
        sReduceCached = calcReduceMotion(conf());
        return sReduceCached;
    }

    private static boolean calcReduceMotion(Map<String, String> c) {
        String r = c.get("reduce");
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
    public static synchronized Interpolator forResource(String resName) {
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

        Snap s = snap();
        if ("off".equals(s.preset) || "default".equals(s.preset)) {
            return null;
        }

        if (!s.preset.equals(sIpcPreset)) {
            sIpcCache.clear();
            sIpcPreset = s.preset;
        }
        String cacheKey = s.preset + "|" + entry;
        Interpolator cached = sIpcCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        Interpolator ov = parse(conf().get("curve." + entry));
        Interpolator out = (ov != null) ? bindKey(ov, entry) : bindKey(build(s, entry), entry);
        if (out != null) {
            sIpcCache.put(cacheKey, out);
        }
        return out;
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

    private static Interpolator build(Snap s, String entry) {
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
        if (s.reduceMotion) {
            return BEZIER_EASE_OUT;
        }

        String preset = s.preset;
        if ("ios26".equals(preset)) {
            if (open) {
                return springB(s.openDur, s.openBounce);
            }
            if (snappy) {
                return springB(s.snappyDur, s.snappyBounce);
            }
            if (settle) {
                return BEZIER_EASE_OUT;
            }
            return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
        }

        if ("zoom".equals(preset)) {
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
            if (open || snappy || settle) {
                return springB(0.45, 0.14);
            }
            return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
        }

        if ("interactive".equals(preset)) {
            if (open || snappy || settle) {
                return springB(0.15, 0.14);
            }
            return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
        }

        if ("ca-default".equals(preset)) {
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
            return springB(s.openDur, s.openBounce);
        }
        if (snappy) {
            return springB(s.snappyDur, s.snappyBounce);
        }
        if (settle) {
            return BEZIER_EASE_OUT;
        }
        return BEZIER_FAST_LINEAR_SLOW_EASE_IN;
    }
}