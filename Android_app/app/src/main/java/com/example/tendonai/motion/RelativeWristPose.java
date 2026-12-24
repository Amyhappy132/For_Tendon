package com.example.tendonai.motion;

/** 手部相对前臂的姿态，并扣除中立位参考（Hamilton 约定）。 */
public final class RelativeWristPose {
    private Quaternion neutralRelative = null;

    public static Quaternion relative(Quaternion handWorld, Quaternion forearmWorld) {
        return forearmWorld.inverse().mul(handWorld).normalized();
    }

    public void setNeutral(Quaternion handWorld, Quaternion forearmWorld) {
        neutralRelative = relative(handWorld, forearmWorld);
    }

    public void clearNeutral() { neutralRelative = null; }

    public Quaternion delta(Quaternion handWorld, Quaternion forearmWorld) {
        if (neutralRelative == null) throw new IllegalStateException("Neutral pose has not been calibrated");
        Quaternion current = relative(handWorld, forearmWorld);
        return neutralRelative.inverse().mul(current).normalized();
    }

    /** 数学 ZYX 欧拉角，不是临床命名角度。 */
    public double[] angles(Quaternion handWorld, Quaternion forearmWorld) {
        return delta(handWorld, forearmWorld).eulerZyxDeg();
    }

    public boolean isCalibrated() { return neutralRelative != null; }

    public Quaternion getNeutral() { return neutralRelative; }

    public void restoreNeutral(Quaternion q) { neutralRelative = (q == null ? null : q.normalized()); }
}
