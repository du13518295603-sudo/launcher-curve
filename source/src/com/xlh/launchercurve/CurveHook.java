package com.xlh.launchercurve;

import android.content.Context;
import android.content.res.Resources;
import android.content.res.Resources.Theme;
import android.util.Log;
import android.view.animation.Interpolator;

import java.util.HashSet;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 只作用于桌面进程。hook AnimationUtils.loadInterpolator，
 * 把 QuickstepTransitionManager 用到的那两条曲线换掉。时长常量是编译期内联，改不了。
 */
public class CurveHook implements IXposedHookLoadPackage {

    private static final String TAG = "XlhCurve";
    private static final String TARGET_PKG = "com.android.launcher3";

    private final HashSet<String> mLogged = new HashSet<String>();
    private final HashSet<String> mSeen = new HashSet<String>();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || !TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        Log.i(TAG, "桌面进程已加载，当前预设=" + Curves.preset()
                + " reduceMotion=" + Curves.reduceMotion()
                + " durationScale=" + Curves.durationScale());

        DurationHook.install(lpparam);
        GlassHook.install(lpparam);
        PressHook.install(lpparam);
        MorphHook.install(lpparam);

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
                        }
                    });
            Log.i(TAG, "已挂 Launcher.onPause");
        } catch (Throwable t) {
            Log.w(TAG, "挂 onPause 失败: " + t);
        }
    }

    private void apply(Resources res, int id, XC_MethodHook.MethodHookParam param) {
        String name;
        try {
            name = res.getResourceName(id);
        } catch (Throwable t) {
            return;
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