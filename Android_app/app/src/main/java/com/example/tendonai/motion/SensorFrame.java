package com.example.tendonai.motion;

/** 双 IMU 输入数据结构（对应算法包 SensorFrame.kt / DATA_PROTOCOL.md）。 */
public final class SensorFrame {
    private SensorFrame() { }

    public static final class ImuSample {
        public final double timestampSeconds;
        public final Vec3 accelMps2;
        public final Vec3 gyroDegPerSec;

        public ImuSample(double timestampSeconds, Vec3 accelMps2, Vec3 gyroDegPerSec) {
            this.timestampSeconds = timestampSeconds;
            this.accelMps2 = accelMps2;
            this.gyroDegPerSec = gyroDegPerSec;
        }
    }

    public static final class DualImuSample {
        public final double timestampSeconds;
        public final ImuSample hand;
        public final ImuSample forearm;

        public DualImuSample(double timestampSeconds, ImuSample hand, ImuSample forearm) {
            this.timestampSeconds = timestampSeconds;
            this.hand = hand;
            this.forearm = forearm;
        }
    }
}
