package com.example.tendonai.motion;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 功能动作轴向标定结果：屈伸轴 / 桡尺偏轴（定义在中立位相对姿态系下）。
 * 约定：绕 flexAxis 正向旋转 = 掌屈；绕 radialAxis 正向旋转 = 桡偏。
 * 未标定前不输出临床命名角度，避免把未经验证的欧拉角当临床角度。
 */
public final class AxisCalibration {
    public static final double MIN_AXIS_MOTION_DEG = 8.0;
    public static final double MIN_AXIS_ANGLE_DEG = 15.0;

    public final Vec3 flexAxis;
    public final Vec3 radialAxis;

    public AxisCalibration(Vec3 flexAxis, Vec3 radialAxis) {
        this.flexAxis = flexAxis.normalized();
        this.radialAxis = radialAxis.normalized();
    }

    public static AxisCalibration fromDeltas(Quaternion flexDelta, Quaternion radialDelta) {
        if (flexDelta.rotationAngleDeg() < MIN_AXIS_MOTION_DEG) {
            throw new IllegalArgumentException("掌屈动作幅度太小，请保持掌屈姿势后重新采集");
        }
        if (radialDelta.rotationAngleDeg() < MIN_AXIS_MOTION_DEG) {
            throw new IllegalArgumentException("桡偏动作幅度太小，请保持桡偏姿势后重新采集");
        }
        Vec3 fa = axisOf(flexDelta);
        Vec3 ra = axisOf(radialDelta);
        // 正交化：去掉桡偏轴在屈伸轴方向的分量
        ra = ra.sub(fa.mul(ra.dot(fa)));
        if (ra.norm() < 1e-6) {
            throw new IllegalArgumentException("掌屈与桡偏动作轴共线，请按提示重新做两个方向的动作");
        }
        ra = ra.normalized();
        double ang = Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, fa.dot(ra)))));
        if (ang < MIN_AXIS_ANGLE_DEG) {
            throw new IllegalArgumentException(String.format(java.util.Locale.US,
                    "掌屈轴与桡偏轴夹角过小（%.0f°），请重新标定", ang));
        }
        return new AxisCalibration(fa, ra);
    }

    private static Vec3 axisOf(Quaternion q) {
        Quaternion qq = q.normalized();
        if (qq.w < 0) qq = new Quaternion(-qq.w, -qq.x, -qq.y, -qq.z);
        Vec3 v = new Vec3(qq.x, qq.y, qq.z);
        if (v.norm() < 1e-9) throw new IllegalArgumentException("动作旋转轴无效");
        return v.normalized();
    }

    private static final class Twist {
        final double angleDeg;
        final Quaternion q;
        Twist(double angleDeg, Quaternion q) { this.angleDeg = angleDeg; this.q = q; }
    }

    private static Twist twistAngleDeg(Quaternion q, Vec3 axis) {
        Quaternion qq = q.normalized();
        if (qq.w < 0) qq = new Quaternion(-qq.w, -qq.x, -qq.y, -qq.z);
        Vec3 vec = new Vec3(qq.x, qq.y, qq.z);
        Vec3 proj = axis.mul(vec.dot(axis));
        Quaternion tw = new Quaternion(qq.w, proj.x, proj.y, proj.z);
        double n = tw.norm();
        if (n < 1e-9) return new Twist(0.0, Quaternion.IDENTITY);
        tw = tw.normalized();
        double angle = 2.0 * Math.atan2(proj.dot(axis), tw.w);
        return new Twist(Math.toDegrees(angle), tw);
    }

    /** 返回 (flexDeg, radialDeg)：掌屈正/背伸负；桡偏正/尺偏负。 */
    public double[] anglesDeg(Quaternion delta) {
        Twist flex = twistAngleDeg(delta, flexAxis);
        Quaternion rem = flex.q.inverse().mul(delta);
        Twist radial = twistAngleDeg(rem, radialAxis);
        return new double[] { flex.angleDeg, radial.angleDeg };
    }

    public JSONObject toJson() {
        try {
            JSONObject o = new JSONObject();
            JSONArray fa = new JSONArray();
            fa.put(flexAxis.x); fa.put(flexAxis.y); fa.put(flexAxis.z);
            JSONArray ra = new JSONArray();
            ra.put(radialAxis.x); ra.put(radialAxis.y); ra.put(radialAxis.z);
            o.put("flex_axis", fa);
            o.put("radial_axis", ra);
            return o;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static AxisCalibration fromJson(JSONObject o) {
        try {
            JSONArray fa = o.getJSONArray("flex_axis");
            JSONArray ra = o.getJSONArray("radial_axis");
            return new AxisCalibration(
                    new Vec3(fa.getDouble(0), fa.getDouble(1), fa.getDouble(2)),
                    new Vec3(ra.getDouble(0), ra.getDouble(1), ra.getDouble(2)));
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid axis calibration: " + e.getMessage());
        }
    }
}
