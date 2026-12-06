package com.xlh.launchercurve;

import android.app.Activity;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;

/**
 * 桌面视差（对应 iOS 的 UIInterpolatingMotionEffect）：陀螺仪/姿态驱动的图标层微位移。
 *
 * 不是关键帧动画，是持续的实时插值：
 *   1. 用姿态传感器拿到 roll / pitch；
 *   2. 慢速基线（时间常数约 2 秒）跟着当前姿态走，所以只要保持一个姿势，
 *      偏移会自动回中 —— 这和 iOS 的手感一致，不会"歪着拿手机图标就一直偏"；
 *   3. 相对基线的差值 → 归一化 → 位移（可选叠加 3D 倾斜）。
 *
 * 只在桌面 onResume 期间注册传感器，退到后台立即注销，避免后台耗电。
 * 任何异常都不往外抛，保证桌面不会因为这里崩掉。
 */
public final class TiltController implements SensorEventListener {

    private static final String TAG = "XlhTilt";

    /** 归一化满量程：约 17° 达到位移上限 */
    private static final float FULL_SCALE_RAD = 0.30f;
    /** 死区，避免手持微抖也动 */
    private static final float DEAD_ZONE = 0.06f;
    /** 基线跟随系数（每次回调），约 2 秒收敛 */
    private static final float BASE_ALPHA = 0.02f;
    /** 输出平滑系数 */
    private static final float SMOOTH = 0.30f;

    private static TiltController sInst;

    private final Activity mActivity;
    private final View mView;
    private final SensorManager mSensorManager;
    private final Sensor mSensor;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final float mDensity;
    private final float[] mRot = new float[9];
    private final float[] mOri = new float[3];

    private float mBaseRoll;
    private float mBasePitch;
    private boolean mHasBase;
    private float mOutRoll;
    private float mOutPitch;
    private boolean mRegistered;
    private boolean mPerspectiveReady;
    private boolean mGotFirst;
    private boolean mAppliedSet;
    private boolean mDebug = Curves.flag("debug", false);
    private float mAppliedX;
    private float mAppliedY;

    private TiltController(Activity activity, View view) {
        mActivity = activity;
        mView = view;
        mDensity = view.getResources().getDisplayMetrics().density;
        mSensorManager = (SensorManager) activity.getSystemService(Activity.SENSOR_SERVICE);
        Sensor s = null;
        if (mSensorManager != null) {
            s = mSensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
            if (s == null) {
                s = mSensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            }
            if (s == null) {
                s = mSensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            }
        }
        mSensor = s;
    }

    // ---------------- 对外入口 ----------------

    public static synchronized void attach(Activity activity) {
        if (activity == null) {
            return;
        }
        if (sInst != null && sInst.mActivity == activity) {
            return;
        }
        try {
            View layer = findLayer(activity);
            if (layer == null) {
                Log.w(TAG, "没找到 DragLayer，视差跳过");
                return;
            }
            sInst = new TiltController(activity, layer);
            Log.i(TAG, "视差控制器已就绪，传感器="
                    + (sInst.mSensor == null ? "无" : sInst.mSensor.getName()));

            // 用低频心跳管传感器生命周期（有些 ROM 的焦点回调会误报，测过会来回抖，所以不用它）
            final TiltController inst = sInst;
            inst.mHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        inst.heartbeatOnce();
                    } catch (Throwable ignored) {
                    }
                    inst.mHandler.postDelayed(this, 1500L);
                }
            }, 700L);
        } catch (Throwable t) {
            Log.w(TAG, "attach 失败: " + t);
        }
    }

    public static synchronized void start(Activity activity) {
        if (sInst == null) {
            attach(activity);
        }
        if (sInst == null || sInst.mActivity != activity) {
            Log.i(TAG, "start 跳过：实例不匹配");
            return;
        }
        Log.i(TAG, "start 触发，tiltEnabled=" + Curves.tiltEnabled());
        sInst.register();
    }

    public static synchronized void stop(Activity activity) {
        if (sInst == null || sInst.mActivity != activity) {
            return;
        }
        sInst.unregister();
    }

    // ---------------- 传感器 ----------------

    /** 每 1.5 秒对一次焦：桌面在最前就开传感器，被盖住就关，避免后台耗电 */
    private void heartbeatOnce() {
        if (!Curves.tiltEnabled()) {
            if (mRegistered) {
                unregister();
            }
            return;
        }
        boolean focused = mView.hasWindowFocus();
        if (mDebug) {
            Log.i(TAG, "心跳 focus=" + focused + " attached=" + mView.isAttachedToWindow()
                    + " shown=" + mView.isShown() + " registered=" + mRegistered);
        }
        if (focused && !mRegistered) {
            register();
        } else if (!focused && mRegistered) {
            unregister();
        }
    }

    private void register() {
        if (mRegistered) {
            return;
        }
        if (mSensor == null || mSensorManager == null) {
            Log.w(TAG, "没有可用姿态传感器，视差跳过");
            return;
        }
        if (!Curves.tiltEnabled()) {
            Log.i(TAG, "配置未开启 tilt，视差跳过");
            return;
        }
        if (Curves.reduceMotion()) {
            Log.i(TAG, "系统处于减弱动态效果，视差跳过");
            return;
        }
        try {
            mRegistered = mSensorManager.registerListener(this, mSensor,
                    SensorManager.SENSOR_DELAY_GAME, mHandler);
            mHasBase = false;
            mOutRoll = 0f;
            mOutPitch = 0f;
            Log.i(TAG, "视差已开启 px=" + Curves.tiltMaxPx() + "dp deg=" + Curves.tiltMaxDeg());
        } catch (Throwable t) {
            Log.w(TAG, "注册传感器失败: " + t);
        }
    }

    private void unregister() {
        if (mRegistered && mSensorManager != null) {
            try {
                mSensorManager.unregisterListener(this);
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "视差已关闭（窗口失去焦点）");
        }
        mRegistered = false;
        resetView();
    }

    private void resetView() {
        try {
            mView.animate().cancel();
            mView.setTranslationX(0f);
            mView.setTranslationY(0f);
            mAppliedX = 0f;
            mAppliedY = 0f;
            mAppliedSet = false;
            if (mPerspectiveReady) {
                mView.setRotationX(0f);
                mView.setRotationY(0f);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        try {
            if (!mRegistered) {
                return;
            }
            if (!Curves.tiltEnabled()) {
                unregister();
                return;
            }

            float roll;
            float pitch;
            if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                float gx = event.values[0];
                float gy = event.values[1];
                float gz = event.values[2];
                roll = (float) Math.atan2(gx, Math.sqrt(gy * gy + gz * gz));
                pitch = (float) Math.atan2(-gy, Math.sqrt(gx * gx + gz * gz));
            } else {
                SensorManager.getRotationMatrixFromVector(mRot, event.values);
                SensorManager.getOrientation(mRot, mOri);
                // mOri: [0]=azimuth  [1]=pitch  [2]=roll
                pitch = mOri[1];
                roll = mOri[2];
            }
            if (Float.isNaN(roll) || Float.isNaN(pitch)) {
                return;
            }
            if (!mGotFirst) {
                mGotFirst = true;
                Log.i(TAG, "收到姿态数据 roll=" + roll + " pitch=" + pitch
                        + " 传感器=" + event.sensor.getName());
            }

            if (!mHasBase) {
                mBaseRoll = roll;
                mBasePitch = pitch;
                mHasBase = true;
                return;
            }
            // 基线慢速跟随：保持一个姿势 2 秒左右会自动回中
            mBaseRoll += (roll - mBaseRoll) * BASE_ALPHA;
            mBasePitch += (pitch - mBasePitch) * BASE_ALPHA;

            float nRoll = norm(roll - mBaseRoll);
            float nPitch = norm(pitch - mBasePitch);

            mOutRoll += (nRoll - mOutRoll) * SMOOTH;
            mOutPitch += (nPitch - mOutPitch) * SMOOTH;

            apply(mOutRoll, mOutPitch);
        } catch (Throwable t) {
            Log.w(TAG, "onSensorChanged 异常: " + t);
        }
    }

    private static float norm(float delta) {
        if (Math.abs(delta) < DEAD_ZONE) {
            return 0f;
        }
        float n = delta / FULL_SCALE_RAD;
        if (n > 1f) {
            n = 1f;
        }
        if (n < -1f) {
            n = -1f;
        }
        return n;
    }

    private void apply(float nRoll, float nPitch) {
        float px = Curves.tiltMaxPx() * mDensity;
        float deg = Curves.tiltMaxDeg();

        float wantX = -nRoll * px;
        float wantY = nPitch * px * 0.6f;

        // 变化小于 0.3px 就不写，避免静止时也在刷整屏
        boolean moved = Math.abs(wantX - mAppliedX) > 0.3f || Math.abs(wantY - mAppliedY) > 0.3f;
        if (!moved && mAppliedSet) {
            return;
        }
        mAppliedX = wantX;
        mAppliedY = wantY;
        mAppliedSet = true;

        // 图标层往倾斜的反方向偏 —— 相对固定的壁纸产生视差
        mView.setTranslationX(wantX);
        mView.setTranslationY(wantY);

        if (deg > 0f) {
            if (!mPerspectiveReady) {
                mView.setCameraDistance(4000f * mDensity);
                mPerspectiveReady = true;
            }
            mView.setRotationY(nRoll * deg);
            mView.setRotationX(-nPitch * deg * 0.6f);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    // ---------------- 取 DragLayer ----------------

    private static View findLayer(Activity activity) {
        Class<?> c = activity.getClass();
        while (c != null && c != Object.class) {
            Field[] fields = c.getDeclaredFields();
            for (Field fld : fields) {
                String type = fld.getType().getName();
                if (!(View.class.isAssignableFrom(fld.getType()))) {
                    continue;
                }
                if (type.endsWith("DragLayer")) {
                    try {
                        fld.setAccessible(true);
                        Object v = fld.get(activity);
                        if (v instanceof View) {
                            return (View) v;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            c = c.getSuperclass();
        }
        try {
            int id = activity.getResources().getIdentifier("drag_layer", "id",
                    activity.getPackageName());
            if (id != 0) {
                View v = activity.findViewById(id);
                if (v != null) {
                    return v;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}