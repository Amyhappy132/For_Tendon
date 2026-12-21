# -*- coding: utf-8 -*-
"""双 MPU6050 腕关节运动学算法（PC 端，与 Android `com.example.tendonai.motion` 等价）。

来源：dual_imu_wrist_algorithm 算法包（Kotlin 核心 + Python 参考实现）。
本模块保留参考实现的公式与单位，并补齐实际接入所需的：

  - GyroBiasCalibrator / Mpu6050Scale：静态零偏估计与量程换算
  - MahonyAhrs：六轴 Mahony 姿态融合（无磁力计，绕重力方向 yaw 不可观测）
  - RelativeWristPose：相对姿态与中立位
  - AxisCalibration：**功能动作轴向标定**后，把相对姿态分解为
    屈伸角（掌屈为正 / 背伸为负）与桡尺偏角（桡偏为正 / 尺偏为负）。
    未完成标定前不输出临床命名角度（angles=None），绝不把未经验证的
    Euler 角直接叫作掌屈/背伸/桡偏/尺偏。
  - WristMotionTracker：输入双 IMU 原始样本（accel m/s²、gyro deg/s、秒）
    或固件已融合的四元数帧（当前 BLE 64 字节帧里的 q0/q1），统一输出
    角度、ROM、运动速度、运动稳定性、动作完成率、数据同步/断连质量。

单位约定（两端一致）：
  - 加速度 m/s²，角速度 deg/s（进入 Mahony 内部转 rad/s），时间戳秒（单调递增）
  - 输出角度：度；角速度指标：deg/s；完成率 0~1
  - 四元数：Hamilton 约定，分量 (w, x, y, z)，姿态表示 body->world

注意：本算法仅用于腕关节运动学监测与训练反馈，不是腱鞘炎临床诊断工具；
MPU6050 没有磁力计，长时间航向（yaw）不可靠，不应作为临床角度展示。
"""

from dataclasses import dataclass
from collections import deque
from math import sin, cos, sqrt, atan2, asin, pi, degrees, radians, isfinite, acos
import threading
import time
from typing import Optional, Sequence, Tuple

# ---- 指标/窗口/质量参数（两端保持一致） ----
DEFAULT_WINDOW_SECONDS = 5.0        # 指标统计滑动窗口
DEFAULT_TARGET_FLEX_ROM_DEG = 60.0  # 训练动作目标：屈伸 ROM 目标
DEFAULT_TARGET_RADIAL_ROM_DEG = 30.0  # 训练动作目标：桡尺偏 ROM 目标
STALE_AFTER_SECONDS = 1.5           # 超过该时长无新帧视为传感器断连/数据陈旧
MIN_AXIS_MOTION_DEG = 8.0           # 轴向标定时最小动作幅度（过小视为噪声）
MIN_AXIS_ANGLE_DEG = 15.0           # 屈伸轴与桡尺偏轴的最小夹角（防共线）
MIN_METRIC_SAMPLES = 3              # 计算运动指标的最少样本数
BIAS_MIN_SAMPLES = 100              # 零偏标定最少静止样本数
BIAS_MAX_GYRO_DPS = 20.0            # 标定期间允许的最大角速度（超出视为在动）
BIAS_MAX_ACCEL_DEV_MPS2 = 0.8       # 标定期间允许的加速度模长偏差

DISCLAIMER = ("本结果仅为腕关节运动学监测/训练反馈，不是腱鞘炎诊断或临床严重程度评分；"
              "MPU6050 无磁力计，航向角会漂移，不可作为可靠绝对角度。")


# ============================================================
# 基础数学（与参考实现/Android 完全一致）
# ============================================================
@dataclass
class Vec3:
    x: float
    y: float
    z: float

    def __add__(self, b):
        return Vec3(self.x + b.x, self.y + b.y, self.z + b.z)

    def __sub__(self, b):
        return Vec3(self.x - b.x, self.y - b.y, self.z - b.z)

    def __mul__(self, k: float):
        return Vec3(self.x * k, self.y * k, self.z * k)

    __rmul__ = __mul__

    def dot(self, b):
        return self.x * b.x + self.y * b.y + self.z * b.z

    def norm(self):
        return sqrt(self.x * self.x + self.y * self.y + self.z * self.z)

    def normalized(self):
        n = self.norm()
        if n < 1e-12:
            raise ValueError("Cannot normalize zero vector")
        return self * (1.0 / n)

    def cross(self, b):
        return Vec3(
            self.y * b.z - self.z * b.y,
            self.z * b.x - self.x * b.z,
            self.x * b.y - self.y * b.x,
        )

    def finite(self):
        return isfinite(self.x) and isfinite(self.y) and isfinite(self.z)

    def as_list(self):
        return [round(self.x, 6), round(self.y, 6), round(self.z, 6)]


@dataclass
class Quaternion:
    w: float
    x: float
    y: float
    z: float

    def __mul__(self, b):
        return Quaternion(
            self.w * b.w - self.x * b.x - self.y * b.y - self.z * b.z,
            self.w * b.x + self.x * b.w + self.y * b.z - self.z * b.y,
            self.w * b.y - self.x * b.z + self.y * b.w + self.z * b.x,
            self.w * b.z + self.x * b.y - self.y * b.x + self.z * b.w,
        )

    def norm(self):
        return sqrt(self.w * self.w + self.x * self.x + self.y * self.y + self.z * self.z)

    def normalized(self):
        n = self.norm()
        if n < 1e-12:
            raise ValueError("Invalid quaternion")
        return Quaternion(self.w / n, self.x / n, self.y / n, self.z / n)

    def conjugate(self):
        return Quaternion(self.w, -self.x, -self.y, -self.z)

    def inverse(self):
        n2 = self.norm() ** 2
        if n2 < 1e-12:
            raise ValueError("Invalid quaternion")
        c = self.conjugate()
        return Quaternion(c.w / n2, c.x / n2, c.y / n2, c.z / n2)

    def rotate(self, v: Vec3) -> Vec3:
        p = Quaternion(0.0, v.x, v.y, v.z)
        r = self * p * self.inverse()
        return Vec3(r.x, r.y, r.z)

    def euler_zyx_deg(self):
        q = self.normalized()
        roll = atan2(2 * (q.w * q.x + q.y * q.z),
                     1 - 2 * (q.x * q.x + q.y * q.y))
        p = max(-1.0, min(1.0, 2 * (q.w * q.y - q.z * q.x)))
        pitch = asin(p)
        yaw = atan2(2 * (q.w * q.z + q.x * q.y),
                    1 - 2 * (q.y * q.y + q.z * q.z))
        return (degrees(roll), degrees(pitch), degrees(yaw))

    def rotation_angle_deg(self):
        """旋转角（度，取最短旋转 [0, 180]）。"""
        q = self.normalized()
        w = max(-1.0, min(1.0, abs(q.w)))
        return degrees(2.0 * acos(w))

    def finite(self):
        return isfinite(self.w) and isfinite(self.x) and isfinite(self.y) and isfinite(self.z)

    @staticmethod
    def from_axis_angle(axis: Vec3, angle_rad: float):
        a = axis.normalized()
        s = sin(angle_rad / 2.0)
        return Quaternion(cos(angle_rad / 2.0), a.x * s, a.y * s, a.z * s).normalized()


IDENTITY = Quaternion(1.0, 0.0, 0.0, 0.0)
Quaternion.IDENTITY = IDENTITY  # 与 Kotlin companion IDENTITY 对齐


# ============================================================
# 零偏 / 量程
# ============================================================
class GyroBiasCalibrator:
    """静态陀螺仪零偏估计：只喂静止样本，样本数 >= 100 才能取结果。"""

    def __init__(self):
        self.count = 0
        self.sx = self.sy = self.sz = 0.0

    def add(self, gyro_deg_per_sec: Vec3):
        if not gyro_deg_per_sec.finite():
            raise ValueError("Non-finite gyro sample")
        self.count += 1
        self.sx += gyro_deg_per_sec.x
        self.sy += gyro_deg_per_sec.y
        self.sz += gyro_deg_per_sec.z

    def sample_count(self):
        return self.count

    def result(self) -> Vec3:
        if self.count < BIAS_MIN_SAMPLES:
            raise ValueError("Collect at least %d stationary samples" % BIAS_MIN_SAMPLES)
        return Vec3(self.sx / self.count, self.sy / self.count, self.sz / self.count)

    def reset(self):
        self.count = 0
        self.sx = self.sy = self.sz = 0.0


class Mpu6050Scale:
    """MPU6050 原始寄存器值 → 物理单位（灵敏度随量程变化，默认 ±2g / ±500dps）。"""

    @staticmethod
    def accel_raw_to_mps2(raw: int, lsb_per_g: float = 16384.0):
        return raw / lsb_per_g * 9.80665

    @staticmethod
    def gyro_raw_to_deg_per_sec(raw: int, lsb_per_dps: float = 65.5):
        return raw / lsb_per_dps


# ============================================================
# Mahony 六轴姿态融合
# ============================================================
class MahonyAhrs:
    """六轴 Mahony AHRS；accel m/s²，gyro deg/s，dt 秒（0, 0.1]。"""

    def __init__(self, kp: float = 1.5, ki: float = 0.02, gravity_tolerance: float = 0.18):
        self.kp = kp
        self.ki = ki
        self.gravity_tolerance = gravity_tolerance
        self.q = IDENTITY
        self.integral = Vec3(0.0, 0.0, 0.0)

    def reset(self, initial: Optional[Quaternion] = None):
        self.q = (initial or IDENTITY).normalized()
        self.integral = Vec3(0.0, 0.0, 0.0)

    def update(self, accel_mps2: Vec3, gyro_dps: Vec3, dt: float):
        if not (0.0 < dt <= 0.1):
            raise ValueError("dt must be in (0, 0.1] seconds")
        if not accel_mps2.finite() or not gyro_dps.finite():
            raise ValueError("Non-finite IMU sample")

        gyro = gyro_dps * (pi / 180.0)
        an = accel_mps2.norm()
        g = 9.80665

        if an > 1e-8 and abs(an - g) <= self.gravity_tolerance * g:
            a = accel_mps2.normalized()
            q = self.q
            v = Vec3(
                2 * (q.x * q.z - q.w * q.y),
                2 * (q.w * q.x + q.y * q.z),
                q.w * q.w - q.x * q.x - q.y * q.y + q.z * q.z,
            )
            error = a.cross(v)
            self.integral = self.integral + error * (self.ki * dt)
            gyro = gyro + error * self.kp + self.integral

        omega = Quaternion(0.0, gyro.x, gyro.y, gyro.z)
        qdot = self.q * omega
        self.q = Quaternion(
            self.q.w + 0.5 * qdot.w * dt,
            self.q.x + 0.5 * qdot.x * dt,
            self.q.y + 0.5 * qdot.y * dt,
            self.q.z + 0.5 * qdot.z * dt,
        ).normalized()
        return self.q


# ============================================================
# 相对姿态与中立位
# ============================================================
class RelativeWristPose:
    """手部相对前臂的姿态，并扣除中立位参考。"""

    def __init__(self):
        self.neutral = None

    @staticmethod
    def relative(hand_world: Quaternion, forearm_world: Quaternion) -> Quaternion:
        return (forearm_world.inverse() * hand_world).normalized()

    def set_neutral(self, hand_world: Quaternion, forearm_world: Quaternion):
        self.neutral = self.relative(hand_world, forearm_world)

    def clear_neutral(self):
        self.neutral = None

    def delta(self, hand_world: Quaternion, forearm_world: Quaternion) -> Quaternion:
        if self.neutral is None:
            raise RuntimeError("Neutral pose has not been calibrated")
        current = self.relative(hand_world, forearm_world)
        return (self.neutral.inverse() * current).normalized()

    def angles(self, hand_world: Quaternion, forearm_world: Quaternion):
        """注意：这是数学 ZYX 欧拉角，不是临床掌屈/背伸/桡偏/尺偏。"""
        return self.delta(hand_world, forearm_world).euler_zyx_deg()

    def is_calibrated(self):
        return self.neutral is not None


# ============================================================
# 功能轴向标定 → 临床命名角度
# ============================================================
def _twist_angle_deg(q: Quaternion, axis: Vec3) -> Tuple[float, Quaternion]:
    """把 q 分解为绕 axis 的 twist 与剩余 swing：q = twist * swing。

    返回 (twist_angle_deg, twist_quaternion)；角度为绕 axis 的有符号旋转角。
    """
    q = q.normalized()
    if q.w < 0:
        q = Quaternion(-q.w, -q.x, -q.y, -q.z)
    vec = Vec3(q.x, q.y, q.z)
    proj = axis * vec.dot(axis)
    tw = Quaternion(q.w, proj.x, proj.y, proj.z)
    n = tw.norm()
    if n < 1e-9:
        return 0.0, IDENTITY
    tw = tw.normalized()
    angle = 2.0 * atan2(proj.dot(axis), tw.w)
    return degrees(angle), tw


@dataclass
class AxisCalibration:
    """由功能动作测得的屈伸轴与桡尺偏轴（定义在中立位相对姿态系下）。

    约定：绕 flex_axis 的正向旋转 = 掌屈；绕 radial_axis 的正向旋转 = 桡偏。
    """
    flex_axis: Vec3
    radial_axis: Vec3

    @staticmethod
    def from_deltas(flex_delta: Quaternion, radial_delta: Quaternion) -> "AxisCalibration":
        """用「中立位→掌屈保持位」和「中立位→桡偏保持位」的相对旋转求两个轴。"""
        if flex_delta.rotation_angle_deg() < MIN_AXIS_MOTION_DEG:
            raise ValueError("掌屈动作幅度太小，请保持掌屈姿势后重新采集")
        if radial_delta.rotation_angle_deg() < MIN_AXIS_MOTION_DEG:
            raise ValueError("桡偏动作幅度太小，请保持桡偏姿势后重新采集")

        def axis_of(q: Quaternion) -> Vec3:
            qq = q.normalized()
            if qq.w < 0:
                qq = Quaternion(-qq.w, -qq.x, -qq.y, -qq.z)
            v = Vec3(qq.x, qq.y, qq.z)
            if v.norm() < 1e-9:
                raise ValueError("动作旋转轴无效")
            return v.normalized()

        fa = axis_of(flex_delta)
        ra = axis_of(radial_delta)
        # 正交化：去掉桡偏轴在屈伸轴方向的分量
        ra = ra - fa * ra.dot(fa)
        if ra.norm() < 1e-6:
            raise ValueError("掌屈与桡偏动作轴共线，请按提示重新做两个方向的动作")
        ra = ra.normalized()
        ang = degrees(acos(max(-1.0, min(1.0, fa.dot(ra)))))
        if ang < MIN_AXIS_ANGLE_DEG:
            raise ValueError("掌屈轴与桡偏轴夹角过小（%.0f°），请重新标定" % ang)
        return AxisCalibration(fa, ra)

    def angles_deg(self, delta: Quaternion) -> Tuple[float, float]:
        """返回 (flex_deg, radial_deg)：掌屈为正/背伸为负；桡偏为正/尺偏为负。"""
        flex, q_flex = _twist_angle_deg(delta, self.flex_axis)
        rem = q_flex.inverse() * delta
        radial, _ = _twist_angle_deg(rem, self.radial_axis)
        return flex, radial

    def to_dict(self):
        return {"flex_axis": self.flex_axis.as_list(),
                "radial_axis": self.radial_axis.as_list()}

    @staticmethod
    def from_dict(d):
        fa = d["flex_axis"]; ra = d["radial_axis"]
        return AxisCalibration(Vec3(*fa).normalized(), Vec3(*ra).normalized())


# ============================================================
# 运动指标（ROM / 速度 / 稳定性 / 完成率）
# ============================================================
def motion_metrics(times_s: Sequence[float], angles_deg: Sequence[float]):
    """单通道角度的运动指标（与 Kotlin MotionMetrics / 参考实现一致）。"""
    if len(times_s) != len(angles_deg) or len(angles_deg) < MIN_METRIC_SAMPLES:
        raise ValueError("Need matching arrays with at least 3 samples")
    if any(b <= a for a, b in zip(times_s, times_s[1:])):
        raise ValueError("Timestamps must strictly increase")

    velocities = [
        (angles_deg[i] - angles_deg[i - 1]) / (times_s[i] - times_s[i - 1])
        for i in range(1, len(angles_deg))
    ]
    mean_v = sum(velocities) / len(velocities)
    mean_abs_v = sum(abs(v) for v in velocities) / len(velocities)
    std_v = sqrt(sum((v - mean_v) ** 2 for v in velocities) / len(velocities))
    return {
        "min_angle_deg": min(angles_deg),
        "max_angle_deg": max(angles_deg),
        "rom_deg": max(angles_deg) - min(angles_deg),
        "mean_abs_angular_velocity_deg_s": mean_abs_v,
        "angular_velocity_std_dev": std_v,
        "sample_count": len(angles_deg),
    }


def completion_ratio(actual_rom_deg: float, target_rom_deg: float):
    """训练动作完成率（仅训练反馈，不是疾病严重度评分）。"""
    if actual_rom_deg < 0 or target_rom_deg <= 0:
        raise ValueError("ROM must be non-negative and target must be positive")
    return max(0.0, min(1.0, actual_rom_deg / target_rom_deg))


# ============================================================
# 统一跟踪器
# ============================================================
class WristMotionTracker:
    """双 MPU6050 腕关节运动学跟踪器（线程安全）。

    两种输入：
      1) add_quaternion_frame(t, q_hand_world, q_forearm_world, counter)
         当前硬件 BLE 帧已带固件 AHRS 四元数（q1=手背/远端, q0=前臂/近端），
         跳过零偏/Mahony，直接进入相对姿态 → 标定轴分解 → 指标。
      2) add_raw_sample(t, hand_accel, hand_gyro, forearm_accel, forearm_gyro)
         原始数据模式：先零偏标定，再双路 Mahony，再相对姿态 → 指标。

    任何异常都会被捕获并记录到 quality.error，不向调用方崩溃。
    """

    def __init__(self, window_seconds=DEFAULT_WINDOW_SECONDS,
                 target_flex_rom_deg=DEFAULT_TARGET_FLEX_ROM_DEG,
                 target_radial_rom_deg=DEFAULT_TARGET_RADIAL_ROM_DEG):
        self._lock = threading.RLock()
        self.window_seconds = float(window_seconds)
        self.target_flex_rom_deg = float(target_flex_rom_deg)
        self.target_radial_rom_deg = float(target_radial_rom_deg)

        self.hand_ahrs = MahonyAhrs()
        self.forearm_ahrs = MahonyAhrs()
        self.bias_hand = GyroBiasCalibrator()
        self.bias_forearm = GyroBiasCalibrator()
        self.bias_ready = False
        self.bias_collecting = False
        self.bias_rejected = False
        self.bias_reject_reason = ""
        self._bias_h = Vec3(0.0, 0.0, 0.0)
        self._bias_f = Vec3(0.0, 0.0, 0.0)

        self.relative = RelativeWristPose()
        self.axis_calib: Optional[AxisCalibration] = None
        self._flex_delta: Optional[Quaternion] = None
        self._radial_delta: Optional[Quaternion] = None

        self._last_hand: Optional[Quaternion] = None
        self._last_forearm: Optional[Quaternion] = None
        self._last_t: Optional[float] = None
        self._last_raw_t: Optional[float] = None
        self._last_counter: Optional[int] = None
        self._last_angles: Optional[Tuple[float, float]] = None
        self._samples = deque()            # (t, flex_deg, radial_deg)
        self._source = "none"              # "firmware" | "raw" | "none"
        self._online = False
        self._disconnected = False
        self._error = ""
        self._error_count = 0
        self._frames_total = 0
        self._dropped_frames = 0
        self._last_gap_ms = None
        self._recent_times = deque(maxlen=25)
        self._last_online_t = None

    # ---------- 内部工具 ----------
    def _record_error(self, e):
        self._error = "%s: %s" % (type(e).__name__, e)
        self._error_count += 1

    def record_error(self, e):
        with self._lock:
            self._record_error(e)

    def _validate_time(self, t, counter=None):
        if not isfinite(t):
            raise ValueError("timestamp must be finite")
        if self._last_t is not None and t <= self._last_t:
            raise ValueError("timestamp must strictly increase")
        if counter is not None and self._last_counter is not None:
            gap = (int(counter) - int(self._last_counter)) & 0xFFFF
            if gap == 0:
                pass
            elif gap < 0x8000:
                if gap > 1:
                    self._dropped_frames += gap - 1
            else:
                # 乱序/回绕异常：不计丢帧，但保留告警计数
                self._error_count += 1
        if self._last_t is not None:
            self._last_gap_ms = round((t - self._last_t) * 1000.0, 1)
        self._last_t = t
        if counter is not None:
            self._last_counter = int(counter)

    def _prune(self, now):
        cutoff = now - self.window_seconds
        while self._samples and self._samples[0][0] < cutoff:
            self._samples.popleft()

    def _after_pose_update(self, now, q_hand, q_forearm):
        """拿到一对世界系姿态后：算相对姿态、临床角度（若已标定）、入窗口。"""
        self._last_hand = q_hand
        self._last_forearm = q_forearm
        self._online = True
        self._disconnected = False
        self._last_online_t = now
        if not self.relative.is_calibrated():
            self._last_angles = None
            return
        try:
            delta = self.relative.delta(q_hand, q_forearm)
            if self.axis_calib is None:
                self._last_angles = None
                return
            flex, radial = self.axis_calib.angles_deg(delta)
            self._last_angles = (flex, radial)
            self._samples.append((now, flex, radial))
            self._prune(now)
        except Exception as e:                              # noqa: BLE001
            self._record_error(e)
            self._last_angles = None

    # ---------- 输入 1：固件融合后的四元数帧 ----------
    def add_quaternion_frame(self, timestamp_s: float, q_hand_world: Quaternion,
                             q_forearm_world: Quaternion, counter: Optional[int] = None):
        with self._lock:
            try:
                if not q_hand_world.finite() or not q_forearm_world.finite():
                    raise ValueError("Non-finite quaternion")
                qh = q_hand_world.normalized()
                qf = q_forearm_world.normalized()
                self._validate_time(timestamp_s, counter)
                self._source = "firmware"
                self._frames_total += 1
                self._recent_times.append(timestamp_s)
                self._after_pose_update(timestamp_s, qh, qf)
            except Exception as e:                          # noqa: BLE001
                self._record_error(e)

    # ---------- 输入 2：原始双 IMU 样本（Mahony + 零偏） ----------
    def start_bias_calibration(self):
        with self._lock:
            self.bias_hand.reset()
            self.bias_forearm.reset()
            self.bias_ready = False
            self.bias_collecting = True
            self.bias_rejected = False
            self.bias_reject_reason = ""

    def finish_bias_calibration(self):
        with self._lock:
            if not self.bias_collecting:
                raise ValueError("尚未开始零偏校准")
            if self.bias_rejected:
                raise ValueError(self.bias_reject_reason or "检测到明显运动，请保持静止后重试")
            bh = self.bias_hand.result()
            bf = self.bias_forearm.result()
            self._bias_h, self._bias_f = bh, bf
            self.bias_ready = True
            self.bias_collecting = False
            self.hand_ahrs.reset()
            self.forearm_ahrs.reset()
            return bh, bf

    def add_raw_sample(self, timestamp_s: float, hand_accel: Vec3, hand_gyro: Vec3,
                       forearm_accel: Vec3, forearm_gyro: Vec3):
        """输入同一时刻的双传感器原始样本（m/s²、deg/s、秒）。"""
        with self._lock:
            try:
                for v in (hand_accel, hand_gyro, forearm_accel, forearm_gyro):
                    if not v.finite():
                        raise ValueError("Non-finite raw IMU sample")
                if not isfinite(timestamp_s):
                    raise ValueError("timestamp must be finite")

                if self.bias_collecting:
                    # 静止判定：任一传感器加速度偏离 1g 或角速度过大即拒绝本次标定
                    g = 9.80665
                    for acc in (hand_accel, forearm_accel):
                        if abs(acc.norm() - g) > BIAS_MAX_ACCEL_DEV_MPS2:
                            self.bias_rejected = True
                            self.bias_reject_reason = "检测到明显运动，请保持静止后重试"
                    for gy in (hand_gyro, forearm_gyro):
                        if gy.norm() > BIAS_MAX_GYRO_DPS:
                            self.bias_rejected = True
                            self.bias_reject_reason = "检测到明显运动，请保持静止后重试"
                    self.bias_hand.add(hand_gyro)
                    self.bias_forearm.add(forearm_gyro)
                    return

                if self._last_raw_t is None:
                    dt = 0.01
                else:
                    dt = timestamp_s - self._last_raw_t
                    if dt <= 0:
                        raise ValueError("timestamp must strictly increase")
                    if dt > 0.1:
                        # 数据中断后恢复：重置滤波器，避免大 dt 积分错误
                        self.hand_ahrs.reset()
                        self.forearm_ahrs.reset()
                        dt = 0.01
                self._last_raw_t = timestamp_s

                gh = hand_gyro - self._bias_h if self.bias_ready else hand_gyro
                gf = forearm_gyro - self._bias_f if self.bias_ready else forearm_gyro
                qh = self.hand_ahrs.update(hand_accel, gh, dt)
                qf = self.forearm_ahrs.update(forearm_accel, gf, dt)

                self._validate_time(timestamp_s)
                self._source = "raw"
                self._frames_total += 1
                self._recent_times.append(timestamp_s)
                self._after_pose_update(timestamp_s, qh, qf)
            except Exception as e:                          # noqa: BLE001
                self._record_error(e)

    # ---------- 校准 ----------
    def _current_relative(self):
        if self._last_hand is None or self._last_forearm is None:
            raise ValueError("尚未收到传感器姿态，无法校准")
        return RelativeWristPose.relative(self._last_hand, self._last_forearm)

    def set_neutral(self):
        with self._lock:
            if self._last_hand is None or self._last_forearm is None:
                raise ValueError("尚未收到传感器姿态，无法记录中立位")
            self.relative.set_neutral(self._last_hand, self._last_forearm)
            # 中立位变了，之前的轴向标定与指标窗口全部作废
            self.axis_calib = None
            self._flex_delta = None
            self._radial_delta = None
            self._samples.clear()
            self._last_angles = None
            return True

    def _delta_from_neutral(self):
        if not self.relative.is_calibrated():
            raise ValueError("请先记录中立位")
        cur = self._current_relative()
        return (self.relative.neutral.inverse() * cur).normalized()

    def capture_flex_axis(self):
        with self._lock:
            delta = self._delta_from_neutral()
            if delta.rotation_angle_deg() < MIN_AXIS_MOTION_DEG:
                raise ValueError("掌屈动作幅度太小，请保持掌屈姿势后重新采集")
            self._flex_delta = delta
            return self._maybe_build_axis()

    def capture_radial_axis(self):
        with self._lock:
            delta = self._delta_from_neutral()
            if delta.rotation_angle_deg() < MIN_AXIS_MOTION_DEG:
                raise ValueError("桡偏动作幅度太小，请保持桡偏姿势后重新采集")
            self._radial_delta = delta
            return self._maybe_build_axis()

    def _maybe_build_axis(self):
        if self._flex_delta is None or self._radial_delta is None:
            return False
        calib = AxisCalibration.from_deltas(self._flex_delta, self._radial_delta)
        self.axis_calib = calib
        self._samples.clear()
        return True

    def clear_calibration(self):
        with self._lock:
            self.relative.clear_neutral()
            self.axis_calib = None
            self._flex_delta = None
            self._radial_delta = None
            self._samples.clear()
            self._last_angles = None

    def export_calibration(self):
        with self._lock:
            if self.relative.neutral is None or self.axis_calib is None:
                return None
            n = self.relative.neutral
            return {
                "version": 1,
                "neutral": [n.w, n.x, n.y, n.z],
                "flex_axis": self.axis_calib.flex_axis.as_list(),
                "radial_axis": self.axis_calib.radial_axis.as_list(),
            }

    def import_calibration(self, d):
        with self._lock:
            try:
                n = d["neutral"]
                self.relative.neutral = Quaternion(n[0], n[1], n[2], n[3]).normalized()
                self.axis_calib = AxisCalibration.from_dict(d)
                self._samples.clear()
                return True
            except Exception as e:                          # noqa: BLE001
                self._record_error(e)
                return False

    # ---------- 断连 / 陈旧 ----------
    def mark_disconnected(self):
        with self._lock:
            if self._online:
                self._disconnected = True
            self._online = False
            self._samples.clear()
            self._last_angles = None

    def _is_online(self, now):
        if self._last_online_t is None:
            return False
        return (now - self._last_online_t) <= STALE_AFTER_SECONDS

    # ---------- 快照 ----------
    def snapshot(self, now: Optional[float] = None):
        with self._lock:
            now = time.time() if now is None else float(now)
            online = self._is_online(now) and not self._disconnected
            stale_ms = None
            if self._last_online_t is not None:
                stale_ms = round(max(0.0, now - self._last_online_t) * 1000.0, 1)

            def _c(v):
                v = round(float(v), 2)
                return 0.0 if v == 0 else v

            angles = None
            if online and self._last_angles is not None:
                flex, radial = self._last_angles
                angles = {
                    "flexion_deg": _c(flex),
                    "radial_deg": _c(radial),
                    "palmar_flexion_deg": _c(max(flex, 0.0)),
                    "dorsiflexion_deg": _c(max(-flex, 0.0)),
                    "radial_deviation_deg": _c(max(radial, 0.0)),
                    "ulnar_deviation_deg": _c(max(-radial, 0.0)),
                }

            metrics = None
            if online:
                self._prune(now)
                if len(self._samples) >= MIN_METRIC_SAMPLES:
                    times = [s[0] for s in self._samples]
                    flexs = [s[1] for s in self._samples]
                    rads = [s[2] for s in self._samples]
                    try:
                        mf = motion_metrics(times, flexs)
                        mr = motion_metrics(times, rads)
                        mf["completion_ratio"] = round(
                            completion_ratio(mf["rom_deg"], self.target_flex_rom_deg), 3)
                        mr["completion_ratio"] = round(
                            completion_ratio(mr["rom_deg"], self.target_radial_rom_deg), 3)
                        metrics = {
                            "flex": {k: (round(v, 2) if isinstance(v, float) else v)
                                     for k, v in mf.items()},
                            "radial": {k: (round(v, 2) if isinstance(v, float) else v)
                                       for k, v in mr.items()},
                            "window_seconds": self.window_seconds,
                            "target_flex_rom_deg": self.target_flex_rom_deg,
                            "target_radial_rom_deg": self.target_radial_rom_deg,
                        }
                    except Exception as e:                  # noqa: BLE001
                        self._record_error(e)

            neutral_ok = self.relative.is_calibrated()
            axis_ok = self.axis_calib is not None
            if not neutral_ok:
                calib_hint = "未标定：先记录中立位，再做掌屈/桡偏轴向标定"
            elif not axis_ok:
                calib_hint = "已记录中立位；请完成掌屈轴与桡偏轴采集"
            else:
                calib_hint = "已标定：可输出掌屈/背伸/桡偏/尺偏角度"

            fps = None
            if len(self._recent_times) >= 2:
                span = self._recent_times[-1] - self._recent_times[0]
                if span > 0:
                    fps = round((len(self._recent_times) - 1) / span, 1)

            if not online:
                if self._disconnected or self._last_online_t is None:
                    sensor_text = "传感器未连接/无数据"
                else:
                    sensor_text = "传感器数据中断（超过 %.1f 秒无新帧）" % STALE_AFTER_SECONDS
            else:
                sensor_text = "传感器在线"

            if self._source == "raw":
                source_text = "原始双 IMU（APP 内 Mahony 融合%s）" % (
                    "，零偏已校准" if self.bias_ready else "，零偏未校准")
            elif self._source == "firmware":
                source_text = "固件四元数帧（零偏/Mahony 由固件完成）"
            else:
                source_text = "暂无数据"

            return {
                "sensor_online": online,
                "sensor_text": sensor_text,
                "source": self._source,
                "source_text": source_text,
                "bias": {
                    "ready": self.bias_ready,
                    "collecting": self.bias_collecting,
                    "samples_hand": self.bias_hand.sample_count(),
                    "samples_forearm": self.bias_forearm.sample_count(),
                    "rejected": self.bias_rejected,
                    "reason": self.bias_reject_reason,
                },
                "calibration": {
                    "neutral": neutral_ok,
                    "axis": axis_ok,
                    "ready": neutral_ok and axis_ok,
                    "hint": calib_hint,
                },
                "angles": angles,
                "metrics": metrics,
                "quality": {
                    "frames_total": self._frames_total,
                    "dropped_frames": self._dropped_frames,
                    "last_gap_ms": self._last_gap_ms,
                    "stale_ms": stale_ms,
                    "fps": fps,
                    "error": self._error,
                    "error_count": self._error_count,
                },
                "disclaimer": DISCLAIMER,
            }
