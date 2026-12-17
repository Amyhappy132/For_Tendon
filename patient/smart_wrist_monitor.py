# -*- coding: utf-8 -*-
"""
智能护腕 + 桌面视觉：腱鞘炎预防与治疗全流程系统
阶段一（优化版）：桌面端手腕姿势实时监测与提醒

提醒规则（重要）：
    只在「双手累计高风险姿势时间」达到设定时长时提醒一次（默认 10 分钟），
    可选 10 / 20 / 30 分钟，运行中按 1 / 2 / 3 键切换。
    提醒后累计时长清零，开始下一个计时周期。
    （原有的 3 秒即时预警已按要求取消）

优化内容（相对基础版）：
    1. 同时识别两只手：左右手各自独立计算角度、独立累计时长
    2. 提醒时长可选：10 / 20 / 30 分钟，运行时按键切换、屏幕实时显示
    3. 角度指数平滑滤波：读数稳定不跳变
    4. 风险分级带迟滞带：避免在 15° / 30° 临界处反复横跳
    5. 手部短暂丢失有宽容期：不会因为一帧没检测到就清零计时
    6. 检测分辨率可降采样：降低 CPU 占用，画面仍按原始分辨率显示
    7. 自动记录 CSV 日志 + 退出时输出统计汇总（可直接用作课程报告数据）
    8. 摄像头断流自动重连，异常时优雅退出

按键说明（程序运行中）：
    q          退出程序
    1 / 2 / 3  把提醒时长设为 10 / 20 / 30 分钟
    s          保存当前画面截图到 captures/ 目录
    w          切换护腕佩戴手（左 / 右，默认右）；仅在使用蓝牙护腕时有效

依赖安装（Python 3.13 实测可用）：
    pip install opencv-python mediapipe numpy
    pip install plyer        # 可选：系统弹窗通知

模型文件：hand_landmarker.task（约 7.8MB）需与本脚本同目录，下载地址：
    https://hf-mirror.com/Leo-TX/mediapipe-hand/resolve/main/hand_landmarker.task

运行：python smart_wrist_monitor.py

声明：本程序为健康辅助设备原型，仅提供姿势提醒，不构成医疗诊断。
"""

import argparse
import csv
import os
import queue
import shutil
import sys
import tempfile
import time

import cv2
import numpy as np
import mediapipe as mp
from mediapipe.tasks.python import vision
from mediapipe.tasks.python.core.base_options import BaseOptions

# 蓝牙护腕数据源（与摄像头并行）。bleak 未安装 / 导入失败时自动退化成仅摄像头。
try:
    from bluetooth_source import (BleakWristband, merge_detections, fuse_detections,
                                  WRISTBAND_SIDE, BT_FRESH_TTL, BLE_AVAILABLE,
                                  FUSION_ALPHA_HW)
except Exception:  # noqa: BLE001
    BleakWristband = None
    merge_detections = None
    fuse_detections = None
    WRISTBAND_SIDE = "Right"
    BT_FRESH_TTL = 2.0
    BLE_AVAILABLE = False
    FUSION_ALPHA_HW = 0.8

# ==================== 全局配置（可按需调整） ====================
CAMERA_INDEX = 0                 # 摄像头编号，笔记本内置摄像头一般为 0
MAX_HANDS = 2                    # 同时识别的手部数量（1 或 2）
PROCESS_WIDTH = 640              # 送检分辨率宽度（降采样可降低 CPU 占用）

MEDIUM_RISK_THRESHOLD = 15.0     # 中风险角度阈值（度）
HIGH_RISK_THRESHOLD = 30.0       # 高风险角度阈值（度）
RISK_HYSTERESIS = 2.0            # 迟滞带（度）：设为 0 即为严格按 15° / 30° 分界
ANGLE_SMOOTH_ALPHA = 0.35        # 角度平滑系数（越小越平滑、越迟钝）

IMMEDIATE_ALERT_SECONDS = 0.0    # 已取消的 3 秒即时预警（保留此常量仅为兼容旧配置，0 = 关闭）
NO_HAND_GRACE_SECONDS = 1.0      # 手部丢失宽容期（秒），超过才认为离开画面
LOG_INTERVAL_SECONDS = 5.0       # CSV 数据记录间隔（秒）
BANNER_SECONDS = 10.0            # 休息提醒横幅在画面上停留的秒数

ALERT_TIME_OPTIONS_MIN = (10, 20, 30)   # 累计高风险提醒阈值可选值（分钟）
DEFAULT_ALERT_TIME_MIN = 10             # 默认阈值（分钟）

# MediaPipe 手部关键点索引（本项目用到的三个）
WRIST = 0        # 0：手腕
INDEX_MCP = 5    # 5：食指掌指关节（MCP）
MIDDLE_MCP = 9   # 9：中指掌指关节（MCP）

WINDOW_NAME = "Smart Wrist Monitor (press 'q' to quit)"

# ==================== 路径基准（兼容 PyInstaller 打包） ====================
# 打包成 exe 后，__file__ 指向的是 PyInstaller 的临时解包目录（onefile 模式下
# 退出即删除），不能用来放日志和数据库。所以这里区分两类目录：
#   RES_DIR  —— 只读资源（模型文件），随包内置，冻结时即 sys._MEIPASS
#   BASE_DIR —— 可写数据（logs / captures / wristguard.db），始终在 exe 同目录
# 未打包时两者相同，行为与原来完全一致。
if getattr(sys, "frozen", False):
    RES_DIR = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(sys.executable)))
    BASE_DIR = os.path.dirname(os.path.abspath(sys.executable))
else:
    RES_DIR = BASE_DIR = os.path.dirname(os.path.abspath(__file__))

MODEL_PATH = os.path.join(RES_DIR, "hand_landmarker.task")
LOG_DIR = os.path.join(BASE_DIR, "logs")
CAPTURE_DIR = os.path.join(BASE_DIR, "captures")


# ==================== 非 ASCII 路径兼容（Windows 必读） ====================
# MediaPipe / OpenCV 的 C++ 层在 Windows 上用 ANSI 编码打开文件，路径里只要
# 出现中文（或任何非 ASCII 字符）就会失败：
#   MediaPipe  -> RuntimeError: Unable to open file at ... , errno=-1
#   cv2.imwrite/cv2.imread -> 静默失败（返回 False，不生成文件）
# 实测 8.3 短路径也不能规避（短名里仍会保留中文字符）。
# 所以这里提供两个规避手段：模型换到纯 ASCII 缓存目录加载；图片改用
# cv2.imencode + Python 写文件（Python 的文件 API 是 Unicode 安全的）。

def is_ascii_path(path):
    """路径是否只包含 ASCII 字符。"""
    try:
        path.encode("ascii")
        return True
    except UnicodeEncodeError:
        return False


def _ascii_cache_dir():
    """
    找一个「路径全 ASCII 且可写」的缓存目录。

    依次尝试：系统临时目录 -> C:\\Users\\Public -> C:\\ProgramData。
    若 Windows 用户名是中文，临时目录会是非 ASCII，会自动跳到下一个候选。
    全部不可用时返回 None。
    """
    candidates = [
        os.path.join(tempfile.gettempdir(), "wristguard_cache"),
        os.path.join(os.environ.get("PUBLIC") or r"C:\Users\Public",
                     "WristGuard", "cache"),
        os.path.join(os.environ.get("PROGRAMDATA") or r"C:\ProgramData",
                     "WristGuard", "cache"),
    ]
    for directory in candidates:
        if not is_ascii_path(directory):
            continue
        try:
            os.makedirs(directory, exist_ok=True)
            probe = os.path.join(directory, "write_probe.tmp")
            with open(probe, "w", encoding="ascii") as fh:
                fh.write("ok")
            os.remove(probe)
            return directory
        except Exception:                                      # noqa: BLE001
            continue
    return None


_MODEL_PATH_CACHE = []


def resolve_model_path():
    """
    返回 MediaPipe 真正能打开的模型路径。

    * 程序目录本身是纯 ASCII：直接用同目录的 hand_landmarker.task（零开销）。
    * 程序目录含中文：把模型复制到一个纯 ASCII 的缓存目录，再从那里加载。

    失败返回 None。
    """
    if _MODEL_PATH_CACHE:
        return _MODEL_PATH_CACHE[0]
    if not os.path.exists(MODEL_PATH):
        return None
    if is_ascii_path(MODEL_PATH):
        _MODEL_PATH_CACHE.append(MODEL_PATH)
        return MODEL_PATH

    cache = _ascii_cache_dir()
    if cache is None:
        print("错误：程序所在目录含非 ASCII 字符（如中文），而系统中找不到可用的"
              "纯英文缓存目录，MediaPipe 无法加载模型。")
        print("建议：把整个程序文件夹移动到全英文路径下，例如 D:\\WristGuard\\")
        return None

    target = os.path.join(cache, os.path.basename(MODEL_PATH))
    try:
        need_copy = (not os.path.exists(target)
                     or os.path.getsize(target) != os.path.getsize(MODEL_PATH))
        if need_copy:
            print("[WristGuard] 程序路径含中文，正在把模型复制到纯英文缓存目录：")
            print("             {}".format(target))
            shutil.copy2(MODEL_PATH, target)
    except Exception as exc:                                   # noqa: BLE001
        print("错误：模型复制失败：{}".format(exc))
        return None
    _MODEL_PATH_CACHE.append(target)
    return target


def save_image(path, frame):
    """
    保存图片（中文路径安全版）。

    cv2.imwrite 在 Windows 上按 ANSI 打开文件，中文路径下会静默失败，
    因此改为 cv2.imencode 编码 + Python 写文件。成功返回 True。
    """
    ext = os.path.splitext(path)[1].lower() or ".png"
    try:
        ok, buf = cv2.imencode(ext, frame)
        if not ok:
            return False
        with open(path, "wb") as fh:
            fh.write(buf.tobytes())
        return True
    except Exception:                                          # noqa: BLE001
        return False

# 手部骨架连线（21 个关键点之间的骨骼连接关系，用于可视化）
HAND_CONNECTIONS = [
    (0, 1), (1, 2), (2, 3), (3, 4),          # 拇指
    (0, 5), (5, 6), (6, 7), (7, 8),          # 食指
    (5, 9), (9, 10), (10, 11), (11, 12),     # 中指
    (9, 13), (13, 14), (14, 15), (15, 16),   # 无名指
    (13, 17), (17, 18), (18, 19), (19, 20),  # 小指
    (0, 17),                                  # 手腕 - 小指根
]

# 风险等级颜色（BGR）
RISK_COLORS = {"LOW": (0, 200, 0), "MEDIUM": (0, 180, 255), "HIGH": (0, 0, 255)}
SIDE_CN = {"Left": "画面左侧", "Right": "画面右侧"}
SIDE_SHORT = {"Left": "L", "Right": "R"}


# ==================== 基础绘制工具 ====================
def put_text(frame, text, org, color, scale=0.7, thickness=2):
    """
    绘制带黑色描边的文字，保证在各种画面背景下清晰可读。

    描边厚度取 thickness + 1：小字号下若描边过粗，会盖住笔画本身、
    看起来像"重影"，因此这里只加粗一档。
    """
    x, y = org
    cv2.putText(frame, text, (x + 1, y + 1), cv2.FONT_HERSHEY_SIMPLEX,
                scale, (0, 0, 0), thickness + 1, cv2.LINE_AA)      # 黑色描边
    cv2.putText(frame, text, (x, y), cv2.FONT_HERSHEY_SIMPLEX,
                scale, color, thickness, cv2.LINE_AA)              # 前景文字


def draw_panel(frame, x1, y1, x2, y2, alpha=0.45):
    """
    在画面上叠加一块半透明黑色底衬。

    视频背景往往复杂（人影、桌面、衣物纹理），文字直接叠上去容易看不清，
    加一层底衬后 HUD 与状态栏的可读性会明显提升。
    """
    h, w = frame.shape[:2]
    x1, y1 = max(0, int(x1)), max(0, int(y1))
    x2, y2 = min(w, int(x2)), min(h, int(y2))
    if x2 <= x1 or y2 <= y1:
        return
    roi = frame[y1:y2, x1:x2]
    overlay = np.zeros_like(roi)
    cv2.addWeighted(overlay, alpha, roi, 1 - alpha, 0, roi)


def format_seconds(seconds):
    """把秒数格式化为 mm:ss（超过 1 小时则 hh:mm:ss）。"""
    seconds = int(max(0.0, seconds))
    h, rem = divmod(seconds, 3600)
    m, s = divmod(rem, 60)
    return "{:02d}:{:02d}:{:02d}".format(h, m, s) if h else "{:02d}:{:02d}".format(m, s)


# ==================== 核心算法 ====================
def calculate_wrist_angle(landmarks):
    """
    计算手腕桡偏/尺偏角度（度）——简化代理指标。

    以关键点 0（手腕）为顶点，计算「手腕 -> 食指MCP(5)」与
    「手腕 -> 中指MCP(9)」两条射线在图像平面上的夹角。
    手腕发生明显偏转、倾斜或旋转时该夹角随之改变，因此用它近似
    反映桡偏/尺偏程度（正式产品中该角度由护腕端 IMU 传感器测量）。

    参数：
        landmarks: 单只手的 21 个关键点（含归一化坐标 .x/.y）
    返回：
        float: 夹角（度）
    """
    p_wrist = np.array([landmarks[WRIST].x, landmarks[WRIST].y])
    p_index = np.array([landmarks[INDEX_MCP].x, landmarks[INDEX_MCP].y])
    p_middle = np.array([landmarks[MIDDLE_MCP].x, landmarks[MIDDLE_MCP].y])

    v1 = p_index - p_wrist     # 手腕 -> 食指MCP
    v2 = p_middle - p_wrist    # 手腕 -> 中指MCP

    denominator = np.linalg.norm(v1) * np.linalg.norm(v2)
    if denominator < 1e-9:      # 关键点重合时的保护，避免除零
        return 0.0
    cos_angle = np.clip(np.dot(v1, v2) / denominator, -1.0, 1.0)
    return float(np.degrees(np.arccos(cos_angle)))


def get_risk_level(angle):
    """
    根据手腕角度判定风险等级（无迟滞的严格判据）。

    判定规则（按项目要求）：
        0°  ~ 15° ：低风险（LOW，绿色）
        15° ~ 30° ：中风险（MEDIUM，黄色）
        > 30°     ：高风险（HIGH，红色）

    返回：
        (risk_level, risk_color)：等级字符串与对应 BGR 颜色
    """
    if angle > HIGH_RISK_THRESHOLD:
        return "HIGH", RISK_COLORS["HIGH"]
    if angle > MEDIUM_RISK_THRESHOLD:
        return "MEDIUM", RISK_COLORS["MEDIUM"]
    return "LOW", RISK_COLORS["LOW"]


class AngleSmoother:
    """
    角度指数平滑滤波器（EMA）。

    原始关键点每帧都有轻微抖动，直接使用会让角度数值乱跳、风险等级闪烁。
    采用一阶指数平滑：新值 = α × 当前测量值 + (1-α) × 上一平滑值。
    α 越小越平滑但响应越慢；默认 0.35 在稳定性与灵敏度之间较平衡。
    """

    def __init__(self, alpha=ANGLE_SMOOTH_ALPHA):
        self.alpha = alpha
        self.value = None

    def update(self, raw_angle):
        if self.value is None:
            self.value = raw_angle
        else:
            self.value = self.alpha * raw_angle + (1 - self.alpha) * self.value
        return self.value

    def reset(self):
        self.value = None


def classify_with_hysteresis(angle, previous_risk):
    """
    带迟滞带的等级判定，避免角度在阈值附近抖动时等级反复横跳。

    规则：升级用较高阈值，降级用「阈值 - 迟滞带」。
    例如迟滞带 2°：从 LOW 升到 MEDIUM 需要 ≥15°，而要从 MEDIUM 降回 LOW
    需要 <13°，中间的 2° 区间保持原等级。

    参数：
        angle: 平滑后的角度（度）
        previous_risk: 上一帧的等级（None 表示首次）
    返回：
        str: "LOW" / "MEDIUM" / "HIGH"
    """
    h = RISK_HYSTERESIS
    if previous_risk == "HIGH":
        if angle >= HIGH_RISK_THRESHOLD - h:
            return "HIGH"
        if angle >= MEDIUM_RISK_THRESHOLD - h:
            return "MEDIUM"
        return "LOW"
    if previous_risk == "MEDIUM":
        if angle >= HIGH_RISK_THRESHOLD:
            return "HIGH"
        if angle >= MEDIUM_RISK_THRESHOLD - h:
            return "MEDIUM"
        return "LOW"
    # 上一帧为低风险或首次监测
    if angle >= HIGH_RISK_THRESHOLD:
        return "HIGH"
    if angle >= MEDIUM_RISK_THRESHOLD:
        return "MEDIUM"
    return "LOW"


# ==================== 桌面提醒 ====================
def notify(title, message):
    """触发桌面提醒：控制台警告 + Windows 蜂鸣 + 可选系统弹窗。"""
    print("=" * 58)
    print("[{}] {}".format(time.strftime("%H:%M:%S"), message))
    print("=" * 58)

    # Windows 下蜂鸣提示（macOS 等平台自动跳过）
    try:
        import winsound
        winsound.Beep(1000, 300)
    except Exception:
        pass

    # 若安装了 plyer（pip install plyer），额外弹出系统通知
    try:
        from plyer import notification
        notification.notify(title=title, message=message, timeout=5)
    except Exception:
        pass


# ==================== 单只手的监测状态 ====================
class HandTracker:
    """
    单只手（按画面左/右侧区分）的监测状态。

    负责：角度平滑、风险等级（带迟滞）、累计高风险时长统计，
    以及用于报告的各项统计。

    注意：本版已取消「3 秒即时预警」，只保留由 SessionMonitor 统一管理的
    「累计高风险达到所选时长（10/20/30 分钟）提醒休息」。
    """

    def __init__(self, side):
        self.side = side                      # "Left" / "Right"（画面左/右侧）
        self.smoother = AngleSmoother()
        self.angle = None                     # 平滑后的角度
        self.risk = None                      # 当前风险等级
        self.high_start = None                # 本次连续高风险起点时刻（仅用于统计）
        self.last_seen = 0.0                  # 最近一次被检测到的时刻

        self.high_seconds = 0.0               # 累计高风险时长（秒，用于 10/20/30 分钟提醒）
        self.longest_high = 0.0               # 最长连续高风险时长（秒）
        self.frame_count = 0
        self.risk_samples = {"LOW": 0, "MEDIUM": 0, "HIGH": 0}

        # ---- 数据来源（摄像头 / 硬件 / 融合） ----
        self.source = None                    # "camera" | "hardware" | "fusion"
        self.camera_angle = None              # 本帧摄像头原始角度
        self.hardware_angle = None            # 本帧硬件（蓝牙护腕）角度
        self.alpha_hw = None                  # 融合时硬件权重（0~1）
        self.source_samples = {"camera": 0, "hardware": 0, "fusion": 0}

    def update(self, raw_angle, now, source=None, camera_angle=None,
               hardware_angle=None, alpha_hw=None):
        """
        用本帧的角度（可能是摄像头 / 硬件 / 融合值）更新状态。

        参数 source 等由融合层给出，仅用于记录与展示数据来源；不传时按摄像头处理。
        返回：
            (risk_level, high_elapsed)
            risk_level  : 平滑+迟滞后得到的等级
            high_elapsed: 本次连续高风险的持续秒数（非高风险时为 0.0，仅用于显示）
        """
        self.source = source or "camera"
        self.camera_angle = camera_angle
        self.hardware_angle = hardware_angle
        self.alpha_hw = alpha_hw
        if self.source in self.source_samples:
            self.source_samples[self.source] += 1
        # 累计高风险时长按帧间隔累加，比按帧数推算更准确；
        # 手重新出现时帧间隔可能很大，故上限截断到 0.5 秒，避免虚增
        dt = 0.0 if self.last_seen == 0.0 else min(0.5, max(0.0, now - self.last_seen))
        self.last_seen = now
        self.frame_count += 1

        self.angle = self.smoother.update(raw_angle)
        self.risk = classify_with_hysteresis(self.angle, self.risk)
        self.risk_samples[self.risk] += 1

        high_elapsed = 0.0
        if self.risk == "HIGH":
            if self.high_start is None:
                self.high_start = now
            high_elapsed = now - self.high_start
            self.high_seconds += dt                          # 累计高风险时长
            self.longest_high = max(self.longest_high, high_elapsed)
        else:
            self.reset_current()

        return self.risk, high_elapsed

    def reset_current(self):
        """重置「当前这段」连续高风险的计时（累计统计保留）。"""
        self.high_start = None

    def mark_lost(self):
        """手离开画面：等级显示为空，并重置当前计时。"""
        self.reset_current()
        self.risk = None
        self.angle = None
        self.source = None
        self.camera_angle = None
        self.hardware_angle = None
        self.alpha_hw = None
        self.smoother.reset()

    def risk_ratio_text(self):
        """各风险等级的占比文本，用于报告汇总。"""
        total = sum(self.risk_samples.values())
        if total == 0:
            return "无数据"
        return "低 {:.0%} / 中 {:.0%} / 高 {:.0%}".format(
            self.risk_samples["LOW"] / total,
            self.risk_samples["MEDIUM"] / total,
            self.risk_samples["HIGH"] / total)


# ==================== 会话级监测与记录 ====================
class SessionMonitor:
    """
    会话级监测器：管理双手状态、触发休息提醒、记录 CSV 日志、生成汇总。

    提醒规则（本版已取消 3 秒即时预警）：
      休息提醒：双手累计高风险时长达到 alert_minutes 分钟（10 / 20 / 30 可选）
                时才触发一次桌面提醒，触发后累计值清零，进入下一个周期。
    """

    def __init__(self, alert_minutes=DEFAULT_ALERT_TIME_MIN):
        self.alert_minutes = alert_minutes
        self.hands = {}                # side -> HandTracker
        self.start_time = time.time()
        self.rest_alert_count = 0
        self.banner_text = ""          # 画面上显示的预警文字
        self.banner_until = 0.0
        self.events = []               # (时刻, 类型, 内容)
        self._last_log_time = 0.0
        self._csv_file = None
        self._csv_writer = None
        self.csv_path = None

    # ---------- 手部状态 ----------
    def tracker(self, side):
        """取得（必要时创建）指定侧的监测状态。"""
        if side not in self.hands:
            self.hands[side] = HandTracker(side)
        return self.hands[side]

    def set_alert_minutes(self, minutes):
        """切换累计高风险提醒阈值（分钟）。"""
        self.alert_minutes = minutes
        self.log_event("设置", "累计高风险提醒阈值改为 {} 分钟".format(minutes))

    def log_event(self, kind, text):
        self.events.append((time.time(), kind, text))

    def total_high_seconds(self):
        """双手累计高风险时长（秒）。"""
        return sum(t.high_seconds for t in self.hands.values())

    # ---------- 每帧更新 ----------
    def update(self, detections, now, fusion_meta=None):
        """
        处理一帧的检测结果。

        参数：
            detections: [(side, raw_angle), ...]，本帧每只手的画面侧与角度（融合后）
            now: 当前时间戳（秒）
            fusion_meta: 可选，fuse_detections() 返回的逐手来源信息
                         {side: {source, camera_angle, hardware_angle, alpha_hw}}
        返回：
            list[(标题, 内容)]：本帧需要触发的桌面提醒
        """
        alerts = []
        seen = set()

        for side, raw_angle in detections:
            tracker = self.tracker(side)
            seen.add(side)
            meta = (fusion_meta or {}).get(side) or {}
            tracker.update(raw_angle, now,
                           source=meta.get("source"),
                           camera_angle=meta.get("camera_angle"),
                           hardware_angle=meta.get("hardware_angle"),
                           alpha_hw=meta.get("alpha_hw"))   # 只更新角度/等级/累计时长，不产生即时预警

        # 本帧未出现的手：超过宽容期才认为离开画面
        for side, tracker in self.hands.items():
            if side not in seen and tracker.risk is not None \
                    and now - tracker.last_seen > NO_HAND_GRACE_SECONDS:
                tracker.mark_lost()

        # 累计高风险时长达到设定时长 -> 休息提醒，并清零开始下一周期
        if self.total_high_seconds() >= self.alert_minutes * 60:
            self.rest_alert_count += 1
            alerts.append((
                "休息提醒",
                "累计高风险姿势时间已达设定的 {} 分钟，建议起身活动、放松手腕。".format(
                    self.alert_minutes)))
            for tracker in self.hands.values():
                tracker.high_seconds = 0.0

        # 记录事件并更新画面横幅
        for title, message in alerts:
            self.log_event(title, message)
            self.banner_text = message
            self.banner_until = now + BANNER_SECONDS

        self._log_snapshot(now)
        return alerts

    # ---------- CSV 日志 ----------
    def open_log(self, directory=LOG_DIR):
        """创建 CSV 日志文件（表头 + 文件句柄），失败时不影响主流程。"""
        try:
            os.makedirs(directory, exist_ok=True)
            self.csv_path = os.path.join(
                directory, "wrist_log_{}.csv".format(time.strftime("%Y%m%d_%H%M%S")))
            self._csv_file = open(self.csv_path, "w", newline="", encoding="utf-8-sig")
            self._csv_writer = csv.writer(self._csv_file)
            self._csv_writer.writerow([
                "时间", "手（画面侧）", "手腕角度(度)", "风险等级",
                "数据来源", "摄像头角度(度)", "硬件角度(度)", "融合硬件权重",
                "累计高风险(秒)", "最长连续高风险(秒)", "会话累计高风险(秒)",
                "提醒阈值(分钟)", "本帧预警数"])
            self._csv_file.flush()
            print("数据记录已开启:", self.csv_path)
        except Exception as e:                                  # noqa: BLE001
            print("警告：CSV 日志创建失败（不影响监测）：", e)
            self._csv_file = None

    def _log_snapshot(self, now):
        """按固定间隔把当前状态写入 CSV（避免逐帧写入导致文件过大）。"""
        if self._csv_writer is None or now - self._last_log_time < LOG_INTERVAL_SECONDS:
            return
        self._last_log_time = now
        total = self.total_high_seconds()
        stamp = time.strftime("%H:%M:%S")
        try:
            src_cn = {"camera": "摄像头", "hardware": "硬件", "fusion": "融合"}
            for side in sorted(self.hands):
                tracker = self.hands[side]
                self._csv_writer.writerow([
                    stamp, SIDE_CN[side],
                    "" if tracker.angle is None else round(tracker.angle, 1),
                    tracker.risk or "--",
                    src_cn.get(tracker.source, "--"),
                    "" if tracker.camera_angle is None else round(tracker.camera_angle, 1),
                    "" if tracker.hardware_angle is None else round(tracker.hardware_angle, 1),
                    "" if tracker.alpha_hw is None else round(tracker.alpha_hw, 2),
                    round(tracker.high_seconds, 1),
                    round(tracker.longest_high, 1),
                    round(total, 1), self.alert_minutes, len(self.events)])
            self._csv_file.flush()
        except Exception:                                       # noqa: BLE001
            pass

    def close_log(self):
        if self._csv_file is not None:
            self._csv_file.close()

    # ---------- 汇总 ----------
    def summary_lines(self):
        """生成会话统计汇总（控制台输出 + 写入文件，可用于课程报告）。"""
        duration = time.time() - self.start_time
        lines = [
            "会话时长: {}".format(format_seconds(duration)),
            "提醒时长设置: {} 分钟".format(self.alert_minutes),
            "休息提醒次数: {}".format(self.rest_alert_count),
        ]
        for side in sorted(self.hands):
            t = self.hands[side]
            ss = t.source_samples
            lines.append("  [{}] 有效帧 {} ；累计高风险 {} ；最长连续高风险 {:.1f}s ；占比 {} ；数据来源 融合{} / 硬件{} / 摄像头{}".format(
                SIDE_CN[side], t.frame_count, format_seconds(t.high_seconds),
                t.longest_high, t.risk_ratio_text(),
                ss.get("fusion", 0), ss.get("hardware", 0), ss.get("camera", 0)))
        return lines


# ==================== 画面绘制 ====================
def draw_hand_skeleton(frame, landmarks):
    """绘制单只手的 21 个关键点及骨架连线。"""
    h, w = frame.shape[:2]
    pts = [(int(lm.x * w), int(lm.y * h)) for lm in landmarks]

    for start, end in HAND_CONNECTIONS:
        cv2.line(frame, pts[start], pts[end], (0, 255, 0), 2, cv2.LINE_AA)
    for x, y in pts:
        cv2.circle(frame, (x, y), 3, (255, 255, 255), -1, cv2.LINE_AA)


def draw_angle_geometry(frame, landmarks, show_point_labels=False):
    """
    高亮显示参与角度计算的三个关键点（0 手腕、5 食指MCP、9 中指MCP）
    以及两条测量射线，方便课堂演示与讲解算法原理。
    """
    h, w = frame.shape[:2]
    pts = {idx: (int(landmarks[idx].x * w), int(landmarks[idx].y * h))
           for idx in (WRIST, INDEX_MCP, MIDDLE_MCP)}

    cv2.line(frame, pts[WRIST], pts[INDEX_MCP], (0, 0, 255), 2)
    cv2.line(frame, pts[WRIST], pts[MIDDLE_MCP], (0, 0, 255), 2)

    for idx in (WRIST, INDEX_MCP, MIDDLE_MCP):
        x, y = pts[idx]
        cv2.circle(frame, (x, y), 7, (0, 0, 255), 2)
        if show_point_labels:
            put_text(frame, "P{}".format(idx), (x + 9, y - 9),
                     (255, 255, 255), scale=0.45, thickness=1)


def build_hud_lines(monitor, now):
    """
    组织左上角 HUD 信息行。
    返回 [(文字, 颜色), ...]，逐行向下绘制。
    """
    lines = []
    for side in sorted(monitor.hands):
        tracker = monitor.hands[side]
        name = "{} hand".format(SIDE_SHORT[side])
        if tracker.angle is None:
            lines.append(("{}   --         no hand".format(name), (150, 150, 150)))
            continue
        risk = tracker.risk or "--"
        tag = {"fusion": " [FUS]", "hardware": " [HW]", "camera": " [CAM]"}.get(
            getattr(tracker, "source", None), "")
        text = "{}   {:5.1f} deg   {}{}".format(name, tracker.angle, risk, tag)
        lines.append((text, RISK_COLORS.get(risk, (200, 200, 200))))

    # 累计高风险时长 / 阈值（10 / 20 / 30 分钟可选）
    # 注意：阈值统一按整数分钟显示，避免阈值被设为小数时格式化报错
    total = monitor.total_high_seconds()
    lines.append(("Cumulative high-risk: {} / {:02.0f}:00 min   [keys 1/2/3]".format(
        format_seconds(total), monitor.alert_minutes), (255, 255, 255)))
    return lines


def draw_overlay(frame, result, monitor, now, fps, session_seconds, wrist_side="Right"):
    """
    在视频帧上叠加显示全部信息：
      1. 每只手的骨架、角度测量几何、当前角度与等级标签
      2. 左上角 HUD：双手角度、风险等级、累计高风险时长
      3. 顶部预警横幅（触发后红色闪烁）
      4. 底部状态栏：FPS、会话时长、按键提示
    注意：cv2.putText 无法渲染中文，画面文字使用英文，中文提示走控制台。
    """
    hand_count = len(result.hand_landmarks)

    # 1) 双手骨架与角度标注
    for index, landmarks in enumerate(result.hand_landmarks):
        draw_hand_skeleton(frame, landmarks)
        draw_angle_geometry(frame, landmarks, show_point_labels=(hand_count == 1))

        side = side_of(landmarks)
        tracker = monitor.hands.get(side)
        h, w = frame.shape[:2]
        x = int(landmarks[WRIST].x * w)
        y = int(landmarks[WRIST].y * h)
        if tracker is not None and tracker.angle is not None:
            label = "{} {:.1f} {}".format(SIDE_SHORT[side], tracker.angle,
                                          tracker.risk or "")
            color = RISK_COLORS.get(tracker.risk, (200, 200, 200))
            put_text(frame, label, (x - 40, y + 30), color, scale=0.6, thickness=2)

    # 2) 左上角 HUD（顶部 70px 留给预警横幅）：先铺半透明底衬再写字
    hud_lines = build_hud_lines(monitor, now)
    panel_w = 0
    for text, _ in hud_lines:
        (tw, _th), _ = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, 0.62, 2)
        panel_w = max(panel_w, tw)
    panel_h = 30 * len(hud_lines) + 18
    draw_panel(frame, 0, 96, panel_w + 30, 96 + panel_h, alpha=0.5)

    y = 124
    for text, color in hud_lines:
        put_text(frame, text, (12, y), color, scale=0.62, thickness=2)
        y += 30

    # 3) 预警横幅：仅当「累计高风险达到设定时长」的休息提醒触发时显示
    #    画面上统一显示英文横幅（cv2.putText 不支持中文），
    #    具体的中文提醒内容通过控制台与系统通知给出
    if now < monitor.banner_until and int(now * 2) % 2 == 0:
        cv2.rectangle(frame, (0, 0), (frame.shape[1], 70), (0, 0, 255), -1)
        put_text(frame, "!! REST REMINDER: RELAX YOUR WRIST !!",
                 (10, 45), (255, 255, 255), scale=0.8, thickness=2)

    # 4) 底部状态栏（分两行 + 底衬，避免一行过长被裁切、且更清晰）
    h = frame.shape[0]
    draw_panel(frame, 0, h - 54, frame.shape[1], h, alpha=0.5)
    put_text(frame, "FPS {:.1f} | Session {} | cumulative high-risk: {} | rest alert at: {} min".format(
        fps, format_seconds(session_seconds),
        format_seconds(monitor.total_high_seconds()),
        int(monitor.alert_minutes)),
        (10, h - 32), (235, 235, 235), scale=0.52, thickness=1)
    put_text(frame, "[q] quit   [1/2/3] alert min   [s] screenshot   [w] wrist: {}".format(
        "Left" if wrist_side == "Left" else "Right"),
             (10, h - 10), (235, 235, 235), scale=0.52, thickness=1)


def side_of(landmarks):
    """
    判断这只手位于画面左侧还是右侧（用于区分双手）。

    说明：以手腕关键点的水平位置为准，标签 L / R 指"画面左/右侧"，
    而不是解剖学上的左右手，避免镜像画面带来的歧义。
    """
    return "Left" if landmarks[WRIST].x < 0.5 else "Right"


# ==================== 摄像头与检测器 ====================
def open_camera(index=CAMERA_INDEX):
    """打开摄像头，失败返回 None。"""
    cap = cv2.VideoCapture(index)
    if not cap.isOpened():
        return None
    # 尽量以 640x480 采集，兼顾速度与清晰度
    cap.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
    cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
    return cap


def create_landmarker():
    """
    创建 MediaPipe HandLandmarker 检测器（Tasks API，支持双手）。

    运行模式为 VIDEO（视频流模式，内部启用跟踪，速度更快）。
    若模型文件缺失，给出明确的下载提示并返回 None。
    """
    if not os.path.exists(MODEL_PATH):
        print("错误：未找到模型文件 hand_landmarker.task（应在脚本同目录）。")
        print("请从以下任一地址下载后放入目录 {}：".format(BASE_DIR))
        print("  https://storage.googleapis.com/mediapipe-models/"
              "hand_landmarker/hand_landmarker/float16/latest/"
              "hand_landmarker.task")
        print("  https://hf-mirror.com/Leo-TX/mediapipe-hand/resolve/"
              "main/hand_landmarker.task")
        return None

    # 路径含中文时，MediaPipe 的 C++ 层打不开文件，这里换成纯 ASCII 路径
    model_path = resolve_model_path()
    if model_path is None:
        return None

    options = vision.HandLandmarkerOptions(
        base_options=BaseOptions(model_asset_path=model_path),
        running_mode=vision.RunningMode.VIDEO,
        num_hands=MAX_HANDS,
        min_hand_detection_confidence=0.6,
        min_hand_presence_confidence=0.5,
        min_tracking_confidence=0.5,
    )
    return vision.HandLandmarker.create_from_options(options)


# ==================== 主流程 ====================
def parse_cli_args():
    """解析命令行参数：护腕佩戴手（默认右手）。"""
    parser = argparse.ArgumentParser(
        description="智能护腕 + 桌面视觉：腱鞘炎预防系统（桌面端）")
    parser.add_argument(
        "--side", choices=("left", "right"), default="right",
        help="护腕佩戴的手（蓝牙角度覆盖该侧）：left=左手，right=右手（默认）")
    args = parser.parse_args()
    return "Left" if args.side == "left" else "Right"


def main(wrist_side="Right"):
    """主流程：打开摄像头 -> 逐帧检测双手 -> 计算角度 -> 判定风险 -> 显示与提醒。"""
    landmarker = create_landmarker()
    if landmarker is None:
        return

    cap = open_camera()
    if cap is None:
        print("错误：无法打开摄像头（编号 {}）。".format(CAMERA_INDEX))
        print("请检查摄像头是否被其他程序占用，或修改代码顶部的 CAMERA_INDEX。")
        landmarker.close()
        return

    monitor = SessionMonitor(DEFAULT_ALERT_TIME_MIN)
    monitor.open_log()

    # 蓝牙护腕数据源（与摄像头并行；连接失败则仅用摄像头，不影响主流程）
    bt_queue = queue.Queue()
    bt_source = None
    bt_latest = {}                 # side -> (angle, timestamp)
    if BleakWristband is not None:
        try:
            bt_source = BleakWristband(bt_queue, side=wrist_side)
            bt_source.start()
            print("[蓝牙] 护腕数据源已启动（佩戴手：{}，后台连接中，失败则仅用摄像头）".format(
                "左" if wrist_side == "Left" else "右"))
        except Exception as e:     # noqa: BLE001
            print("[蓝牙] 未启用（仅摄像头）：", e)
            bt_source = None

    print("=" * 58)
    print(" 智能护腕 + 桌面视觉 · 腱鞘炎预防系统（桌面端优化版）")
    print(" 摄像头已打开，最多同时监测 {} 只手".format(MAX_HANDS))
    print(" 使用说明：")
    print("   1. 双手手掌面向摄像头，保持手腕自然伸直 -> 低风险")
    print("   2. 向桡侧/尺侧偏转手腕 -> 观察角度与风险等级变化")
    print("   3. 双手累计高风险姿势时间达到设定时长才提醒（默认 {} 分钟）".format(
        monitor.alert_minutes))
    print("      提醒后累计时长清零，重新开始计时（已取消 3 秒即时预警）")
    print("   4. 运行中按键：1/2/3 切换提醒时长(10/20/30 分钟)，")
    print("      s 保存截图，q 退出，w 切换护腕佩戴手(左/右，当前：{})".format(
        "左" if wrist_side == "Left" else "右"))
    print(" 提示：本程序为健康辅助原型，不用于医疗诊断。")
    print("=" * 58)

    failures = 0                     # 连续读帧失败计数（用于断流重连）
    fps = 0.0
    last_frame_time = time.time()

    try:
        while True:
            ret, frame = cap.read()

            # 摄像头断流：重试若干次仍失败则退出（避免死循环卡住）
            if not ret:
                failures += 1
                if failures > 30:
                    print("警告：摄像头连续读帧失败，程序退出。")
                    break
                time.sleep(0.05)
                continue
            failures = 0

            now = time.time()
            dt = now - last_frame_time
            last_frame_time = now
            if dt > 0:
                fps = 0.9 * fps + 0.1 * (1.0 / dt) if fps else 1.0 / dt

            # 镜像翻转（符合照镜子的直觉），再降采样送检（降低 CPU 占用）
            frame = cv2.flip(frame, 1)
            h, w = frame.shape[:2]
            if PROCESS_WIDTH and w > PROCESS_WIDTH:
                scale = PROCESS_WIDTH / float(w)
                detect_frame = cv2.resize(frame, (PROCESS_WIDTH, int(h * scale)),
                                          interpolation=cv2.INTER_AREA)
            else:
                detect_frame = frame
            rgb_frame = cv2.cvtColor(detect_frame, cv2.COLOR_BGR2RGB)

            # 手部关键点检测（VIDEO 模式要求毫秒时间戳单调递增）
            result = landmarker.detect_for_video(
                mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb_frame),
                int(now * 1000))

            # 逐手计算角度（关键点为归一化坐标，可直接在原分辨率画面上绘制）
            detections = [(side_of(lm), calculate_wrist_angle(lm))
                          for lm in result.hand_landmarks]

            # 融合硬件（蓝牙护腕）与摄像头角度：硬件在线时加权融合，未连接/失联回退纯摄像头
            fusion_meta = None
            if bt_source is not None and fuse_detections is not None:
                while not bt_queue.empty():
                    b_side, b_angle, b_ts = bt_queue.get_nowait()
                    bt_latest[b_side] = (b_angle, b_ts)
                # 丢弃过期的蓝牙读数（失联侧交回摄像头 / 标记离开）
                bt_latest = {s: v for s, v in bt_latest.items()
                             if now - v[1] <= BT_FRESH_TTL}
                # 只有 GATT 真连上时才把硬件读数并入融合
                hw_latest = bt_latest if getattr(bt_source, "connected", False) else {}
                detections, fusion_meta = fuse_detections(
                    detections, hw_latest, now, BT_FRESH_TTL, FUSION_ALPHA_HW)

            # 更新监测状态并触发提醒
            for title, message in monitor.update(detections, now, fusion_meta):
                notify(title, message)

            # 叠加显示
            draw_overlay(frame, result, monitor, now, fps,
                         now - monitor.start_time, wrist_side)
            cv2.imshow(WINDOW_NAME, frame)

            # 按键处理
            key = cv2.waitKey(1) & 0xFF
            if key == ord("q"):
                break
            elif key in (ord("1"), ord("2"), ord("3")):
                monitor.set_alert_minutes(ALERT_TIME_OPTIONS_MIN[key - ord("1")])
                print("提醒时长已设为 {} 分钟".format(monitor.alert_minutes))
            elif key == ord("w"):
                if bt_source is not None:
                    new_side = "Left" if bt_source.side == "Right" else "Right"
                    bt_source.side = new_side
                    wrist_side = new_side
                    bt_latest.clear()   # 丢弃旧佩戴侧读数，避免串到另一只手
                    print("护腕佩戴手已切换为：{}".format(
                        "左" if new_side == "Left" else "右"))
            elif key == ord("s"):
                try:
                    os.makedirs(CAPTURE_DIR, exist_ok=True)
                    path = os.path.join(CAPTURE_DIR, "shot_{}.png".format(
                        time.strftime("%Y%m%d_%H%M%S")))
                    if save_image(path, frame):
                        print("截图已保存:", path)
                    else:
                        print("截图保存失败:", path)
                except Exception as e:                          # noqa: BLE001
                    print("截图保存失败:", e)
    finally:
        if bt_source is not None:
            bt_source.stop()
        cap.release()
        cv2.destroyAllWindows()
        landmarker.close()

        # 退出前的统计汇总（控制台 + 文件，供课程报告使用）
        lines = monitor.summary_lines()
        print("=" * 58)
        print("本次监测统计汇总")
        for line in lines:
            print("  " + line)
        print("=" * 58)
        try:
            os.makedirs(LOG_DIR, exist_ok=True)
            summary_path = os.path.join(LOG_DIR, "summary_{}.txt".format(
                time.strftime("%Y%m%d_%H%M%S")))
            with open(summary_path, "w", encoding="utf-8") as f:
                f.write("智能护腕 · 桌面端监测统计汇总\n")
                f.write("生成时间: {}\n".format(time.strftime("%Y-%m-%d %H:%M:%S")))
                f.write("\n".join(lines) + "\n")
            print("汇总已保存:", summary_path)
        except Exception as e:                                  # noqa: BLE001
            print("汇总保存失败:", e)
        monitor.close_log()
        print("程序已退出。")


if __name__ == "__main__":
    wrist_side = parse_cli_args()
    main(wrist_side=wrist_side)
