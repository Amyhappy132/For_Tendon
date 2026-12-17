package com.example.tendonai.motion;

/** 六轴 Mahony AHRS：accel m/s²，gyro deg/s，dt 秒 (0, 0.1]。无磁力计，yaw 不可观测。 */
public final class MahonyAhrs {
    private final double kp;
    private final double ki;
    private final double gravityTolerance;
    private Quaternion q = Quaternion.IDENTITY;
    private Vec3 integral = new Vec3(0.0, 0.0, 0.0);

    public MahonyAhrs() { this(1.5, 0.02, 0.18); }

    public MahonyAhrs(double kp, double ki, double gravityTolerance) {
        this.kp = kp;
        this.ki = ki;
        this.gravityTolerance = gravityTolerance;
    }

    public Quaternion getQ() { return q; }

    public void reset() {
        q = Quaternion.IDENTITY;
        integral = new Vec3(0.0, 0.0, 0.0);
    }

    public Quaternion update(Vec3 accelMps2, Vec3 gyroDegPerSec, double dtSeconds) {
        if (!(dtSeconds > 0.0 && dtSeconds <= 0.1)) {
            throw new IllegalArgumentException("dt must be in (0, 0.1] seconds");
        }
        if (!accelMps2.isFinite() || !gyroDegPerSec.isFinite()) {
            throw new IllegalArgumentException("Non-finite IMU sample");
        }
        Vec3 gyro = gyroDegPerSec.mul(Math.PI / 180.0);
        double aNorm = accelMps2.norm();
        double g = 9.80665;
        if (aNorm > 1e-8 && Math.abs(aNorm - g) <= gravityTolerance * g) {
            Vec3 a = accelMps2.normalized();
            Vec3 v = new Vec3(
                    2.0 * (q.x * q.z - q.w * q.y),
                    2.0 * (q.w * q.x + q.y * q.z),
                    q.w * q.w - q.x * q.x - q.y * q.y + q.z * q.z);
            Vec3 error = a.cross(v);
            integral = integral.add(error.mul(ki * dtSeconds));
            gyro = gyro.add(error.mul(kp)).add(integral);
        }
        Quaternion omega = new Quaternion(0.0, gyro.x, gyro.y, gyro.z);
        Quaternion qDot = q.mul(omega);
        q = new Quaternion(
                q.w + 0.5 * qDot.w * dtSeconds,
                q.x + 0.5 * qDot.x * dtSeconds,
                q.y + 0.5 * qDot.y * dtSeconds,
                q.z + 0.5 * qDot.z * dtSeconds).normalized();
        return q;
    }
}
