package com.xlh.launchercurve;

import android.app.Activity;
import android.content.Context;
import android.content.res.Resources;
import android.content.res.Resources.Theme;
import android.util.Log;
import android.util.SparseArray;
import android.view.animation.Interpolator;

import java.util.HashSet;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 只作用于桌面进程。hook AnimationUtils.loadInterpolator，
 * 把 QuickstepTransitionManager 用到的那几条曲线换掉。时长常量是编译期内联，改不了。
 *
 * v2.4：
 *   - 资源 id → 资源名做缓存，不再每次 loadInterpolator 都拼一次字符串；
 *   - 补挂 Launcher 销毁时的视差 detach，避免心跳持有旧 Activity。
 */
public class CurveHook implements IXposedHookLoadPackage {

    private static final String TAG = "XlhCurve";
    private static final String TARGET_PKG = "com.android.launcher3";

    private final HashSet<String> mLogged = new HashSet<String>();
    private final HashSet<String> mSeen = new HashSet<String>();
    private final SparseArray<String> mNameCache = new SparseArray<String>();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || !TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        Log.i(TAG, "桌面进程已加载，当前预设=" + Curves.preset()
                + " reduceMotion=" + Curves.reduceMotion()
                + " durationScale=" + Curves.durationScale());

        DurationHook.install(lpparam);
        EdgeHook.install(lpparam);
        GlassHook.install(lpparam);
        PressHook.install(lpparam);
        MorphHook.install(lpparam);
        CloseSpringHook.install(lpparam.classLoader);
        OpenCornerHook.install(lpparam.classLoader);

        try {
            XposedHelpers.findAndHookMethod("android.view.animation.AnimationUtils",
                    lpparam.classLoader, "loadInterpolator", Context.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.getResult() == null) {
                                    return;
                                }
                                Context ctx = (Context) param.args[0];
                                int id = ((Integer) param.args[1]).intValue();
                                apply(ctx.getResources(), id, param);
                            } catch (Throwable t) {
                                Log.w(TAG, "hook(Context,int) 内部异常: " + t);
                            }
                        }
                    });
            Log.i(TAG, "已挂 loadInterpolator(Context,int)");
        } catch (Throwable t) {
            Log.e(TAG, "挂 loadInterpolator(Context,int) 失败: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod("android.view.animation.AnimationUtils",
                    lpparam.classLoader, "loadInterpolator", Resources.class, Theme.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.getResult() == null) {
                                    return;
                                }
                                Resources res = (Resources) param.args[0];
                                int id = ((Integer) param.args[2]).intValue();
                                apply(res, id, param);
                            } catch (Throwable t) {
                                Log.w(TAG, "hook(Resources,Theme,int) 内部异常: " + t);
                            }
                        }
                    });
            Log.i(TAG, "已挂 loadInterpolator(Resources,Theme,int)");
        } catch (Throwable t) {
            Log.e(TAG, "挂三参重载失败: " + t);
        }

        hookMotion(lpparam);
    }

    /** 视差：挂 Launcher 生命周期，只在前台期间注册传感器 */
    private void hookMotion(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod("com.android.launcher3.Launcher",
                    lpparam.classLoader, "onCreate", android.os.Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            // 此时 Application 已可用，reduceMotion 判定准确，
                            // Interpolators 也已完成 <clinit>，写静态字段才是有效的。
                            try {
                                InterpolatorHook.applyIfNeeded(param.thisObject.getClass().getClassLoader());
                            } catch (Throwable t) {
                                Log.w(TAG, "替换 Interpolators 异常: " + t);
                            }
                            try {
                                TiltController.attach((android.app.Activity) param.thisObject);
                            } catch (Throwable t) {
                                Log.w(TAG, "attach 视差异常: " + t);
                            }
                        }
                    });
            Log.i(TAG, "已挂 Launcher.onCreate");
        } catch (Throwable t) {
            Log.w(TAG, "挂 onCreate 失败: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod("com.android.launcher3.Launcher",
                    lpparam.classLoader, "onResume", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            // 配置里的 preset 被改过就重新刷一次静态曲线（sApplied 相同则立即返回）
                            try {
                                InterpolatorHook.applyIfNeeded(param.thisObject.getClass().getClassLoader());
                            } catch (Throwable t) {
                                Log.w(TAG, "刷新 Interpolators 异常: " + t);
                            }
                            try {
                                TiltController.start((android.app.Activity) param.thisObject);
                            } catch (Throwable t) {
                                Log.w(TAG, "启动视差异常: " + t);
                            }
                        }
                    });
            Log.i(TAG, "已挂 Launcher.onResume");
        } catch (Throwable t) {
            Log.w(TAG, "挂 onResume 失败: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod("com.android.launcher3.Launcher",
                    lpparam.classLoader, "onPause", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                TiltController.stop((android.app.Activity) param.thisObject);
                            } catch (Throwable t) {
                                Log.w(TAG, "停止视差异常: " + t);
                            }
                            // 桌面被切走时若还挂着磨砂（例如文件夹开着直接按 Home），
                            // 顺手撤掉，避免 RenderEffect 和被强引用的 View 留在后台。
                            GlassHook.release();
                        }
                    });
            Log.i(TAG, "已挂 Launcher.onPause");
        } catch (Throwable t) {
            Log.w(TAG, "挂 onPause 失败: " + t);
        }

        // Launcher 销毁：停心跳、注销传感器，释放 Activity
        try {
            XposedBridge.hookAllMethods(Activity.class, "onDestroy", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object o = param.thisObject;
                        if (o != null && o.getClass().getName().equals("com.android.launcher3.Launcher")) {
                            TiltController.detach();
                            GlassHook.release();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            Log.i(TAG, "已挂 Launcher 销毁清理");
        } catch (Throwable t) {
            Log.w(TAG, "挂 onDestroy 失败: " + t);
        }
    }

    private void apply(Resources res, int id, XC_MethodHook.MethodHookParam param) {
        String name = mNameCache.get(id);
        if (name == null) {
            try {
                name = res.getResourceName(id);
            } catch (Throwable t) {
                return;
            }
            mNameCache.put(id, name);
        }

        if (mSeen.size() < 40 && mSeen.add(name)) {
            Log.i(TAG, "桌面加载插值器: " + name);
        }

        Interpolator replacer = Curves.forResource(name);
        if (replacer == null) {
            return;
        }
        param.setResult(replacer);

        if (!mLogged.contains(name)) {
            mLogged.add(name);
            String detail = "";
            try {
                if (replacer instanceof SpringInterpolator) {
                    detail = " " + ((SpringInterpolator) replacer).describe();
                }
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "已替换曲线: " + name + " 预设=" + Curves.preset()
                    + " 实现=" + replacer.getClass().getSimpleName() + detail);
        }
    }
}