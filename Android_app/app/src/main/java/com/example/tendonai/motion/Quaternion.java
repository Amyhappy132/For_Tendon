package com.example.tendonai.motion;

/** Hamilton 四元数，分量 (w, x, y, z)，姿态表示 body->world。 */
public final class Quaternion {
    public static final Quaternion IDENTITY = new Quaternion(1.0, 0.0, 0.0, 0.0);
    public final double w, x, y, z;

    public Quaternion(double w, double x, double y, double z) {
        this.w = w; this.x = x; this.y = y; this.z = z;
    }

    public Quaternion mul(Quaternion b) {
        return new Quaternion(
                w * b.w - x * b.x - y * b.y - z * b.z,
                w * b.x + x * b.w + y * b.z - z * b.y,
                w * b.y - x * b.z + y * b.w + z * b.x,
                w * b.z + x * b.y - y * b.x + z * b.w);
    }

    public Quaternion conjugate() { return new Quaternion(w, -x, -y, -z); }
    public double norm() { return Math.sqrt(w * w + x * x + y * y + z * z); }

    public Quaternion normalized() {
        double n = norm();
        if (n < 1e-12) throw new IllegalArgumentException("Invalid quaternion");
        return new Quaternion(w / n, x / n, y / n, z / n);
    }

    public Quaternion inverse() {
        double n2 = w * w + x * x + y * y + z * z;
        if (n2 < 1e-12) throw new IllegalArgumentException("Invalid quaternion");
        Quaternion c = conjugate();
        return new Quaternion(c.w / n2, c.x / n2, c.y / n2, c.z / n2);
    }

    public Vec3 rotate(Vec3 v) {
        Quaternion p = new Quaternion(0.0, v.x, v.y, v.z);
        Quaternion r = mul(p).mul(inverse());
        return new Vec3(r.x, r.y, r.z);
    }

    /** ZYX 欧拉角（度）——数学姿态参数，不是临床掌屈/背伸/桡偏/尺偏。 */
    public double[] eulerZyxDeg() {
        Quaternion q = normalized();
        double roll = Math.atan2(2.0 * (q.w * q.x + q.y * q.z),
                1.0 - 2.0 * (q.x * q.x + q.y * q.y));
        double p = Math.max(-1.0, Math.min(1.0, 2.0 * (q.w * q.y - q.z * q.x)));
        double pitch = Math.asin(p);
        double yaw = Math.atan2(2.0 * (q.w * q.z + q.x * q.y),
                1.0 - 2.0 * (q.y * q.y + q.z * q.z));
        return new double[] { Math.toDegrees(roll), Math.toDegrees(pitch), Math.toDegrees(yaw) };
    }

    /** 旋转角（度，最短旋转 0~180）。 */
    public double rotationAngleDeg() {
        Quaternion q = normalized();
        double aw = Math.max(-1.0, Math.min(1.0, Math.abs(q.w)));
        return Math.toDegrees(2.0 * Math.acos(aw));
    }

    public boolean isFinite() {
        return Double.isFinite(w) && Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z);
    }

    public static Quaternion fromAxisAngle(Vec3 axis, double angleRad) {
        Vec3 a = axis.normalized();
        double s = Math.sin(angleRad / 2.0);
        return new Quaternion(Math.cos(angleRad / 2.0), a.x * s, a.y * s, a.z * s).normalized();
    }
}
