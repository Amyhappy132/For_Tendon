package com.example.tendonai.motion;

import java.util.List;

/** ROM / 平均绝对角速度 / 角速度标准差 / 动作完成率（与 Python 端一致）。 */
public final class MotionMetrics {
    private MotionMetrics() { }

    public static final class Result {
        public final double minAngleDeg, maxAngleDeg, romDeg;
        public final double meanAbsAngularVelocityDegPerSec;
        public final double angularVelocityStdDev;
        public final int sampleCount;

        public Result(double minAngleDeg, double maxAngleDeg, double romDeg,
                      double meanAbsAngularVelocityDegPerSec, double angularVelocityStdDev,
                      int sampleCount) {
            this.minAngleDeg = minAngleDeg;
            this.maxAngleDeg = maxAngleDeg;
            this.romDeg = romDeg;
            this.meanAbsAngularVelocityDegPerSec = meanAbsAngularVelocityDegPerSec;
            this.angularVelocityStdDev = angularVelocityStdDev;
            this.sampleCount = sampleCount;
        }
    }

    public static Result calculate(List<Double> timesSeconds, List<Double> anglesDeg) {
        if (timesSeconds == null || anglesDeg == null
                || timesSeconds.size() != anglesDeg.size() || anglesDeg.size() < 3) {
            throw new IllegalArgumentException("Need matching arrays with at least 3 samples");
        }
        for (int i = 1; i < timesSeconds.size(); i++) {
            if (!(timesSeconds.get(i) > timesSeconds.get(i - 1))) {
                throw new IllegalArgumentException("Timestamps must strictly increase");
            }
        }
        double minA = Double.MAX_VALUE, maxA = -Double.MAX_VALUE;
        for (double a : anglesDeg) {
            if (a < minA) minA = a;
            if (a > maxA) maxA = a;
        }
        int n = anglesDeg.size();
        double[] velocities = new double[n - 1];
        double sumAbs = 0.0, sum = 0.0;
        for (int i = 1; i < n; i++) {
            double dt = timesSeconds.get(i) - timesSeconds.get(i - 1);
            double v = (anglesDeg.get(i) - anglesDeg.get(i - 1)) / dt;
            velocities[i - 1] = v;
            sumAbs += Math.abs(v);
            sum += v;
        }
        double mean = sum / velocities.length;
        double variance = 0.0;
        for (double v : velocities) variance += (v - mean) * (v - mean);
        variance /= velocities.length;
        return new Result(minA, maxA, maxA - minA,
                sumAbs / velocities.length, Math.sqrt(variance), n);
    }

    /** 训练动作完成率（0~1），不是疾病严重度评分。 */
    public static double completionRatio(double actualRomDeg, double prescribedTargetDeg) {
        if (actualRomDeg < 0.0 || prescribedTargetDeg <= 0.0) {
            throw new IllegalArgumentException("ROM must be non-negative and target must be positive");
        }
        return Math.max(0.0, Math.min(1.0, actualRomDeg / prescribedTargetDeg));
    }
}
