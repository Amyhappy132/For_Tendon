package com.example.tendonai.motion;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 双 MPU6050 腕关节运动学跟踪器（与 PC 端 wrist_motion.WristMotionTracker 等价）。
 *
 * 两种输入：
 *   1) addQuaternionFrame：当前硬件 BLE 帧已带固件 AHRS 四元数（q1=手背/远端, q0=前臂/近端），
 *      跳过零偏/Mahony，直接进入相对姿态 → 功能轴分解 → 指标；
 *   2) addRawSample：原始双 IMU 数据，先零偏标定 + 双路 Mahony，再进入同一后续流程。
 *
 * 所有异常被捕获并记录到 quality.error，不会使调用方崩溃。
 * 仅用于运动学监测/训练反馈，不是临床诊断；MPU6050 无磁力计，航向角会漂移。
 */
public final class WristMotionTracker {
    public static final double DEFAULT_WINDOW_SECONDS = 5.0;
    public static final double DEFAULT_TARGET_FLEX_ROM_DEG = 60.0;
    public static final double DEFAULT_TARGET_RADIAL_ROM_DEG = 30.0;
    public static final double STALE_AFTER_SECONDS = 1.5;
    public static final int MIN_METRIC_SAMPLES = 3;
    public static final int BIAS_MIN_SAMPLES = 100;
    public static final double BIAS_MAX_GYRO_DPS = 20.0;
    public static final double BIAS_MAX_ACCEL_DEV_MPS2 = 0.8;
    public static final String DISCLAIMER =
            "本结果仅为腕关节运动学监测/训练反馈，不是腱鞘炎诊断或临床严重程度评分；"
            + "MPU6050 无磁力计，航向角会漂移，不可作为可靠绝对角度。";

    private static final class Sample {
        final double t, flex, radial;
        Sample(double t, double flex, double radial) { this.t = t; this.flex = flex; this.radial = radial; }
    }

    private final double windowSeconds;
    private final double targetFlexRomDeg;
    private final double targetRadialRomDeg;

    private final MahonyAhrs handAhrs = new MahonyAhrs();
    private final MahonyAhrs forearmAhrs = new MahonyAhrs();
    private final ImuCalibration.GyroBiasCalibrator biasHand = new ImuCalibration.GyroBiasCalibrator();
    private final ImuCalibration.GyroBiasCalibrator biasForearm = new ImuCalibration.GyroBiasCalibrator();
    private boolean biasReady = false;
    private boolean biasCollecting = false;
    private boolean biasRejected = false;
    private String biasRejectReason = "";
    private Vec3 biasH = new Vec3(0, 0, 0);
    private Vec3 biasF = new Vec3(0, 0, 0);

    private final RelativeWristPose relative = new RelativeWristPose();
    private AxisCalibration axisCalib = null;
    private Quaternion flexDelta = null;
    private Quaternion radialDelta = null;

    private Quaternion lastHand = null;
    private Quaternion lastForearm = null;
    private Double lastT = null;
    private Double lastRawT = null;
    private Integer lastCounter = null;
    private double[] lastAngles = null;
    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private String source = "none";
    private boolean online = false;
    private boolean disconnected = false;
    private String error = "";
    private int errorCount = 0;
    private int framesTotal = 0;
    private int droppedFrames = 0;
    private Double lastGapMs = null;
    private final ArrayDeque<Double> recentTimes = new ArrayDeque<>();
    private Double lastOnlineT = null;

    public WristMotionTracker() {
        this(DEFAULT_WINDOW_SECONDS, DEFAULT_TARGET_FLEX_ROM_DEG, DEFAULT_TARGET_RADIAL_ROM_DEG);
    }

    public WristMotionTracker(double windowSeconds, double targetFlexRomDeg, double targetRadialRomDeg) {
        this.windowSeconds = windowSeconds;
        this.targetFlexRomDeg = targetFlexRomDeg;
        this.targetRadialRomDeg = targetRadialRomDeg;
    }

    private void recordErrorInternal(Throwable e) {
        error = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "" : e.getMessage());
        errorCount++;
    }

    public synchronized void recordError(Throwable e) { recordErrorInternal(e); }

    private void validateTime(double t, Integer counter) {
        if (!Double.isFinite(t)) throw new IllegalArgumentException("timestamp must be finite");
        if (lastT != null && t <= lastT) throw new IllegalArgumentException("timestamp must strictly increase");
        if (counter != null && lastCounter != null) {
            int gap = (counter - lastCounter) & 0xFFFF;
            if (gap != 0) {
                if (gap < 0x8000) {
                    if (gap > 1) droppedFrames += gap - 1;
                } else {
                    errorCount++;
                }
            }
        }
        if (lastT != null) lastGapMs = (t - lastT) * 1000.0;
        lastT = t;
        if (counter != null) lastCounter = counter;
    }

    private void prune(double now) {
        double cutoff = now - windowSeconds;
        while (!samples.isEmpty() && samples.peekFirst().t < cutoff) samples.pollFirst();
    }

    private void afterPoseUpdate(double now, Quaternion qHand, Quaternion qForearm) {
        lastHand = qHand;
        lastForearm = qForearm;
        online = true;
        disconnected = false;
        lastOnlineT = now;
        if (!relative.isCalibrated()) { lastAngles = null; return; }
        try {
            Quaternion delta = relative.delta(qHand, qForearm);
            if (axisCalib == null) { lastAngles = null; return; }
            double[] ar = axisCalib.anglesDeg(delta);
            lastAngles = ar;
            samples.addLast(new Sample(now, ar[0], ar[1]));
            prune(now);
        } catch (Throwable e) {
            recordErrorInternal(e);
            lastAngles = null;
        }
    }

    /** 输入 1：固件融合后的四元数帧。 */
    public synchronized void addQuaternionFrame(double timestampSec, Quaternion qHandWorld,
                                                Quaternion qForearmWorld, int counter) {
        try {
            if (!qHandWorld.isFinite() || !qForearmWorld.isFinite()) {
                throw new IllegalArgumentException("Non-finite quaternion");
            }
            Quaternion qh = qHandWorld.normalized();
            Quaternion qf = qForearmWorld.normalized();
            validateTime(timestampSec, counter);
            source = "firmware";
            framesTotal++;
            recentTimes.addLast(timestampSec);
            while (recentTimes.size() > 25) recentTimes.pollFirst();
            afterPoseUpdate(timestampSec, qh, qf);
        } catch (Throwable e) {
            recordErrorInternal(e);
        }
    }

    /** 输入 2：原始双 IMU 样本（m/s²、deg/s、秒）。 */
    public synchronized void addRawSample(double timestampSec,
                                          Vec3 handAccel, Vec3 handGyro,
                                          Vec3 forearmAccel, Vec3 forearmGyro) {
        try {
            for (Vec3 v : new Vec3[]{ handAccel, handGyro, forearmAccel, forearmGyro }) {
                if (!v.isFinite()) throw new IllegalArgumentException("Non-finite raw IMU sample");
            }
            if (!Double.isFinite(timestampSec)) throw new IllegalArgumentException("timestamp must be finite");

            if (biasCollecting) {
                double g = 9.80665;
                for (Vec3 acc : new Vec3[]{ handAccel, forearmAccel }) {
                    if (Math.abs(acc.norm() - g) > BIAS_MAX_ACCEL_DEV_MPS2) {
                        biasRejected = true;
                        biasRejectReason = "检测到明显运动，请保持静止后重试";
                    }
                }
                for (Vec3 gy : new Vec3[]{ handGyro, forearmGyro }) {
                    if (gy.norm() > BIAS_MAX_GYRO_DPS) {
                        biasRejected = true;
                        biasRejectReason = "检测到明显运动，请保持静止后重试";
                    }
                }
                biasHand.add(handGyro);
                biasForearm.add(forearmGyro);
                return;
            }

            double dt;
            if (lastRawT == null) {
                dt = 0.01;
            } else {
                dt = timestampSec - lastRawT;
                if (dt <= 0) throw new IllegalArgumentException("timestamp must strictly increase");
                if (dt > 0.1) {
                    handAhrs.reset();
                    forearmAhrs.reset();
                    dt = 0.01;
                }
            }
            lastRawT = timestampSec;

            Vec3 gh = biasReady ? handGyro.sub(biasH) : handGyro;
            Vec3 gf = biasReady ? forearmGyro.sub(biasF) : forearmGyro;
            Quaternion qh = handAhrs.update(handAccel, gh, dt);
            Quaternion qf = forearmAhrs.update(forearmAccel, gf, dt);

            validateTime(timestampSec, null);
            source = "raw";
            framesTotal++;
            recentTimes.addLast(timestampSec);
            while (recentTimes.size() > 25) recentTimes.pollFirst();
            afterPoseUpdate(timestampSec, qh, qf);
        } catch (Throwable e) {
            recordErrorInternal(e);
        }
    }

    public synchronized void startBiasCalibration() {
        biasHand.reset();
        biasForearm.reset();
        biasReady = false;
        biasCollecting = true;
        biasRejected = false;
        biasRejectReason = "";
    }

    public synchronized Vec3[] finishBiasCalibration() {
        if (!biasCollecting) throw new IllegalArgumentException("尚未开始零偏校准");
        if (biasRejected) throw new IllegalArgumentException(
                biasRejectReason.isEmpty() ? "检测到明显运动，请保持静止后重试" : biasRejectReason);
        Vec3 bh = biasHand.result();
        Vec3 bf = biasForearm.result();
        biasH = bh;
        biasF = bf;
        biasReady = true;
        biasCollecting = false;
        handAhrs.reset();
        forearmAhrs.reset();
        return new Vec3[]{ bh, bf };
    }

    private Quaternion currentRelative() {
        if (lastHand == null || lastForearm == null) throw new IllegalArgumentException("尚未收到传感器姿态，无法校准");
        return RelativeWristPose.relative(lastHand, lastForearm);
    }

    public synchronized boolean setNeutral() {
        if (lastHand == null || lastForearm == null) throw new IllegalArgumentException("尚未收到传感器姿态，无法记录中立位");
        relative.setNeutral(lastHand, lastForearm);
        axisCalib = null;
        flexDelta = null;
        radialDelta = null;
        samples.clear();
        lastAngles = null;
        return true;
    }

    private Quaternion deltaFromNeutral() {
        if (!relative.isCalibrated()) throw new IllegalArgumentException("请先记录中立位");
        Quaternion cur = currentRelative();
        return relative.getNeutral().inverse().mul(cur).normalized();
    }

    public synchronized boolean captureFlexAxis() {
        Quaternion delta = deltaFromNeutral();
        if (delta.rotationAngleDeg() < AxisCalibration.MIN_AXIS_MOTION_DEG) {
            throw new IllegalArgumentException("掌屈动作幅度太小，请保持掌屈姿势后重新采集");
        }
        flexDelta = delta;
        return maybeBuildAxis();
    }

    public synchronized boolean captureRadialAxis() {
        Quaternion delta = deltaFromNeutral();
        if (delta.rotationAngleDeg() < AxisCalibration.MIN_AXIS_MOTION_DEG) {
            throw new IllegalArgumentException("桡偏动作幅度太小，请保持桡偏姿势后重新采集");
        }
        radialDelta = delta;
        return maybeBuildAxis();
    }

    private boolean maybeBuildAxis() {
        if (flexDelta == null || radialDelta == null) return false;
        axisCalib = AxisCalibration.fromDeltas(flexDelta, radialDelta);
        samples.clear();
        return true;
    }

    public synchronized void clearCalibration() {
        relative.clearNeutral();
        axisCalib = null;
        flexDelta = null;
        radialDelta = null;
        samples.clear();
        lastAngles = null;
    }

    public synchronized JSONObject exportCalibration() {
        if (relative.getNeutral() == null || axisCalib == null) return null;
        try {
            JSONObject o = new JSONObject();
            o.put("version", 1);
            Quaternion n = relative.getNeutral();
            JSONArray na = new JSONArray();
            na.put(n.w); na.put(n.x); na.put(n.y); na.put(n.z);
            o.put("neutral", na);
            JSONObject ax = axisCalib.toJson();
            o.put("flex_axis", ax.getJSONArray("flex_axis"));
            o.put("radial_axis", ax.getJSONArray("radial_axis"));
            return o;
        } catch (Exception e) {
            recordErrorInternal(e);
            return null;
        }
    }

    public synchronized boolean importCalibration(JSONObject o) {
        try {
            JSONArray n = o.getJSONArray("neutral");
            Quaternion q = new Quaternion(n.getDouble(0), n.getDouble(1), n.getDouble(2), n.getDouble(3));
            relative.restoreNeutral(q);
            axisCalib = AxisCalibration.fromJson(o);
            samples.clear();
            return true;
        } catch (Exception e) {
            recordErrorInternal(e);
            return false;
        }
    }

    public synchronized void markDisconnected() {
        if (online) disconnected = true;
        online = false;
        samples.clear();
        lastAngles = null;
    }

    private boolean isOnlineNow(double now) {
        return lastOnlineT != null && (now - lastOnlineT) <= STALE_AFTER_SECONDS;
    }

    private static double r2(double v) {
        if (!Double.isFinite(v)) return 0.0;
        double r = Math.round(v * 100.0) / 100.0;
        return r == 0.0 ? 0.0 : r; // 去掉 -0.0
    }

    private static JSONObject metricToJson(MotionMetrics.Result r, double target) throws Exception {
        JSONObject o = new JSONObject();
        o.put("min_angle_deg", r2(r.minAngleDeg));
        o.put("max_angle_deg", r2(r.maxAngleDeg));
        o.put("rom_deg", r2(r.romDeg));
        o.put("mean_abs_angular_velocity_deg_s", r2(r.meanAbsAngularVelocityDegPerSec));
        o.put("angular_velocity_std_dev", r2(r.angularVelocityStdDev));
        o.put("sample_count", r.sampleCount);
        o.put("completion_ratio", r2(MotionMetrics.completionRatio(r.romDeg, target)));
        return o;
    }

    /** 快照（键名与 PC 端 wrist_motion.snapshot 完全一致）。 */
    public synchronized JSONObject snapshot(double now) {
        JSONObject out = new JSONObject();
        try {
            boolean isOnline = isOnlineNow(now) && !disconnected;
            Double staleMs = lastOnlineT == null ? null : Math.max(0.0, now - lastOnlineT) * 1000.0;

            JSONObject angles = null;
            if (isOnline && lastAngles != null) {
                double flex = lastAngles[0], radial = lastAngles[1];
                angles = new JSONObject();
                angles.put("flexion_deg", r2(flex));
                angles.put("radial_deg", r2(radial));
                angles.put("palmar_flexion_deg", r2(Math.max(flex, 0.0)));
                angles.put("dorsiflexion_deg", r2(Math.max(-flex, 0.0)));
                angles.put("radial_deviation_deg", r2(Math.max(radial, 0.0)));
                angles.put("ulnar_deviation_deg", r2(Math.max(-radial, 0.0)));
            }

            JSONObject metrics = null;
            if (isOnline) {
                prune(now);
                if (samples.size() >= MIN_METRIC_SAMPLES) {
                    try {
                        List<Double> ts = new ArrayList<>();
                        List<Double> fs = new ArrayList<>();
                        List<Double> rs = new ArrayList<>();
                        for (Sample s : samples) { ts.add(s.t); fs.add(s.flex); rs.add(s.radial); }
                        MotionMetrics.Result mf = MotionMetrics.calculate(ts, fs);
                        MotionMetrics.Result mr = MotionMetrics.calculate(ts, rs);
                        metrics = new JSONObject();
                        metrics.put("flex", metricToJson(mf, targetFlexRomDeg));
                        metrics.put("radial", metricToJson(mr, targetRadialRomDeg));
                        metrics.put("window_seconds", windowSeconds);
                        metrics.put("target_flex_rom_deg", targetFlexRomDeg);
                        metrics.put("target_radial_rom_deg", targetRadialRomDeg);
                    } catch (Throwable e) {
                        recordErrorInternal(e);
                    }
                }
            }

            boolean neutralOk = relative.isCalibrated();
            boolean axisOk = axisCalib != null;
            String calibHint;
            if (!neutralOk) calibHint = "未标定：先记录中立位，再做掌屈/桡偏轴向标定";
            else if (!axisOk) calibHint = "已记录中立位；请完成掌屈轴与桡偏轴采集";
            else calibHint = "已标定：可输出掌屈/背伸/桡偏/尺偏角度";

            JSONObject calib = new JSONObject();
            calib.put("neutral", neutralOk);
            calib.put("axis", axisOk);
            calib.put("ready", neutralOk && axisOk);
            calib.put("hint", calibHint);

            JSONObject bias = new JSONObject();
            bias.put("ready", biasReady);
            bias.put("collecting", biasCollecting);
            bias.put("samples_hand", biasHand.sampleCount());
            bias.put("samples_forearm", biasForearm.sampleCount());
            bias.put("rejected", biasRejected);
            bias.put("reason", biasRejectReason);

            String sensorText;
            if (!isOnline) {
                if (disconnected || lastOnlineT == null) sensorText = "传感器未连接/无数据";
                else sensorText = String.format(Locale.US, "传感器数据中断（超过 %.1f 秒无新帧）", STALE_AFTER_SECONDS);
            } else {
                sensorText = "传感器在线";
            }

            String sourceText;
            if ("raw".equals(source)) {
                sourceText = "原始双 IMU（APP 内 Mahony 融合" + (biasReady ? "，零偏已校准" : "，零偏未校准") + "）";
            } else if ("firmware".equals(source)) {
                sourceText = "固件四元数帧（零偏/Mahony 由固件完成）";
            } else {
                sourceText = "暂无数据";
            }

            Double fps = null;
            if (recentTimes.size() >= 2) {
                double span = recentTimes.peekLast() - recentTimes.peekFirst();
                if (span > 0) fps = (recentTimes.size() - 1) / span;
            }

            JSONObject quality = new JSONObject();
            quality.put("frames_total", framesTotal);
            quality.put("dropped_frames", droppedFrames);
            quality.put("last_gap_ms", lastGapMs == null ? JSONObject.NULL : r2(lastGapMs));
            quality.put("stale_ms", staleMs == null ? JSONObject.NULL : r2(staleMs));
            quality.put("fps", fps == null ? JSONObject.NULL : r2(fps));
            quality.put("error", error);
            quality.put("error_count", errorCount);

            out.put("sensor_online", isOnline);
            out.put("sensor_text", sensorText);
            out.put("source", source);
            out.put("source_text", sourceText);
            out.put("bias", bias);
            out.put("calibration", calib);
            out.put("angles", angles == null ? JSONObject.NULL : angles);
            out.put("metrics", metrics == null ? JSONObject.NULL : metrics);
            out.put("quality", quality);
            out.put("disclaimer", DISCLAIMER);
        } catch (Throwable e) {
            recordErrorInternal(e);
            try { out.put("error", error); } catch (Exception ignored) { }
        }
        return out;
    }
}
