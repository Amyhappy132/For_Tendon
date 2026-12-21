package com.example.tendonai.data;

import com.example.tendonai.ble.BleProtocol;

import java.util.ArrayDeque;

/**
 * 从现有 50Hz 双 MPU6050 帧中挖掘的动作衍生特征（零硬件改动）。
 *
 * 全部基于已下发的 q0/qJoint/jointDeg/roll/pitch/frameCounter 计算：
 *   - 角速度 / 角加速度峰值：区分静态负荷与瞬时冲击
 *   - 屈伸往复周期数：重复动作负荷（腱鞘炎核心诱因）
 *   - yaw（由 q0 补算）与前臂姿态组合暴露
 *   - 高频微颤能量：疲劳性震颤线索
 *   - 最长不良姿态持续、低负荷间歇占比
 *   - 基于帧序号跳号与帧间隔的数据质量分（识别佩戴松动/断连）
 *
 * 实例由 MetricsStore 持有，按天重置；所有计算在主线程完成，单帧 O(1)。
 */
public final class MotionFeatures {

    private static final int WINDOW = 120;                 // ~2.4s @50Hz
    private static final float CYCLE_MIN_AMP = 12f;        // 计一次往复的最小峰值角度
    private static final long CYCLE_MIN_GAP_MS = 180L;     // 两个峰最小间隔，防抖
    private static final float TREMOR_MAX_DEG = 30f;       // 大幅动作不计入微颤

    /** 供 Metrics 携带的一次快照（纯值对象）。 */
    public static final class Snapshot {
        public final float peakAngVel;
        public final float peakAngAcc;
        public final float avgYaw;
        public final float tremorEnergy;
        public final int cycles;
        public final long deviationComboMs;
        public final long maxStaticMs;
        public final long restMs;
        public final int dataQuality;

        Snapshot(float vel, float acc, float yaw, float tremor, int cycles,
                 long combo, long staticMs, long restMs, int quality) {
            this.peakAngVel = vel;
            this.peakAngAcc = acc;
            this.avgYaw = yaw;
            this.tremorEnergy = tremor;
            this.cycles = cycles;
            this.deviationComboMs = combo;
            this.maxStaticMs = staticMs;
            this.restMs = restMs;
            this.dataQuality = quality;
        }
    }

    private final ArrayDeque<Float> degWindow = new ArrayDeque<>(WINDOW);
    private float prevDeg;
    private float prevPrevDeg;
    private boolean hasPrev;
    private long lastPeakAt;
    private boolean pendingPeak;

    private float peakAngVel;
    private float peakAngAcc;
    private double sumYaw;
    private int yawFrames;
    private double tremorSumSq;
    private int tremorCount;
    private int cycles;
    private long deviationComboMs;
    private long curStaticMs;
    private long maxStaticMs;
    private long restMs;
    private int frameGaps;
    private int counterDrops;
    private int lastCounter = -1;
    private long lastFrameMs;

    public void reset() {
        degWindow.clear();
        hasPrev = false;
        pendingPeak = false;
        lastPeakAt = 0L;
        prevDeg = 0f;
        prevPrevDeg = 0f;
        peakAngVel = 0f;
        peakAngAcc = 0f;
        sumYaw = 0d;
        yawFrames = 0;
        tremorSumSq = 0d;
        tremorCount = 0;
        cycles = 0;
        deviationComboMs = 0L;
        curStaticMs = 0L;
        maxStaticMs = 0L;
        restMs = 0L;
        frameGaps = 0;
        counterDrops = 0;
        lastCounter = -1;
        lastFrameMs = 0L;
    }

    /** 每帧调用一次；dtMs 为帧间隔（0 表示断连空档，不计入时长）。 */
    public void onFrame(BleProtocol.ImuFrame f, long dtMs) {
        if (f == null) return;
        float deg = Math.abs(f.jointDeg);
        double seconds = dtMs / 1000.0;

        // 1) 角速度 / 角加速度（用窗口峰值，避免单帧尖峰误判）
        if (dtMs > 0 && dtMs <= 200L && hasPrev) {
            float vel = Math.abs((deg - prevDeg) / (float) seconds);
            float acc = Math.abs((vel - peakAngVel) / (float) seconds);
            if (vel > peakAngVel) peakAngVel = vel;
            if (acc > peakAngAcc) peakAngAcc = acc;
        }

        // 2) 往复周期：三点峰检测，幅度 > 12° 且间隔 > 180ms
        if (hasPrev && prevDeg > CYCLE_MIN_AMP && prevDeg >= prevPrevDeg && prevDeg > deg) {
            long now = System.currentTimeMillis();
            if (!pendingPeak && now - lastPeakAt >= CYCLE_MIN_GAP_MS) {
                cycles++;
                lastPeakAt = now;
                pendingPeak = true;
            }
        } else if (deg < CYCLE_MIN_AMP * 0.5f) {
            pendingPeak = false;
        }

        // 3) 高频微颤：二阶差分能量（只统计小幅动作，剔除明显屈伸）
        if (hasPrev && deg < TREMOR_MAX_DEG) {
            float dd = deg - 2f * prevDeg + prevPrevDeg;
            tremorSumSq += dd * dd;
            tremorCount++;
        }

        // 4) yaw（由近端四元数补算，近似欧拉角；纯 IMU 有慢漂，仅作短时参考）
        if (f.q0 != null && f.q0.length == 4) {
            float x = f.q0[0], y = f.q0[1], z = f.q0[2], w = f.q0[3];
            double yaw = Math.toDegrees(Math.atan2(2.0 * (w * z + x * y),
                    1.0 - 2.0 * (y * y + z * z)));
            sumYaw += yaw;
            yawFrames++;
        }

        // 5) 复合姿态暴露 / 最长不良姿态 / 低负荷间歇
        if (dtMs > 0 && dtMs <= 200L) {
            if (Math.abs(f.roll) > Metrics.ROLL_WARN && deg > Metrics.FLEX_THRESHOLD) {
                deviationComboMs += dtMs;
            }
            if (Metrics.postureLevel(deg, f.roll, f.pitch) != Metrics.POSTURE_OK) {
                curStaticMs += dtMs;
                if (curStaticMs > maxStaticMs) maxStaticMs = curStaticMs;
            } else {
                curStaticMs = 0L;
            }
            if (deg < 15f && (!f.hasPosture || Math.abs(f.roll) < Metrics.ROLL_WARN)) {
                restMs += dtMs;
            }
        } else if (dtMs > 200L) {
            frameGaps++;
            curStaticMs = 0L;
        }

        // 6) 帧序号跳号检测（CRC 错帧在 BleManager 已丢弃，跳号即数据缺口）
        if (lastCounter >= 0) {
            int diff = (f.frameCounter - lastCounter + 65536) % 65536;
            if (diff > 1 && diff < 30000) counterDrops += diff - 1;
        }
        lastCounter = f.frameCounter;
        lastFrameMs = System.currentTimeMillis();

        degWindow.addLast(deg);
        if (degWindow.size() > WINDOW) degWindow.removeFirst();
        prevPrevDeg = prevDeg;
        prevDeg = deg;
        hasPrev = true;
    }

    public Snapshot snapshot() {
        int penalty = Math.min(100, frameGaps * 4 + counterDrops * 3);
        int quality = Math.max(0, 100 - penalty);
        // 超过 2 秒没有新帧时，质量分进一步降级，防止界面显示「数据很好」
        if (lastFrameMs > 0L && System.currentTimeMillis() - lastFrameMs > 2000L) quality = 0;
        float tremor = tremorCount > 0 ? (float) Math.sqrt(tremorSumSq / tremorCount) : 0f;
        float yaw = yawFrames > 0 ? (float) (sumYaw / yawFrames) : 0f;
        return new Snapshot(peakAngVel, peakAngAcc, yaw, tremor, cycles,
                deviationComboMs, maxStaticMs, restMs, quality);
    }
}
