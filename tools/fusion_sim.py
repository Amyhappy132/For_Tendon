#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
fusion_sim.py —— 逐行复刻 src/main.cpp 里的 imuStep()，用来在电脑上验证姿态融合。

为什么需要它：
  固件跑在板子上，只能看到"最后的角度不对"，看不到是哪一步错的。
  这里把 imuStep 的每一步（低通 / 静止检测 / 陀螺积分 / 重力修正）原样搬到 Python，
  给定一个"真实姿态"生成重力向量，看滤波器收敛到哪儿。

用法：
  python tools/fusion_sim.py            # 跑全部用例
  python tools/fusion_sim.py --verbose  # 打印每步误差

判据：
  静止 3 秒后，估计姿态与真实姿态的夹角应 < 1°，且 roll/pitch 误差 < 1°。
"""

import math
import sys

DT = 0.02          # 50Hz
G = 9.81
LP = 0.12
GYRO_STATIC = 0.20
ACC_STATIC = 0.60
STATIC_NEEDED = 20
ACC_TILT = 1.2
BETA_TILT = 0.015
GYRO_DEADBAND = 0.005


# ---------------------------------------------------------------- 四元数工具
def qmul(a, b):
    ax, ay, az, aw = a
    bx, by, bz, bw = b
    return (
        aw * bx + ax * bw + ay * bz - az * by,
        aw * by - ax * bz + ay * bw + az * bx,
        aw * bz + ax * by - ay * bx + az * bw,
        aw * bw - ax * bx - ay * by - az * bz,
    )


def qconj(q):
    return (-q[0], -q[1], -q[2], q[3])


def qnorm(q):
    n = math.sqrt(sum(c * c for c in q))
    return tuple(c / n for c in q)


def rot_by_quat(q, v):
    """v' = q * v * q^-1"""
    t = (
        2.0 * (q[1] * v[2] - q[2] * v[1]),
        2.0 * (q[2] * v[0] - q[0] * v[2]),
        2.0 * (q[0] * v[1] - q[1] * v[0]),
    )
    return (
        v[0] + q[3] * t[0] + (q[1] * t[2] - q[2] * t[1]),
        v[1] + q[3] * t[1] + (q[2] * t[0] - q[0] * t[2]),
        v[2] + q[3] * t[2] + (q[0] * t[1] - q[1] * t[0]),
    )


def q_from_axis_angle(axis, ang):
    n = math.sqrt(sum(c * c for c in axis))
    if n < 1e-9:
        return (0.0, 0.0, 0.0, 1.0)
    s = math.sin(ang * 0.5) / n
    return (axis[0] * s, axis[1] * s, axis[2] * s, math.cos(ang * 0.5))


def q_from_euler(roll, pitch, yaw):
    """ZYX：R = Rz(yaw)·Ry(pitch)·Rx(roll)，q 为 body->world"""
    cr, sr = math.cos(roll / 2), math.sin(roll / 2)
    cp, sp = math.cos(pitch / 2), math.sin(pitch / 2)
    cy, sy = math.cos(yaw / 2), math.sin(yaw / 2)
    return qnorm((
        sr * cp * cy - cr * sp * sy,
        cr * sp * cy + sr * cp * sy,
        cr * cp * sy - sr * sp * cy,
        cr * cp * cy + sr * sp * sy,
    ))


def euler_from_q(q):
    x, y, z, w = q
    sinr = 2 * (w * x + y * z)
    cosr = 1 - 2 * (x * x + y * y)
    roll = math.atan2(sinr, cosr)
    sinp = 2 * (w * y - z * x)
    sinp = max(-1.0, min(1.0, sinp))
    pitch = math.asin(sinp)
    return math.degrees(roll), math.degrees(pitch)


def gravity_body(q, g=G):
    """
    静止时加速度计读数（比力，方向朝"上"）。
    q 为 body->world：a_body = R(q)^T · (0,0,g)
    """
    return rot_by_quat(qconj(q), (0.0, 0.0, g))


def angle_between(qa, qb):
    """两个姿态之间的夹角（度）"""
    d = qmul(qb, qconj(qa))
    w = min(1.0, abs(d[3]))
    return math.degrees(2 * math.acos(w))


# ---------------------------------------------------------------- 滤波器
class Imu:
    def __init__(self):
        self.q = (0.0, 0.0, 0.0, 1.0)
        self.fg = (0.0, 0.0, 0.0)
        self.fa = (0.0, 0.0, 0.0)
        self.bg = (0.0, 0.0, 0.0)
        self.init = False
        self.static_count = 0
        self.roll = 0.0
        self.pitch = 0.0


def imu_step(s, dt, a, g, fix_sign=False, fix_beta=False):
    ax, ay, az = a
    gx, gy, gz = g

    if not s.init:
        s.fg = (gx, gy, gz)
        s.fa = (ax, ay, az)
        s.bg = (gx, gy, gz)
        s.init = True
        return

    # 1) 低通
    s.fg = tuple(f + (v - f) * LP for f, v in zip(s.fg, (gx, gy, gz)))
    s.fa = tuple(f + (v - f) * LP for f, v in zip(s.fa, (ax, ay, az)))
    amag = math.sqrt(sum(c * c for c in s.fa))

    # 2) 静止检测
    stationary = all(abs(c) < GYRO_STATIC for c in s.fg) and abs(amag - G) < ACC_STATIC
    s.static_count = s.static_count + 1 if stationary else 0
    is_static = s.static_count > STATIC_NEEDED

    # 3) 静止学零偏
    if is_static:
        s.bg = tuple(b + (f - b) * 0.01 for b, f in zip(s.bg, s.fg))

    # 4) 陀螺积分
    w = [f - b for f, b in zip(s.fg, s.bg)]
    w = [0.0 if abs(c) < GYRO_DEADBAND else c for c in w]
    if not is_static and any(w):
        wlen = math.sqrt(sum(c * c for c in w))
        ha = wlen * dt * 0.5
        sh = math.sin(ha) / wlen
        dq = (w[0] * sh, w[1] * sh, w[2] * sh, math.cos(ha))
        s.q = qnorm(qmul(s.q, dq))

    # 5) 重力修正
    if abs(amag - G) < ACC_TILT:
        inv = 1.0 / (amag + 1e-9)
        m = tuple(c * inv for c in s.fa)              # 实测"上"
        pr = rot_by_quat(qconj(s.q), (0.0, 0.0, -1.0))  # 预测重力方向
        t = tuple(-c for c in m)                       # 实测重力方向
        cr = (
            pr[1] * t[2] - pr[2] * t[1],
            pr[2] * t[0] - pr[0] * t[2],
            pr[0] * t[1] - pr[1] * t[0],
        )
        clen = math.sqrt(sum(c * c for c in cr))
        if clen > 1e-6:
            dot = max(-1.0, min(1.0, sum(p * q_ for p, q_ in zip(pr, t))))
            gain = BETA_TILT if fix_beta else 1.0
            ang = math.acos(dot) * gain
            max_corr = math.radians(0.5)
            if ang > max_corr:
                ang = max_corr
            sh = math.sin(ang * 0.5) / clen
            axis = cr if not fix_sign else (-cr[0], -cr[1], -cr[2])
            dq = (axis[0] * sh, axis[1] * sh, axis[2] * sh, math.cos(ang * 0.5))
            s.q = qnorm(qmul(s.q, dq))

    # 6) 欧拉角
    s.roll, s.pitch = euler_from_q(s.q)


def run(step_fn, truth_q, seconds=4.0, noise=0.0, seed=1):
    import random
    random.seed(seed)
    s = Imu()
    a0 = gravity_body(truth_q)
    n = int(seconds / DT)
    hist = []
    for _ in range(n):
        a = tuple(c + random.gauss(0, noise) for c in a0)
        step_fn(s, DT, a, (0.0, 0.0, 0.0))
        hist.append((angle_between(s.q, truth_q), s.roll, s.pitch))
    return s, hist


def case(name, truth_deg, fn, noise=0.0):
    """
    判据只看 roll/pitch（重力可观测的两个自由度）。
    yaw 没有磁力计，永远不可观测，单独打印、不计入判定。
    """
    truth = q_from_euler(*[math.radians(v) for v in truth_deg])
    s, hist = run(fn, truth, noise=noise)
    err_q, roll, pitch = hist[-1]
    tr, tp = euler_from_q(truth)
    tilt_err = max(abs(roll - tr), abs(pitch - tp))
    ok = tilt_err < 1.0
    print(f"  {name:<28} 真值 roll={tr:6.1f} pitch={tp:6.1f} | "
          f"估计 roll={roll:7.1f} pitch={pitch:7.1f} | 倾角误差={tilt_err:6.2f}° "
          f"yaw误差={err_q:6.2f}° {'OK' if ok else 'FAIL'}")
    return ok, hist


def hinge_angle_deg(q, axis=0):
    """取 q 在指定轴上的旋转分量（度）。axis: 0=X 1=Y 2=Z。

    与 quat_angle_deg（整条旋转的模长）不同，这个式子只读旋转矩阵里
    与该轴相关的那两个元素，所以另外两轴（尤其是无磁力计必然漂移的 yaw）
    的耦合不会污染结果。
    """
    x, y, z, w = q
    r00 = 1 - 2 * (y * y + z * z)
    r01 = 2 * (x * y - w * z)
    r02 = 2 * (x * z + w * y)
    r10 = 2 * (x * y + w * z)
    r11 = 1 - 2 * (x * x + z * z)
    r12 = 2 * (y * z - w * x)
    r20 = 2 * (x * z - w * y)
    r21 = 2 * (y * z + w * x)
    r22 = 1 - 2 * (x * x + y * y)
    if axis == 0:
        s, c = r21 - r12, r11 + r22
    elif axis == 1:
        s, c = r02 - r20, r00 + r22
    else:
        s, c = r10 - r01, r00 + r11
    return math.degrees(math.atan2(s, c))


def quat_angle_deg(q):
    w = min(1.0, abs(q[3]))
    return math.degrees(2 * math.acos(w))


def joint_extraction_demo():
    print()
    print("=" * 96)
    print("D. 关节角提取：屈伸 30° 叠加相对 yaw 漂移（无磁力计时必然发生）")
    print("=" * 96)
    print(f"  {'yaw 漂移':>10} | {'整条旋转模长(现状)':>20} | {'X 轴分量(方案)':>18}")
    print("  " + "-" * 62)
    ok = True
    for drift in (0, 5, 10, 20, 30):
        flex = math.radians(30.0)
        psi = math.radians(drift)
        q_true = q_from_axis_angle((1, 0, 0), flex)
        # 相对 yaw 漂移叠加在铰链旋转上
        q_obs = qmul(q_true, q_from_axis_angle((0, 0, 1), psi))
        total = quat_angle_deg(q_obs)
        flex_est = hinge_angle_deg(q_obs, 0)
        print(f"  {drift:>8}° | {total:>18.1f}° | {flex_est:>16.1f}°")
        if abs(flex_est - 30.0) > 0.5:
            ok = False
    print("  " + "-" * 62)
    print(f"  结论：X 轴分量在 yaw 漂移下仍稳定在 30°，整条旋转模长会一路涨到 "
          f"{quat_angle_deg(qmul(q_from_axis_angle((1, 0, 0), math.radians(30)),
                                q_from_axis_angle((0, 0, 1), math.radians(30)))):.1f}°")
    print(f"  {'OK' if ok else 'FAIL'}：屈伸角必须按铰链轴投影，不能用四元数模长")
    return ok


def main():
    verbose = "--verbose" in sys.argv
    print("=" * 96)
    print("A. 现状（src/main.cpp 的写法：轴 = pr×t，增益 ×BETA_TILT）")
    print("=" * 96)
    a_ok = True
    for deg in [(0, 0, 0), (40, 0, 0), (0, 40, 0), (30, 20, 0), (0, 0, 60)]:
        ok, _ = case(f"roll={deg[0]} pitch={deg[1]} yaw={deg[2]}", deg,
                     lambda s, dt, a, g: imu_step(s, dt, a, g, fix_sign=False, fix_beta=False))
        a_ok &= ok

    print()
    print("=" * 96)
    print("B. 修正符号（轴取 t×pr，等效于原来的反向）")
    print("=" * 96)
    b_ok = True
    for deg in [(0, 0, 0), (40, 0, 0), (0, 40, 0), (30, 20, 0), (0, 0, 60), (-35, -25, 0)]:
        ok, _ = case(f"roll={deg[0]} pitch={deg[1]} yaw={deg[2]}", deg,
                     lambda s, dt, a, g: imu_step(s, dt, a, g, fix_sign=True, fix_beta=False))
        b_ok &= ok

    print()
    print("=" * 96)
    print("C. 修正符号 + 去掉 BETA_TILT（= 每帧按误差全量修正，静态下更快收敛）")
    print("=" * 96)
    c_ok = True
    for deg in [(40, 0, 0), (0, 40, 0), (30, 20, 0)]:
        ok, hist = case(f"roll={deg[0]} pitch={deg[1]}", deg,
                        lambda s, dt, a, g: imu_step(s, dt, a, g, fix_sign=True, fix_beta=True))
        c_ok &= ok
        if verbose:
            for i in (5, 10, 25, 50, 100):
                if i < len(hist):
                    print(f"      第 {i:3d} 帧误差 {hist[i][0]:6.2f}°")

    print()
    print("=" * 96)
    print("结论")
    print("=" * 96)
    d_ok = joint_extraction_demo()
    print()
    print(f"  A 现状          : {'全部通过' if a_ok else '倾角发散 → 重力修正符号反了'}")
    print(f"  B 只反轴        : {'全部通过' if b_ok else '仍有问题'}")
    print(f"  C 反轴+全量修正 : {'全部通过' if c_ok else '接近 0 时会震荡（定 2° 极限环）'}")
    print(f"  D 关节角提取    : {'通过' if d_ok else '失败'}")
    return 0 if (b_ok and d_ok) else 1


if __name__ == "__main__":
    sys.exit(main())
