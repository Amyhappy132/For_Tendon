package com.example.tendonai.motion;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * ============================================================================
 * 腕负荷计算器（DAER-WLIR 精简落地版）——它到底做什么？
 * ============================================================================
 *
 * 【一句话】
 * 用「前臂 + 手背」两片 MPU6050 的原始加速度/角速度，算出此刻手腕承受了多大
 * 运动负荷，并告诉使用者「这个数可不可信、误差范围是多少」。
 *
 * 【和首页那个「今日负荷指数」有什么区别？】
 * 首页的 Metrics.loadScore 只用固件算好的角度 jointDeg：
 *     loadScore = 100 × (0.65 × 屈曲暴露占比 + 0.35 × 平均角/60)
 * 它回答「弯了多久、弯得多厉害」，但不知道你是慢慢弯还是猛地甩、也不校误差。
 *
 * 本计算器用的是 112B 扩展帧里的两片 IMU 原始数据，回答的是另一套问题：
 *     - 动作有多「急」：角加速度/角速度为主特征（流行病学证据最强）
 *     - 姿态有多「费腕」：屈腕 60° 对肌腱的负担约是中立位的 2.8 倍（乘性惩罚）
 *     - 重复得有多「密」：单位时间往复次数
 *     - 休息有没有「回血」：累积剂量会随时间指数衰减，而不是只增不减
 *     - 数据可不可信：佩戴松了/传感器异常就拒答「不可判定」，不报假分
 *
 * 两者目前并行存在，本计算器不替换首页 loadScore，主要用于「腕关节运动学」页面
 * 和风险筛查研究；它也不是临床诊断，不能判断是否真的得了腱鞘炎。
 *
 * 【数据从哪来、结果去哪看？】
 *   ESP32-C3 固件 0xBE 开启 112B 原始 IMU 扩展帧（默认关闭，需 MTU ≥ 112）
 *     → BleProtocol.ImuFrame 解析 rawAcc0/Gyro0(前臂) 与 rawAcc1/Gyro1(手背)
 *     → BleManager.handleFrame() 调 WristMotionEngine.addRawSample()
 *     → 本类 onSample() 逐帧计算
 *     → WristMotionEngine.loadSnapshot() 输出 JSON
 *     → WristMotionActivity 的 tvWmLoad 显示 L(t)、90% 区间、累积剂量和「不可判定」
 *   若未开启 112B 扩展帧（默认 64B 帧），本类不会收到数据，界面上不显示负荷卡。
 *
 * 【核心公式，按五步走】
 *   Step 1 刚体残差门控：前臂与手背由腕关节连成刚体，理论上必须满足
 *          e = a_P − a_W − (α×r + ω×(ω×r)) ≈ 0。
 *          表戴松、位置滑了、姿态偏了，e 会突然变大 → χ² 超限 → 判「不可判定」。
 *   Step 2 共模/差模：差模 a_P−a_W 提取腕部转动，归一化成 α_n、ω_n
 *          （分别除以人群峰值 16000 °/s²、1000 °/s，折算成「%最大能力」）。
 *   Step 3 瞬时负荷率：
 *          L(t) = [α_n + 0.6·ω_n] × F_est × P(θ) × [1 + 0.3·H_rep]
 *          P(θ) 是姿态放大倍数，H_rep 是每秒往复次数。
 *   Step 4 带恢复的累积剂量：
 *          D_t = D_{t−1}·exp(−Δt/1800s) + L(t)·Δt
 *          静息时只衰减不累积，体现肌腱「休息能回血」。
 *   Step 5 蒙特卡洛误差传播：把 σ_n / σ_b / δθ / Δt 随机扰动 500 次重算，
 *          给出 L 与 D 的 90% 区间；相对不确定度 >35% 或残差超限 →「不可判定」。
 *
 * 【本项目的三条简化前提】
 *   1. 不计算握力：F_est 固定为 1.0，所以 L(t) 是「相对负荷指数」，不是 %MVC 绝对剂量；
 *   2. 跳过 Δt 互相关对齐：两片 MPU 由同一 ESP32-C3 在同一 50Hz tick 背靠背读取
 *      （间隔 100µs，比文档设定的无线双节点 10ms 小两个数量级），只把它留在误差项里；
 *   3. 无个体标定与临床标签：P(θ)、δθ、σ_n、σ_b 都是文献初值，需实测校准
 *      （见 setCalibration()），输出只作风险筛查与训练反馈，不作诊断。
 *
 * 【实现特点】
 *   纯 Java、不依赖 Android SDK，确定性伪随机（同一帧序列结果可复现），
 *   单帧 O(1)，500 次蒙特卡洛按 0.4s 节流（2.5Hz）执行，主线程无压力。
 */
public final class WristLoadCalculator {

    // ---------- 蒙特卡洛与置信门控参数（均为文献初值，可 setCalibration 覆盖） ----------
    /** 每 0.4 秒抽样重算 500 次，用 5%~95% 分位近似 90% 置信区间。 */
    public static final int    MONTE_CARLO_N        = 500;
    /** 前臂传感器到手背传感器的杠杆臂 r（米），用于刚体残差 α×r 和 ω×(ω×r)。 */
    public static final double LEVER_ARM_M          = 0.065;    // 约 6.5cm
    /** 恢复时间常数 τ_rest（秒）：休息时剂量按 exp(−Δt/τ) 衰减，30min 为初值。 */
    public static final double TAU_REST_SEC         = 1800.0;
    /** 姿态估计误差 δθ（度）：5° 会带来 g·sin5°≈0.85 m/s² 的重力投影假加速度。 */
    public static final double DELTA_THETA_DEG      = 5.0;
    /** 加速度计白噪声 σ_n（m/s²）与零偏残差 σ_b（m/s²），决定残差期望方差。 */
    public static final double SIGMA_NOISE_MPS2     = 0.15;
    public static final double SIGMA_BIAS_MPS2      = 0.20;
    /** 双点采样时间偏差 Δt（秒）：同 MCU 背靠背读 I2C 约 100µs。 */
    public static final double DELTA_T_SEC          = 0.0001;
    /** 刚体残差卡方 χ² 的 99% 拒绝阈值（3 自由度）；超过则判「不可判定」。 */
    public static final double CHI2_LIMIT_99        = 11.345;
    /** 相对不确定度 σ_L / L_mean 上限，超过 35% 同样判「不可判定」。 */
    public static final double REL_UNC_LIMIT        = 0.35;

    // ---------- 负荷公式归一化与权重 ----------
    /** 人群屈伸峰值角加速度（°/s²）与峰值角速度（°/s），作归一化分母。 */
    public static final double ALPHA_NORM           = 16000.0;
    public static final double OMEGA_NORM           = 1000.0;
    /** λ：角速度项相对角加速度项的权重（文献 OR 加速度 6.05 vs 速度 3.8）。 */
    public static final double LAMBDA               = 0.6;
    /** κ：重复频率 H_rep 对负荷率的放大系数。 */
    public static final double KAPPA                = 0.3;
    /** 瞬时负荷低于此值视为静息段，只衰减不累积剂量。 */
    public static final double REST_L_THRESHOLD     = 0.05;
    /** 蒙特卡洛重算间隔（秒）：50Hz 下每 20 帧算一次，避免每帧 500 次。 */
    public static final double MC_INTERVAL_SEC      = 0.4;

    private static final double G                   = 9.81;
    private static final double RAD2DEG             = 180.0 / Math.PI;
    private static final double DEG2RAD             = Math.PI / 180.0;

    /**
     * 一帧的计算结果（只读快照）。
     *
     * 阅读顺序建议：先看 determinable / reason 判断能不能信，再看 loadRate 与其
     * 90% 区间，最后看 dose（累积剂量）和 chi2 / relUncertainty（可信度指标）。
     */
    public static final class Result {
        /** 是否可判定：false 时界面应显示「不可判定」并展示 reason，不要展示分数。 */
        public final boolean determinable;
        /** 判定说明："ok" 或不可判定原因（刚体残差超限 / 不确定度超限 / 样本不足）。 */
        public final String  reason;
        /** 瞬时负荷率 L(t)，相对指数（F_est=1，不是 %MVC）；越大说明此刻腕部越费力。 */
        public final double  loadRate;
        /** L(t) 的 90% 置信区间下界（蒙特卡洛 5% 分位）。 */
        public final double  loadLow90;
        /** L(t) 的 90% 置信区间上界（蒙特卡洛 95% 分位）。 */
        public final double  loadHigh90;
        /** 带恢复的累积剂量 D_t：静止时会缓慢衰减，不会一直累加。 */
        public final double  dose;
        /** D_t 的 90% 区间下界。 */
        public final double  doseLow90;
        /** D_t 的 90% 区间上界。 */
        public final double  doseHigh90;
        /** 刚体残差卡方值：越小越符合物理约束，>11.345 说明佩戴松动或传感器异常。 */
        public final double  chi2;
        /** 相对不确定度 σ_L / L_mean：>0.35 判不可判定。 */
        public final double  relUncertainty;
        /** 当前姿态放大倍数 P(θ)：中立 1.0，60° 屈腕约 2.8。 */
        public final double  postureGain;
        /** 2s 窗口内差模切向加速度的 P75 分位（m/s²），稳健性补充指标。 */
        public final double  p75Accel;
        /** 2s 窗口内腕屈伸 >45° 的时间占比（0~1）。 */
        public final double  highFlexRatio;
        /** 本次蒙特卡洛中通过残差检验的有效抽样次数（最多 500）。 */
        public final int     mcSamples;
        /** 该帧时间戳（ms），与传入的 tMs 一致。 */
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

    /** 2s 滑窗里保存的一帧特征快照，供蒙特卡洛反复重放，避免重算原始向量。 */
    private static final class Sample {
        final double dt;            // 帧间隔（秒）
        final double alphaDmDeg;    // 差模推算的屈伸角加速度（°/s²）
        final double alphaGyroDeg;  // 陀螺差分推算的角加速度（°/s²）
        final double omegaDeg;      // 双点相对角速度（°/s）
        final double thetaDeg;      // 腕屈伸角（°）
        final double repRate;       // 平滑后的往复频率（次/秒）
        final double gain;          // 姿态惩罚 P(θ)
        final double dmTangential;  // 差模切向加速度幅值（m/s²）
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

    /** 蒙特卡洛重放窗口长度（秒），默认 2s，与文档的 2s 滑窗一致。 */
    private final double windowSeconds;
    /** 最近 windowSeconds 秒的特征队列。 */
    private final ArrayDeque<Sample> window = new ArrayDeque<>();
    private double dose;            // 当前累积剂量 D_t
    private double chi2;            // 当前帧刚体残差 χ²
    private double lastRelUnc;      // 最近一次蒙特卡洛的相对不确定度 σ_L/L_mean
    private double loadLow90, loadHigh90, doseLow90, doseHigh90;  // 最近一次 90% 区间
    private int mcValid;            // 最近一次蒙特卡洛有效次数
    private boolean determinable = true;   // 蒙特卡洛门控结果
    private String reason = "ok";          // 门控原因
    private Result lastResult;             // 最近一帧完整结果

    // 可由 setCalibration() 按实测覆盖的误差/杠杆臂参数
    private double leverArmM = LEVER_ARM_M;
    private double deltaThetaDeg = DELTA_THETA_DEG;
    private double sigmaNoise = SIGMA_NOISE_MPS2;
    private double sigmaBias = SIGMA_BIAS_MPS2;
    private double deltaTSec = DELTA_T_SEC;
    private double fEst = 1.0;

    private long lastTsMs = -1L;
    private double[] prevOmegaRad;   // 上一帧手背角速度 {x,y,z} rad/s，用于差分求 α
    private double[] prevAlphaRad;   // 上一帧低通后的角加速度 {x,y,z} rad/s²
    private long lastPeakAt = -1L;   // 上一次检测到往复峰的时间戳
    private boolean pendingPeak;     // 防止同一次屈伸峰被重复计数
    private double repRate;          // 平滑后的往复频率（次/秒）
    private double lastE;            // 最近一帧刚体残差模长 |e|（m/s²）
    private long lastMcAt = -1L;     // 上次跑蒙特卡洛的时间戳，用于 0.4s 节流
    private long rngState = 0x5DEECE66DL;  // 确定性伪随机种子

    /** 默认 2s 滑窗。 */
    public WristLoadCalculator() { this(2.0); }

    /** @param windowSeconds 蒙特卡洛重放窗口长度（秒） */
    public WristLoadCalculator(double windowSeconds) {
        this.windowSeconds = windowSeconds;
    }

    /** 最近一次计算结果；尚未收到原始双点帧时返回 null。 */
    public Result lastResult() { return lastResult; }

    /**
     * 按实测标定结果覆盖误差参数，让置信门控与区间贴合真实硬件。
     * 标定方法见算法文档表 7：静态 6 面标定测 δθ/σ_b，已知角度与质量握持测 r，双点同步测 Δt。
     * 不调用本方法时使用类顶部的文献初值。
     */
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

    /** 清空累积剂量、滑窗、置信状态与峰检测状态（换会话/断线重连时调用）。 */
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
     * 【主入口】每收到一帧 112B 原始双 IMU 数据调用一次，返回该帧的负荷与可信度。
     *
     * 为什么需要「成对」输入：手臂整体平移和大部分传感器误差在两片 MPU 上是共模的，
     * 相减即可抵消；而腕关节转动是差模的，会被保留下来。这样即使手臂跟着身体晃动，
     * 也不会被错算成手腕负荷。
     *
     * @param tMs           帧时间戳 ms（单调递增；断连空档会重置差分状态）
     * @param handAccel     手背/远端加速度 m/s²（文档中的 a_P）
     * @param handGyro      手背/远端角速度 deg/s（文档中的 ω_P）
     * @param forearmAccel  前臂/近端加速度 m/s²（文档中的 a_W）
     * @param forearmGyro   前臂/近端角速度 deg/s（文档中的 ω_W）
     * @param thetaDeg      腕屈伸角（°，屈曲为正、背伸为负；来自同一帧的 jointDeg）
     * @return 只读结果快照；入参非法时返回上一次结果
     */
    public Result onSample(long tMs, float[] handAccel, float[] handGyro,
                           float[] forearmAccel, float[] forearmGyro, double thetaDeg) {
        if (handAccel == null || handGyro == null || forearmAccel == null || forearmGyro == null
                || handAccel.length < 3 || handGyro.length < 3
                || forearmAccel.length < 3 || forearmGyro.length < 3) {
            return lastResult;
        }
        // 帧间隔 dt：用实测时间戳而不是写死 20ms；断连 >200ms 时丢弃上一帧差分状态
        double dt = 0.02;
        if (lastTsMs > 0) {
            long gap = tMs - lastTsMs;
            if (gap > 0 && gap < 200L) dt = gap / 1000.0;
            else { prevOmegaRad = null; prevAlphaRad = null; }
        }
        lastTsMs = tMs;

        // deg/s → rad/s：物理公式 α×r、ω×(ω×r) 要求弧度制
        double[] wP = {handGyro[0] * DEG2RAD, handGyro[1] * DEG2RAD, handGyro[2] * DEG2RAD};
        double[] wW = {forearmGyro[0] * DEG2RAD, forearmGyro[1] * DEG2RAD, forearmGyro[2] * DEG2RAD};

        // 角加速度 α = Δω/Δt，再做一阶低通（50Hz 下约 20Hz 截止）压掉消费级陀螺噪声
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

        // ===== Step 1：刚体残差门控（「数据体检」）=====
        // 前臂与手背由腕关节刚性连接，杠杆臂 r 沿手背局部 z 轴时：
        //   a_P 理论值 = a_W + α×r + ω×(ω×r)
        // 实测 a_P 与理论值之差 e 就是「不自洽」的部分：
        //   佩戴牢 → e 只剩噪声；表松/滑位/姿态偏 → e 暴涨，此时宁可不报分。
        double r = leverArmM;
        double ax = alphaRad[0], ay = alphaRad[1];
        double wx = wP[0], wy = wP[1], wz = wP[2];
        double cross1x = ay * r, cross1y = -ax * r;
        double cross2x = wz * wx * r, cross2y = wz * wy * r, cross2z = -(wx * wx + wy * wy) * r;
        double ex = (handAccel[0] - forearmAccel[0]) - (cross1x + cross2x);
        double ey = (handAccel[1] - forearmAccel[1]) - (cross1y + cross2y);
        double ez = (handAccel[2] - forearmAccel[2]) - cross2z;
        lastE = Math.sqrt(ex * ex + ey * ey + ez * ez);

        // 残差「正常该有多大」：噪声 + 零偏 + 重力投影误差 g·sin(δθ) + 双点不同步误差
        double gProj = G * Math.sin(Math.min(45.0, deltaThetaDeg) * DEG2RAD);
        double syncErr = G * Math.min(0.02, deltaTSec) * Math.sqrt(wx * wx + wy * wy + wz * wz) * r / Math.max(0.01, dt);
        double sigmaE2 = 2 * sigmaNoise * sigmaNoise + 2 * sigmaBias * sigmaBias
                + gProj * gProj + syncErr * syncErr;
        // 卡方统计量 χ² = |e|²/σ_e²：超过 11.345（3 自由度 99% 阈值）说明这段数据不可信
        chi2 = sigmaE2 > 1e-9 ? (lastE * lastE) / sigmaE2 : 0.0;

        // ===== Step 2：共模/差模分解 + 归一化特征 =====
        // 差模 a_dm = a_P − a_W（共模平移已被抵消）；其切向分量除以杠杆臂 r 即屈伸角加速度
        double dmx = handAccel[0] - forearmAccel[0];
        double dmy = handAccel[1] - forearmAccel[1];
        double dmTangential = Math.sqrt(dmx * dmx + dmy * dmy);
        double alphaDmDeg = (dmTangential / r) * RAD2DEG;
        // 与陀螺差分互补：差模加速度不受陀螺漂移影响，陀螺不受重力投影影响，6:4 融合
        double alphaGyroDeg = Math.sqrt(ax * ax + ay * ay) * RAD2DEG;
        double alphaFe = 0.6 * alphaDmDeg + 0.4 * alphaGyroDeg;
        // 腕关节相对角速度：两片陀螺相减，排除前臂整体转动
        double omegaFe = Math.sqrt(
                (handGyro[0] - forearmGyro[0]) * (handGyro[0] - forearmGyro[0])
                + (handGyro[1] - forearmGyro[1]) * (handGyro[1] - forearmGyro[1])
                + (handGyro[2] - forearmGyro[2]) * (handGyro[2] - forearmGyro[2]));

        // 重复频率 H_rep：三点峰检测（幅度 >12°、间隔 >180ms，回到 <6° 才允许下一次），
        // 用指数平滑得到「每秒往复次数」，对应腱鞘炎核心诱因——重复动作负荷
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

        // ===== Step 3：归一化瞬时负荷率 L(t) =====
        // α_n=α_FE/16000、ω_n=ω_FE/1000 折算为「%人群最大能力」，弱化个体差异；
        // 再乘姿态放大倍数 P(θ) 和重复频率放大项 [1+κ·H_rep]，F_est=1 故为相对指数。
        double gain = postureGain(thetaDeg);
        double loadRate = (alphaFe / ALPHA_NORM + LAMBDA * omegaFe / OMEGA_NORM)
                * fEst * gain * (1.0 + KAPPA * repRate);

        // ===== Step 4：带恢复的累积剂量 D_t =====
        // 每帧先按 exp(−Δt/τ_rest) 衰减（组织恢复），再加本帧负荷×Δt；
        // 静息段（L < 0.05）只衰减不累积，避免「一直累加」把休息也算成暴露。
        double decay = Math.exp(-dt / TAU_REST_SEC);
        dose = dose * decay + (loadRate < REST_L_THRESHOLD ? 0.0 : loadRate * dt);

        window.addLast(new Sample(dt, alphaDmDeg, alphaGyroDeg, omegaFe,
                thetaDeg, repRate, gain, dmTangential));
        prune(tMs);

        // ===== Step 5：置信门控 + 蒙特卡洛 90% 区间 =====
        // 每帧都做 χ² 硬门控；500 次抽样按 0.4s 节流重算，避免 50Hz 下每帧 500 次。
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

    /**
     * 姿态惩罚 P(θ)：把「姿势越别扭，同样动作越费腕」量化为乘性系数（文献初值）。
     *
     * 依据（离体尸体生物力学，只能当初值而非活体安全阈值）：
     *   中立位       1.0   —— 第一鞘室内压 36.3 kPa，EPB 滑动阻力 <0.26 N
     *   45° 背伸     1.4   —— 鞘室内压 50.4/36.3 ≈ 1.39
     *   45° 屈腕     2.2   —— 鞘室内压 79.5/36.3 ≈ 2.19
     *   60° 屈腕     2.8   —— EPB 滑动阻力 0.51 N，剪切应变 80.3%（上限 3.0）
     *
     * @param thetaDeg 腕屈伸角（°，正=掌屈/屈腕，负=背伸）
     */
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
     * 蒙特卡洛误差传播（Step 5）：回答「这个负荷数有多可信」。
     *
     * 做法：把 δθ（姿态偏差）、σ_n（噪声）、σ_b（零偏）、Δt（同步偏差）当作随机变量，
     * 每个变量抽一次高斯样本就得到一组「假设的真实参数」，用这组参数把 2s 滑窗内
     * 每一帧的 L(t) 和累积剂量 D_t 重算一遍，共重复 500 次，得到 500 个 L 与 500 个 D。
     * 取 5% 和 95% 分位即为 90% 置信区间；区间越宽说明误差影响越大。
     *
     * 两道「不可判定」门控：
     *   1. 单次抽样残差 χ² 超限 → 该次抽样作废；作废超过一半 → 判不可判定；
     *   2. 相对不确定度 σ_L/L_mean > 35% → 判不可判定（误差大到分数没意义）。
     *
     * 为什么不每帧跑：50Hz × 500 次 × 100 帧窗口开销偏高，按 0.4s 节流已足够，
     * 且具体的 L(t) 仍是每帧实时更新，只有「区间」按 2.5Hz 刷新。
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

    /** 裁剪 2s 滑窗：按累计有效时长（`tMs` 未用，保留以兼容调用），另设 400 帧上限兜底。 */
    private void prune(long tMs) {
        double acc = 0;
        while (window.size() > 3) {
            acc += window.peekFirst().dt;
            if (acc > windowSeconds || window.size() > 400) window.pollFirst();
            else break;
        }
    }

    /** 用未扰动参数重算单帧负荷，用于从累积剂量中扣除窗口贡献（防止蒙特卡洛重复累计）。 */
    private double pointLoad(Sample s) {
        double alphaFe = 0.6 * s.alphaDmDeg + 0.4 * s.alphaGyroDeg;
        return Math.max(0.0, (alphaFe / ALPHA_NORM + LAMBDA * s.omegaDeg / OMEGA_NORM)
                * fEst * s.gain * (1.0 + KAPPA * s.repRate));
    }

    /** 窗口内差模切向加速度的 P75 分位：不依赖瞬时峰值，作为稳健性补充指标。 */
    private double p75DmTangential() {
        if (window.isEmpty()) return 0;
        double[] v = new double[window.size()];
        int i = 0;
        for (Sample s : window) v[i++] = s.dmTangential;
        Arrays.sort(v);
        return v[(int) (0.75 * (v.length - 1))];
    }

    /** 窗口内 >45° 屈腕时间占比：对应算法文档中的「过度屈曲时长占比」稳健补充指标。 */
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
