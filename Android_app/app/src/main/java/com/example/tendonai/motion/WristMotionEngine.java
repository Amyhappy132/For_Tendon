package com.example.tendonai.motion;

import android.content.Context;
import android.content.SharedPreferences;

import com.example.tendonai.ble.BleProtocol;

import org.json.JSONObject;

import java.util.Locale;

/**
 * 腕关节运动学引擎（单例）：接收 BLE 帧 / 原始双 IMU 样本，维护校准并输出快照。
 * 与 PC 端 MonitorEngine 的 wrist_* 方法行为、提示语保持一致。
 */
public final class WristMotionEngine {
    private static final String PREF = "wrist_motion_calib";
    private static final String KEY = "calibration";

    private static volatile WristMotionEngine sInstance;

    private final WristMotionTracker tracker = new WristMotionTracker();
    private final WristLoadCalculator loadCalc = new WristLoadCalculator();
    private final SharedPreferences prefs;
    private volatile double lastAngleDeg;

    public static final class Result {
        public final boolean ok;
        public final String msg;

        public Result(boolean ok, String msg) {
            this.ok = ok;
            this.msg = msg;
        }
    }

    private WristMotionEngine(Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE);
        loadCalibration();
    }

    public static WristMotionEngine get(Context context) {
        if (sInstance == null) {
            synchronized (WristMotionEngine.class) {
                if (sInstance == null) {
                    sInstance = new WristMotionEngine(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    private void loadCalibration() {
        String s = prefs.getString(KEY, null);
        if (s == null || s.isEmpty()) return;
        try {
            tracker.importCalibration(new JSONObject(s));
        } catch (Throwable e) {
            tracker.recordError(e);
        }
    }

    private void saveCalibration() {
        try {
            JSONObject o = tracker.exportCalibration();
            if (o != null) prefs.edit().putString(KEY, o.toString()).apply();
            else prefs.edit().remove(KEY).apply();
        } catch (Throwable e) {
            tracker.recordError(e);
        }
    }

    /** BLE 帧输入：q1=手背(远端/hand)，q0=前臂(近端/forearm)，四元数顺序 x,y,z,w。 */
    public void onImuFrame(BleProtocol.ImuFrame f) {
        if (f == null) return;
        try {
            lastAngleDeg = f.jointDeg;
            float[] q0 = f.q0, q1 = f.q1;
            if (q0 == null || q1 == null || q0.length < 4 || q1.length < 4) return;
            Quaternion qh = new Quaternion(q1[3], q1[0], q1[1], q1[2]);
            Quaternion qf = new Quaternion(q0[3], q0[0], q0[1], q0[2]);
            tracker.addQuaternionFrame(f.receivedAtMs / 1000.0, qh, qf, f.frameCounter);
        } catch (Throwable e) {
            tracker.recordError(e);
        }
    }

    public void onSensorDisconnected() {
        tracker.markDisconnected();
    }

    /** 功能校准：neutral / flex / radial / clear。 */
    public Result calibrate(String action) {
        try {
            if ("neutral".equals(action)) {
                tracker.setNeutral();
                saveCalibration();
                return new Result(true, "已记录中立位；请保持掌屈姿势点击「采集掌屈轴」");
            }
            if ("flex".equals(action)) {
                boolean ready = tracker.captureFlexAxis();
                saveCalibration();
                if (ready) return new Result(true, "已完成轴向标定，可输出掌屈/背伸/桡偏/尺偏角度");
                return new Result(true, "已采集掌屈轴；请保持桡偏姿势点击「采集桡偏轴」");
            }
            if ("radial".equals(action)) {
                boolean ready = tracker.captureRadialAxis();
                saveCalibration();
                if (ready) return new Result(true, "已完成轴向标定，可输出掌屈/背伸/桡偏/尺偏角度");
                return new Result(true, "已采集桡偏轴；请保持掌屈姿势点击「采集掌屈轴」");
            }
            if ("clear".equals(action)) {
                tracker.clearCalibration();
                saveCalibration();
                return new Result(true, "已清除腕关节标定");
            }
            return new Result(false, "未知操作：" + action);
        } catch (Throwable e) {
            return new Result(false, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    /** 零偏校准（仅原始双 IMU 数据模式有效；固件四元数帧由固件完成）。 */
    public Result bias(String action) {
        try {
            if ("start".equals(action)) {
                tracker.startBiasCalibration();
                return new Result(true, "开始零偏校准：请保持静止约 2~5 秒后点击完成");
            }
            if ("finish".equals(action)) {
                Vec3[] b = tracker.finishBiasCalibration();
                String msg = String.format(Locale.US,
                        "零偏校准完成（手 %.2f/%.2f/%.2f dps，前臂 %.2f/%.2f/%.2f dps）",
                        b[0].x, b[0].y, b[0].z, b[1].x, b[1].y, b[1].z);
                return new Result(true, msg);
            }
            return new Result(false, "未知操作：" + action);
        } catch (Throwable e) {
            return new Result(false, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    /** 原始双 IMU 样本输入（m/s²、deg/s、秒；同一时刻成对输入），沿用最近一帧角度。 */
    public void addRawSample(double timestampSec,
                             float[] handAccel, float[] handGyro,
                             float[] forearmAccel, float[] forearmGyro) {
        addRawSample(timestampSec, handAccel, handGyro, forearmAccel, forearmGyro, lastAngleDeg);
    }

    /** 原始双 IMU 样本输入，同时驱动运动学跟踪与带置信门控的负荷计算器。 */
    public void addRawSample(double timestampSec,
                             float[] handAccel, float[] handGyro,
                             float[] forearmAccel, float[] forearmGyro,
                             double thetaDeg) {
        try {
            tracker.addRawSample(timestampSec,
                    new Vec3(handAccel[0], handAccel[1], handAccel[2]),
                    new Vec3(handGyro[0], handGyro[1], handGyro[2]),
                    new Vec3(forearmAccel[0], forearmAccel[1], forearmAccel[2]),
                    new Vec3(forearmGyro[0], forearmGyro[1], forearmGyro[2]));
            loadCalc.onSample((long) Math.round(timestampSec * 1000.0),
                    handAccel, handGyro, forearmAccel, forearmGyro, thetaDeg);
        } catch (Throwable e) {
            tracker.recordError(e);
        }
    }

    /** 负荷与损伤风险置信快照（DAER-WLIR 精简版；含 90% 蒙特卡洛区间与不可判定态）。 */
    public JSONObject loadSnapshot() {
        WristLoadCalculator.Result r = loadCalc.lastResult();
        JSONObject o = new JSONObject();
        if (r == null) {
            try {
                o.put("available", false);
                o.put("reason", "尚未收到 112B 原始双 IMU 扩展帧（需通过 0xBE 开启且 MTU >= 112）");
            } catch (Throwable ignored) { }
            return o;
        }
        try {
            o.put("available", true);
            o.put("determinable", r.determinable);
            o.put("reason", r.reason);
            o.put("load_rate", r3(r.loadRate));
            o.put("load_low90", r3(r.loadLow90));
            o.put("load_high90", r3(r.loadHigh90));
            o.put("dose", r3(r.dose));
            o.put("dose_low90", r3(r.doseLow90));
            o.put("dose_high90", r3(r.doseHigh90));
            o.put("chi2", r3(r.chi2));
            o.put("rel_uncertainty", r3(r.relUncertainty));
            o.put("posture_gain", r3(r.postureGain));
            o.put("p75_accel", r3(r.p75Accel));
            o.put("high_flex_ratio", r3(r.highFlexRatio));
            o.put("mc_samples", r.mcSamples);
        } catch (Throwable e) {
            tracker.recordError(e);
        }
        return o;
    }

    private static double r3(double v) { return Math.round(v * 1000.0) / 1000.0; }

    public JSONObject snapshot() {
        return tracker.snapshot(System.currentTimeMillis() / 1000.0);
    }
}
