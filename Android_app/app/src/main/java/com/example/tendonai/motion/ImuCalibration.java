package com.example.tendonai.motion;

/** 静态陀螺仪零偏估计 + MPU6050 量程换算。 */
public final class ImuCalibration {
    public static final int BIAS_MIN_SAMPLES = 100;

    private ImuCalibration() { }

    public static final class GyroBiasCalibrator {
        private int count = 0;
        private double sx = 0.0, sy = 0.0, sz = 0.0;

        public void add(Vec3 gyroDegPerSec) {
            if (!gyroDegPerSec.isFinite()) throw new IllegalArgumentException("Non-finite gyro sample");
            count++;
            sx += gyroDegPerSec.x;
            sy += gyroDegPerSec.y;
            sz += gyroDegPerSec.z;
        }

        public int sampleCount() { return count; }

        public Vec3 result() {
            if (count < BIAS_MIN_SAMPLES) {
                throw new IllegalArgumentException("Collect at least " + BIAS_MIN_SAMPLES + " stationary samples");
            }
            return new Vec3(sx / count, sy / count, sz / count);
        }

        public void reset() { count = 0; sx = sy = sz = 0.0; }
    }

    public static final class Mpu6050Scale {
        private Mpu6050Scale() { }

        public static double accelRawToMps2(int raw, double lsbPerG) {
            return raw / lsbPerG * 9.80665;
        }

        public static double gyroRawToDegPerSec(int raw, double lsbPerDps) {
            return raw / lsbPerDps;
        }
    }
}
