package com.example.tendonai.motion;

/** 三维向量（与 Python wrist_motion.Vec3 等价）。 */
public final class Vec3 {
    public final double x, y, z;

    public Vec3(double x, double y, double z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public Vec3 add(Vec3 b) { return new Vec3(x + b.x, y + b.y, z + b.z); }
    public Vec3 sub(Vec3 b) { return new Vec3(x - b.x, y - b.y, z - b.z); }
    public Vec3 mul(double k) { return new Vec3(x * k, y * k, z * k); }
    public double dot(Vec3 b) { return x * b.x + y * b.y + z * b.z; }

    public Vec3 cross(Vec3 b) {
        return new Vec3(y * b.z - z * b.y, z * b.x - x * b.z, x * b.y - y * b.x);
    }

    public double norm() { return Math.sqrt(x * x + y * y + z * z); }

    public Vec3 normalized() {
        double n = norm();
        if (n < 1e-12) throw new IllegalArgumentException("Cannot normalize zero vector");
        return mul(1.0 / n);
    }

    public boolean isFinite() {
        return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z);
    }
}
