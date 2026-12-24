package com.example.tendonai.motion;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 双点误差鲁棒腕负荷与损伤风险计算器（DAER-WLIR 精简落地版）。
 *
 * 依据《基于手腕与手掌有误差加速度的腕部负荷计算及损伤可能性判定算法》：
 *   Step 1 刚体残差门控（χ² 检验）→ 佩戴松动/传感器异常时输出「不可判定」
 *   Step 2 共模/差模分解 + 归一化 α_n / ω_n
 *   Step 3 归一化瞬时负荷率 L(t) = [α_n + λ·ω_n] × F_est × P(θ) × [1 + κ·H_rep]
 *   Step 4 带恢复的累积剂量 D_t = D_{t-1}·exp(−Δt/τ_rest) + L(t)·Δt
 *   Step 5 蒙特卡洛 N=500 误差传播 → L(t) 与 D_t 的 90% 区间 + 相对不确定度门控
 *
 * 本项目的简化前提（与硬件能力对齐）：
 *   - 不计算握力：F_est 固定为 1.0（输出为相对负荷指数，非 %MVC 绝对剂量）；
 *   - 两片 MPU6050 由同一 ESP32-C3 在同一 50Hz tick 背靠背读取（间隔 100µs），
 *     Δt 互相关对齐可省略，仅作为蒙特卡洛中的微小不确定度源；
 *   - 无个体标定与临床标签，只输出风险筛查指数与置信区间，不作临床诊断。
 *
 * 纯 Java、确定性伪随机（可复现），不依赖 Android SDK，单帧 O(1)，蒙特卡洛按节流周期触发。
 */
public final class WristLoadCalculator {

    public static final int    MONTE_CARLO_N        = 500;
    public static final double LEVER_ARM_M          = 0.065;    // 前臂→手背约 6.5cm
    public static final double TAU_REST_SEC         = 1800.0;   // τ_rest 初值 30min
    public static final double DELTA_THETA_DEG      = 5.0;      // 姿态估计偏差初值
    public static final double SIGMA_NOISE_MPS2     = 0.15;     // 加速度计白噪声
    public static final double SIGMA_BIAS_MPS2      = 0.20;     // 零偏残差
    public static final double DELTA_T_SEC          = 0.0001;   // I2C 背靠背 100µs
    public static final double CHI2_LIMIT_99        = 11.345;   // 3 自由度 99% 卡方阈值
    public static final double REL_UNC_LIMIT        = 0.35;     // σ_L / L_mean 上限
    public static final double ALPHA_NORM           = 16000.0;  // 屈伸峰值角加速度 °/s²
    public static final double OMEGA_NORM           = 1000.0;   // 屈伸峰值角速度 °/s
    public static final double LAMBDA               = 0.6;      // 速度/加速度权重
    public static final double KAPPA                = 0.3;      // 重复频率权重
    public static final double REST_L_THRESHOLD     = 0.05;
    public static final double MC_INTERVAL_SEC      = 0.4;      // 2.5Hz 重算区间，避免每帧 500 次
    private static final double G                   = 9.81;
    private static final double RAD2DEG             = 180.0 / Math.PI;
    private static final double DEG2RAD             = Math.PI / 180.0;

    public static final class Result {
        public final boolean determinable;
        public final String  reason;
        public final double  loadRate;       // 当前 L(t)
        public final double  loadLow90;      // L(t) 90% 区间下界
        public final double  loadHigh90;     // L(t) 90% 区间上界
        public final double  dose;           // 累积剂量 D_t
        public final double  doseLow90;
        public final double  doseHigh90;
        public final double  chi2;           // 刚体残差卡方统计量
        public final double  relUncertainty; // σ_L / L_mean
        public final double  postureGain;    // P(θ)
        public final double  p75Accel;       // 窗口内 P75 差模切向加速度（m/s²）
        public final double  highFlexRatio;  // 窗口内 >45° 屈腕时间占比
        public final int     mcSamples;      // 有效蒙特卡洛次数
        public final long    timestampSec;

        Result(boolean determinable, String reason, double loadRate,
               double loadLow90, double loadHigh90, double dose,
               double doseLow90, double doseHigh90, double chi2,
               double relUncertainty, double postureGain, double p75Accel,
               double highFlexRatio, int mcSamples, long timestampSec) {
            this.determinable = determinable;
            this.reason = reason;
            this.loadRate = loadRate;
            this.loadLow90 = loadLow90;
            this.loadHigh90 = loadHigh90;
            this.dose = dose;
            this.doseLow90 = doseLow90;
            this.doseHigh90 = doseHigh90;
            this.chi2 = chi2;
            this.relUncertainty = relUncertainty;
            this.postureGain = postureGain;
            this.p75Accel = p75Accel;
            this.highFlexRatio = highFlexRatio;
            this.mcSamples = mcSamples;
            this.timestampSec = timestampSec;
        }
    }

    private static final class Sample {
        final double dt, alphaDmDeg, alphaGyroDeg, omegaDeg, thetaDeg, repRate, gain, dmTangential;
        Sample(double dt, double alphaDmDeg, double alphaGyroDeg, double omegaDeg,
               double thetaDeg, double repRate, double gain, double dmTangential) {
            this.dt = dt;
            this.alphaDmDeg = alphaDmDeg;
            this.alphaGyroDeg = alphaGyroDeg;
            this.omegaDeg = omegaDeg;
            this.thetaDeg = thetaDeg;
            this.repRate = repRate;
            this.gain = gain;
            this.dmTangential = dmTangential;
        }
    }

    private final double windowSeconds;
    private final ArrayDeque<Sample> window = new ArrayDeque<>();
    private double dose;
    private double chi2;
    private double lastRelUnc;
    private double loadLow90, loadHigh90, doseLow90, doseHigh90;
    private int mcValid;
    private boolean determinable = true;
    private String reason = "ok";
    private Result lastResult;

    private double leverArmM = LEVER_ARM_M;
    private double deltaThetaDeg = DELTA_THETA_DEG;
    private double sigmaNoise = SIGMA_NOISE_MPS2;
    private double sigmaBias = SIGMA_BIAS_MPS2;
    private double deltaTSec = DELTA_T_SEC;
    private double fEst = 1.0;

    private long lastTsMs = -1L;
    private double[] prevOmegaRad;   // {x,y,z} 手背角速度 rad/s
    private double[] prevAlphaRad;   // {x,y,z} 低通后的角加速度 rad/s²
    private long lastPeakAt = -1L;
    private boolean pendingPeak;
    private double repRate;
    private double lastE;            // 最近一帧刚体残差模长 m/s²
    private long lastMcAt = -1L;
    private long rngState = 0x5DEECE66DL;

    public WristLoadCalculator() { this(2.0); }

    public WristLoadCalculator(double windowSeconds) {
        this.windowSeconds = windowSeconds;
    }

    /** 最近一次计算结果；尚未收到原始双点帧时返回 null。 */
    public Result lastResult() { return lastResult; }

    /** 允许按实测标定结果覆盖误差参数与杠杆臂（r、δθ、σ_n、σ_b、Δt、F_est）。 */
    public void setCalibration(double leverArmM, double deltaThetaDeg,
                               double sigmaNoise, double sigmaBias,
                               double deltaTSec, double fEst) {
        this.leverArmM = leverArmM > 0 ? leverArmM : LEVER_ARM_M;
        this.deltaThetaDeg = Math.max(0, deltaThetaDeg);
        this.sigmaNoise = Math.max(0.01, sigmaNoise);
        this.sigmaBias = Math.max(0, sigmaBias);
        this.deltaTSec = Math.max(0, deltaTSec);
        this.fEst = fEst > 0 ? fEst : 1.0;
    }

    public void reset() {
        window.clear();
        dose = 0; chi2 = 0; lastRelUnc = 0; lastE = 0;
        loadLow90 = loadHigh90 = doseLow90 = doseHigh90 = 0;
        mcValid = 0; determinable = true; reason = "ok";
        lastResult = null; lastTsMs = -1L; lastMcAt = -1L;
        prevOmegaRad = null; prevAlphaRad = null;
        lastPeakAt = -1L; pendingPeak = false; repRate = 0;
        prevDeg = 0; prevPrevDeg = 0; hasPrev = false;
    }

    /**
     * 处理一帧成对的原始双 IMU 样本。
     *
     * @param tMs           帧时间戳 ms（单调递增）
     * @param handAccel     手背/远端加速度 m/s²（a_P）
     * @param handGyro      手背/远端角速度 deg/s（ω_P）
     * @param forearmAccel  前臂/近端加速度 m/s²（a_W）
     * @param forearmGyro   前臂/近端角速度 deg/s（ω_W）
     * @param thetaDeg      腕屈伸角（°，屈曲为正、背伸为负）
     */
    public Result onSample(long tMs, float[] handAccel, float[] handGyro,
                           float[] forearmAccel, float[] forearmGyro, double thetaDeg) {
        if (handAccel == null || handGyro == null || forearmAccel == null || forearmGyro == null
                || handAccel.length < 3 || handGyro.length < 3
                || forearmAccel.length < 3 || forearmGyro.length < 3) {
            return lastResult;
        }
        double dt = 0.02;
        if (lastTsMs > 0) {
            long gap = tMs - lastTsMs;
            if (gap > 0 && gap < 200L) dt = gap / 1000.0;
            else { prevOmegaRad = null; prevAlphaRad = null; }
        }
        lastTsMs = tMs;

        double[] wP = {handGyro[0] * DEG2RAD, handGyro[1] * DEG2RAD, handGyro[2] * DEG2RAD};
        double[] wW = {forearmGyro[0] * DEG2RAD, forearmGyro[1] * DEG2RAD, forearmGyro[2] * DEG2RAD};

        // 角加速度：陀螺差分 + 一阶低通（50Hz 下约 20Hz 截止）
        double[] alphaRad = {0, 0, 0};
        if (prevOmegaRad != null) {
            for (int i = 0; i < 3; i++) {
                double raw = (wP[i] - prevOmegaRad[i]) / dt;
                alphaRad[i] = prevAlphaRad == null ? raw
                        : 0.30 * raw + 0.70 * prevAlphaRad[i];
            }
        }
        prevOmegaRad = wP;
        prevAlphaRad = alphaRad;

        // Step 1 刚体残差 e = a_P − a_W − (α×r + ω×(ω×r))，r 沿手背局部 z 轴
        double r = leverArmM;
        double ax = alphaRad[0], ay = alphaRad[1];
        double wx = wP[0], wy = wP[1], wz = wP[2];
        double cross1x = ay * r, cross1y = -ax * r;
        double cross2x = wz * wx * r, cross2y = wz * wy * r, cross2z = -(wx * wx + wy * wy) * r;
        double ex = (handAccel[0] - forearmAccel[0]) - (cross1x + cross2x);
        double ey = (handAccel[1] - forearmAccel[1]) - (cross1y + cross2y);
        double ez = (handAccel[2] - forearmAccel[2]) - cross2z;
        lastE = Math.sqrt(ex * ex + ey * ey + ez * ez);

        double gProj = G * Math.sin(Math.min(45.0, deltaThetaDeg) * DEG2RAD);
        double syncErr = G * Math.min(0.02, deltaTSec) * Math.sqrt(wx * wx + wy * wy + wz * wz) * r / Math.max(0.01, dt);
        double sigmaE2 = 2 * sigmaNoise * sigmaNoise + 2 * sigmaBias * sigmaBias
                + gProj * gProj + syncErr * syncErr;
        chi2 = sigmaE2 > 1e-9 ? (lastE * lastE) / sigmaE2 : 0.0;

        // Step 2 共模/差模与归一化特征：a_dm 切向投影 → α_FE，与陀螺互补滤波
        double dmx = forearmAccel[0] == 0 ? 0 : handAccel[0] - forearmAccel[0];
        double dmy = handAccel[1] - forearmAccel[1];
        double dmTangential = Math.sqrt(dmx * dmx + dmy * dmy);
        double alphaDmDeg = (dmTangential / r) * RAD2DEG;
        double alphaGyroDeg = Math.sqrt(ax * ax + ay * ay) * RAD2DEG;
        double alphaFe = 0.6 * alphaDmDeg + 0.4 * alphaGyroDeg;
        double omegaFe = Math.sqrt(
                (handGyro[0] - forearmGyro[0]) * (handGyro[0] - forearmGyro[0])
                + (handGyro[1] - forearmGyro[1]) * (handGyro[1] - forearmGyro[1])
                + (handGyro[2] - forearmGyro[2]) * (handGyro[2] - forearmGyro[2]));

        // 重复频率：三点峰检测，幅度 >12°、间隔 >180ms，0.5s 内不重复计
        if (hasPrev && prevDeg > 12.0 && prevDeg >= prevPrevDeg && prevDeg > thetaDeg) {
            if (!pendingPeak && (lastPeakAt < 0 || tMs - lastPeakAt >= 180L)) {
                if (lastPeakAt >= 0) {
                    double rate = 1000.0 / Math.max(180.0, tMs - lastPeakAt);
                    repRate = repRate * 0.7 + rate * 0.3;
                }
                lastPeakAt = tMs;
                pendingPeak = true;
            }
        } else if (thetaDeg < 6.0) {
            pendingPeak = false;
        }
        prevPrevDeg = prevDeg;
        prevDeg = thetaDeg;
        hasPrev = true;

        double gain = postureGain(thetaDeg);
        // Step 3 瞬时负荷率（F_est=1，输出相对负荷而非 %MVC）
        double loadRate = (alphaFe / ALPHA_NORM + LAMBDA * omegaFe / OMEGA_NORM)
                * fEst * gain * (1.0 + KAPPA * repRate);

        // Step 4 带恢复的累积剂量：静息段只衰减不累积
        double decay = Math.exp(-dt / TAU_REST_SEC);
        dose = dose * decay + (loadRate < REST_L_THRESHOLD ? 0.0 : loadRate * dt);

        window.addLast(new Sample(dt, alphaDmDeg, alphaGyroDeg, omegaFe,
                thetaDeg, repRate, gain, dmTangential));
        prune(tMs);

        // Step 5 蒙特卡洛误差传播（按 MC_INTERVAL_SEC 节流）
        boolean gateOk = chi2 <= CHI2_LIMIT_99;
        if (lastMcAt < 0 || tMs - lastMcAt >= (long) (MC_INTERVAL_SEC * 1000.0)) {
            runMonteCarlo(loadRate, tMs);
            lastMcAt = tMs;
        }
        boolean ok = gateOk && determinable;
        String rsn = !gateOk ? "刚体残差超限（佩戴松动或传感器异常）"
                : (!determinable ? reason : "ok");
        lastResult = new Result(ok, rsn, loadRate, loadLow90, loadHigh90,
                dose, doseLow90, doseHigh90, chi2, lastRelUnc,
                gain, p75DmTangential(), highFlexRatio(), mcValid, tMs);
        return lastResult;
    }

    /** 姿态惩罚 P(θ)：中立 1.0 / 45°背伸 1.4 / 45°屈腕 2.2 / 60°屈腕 2.8（文献初值）。 */
    public static double postureGain(double thetaDeg) {
        if (thetaDeg < 0) {
            return 1.0 + 0.4 * Math.min(1.0, Math.abs(thetaDeg) / 45.0);   // 背伸
        }
        if (thetaDeg <= 45.0) {
            return 1.0 + 1.2 * (thetaDeg / 45.0);                          // 屈腕 0~45°
        }
        return Math.min(3.0, 2.2 + 0.6 * ((thetaDeg - 45.0) / 15.0));      // 屈腕 45~60°+
    }

    /**
     * 蒙特卡洛 N=500：从 σ_n、σ_b、δθ、Δt 分布抽样，重算窗口内 L(t) 与 D_t，
     * 输出 90% 区间与相对不确定度；超限或invalidTrial过多则判「不可判定」。
     */
    private void runMonteCarlo(double currentLoad, long tMs) {
        List<Sample> snap = new ArrayList<>(window);
        if (snap.isEmpty()) {
            loadLow90 = loadHigh90 = currentLoad;
            doseLow90 = doseHigh90 = dose;
            lastRelUnc = 0;
            determinable = true;
            reason = "ok";
            mcValid = 0;
            return;
        }
        double[] loads = new double[MONTE_CARLO_N];
        double[] doses = new double[MONTE_CARLO_N];
        int valid = 0;
        double gRef = G * Math.sin(Math.min(45.0, deltaThetaDeg) * DEG2RAD);
        double sigmaE2 = 2 * sigmaNoise * sigmaNoise + 2 * sigmaBias * sigmaBias + gRef * gRef;
        double sigmaE = Math.sqrt(sigmaE2);

        // 先从点估计剂量中扣掉当前窗口的贡献，避免蒙特卡洛重放窗口时重复累计
        double pointWindowDose = 0;
        for (Sample s : snap) {
            pointWindowDose = pointWindowDose * Math.exp(-s.dt / TAU_REST_SEC)
                    + pointLoad(s) * s.dt;
        }
        double baseDose = Math.max(0.0, dose - pointWindowDose);
        for (int k = 0; k < MONTE_CARLO_N; k++) {
            // 有符号随机扰动：噪声/零偏/姿态误差/时间差围绕真实值起伏，而非单向叠加
            double dTheta = gauss() * deltaThetaDeg;
            double dNoise = gauss() * sigmaNoise;
            double dBias  = gauss() * sigmaBias;
            double dT     = gauss() * deltaTSec;
            double gPerturb = G * Math.sin(Math.min(45.0, dTheta) * DEG2RAD);
            double accErr = 1.4142 * dNoise + dBias + gPerturb;
            double eTrial = lastE + gauss() * sigmaE;
            double dChi2 = eTrial * eTrial / Math.max(1e-9, sigmaE2);
            if (dChi2 > CHI2_LIMIT_99 * 1.2) continue;   // 该次抽样判为不可信

            double dTrial = baseDose * Math.exp(-windowSeconds / TAU_REST_SEC);
            double lTrial = 0;
            for (Sample s : snap) {
                // 绕点估计做对称扰动，最后再对 L 截 0，避免「幅值取 max(0)」造成区间整体上偏
                double alphaPert = s.alphaDmDeg + accErr / leverArmM * RAD2DEG;
                double alphaFe = 0.6 * alphaPert + 0.4 * s.alphaGyroDeg;
                double omegaPert = s.omegaDeg * (1.0 + Math.min(2.0, dT / Math.max(1e-4, s.dt)));
                double gainPert = postureGain(s.thetaDeg + dTheta);
                double l = Math.max(0.0, (alphaFe / ALPHA_NORM + LAMBDA * omegaPert / OMEGA_NORM)
                        * fEst * gainPert * (1.0 + KAPPA * s.repRate));
                dTrial = dTrial * Math.exp(-s.dt / TAU_REST_SEC) + l * s.dt;
                lTrial = l;
            }
            loads[valid] = lTrial;
            doses[valid] = dTrial;
            valid++;
        }
        mcValid = valid;
        if (valid < MONTE_CARLO_N / 2) {
            determinable = false;
            reason = "蒙特卡洛有效样本不足（误差过大）";
            loadLow90 = loadHigh90 = currentLoad;
            doseLow90 = doseHigh90 = dose;
            lastRelUnc = 1.0;
            return;
        }
        Arrays.sort(loads, 0, valid);
        Arrays.sort(doses, 0, valid);
        loadLow90  = loads[(int) (0.05 * (valid - 1))];
        loadHigh90 = loads[(int) (0.95 * (valid - 1))];
        doseLow90  = doses[(int) (0.05 * (valid - 1))];
        doseHigh90 = doses[(int) (0.95 * (valid - 1))];

        double mean = 0;
        for (int i = 0; i < valid; i++) mean += loads[i];
        mean /= valid;
        double sigma = (loadHigh90 - loadLow90) / (2.0 * 1.645);
        lastRelUnc = mean > 1e-6 ? sigma / mean : 0.0;
        if (lastRelUnc > REL_UNC_LIMIT) {
            determinable = false;
            reason = String.format(Locale.CHINA, "相对不确定度 %.0f%% 超过 %.0f%% 上限",
                    lastRelUnc * 100, REL_UNC_LIMIT * 100);
        } else {
            determinable = true;
            reason = "ok";
        }
    }

    private void prune(long tMs) {
        // 按累计有效时长裁剪 2s 滑窗，同时设 400 帧上限兜底
        double acc = 0;
        while (window.size() > 3) {
            acc += window.peekFirst().dt;
            if (acc > windowSeconds || window.size() > 400) window.pollFirst();
            else break;
        }
    }

    private double pointLoad(Sample s) {
        double alphaFe = 0.6 * s.alphaDmDeg + 0.4 * s.alphaGyroDeg;
        return Math.max(0.0, (alphaFe / ALPHA_NORM + LAMBDA * s.omegaDeg / OMEGA_NORM)
                * fEst * s.gain * (1.0 + KAPPA * s.repRate));
    }

    private double p75DmTangential() {
        if (window.isEmpty()) return 0;
        double[] v = new double[window.size()];
        int i = 0;
        for (Sample s : window) v[i++] = s.dmTangential;
        Arrays.sort(v);
        return v[(int) (0.75 * (v.length - 1))];
    }

    private double highFlexRatio() {
        if (window.isEmpty()) return 0;
        int hit = 0;
        for (Sample s : window) if (s.thetaDeg > 45.0) hit++;
        return (double) hit / window.size();
    }

    private double prevDeg, prevPrevDeg;
    private boolean hasPrev;

    // 确定性 LCG + Box-Muller，保证同一输入序列可复现
    private double uniform() {
        rngState = (rngState * 6364136223846793005L + 1442695040888963407L) & 0x7FFFFFFFFFFFFFFFL;
        return Math.max(1e-12, (rngState >>> 11) / (double) (1L << 53));
    }

    private double gauss() {
        double u = uniform();
        return Math.sqrt(-2.0 * Math.log(u)) * Math.cos(2.0 * Math.PI * uniform());
    }
}
