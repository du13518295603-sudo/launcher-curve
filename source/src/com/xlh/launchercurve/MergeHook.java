package com.xlh.launchercurve;

import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * v2.9 / Phase 0：只读探测，不接管、不持有 surface、不改变任何行为。
 *
 * <p>要回答的问题只有一个：<b>app 打开动画被 Home 打断时，
 * {@code RemoteAnimationRunnerCompat$1.mergeAnimation} 到底会不会被调用？</b>
 *
 * <p>上一轮已知 {@code LauncherAnimationRunner#onAnimationCancelled} 会被调用，
 * 但 IRemoteTransition 的合并回调（mergeAnimation）未必。如果它压根不被调，
 * 那么"在 mergeAnimation 里扣住 surface 再反向回弹"这条方案就没有插点，
 * 必须换路；如果它被调且参数可取，才进入 Phase 1。
 *
 * <p>所以这里只做记录：调用时机、线程、TransitionInfo 里的 change 数量、
 * 每条 change 的 leash 是否非空、mode、flags，以及结束回调是否非空。
 * 记录完就让原逻辑照常跑（包括它自己的 releaseAllSurfaces）。
 */
public final class MergeHook {

    private static final String TAG = "XlhMerge";
    private static final String CLS = "com.android.systemui.animation.RemoteAnimationRunnerCompat$1";
    private static final String RUNNER = "com.android.launcher3.LauncherAnimationRunner";

    private static boolean sHooked;
    private static int sMerges;
    private static final int MAX_LOG = 20;

    private MergeHook() {
    }

    public static void install(ClassLoader cl) {
        if (sHooked) {
            return;
        }
        if (!Curves.flag("merge.probe", true)) {
            Log.i(TAG, "merge.probe=0，不探测合并回调");
            return;
        }

        try {
            Class<?> c = Class.forName(CLS, false, cl);
            XposedBridge.hookAllMethods(c, "mergeAnimation", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        probe(param, "进入");
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        probe(param, "返回");
                    } catch (Throwable ignored) {
                    }
                }
            });
            sHooked = true;
            Log.i(TAG, "已挂 " + CLS + "#mergeAnimation（只探测，不接管）");
        } catch (Throwable t) {
            Log.w(TAG, "挂 mergeAnimation 失败: " + t);
        }

        // 对照组：onAnimationCancelled 的时序。两者都打时间戳，
        // 才能看出打断时到底是"先 merge 再 cancel"还是"只有 cancel"。
        try {
            Class<?> r = Class.forName(RUNNER, false, cl);
            XposedBridge.hookAllMethods(r, "onAnimationCancelled", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Log.i(TAG, "onAnimationCancelled @"
                                + SystemClock.uptimeMillis()
                                + " thr=" + Thread.currentThread().getName());
                    } catch (Throwable ignored) {
                    }
                }
            });
            Log.i(TAG, "已挂 " + RUNNER + "#onAnimationCancelled（只计时）");
        } catch (Throwable t) {
            Log.w(TAG, "挂 onAnimationCancelled 失败: " + t);
        }
    }

    private static void probe(XC_MethodHook.MethodHookParam param, String when) {
        Object[] args = param.args;
        boolean enter = "进入".equals(when);

        if (enter) {
            if (sMerges >= MAX_LOG) {
                return;
            }
            sMerges++;
        }

        StringBuilder sb = new StringBuilder();
        sb.append('[').append(when).append(']');
        if (enter) {
            sb.append(" #").append(sMerges);
        }
        sb.append(" t=").append(SystemClock.uptimeMillis());
        sb.append(" thr=").append(Thread.currentThread().getName());
        sb.append(" argc=").append(args == null ? 0 : args.length);

        Object info = null;
        Object finishCb = null;
        if (args != null) {
            for (Object a : args) {
                if (a == null) {
                    continue;
                }
                String n = a.getClass().getName();
                if (info == null && n.contains("TransitionInfo")) {
                    info = a;
                }
                if (finishCb == null && n.contains("IRemoteTransitionFinishedCallback")) {
                    finishCb = a;
                }
            }
        }

        sb.append(" info=").append(info == null ? "null" : "ok");
        sb.append(" cb=").append(finishCb == null ? "null" : "ok");

        if (info != null) {
            appendChanges(sb, info);
        }

        // 记录这次 merge 是否把调用方自己的收尾跑完了
        sb.append(" finished=").append(enter ? "-" : String.valueOf(param.getThrowable() == null));

        Log.i(TAG, sb.toString());
    }

    private static void appendChanges(StringBuilder sb, Object info) {
        try {
            Method gm = info.getClass().getMethod("getChanges");
            Object raw = gm.invoke(info);
            if (!(raw instanceof List)) {
                sb.append(" changes=?");
                return;
            }
            List<?> list = (List<?>) raw;
            int n = list.size();
            sb.append(" changes=").append(n);

            int shown = 0;
            int leashOk = 0;
            for (Object ch : list) {
                if (ch == null) {
                    continue;
                }
                boolean hasLeash = false;
                String mode = "?";
                String flags = "?";
                try {
                    Object leash = ch.getClass().getMethod("getLeash").invoke(ch);
                    hasLeash = leash != null;
                } catch (Throwable ignored) {
                }
                try {
                    Object m = ch.getClass().getMethod("getMode").invoke(ch);
                    mode = String.valueOf(m);
                } catch (Throwable ignored) {
                }
                try {
                    Object f = ch.getClass().getMethod("getFlags").invoke(ch);
                    flags = String.valueOf(f);
                } catch (Throwable ignored) {
                }
                if (hasLeash) {
                    leashOk++;
                }
                if (shown < 4) {
                    shown++;
                    sb.append(" [").append(shown)
                            .append(" lease=").append(hasLeash ? "Y" : "N")
                            .append(" mode=").append(mode)
                            .append(" flags=").append(flags);
                    try {
                        Object st = ch.getClass().getMethod("getStart").invoke(ch);
                        Object en = ch.getClass().getMethod("getEnd").invoke(ch);
                        sb.append(" st=").append(st).append(" en=").append(en);
                    } catch (Throwable ignored) {
                        try {
                            Object bd = ch.getClass().getMethod("getBounds").invoke(ch);
                            sb.append(" bounds=").append(bd);
                        } catch (Throwable ignored2) {
                            sb.append(" bounds=?");
                        }
                    }
                    sb.append(']');
                }
            }
            sb.append(" leashOk=").append(leashOk).append('/').append(n);
        } catch (Throwable t) {
            sb.append(" changesErr=").append(t.getClass().getSimpleName());
        }
    }
}