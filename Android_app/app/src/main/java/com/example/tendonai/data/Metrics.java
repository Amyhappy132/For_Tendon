package com.example.tendonai.data;

/**
 * 由 ESP32-C3 回传的姿态帧计算出来的指标快照。
 *
 * 设计原则：
 *   - 界面上不允许出现任何写死的数字，所有值都来自这里；
 *   - 没有数据时 {@link #empty()} 返回 hasData=false，界面统一显示 "--"；
 *   - 数据源只有两个：{@code jointDeg}（关节屈伸角）和 v2 帧新增的
 *     {@code roll} / {@code pitch}（近端传感器的前臂侧偏与前臂俯仰）。
 *
 * 姿态是否「合理」，用三个相互独立的维度判断：
 *
 *   1) 腕屈伸  jointDeg    < 15° 舒适，15~30° 轻度，> 30° 持续屈曲，> 45° 过度屈曲
 *   2) 前臂侧偏 roll       |roll| < 10° 中立，10~20° 偏斜，> 20° 明显尺/桡偏
 *   3) 前臂俯仰 pitch      |pitch| < 20° 自然下垂/平放，20~35° 偏高或偏低，> 35° 明显不良
 *
 * 取三者中最差的一项作为整帧结论（0 合理 / 1 需留意 / 2 不良），
 * 并把「合理」的累计时长记进 reasonableMillis，得到「合理占比」。
 *
 * 其他指标（仍全部由 jointDeg 序列算出）：
 *   平均关节角 avgDeg  = Σ|jointDeg| / 帧数
 *   峰值 maxDeg / 谷值 minDeg
 *   关节活动度 rom     = maxDeg - minDeg
 *   高负荷时长 flexMs  = jointDeg > 30° 的累计时间
 *   过载时长   highMs  = jointDeg > 45° 的累计时间
 *   负荷指数 loadScore = 100 × (0.65 × 屈曲暴露占比 + 0.35 × 平均幅值/60°)
 */
public final class Metrics {

    /** 超过这个角度认为手腕处于「受力屈曲」状态。 */
    public static final float FLEX_THRESHOLD = 30f;
    /** 超过这个角度认为「过度屈曲」，腱鞘受压明显。 */
    public static final float HIGH_THRESHOLD = 45f;

    /** 侧偏：超过 10° 开始留意，超过 20° 判为不良。 */
    public static final float ROLL_WARN = 10f;
    public static final float ROLL_BAD  = 20f;

    /** 俯仰：超过 20° 开始留意，超过 35° 判为不良。 */
    public static final float PITCH_WARN = 20f;
    public static final float PITCH_BAD  = 35f;

    /** 姿态结论。 */
    public static final int POSTURE_OK   = 0;
    public static final int POSTURE_WARN = 1;
    public static final int POSTURE_BAD  = 2;

    /** 越界维度（用于挑提示文案）。 */
    public static final int ISSUE_NONE  = 0;
    public static final int ISSUE_FLEX  = 1;
    public static final int ISSUE_ROLL  = 2;
    public static final int ISSUE_PITCH = 3;

    /** 角度分段上界：0-15 / 15-30 / 30-45 / 45-60 / >60。 */
    public static final float[] BUCKET_UPPER = {15f, 30f, 45f, 60f, 180f};

    public final boolean hasData;
    public final int frames;
    public final float currentDeg;
    public final float avgDeg;
    public final float maxDeg;
    public final float minDeg;
    /** maxDeg - minDeg，本次会话的活动范围。 */
    public final float rom;
    /** 累计采样时长（帧间间隔之和，跳过断连空档）。 */
    public final long activeMillis;
    /** jointDeg > 30° 的累计时长。 */
    public final long flexMillis;
    /** jointDeg > 45° 的累计时长。 */
    public final long highMillis;
    /** 姿态判为「合理」的累计时长。 */
    public final long reasonableMillis;
    public final int fps;
    /** 0~100 的今日负荷指数。 */
    public final float loadScore;
    /** 5 个角度分段的帧数。 */
    public final int[] hist;

    /** 当前帧的侧偏 / 俯仰（度）。 */
    public final float currentRoll;
    public final float currentPitch;
    /** 今日平均侧偏 / 平均俯仰（度，带符号）。 */
    public final float avgRoll;
    public final float avgPitch;
    public final boolean hasPosture;

    /** 动作衍生特征（来自 MotionFeatures，null 表示未提供）。 */
    public final float peakAngVel;      // 峰值角速度 °/s
    public final float peakAngAcc;      // 峰值角加速度 °/s²
    public final float avgYaw;          // 平均 yaw（由 q0 补算，近似）
    public final float tremorEnergy;    // 高频微颤 RMS
    public final int cycles;            // 屈伸往复周期数
    public final long deviationComboMs; // 屈曲+侧偏复合暴露时长
    public final long maxStaticMs;      // 最长不良姿态持续
    public final long restMs;           // 低负荷间歇时长
    public final int dataQuality;       // 0~100 数据质量分

    private Metrics(boolean hasData, int frames, float currentDeg, float avgDeg,
                    float maxDeg, float minDeg, float rom,
                    long activeMillis, long flexMillis, long highMillis, long reasonableMillis,
                    int fps, float loadScore, int[] hist,
                    float currentRoll, float currentPitch, float avgRoll, float avgPitch,
                    boolean hasPosture, MotionFeatures.Snapshot feat) {
        this.hasData = hasData;
        this.frames = frames;
        this.currentDeg = currentDeg;
        this.avgDeg = avgDeg;
        this.maxDeg = maxDeg;
        this.minDeg = minDeg;
        this.rom = rom;
        this.activeMillis = activeMillis;
        this.flexMillis = flexMillis;
        this.highMillis = highMillis;
        this.reasonableMillis = reasonableMillis;
        this.fps = fps;
        this.loadScore = loadScore;
        this.hist = hist;
        this.currentRoll = currentRoll;
        this.currentPitch = currentPitch;
        this.avgRoll = avgRoll;
        this.avgPitch = avgPitch;
        this.hasPosture = hasPosture;
        this.peakAngVel = feat == null ? 0f : feat.peakAngVel;
        this.peakAngAcc = feat == null ? 0f : feat.peakAngAcc;
        this.avgYaw = feat == null ? 0f : feat.avgYaw;
        this.tremorEnergy = feat == null ? 0f : feat.tremorEnergy;
        this.cycles = feat == null ? 0 : feat.cycles;
        this.deviationComboMs = feat == null ? 0L : feat.deviationComboMs;
        this.maxStaticMs = feat == null ? 0L : feat.maxStaticMs;
        this.restMs = feat == null ? 0L : feat.restMs;
        this.dataQuality = feat == null ? 100 : feat.dataQuality;
    }

    /** 空态：还没有收到任何有效帧。 */
    public static Metrics empty() {
        return new Metrics(false, 0, 0f, 0f, 0f, 0f, 0f,
                0L, 0L, 0L, 0L, 0, 0f, new int[5],
                0f, 0f, 0f, 0f, false, null);
    }

    public static Metrics create(int frames, float currentDeg, float avgDeg,
                                 float maxDeg, float minDeg,
                                 long activeMillis, long flexMillis, long highMillis,
                                 long reasonableMillis,
                                 int fps, int[] hist,
                                 float currentRoll, float currentPitch,
                                 float avgRoll, float avgPitch, boolean hasPosture) {
        boolean has = frames > 0 && activeMillis > 0;
        float rom = has ? Math.max(0f, maxDeg - minDeg) : 0f;

        float score = 0f;
        if (has) {
            float exposure = Math.min(1f, (float) flexMillis / (float) activeMillis);
            float amplitude = Math.min(1f, avgDeg / 60f);
            score = Math.min(100f, 100f * (0.65f * exposure + 0.35f * amplitude));
        }
        return createWithFeatures(frames, currentDeg, avgDeg, maxDeg, minDeg,
                activeMillis, flexMillis, highMillis, reasonableMillis,
                fps, hist, currentRoll, currentPitch, avgRoll, avgPitch, hasPosture, null);
    }

    /** 带动作衍生特征的构造（MetricsStore 每帧维护 MotionFeatures 并在此注入）。 */
    public static Metrics createWithFeatures(int frames, float currentDeg, float avgDeg,
                                             float maxDeg, float minDeg,
                                             long activeMillis, long flexMillis, long highMillis,
                                             long reasonableMillis,
                                             int fps, int[] hist,
                                             float currentRoll, float currentPitch,
                                             float avgRoll, float avgPitch, boolean hasPosture,
                                             MotionFeatures.Snapshot feat) {
        boolean has = frames > 0 && activeMillis > 0;
        float rom = has ? Math.max(0f, maxDeg - minDeg) : 0f;

        float score = 0f;
        if (has) {
            float exposure = Math.min(1f, (float) flexMillis / (float) activeMillis);
            float amplitude = Math.min(1f, avgDeg / 60f);
            score = Math.min(100f, 100f * (0.65f * exposure + 0.35f * amplitude));
        }
        return new Metrics(has, frames, currentDeg, avgDeg,
                has ? maxDeg : 0f, has ? minDeg : 0f, rom,
                activeMillis, flexMillis, highMillis, reasonableMillis,
                fps, score, hist,
                currentRoll, currentPitch, avgRoll, avgPitch, hasPosture, feat);
    }

    // ============================================================
    // 姿态判定
    // ============================================================

    /** 整帧结论：0 合理 / 1 需留意 / 2 不良，取三个维度的最差值。 */
    public static int postureLevel(float deg, float roll, float pitch) {
        float d = Math.abs(deg);
        float r = Math.abs(roll);
        float p = Math.abs(pitch);

        if (d > HIGH_THRESHOLD || r > ROLL_BAD || p > PITCH_BAD) return POSTURE_BAD;
        if (d > FLEX_THRESHOLD || r > ROLL_WARN || p > PITCH_WARN) return POSTURE_WARN;
        return POSTURE_OK;
    }

    /** 当前帧的姿态结论。 */
    public int postureLevel() {
        if (!hasData) return POSTURE_OK;
        return postureLevel(currentDeg, currentRoll, currentPitch);
    }

    /**
     * 越界最严重的那一维，用来决定提示文案说「屈曲」「侧偏」还是「俯仰」。
     * 三项都没越界返回 {@link #ISSUE_NONE}。
     */
    public static int worstIssue(float deg, float roll, float pitch) {
        float d = Math.abs(deg);
        float r = Math.abs(roll);
        float p = Math.abs(pitch);

        // 归一化超出量：1.0 表示刚好到「不良」阈值
        float flex  = Math.max(0f, (d - FLEX_THRESHOLD) / (HIGH_THRESHOLD - FLEX_THRESHOLD));
        float rollE = Math.max(0f, (r - ROLL_WARN) / (ROLL_BAD - ROLL_WARN));
        float pitchE = Math.max(0f, (p - PITCH_WARN) / (PITCH_BAD - PITCH_WARN));

        if (flex <= 0f && rollE <= 0f && pitchE <= 0f) return ISSUE_NONE;
        if (flex >= rollE && flex >= pitchE) return ISSUE_FLEX;
        if (rollE >= pitchE) return ISSUE_ROLL;
        return ISSUE_PITCH;
    }

    public int worstIssue() {
        return worstIssue(currentDeg, currentRoll, currentPitch);
    }

    /** 姿态合理时长占采样时长的比例（0~1）。 */
    public float postureRatio() {
        if (!hasData || activeMillis <= 0) return 0f;
        return Math.min(1f, reasonableMillis / (float) activeMillis);
    }

    /** 0=正常 1=轻度 2=偏高 3=过高，用于挑选负荷提示文案与配色。 */
    public int loadLevel() {
        if (!hasData) return 0;
        if (loadScore < 20f) return 0;
        if (loadScore < 45f) return 1;
        if (loadScore < 70f) return 2;
        return 3;
    }

    /** 单个分段占比（0~1）。 */
    public float bucketRatio(int index) {
        if (!hasData || frames <= 0 || index < 0 || index >= hist.length) return 0f;
        return Math.min(1f, hist[index] / (float) frames);
    }

    public static int bucketOf(float deg) {
        float d = Math.abs(deg);
        for (int i = 0; i < BUCKET_UPPER.length; i++) {
            if (d < BUCKET_UPPER[i]) return i;
        }
        return BUCKET_UPPER.length - 1;
    }
}
