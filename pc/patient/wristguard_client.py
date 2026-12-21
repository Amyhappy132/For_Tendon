# -*- coding: utf-8 -*-
"""
智能手环 + 桌面视觉：腱鞘炎预防与治疗系统
桌面客户端（WristGuard Console）

架构说明：
    本客户端采用「本地服务 + 浏览器界面」形态：
      - 界面：HTML/CSS/JS（零第三方前端依赖），浏览器打开即是操作窗口
      - 后端：Python 标准库 http.server（零新增 pip 依赖）
      - 监测引擎：后台线程运行，复用 smart_wrist_monitor.py 的全部核心算法
        （角度计算、EMA 平滑、迟滞分级、累计高风险提醒、CSV 日志、汇总报告）

功能入口：
    [可用]  实时监测     —— 摄像头 + 手部姿态识别，可开始/停止/切换提醒时长/截图
    [可用]  手环设备连接 —— 蓝牙护腕已接入（佩戴手可选，连接状态实时显示）
    [可用]  数据统计报告 —— 整合摄像头视觉数据与蓝牙护腕传感器数据，统一汇总分析可视化
    [可用]  康复训练指导 —— 拉伸动作演示与训练计时
    [可用]  设置中心     —— 阈值 · 提醒 · 佩戴手 · 数据路径

界面架构：
    客户端采用「侧边导航 + 独立视图」结构，每个功能模块为独立页面，
    通过左侧导航在模块间切换，职责分离、互不混杂。

接口一览：
    GET  /                客户端界面
    GET  /video           MJPEG 视频流（监测中为实时画面，未开始为占位图）
    GET  /api/status      实时状态 JSON（会话统计、双手角度/风险等）
    GET  /api/screenshot  保存当前画面截图
    POST /api/start       开始监测 {alert_minutes: 10/20/30}
    POST /api/stop        停止监测（生成会话汇总）
    POST /api/alert       运行中切换提醒时长 {minutes}
    POST /api/wrist_side  切换护腕佩戴手 {side: left/right}
    GET  /api/report      数据统计报告 JSON（摄像头/手环双源整合汇总与分析）

运行：
    直接运行本文件，或双击 run_wristguard.bat
    本地地址：http://127.0.0.1:8765/（端口被占用时自动向后探测）

声明：本程序为健康辅助设备原型，仅提供姿势提醒，不构成医疗诊断。
"""

import argparse
import json
import os
import queue
import socket
import sys
import threading
import time
import traceback
import urllib.parse
import uuid
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import cv2
import numpy as np
import mediapipe as mp

# 让本文件无论从哪个工作目录启动，都能 import 同目录的监测核心
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
if BASE_DIR not in sys.path:
    sys.path.insert(0, BASE_DIR)

import smart_wrist_monitor as core   # noqa: E402  (复用核心算法与配置)
import auth_db                       # noqa: E402  (账户 / 凭据 / 会话，SQLite)
import data_db                       # noqa: E402  (患者 / 会话 / 样本 / 告警，同一 SQLite)
import lan_service                   # noqa: E402  (局域网发现 / 配对 / 在线状态)
import remote_sync                   # noqa: E402  (患者端 → 管理端主机 的增量同步)
import apikey_store                  # noqa: E402  (DeepSeek API Key：服务端存管 / 检测 / 代理)
import wrist_motion                  # noqa: E402  (双 MPU6050 腕关节运动学算法包)


# ==================== 控制台编码（打包成 exe 后必需） ====================
# 原来靠 run_wristguard.bat 里的 chcp 65001 保证中文正常显示；直接双击 exe 时
# 控制台默认是 GBK 代码页，中文会变乱码。这里在启动时统一切到 UTF-8，
# 效果等价于原来的 chcp 65001，源码运行与打包运行行为一致。
def _setup_console_encoding():
    if os.name != "nt":
        return
    try:
        import ctypes
        ctypes.windll.kernel32.SetConsoleOutputCP(65001)
        ctypes.windll.kernel32.SetConsoleCP(65001)
    except Exception:                                      # noqa: BLE001
        pass
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:                                  # noqa: BLE001
            pass


# ==================== 视频占位图（监测未开始时显示） ====================
def _build_placeholder_jpeg():
    """生成"监测未开始"的占位画面（cv2.putText 不支持中文，故用英文提示）。"""
    frame = np.full((480, 640, 3), 18, dtype=np.uint8)
    for y in range(0, 480, 24):                       # 极淡的横纹背景，避免纯黑单调
        cv2.line(frame, (0, y), (640, y), (26, 30, 34), 1)
    core.put_text(frame, "WristGuard Console", (20, 210), (120, 160, 220), 0.9, 2)
    core.put_text(frame, "Monitoring is OFF", (20, 250), (200, 200, 200), 0.7, 2)
    core.put_text(frame, "Press [开始监测] on the right panel", (20, 290),
                  (150, 150, 150), 0.55, 1)
    ok, buf = cv2.imencode(".jpg", frame, [cv2.IMWRITE_JPEG_QUALITY, 85])
    return buf.tobytes() if ok else b""


PLACEHOLDER_JPEG = _build_placeholder_jpeg()


def _close_landmarker(landmarker):
    """
    关闭 MediaPipe 检测器。

    真机实测（mediapipe 0.10.35 + Windows）：close() 可能阻塞十几秒才返回。
    因此放在守护线程里执行，绝不拖住"停止监测"的收尾流程与会话汇总。
    """
    try:
        landmarker.close()
    except Exception:                                          # noqa: BLE001
        pass


def open_camera_fast():
    """
    打开摄像头，优先用 CAP_DSHOW 后端。

    原因：Windows 上 cv2.VideoCapture 默认走 MSMF 后端，实测初始化要 10~15 秒，
    界面上表现为点"开始监测"后长时间无响应；CAP_DSHOW 通常 1 秒内即可打开。
    若 DSHOW 不可用则自动回退到 MSMF / 默认后端。
    """
    for backend in (cv2.CAP_DSHOW, cv2.CAP_MSMF, cv2.CAP_ANY):
        try:
            cap = cv2.VideoCapture(core.CAMERA_INDEX, backend)
            if cap.isOpened():
                cap.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
                cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
                return cap
            cap.release()
        except Exception:                                      # noqa: BLE001
            continue
    return None


# ==================== 监测引擎（后台线程） ====================
class MonitorEngine:
    """
    监测引擎：负责摄像头采集、手部检测、状态更新、画面绘制与 JPEG 编码。

    线程模型：
      - start() 在调用线程里完成资源初始化（摄像头 + 模型，约 1~2 秒），
        随后把逐帧处理交给后台线程；
      - /video 与 /api/status 从共享状态读取最新帧与统计（加锁）。

    可测试性：
        构造时可注入假的 camera / landmarker（见 smoke test），
        默认则调用 core.open_camera / core.create_landmarker 使用真实设备。
    """

    def __init__(self, camera=None, landmarker=None):
        self._lock = threading.Lock()
        self.camera = camera
        self.landmarker = landmarker

        self.running = False
        self.starting = False                 # 正在初始化（摄像头/模型加载中）
        self.thread = None
        self.error = None
        self.jpeg = PLACEHOLDER_JPEG
        self.frame_seq = 0                 # 帧版本号，/video 据此判断有无新帧
        self.last_frame = None             # 最近一帧（带叠加信息的 ndarray），供截图用
        self.monitor = None                # core.SessionMonitor
        self.last_summary = []             # 上一次会话的汇总文本
        self.last_session_seconds = 0.0    # 上一次会话总时长（停止后供状态栏显示）
        self.pending_alert_minutes = core.DEFAULT_ALERT_TIME_MIN
        self._last_frame_time = 0.0
        self._fps = 0.0

        # ---- 设置（提示音 / 弹窗 / 佩戴手 / 提醒时长，持久化） ----
        self.settings = self._load_settings()
        self.pending_alert_minutes = self._clamp_alert_minutes(
            self.settings.get("alert_minutes"))

        # ---- 蓝牙护腕数据源（与摄像头并行；连接失败则仅用摄像头） ----
        self.pending_wrist_side = self.settings.get("wrist_side") or core.WRISTBAND_SIDE
        self.wrist_side = self.pending_wrist_side
        self.bt_source = None        # BleakWristband 实例
        self._bt_queue = None        # 蓝牙解析后的 (side, angle, ts) 队列
        self.bt_latest = {}          # side -> (angle, timestamp)
        self.bt_status = {           # 供 /api/status 与界面展示
            "available": core.BLE_AVAILABLE, "connected": False,
            "side": self.wrist_side, "fresh": False,
            "text": ("无蓝牙" if not core.BLE_AVAILABLE else "未连接"),
            "state": "idle", "hint": "", "scanning": False, "device": None,
        }
        self._bt_scan_ts = 0.0       # 最近一次发起扫描的时刻
        # 融合状态（每次监测循环刷新，供 /api/status、叠加层与前端展示）
        self.fusion_info = {
            "enabled": False, "mode": "camera", "alpha_hw": 0.0,
            "label": "仅摄像头（硬件未连接/无有效帧）", "sides": {},
        }

        # ---- 腕关节运动学（双 MPU6050 算法包，与视觉融合相互独立） ----
        self.wrist_motion = wrist_motion.WristMotionTracker()
        self._load_wrist_calibration()

        self._abort = False

        self._report = self._new_report()   # 双源（摄像头/手环）统计累计

        # ---- 负荷累计（每日/每周累计监测时长，持久化） ----
        self.exposure = self._load_exposure()

        # ---- 三档报警配置（预设 / 自定义，持久化） ----
        self.alarm_config = self._load_alarm_config()
        self.alarm_level = 0          # 当前生效的最高档 0/1/2/3
        self._cont_high = 0.0         # 连续高风险累计秒数（独立于休息提醒的重置）
        self._last_high_ts = 0.0      # 最近一次处于高风险的时刻
        self.biz_patient_id = None    # 当前会话归属患者（业务库）
        self.biz_session_id = None    # 当前业务会话 id
        self._sample_buf = []         # 待入库的姿态样本缓冲
        self._last_sample = 0.0       # 上次采样时刻（1Hz 抽样）
        self.alarm_fired = {"L1": False, "L2": False, "L3": False}
        self._bt_reported_state = None

    # ---------- 生命周期 ----------
    def start(self, alert_minutes=None, wrist_side=None):
        """
        开始监测。初始化（摄像头 + 模型）在监测线程内异步完成，
        接口立即返回，前端通过状态接口的 starting 字段获取启动进度。
        返回 (成功与否, 提示消息)。
        """
        if self.running or self.starting:
            return False, "监测已在进行中或正在启动"

        if alert_minutes:
            self.pending_alert_minutes = self._clamp_alert_minutes(alert_minutes)
        if wrist_side in ("left", "Left"):
            self.pending_wrist_side = "Left"
        elif wrist_side in ("right", "Right"):
            self.pending_wrist_side = "Right"

        self.starting = True
        self._abort = False
        self.error = None
        self.thread = threading.Thread(target=self._startup_and_loop,
                                       daemon=True, name="monitor")
        self.thread.start()
        return True, "正在启动监测…"

    def stop(self):
        """
        停止监测：本方法只发信号并等待线程结束。

        重要：所有资源清理都在监测线程自己的 finally 里完成。
        OpenCV 原生层不允许在线程 A 还在 cap.read() 里时由线程 B 调用
        camera.release()，否则会在 C 层死锁（真机验证时踩过）。
        """
        if not (self.running or self.starting):
            return False, "当前没有正在进行的监测"

        self._abort = True
        self.running = False
        thread = self.thread
        if thread is not None:
            thread.join(timeout=12.0)
            self.thread = None
            if thread.is_alive():
                return False, "监测线程未能及时退出，建议重启客户端"
        return True, "监测已停止"

    def _finalize_session(self):
        """生成会话汇总（控制台 + 文件），关闭 CSV。stop 与异常退出共用。"""
        try:
            if self._sample_buf and self.biz_patient_id and self.biz_session_id:
                data_db.add_records(self.biz_patient_id, self.biz_session_id, self._sample_buf)
                self._sample_buf = []
        except Exception:                                      # noqa: BLE001
            pass
        try:
            self.last_session_seconds = time.time() - self.monitor.start_time
        except Exception:                                      # noqa: BLE001
            pass
        # ---- 累计监测时长写入风险预警（每日/每周） ----
        try:
            self.exposure["daily_seconds"] += self.last_session_seconds
            self.exposure["weekly_seconds"] += self.last_session_seconds
            self._save_exposure()
        except Exception:                                      # noqa: BLE001
            pass
        self.last_summary = self.monitor.summary_lines()
        self._save_summary_file()
        self.monitor.close_log()
        print("[WristGuard] 会话结束。汇总：")
        for line in self.last_summary:
            print("    " + line)

    # ---------- 供 HTTP 接口调用的操作 ----------
    @staticmethod
    def _clamp_alert_minutes(value):
        """把任意输入规整为 1~180 分钟的整数；非法则回退默认值。"""
        try:
            n = int(float(value))
        except (TypeError, ValueError):
            return core.DEFAULT_ALERT_TIME_MIN
        return n if 1 <= n <= 180 else core.DEFAULT_ALERT_TIME_MIN

    def set_alert_minutes(self, minutes):
        """切换提醒阈值（分钟，1~180，支持自定义）。运行中即时生效并持久化。"""
        try:
            n = int(float(minutes))
        except (TypeError, ValueError):
            return False, "提醒时长需为整数分钟"
        if not (1 <= n <= 180):
            return False, "提醒时长需在 1~180 分钟之间"
        self.pending_alert_minutes = n
        self.settings["alert_minutes"] = n
        self._save_settings()
        if self.monitor is not None:
            self.monitor.set_alert_minutes(n)
            return True, "提醒阈值已改为 {} 分钟（即时生效）".format(n)
        return True, "提醒阈值已设为 {} 分钟（下次开始监测生效）".format(n)

    def set_wrist_side(self, side):
        """切换护腕佩戴手（left/right），即时生效并清空旧侧残留读数。"""
        if side not in ("Left", "Right"):
            return False, "佩戴手只能是 left / right"
        self.pending_wrist_side = side
        self.wrist_side = side
        if self.bt_source is not None:
            self.bt_source.side = side
            self.bt_latest.clear()
        self.settings["wrist_side"] = side
        self._save_settings()
        return True, "佩戴手已设为：{}".format("左" if side == "Left" else "右")

    def screenshot(self):
        """把最近一帧（含叠加信息）保存到 captures/ 目录。"""
        frame = self.last_frame
        if frame is None:
            return False, "当前没有可截图的画面"
        try:
            os.makedirs(core.CAPTURE_DIR, exist_ok=True)
            path = os.path.join(core.CAPTURE_DIR, "web_shot_{}.png".format(
                time.strftime("%Y%m%d_%H%M%S")))
            # 用核心里的中文路径安全写图（cv2.imwrite 在非 ASCII 路径下会静默失败）
            if not core.save_image(path, frame):
                return False, "截图保存失败（路径可能包含特殊字符）"
            return True, path
        except Exception as e:                                  # noqa: BLE001
            return False, "截图保存失败：{}".format(e)

    def latest(self):
        """线程安全地取 (帧版本号, JPEG 字节)。"""
        with self._lock:
            return self.frame_seq, self.jpeg

    def snapshot(self):
        """组装 /api/status 返回的实时状态。"""
        with self._lock:
            monitor = self.monitor
        running = self.running
        now = time.time()

        info = {
            "running": running,
            "starting": self.starting,
            "model_ok": os.path.exists(core.MODEL_PATH),
            "alert_minutes": (monitor.alert_minutes if monitor
                             else self.pending_alert_minutes),
            "fps": 0.0,
            "session_seconds": 0.0,
            "total_high_seconds": 0.0,
            "rest_alert_count": 0,
            "hands": {},
            "last_alert": None,
            "last_warning": None,
            "exposure_active": False,
            "exposure_settings": self.settings,
            "error": self.error,
            "summary": self.last_summary,
            "bt": self._live_bt_status(),
            "fusion": dict(self.fusion_info),
            "wrist_motion": self.wrist_motion.snapshot(now),
            "alarm_level": self.alarm_level,
            "version": "1.0",
        }
        if monitor is None:
            return info

        now = time.time()
        info["fps"] = self._fps
        info["session_seconds"] = (max(0.0, now - monitor.start_time) if running
                                   else self.last_session_seconds)
        info["rest_alert_count"] = monitor.rest_alert_count

        # 引擎线程在另一侧更新这些结构，这里做一次性快照，避免遍历时结构变化
        hands_copy = dict(monitor.hands)
        events_copy = list(monitor.events)
        info["total_high_seconds"] = sum(t.high_seconds for t in hands_copy.values())
        for side, tracker in hands_copy.items():
            info["hands"][core.SIDE_CN[side]] = {
                "angle": None if tracker.angle is None else round(tracker.angle, 1),
                "risk": tracker.risk,
                "source": getattr(tracker, "source", None),
                "camera_angle": (None if getattr(tracker, "camera_angle", None) is None
                                 else round(tracker.camera_angle, 1)),
                "hardware_angle": (None if getattr(tracker, "hardware_angle", None) is None
                                   else round(tracker.hardware_angle, 1)),
                "alpha_hw": getattr(tracker, "alpha_hw", None),
            }
        # 从后往前找最近一次休息提醒与风险预警（不能只看最后一条）
        for t, kind, text in reversed(events_copy):
            if kind == "休息提醒" and info["last_alert"] is None:
                info["last_alert"] = {"t": t, "msg": text}
            elif kind == "风险预警" and info["last_warning"] is None:
                info["last_warning"] = {"t": t, "msg": text}
            if info["last_alert"] is not None and info["last_warning"] is not None:
                break
        # 风险预警：基于累计监测时长的轻量判定（阈值唯一来源）
        if monitor is not None:
            el = max(0.0, now - monitor.start_time) if running else 0.0
            rules = self._exposure_rules(self.exposure["daily_seconds"] + el,
                                        self.exposure["weekly_seconds"] + el)
            info["exposure_active"] = any(r["triggered"] for r in rules)
        return info

    # ---------- 风险预警：累计时长阈值 + 设置持久化 ----------
    _EXP_RULES = [
        {"key": "repetitive", "label": "每日重复性腕部动作", "op": ">",  "threshold": 4 * 3600,
         "unit": "h", "scope": "day"},
        {"key": "keyboard",    "label": "每日键盘使用",       "op": ">=", "threshold": 1 * 3600,
         "unit": "h", "scope": "day"},
        {"key": "mouse",       "label": "每日鼠标使用",       "op": ">=", "threshold": 3 * 3600,
         "unit": "h", "scope": "day"},
        {"key": "computer",    "label": "每周计算机使用",     "op": ">",  "threshold": 20 * 3600,
         "unit": "h", "scope": "week"},
    ]

    def _load_settings(self):
        """读取设置（提示音/弹窗/佩戴手），缺省给合理默认值。"""
        path = os.path.join(core.LOG_DIR, "settings.json")
        default = {"sound_enabled": True, "popup_enabled": True,
                  "wrist_side": core.WRISTBAND_SIDE}
        try:
            with open(path, "r", encoding="utf-8") as fh:
                d = json.load(fh)
            for k, v in default.items():
                d.setdefault(k, v)
            return d
        except Exception:                                      # noqa: BLE001
            return dict(default)

    def _save_settings(self):
        try:
            os.makedirs(core.LOG_DIR, exist_ok=True)
            with open(os.path.join(core.LOG_DIR, "settings.json"), "w",
                      encoding="utf-8") as fh:
                json.dump(self.settings, fh, ensure_ascii=False)
        except Exception:                                      # noqa: BLE001
            pass

    def _load_exposure(self):
        """读取每日/每周累计监测时长，按日期/自然周自动重置。"""
        path = os.path.join(core.LOG_DIR, "exposure.json")
        today = time.strftime("%Y-%m-%d")
        week = time.strftime("%G-W%V")
        default = {"date": today, "week": week,
                   "daily_seconds": 0.0, "weekly_seconds": 0.0}
        try:
            with open(path, "r", encoding="utf-8") as fh:
                d = json.load(fh)
        except Exception:                                      # noqa: BLE001
            return dict(default)
        if d.get("date") != today:
            d["daily_seconds"] = 0.0
            d["date"] = today
        if d.get("week") != week:
            d["weekly_seconds"] = 0.0
            d["week"] = week
        d.setdefault("daily_seconds", 0.0)
        d.setdefault("weekly_seconds", 0.0)
        return d

    def _save_exposure(self):
        try:
            os.makedirs(core.LOG_DIR, exist_ok=True)
            with open(os.path.join(core.LOG_DIR, "exposure.json"), "w",
                      encoding="utf-8") as fh:
                json.dump(self.exposure, fh, ensure_ascii=False)
        except Exception:                                      # noqa: BLE001
            pass

    # ---------- 三档报警配置（按连续高风险时长划分，预设 / 自定义） ----------
    _ALARM_TIERS = ("L1", "L2", "L3")
    # 三档强度按「报警时间」划分，取值与既有提醒阈值一致：10 / 20 / 30 分钟
    _ALARM_PRESET = {
        "L1": {"minutes": 10, "label": "轻度·提示", "urgency": 1},
        "L2": {"minutes": 20, "label": "中度·警告", "urgency": 2},
        "L3": {"minutes": 30, "label": "重度·严重", "urgency": 3},
    }
    _ALARM_PRESET_ID = "time-v2"

    def _default_custom(self):
        return {k: {"minutes": v["minutes"]} for k, v in self._ALARM_PRESET.items()}

    def _validate_alarm_custom(self, custom):
        """校验自定义三档配置：仅按报警时长，范围 1~180 分钟，且 L1≤L2≤L3。"""
        if not isinstance(custom, dict):
            return False, "自定义配置格式错误"
        vals = {}
        for k in self._ALARM_TIERS:
            item = custom.get(k)
            if not isinstance(item, dict):
                return False, "缺少 {} 档配置".format(k)
            try:
                minutes = float(item.get("minutes"))
            except (TypeError, ValueError):
                return False, "{} 档报警时长无效".format(k)
            if not (1 <= minutes <= 180):
                return False, "{} 档报警时长需在 1~180 分钟".format(k)
            vals[k] = minutes
        if not (vals["L1"] <= vals["L2"] <= vals["L3"]):
            return False, "报警时长需满足 轻度≤中度≤重度"
        return True, ""

    def _load_alarm_config(self):
        """读取报警配置；自定义非法时自动回退预设（预设永远兜底）。"""
        path = os.path.join(core.LOG_DIR, "alarm_config.json")
        default = {"schema_version": 1, "mode": "preset",
                   "preset_id": self._ALARM_PRESET_ID,
                   "custom": self._default_custom(), "updated_at": None}
        try:
            with open(path, "r", encoding="utf-8") as fh:
                d = json.load(fh)
        except Exception:                                      # noqa: BLE001
            return default
        if not isinstance(d, dict):
            return default
        d.setdefault("schema_version", 1)
        d.setdefault("preset_id", self._ALARM_PRESET_ID)
        if d.get("mode") not in ("preset", "custom"):
            d["mode"] = "preset"
        if d.get("mode") == "custom":
            ok, _msg = self._validate_alarm_custom(d.get("custom"))
            if not ok:
                d["mode"] = "preset"
                d["fallback_reason"] = _msg
        d.setdefault("custom", self._default_custom())
        return d

    def _save_alarm_config(self):
        try:
            os.makedirs(core.LOG_DIR, exist_ok=True)
            path = os.path.join(core.LOG_DIR, "alarm_config.json")
            tmp = path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump(self.alarm_config, fh, ensure_ascii=False, indent=2)
            os.replace(tmp, path)          # 原子替换，避免半截文件
        except Exception:                                      # noqa: BLE001
            pass

    def _effective_alarm(self):
        """返回 (生效三档配置, 来源模式)。自定义合法则优先，否则用预设。"""
        cfg = self.alarm_config or {}
        base = self._default_custom()
        if cfg.get("mode") == "custom":
            ok, _msg = self._validate_alarm_custom(cfg.get("custom"))
            if ok:
                base = {k: {"minutes": float(cfg["custom"][k]["minutes"])}
                        for k in self._ALARM_TIERS}
        eff = {}
        for k in self._ALARM_TIERS:
            preset = self._ALARM_PRESET[k]
            eff[k] = {"minutes": float(base[k]["minutes"]),
                      "label": preset["label"], "urgency": preset["urgency"]}
        return eff, ("custom" if cfg.get("mode") == "custom" else "preset")

    def _exposure_rules(self, daily_s, weekly_s):
        """按当前累计时长评估四条高危工作区间阈值。"""
        out = []
        for r in self._EXP_RULES:
            cur = daily_s if r["scope"] == "day" else weekly_s
            if r["op"] == ">":
                triggered = cur > r["threshold"]
            else:
                triggered = cur >= r["threshold"]
            out.append({
                "key": r["key"], "label": r["label"], "op": r["op"],
                "threshold": r["threshold"], "threshold_h": r["threshold"] / 3600.0,
                "current": cur, "current_h": cur / 3600.0,
                "scope": r["scope"], "triggered": triggered,
            })
        return out

    def _pick_tier(self, T, eff):
        """按连续高风险时长（秒）划分：就高不就低，T 达到哪档就报哪档。"""
        if T >= eff["L3"]["minutes"] * 60:
            return 3
        if T >= eff["L2"]["minutes"] * 60:
            return 2
        if T >= eff["L1"]["minutes"] * 60:
            return 1
        return 0

    def _evaluate_alarm(self, now):
        """逐帧三档报警评估：按连续高风险时长分档，就高不就低，同档每周期只报一次。"""
        if not self.running or self.monitor is None:
            return
        with self._lock:
            monitor = self.monitor
        if monitor is None:
            return
        T = self._cont_high
        eff, _mode = self._effective_alarm()
        level = self._pick_tier(T, eff)
        for idx, key in enumerate(self._ALARM_TIERS, 1):
            if level < idx:
                self.alarm_fired[key] = False      # 回落重置，允许再次触发
        self.alarm_level = level
        if level == 0:
            return
        key = self._ALARM_TIERS[level - 1]
        if self.alarm_fired.get(key):
            return
        self.alarm_fired[key] = True
        tier = eff[key]
        msg = ("风险预警[{}]：连续高风险已达 {:.0f} 分钟（阈值 {:.0f} 分钟），"
               "请注意休息、放松手腕。").format(
            tier["label"], T / 60.0, tier["minutes"])
        monitor.events.append((now, "风险预警", msg))
        self._on_alert(msg)
        # 写入业务库（供医生端 / 管理端查看）
        if self.biz_patient_id:
            try:
                data_db.add_alert(self.biz_patient_id, tier["label"], msg, now)
            except Exception:                              # noqa: BLE001
                pass

    def get_alarm_config(self):
        """返回报警配置全貌：模式、预设、自定义、生效值、当前档位。"""
        eff, mode = self._effective_alarm()
        return {
            "mode": mode,
            "preset_id": self._ALARM_PRESET_ID,
            "preset": {k: {"minutes": self._ALARM_PRESET[k]["minutes"]}
                       for k in self._ALARM_TIERS},
            "custom": (self.alarm_config or {}).get("custom") or self._default_custom(),
            "effective": eff,
            "level": self.alarm_level,
            "fired": dict(self.alarm_fired),
        }

    def set_alarm_config(self, mode=None, custom=None):
        """更新报警配置：mode=preset/custom；custom 需通过校验后才保存。"""
        cfg = dict(self.alarm_config or {})
        if mode not in ("preset", "custom"):
            return False, "模式只能是 preset 或 custom"
        if mode == "custom":
            ok, msg = self._validate_alarm_custom(custom)
            if not ok:
                return False, msg
            cfg["custom"] = {k: {"minutes": float(custom[k]["minutes"])}
                             for k in self._ALARM_TIERS}
        cfg["mode"] = mode
        cfg["schema_version"] = 1
        cfg["preset_id"] = self._ALARM_PRESET_ID
        cfg["updated_at"] = time.strftime("%Y-%m-%dT%H:%M:%S")
        self.alarm_config = cfg
        self._save_alarm_config()
        self.alarm_fired = {"L1": False, "L2": False, "L3": False}
        self.alarm_level = 0
        return True, "报警配置已保存（{}）".format("自定义" if mode == "custom" else "预设")

    def get_exposure(self):
        """组装 /api/exposure：当前累计时长、各规则触发状态、设置、最近预警。"""
        with self._lock:
            monitor = self.monitor
        now = time.time()
        elapsed = 0.0
        if self.running and monitor is not None:
            elapsed = max(0.0, now - monitor.start_time)
        daily_s = self.exposure["daily_seconds"] + elapsed
        weekly_s = self.exposure["weekly_seconds"] + elapsed
        rules = self._exposure_rules(daily_s, weekly_s)
        last_warning = None
        if monitor is not None:
            for t, kind, text in reversed(list(monitor.events)):
                if kind == "风险预警":
                    last_warning = {"t": t, "msg": text}
                    break
        eff, mode = self._effective_alarm()
        ratios = [r["current"] / (r["threshold"] or 1) for r in rules]
        R_max = max(ratios) if ratios else 0.0
        hits = sum(1 for x in ratios if x >= 1.0)
        T = float(self._cont_high)
        return {
            "date": self.exposure["date"], "week": self.exposure["week"],
            "daily_seconds": round(daily_s, 1),
            "weekly_seconds": round(weekly_s, 1),
            "rules": rules,
            "any_triggered": any(r["triggered"] for r in rules),
            "settings": self.settings,
            "last_warning": last_warning,
            "alarm": {
                "level": self.alarm_level,
                "mode": mode,
                "R_max": round(R_max, 3),
                "hits": hits,
                "T_high": round(T, 1),
                "effective": eff,
            },
        }

    def set_settings(self, sound_enabled=None, popup_enabled=None, wrist_side=None):
        """更新并持久化设置（提示音/弹窗/佩戴手）。"""
        if sound_enabled is not None:
            self.settings["sound_enabled"] = bool(sound_enabled)
        if popup_enabled is not None:
            self.settings["popup_enabled"] = bool(popup_enabled)
        if wrist_side in ("Left", "Right"):
            self.settings["wrist_side"] = wrist_side
            self.set_wrist_side(wrist_side)
        self._save_settings()
        return True, "设置已保存"

    # ---------- 腕关节运动学（双 MPU6050 算法包） ----------
    def _wrist_calib_path(self):
        return os.path.join(core.LOG_DIR, "wrist_motion_calib.json")

    def _load_wrist_calibration(self):
        try:
            with open(self._wrist_calib_path(), "r", encoding="utf-8") as fh:
                self.wrist_motion.import_calibration(json.load(fh))
        except Exception:                                      # noqa: BLE001
            pass

    def _save_wrist_calibration(self):
        try:
            d = self.wrist_motion.export_calibration()
            path = self._wrist_calib_path()
            if d:
                os.makedirs(core.LOG_DIR, exist_ok=True)
                with open(path, "w", encoding="utf-8") as fh:
                    json.dump(d, fh, ensure_ascii=False, indent=2)
            elif os.path.exists(path):
                try:
                    os.remove(path)
                except OSError:
                    pass
        except Exception:                                      # noqa: BLE001
            pass

    def _on_imu_frame(self, frame):
        """BLE 完整帧回调（在 BLE 线程执行）：q1=手背(远端)、q0=前臂(近端)。"""
        try:
            q0 = frame.get("q0") or (0.0, 0.0, 0.0, 0.0)
            q1 = frame.get("q1") or (0.0, 0.0, 0.0, 0.0)
            q_hand = wrist_motion.Quaternion(float(q1[3]), float(q1[0]),
                                             float(q1[1]), float(q1[2]))
            q_forearm = wrist_motion.Quaternion(float(q0[3]), float(q0[0]),
                                                float(q0[1]), float(q0[2]))
            self.wrist_motion.add_quaternion_frame(
                float(frame.get("timestamp", time.time())),
                q_hand, q_forearm, frame.get("counter"))
        except Exception as exc:                               # noqa: BLE001
            self.wrist_motion.record_error(exc)

    def wrist_calibrate(self, action):
        """功能校准动作：neutral / flex / radial / clear。"""
        try:
            if action == "neutral":
                self.wrist_motion.set_neutral()
                self._save_wrist_calibration()
                return True, "已记录中立位；请保持掌屈姿势点击「采集掌屈轴」"
            if action == "flex":
                ready = self.wrist_motion.capture_flex_axis()
                self._save_wrist_calibration()
                if ready:
                    return True, "已完成轴向标定，可输出掌屈/背伸/桡偏/尺偏角度"
                return True, "已采集掌屈轴；请保持桡偏姿势点击「采集桡偏轴」"
            if action == "radial":
                ready = self.wrist_motion.capture_radial_axis()
                self._save_wrist_calibration()
                if ready:
                    return True, "已完成轴向标定，可输出掌屈/背伸/桡偏/尺偏角度"
                return True, "已采集桡偏轴；请保持掌屈姿势点击「采集掌屈轴」"
            if action == "clear":
                self.wrist_motion.clear_calibration()
                self._save_wrist_calibration()
                return True, "已清除腕关节标定"
            return False, "未知操作：{}".format(action)
        except Exception as exc:                               # noqa: BLE001
            return False, str(exc)

    def wrist_bias(self, action):
        """零偏校准（仅原始双 IMU 数据模式有效；固件四元数帧由固件完成零偏）。"""
        try:
            if action == "start":
                self.wrist_motion.start_bias_calibration()
                return True, "开始零偏校准：请保持静止约 2~5 秒后点击完成"
            if action == "finish":
                bh, bf = self.wrist_motion.finish_bias_calibration()
                return True, ("零偏校准完成（手 %.2f/%.2f/%.2f dps，前臂 %.2f/%.2f/%.2f dps）"
                              % (bh.x, bh.y, bh.z, bf.x, bf.y, bf.z))
            return False, "未知操作：{}".format(action)
        except Exception as exc:                               # noqa: BLE001
            return False, str(exc)

    def wrist_add_raw(self, body):
        """原始双 IMU 样本输入（DATA_PROTOCOL.md JSON 格式）。"""
        try:
            def vec(d):
                if isinstance(d, dict):
                    return wrist_motion.Vec3(float(d["x"]), float(d["y"]), float(d["z"]))
                return wrist_motion.Vec3(float(d[0]), float(d[1]), float(d[2]))
            t = float(body.get("timestamp_s"))
            hand = body["hand"]
            forearm = body["forearm"]
            self.wrist_motion.add_raw_sample(
                t,
                vec(hand["accel_mps2"]), vec(hand["gyro_dps"]),
                vec(forearm["accel_mps2"]), vec(forearm["gyro_dps"]))
            return True, "ok"
        except Exception as exc:                               # noqa: BLE001
            return False, str(exc)

    # ---------- 蓝牙连接（手动发起 / 状态推导） ----------
    def _live_bt_status(self):
        """按蓝牙源实时状态推导界面展示信息（不依赖监测循环是否在运行）。"""
        avail = core.BLE_AVAILABLE
        src = self.bt_source
        state = getattr(src, "state", "idle") if src is not None else "idle"
        connected = bool(getattr(src, "connected", False)) if src is not None else False
        device = getattr(src, "device_name", None) if src is not None else None
        now = time.time()
        fresh = bool(connected and self.wrist_side in self.bt_latest
                     and now - self.bt_latest[self.wrist_side][1] <= core.BT_FRESH_TTL)
        hint = ""
        if not avail:
            state = "no_ble"
            text = "本机无蓝牙支持"
            hint = "当前环境未安装蓝牙库（bleak），系统将仅使用摄像头。"
        elif connected:
            text = ("已连接·{}手·融合中".format("右" if self.wrist_side == "Right" else "左")
                    if fresh else "已连接·暂无数据")
        elif state == "scanning":
            text = "正在搜索护腕…"
        elif state == "not_found":
            text = "未找到设备"
            hint = "请确认护腕已开机并处于广播状态，然后点击“重新搜索”。"
        elif state == "bt_off":
            text = "蓝牙未开启"
            hint = "检测到系统蓝牙未开启，请打开蓝牙后重试。"
        elif state == "no_ble":
            text = "本机无蓝牙支持"
        else:
            text = "未连接"
        return {"available": avail, "connected": connected, "side": self.wrist_side,
                "fresh": fresh, "text": text, "state": state, "hint": hint,
                "scanning": (state == "scanning"), "device": device,
                "fusion_active": bool(connected and fresh)}

    # ---------- 融合状态 ----------
    def _reset_fusion_info(self):
        self.fusion_info = {
            "enabled": False, "mode": "camera", "alpha_hw": 0.0,
            "label": "仅摄像头（硬件未连接/无有效帧）", "sides": {},
        }

    def _update_fusion_info(self, fusion_meta):
        """根据本帧 fuse_detections() 的 meta 刷新融合状态（供状态接口/叠加层/前端）。"""
        sides = {}
        for side, m in (fusion_meta or {}).items():
            cam = m.get("camera_angle")
            hw = m.get("hardware_angle")
            sides[side] = {
                "source": m.get("source"),
                "camera_angle": None if cam is None else round(cam, 1),
                "hardware_angle": None if hw is None else round(hw, 1),
                "alpha_hw": round(float(m.get("alpha_hw") or 0.0), 2),
            }
        has_fusion = any(v["source"] == "fusion" for v in sides.values())
        has_hw_only = any(v["source"] == "hardware" for v in sides.values())
        alpha = core.FUSION_ALPHA_HW
        if has_fusion:
            mode = "fusion"
            label = "融合中（硬件 {}% + 摄像头 {}%）".format(
                int(round(alpha * 100)), int(round((1.0 - alpha) * 100)))
            enabled = True
            alpha_hw = alpha
        elif has_hw_only:
            mode = "hardware"
            label = "硬件在线（摄像头未见佩戴手，采用硬件角度）"
            enabled = True
            alpha_hw = 1.0
        else:
            mode = "camera"
            label = "仅摄像头（硬件未连接/无有效帧，已回退）"
            enabled = False
            alpha_hw = 0.0
        self.fusion_info = {
            "enabled": enabled, "mode": mode,
            "alpha_hw": round(float(alpha_hw), 2),
            "label": label, "sides": sides,
        }

    def bt_connect(self):
        """手动发起蓝牙连接 / 重新搜索（界面按钮触发）。"""
        if not core.BLE_AVAILABLE:
            return False, "本机无蓝牙支持（未安装 bleak），仅可使用摄像头。"
        try:
            if self.bt_source is not None:
                self.bt_source.stop()
        except Exception:                                      # noqa: BLE001
            pass
        self.bt_latest = {}
        try:
            self._bt_queue = queue.Queue()
            self.bt_source = core.BleakWristband(self._bt_queue, side=self.wrist_side)
            self.bt_source.on_imu_frame = self._on_imu_frame
            self.bt_source.start()
            self._bt_scan_ts = time.time()
            self.bt_status = self._live_bt_status()
            return True, "正在搜索护腕…"
        except Exception as exc:                               # noqa: BLE001
            return False, "发起蓝牙连接失败：{}".format(exc)

    # ---------- 多源统计报告（摄像头 / 硬件 / 融合） ----------
    @staticmethod
    def _blank_hand_report():
        """一份空的手部统计结构：camera(纯摄像头) / ble(纯硬件) / fusion(融合)。"""
        return {
            "seconds": 0.0,
            "camera_seconds": 0.0, "ble_seconds": 0.0, "fusion_seconds": 0.0,
            "camera_samples": 0, "ble_samples": 0, "fusion_samples": 0,
            "camera_high_seconds": 0.0, "ble_high_seconds": 0.0,
            "fusion_high_seconds": 0.0,
            "angle_sum": 0.0, "angle_n": 0, "angle_max": 0.0,
            "low_seconds": 0.0, "med_seconds": 0.0, "high_seconds": 0.0,
        }

    def _new_report(self):
        return {"overall": self._blank_hand_report(), "hands": {}}

    def _accumulate_report(self, detections, now, dt, fusion_meta=None):
        """逐帧按数据来源累计：camera 纯摄像头 / ble 纯硬件 / fusion 硬件+摄像头加权融合。"""
        monitor = self.monitor
        if monitor is None:
            return
        src_key = {"camera": "camera", "hardware": "ble", "fusion": "fusion"}
        ov = self._report["overall"]
        for side, angle in detections:
            meta = (fusion_meta or {}).get(side) or {}
            src = src_key.get(meta.get("source"), "camera")
            rec = self._report["hands"].get(side)
            if rec is None:
                rec = self._blank_hand_report()
                self._report["hands"][side] = rec
            tracker = monitor.hands.get(side)
            risk = tracker.risk if tracker is not None else None

            rec["seconds"] += dt
            rec[src + "_seconds"] += dt
            rec[src + "_samples"] += 1
            rec["angle_sum"] += angle
            rec["angle_n"] += 1
            if angle > rec["angle_max"]:
                rec["angle_max"] = angle
            if risk == "HIGH":
                rec["high_seconds"] += dt
                rec[src + "_high_seconds"] += dt
            elif risk == "MEDIUM":
                rec["med_seconds"] += dt
            else:
                rec["low_seconds"] += dt

            ov["seconds"] += dt
            ov[src + "_seconds"] += dt
            ov[src + "_samples"] += 1
            ov["angle_sum"] += angle
            ov["angle_n"] += 1
            if angle > ov["angle_max"]:
                ov["angle_max"] = angle
            if risk == "HIGH":
                ov[src + "_high_seconds"] += dt

    def get_report(self):
        """组装 /api/report：整合摄像头 / 纯硬件 / 融合三类来源的统计与报表。"""
        with self._lock:
            monitor = self.monitor
        running = self.running
        rep = self._report
        ov = rep["overall"]
        tot = ov["seconds"] or 0.0
        camera_pct = (ov["camera_seconds"] / tot * 100.0) if tot else 0.0
        ble_pct = (ov["ble_seconds"] / tot * 100.0) if tot else 0.0
        fusion_pct = (ov["fusion_seconds"] / tot * 100.0) if tot else 0.0
        avg_all = (ov["angle_sum"] / ov["angle_n"]) if ov["angle_n"] else None
        hands_out = {}
        total_high = 0.0
        for side, rec in rep["hands"].items():
            avg = (rec["angle_sum"] / rec["angle_n"]) if rec["angle_n"] else None
            tracker = monitor.hands.get(side) if monitor else None
            total_high += rec["high_seconds"]
            hands_out[{"Left": "左手", "Right": "右手"}[side]] = {
                "avg_angle": round(avg, 1) if avg is not None else None,
                "max_angle": round(rec["angle_max"], 1) if rec["angle_n"] else None,
                "camera_seconds": round(rec["camera_seconds"], 1),
                "ble_seconds": round(rec["ble_seconds"], 1),
                "fusion_seconds": round(rec["fusion_seconds"], 1),
                "camera_high_seconds": round(rec["camera_high_seconds"], 1),
                "ble_high_seconds": round(rec["ble_high_seconds"], 1),
                "fusion_high_seconds": round(rec["fusion_high_seconds"], 1),
                "low_seconds": round(rec["low_seconds"], 1),
                "med_seconds": round(rec["med_seconds"], 1),
                "high_seconds": round(rec["high_seconds"], 1),
                "samples": (rec["camera_samples"] + rec["ble_samples"]
                            + rec["fusion_samples"]),
                "fusion_samples": rec["fusion_samples"],
                "current_angle": (round(tracker.angle, 1)
                                  if tracker and tracker.angle is not None else None),
                "current_risk": (tracker.risk if tracker else None),
                "current_source": (getattr(tracker, "source", None) if tracker else None),
            }
        return {
            "running": running,
            "session_seconds": round(rep["overall"]["seconds"], 1),
            "total_high_seconds": round(total_high, 1),
            "rest_alert_count": monitor.rest_alert_count if monitor else 0,
            "sources": {
                "camera_seconds": round(ov["camera_seconds"], 1),
                "ble_seconds": round(ov["ble_seconds"], 1),
                "fusion_seconds": round(ov["fusion_seconds"], 1),
                "total_seconds": round(ov["seconds"], 1),
                "camera_samples": ov["camera_samples"],
                "ble_samples": ov["ble_samples"],
                "fusion_samples": ov["fusion_samples"],
                "camera_high_seconds": round(ov["camera_high_seconds"], 1),
                "ble_high_seconds": round(ov["ble_high_seconds"], 1),
                "fusion_high_seconds": round(ov["fusion_high_seconds"], 1),
                "camera_pct": round(camera_pct, 1),
                "ble_pct": round(ble_pct, 1),
                "fusion_pct": round(fusion_pct, 1),
                "avg_angle": round(avg_all, 1) if avg_all is not None else None,
            },
            "hands": hands_out,
            "bt": self.bt_status,
            "fusion": dict(self.fusion_info),
            "integration_note": (
                "本报告整合三类来源：① 桌面摄像头（MediaPipe 手部 21 关键点推算腕部角度，"
                "始终作为基础与回退源）；② 蓝牙护腕（ESP32-C3 双 MPU6050 硬件姿态，独立使用）；"
                "③ 硬件+摄像头融合（硬件在线时 fused = α·硬件 + (1-α)·摄像头，α=0.8；"
                "硬件断开或超过 2 秒无有效帧时自动回退为纯摄像头）。三者统一汇总、统一风险分级。"
            ),
            "text_summary": self.last_summary if not running else [],
            "last_session_seconds": round(self.last_session_seconds, 1),
        }

    # ---------- 内部实现 ----------
    def _save_summary_file(self):
        """把会话汇总写入 logs/summary_*.txt（沿用核心程序的格式）。"""
        try:
            os.makedirs(core.LOG_DIR, exist_ok=True)
            path = os.path.join(core.LOG_DIR, "summary_{}.txt".format(
                time.strftime("%Y%m%d_%H%M%S")))
            with open(path, "w", encoding="utf-8") as fh:
                fh.write("智能护腕 · 桌面端监测统计汇总\n")
                fh.write("生成时间: {}\n".format(time.strftime("%Y-%m-%d %H:%M:%S")))
                fh.write("\n".join(self.last_summary) + "\n")
        except Exception as e:                                  # noqa: BLE001
            print("[WristGuard] 汇总保存失败:", e)

    def _startup_and_loop(self):
        """
        监测线程的完整生命周期：初始化资源 -> 逐帧处理 -> finally 清理。

        清理只在本线程内做（摄像头 release / 模型 close / 会话汇总），
        绝不从其它线程并发释放，避免 OpenCV 原生层死锁。
        """
        created_camera = self.camera is None
        created_landmarker = self.landmarker is None
        camera = self.camera
        landmarker = self.landmarker
        monitor = None

        try:
            # ---- 初始化：摄像头（注入的假设备直接使用） ----
            if camera is None:
                try:
                    camera = open_camera_fast()
                except Exception as exc:                       # noqa: BLE001
                    self.error = "打开摄像头时出错：{}".format(exc)
                    return
                if camera is None:
                    self.error = ("无法打开摄像头（编号 {}）。"
                                  "请检查是否被其他程序占用。").format(core.CAMERA_INDEX)
                    return
                self.camera = camera
            if self._abort:
                return

            # ---- 初始化：手部检测模型 ----
            if landmarker is None:
                if not os.path.exists(core.MODEL_PATH):
                    self.error = "未找到模型文件 hand_landmarker.task，请放回程序目录。"
                    return
                print("[WristGuard] 正在加载手部检测模型…")
                try:
                    landmarker = core.create_landmarker()
                except Exception as exc:                       # noqa: BLE001
                    traceback.print_exc()
                    self.error = "手部检测模型加载失败：{}".format(exc)
                    return
                if landmarker is None:
                    self.error = "手部检测模型加载失败，请查看控制台日志。"
                    return
                self.landmarker = landmarker
            if self._abort:
                return

            # ---- 初始化：会话状态 ----
            monitor = core.SessionMonitor(self.pending_alert_minutes)
            monitor.open_log()
            self.monitor = monitor
            self._report = self._new_report()
            self._reset_fusion_info()
            self._cont_high = 0.0
            self._last_high_ts = 0.0
            self._sample_buf = []
            self._last_sample = 0.0
            self.alarm_level = 0
            self.alarm_fired = {"L1": False, "L2": False, "L3": False}
            self._fps = 0.0
            self._last_frame_time = time.time()
            self.starting = False
            self.running = True
            print("[WristGuard] 监测已开始，提醒阈值 {} 分钟".format(
                monitor.alert_minutes))

            # ---- 初始化：蓝牙护腕数据源（与摄像头并行） ----
            self.wrist_side = self.pending_wrist_side
            if core.BleakWristband is not None:
                try:
                    self._bt_queue = queue.Queue()
                    self.bt_source = core.BleakWristband(
                        self._bt_queue, side=self.wrist_side)
                    self.bt_source.on_imu_frame = self._on_imu_frame
                    self.bt_source.start()
                    print("[WristGuard] 蓝牙护腕数据源已启动（佩戴手：{}，后台连接中，"
                          "失败则仅用摄像头）".format(
                              "左" if self.wrist_side == "Left" else "右"))
                except Exception as exc:                 # noqa: BLE001
                    self.bt_source = None
                    print("[WristGuard] 蓝牙未启用（仅摄像头）：", exc)
            if self._abort:
                return

            # ---- 逐帧处理：采集 -> 检测 -> 状态更新 -> 绘制 -> 编码 ----
            failures = 0
            while self.running:
                try:
                    ok, frame = camera.read()
                except Exception as e:                          # noqa: BLE001
                    self.error = "摄像头读取异常：{}".format(e)
                    break

                if not ok:
                    failures += 1
                    if failures > 30:
                        self.error = "摄像头连续读帧失败，监测已自动停止"
                        break
                    time.sleep(0.05)
                    continue
                failures = 0

                now = time.time()
                dt = now - self._last_frame_time
                self._last_frame_time = now
                if dt > 0:
                    instant = 1.0 / dt
                    self._fps = instant if self._fps == 0 else \
                        0.9 * self._fps + 0.1 * instant

                # 镜像 + 降采样送检（与核心程序保持一致）
                frame = cv2.flip(frame, 1)
                h, w = frame.shape[:2]
                if core.PROCESS_WIDTH and w > core.PROCESS_WIDTH:
                    scale = core.PROCESS_WIDTH / float(w)
                    detect_frame = cv2.resize(
                        frame, (core.PROCESS_WIDTH, int(h * scale)),
                        interpolation=cv2.INTER_AREA)
                else:
                    detect_frame = frame
                rgb_frame = cv2.cvtColor(detect_frame, cv2.COLOR_BGR2RGB)

                result = landmarker.detect_for_video(
                    mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb_frame),
                    int(now * 1000))

                camera_dets = [(core.side_of(lm), core.calculate_wrist_angle(lm))
                               for lm in result.hand_landmarks]

                # ---- 读取硬件（蓝牙护腕）帧：只保留 TTL 内的新鲜读数 ----
                if self.bt_source is not None and self._bt_queue is not None:
                    while not self._bt_queue.empty():
                        b_side, b_angle, b_ts = self._bt_queue.get_nowait()
                        self.bt_latest[b_side] = (b_angle, b_ts)
                    self.bt_latest = {s: v for s, v in self.bt_latest.items()
                                      if now - v[1] <= core.BT_FRESH_TTL}
                else:
                    self.bt_latest = {}

                # ---- 硬件连接状态判定（融合之前刷新）：GATT 已连接且 2 秒内有新帧 -> 硬件在线 ----
                self.bt_status = self._live_bt_status()
                if self.bt_source is None or not self.bt_status.get("connected"):
                    self.wrist_motion.mark_disconnected()
                hw_online = bool(self.bt_source is not None
                                 and self.bt_status.get("connected"))
                hw_latest = self.bt_latest if hw_online else {}

                # ---- 数据融合：在线 -> 加权融合(0.8/0.2) 或纯硬件；未连接 -> 回退纯摄像头 ----
                if core.fuse_detections is not None:
                    detections, fusion_meta = core.fuse_detections(
                        camera_dets, hw_latest, now,
                        core.BT_FRESH_TTL, core.FUSION_ALPHA_HW)
                else:
                    detections = camera_dets
                    fusion_meta = {
                        s: {"source": "camera", "camera_angle": a,
                            "hardware_angle": None, "alpha_hw": 0.0}
                        for s, a in camera_dets
                    }
                self._update_fusion_info(fusion_meta)

                for _title, message in monitor.update(detections, now, fusion_meta):
                    self._on_alert(message)
                    print("[WristGuard] 提醒：{}".format(message))

                # ---- 连续高风险时长累计（独立于休息提醒的重置；用于三档报警） ----
                any_high = any(getattr(t, "risk", None) == "HIGH"
                               for t in monitor.hands.values())
                if any_high:
                    self._cont_high += max(0.0, dt)
                    self._last_high_ts = now
                elif now - self._last_high_ts > 60.0:
                    self._cont_high = 0.0      # 连续 60 秒无高风险则视为中断

                # ---- 姿态样本入库（1Hz 抽样，满 100 条批量写业务库） ----
                if self.biz_session_id and self.biz_patient_id and monitor.hands \
                        and (now - self._last_sample) >= 1.0:
                    self._last_sample = now
                    for side, tr in monitor.hands.items():
                        if getattr(tr, "angle", None) is None:
                            continue
                        meta = (fusion_meta or {}).get(side) or {}
                        src = {"camera": "camera", "hardware": "ble",
                               "fusion": "fusion"}.get(meta.get("source"), "camera")
                        self._sample_buf.append({
                            "id": uuid.uuid4().hex, "ts": now, "hand": side,
                            "angle": round(float(tr.angle), 1),
                            "risk": getattr(tr, "risk", None), "source": src})
                    if len(self._sample_buf) >= 100:
                        try:
                            data_db.add_records(self.biz_patient_id, self.biz_session_id,
                                                self._sample_buf)
                            self._sample_buf = []
                        except Exception:                  # noqa: BLE001
                            pass

                # ---- 多源统计累计（纯摄像头 / 纯硬件 / 融合） ----
                self._accumulate_report(detections, now, dt, fusion_meta)

                # ---- 三档报警：按连续高风险时长分档 ----
                self._evaluate_alarm(now)

                self._draw_web_overlay(frame, result, now)
                ok2, buf = cv2.imencode(".jpg", frame,
                                        [cv2.IMWRITE_JPEG_QUALITY, 82])
                if ok2:
                    with self._lock:
                        self.jpeg = buf.tobytes()
                        self.frame_seq += 1
                    self.last_frame = frame

                time.sleep(0.002)      # 防止摄像头瞬时返回时 CPU 空转

        except Exception as exc:                               # noqa: BLE001
            # 兜底：任何未预料的异常都要写进 error，让界面能看到原因，
            # 决不能让监测线程悄无声息地死掉（否则界面只会一直显示"未运行"）。
            traceback.print_exc()
            self.error = "监测异常终止：{}: {}".format(type(exc).__name__, exc)

        finally:
            # ---- 清理：只由本线程执行 ----
            # 每一步都打印，便于定位真机上某一步卡住时的问题
            self.running = False
            self.starting = False
            if self.bt_source is not None:
                try:
                    self.bt_source.stop()
                except Exception:                              # noqa: BLE001
                    pass
                self.bt_source = None
            try:
                self.wrist_motion.mark_disconnected()
            except Exception:                                  # noqa: BLE001
                pass
            if camera is not None:
                try:
                    camera.release()
                except Exception:                              # noqa: BLE001
                    pass
                if created_camera:
                    self.camera = None
            if landmarker is not None and created_landmarker:
                self.landmarker = None

            # 会话汇总优先产出（这一步必须及时，否则用户看不到本次统计）
            if monitor is not None:
                self._finalize_session()
            with self._lock:
                self.jpeg = PLACEHOLDER_JPEG
                self.frame_seq += 1
            self.last_frame = None

            # 模型卸载可能很慢（真机实测 >12s），丢给守护线程，不阻塞收尾
            if landmarker is not None:
                threading.Thread(target=_close_landmarker, args=(landmarker,),
                                 daemon=True, name="mp-close").start()
            if self.error:
                print("[WristGuard] 异常终止：{}".format(self.error))

    def _on_alert(self, message):
        """休息提醒 / 风险预警触发：按设置决定是否蜂鸣（界面横幅由前端控制）。"""
        if not self.settings.get("sound_enabled", True):
            return
        try:
            import winsound
            winsound.Beep(1000, 300)
        except Exception:                                      # noqa: BLE001
            pass

    def _draw_web_overlay(self, frame, result, now):
        """
        在帧上叠加信息（复用核心程序的绘制工具）：
          骨架 + 角度测量线 + 每手角度标签 + 左上 HUD + 底部状态栏。
        与核心版差异：不画按键提示、不画英文横幅（前端用中文横幅展示，观感更好）。
        """
        hand_count = len(result.hand_landmarks)

        for landmarks in result.hand_landmarks:
            core.draw_hand_skeleton(frame, landmarks)
            core.draw_angle_geometry(frame, landmarks,
                                     show_point_labels=(hand_count == 1))
            side = core.side_of(landmarks)
            tracker = self.monitor.hands.get(side)
            h, w = frame.shape[:2]
            x = int(landmarks[core.WRIST].x * w)
            y = int(landmarks[core.WRIST].y * h)
            if tracker is not None and tracker.angle is not None:
                src_tag = {"fusion": " [FUS]", "hardware": " [HW]",
                           "camera": " [CAM]"}.get(getattr(tracker, "source", None), "")
                label = "{} {:.1f} {}{}".format(core.SIDE_SHORT[side], tracker.angle,
                                                tracker.risk or "", src_tag)
                core.put_text(frame, label, (x - 40, y + 30),
                              core.RISK_COLORS.get(tracker.risk, (200, 200, 200)),
                              scale=0.6, thickness=2)

        # 左上 HUD（顶部预留 40px，前端横幅覆盖区）
        hud_lines = []
        for side in sorted(self.monitor.hands):
            tracker = self.monitor.hands[side]
            name = "{} hand".format(core.SIDE_SHORT[side])
            if tracker.angle is None:
                hud_lines.append(("{}   --         no hand".format(name),
                                  (150, 150, 150)))
            else:
                risk = tracker.risk or "--"
                tag = {"fusion": " [FUS]", "hardware": " [HW]",
                       "camera": " [CAM]"}.get(getattr(tracker, "source", None), "")
                hud_lines.append(("{}   {:5.1f} deg   {}{}".format(
                    name, tracker.angle, risk, tag),
                    core.RISK_COLORS.get(risk, (200, 200, 200))))
        hud_lines.append(("Cumulative high-risk: {} / {:02.0f}:00 min".format(
            core.format_seconds(self.monitor.total_high_seconds()),
            self.monitor.alert_minutes), (255, 255, 255)))

        panel_w = 0
        for text, _ in hud_lines:
            (tw, _th), _ = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, 0.62, 2)
            panel_w = max(panel_w, tw)
        core.draw_panel(frame, 0, 40, panel_w + 30, 40 + 30 * len(hud_lines) + 18,
                        alpha=0.5)
        y = 68
        for text, color in hud_lines:
            core.put_text(frame, text, (12, y), color, scale=0.62, thickness=2)
            y += 30

        # 底部状态栏（含蓝牙连接状态）
        h = frame.shape[0]
        core.draw_panel(frame, 0, h - 34, frame.shape[1], h, alpha=0.5)
        bt_txt = self.bt_status.get("text", "")
        fus_txt = {"fusion": "FUSION", "hardware": "HW-ONLY",
                   "camera": "CAMERA"}.get(self.fusion_info.get("mode"), "CAMERA")
        core.put_text(
            frame,
            "WristGuard  |  FPS {:>4.1f}  |  session {}  |  SRC: {}  |  BT: {}  |  rest alert at {} min".format(
                self._fps,
                core.format_seconds(now - self.monitor.start_time),
                fus_txt,
                bt_txt,
                int(self.monitor.alert_minutes)),
            (10, h - 12), (235, 235, 235), scale=0.5, thickness=1)


# ==================== 客户端界面（HTML） ====================
PAGE = r"""
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<title>腱鞘炎预防与治疗系统 · 桌面客户端</title>
<style>
  :root{
    --bg:#f4f6f9; --card:#ffffff; --line:#e3e7ee;
    --tx:#22262e; --tx2:#6b7280; --tx3:#9aa3b2;
    --blue:#185fa5; --blue-soft:#e6f1fb;
    --teal:#0f9d8a;
    --low:#0f6e56; --med:#8a5a00; --high:#a32d2d;
    --low-bg:#e1f5ee; --med-bg:#faeeda; --high-bg:#fcebeb;
  }
  *{box-sizing:border-box; margin:0; padding:0}
  body{
    font-family:"Microsoft YaHei UI","Microsoft YaHei",system-ui,sans-serif;
    background:var(--bg); color:var(--tx); font-size:14px; line-height:1.6;
  }
  header{
    display:flex; align-items:center; justify-content:space-between;
    padding:14px 28px; background:var(--card); border-bottom:1px solid var(--line);
    position:sticky; top:0; z-index:20;
  }
  .brand{display:flex; align-items:center; gap:14px}
  .logo{
    width:38px; height:38px; border-radius:10px; background:var(--blue);
    color:#fff; display:flex; align-items:center; justify-content:center;
    font-size:19px; font-weight:600;
  }
  .brand h1{font-size:16px; font-weight:600}
  .brand p{font-size:12px; color:var(--tx2)}
  .hdr-right{display:flex; align-items:center; gap:12px}
  #clock{font-size:13px; color:var(--tx2); font-variant-numeric:tabular-nums}
  .chip{
    font-size:12px; padding:3px 12px; border-radius:20px;
    background:var(--blue-soft); color:var(--blue);
  }
  .chip.err{background:var(--high-bg); color:var(--high)}
  .chip.ok{background:var(--low-bg); color:var(--low)}
  .chip.warn{background:var(--med-bg); color:var(--med)}

  .layout{display:flex; min-height:calc(100vh - 67px)}
  .sidebar{
    width:216px; flex:0 0 216px; background:var(--card); border-right:1px solid var(--line);
    padding:16px 12px; position:sticky; top:67px; height:calc(100vh - 67px); overflow:auto;
  }
  .nav-title{font-size:12px; color:var(--tx3); margin:2px 6px 10px}
  .nav-btn{
    display:flex; align-items:center; gap:10px; width:100%; text-align:left;
    padding:11px 12px; margin-bottom:6px; border:none; background:transparent;
    border-radius:10px; cursor:pointer; font-family:inherit; font-size:13.5px; color:var(--tx2);
    transition:background .12s, color .12s;
  }
  .nav-btn .ico{font-size:17px}
  .nav-btn:hover:not(.active){background:#f3f5f8}
  .nav-btn.active{background:var(--blue-soft); color:var(--blue); font-weight:600}
  .nav-sep{height:1px; background:var(--line); margin:12px 6px}
  .nav-bt{
    font-size:12px; padding:8px 10px; border-radius:9px; background:#f7f9fc;
    color:var(--tx2); text-align:center;
  }

  .content{max-width:1180px; margin:0 auto; padding:22px 26px 48px; flex:1; min-width:0}
  .view{display:none}
  .view.active{display:block; animation:fade .18s ease}
  @keyframes fade{from{opacity:.35} to{opacity:1}}
  .page-title{font-size:18px; font-weight:700; margin-bottom:2px}
  .page-sub{font-size:12.5px; color:var(--tx2); margin-bottom:16px}

  .panel{
    background:var(--card); border:1px solid var(--line); border-radius:14px;
    padding:16px 18px; margin-bottom:16px;
  }
  .panel-h{font-size:14px; font-weight:600; margin-bottom:12px}
  .grid-2{display:grid; grid-template-columns:1fr 1fr; gap:16px}
  @media (max-width:900px){ .grid-2{grid-template-columns:1fr} .layout{flex-direction:column} .sidebar{width:100%; height:auto; position:static; display:flex; gap:6px; overflow:auto} .nav-btn{margin-bottom:0} }
  .cards-row{display:grid; grid-template-columns:repeat(auto-fit,minmax(150px,1fr)); gap:12px; margin-bottom:16px}
  .kpi{background:var(--card); border:1px solid var(--line); border-radius:12px; padding:12px 14px}
  .kpi .k{font-size:11.5px; color:var(--tx3)}
  .kpi .v{font-size:19px; font-weight:700; font-variant-numeric:tabular-nums; margin-top:2px}
  .kpi .v.warn{color:var(--high)}
  .muted{font-size:12.5px; color:var(--tx2); line-height:1.7}
  .info-banner{
    background:var(--blue-soft); color:var(--blue); border:1px solid #cfe2f6;
    border-radius:12px; padding:12px 14px; font-size:12.5px; margin-bottom:16px; line-height:1.7;
  }
  .pre{
    background:#0f141b; color:#d8e2ee; border-radius:10px; padding:14px 16px;
    font-family:Consolas,Menlo,monospace; font-size:12px; line-height:1.6; white-space:pre-wrap; max-height:320px; overflow:auto;
  }

  /* 表格 */
  .tbl{width:100%; border-collapse:collapse; font-size:12.5px}
  .tbl th, .tbl td{text-align:left; padding:8px 10px; border-bottom:1px solid var(--line)}
  .tbl th{color:var(--tx3); font-weight:600; white-space:nowrap}
  .tbl td{font-variant-numeric:tabular-nums}

  /* 报告可视化 */
  .donut-wrap{display:flex; align-items:center; gap:18px; flex-wrap:wrap}
  .legend{display:flex; flex-direction:column; gap:8px; font-size:12.5px}
  .legend .lg{display:flex; align-items:center; gap:8px}
  .legend .dot{width:12px; height:12px; border-radius:3px; flex:0 0 auto}
  .hand-block{margin-bottom:14px}
  .hb-head{display:flex; justify-content:space-between; font-size:13px; margin-bottom:2px}
  .hb-head b{font-size:13.5px}
  .hb-sub{font-size:11.5px; color:var(--tx3); margin-bottom:6px}
  .bar{height:14px; border-radius:7px; background:#eef0f3; overflow:hidden; display:flex}
  .bar > span{display:block; height:100%}
  .hb-legend{font-size:11.5px; color:var(--tx2); margin-top:4px}
  .hb-src{font-size:11.5px; color:var(--tx3); margin-top:2px}

  /* 实时监测 */
  #monitor-panel{display:grid; grid-template-columns:minmax(0,1fr) 300px; gap:16px; align-items:stretch}
  @media (max-width:880px){ #monitor-panel{grid-template-columns:1fr} }
  .video-card{background:var(--card); border:1px solid var(--line); border-radius:14px; padding:12px; position:relative}
  .video-wrap{position:relative; width:100%; aspect-ratio:4/3; border-radius:10px; overflow:hidden; background:#0c0f14}
  .video-wrap img{width:100%; height:100%; object-fit:contain; display:block}
  #banner{position:absolute; top:0; left:0; right:0; background:#c93030; color:#fff; font-size:14.5px; font-weight:600; padding:10px 14px; text-align:center; display:none}
  .video-foot{display:flex; justify-content:space-between; margin-top:10px; font-size:12px; color:var(--tx3)}
  .side{background:var(--card); border:1px solid var(--line); border-radius:14px; padding:16px; display:flex; flex-direction:column; gap:14px}
  .row-label{font-size:12px; color:var(--tx2); margin-bottom:6px}
  #btn-start{width:100%; padding:12px 0; font-size:15px; font-weight:600; font-family:inherit; border:none; border-radius:10px; background:var(--blue); color:#fff; cursor:pointer}
  #btn-start:hover{background:#1a6dbb}
  #btn-start.running{background:var(--high)}
  #btn-start.running:hover{background:#b53a3a}
  .btn2{padding:8px 0; width:100%; font-size:13px; font-family:inherit; cursor:pointer; background:var(--card); color:var(--tx); border:1px solid var(--line); border-radius:9px}
  .btn2:hover:not(:disabled){border-color:#c6d3e4; background:#fafbfd}
  .btn2:disabled{opacity:.45; cursor:not-allowed}
  .seg{display:flex; gap:6px}
  .seg button{flex:1; padding:7px 0; font-size:12.5px; font-family:inherit; cursor:pointer; background:var(--card); border:1px solid var(--line); border-radius:8px; color:var(--tx2)}
  .seg button.sel{background:var(--blue-soft); color:var(--blue); border-color:var(--blue); font-weight:600}
  .stats{display:grid; grid-template-columns:1fr 1fr; gap:8px}
  .stat{background:#f7f9fc; border-radius:9px; padding:8px 10px}
  .stat .k{font-size:11px; color:var(--tx3)}
  .stat .v{font-size:16px; font-weight:600; font-variant-numeric:tabular-nums}
  .stat .v.warn{color:var(--high)}
  .hand-line{display:flex; align-items:center; justify-content:space-between; font-size:12.5px; padding:6px 10px; background:#f7f9fc; border-radius:8px}
  .risk-chip{font-size:11px; padding:1px 9px; border-radius:12px; font-weight:600}
  .risk-chip.LOW{background:var(--low-bg); color:var(--low)}
  .risk-chip.MEDIUM{background:var(--med-bg); color:var(--med)}
  .risk-chip.HIGH{background:var(--high-bg); color:var(--high)}
  .risk-chip.NONE{background:#eef0f3; color:var(--tx3)}
  #hint{font-size:11.5px; color:var(--tx3); line-height:1.55}
  #err-box{display:none; background:var(--high-bg); color:var(--high); font-size:12.5px; padding:8px 12px; border-radius:9px}

  /* 手环 */
  .band-status{font-size:15px; font-weight:600; padding:12px 16px; border-radius:11px; background:#f7f9fc; color:var(--tx2); margin-bottom:14px}
  .band-status.ok{background:var(--low-bg); color:var(--low)}
  .band-status.warn{background:var(--med-bg); color:var(--med)}
  .band-status.err{background:var(--high-bg); color:var(--high)}
  .band-row{display:flex; align-items:center; justify-content:space-between; gap:14px}
  .band-row .seg{max-width:220px}

  /* 康复 */
  .ex p{margin-bottom:0}
  .timer-box{display:flex; flex-direction:column; align-items:center; gap:12px; padding:6px 0}
  .timer{font-size:40px; font-weight:700; font-variant-numeric:tabular-nums; color:var(--blue)}
  .timer-box .seg{max-width:300px}

  footer{max-width:1180px; margin:0 auto; padding:8px 28px 26px; font-size:11.5px; color:var(--tx3); display:flex; justify-content:space-between; gap:10px; flex-wrap:wrap}

  #toast{position:fixed; left:50%; bottom:34px; transform:translateX(-50%) translateY(20px); background:#22262e; color:#fff; font-size:13px; padding:10px 22px; border-radius:10px; opacity:0; pointer-events:none; transition:opacity .25s, transform .25s; max-width:80%; z-index:60}
  #toast.show{opacity:.96; transform:translateX(-50%) translateY(0)}
  .modal-mask{position:fixed; inset:0; background:rgba(10,14,20,.42); display:none; align-items:center; justify-content:center; z-index:50}
  .modal{background:#fff; border-radius:14px; padding:24px 28px; max-width:460px; width:88%}
  .modal h3{font-size:15px; margin-bottom:10px}
  .modal p{font-size:12.5px; color:var(--tx2); margin-bottom:6px}
  .warn-banner{background:#faeeda; color:#8a5a00; border:1px solid #f0d9b5; border-radius:11px; padding:11px 14px; font-size:13px; font-weight:600; margin-bottom:14px}
  .set-row{display:flex; align-items:center; justify-content:space-between; padding:9px 2px; border-bottom:1px solid var(--line)}
  .set-row:last-child{border-bottom:none}
  .set-row span{font-size:13px; color:var(--tx)}
  .switch{width:46px; height:26px; border-radius:13px; background:#cfd6df; position:relative; cursor:pointer; transition:background .15s; flex:0 0 auto}
  .switch.on{background:var(--blue)}
  .switch::after{content:''; position:absolute; top:3px; left:3px; width:20px; height:20px; border-radius:50%; background:#fff; transition:left .15s}
  .switch.on::after{left:23px}
  .warn-rule{border:1px solid var(--line); border-radius:11px; padding:11px 13px; margin-bottom:10px}
  .warn-rule.trig{background:var(--high-bg); border-color:#e7b7b7}
  .wr-head{display:flex; justify-content:space-between; align-items:center; margin-bottom:3px}
  .wr-head b{font-size:13.5px}
  .wr-sub{font-size:11.5px; color:var(--tx3); margin-bottom:7px}
  .spinner{width:15px; height:15px; border:2px solid #c9d4e3; border-top-color:#185fa5; border-radius:50%; display:inline-block; vertical-align:-3px; margin-right:7px; animation:wgspec-spin .8s linear infinite}
  @keyframes wgspec-spin{to{transform:rotate(360deg)}}
  .band-hint{font-size:12.5px; color:#8a5a00; background:#faeeda; border:1px solid #f0d9b5; border-radius:9px; padding:9px 12px; margin:6px 0}
  .alarm-row{display:flex; align-items:center; gap:12px; padding:9px 2px; border-bottom:1px solid var(--line)}
  .alarm-row .tg{flex:1; font-size:13px; color:var(--tx)}
  .alarm-row label{font-size:12.5px; color:var(--tx2); display:flex; align-items:center; gap:5px}
  .alarm-input{width:64px; padding:5px 6px; border:1px solid var(--line); border-radius:7px; font-size:13px; text-align:center}
  .auth-mask{position:fixed; inset:0; background:rgba(15,23,42,.55); display:flex; align-items:center; justify-content:center; z-index:9999}
  .auth-card{background:#fff; border-radius:16px; padding:26px 26px 20px; width:340px; box-shadow:0 12px 34px rgba(0,0,0,.18)}
  .auth-card h2{font-size:18px; margin:0 0 4px; color:var(--blue)}
  .auth-card .sub{font-size:12px; color:var(--tx3); margin-bottom:14px}
  .auth-tabs{display:flex; gap:6px; margin-bottom:14px}
  .auth-tabs button{flex:1; padding:7px; border:1px solid var(--line); background:#f4f7fb; border-radius:8px; cursor:pointer; font-size:13px; color:var(--tx2)}
  .auth-tabs button.sel{background:var(--blue); color:#fff; border-color:var(--blue)}
  .auth-card input{width:100%; padding:9px 11px; border:1px solid var(--line); border-radius:8px; font-size:13px; margin-bottom:9px; box-sizing:border-box}
  .auth-card .btn{width:100%; padding:10px; background:var(--blue); color:#fff; border:none; border-radius:9px; font-size:14px; cursor:pointer}
  .auth-card .btn:disabled{opacity:.6}
  .auth-err{color:var(--high); font-size:12px; min-height:16px; margin:2px 0 6px}
  .alert-custom{display:none; align-items:center; gap:8px; margin-top:8px}
  .alert-custom-input{width:96px; padding:6px 8px; border:1px solid var(--line); border-radius:7px; font-size:13px; text-align:center}
</style>
</head>
<body>

<header>
  <div class="brand">
    <div class="logo">腕</div>
    <div>
      <h1>腱鞘炎预防与治疗系统</h1>
      <p>智能手环 + 桌面视觉 · 桌面客户端 WristGuard</p>
    </div>
  </div>
  <div class="hdr-right">
    <span id="clock">--:--:--</span>
    <span id="bt-chip" class="chip">检测中…</span>
    <span id="srv-chip" class="chip">服务运行中</span>
    <button class="btn2" style="width:auto;padding:4px 14px" onclick="showAbout()">关于</button>
  </div>
</header>

<div class="layout">
  <aside class="sidebar">
    <div class="nav-title">功能模块</div>
    <button class="nav-btn active" data-view="monitor" onclick="showView('monitor')"><span class="ico"><svg viewBox="0 0 24 24" aria-hidden="true"><rect x="2" y="6" width="14" height="12" rx="2"/><polygon points="22 8 16 12 22 16 22 8"/></svg></span><span>实时监测</span></button>
    <button class="nav-btn" data-view="report" onclick="showView('report')"><span class="ico"><svg viewBox="0 0 24 24" aria-hidden="true"><line x1="6" y1="20" x2="6" y2="14"/><line x1="12" y1="20" x2="12" y2="8"/><line x1="18" y1="20" x2="18" y2="4"/></svg></span><span>数据统计报告</span></button>
    <button class="nav-btn" data-view="band" onclick="showView('band')"><span class="ico"><svg viewBox="0 0 24 24" aria-hidden="true"><rect x="6" y="6" width="12" height="12" rx="3"/><path d="M9 6V3h6v3M9 21v-3h6v3"/></svg></span><span>手环设备连接</span></button>
    <button class="nav-btn" data-view="rehab" onclick="showView('rehab')"><span class="ico"><svg viewBox="0 0 24 24" aria-hidden="true"><polyline points="22 12 18 12 15 21 9 3 6 12 2 12"/></svg></span><span>康复训练指导</span></button>
    <button class="nav-btn" data-view="warning" onclick="showView('warning')"><span class="ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M10.29 3.86 1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71-3L13.71 3.86a2 2 0 0 0-3.42 0z"/><line x1="12" y1="9" x2="12" y2="13"/><line x1="12" y1="17" x2="12.01" y2="17"/></svg></span><span>风险预警</span></button>
    <button class="nav-btn" data-view="settings" onclick="showView('settings')"><span class="ico"><svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg></span><span>设置中心</span></button>
    <div class="nav-sep"></div>
    <div class="nav-bt" id="nav-bt">手环：检测中…</div>
  </aside>

  <div class="content">
    <!-- ============ 实时监测 ============ -->
    <section id="view-monitor" class="view active">
      <h2 class="page-title">实时监测</h2>
      <p class="page-sub">摄像头手部姿态识别 + 蓝牙护腕融合，实时腕角与风险分级</p>
      <div class="warn-banner" id="warn-banner" style="display:none"></div>
      <div id="monitor-panel">
        <div class="video-card">
          <div class="video-wrap">
            <img id="video" src="/video" alt="监测画面">
            <div id="banner"></div>
          </div>
          <div class="video-foot">
            <span>双手手掌面向摄像头；手腕偏转越大，角度越大、风险越高</span>
            <span id="foot-state">待机中</span>
          </div>
        </div>
        <aside class="side">
          <div><button id="btn-start" onclick="toggleStart()">开始监测</button></div>
          <div>
            <div class="row-label">佩戴手（蓝牙护腕）</div>
            <div class="seg seg-wrist" id="seg-wrist">
              <button data-side="Right" onclick="setWristSide('right',this)">右手</button>
              <button data-side="Left" onclick="setWristSide('left',this)">左手</button>
            </div>
          </div>
          <div>
            <div class="row-label">提醒时长（累计高风险达到后提醒休息）</div>
            <div class="seg seg-alert" id="seg-alert">
              <button data-min="10" onclick="setAlert(10,this)">10 分钟</button>
              <button data-min="20" onclick="setAlert(20,this)">20 分钟</button>
              <button data-min="30" onclick="setAlert(30,this)">30 分钟</button>
              <button data-min="custom" onclick="setAlert('custom',this)">自定义</button>
            </div>
            <div class="alert-custom">
              <input class="alert-custom-input" type="number" min="1" max="180" placeholder="1~180">
              <button class="btn2" style="width:auto; padding:7px 16px" onclick="applyCustomAlert(this)">确定</button>
            </div>
          </div>
          <button class="btn2" id="btn-shot" onclick="shot()" disabled>保存当前画面截图</button>
          <div id="err-box"></div>
          <div>
            <div class="row-label">实时数据</div>
            <div class="stats">
              <div class="stat"><div class="k">会话时长</div><div class="v" id="s-session">--:--</div></div>
              <div class="stat"><div class="k">休息提醒次数</div><div class="v" id="s-count">0</div></div>
              <div class="stat"><div class="k">累计高风险</div><div class="v" id="s-high">00:00</div></div>
              <div class="stat"><div class="k">FPS</div><div class="v" id="s-fps">--</div></div>
            </div>
          </div>
          <div>
            <div class="row-label">手部状态</div>
            <div style="display:flex; flex-direction:column; gap:6px">
              <div class="hand-line"><span>画面左侧的手</span><span class="risk-chip NONE" id="hand-L">未检测</span></div>
              <div class="hand-line"><span>画面右侧的手</span><span class="risk-chip NONE" id="hand-R">未检测</span></div>
            </div>
          </div>
          <div id="hint">
            风险规则：0°~15° 低风险；15°~30° 中风险；&gt;30° 高风险。
            触发提醒后累计时长自动清零，进入下一周期。
            数据自动记录到 logs/，截图保存到 captures/。
          </div>
        </aside>
      </div>
    </section>

    <!-- ============ 数据统计报告 ============ -->
    <section id="view-report" class="view">
      <h2 class="page-title">数据统计报告</h2>
      <p class="page-sub">摄像头 + 硬件（蓝牙护腕）融合，硬件在线自动启用融合，断连自动回退纯摄像头</p>
      <div class="info-banner" id="rep-note"></div>
      <div class="cards-row">
        <div class="kpi"><div class="k">监测总时长</div><div class="v" id="rep-total">--</div></div>
        <div class="kpi"><div class="k">累计高危时长</div><div class="v warn" id="rep-high">--</div></div>
        <div class="kpi"><div class="k">休息提醒次数</div><div class="v" id="rep-count">--</div></div>
        <div class="kpi"><div class="k">摄像头独立占比</div><div class="v" id="rep-cam">--</div></div>
        <div class="kpi"><div class="k">硬件参与占比（含融合）</div><div class="v" id="rep-ble">--</div></div>
        <div class="kpi"><div class="k">整体平均腕角</div><div class="v" id="rep-avg">--</div></div>
      </div>
      <div class="grid-2">
        <div class="panel">
          <h3 class="panel-h">数据来源构成（贡献时长占比）</h3>
          <div class="donut-wrap">
            <canvas id="rep-donut" width="180" height="180"></canvas>
            <div class="legend" id="rep-legend"></div>
          </div>
          <table class="tbl" id="rep-src-tbl" style="margin-top:12px">
            <thead><tr><th>数据来源</th><th>贡献时长</th><th>采样数</th><th>平均角度</th><th>高危时长</th></tr></thead>
            <tbody></tbody>
          </table>
        </div>
        <div class="panel">
          <h3 class="panel-h">双手风险时长分布（低 / 中 / 高）</h3>
          <div id="rep-hands"></div>
        </div>
      </div>
      <div class="panel" id="rep-text-wrap" style="display:none">
        <h3 class="panel-h">会话文字汇总</h3>
        <pre id="rep-text" class="pre"></pre>
      </div>
      <div class="panel">
        <h3 class="panel-h">数据整合说明</h3>
        <p class="muted">融合方式：当硬件（蓝牙护腕，ESP32-C3 双 MPU6050）已连接且持续上报时自动启用融合，佩戴侧角度取加权融合值 <b>fused = 0.8 × 硬件角度 + 0.2 × 摄像头角度</b>（摄像头看不到该手时直接取硬件角度）；硬件断开或超过 2 秒没有有效帧时自动回退为<b>纯摄像头</b>角度，无需手动切换。所有结果会标注来源：画面标签与 HUD 显示 <b>[FUS] 融合 / [HW] 纯硬件 / [CAM] 纯摄像头</b>，报告、CSV 与业务库样本也分别记录来源。</p>
      </div>
    </section>

    <!-- ============ 手环设备连接 ============ -->
    <section id="view-band" class="view">
      <h2 class="page-title">手环设备连接</h2>
      <p class="page-sub">蓝牙护腕传感器数据接入与状态管理</p>
      <div class="panel">
        <div class="band-status" id="band-status">检测中…</div>
        <div class="band-hint" id="band-hint" style="display:none"></div>
        <div style="margin:12px 0 6px">
          <button class="btn2" id="btn-bt-connect" style="width:auto; padding:8px 20px" onclick="btConnect()">
            <span class="spinner" id="bt-spinner" style="display:none"></span><span id="bt-connect-label">连接 / 重新搜索</span>
          </button>
        </div>
        <div class="band-row">
          <span class="row-label" style="margin:0">佩戴手</span>
          <div class="seg seg-wrist" id="seg-wrist2">
            <button data-side="Right" onclick="setWristSide('right',this)">右手</button>
            <button data-side="Left" onclick="setWristSide('left',this)">左手</button>
          </div>
        </div>
        <div class="cards-row" style="margin-top:16px; margin-bottom:0">
          <div class="kpi"><div class="k">本次摄像头贡献</div><div class="v" id="band-cam">0s</div></div>
          <div class="kpi"><div class="k">本次硬件贡献（含融合）</div><div class="v" id="band-ble">0s</div></div>
          <div class="kpi"><div class="k">连接状态</div><div class="v" id="band-state2">--</div></div>
        </div>
      </div>
      <div class="panel">
        <h3 class="panel-h">腕关节运动学（双 MPU6050 算法包）</h3>
        <div class="band-status" id="wm-status">等待传感器数据…</div>
        <div class="band-hint" id="wm-hint" style="display:block"></div>
        <div class="cards-row" style="margin-top:12px; margin-bottom:0">
          <div class="kpi"><div class="k">掌屈</div><div class="v" id="wm-flex">--</div></div>
          <div class="kpi"><div class="k">背伸</div><div class="v" id="wm-ext">--</div></div>
          <div class="kpi"><div class="k">桡偏</div><div class="v" id="wm-rad">--</div></div>
          <div class="kpi"><div class="k">尺偏</div><div class="v" id="wm-uln">--</div></div>
        </div>
        <div class="cards-row" style="margin-top:12px; margin-bottom:0">
          <div class="kpi"><div class="k">屈伸 ROM</div><div class="v" id="wm-rom-flex">--</div></div>
          <div class="kpi"><div class="k">桡尺 ROM</div><div class="v" id="wm-rom-rad">--</div></div>
          <div class="kpi"><div class="k">运动速度</div><div class="v" id="wm-speed">--</div></div>
          <div class="kpi"><div class="k">运动稳定性</div><div class="v" id="wm-stability">--</div></div>
          <div class="kpi"><div class="k">动作完成率</div><div class="v" id="wm-completion">--</div></div>
        </div>
        <div class="band-row" style="margin-top:12px; flex-wrap:wrap; gap:8px">
          <button class="btn2" style="width:auto; padding:7px 14px" onclick="wristAction('neutral')">记录中立位</button>
          <button class="btn2" style="width:auto; padding:7px 14px" onclick="wristAction('flex')">采集掌屈轴</button>
          <button class="btn2" style="width:auto; padding:7px 14px" onclick="wristAction('radial')">采集桡偏轴</button>
          <button class="btn2" style="width:auto; padding:7px 14px" onclick="wristAction('clear')">清除标定</button>
        </div>
        <p class="muted" id="wm-msg" style="margin-top:8px"></p>
        <p class="muted" id="wm-source" style="margin-top:6px"></p>
        <p class="muted" id="wm-quality" style="margin-top:4px"></p>
        <p class="muted" style="margin-top:8px">标定步骤：① 手腕保持中立位点「记录中立位」；② 保持掌屈（向手心弯）姿势点「采集掌屈轴」；③ 保持桡偏（拇指侧）姿势点「采集桡偏轴」。完成标定后才显示掌屈/背伸/桡偏/尺偏角度；未标定前只显示“--”，不把未经验证的欧拉角当临床角度。MPU6050 无磁力计，航向角会漂移；本结果仅用于运动学监测，不构成临床诊断。</p>
      </div>
      <div class="panel">
        <h3 class="panel-h">设备信息</h3>
        <table class="tbl"><tbody>
          <tr><th>服务 UUID</th><td>4fafc201-1fb5-459e-8fcc-c5c9c331914b</td></tr>
          <tr><th>特征 UUID</th><td>beb5483e-36e1-4688-b7f5-ea07361b26a8</td></tr>
          <tr><th>协议帧</th><td>56 字节 / 0xAA 同步头 / CRC8 校验</td></tr>
          <tr><th>连接策略</th><td>按广播服务 UUID 自动匹配；佩戴侧读数优先，失联 2s 回退摄像头</td></tr>
        </tbody></table>
      </div>
      <div class="panel">
        <h3 class="panel-h">连接说明</h3>
        <p class="muted">请确保本机蓝牙已开启，且护腕处于开机广播状态。程序启动监测后会在后台自动扫描并连接；若长时间显示「未找到设备」，请确认护腕电量与广播，或重启客户端。切换佩戴手会清空旧侧残留读数并重新匹配设备。</p>
      </div>
    </section>

    <!-- ============ 康复训练指导 ============ -->
    <section id="view-rehab" class="view">
      <h2 class="page-title">康复训练指导</h2>
      <p class="page-sub">腱鞘炎舒缓拉伸与力量训练（健康辅助参考，非医疗处方）</p>
      <div class="grid-2">
        <div class="panel ex"><h3 class="panel-h">① 手腕背伸拉伸</h3><p class="muted">健侧手轻压患侧手背，向身体方向缓慢拉伸，保持 15~30 秒，重复 3 组。感受前臂伸肌轻微牵拉，避免疼痛。</p></div>
        <div class="panel ex"><h3 class="panel-h">② 握拳 - 张开</h3><p class="muted">缓慢握紧拳头，再完全张开五指，10 次 / 组，做 2~3 组。改善手指与腕部血液循环。</p></div>
        <div class="panel ex"><h3 class="panel-h">③ 拇指对掌</h3><p class="muted">拇指依次触碰其余四指指尖，形成「O」形，节奏缓慢，每指 5 次。锻炼拇指对掌肌群。</p></div>
        <div class="panel ex"><h3 class="panel-h">④ 前臂旋前 / 旋后</h3><p class="muted">肘贴身体，前臂缓慢向内、向外旋转，各 10 次。放松桡尺关节与旋前圆肌。</p></div>
      </div>
      <div class="panel">
        <h3 class="panel-h">训练计时</h3>
        <div class="timer-box">
          <div class="timer" id="rehab-timer">00:30</div>
          <div class="seg" id="seg-rehab">
            <button onclick="setRehab(30,this)" class="sel">30 秒</button>
            <button onclick="setRehab(60,this)">60 秒</button>
            <button onclick="setRehab(90,this)">90 秒</button>
          </div>
          <div style="display:flex; gap:10px; margin-top:4px">
            <button class="btn2" style="width:auto; padding:8px 22px" id="rehab-start" onclick="rehabStart()">开始</button>
            <button class="btn2" style="width:auto; padding:8px 22px" onclick="rehabStop()">重置</button>
          </div>
        </div>
        <p class="muted" style="margin-top:10px">训练时保持自然呼吸，出现明显疼痛应立即停止。本指导为健康辅助，不替代专业康复或医疗建议。</p>
      </div>
    </section>

    <!-- ============ 风险预警 ============ -->
    <section id="view-warning" class="view">
      <h2 class="page-title">风险预警</h2>
      <p class="page-sub">基于「负荷达成率 × 连续高风险时长」的三档腱鞘炎风险预警</p>
      <div class="info-banner" id="warn-alarm" style="display:none">⚠ 已触及腱鞘炎高发工作区间，请注意休息、放松手腕并调整姿势。</div>
      <div class="cards-row">
        <div class="kpi"><div class="k">当日累计监测</div><div class="v" id="warn-daily">0.00 h</div></div>
        <div class="kpi"><div class="k">当周累计监测</div><div class="v" id="warn-weekly">0.00 h</div></div>
        <div class="kpi"><div class="k">当前报警档位</div><div class="v" id="warn-level">安全</div></div>
      </div>
      <div class="panel">
        <h3 class="panel-h">高危工作区间（达到即报警）</h3>
        <div id="warn-rules"></div>
      </div>
      <div class="panel">
        <h3 class="panel-h">说明</h3>
        <p class="muted">腱鞘炎易发的工作时间区间为：每日重复性腕部动作＞4 小时、每日键盘使用≥1 小时、每日鼠标使用≥3 小时、每周计算机使用＞20 小时，上方规则条用于展示当日 / 当周累计对阈值的达成情况。三档报警按「连续高风险累计时长」划分并与已有提醒阈值一致：轻度 10 分钟、中度 20 分钟、重度 30 分钟，达到即报警、就高不就低（提示音与弹窗可在「设置中心」开关）。数据按日 / 按周本地持久化，跨会话累计。</p>
      </div>
    </section>
    <!-- ============ 设置中心 ============ -->
    <section id="view-settings" class="view">
      <h2 class="page-title">设置中心</h2>
      <p class="page-sub">提醒阈值 · 佩戴手 · 数据路径</p>
      <div class="panel">
        <h3 class="panel-h">提醒阈值（累计高风险达到后提醒休息）</h3>
        <div class="seg seg-alert" id="seg-alert2">
          <button data-min="10" onclick="setAlert(10,this)">10 分钟</button>
          <button data-min="20" onclick="setAlert(20,this)">20 分钟</button>
          <button data-min="30" onclick="setAlert(30,this)">30 分钟</button>
          <button data-min="custom" onclick="setAlert('custom',this)">自定义</button>
        </div>
        <div class="alert-custom">
          <input class="alert-custom-input" type="number" min="1" max="180" placeholder="1~180">
          <button class="btn2" style="width:auto; padding:7px 16px" onclick="applyCustomAlert(this)">确定</button>
        </div>
      </div>
      <div class="panel">
        <h3 class="panel-h">护腕佩戴手</h3>
        <div class="seg seg-wrist" id="seg-wrist3">
          <button data-side="Right" onclick="setWristSide('right',this)">右手</button>
          <button data-side="Left" onclick="setWristSide('left',this)">左手</button>
        </div>
      </div>
      <div class="panel">
        <h3 class="panel-h">三档报警配置（按报警时间划分）</h3>
        <p class="muted" style="margin-bottom:10px">按「连续高风险累计时长」划分三档，取值与已有提醒阈值一致：轻度 10 分钟、中度 20 分钟、重度 30 分钟；达到即报警，就高不就低。自定义优先于预设，保存后立即生效；自定义非法时自动回退预设。</p>
        <div class="seg" id="seg-alarm-mode" style="margin-bottom:8px">
          <button id="am-preset" onclick="setAlarmMode('preset')">预设</button>
          <button id="am-custom" onclick="setAlarmMode('custom')">自定义</button>
        </div>
        <div id="alarm-rows">
          <div class="alarm-row"><span class="tg">① 轻度·提示</span><label>报警时间 <input class="alarm-input" id="al-L1-min" type="number" min="1" max="180">分钟</label></div>
          <div class="alarm-row"><span class="tg">② 中度·警告</span><label>报警时间 <input class="alarm-input" id="al-L2-min" type="number" min="1" max="180">分钟</label></div>
          <div class="alarm-row"><span class="tg">③ 重度·严重</span><label>报警时间 <input class="alarm-input" id="al-L3-min" type="number" min="1" max="180">分钟</label></div>
        </div>
        <div style="display:flex; gap:10px; margin-top:12px">
          <button class="btn2" style="width:auto; padding:8px 20px" onclick="saveAlarmConfig()">保存配置</button>
          <button class="btn2" style="width:auto; padding:8px 20px" onclick="resetAlarmConfig()">恢复默认</button>
        </div>
        <div class="muted" id="alarm-current" style="margin-top:8px"></div>
      </div>
      <div class="panel">
        <h3 class="panel-h">提醒方式</h3>
        <div class="set-row"><span>警告提示音</span><div class="switch" id="sw-sound" onclick="toggleSetting('sound_enabled', this)"></div></div>
        <div class="set-row"><span>弹窗提醒</span><div class="switch" id="sw-popup" onclick="toggleSetting('popup_enabled', this)"></div></div>
      </div>
      <div class="panel">
        <h3 class="panel-h">数据路径</h3>
        <table class="tbl"><tbody>
          <tr><th>会话汇总</th><td>logs/summary_*.txt</td></tr>
          <tr><th>CSV 明细</th><td>logs/wrist_log_*.csv</td></tr>
          <tr><th>画面截图</th><td>captures/</td></tr>
          <tr><th>模型文件</th><td>hand_landmarker.task</td></tr>
        </tbody></table>
      </div>
      <div class="panel">
        <h3 class="panel-h">关于与数据整合</h3>
        <p class="muted">WristGuard v1.0 · 本地运行，无需联网。本系统整合桌面摄像头视觉数据与蓝牙护腕传感器数据：佩戴侧优先采用手环关节角度，失联时回退摄像头，统一汇总、分析与可视化。本程序为健康辅助原型，不构成医疗诊断。</p>
        <p class="muted" id="auth-current" style="margin-top:6px"></p>
        <button class="btn2" style="width:auto; padding:8px 20px; margin-top:8px" onclick="logout()">退出登录</button>
      </div>
    </section>
  </div>
</div>

<footer>
  <span>WristGuard v1.0 · 本地运行，无需联网</span>
  <span>本系统为健康辅助原型，仅提供姿势提醒，不构成医疗诊断建议</span>
</footer>

<div id="toast"></div>

<div class="modal-mask" id="about-mask" onclick="if(event.target===this)hideAbout()">
  <div class="modal">
    <h3>关于 WristGuard</h3>
    <p>智能手环 + 桌面视觉：腱鞘炎预防与治疗系统 · 桌面客户端 v1.0</p>
    <p>技术栈：Python + OpenCV + MediaPipe Hands（21 关键点）+ Bleak（蓝牙）</p>
    <p>监测原理：以手腕为顶点计算「手腕→食指MCP」与「手腕→中指MCP」夹角，经 EMA 平滑与迟滞分级后按 15°/30° 阈值划分风险等级。</p>
    <p>当前已接入：实时监测、数据统计报告（双源整合）、手环设备连接、康复训练指导、设置中心。界面采用侧边导航独立视图结构。</p>
    <button class="btn2" style="margin-top:10px" onclick="hideAbout()">知道了</button>
  </div>
</div>

<div class="auth-mask" id="auth-mask" style="display:none">
  <div class="auth-card">
    <h2 id="auth-title">登录 WristGuard</h2>
    <div class="sub">账户与监测数据仅保存在本机，不上传云端</div>
    <div class="auth-tabs">
      <button id="tab-login" class="sel" onclick="authTab('login')">登录</button>
      <button id="tab-reg" onclick="authTab('reg')">注册</button>
    </div>
    <input id="auth-user" placeholder="用户名" autocomplete="username">
    <input id="auth-pass" type="password" placeholder="密码（至少 8 位，含字母和数字）" autocomplete="current-password">
    <input id="auth-pass2" type="password" placeholder="确认密码" style="display:none">
    <div class="auth-err" id="auth-err"></div>
    <button class="btn" id="auth-submit" onclick="authSubmit()">登录</button>
  </div>
</div>

<script>
var running = false, starting = false, prevRunning = false;
var wristSide = 'right';
var alertMin = 10, bannerTimer = null, lastErr = null, curView = 'monitor';

function $(id){ return document.getElementById(id); }
function toast(msg, ms){
  var t = $('toast'); t.textContent = msg; t.classList.add('show');
  clearTimeout(t._tm);
  t._tm = setTimeout(function(){ t.classList.remove('show'); }, ms || 2600);
}

/* ---------- 视图导航（侧边导航 + 独立视图） ---------- */
function showView(v){
  curView = v;
  var views = document.querySelectorAll('.view');
  for (var i = 0; i < views.length; i++)
    views[i].classList.toggle('active', views[i].id === 'view-' + v);
  var navs = document.querySelectorAll('.nav-btn');
  for (var i = 0; i < navs.length; i++)
    navs[i].classList.toggle('active', navs[i].getAttribute('data-view') === v);
  if (v === 'report') refreshReport();
  if (v === 'band') refreshBandOnce();
  if (v === 'warning') refreshWarning();
  window.scrollTo(0, 0);
}
function focusBT(){ showView('band'); }
function showAbout(){ $('about-mask').style.display = 'flex'; }
function hideAbout(){ $('about-mask').style.display = 'none'; }

/* ---------- 提醒阈值（所有 .seg-alert 同步，支持自定义 1~180 分钟） ---------- */
function hideCustomAlerts(){
  var rows = document.querySelectorAll('.alert-custom');
  for (var i = 0; i < rows.length; i++) rows[i].style.display = 'none';
}
function setAlert(min, btn){
  if (min === 'custom'){
    var seg = btn ? btn.parentNode : null;
    var row = seg ? seg.nextElementSibling : null;
    if (row && row.classList.contains('alert-custom')){
      var opening = (row.style.display !== 'flex');
      hideCustomAlerts();
      row.style.display = opening ? 'flex' : 'none';
      var inp = row.querySelector('input');
      if (inp && opening){ inp.value = alertMin; inp.focus(); }
    }
    return;
  }
  fetch('/api/alert', {method:'POST', headers:{'Content-Type':'application/json'},
    body: JSON.stringify({minutes: min})}).then(function(r){ return r.json(); }).then(function(s){
    if (s.ok){ alertMin = min; markSeg(); hideCustomAlerts(); toast(s.msg); } else toast(s.msg);
  }).catch(function(){ toast('请求失败，请检查服务是否在运行'); });
}
function applyCustomAlert(btn){
  var row = btn.parentNode;
  var inp = row.querySelector('input');
  var v = Number(inp.value);
  if (!isFinite(v) || v < 1 || v > 180){ toast('请输入 1~180 之间的分钟数'); return; }
  setAlert(Math.round(v));
}
function markSeg(){
  var presets = [10, 20, 30];
  var isCustom = presets.indexOf(alertMin) === -1;
  var segs = document.querySelectorAll('.seg-alert');
  for (var i = 0; i < segs.length; i++){
    var btns = segs[i].querySelectorAll('button');
    for (var j = 0; j < btns.length; j++){
      var dm = btns[j].getAttribute('data-min');
      var sel = (dm === 'custom') ? isCustom : (Number(dm) === alertMin);
      btns[j].classList.toggle('sel', sel);
      if (dm === 'custom') btns[j].textContent = isCustom ? ('自定义 · ' + alertMin + '分') : '自定义';
    }
  }
}

/* ---------- 佩戴手（所有 .seg-wrist 同步） ---------- */
function setWristSide(side, btn){
  var norm = (side === 'left') ? 'Left' : 'Right';
  fetch('/api/wrist_side', {method:'POST', headers:{'Content-Type':'application/json'},
    body: JSON.stringify({side: side})}).then(function(r){return r.json();})
  .then(function(s){
    if (s.ok){ wristSide = norm; markWrist(); toast(s.msg); } else toast(s.msg);
  }).catch(function(){ toast('请求失败，请检查服务'); });
}
function markWrist(){
  var segs = document.querySelectorAll('.seg-wrist');
  for (var i = 0; i < segs.length; i++){
    var btns = segs[i].querySelectorAll('button');
    for (var j = 0; j < btns.length; j++)
      btns[j].classList.toggle('sel', btns[j].getAttribute('data-side') === wristSide);
  }
}

/* ---------- 开始 / 停止 ---------- */
function toggleStart(){ running ? doStop() : doStart(); }
function doStart(){
  fetch('/api/start', {method:'POST', headers:{'Content-Type':'application/json'},
    body: JSON.stringify({alert_minutes: alertMin})}).then(function(r){ return r.json(); })
  .then(function(s){
    if (s.ok){ starting = true; refreshUIState(); toast('正在启动监测，首次需加载模型，请稍候…'); }
    else showError(s.msg);
  }).catch(function(){ showError('请求失败，服务可能已停止'); });
}
function doStop(){
  fetch('/api/stop', {method:'POST'}).then(function(r){ return r.json(); }).then(function(s){
    running = false; starting = false; refreshUIState(); hideBanner(); reloadVideo();
    toast(s.ok ? '监测已停止，汇总已保存到 logs/' : s.msg);
    if (curView === 'report') refreshReport();
  }).catch(function(){ showError('请求失败，服务可能已停止'); });
}
function shot(){
  fetch('/api/screenshot').then(function(r){ return r.json(); })
  .then(function(s){ toast(s.ok ? '截图已保存：' + s.msg : s.msg); })
  .catch(function(){ toast('请求失败'); });
}
function reloadVideo(){ var v = $('video'); v.src = '/video?ts=' + Date.now(); }
function showError(msg){
  var b = $('err-box'); if (b){ b.textContent = msg; b.style.display = 'block';
    clearTimeout(b._tm); b._tm = setTimeout(function(){ b.style.display='none'; }, 6000); }
  toast(msg);
}
function refreshUIState(){
  var b = $('btn-start');
  if (starting && !running){ b.textContent = '启动中…'; b.disabled = true; }
  else { b.disabled = false; b.textContent = running ? '停止监测' : '开始监测'; }
  b.classList.toggle('running', running);
  $('btn-shot').disabled = !running;
  $('foot-state').textContent = running ? '监测中' : (starting ? '启动中' : '待机中');
  var chip = $('srv-chip');
  chip.textContent = running ? '监测运行中' : (starting ? '启动中' : '服务运行中');
  chip.classList.remove('err');
}
function fmt(sec){
  sec = Math.max(0, Math.floor(sec));
  var h = Math.floor(sec / 3600), m = Math.floor(sec % 3600 / 60), s = sec % 60;
  var two = function(n){ return (n < 10 ? '0' : '') + n; };
  return h ? two(h) + ':' + two(m) + ':' + two(s) : two(m) + ':' + two(s);
}

/* ---------- 状态轮询（全局 + 监测视图） ---------- */
function applyStatus(st){
  if (st.error && st.error !== lastErr){ showError(st.error); }
  if (!st.error && $('err-box')) $('err-box').style.display = 'none';
  lastErr = st.error;
  running = st.running; starting = st.starting; refreshUIState();
  if (running && !prevRunning){ reloadVideo(); }
  prevRunning = running;
  alertMin = st.alert_minutes; markSeg();
  $('s-session').textContent = st.running ? fmt(st.session_seconds) : (st.summary && st.summary.length ? '已结束' : '--:--');
  $('s-count').textContent = st.rest_alert_count;
  $('s-high').textContent = fmt(st.total_high_seconds);
  $('s-fps').textContent = st.running ? st.fps.toFixed(1) : '--';
  var sides = {'画面左侧': 'hand-L', '画面右侧': 'hand-R'};
  for (var name in sides){
    var el = $(sides[name]), h = st.hands[name];
    if (h && h.angle !== null){
      var map = {LOW:'低风险', MEDIUM:'中风险', HIGH:'高风险'};
      var srcMap = {fusion:'融合', hardware:'硬件', camera:'摄像头'};
      el.textContent = h.angle.toFixed(1) + '° ' + (map[h.risk] || '--') + (h.source ? ' · ' + (srcMap[h.source] || h.source) : '');
      el.className = 'risk-chip ' + (h.risk || 'NONE');
    } else if (h){ el.textContent = '未检测'; el.className = 'risk-chip NONE'; }
  }
  // 蓝牙连接状态（全局 + 侧栏 + 手环视图）
  if (st.bt){
    var btc = $('bt-chip');
    if (btc){
      btc.textContent = st.bt.text;
      var cls = 'chip';
      if (st.bt.connected && st.bt.fresh) cls += ' ok';
      else if (st.bt.available) cls += ' warn';
      else cls += ' err';
      btc.className = cls;
    }
    var nb = $('nav-bt');
    if (nb) nb.textContent = '手环：' + st.bt.text;
    var bs = $('band-status');
    if (bs){
      bs.textContent = st.bt.text;
      var bsc = 'band-status';
      if (st.bt.connected && st.bt.fresh) bsc += ' ok';
      else if (st.bt.available) bsc += ' warn';
      else bsc += ' err';
      bs.className = bsc;
    }
    var bst = $('band-state2');
    if (bst) bst.textContent = (st.bt.connected && st.bt.fresh) ? '已连接' : (st.bt.available ? '未连接' : '无蓝牙');
    if (st.bt.side){ wristSide = st.bt.side; markWrist(); }
    // 搜索中的加载动画与按钮禁用（防止重复触发）
    var sp = $('bt-spinner');
    if (sp) sp.style.display = st.bt.scanning ? 'inline-block' : 'none';
    var bc = $('btn-bt-connect');
    if (bc) bc.disabled = !!st.bt.scanning;
    var lbl = $('bt-connect-label');
    if (lbl) lbl.textContent = st.bt.scanning ? '搜索中…' : (st.bt.connected ? '已连接' : '连接 / 重新搜索');
    var bh = $('band-hint');
    if (bh){
      if (st.bt.hint){ bh.textContent = 'ℹ ' + st.bt.hint; bh.style.display = 'block'; }
      else bh.style.display = 'none';
    }
  }
  if (st.wrist_motion) renderWristMotion(st.wrist_motion);
  var popupOn = st.exposure_settings ? st.exposure_settings.popup_enabled : true;
  var banner = $('banner');
  if (popupOn && st.last_alert){
    var age = Date.now() / 1000 - st.last_alert.t;
    if (age < 10){ banner.textContent = '⚠ ' + st.last_alert.msg; banner.style.display = 'block';
      clearTimeout(bannerTimer); bannerTimer = setTimeout(function(){ banner.style.display = 'none'; }, (10 - age) * 1000);
    } else if (age >= 10 && bannerTimer === null){ banner.style.display = 'none'; }
  } else if (banner){ banner.style.display = 'none'; }
  var wb = $('warn-banner');
  if (wb){
    if (popupOn && st.last_warning){ wb.style.display = 'block'; wb.textContent = '⚠ ' + st.last_warning.msg; }
    else wb.style.display = 'none';
  }
}
function tick(){
  fetch('/api/status').then(function(r){ return r.json(); }).then(applyStatus)
  .catch(function(){ var c = $('srv-chip'); if (c){ c.textContent = '服务未连接'; c.classList.add('err'); } });
}

/* ---------- 数据统计报告（双源整合） ---------- */
function drawDonut(canvas, segs){
  var ctx = canvas.getContext('2d');
  var W = canvas.width, H = canvas.height, cx = W/2, cy = H/2, r = Math.min(W,H)/2 - 12;
  ctx.clearRect(0,0,W,H);
  var total = 0; for (var i = 0; i < segs.length; i++) total += segs[i].value;
  if (total <= 0){
    ctx.beginPath(); ctx.arc(cx, cy, r, 0, Math.PI*2); ctx.strokeStyle = '#e3e7ee'; ctx.lineWidth = 20; ctx.stroke();
    ctx.fillStyle = '#9aa3b2'; ctx.font = '12px sans-serif'; ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
    ctx.fillText('暂无数据', cx, cy); return;
  }
  var ang = -Math.PI/2;
  for (var i = 0; i < segs.length; i++){
    var frac = segs[i].value / total;
    ctx.beginPath(); ctx.moveTo(cx, cy);
    ctx.arc(cx, cy, r, ang, ang + frac*Math.PI*2); ctx.closePath();
    ctx.fillStyle = segs[i].color; ctx.fill(); ang += frac*Math.PI*2;
  }
  ctx.beginPath(); ctx.arc(cx, cy, r - 22, 0, Math.PI*2); ctx.fillStyle = '#fff'; ctx.fill();
  ctx.fillStyle = '#22262e'; ctx.font = '600 16px sans-serif'; ctx.textAlign = 'center'; ctx.textBaseline = 'middle';
  ctx.fillText(Math.round(total) + 's', cx, cy - 7);
  ctx.fillStyle = '#6b7280'; ctx.font = '11px sans-serif'; ctx.fillText('总时长', cx, cy + 11);
}
function legendHTML(label, val, color){
  return '<div class="lg"><span class="dot" style="background:' + color + '"></span>' + label + '：' + val + '</div>';
}
function riskCN(r){ return r === 'HIGH' ? '高危' : (r === 'MEDIUM' ? '中危' : (r === 'LOW' ? '低危' : '未分级')); }
function refreshReport(){
  fetch('/api/report').then(function(r){ return r.json(); }).then(function(d){
    $('rep-note').textContent = d.integration_note || '';
    $('rep-total').textContent = fmt(d.session_seconds);
    $('rep-high').textContent = fmt(d.total_high_seconds);
    $('rep-count').textContent = d.rest_alert_count;
    var s = d.sources;
    var hwPct = ((s.ble_pct || 0) + (s.fusion_pct || 0)).toFixed(1);
    $('rep-cam').textContent = s.camera_pct + '%';
    $('rep-ble').textContent = hwPct + '%';
    $('rep-avg').textContent = s.avg_angle != null ? s.avg_angle + '°' : '--';
    drawDonut($('rep-donut'), [
      {value: s.camera_seconds, color: '#185fa5'},
      {value: s.fusion_seconds, color: '#e08a1e'},
      {value: s.ble_seconds, color: '#0f9d8a'}
    ]);
    $('rep-legend').innerHTML = legendHTML('桌面摄像头', s.camera_seconds + 's (' + s.camera_pct + '%)', '#185fa5')
      + legendHTML('硬件+摄像头融合', s.fusion_seconds + 's (' + s.fusion_pct + '%)', '#e08a1e')
      + legendHTML('蓝牙护腕（纯硬件）', s.ble_seconds + 's (' + s.ble_pct + '%)', '#0f9d8a');
    var tb = $('rep-src-tbl').querySelector('tbody'); tb.innerHTML = '';
    tb.innerHTML += '<tr><td>桌面摄像头（纯视觉 / 回退）</td><td>' + fmt(s.camera_seconds) + '</td><td>' + s.camera_samples + '</td><td>—</td><td>' + fmt(s.camera_high_seconds) + '</td></tr>';
    tb.innerHTML += '<tr><td>硬件+摄像头融合（α=0.8）</td><td>' + fmt(s.fusion_seconds) + '</td><td>' + s.fusion_samples + '</td><td>—</td><td>' + fmt(s.fusion_high_seconds) + '</td></tr>';
    tb.innerHTML += '<tr><td>蓝牙护腕（纯硬件）</td><td>' + fmt(s.ble_seconds) + '</td><td>' + s.ble_samples + '</td><td>—</td><td>' + fmt(s.ble_high_seconds) + '</td></tr>';
    var box = $('rep-hands'); box.innerHTML = '';
    var keys = Object.keys(d.hands);
    if (!keys.length){ box.innerHTML = '<p class="muted">暂无双手数据，请先在「实时监测」中开始监测。</p>'; }
    else for (var i = 0; i < keys.length; i++){
      var name = keys[i], h = d.hands[name];
      var tot = (h.low_seconds + h.med_seconds + h.high_seconds) || 1;
      var lw = (h.low_seconds/tot*100).toFixed(1), mw = (h.med_seconds/tot*100).toFixed(1), hw = (h.high_seconds/tot*100).toFixed(1);
      var cur = h.current_angle != null ? h.current_angle + '° ' + riskCN(h.current_risk) : '未检测';
      box.innerHTML += '<div class="hand-block">'
        + '<div class="hb-head"><b>' + name + '</b><span>当前 ' + cur + '</span></div>'
        + '<div class="hb-sub">平均 ' + (h.avg_angle != null ? h.avg_angle + '°' : '--') + ' · 最大 ' + (h.max_angle != null ? h.max_angle + '°' : '--') + ' · 样本 ' + h.samples + '</div>'
        + '<div class="bar"><span style="width:' + lw + '%;background:#0f6e56"></span><span style="width:' + mw + '%;background:#8a5a00"></span><span style="width:' + hw + '%;background:#a32d2d"></span></div>'
        + '<div class="hb-legend">低 ' + fmt(h.low_seconds) + ' · 中 ' + fmt(h.med_seconds) + ' · 高 ' + fmt(h.high_seconds) + '</div>'
        + '<div class="hb-src">摄像头 ' + fmt(h.camera_seconds) + 's · 融合 ' + fmt(h.fusion_seconds) + 's · 纯硬件 ' + fmt(h.ble_seconds) + 's</div>'
        + '</div>';
    }
    if (d.text_summary && d.text_summary.length){
      $('rep-text-wrap').style.display = 'block';
      $('rep-text').textContent = d.text_summary.join('\n');
    } else { $('rep-text-wrap').style.display = 'none'; }
  }).catch(function(){});
}
function wristAction(action){
  fetch('/api/wrist/calibrate', {method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({action: action})})
    .then(function(r){ return r.json(); }).then(function(d){
      if ($('wm-msg')) $('wm-msg').textContent = (d.ok ? '✓ ' : '⚠ ') + (d.msg || '');
      if (d.wrist) renderWristMotion(d.wrist);
    }).catch(function(e){ if ($('wm-msg')) $('wm-msg').textContent = '操作失败：' + e; });
}
function renderWristMotion(w){
  if (!$('wm-status') || !w) return;
  var online = !!w.sensor_online;
  $('wm-status').textContent = w.sensor_text || (online ? '传感器在线' : '传感器离线');
  $('wm-status').className = 'band-status' + (online ? ' ok' : ' warn');
  var c = w.calibration || {};
  if ($('wm-hint')) $('wm-hint').textContent = c.hint || '';
  if ($('wm-source')) $('wm-source').textContent = '姿态来源：' + (w.source_text || '--') + ' · 校准状态：' + (c.ready ? '已标定' : '未标定');
  function setTxt(id, v){ var e = $(id); if (e) e.textContent = v; }
  var a = w.angles;
  if (a){
    setTxt('wm-flex', a.palmar_flexion_deg.toFixed(1) + '°');
    setTxt('wm-ext', a.dorsiflexion_deg.toFixed(1) + '°');
    setTxt('wm-rad', a.radial_deviation_deg.toFixed(1) + '°');
    setTxt('wm-uln', a.ulnar_deviation_deg.toFixed(1) + '°');
  } else {
    setTxt('wm-flex', '--'); setTxt('wm-ext', '--'); setTxt('wm-rad', '--'); setTxt('wm-uln', '--');
  }
  var m = w.metrics;
  if (m && m.flex && m.radial){
    setTxt('wm-rom-flex', m.flex.rom_deg.toFixed(1) + '°');
    setTxt('wm-rom-rad', m.radial.rom_deg.toFixed(1) + '°');
    setTxt('wm-speed', m.flex.mean_abs_angular_velocity_deg_s.toFixed(1) + ' °/s');
    setTxt('wm-stability', m.flex.angular_velocity_std_dev.toFixed(1) + ' °/s');
    setTxt('wm-completion', Math.round(m.flex.completion_ratio * 100) + '%（目标 ' + m.target_flex_rom_deg + '°）');
  } else {
    ['wm-rom-flex','wm-rom-rad','wm-speed','wm-stability','wm-completion'].forEach(function(id){ setTxt(id, '--'); });
  }
  var q = w.quality || {};
  if ($('wm-quality')){
    $('wm-quality').textContent = '数据质量：帧 ' + (q.frames_total || 0) + ' · 丢帧 ' + (q.dropped_frames || 0) +
      ' · 帧率 ' + (q.fps != null ? q.fps : '--') + ' Hz · 数据延迟 ' + (q.stale_ms != null ? Math.round(q.stale_ms) + ' ms' : '--') +
      (q.error ? ' · 最近异常：' + q.error : '');
  }
}
function refreshBand(d){
  if (!$('band-cam')) return;
  $('band-cam').textContent = fmt(d.sources.camera_seconds);
  $('band-ble').textContent = fmt((d.sources.ble_seconds || 0) + (d.sources.fusion_seconds || 0));
}
function refreshBandOnce(){ fetch('/api/report').then(function(r){return r.json();}).then(refreshBand).catch(function(){}); }
function pollDetail(){
  if (curView === 'report') refreshReport();
  else if (curView === 'band') fetch('/api/report').then(function(r){return r.json();}).then(refreshBand).catch(function(){});
  else if (curView === 'warning') refreshWarning();
}

/* ---------- 康复训练计时 ---------- */
var rehabSec = 30, rehabLeft = 0, rehabTm = null;
function setRehab(s, btn){
  rehabSec = s;
  if (!rehabTm){ $('rehab-timer').textContent = fmt(s); }
  var btns = $('seg-rehab').querySelectorAll('button');
  for (var i = 0; i < btns.length; i++) btns[i].classList.toggle('sel', [30,60,90][i] === rehabSec);
}
function rehabStart(){
  if (rehabTm) return;
  rehabLeft = rehabSec; $('rehab-timer').textContent = fmt(rehabLeft);
  rehabTm = setInterval(function(){
    rehabLeft--;
    if (rehabLeft <= 0){ clearInterval(rehabTm); rehabTm = null; $('rehab-timer').textContent = fmt(rehabSec); toast('训练计时结束，记得放松手腕'); }
    else $('rehab-timer').textContent = fmt(rehabLeft);
  }, 1000);
}
function rehabStop(){ if (rehabTm){ clearInterval(rehabTm); rehabTm = null; } rehabLeft = rehabSec; $('rehab-timer').textContent = fmt(rehabSec); }

/* ---------- 启动 ---------- */
function refreshWarning(){
  fetch('/api/exposure').then(function(r){ return r.json(); }).then(function(d){
    $('warn-daily').textContent = (d.daily_seconds/3600).toFixed(2) + ' h';
    $('warn-weekly').textContent = (d.weekly_seconds/3600).toFixed(2) + ' h';
    var al = d.alarm || {}; var lvl = al.level || 0;
    var names = {0:'安全', 1:'轻度·提示', 2:'中度·警告', 3:'重度·严重'};
    if ($('warn-level')) $('warn-level').textContent = names[lvl] || '安全';
    var wb = $('warn-alarm');
    if (wb){
      if (lvl > 0 || d.any_triggered){
        wb.style.display = 'block';
        if (lvl > 0){
          wb.textContent = '⚠ 当前报警档位：' + names[lvl] + '（连续高风险已达 '
            + Math.round((al.T_high||0)/60) + ' 分钟）';
        }
      } else wb.style.display = 'none';
    }
    var box = $('warn-rules'); box.innerHTML = '';
    for (var i = 0; i < d.rules.length; i++){
      var r = d.rules[i];
      var pct = Math.min(100, r.current_h / r.threshold_h * 100).toFixed(0);
      var badge = r.triggered ? '<span class="risk-chip HIGH">已超阈值·报警</span>' : '<span class="risk-chip LOW">安全</span>';
      box.innerHTML += '<div class="warn-rule ' + (r.triggered ? 'trig' : '') + '">'
        + '<div class="wr-head"><b>' + r.label + '</b>' + badge + '</div>'
        + '<div class="wr-sub">当前 ' + r.current_h.toFixed(2) + 'h · 阈值 ' + r.op + ' ' + r.threshold_h.toFixed(0) + 'h · ' + (r.scope === 'day' ? '当日' : '当周') + '</div>'
        + '<div class="bar"><span style="width:' + pct + '%;background:' + (r.triggered ? '#a32d2d' : '#185fa5') + '"></span></div>'
        + '</div>';
    }
  }).catch(function(){});
}
function toggleSetting(key, el){
  var on = !el.classList.contains('on');
  el.classList.toggle('on', on);
  var b = {}; b[key] = on;
  fetch('/api/settings', {method:'POST', headers:{'Content-Type':'application/json'},
    body: JSON.stringify(b)}).then(function(r){return r.json();})
  .then(function(s){ toast(s.ok ? '已保存' : (s.msg || '保存失败')); })
  .catch(function(){ toast('保存失败'); });
}
function getSettings(){
  fetch('/api/settings').then(function(r){return r.json();}).then(function(s){
    var ss = $('sw-sound'); if (ss) ss.classList.toggle('on', !!s.sound_enabled);
    var sp = $('sw-popup'); if (sp) sp.classList.toggle('on', !!s.popup_enabled);
  }).catch(function(){});
}

/* ---------- 蓝牙连接：发起 / 轮询 / 反馈 ---------- */
var btBusy = false;
function btConnect(){
  if (btBusy) return;
  btBusy = true;
  var bc = $('btn-bt-connect'); if (bc) bc.disabled = true;
  var sp = $('bt-spinner'); if (sp) sp.style.display = 'inline-block';
  var lbl = $('bt-connect-label'); if (lbl) lbl.textContent = '搜索中…';
  var bs = $('band-status'); if (bs){ bs.textContent = '正在搜索护腕…'; bs.className = 'band-status warn'; }
  var bh = $('band-hint'); if (bh) bh.style.display = 'none';
  toast('正在搜索护腕，请确保系统蓝牙已开启、护腕已开机广播');
  fetch('/api/bt_connect', {method:'POST'}).then(function(r){return r.json();}).then(function(s){
    if (!s.ok){ finishBt(false, s.msg || '无法发起连接'); return; }
    pollBt(0);
  }).catch(function(){ finishBt(false, '请求失败，请检查服务是否运行'); });
}
function pollBt(tick){
  fetch('/api/status').then(function(r){return r.json();}).then(function(st){
    var bt = st.bt || {};
    if (bt.connected){ finishBt(true, '已连接' + (bt.device ? '：' + bt.device : '')); return; }
    if (bt.state === 'bt_off'){ finishBt(false, '蓝牙未开启，请打开系统蓝牙后重试'); return; }
    if (bt.state === 'no_ble'){ finishBt(false, '本机无蓝牙支持，仅可使用摄像头'); return; }
    if (bt.state === 'not_found'){ finishBt(false, '未找到护腕设备，请确认已开机并处于广播状态'); return; }
    if (tick >= 30){ finishBt(false, '搜索超时，请重试'); return; }
    setTimeout(function(){ pollBt(tick + 1); }, 500);
  }).catch(function(){
    if (tick >= 30){ finishBt(false, '请求失败，请检查服务'); return; }
    setTimeout(function(){ pollBt(tick + 1); }, 500);
  });
}
function finishBt(ok, msg){
  btBusy = false;
  var bc = $('btn-bt-connect'); if (bc) bc.disabled = false;
  var sp = $('bt-spinner'); if (sp) sp.style.display = 'none';
  var lbl = $('bt-connect-label'); if (lbl) lbl.textContent = '连接 / 重新搜索';
  toast(msg);
  var bh = $('band-hint');
  if (bh){ if (!ok && msg){ bh.textContent = '⚠ ' + msg; bh.style.display = 'block'; } }
  refreshBandOnce();
}

/* ---------- 三档报警配置 ---------- */
var alarmMode = 'preset';
function markAlarmMode(){
  var p = $('am-preset'), c = $('am-custom');
  if (p) p.classList.toggle('sel', alarmMode === 'preset');
  if (c) c.classList.toggle('sel', alarmMode === 'custom');
  var ks = ['L1','L2','L3'];
  for (var i=0;i<ks.length;i++){
    var mi = $('al-'+ks[i]+'-min');
    if (mi) mi.disabled = (alarmMode !== 'custom');
  }
}
function setAlarmMode(m){ alarmMode = m; markAlarmMode(); }
function loadAlarmConfig(){
  fetch('/api/alarm_config').then(function(r){return r.json();}).then(function(c){
    alarmMode = c.mode || 'preset';
    var src = (c.mode === 'custom') ? c.custom : c.effective;
    var ks = ['L1','L2','L3'];
    for (var i=0;i<ks.length;i++){
      var k = ks[i], m = (src && src[k]) || c.effective[k];
      var mi = $('al-'+k+'-min');
      if (mi) mi.value = m.minutes;
    }
    markAlarmMode();
    var cur = $('alarm-current');
    if (cur){
      var e = c.effective;
      cur.textContent = '当前生效：' + (c.mode === 'custom' ? '自定义' : '预设')
        + ' ｜ 轻度 ' + e.L1.minutes + ' 分钟 · 中度 ' + e.L2.minutes
        + ' 分钟 · 重度 ' + e.L3.minutes + ' 分钟';
    }
  }).catch(function(){});
}
function collectAlarmCustom(){
  var out = {}, ks = ['L1','L2','L3'];
  for (var i=0;i<ks.length;i++){
    var k = ks[i];
    out[k] = {minutes: Number($('al-'+k+'-min').value)};
  }
  return out;
}
function saveAlarmConfig(){
  var body = {mode: alarmMode};
  if (alarmMode === 'custom') body.custom = collectAlarmCustom();
  fetch('/api/alarm_config', {method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify(body)})
  .then(function(r){return r.json();}).then(function(s){
    toast(s.ok ? s.msg : (s.msg || '保存失败'));
    if (s.ok){ loadAlarmConfig(); }
  }).catch(function(){ toast('保存失败'); });
}
function resetAlarmConfig(){
  fetch('/api/alarm_config', {method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({mode:'preset'})})
  .then(function(r){return r.json();}).then(function(s){
    toast(s.ok ? '已恢复预设报警配置' : (s.msg || '操作失败'));
    if (s.ok){ loadAlarmConfig(); }
  }).catch(function(){ toast('操作失败'); });
}

/* ---------- 账户：登录 / 注册 / 会话 ---------- */
var authMode = 'login', authUser = null, appBooted = false;
function showAuth(defaultMode){
  if (defaultMode) authTab(defaultMode);
  var m = $('auth-mask'); if (m) m.style.display = 'flex';
  var u = $('auth-user'); if (u) setTimeout(function(){ u.focus(); }, 60);
}
function hideAuth(){ var m = $('auth-mask'); if (m) m.style.display = 'none'; }
function authTab(mode){
  authMode = mode;
  if ($('auth-title')) $('auth-title').textContent = (mode === 'login') ? '登录 WristGuard' : '注册新账户';
  if ($('tab-login')) $('tab-login').classList.toggle('sel', mode === 'login');
  if ($('tab-reg')) $('tab-reg').classList.toggle('sel', mode === 'reg');
  if ($('auth-pass2')) $('auth-pass2').style.display = (mode === 'reg') ? 'block' : 'none';
  if ($('auth-submit')) $('auth-submit').textContent = (mode === 'login') ? '登录' : '注册并登录';
  if ($('auth-err')) $('auth-err').textContent = '';
}
function authSubmit(){
  var u = ($('auth-user').value || '').trim();
  var p = $('auth-pass').value || '';
  var e = $('auth-err');
  e.textContent = '';
  if (!u || !p){ e.textContent = '请输入用户名和密码'; return; }
  if (authMode === 'reg' && $('auth-pass2').value !== p){ e.textContent = '两次输入的密码不一致'; return; }
  var url = (authMode === 'reg') ? '/api/auth/register' : '/api/auth/login';
  var btn = $('auth-submit'); btn.disabled = true;
  fetch(url, {method:'POST', headers:{'Content-Type':'application/json'},
    body: JSON.stringify({username: u, password: p})})
  .then(function(r){ return r.json().then(function(j){ return j; }); })
  .then(function(j){
    btn.disabled = false;
    if (j && j.ok){ authUser = j.user; hideAuth(); bootApp(); }
    else { e.textContent = (j && (j.msg || j.error)) || '操作失败'; }
  }).catch(function(){ btn.disabled = false; e.textContent = '网络错误，请重试'; });
}
function logout(){
  fetch('/api/auth/logout', {method:'POST'}).then(function(){
    authUser = null; $('auth-pass').value = '';
    showAuth('login');
  }).catch(function(){ showAuth('login'); });
}
function checkAuth(){
  fetch('/api/auth/me').then(function(r){ return r.json(); }).then(function(j){
    if (j && j.authenticated){ authUser = j.user; hideAuth(); bootApp(); }
    else { showAuth(j && j.has_users === false ? 'reg' : 'login'); }
  }).catch(function(){ showAuth('login'); });
}
function bootApp(){
  if (appBooted) return; appBooted = true;
  if ($('auth-current')) $('auth-current').textContent = '当前账户：' + (authUser ? authUser.username : '');
  markSeg(); markWrist();
  getSettings();
  loadAlarmConfig();
  setInterval(function(){ $('clock').textContent = new Date().toTimeString().slice(0, 8); }, 1000);
  tick(); setInterval(tick, 1000);
  setInterval(pollDetail, 1500);
  reloadVideo();
}
window.addEventListener('load', checkAuth);
</script>

<style id="wg-ds-v1">
/* ============================================================================
   WristGuard Unified Design System  ·  v1.0  ·  患者端映射层
   ----------------------------------------------------------------------------
   患者端原有 CSS 使用了一套自己的变量名（--blue / --tx / --line …）与部分硬编码
   色值。本层做两件事：
     1. 把旧变量名映射到统一规范 token（外观统一，类名与 DOM 完全不动）；
     2. 修正硬编码色值与控件圆角/间距，使组件形态与医生端、管理端一致。
   纯 CSS 覆写，不涉及任何脚本，功能与交互逻辑保持不变。
   ========================================================================== */

:root{
  /* —— 旧变量名 → 统一规范 —— */
  --bg:#f3f6fa;
  --card:#ffffff;
  --line:#e7ecf3;
  --tx:#1e293b;
  --tx2:#475569;
  --tx3:#94a3b8;
  --blue:#2563eb;
  --blue-soft:#eff6ff;
  --teal:#0891b2;

  /* —— 风险三档：与两端语义色对齐，文字档加深保证 AA —— */
  --low:#047857;
  --med:#b45309;
  --high:#b91c1c;
  --low-bg:#ecfdf5;
  --med-bg:#fffbeb;
  --high-bg:#fef2f2;

  /* —— 规范新增别名 —— */
  --primary:#2563eb;
  --primary-dark:#1d4ed8;
  --primary-light:#eff6ff;
  --primary-lighter:#f5f9ff;
  --muted:#94a3b8;
  --heading:#0f172a;
  --border:#e7ecf3;
  --border-2:#f0f4f8;
  --border-control:#d8e0ea;
  --fill-soft:#f6f8fb;
  --fill-soft-2:#f8fafc;
  --radius:14px;
  --radius-md:10px;
  --radius-sm:8px;
  --shadow:0 1px 3px rgba(16,42,67,.04), 0 4px 16px rgba(16,42,67,.04);
  --topbar-h:80px;
}

/* ── 基础排版 ──────────────────────────────────────────────────────────── */
body{
  font-family:Inter,"Segoe UI","PingFang SC","Microsoft YaHei UI","Microsoft YaHei",-apple-system,BlinkMacSystemFont,sans-serif;
  background:var(--bg); color:var(--tx); font-size:14px; line-height:1.6;
  -webkit-font-smoothing:antialiased;
}
h1,h2,h3,h4{color:var(--heading)}

/* ── 顶栏 ──────────────────────────────────────────────────────────────── */
header{min-height:var(--topbar-h); padding:0 28px; background:var(--card); border-bottom:1px solid var(--border)}
.logo{width:40px; height:40px; border-radius:11px; background:linear-gradient(135deg,#2563eb,#0ea5e9);
  box-shadow:0 4px 12px rgba(37,99,235,.25); font-size:17px; font-weight:700}
.brand{gap:12px}
.brand h1{font-size:15px; font-weight:700; letter-spacing:.2px}
.brand p{font-size:11.5px; color:var(--muted); margin-top:2px}
#clock{font-family:"SF Mono","Roboto Mono",Consolas,monospace; font-size:12.5px; color:var(--text-2)}
.chip{font-size:12px; padding:4px 12px; border-radius:999px; background:var(--primary-light); color:var(--primary); font-weight:600}
.chip.ok{background:var(--low-bg); color:var(--low)}
.chip.warn{background:var(--med-bg); color:var(--med)}
.chip.err{background:var(--high-bg); color:var(--high)}

/* ── 侧边栏（与两端同宽同态）────────────────────────────────────────── */
.layout{min-height:calc(100vh - var(--topbar-h))}
.sidebar{
  width:248px; flex:0 0 248px; background:var(--card);
  border-right:1px solid var(--border); padding:18px 12px;
  top:var(--topbar-h); height:calc(100vh - var(--topbar-h));
}
.nav-title{font-size:11px; color:var(--muted); padding:0 12px 10px; margin:0; letter-spacing:.5px; font-weight:600}
.nav-btn{
  padding:11px 12px; margin-bottom:4px; border-radius:var(--radius-md);
  font-size:13.5px; font-weight:500; color:var(--text-2); gap:12px;
  transition:background .15s, color .15s;
}
.nav-btn .ico{display:inline-flex; box-sizing:border-box; align-items:center; justify-content:center;
  width:18px; height:18px; flex:0 0 18px; font-size:18px; line-height:1; color:currentColor}
.nav-btn .ico svg{width:18px; height:18px; fill:none; stroke:currentColor; stroke-width:1.7;
  stroke-linecap:round; stroke-linejoin:round; display:block}
.nav-btn.active .ico{color:var(--primary)}
.nav-btn:hover:not(.active){background:var(--primary-lighter); color:var(--primary)}
.nav-btn.active{background:var(--primary-light); color:var(--primary); font-weight:600}
.nav-sep{background:var(--border-2); margin:14px 6px}
.nav-bt{
  font-size:12px; padding:9px 12px; border-radius:var(--radius-md);
  background:var(--fill-soft); border:1px solid var(--border); color:var(--text-2); font-weight:500;
}

/* ── 内容区 ────────────────────────────────────────────────────────────── */
.content{padding:26px 30px 40px; max-width:1180px}
.page-title{font-size:19px; font-weight:700; letter-spacing:.2px; margin-bottom:2px}
.page-sub{font-size:12.5px; color:var(--muted); margin-bottom:18px}

/* ── 面板 / 卡片 ───────────────────────────────────────────────────────── */
.panel{
  background:var(--card); border:1px solid var(--border); border-radius:var(--radius);
  padding:20px 22px; margin-bottom:20px; box-shadow:var(--shadow);
}
.panel-h{font-size:15px; font-weight:700; color:var(--heading); margin-bottom:16px; letter-spacing:.2px}
.grid-2{gap:20px}
.kpi{background:var(--card); border:1px solid var(--border); border-radius:var(--radius);
  padding:16px 18px; box-shadow:var(--shadow)}
.kpi .k{font-size:11.5px; color:var(--muted)}
.kpi .v{font-size:22px; font-weight:700; color:var(--heading); margin-top:4px; letter-spacing:-.2px}
.kpi .v.warn{color:var(--high)}
.cards-row{gap:16px; margin-bottom:20px; grid-template-columns:repeat(3,minmax(0,1fr))}
@media (max-width:700px){.cards-row{grid-template-columns:repeat(2,minmax(0,1fr))}}
.muted{font-size:12.5px; color:var(--text-2); line-height:1.7}

.info-banner{background:var(--primary-light); color:var(--primary-dark); border:1px solid #dbeafe;
  border-radius:12px; padding:13px 16px; font-size:12.5px; margin-bottom:20px}
.pre{background:#0f172a; color:#dbe4ef; border-radius:var(--radius-md); padding:14px 16px;
  font-family:"SF Mono","Roboto Mono",Consolas,monospace; font-size:12px}

/* ── 表格 ──────────────────────────────────────────────────────────────── */
.tbl{font-size:13px}
.tbl th{background:var(--fill-soft-2); color:var(--muted); font-size:11.5px; font-weight:600;
  padding:11px 14px; border-bottom:1px solid var(--border)}
.tbl th:first-child{border-radius:var(--radius-sm) 0 0 var(--radius-sm)}
.tbl th:last-child{border-radius:0 var(--radius-sm) var(--radius-sm) 0}
.tbl td{padding:13px 14px; border-bottom:1px solid var(--border-2); color:var(--tx)}
.tbl tbody tr:hover{background:#fafcff}

/* ── 报告可视化 ────────────────────────────────────────────────────────── */
.legend{font-size:12.5px}
.legend .dot{width:10px; height:10px; border-radius:3px}
.bar{height:14px; border-radius:7px; background:#eef2f7}
.hb-head b{font-size:13.5px; font-weight:700}
.hb-sub,.hb-src{font-size:11.5px; color:var(--muted)}
.hb-legend{font-size:11.5px; color:var(--text-2)}

/* ── 实时监测 ──────────────────────────────────────────────────────────── */
#monitor-panel{gap:20px}
.video-card{background:var(--card); border:1px solid var(--border); border-radius:var(--radius);
  padding:12px; box-shadow:var(--shadow)}
.video-wrap{border-radius:var(--radius-md); background:#0f172a}
.video-foot{font-size:12px; color:var(--muted); margin-top:12px}
.side{background:var(--card); border:1px solid var(--border); border-radius:var(--radius);
  padding:18px; gap:16px; box-shadow:var(--shadow)}
.row-label{font-size:12px; color:var(--text-2); margin-bottom:8px; font-weight:500}
#btn-start{
  border-radius:var(--radius-md); background:var(--primary);
  font-size:15px; font-weight:600; padding:12px 0;
  transition:background .15s, box-shadow .15s;
}
#btn-start:hover{background:var(--primary-dark); box-shadow:0 4px 12px rgba(37,99,235,.22)}
#btn-start.running{background:var(--danger)}
#btn-start.running:hover{background:var(--danger-ink)}
.btn2{border-radius:var(--radius-md); border:1px solid var(--border); color:var(--text-2);
  font-size:12.5px; font-weight:600; padding:9px 14px; background:var(--card)}
.btn2:hover:not(:disabled){border-color:var(--primary); color:var(--primary); background:var(--primary-lighter)}
.seg{gap:6px}
.seg button{border-radius:var(--radius-md); border:1px solid var(--border); color:var(--text-2);
  font-size:12.5px; font-weight:500; padding:8px 0; background:var(--card)}
.seg button.sel{background:var(--primary-light); color:var(--primary); border-color:var(--primary); font-weight:600}
.stats{gap:10px}
.stat{background:var(--fill-soft-2); border:1px solid var(--border-2); border-radius:var(--radius-md); padding:10px 12px}
.stat .k{font-size:11px; color:var(--muted)}
.stat .v{font-size:17px; font-weight:700}
.hand-line{background:var(--fill-soft-2); border:1px solid var(--border-2); border-radius:var(--radius-md);
  font-size:12.5px; padding:8px 12px}
#banner{background:var(--danger); font-size:14.5px; font-weight:600}
#hint{font-size:11.5px; color:var(--muted)}
#err-box{background:var(--high-bg); color:var(--high); border-radius:var(--radius-md); font-size:12.5px}

/* ── 风险等级徽标（与两端 tag 同形态）──────────────────────────────── */
.risk-chip{font-size:11px; font-weight:600; padding:3px 9px; border-radius:var(--radius-sm)}
.risk-chip.LOW{background:var(--low-bg); color:var(--low)}
.risk-chip.MEDIUM{background:var(--med-bg); color:var(--med)}
.risk-chip.HIGH{background:var(--high-bg); color:var(--high)}
.risk-chip.NONE{background:#f1f5f9; color:var(--text-2)}

/* ── 手环 ──────────────────────────────────────────────────────────────── */
.band-status{font-size:15px; font-weight:600; padding:13px 16px; border-radius:var(--radius-md);
  background:var(--fill-soft-2); border:1px solid var(--border-2); color:var(--text-2); margin-bottom:16px}
.band-status.ok{background:var(--low-bg); border-color:#a7f3d0; color:var(--low)}
.band-status.warn{background:var(--med-bg); border-color:#fde68a; color:var(--med)}
.band-status.err{background:var(--high-bg); border-color:#fecaca; color:var(--high)}
.band-hint{font-size:12.5px; color:var(--med); background:var(--med-bg); border:1px solid #fde68a;
  border-radius:var(--radius-md); padding:10px 13px}

/* ── 康复 ──────────────────────────────────────────────────────────────── */
.timer{font-size:40px; font-weight:700; color:var(--primary); letter-spacing:-.5px}

/* ── 设置 / 预警 ───────────────────────────────────────────────────────── */
.set-row{padding:11px 2px; border-bottom:1px solid var(--border-2)}
.set-row span{font-size:13px; color:var(--tx)}
.switch{width:46px; height:26px; border-radius:13px; background:#cbd5e1}
.switch.on{background:var(--primary)}
.warn-rule{border:1px solid var(--border); border-radius:var(--radius-md); padding:12px 14px; margin-bottom:10px}
.warn-rule.trig{background:var(--high-bg); border-color:#fecaca}
.wr-head b{font-size:13.5px; font-weight:700}
.wr-sub{font-size:11.5px; color:var(--muted)}
.warn-banner{background:var(--med-bg); color:var(--med); border:1px solid #fde68a;
  border-radius:12px; padding:12px 15px; font-size:13px; font-weight:600; margin-bottom:16px}
.alarm-row{padding:11px 2px; border-bottom:1px solid var(--border-2)}
.alarm-row .tg{font-size:13px; color:var(--tx)}
.alarm-row label{font-size:12.5px; color:var(--text-2)}
.alarm-input,.alert-custom-input{border:1px solid var(--border-control); border-radius:var(--radius-sm);
  font-size:13px; padding:6px 8px; color:var(--tx); background:#fff}
.alarm-input:focus,.alert-custom-input:focus{border-color:var(--primary); outline:none;
  box-shadow:0 0 0 3px rgba(37,99,235,.1)}
.spinner{border:2px solid #cbd5e1; border-top-color:var(--primary)}

/* ── 登录 / 弹窗 / 提示 ────────────────────────────────────────────────── */
.auth-mask{background:rgba(15,23,42,.42); backdrop-filter:blur(2px)}
.auth-card{background:#fff; border-radius:16px; padding:28px 28px 22px; width:360px;
  box-shadow:0 18px 48px rgba(15,23,42,.16); border:1px solid var(--border)}
.auth-card h2{font-size:19px; font-weight:700; color:var(--heading); margin:0 0 6px}
.auth-card .sub{font-size:12px; color:var(--muted); margin-bottom:16px}
.auth-tabs{gap:8px; margin-bottom:16px}
.auth-tabs button{border:1px solid var(--border); background:var(--fill-soft); border-radius:var(--radius-md);
  font-size:13px; color:var(--text-2); font-weight:600; padding:8px}
.auth-tabs button.sel{background:var(--primary); border-color:var(--primary); color:#fff}
.auth-card input{border:1px solid var(--border-control); border-radius:var(--radius-md); font-size:13.5px;
  color:var(--tx); padding:10px 12px; margin-bottom:11px}
.auth-card input:focus{border-color:var(--primary); outline:none; box-shadow:0 0 0 3px rgba(37,99,235,.12)}
.auth-card .btn{background:var(--primary); border-radius:var(--radius-md); font-size:14.5px;
  font-weight:600; padding:11px; min-height:44px}
.auth-card .btn:hover:not(:disabled){background:var(--primary-dark)}
.auth-err{color:var(--danger-ink); font-size:12px}
.modal{border-radius:16px; padding:26px 28px; box-shadow:0 18px 48px rgba(15,23,42,.16)}
.modal h3{font-size:16px; font-weight:700; margin-bottom:12px}
.modal p{font-size:12.5px; color:var(--text-2)}
.modal-mask{background:rgba(15,23,42,.42); backdrop-filter:blur(2px)}
#toast{background:var(--heading); border-radius:var(--radius-md); font-size:13px;
  box-shadow:0 10px 30px rgba(0,0,0,.25)}

/* ── 页脚 ──────────────────────────────────────────────────────────────── */
footer{max-width:1180px; padding:10px 30px 28px; font-size:11.5px; color:var(--muted)}

/* 滚动条统一 */
::-webkit-scrollbar{width:10px; height:10px}
::-webkit-scrollbar-thumb{background:#dbe3ee; border-radius:6px; border:2px solid transparent; background-clip:content-box}
::-webkit-scrollbar-thumb:hover{background:#c6d2e2; background-clip:content-box}
::-webkit-scrollbar-track{background:transparent}

</style><!--/wg-ds-v1-->
</body>
</html>

"""


# ==================== HTTP 服务 ====================
class WristGuardHandler(BaseHTTPRequestHandler):
    """客户端的 HTTP 接口。"""
    protocol_version = "HTTP/1.1"

    # ---- 工具 ----
    def log_message(self, *args):                 # 静默访问日志，只保留关键输出
        pass

    def _json(self, obj, code=200):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _bytes(self, data, content_type):
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _json_cookie(self, obj, token, max_age, code=200):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Set-Cookie",
                         "wg_session={}; Path=/; HttpOnly; SameSite=Strict; Max-Age={}"
                         .format(urllib.parse.quote(token), int(max_age)))
        self.end_headers()
        self.wfile.write(data)

    # ---- 认证工具 ----
    def _cookie_token(self):
        raw = self.headers.get("Cookie") or ""
        for part in raw.split(";"):
            kv = part.strip().split("=", 1)
            if len(kv) == 2 and kv[0] == "wg_session":
                return urllib.parse.unquote(kv[1])
        return None

    def _auth_user(self):
        try:
            return auth_db.get_session(self._cookie_token())
        except Exception:                                  # noqa: BLE001
            return None

    def _require_auth(self):
        user = self._auth_user()
        if not user:
            self._json({"ok": False, "error": "unauthorized", "msg": "请先登录"}, 401)
            return None
        return user

    def _forbid(self, msg="无权访问"):
        self._json({"ok": False, "error": "forbidden", "msg": msg}, 403)
        return None

    @property
    def _lan(self):
        return getattr(self.server, "lan_state", None)

    def _is_loopback(self):
        ip = (self.client_address[0] or "").replace("::ffff:", "")
        return ip.startswith("127.") or ip in ("::1", "localhost")

    def _pair_gate(self, body):
        """非本机客户端首次登录/注册需要配对码；已有会话则不再要求。"""
        lan = self._lan
        if not lan or not lan.pair_required or self._is_loopback():
            return True
        if self._auth_user():
            return True
        # 管理员开启「自动配对」后，App 自动配对成功会带 X-Auto-Pair: 1 走登录/注册
        if lan.auto_pair and self.headers.get("X-Auto-Pair") == "1":
            return True
        code = self.headers.get("X-Pair-Code") or (body or {}).get("pair_code")
        if lan.check_pair(code, self.client_address[0]):
            return True
        self._json({"ok": False, "error": "pair_required",
                    "msg": "需要配对码：请在主机界面查看 6 位配对码后重试"}, 401)
        return False

    def _scoped_patient(self, user, patient_id):
        if not patient_id:
            self._json({"ok": False, "error": "bad_request", "msg": "缺少 patient_id"})
            return None
        p = data_db.get_patient(patient_id)
        if not p or not data_db.can_access_patient(user, p):
            return self._forbid("无权访问该患者")
        return p

    def _my_patient(self, user):
        p = data_db.get_patient_by_user(user["id"])
        if not p:
            p = data_db.ensure_patient(user["id"])
        return p

    # ---- 业务数据 GET（返回 True 表示已处理） ----
    def _data_get(self, path, qs, user):
        one = lambda k: (qs.get(k) or [None])[0]

        if path == "/api/patients":
            self._json({"ok": True, "patients": data_db.list_patients(user, one("since"))})
            return True
        if path == "/api/patients/me":
            p = self._my_patient(user)
            if not p:
                return self._forbid("无患者档案") or True
            self._json({"ok": True, "patient": p})
            return True
        if path.startswith("/api/patients/"):
            parts = path.strip("/").split("/")
            p = self._scoped_patient(user, parts[2])
            if not p:
                return True
            if len(parts) == 3:
                self._json({"ok": True, "patient": p})
                return True
            if len(parts) == 4 and parts[3] == "records":
                self._json({"ok": True, "records": data_db.list_records(parts[2], one("since"))})
                return True
            if len(parts) == 4 and parts[3] == "sessions":
                self._json({"ok": True, "sessions": data_db.list_sessions(parts[2], one("since"))})
                return True

        if path == "/api/alerts":
            pid = one("patient_id")
            if pid:
                if not self._scoped_patient(user, pid):
                    return True
                rows = data_db.list_alerts(pid, one("since"))
            else:
                ids = [p["id"] for p in data_db.list_patients(user)]
                rows = [a for a in data_db.list_alerts(None, one("since"), 500)
                        if a["patient_id"] in ids]
            self._json({"ok": True, "alerts": rows})
            return True

        if path == "/api/metrics/daily":
            p = self._scoped_patient(user, one("patient_id"))
            if not p:
                return True
            self._json({"ok": True, "metrics": data_db.get_metrics(p["id"], one("date"))})
            return True

        if path == "/api/sync/pull":
            self._json(data_db.pull(user, one("since"), one("since_ts")))
            return True

        if path == "/api/admin/users":
            if user["role"] != "admin":
                return self._forbid("仅管理员可操作") or True
            self._json({"ok": True, "users": auth_db.list_users()})
            return True

        if path == "/api/admin/devices":
            if user["role"] != "admin":
                return self._forbid("仅管理员可操作") or True
            self._json({"ok": True, "devices": data_db.list_devices(one("patient_id"))})
            return True

        if path == "/api/admin/audit":
            if user["role"] != "admin":
                return self._forbid("仅管理员可操作") or True
            with auth_db.connect() as c:
                rows = [dict(r) for r in c.execute(
                    "SELECT * FROM audit_log ORDER BY id DESC LIMIT 200").fetchall()]
            self._json({"ok": True, "audit": rows})
            return True

        if path == "/api/admin/apikey":
            # 管理员专属：仅服务端按角色判定，客户端隐藏按钮不构成权限控制
            if user.get("role") != "admin":
                return self._forbid("仅管理员可管理 API Key") or True
            self._json({"ok": True, "apikey": apikey_store.status()})
            return True

        if path == "/api/admin/lan":
            if user.get("role") != "admin":
                return self._forbid("仅管理员可管理局域网设置") or True
            lan = self._lan
            self._json({"ok": True, "lan": {
                "auto_pair": bool(lan and lan.auto_pair),
                "pair_required": bool(lan and lan.pair_required),
                "name": lan.name if lan else "",
                "port": lan.port if lan else None,
            }})
            return True

        if path == "/api/wrist":
            self._json({"ok": True,
                        "wrist": self.server.engine.wrist_motion.snapshot(time.time())})
            return True

        if path == "/api/ai/status":
            # 任何已登录用户可查「是否已配置」，但拿不到任何 Key 内容
            self._json({"ok": True, "configured": apikey_store.has_key()})
            return True

        if path == "/api/lan/devices":
            if user["role"] not in ("doctor", "admin"):
                return self._forbid("仅医生或管理员可查看") or True
            lan = self._lan
            self._json({"ok": True, "devices": lan.devices() if lan else [],
                        "server_time": data_db._iso()})
            return True
        return False

    # ---- 业务数据 POST（返回 True 表示已处理） ----
    def _data_post(self, path, body, user):
        if path.startswith("/api/patients/"):
            parts = path.strip("/").split("/")
            if len(parts) == 3:
                p = self._scoped_patient(user, parts[2])
                if not p:
                    return True
                ok, msg = data_db.update_patient(parts[2], body, user, user["role"])
                self._json({"ok": ok, "msg": msg})
                return True

        if path == "/api/sessions":
            p = self._my_patient(user) if user["role"] == "patient" else \
                self._scoped_patient(user, body.get("patient_id"))
            if not p:
                return True
            sid = data_db.create_session(p["id"], body.get("source"),
                                         body.get("client_id"), body.get("started_at"))
            self._json({"ok": True, "session_id": sid})
            return True

        if path.startswith("/api/sessions/") and path.endswith("/close"):
            sid = path.strip("/").split("/")[2]
            s = data_db.get_session(sid)
            if not s:
                self._json({"ok": False, "error": "not_found", "msg": "会话不存在"})
                return True
            if not data_db.can_access_patient(user, data_db.get_patient(s["patient_id"])):
                return self._forbid() or True
            data_db.close_session(sid, body.get("duration_s"))
            self._json({"ok": True})
            return True

        if path == "/api/records:batch":
            p = self._my_patient(user) if user["role"] == "patient" else \
                self._scoped_patient(user, body.get("patient_id"))
            if not p:
                return True
            sid = body.get("session_id")
            s = data_db.get_session(sid) if sid else None
            if s and s["patient_id"] != p["id"]:
                return self._forbid("会话不属于该患者") or True
            n = data_db.add_records(p["id"], sid or "", body.get("records") or [])
            self._json({"ok": True, "inserted": n, "server_time": data_db._iso()})
            return True

        if path == "/api/alerts":
            p = self._my_patient(user) if user["role"] == "patient" else \
                self._scoped_patient(user, body.get("patient_id"))
            if not p:
                return True
            aid = data_db.add_alert(p["id"], body.get("tier"), body.get("message", ""),
                                    body.get("ts"), body.get("client_id"))
            self._json({"ok": True, "alert_id": aid})
            return True

        if path.startswith("/api/alerts/") and path.endswith("/ack"):
            aid = path.strip("/").split("/")[2]
            if user["role"] not in ("doctor", "admin"):
                return self._forbid("仅医生或管理员可确认") or True
            ok = data_db.ack_alert(aid, user["id"])
            self._json({"ok": ok, "msg": "已确认" if ok else "该告警已确认或不存在"})
            return True

        if path == "/api/admin/lan/auto-pair":
            if user.get("role") != "admin":
                return self._forbid("仅管理员可管理局域网设置") or True
            enabled = bool(body.get("enabled")) if isinstance(body, dict) else False
            _lan_auto_pair_set(enabled, user)
            lan = self._lan
            if lan is not None:
                lan.auto_pair = enabled
            self._json({"ok": True, "lan": {
                "auto_pair": enabled,
                "pair_required": bool(lan and lan.pair_required),
                "name": lan.name if lan else "",
                "port": lan.port if lan else None,
            }})
            return True

        if path == "/api/admin/apikey":
            if user.get("role") != "admin":
                return self._forbid("仅管理员可管理 API Key") or True
            ok, msg = apikey_store.set_key(body.get("key") if isinstance(body, dict) else "",
                                           user)
            st = apikey_store.status()
            self._json({"ok": ok, "msg": msg, "apikey": st})
            return True

        if path == "/api/admin/apikey/delete":
            if user.get("role") != "admin":
                return self._forbid("仅管理员可管理 API Key") or True
            ok, msg = apikey_store.delete_key(user)
            self._json({"ok": ok, "msg": msg, "apikey": apikey_store.status()})
            return True

        if path == "/api/admin/apikey/test":
            if user.get("role") != "admin":
                return self._forbid("仅管理员可管理 API Key") or True
            key = (body.get("key") if isinstance(body, dict) else "") or ""
            key = key.strip()
            # 传了就以传入值为准（先预检格式，不落库）；没传则测当前已保存的
            if key:
                fok, fmsg = apikey_store.validate_format(key)
                if not fok:
                    rec = apikey_store.record_test(user, "invalid_key", fmsg)
                    self._json({"ok": True, "result": rec})
                    return True
                test_target = key
            else:
                test_target = apikey_store.get_key()
                if not test_target:
                    rec = apikey_store.record_test(user, "no_key",
                                                   apikey_store.STATUS_LABEL["no_key"])
                    self._json({"ok": True, "result": rec})
                    return True
            try:
                st, msg = apikey_store.test_key(test_target)
            except Exception as e:                         # noqa: BLE001
                st, msg = "service_error", "检测异常：{}".format(e)
            rec = apikey_store.record_test(user, st, msg)
            self._json({"ok": True, "result": rec})
            return True

        if path == "/api/wrist/calibrate":
            ok, msg = self.server.engine.wrist_calibrate(
                (body or {}).get("action") if isinstance(body, dict) else None)
            self._json({"ok": ok, "msg": msg,
                        "wrist": self.server.engine.wrist_motion.snapshot(time.time())})
            return True

        if path == "/api/wrist/bias":
            ok, msg = self.server.engine.wrist_bias(
                (body or {}).get("action") if isinstance(body, dict) else None)
            self._json({"ok": ok, "msg": msg,
                        "wrist": self.server.engine.wrist_motion.snapshot(time.time())})
            return True

        if path == "/api/wrist/raw":
            ok, msg = self.server.engine.wrist_add_raw(body if isinstance(body, dict) else {})
            self._json({"ok": ok, "msg": msg,
                        "wrist": self.server.engine.wrist_motion.snapshot(time.time())})
            return True

        if path == "/api/ai/chat":
            # 普通用户 AI 咨询代理：服务端持 Key 调 DeepSeek，Key 不下发客户端
            msgs = body.get("messages") if isinstance(body, dict) else None
            if not isinstance(msgs, list) or not msgs:
                text = (body.get("text") if isinstance(body, dict) else "") or ""
                if not text.strip():
                    self._json({"ok": False, "error": "bad_request", "msg": "缺少对话内容"}, 400)
                    return True
                sys_prompt = (body.get("system") if isinstance(body, dict) else "") or ""
                msgs = []
                if sys_prompt:
                    msgs.append({"role": "system", "content": sys_prompt})
                msgs.append({"role": "user", "content": text})
            # 只放行标准字段，避免客户端塞入奇怪参数
            clean = []
            for m in msgs[:24]:
                if not isinstance(m, dict):
                    continue
                role = m.get("role")
                content = m.get("content")
                if role in ("system", "user", "assistant") and isinstance(content, str):
                    clean.append({"role": role, "content": content[:4000]})
            if not clean:
                self._json({"ok": False, "error": "bad_request", "msg": "对话内容格式错误"}, 400)
                return True
            ok, st, payload = apikey_store.chat(clean)
            if ok:
                self._json({"ok": True, "content": payload})
            else:
                self._json({"ok": False, "error": st, "msg": payload,
                            "label": apikey_store.STATUS_LABEL.get(st, "")})
            return True

        if path == "/api/admin/users":
            if user["role"] != "admin":
                return self._forbid("仅管理员可操作") or True
            try:
                u = auth_db.register(body.get("username"), body.get("password"),
                                     body.get("display_name"), role=body.get("role", "patient"))
                self._json({"ok": True, "user": u})
            except auth_db.AuthError as e:
                self._json({"ok": False, "error": e.code, "msg": e.msg})
            return True

        if path == "/api/admin/devices":
            if user["role"] != "admin":
                return self._forbid("仅管理员可操作") or True
            did = data_db.upsert_device(body or {})
            self._json({"ok": True, "device_id": did})
            return True

        if path == "/api/lan/heartbeat":
            lan = self._lan
            ip = (self.client_address[0] or "").replace("::ffff:", "")
            if lan:
                lan.heartbeat(body.get("device_id") or ip,
                              body.get("name") or "", user["role"], ip)
            self._json({"ok": True, "server_time": data_db._iso(),
                        "presence_ttl": lan_service.PRESENCE_TTL})
            return True
        return False

    # ---- GET ----
    def do_GET(self):
        path = urllib.parse.urlparse(self.path).path
        engine = self.server.engine

        if path == "/api/lan/info":
            lan = self._lan
            self._json({"ok": True, "app": "wristguard",
                        "name": lan.name if lan else "WristGuard",
                        "port": lan.port if lan else self.server.server_address[1],
                        "pair_required": bool(lan and lan.pair_required),
                        "auto_pair": bool(lan and lan.auto_pair),
                        "lan_ip": lan_service.get_lan_ip()})
            return
        if path == "/api/auth/me":
            user = self._auth_user()
            if not user:
                try:
                    has_users = auth_db.count_users() > 0
                except Exception:                          # noqa: BLE001
                    has_users = False
                self._json({"authenticated": False, "has_users": has_users})
            else:
                self._json({"authenticated": True, "has_users": True,
                            "user": {"id": user["id"], "username": user["username"],
                                     "role": user.get("role", "patient")}})
            return
        if (path.startswith("/api/") or path == "/video") and not self._require_auth():
            return
        if path.startswith("/api/"):
            qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
            if self._data_get(path, qs, self._auth_user()):
                return

        if path == "/":
            self._bytes(PAGE.encode("utf-8"), "text/html; charset=utf-8")
        elif path == "/api/status":
            self._json(engine.snapshot())
        elif path == "/api/report":
            self._json(engine.get_report())
        elif path == "/api/exposure":
            self._json(engine.get_exposure())
        elif path == "/api/settings":
            self._json(engine.settings)
        elif path == "/api/alarm_config":
            self._json(engine.get_alarm_config())
        elif path == "/api/screenshot":
            ok, msg = engine.screenshot()
            self._json({"ok": ok, "msg": msg})
        elif path == "/video":
            self._serve_mjpeg(engine)
        else:
            self.send_error(404)

    # ---- POST ----
    def do_POST(self):
        path = urllib.parse.urlparse(self.path).path
        engine = self.server.engine
        length = int(self.headers.get("Content-Length") or 0)
        body = {}
        if length:
            try:
                body = json.loads(self.rfile.read(length).decode("utf-8"))
            except Exception:                                  # noqa: BLE001
                body = {}

        if path == "/api/lan/pair":
            lan = self._lan
            if not lan or not lan.pair_required:
                self._json({"ok": True, "server": "local"})
                return
            # 自动配对：管理员在管理端开启开关后，App 带 auto=true 即免码接入
            if lan.auto_pair and body.get("auto") is True:
                self._json({"ok": True, "server": lan.name, "port": lan.port,
                            "auto": True})
                return
            if lan.check_pair(body.get("code"), self.client_address[0]):
                self._json({"ok": True, "server": lan.name, "port": lan.port})
            else:
                self._json({"ok": False, "error": "bad_pair_code",
                            "msg": "配对码错误，请在主机界面核对"}, 401)
            return
        if path == "/api/auth/register":
            if not self._pair_gate(body):
                return
            try:
                # 首个账户引导为管理员，其余自助注册一律为患者，避免越权
                role = "admin" if auth_db.count_users() == 0 else "patient"
                auth_db.register(body.get("username"), body.get("password"), role=role)
                user = auth_db.authenticate(body.get("username"), body.get("password"),
                                            ip=self.client_address[0])
                token, idle = auth_db.create_session(
                    user["id"], ua=self.headers.get("User-Agent"), ip=self.client_address[0])
                self._json_cookie({"ok": True, "user": user}, token, idle)
            except auth_db.AuthError as e:
                self._json({"ok": False, "error": e.code, "msg": e.msg})
            except Exception as e:                         # noqa: BLE001
                self._json({"ok": False, "error": "server_error",
                            "msg": "注册失败：{}".format(e)}, 500)
            return
        if path == "/api/auth/login":
            if not self._pair_gate(body):
                return
            try:
                user = auth_db.authenticate(body.get("username"), body.get("password"),
                                            ip=self.client_address[0])
                token, idle = auth_db.create_session(
                    user["id"], ua=self.headers.get("User-Agent"), ip=self.client_address[0])
                self._json_cookie({"ok": True, "user": user}, token, idle)
            except auth_db.AuthError as e:
                self._json({"ok": False, "error": e.code, "msg": e.msg})
            except Exception as e:                         # noqa: BLE001
                self._json({"ok": False, "error": "server_error",
                            "msg": "登录失败：{}".format(e)}, 500)
            return
        if path == "/api/auth/logout":
            auth_db.revoke_session(self._cookie_token())
            self._json_cookie({"ok": True}, "", 0)
            return
        if path.startswith("/api/") and not self._require_auth():
            return
        if path.startswith("/api/") and self._data_post(path, body, self._auth_user()):
            return

        if path == "/api/start":
            raw = body.get("alert_minutes")
            try:
                minutes = int(float(raw)) if raw is not None else core.DEFAULT_ALERT_TIME_MIN
            except (TypeError, ValueError):
                minutes = None
            if minutes is None or not (1 <= minutes <= 180):
                self._json({"ok": False, "msg": "提醒时长需为 1~180 分钟的整数"})
                return
            ok, msg = engine.start(minutes)
            if ok:
                u = self._auth_user()
                if u:
                    try:
                        p = data_db.ensure_patient(u["id"])
                        engine.biz_patient_id = p["id"] if p else None
                        if p:
                            engine.biz_session_id = data_db.create_session(p["id"], source="pc")
                    except Exception:                      # noqa: BLE001
                        pass
            self._json({"ok": ok, "msg": msg})
        elif path == "/api/stop":
            ok, msg = engine.stop()
            if ok:
                try:
                    sid = getattr(engine, "biz_session_id", None)
                    pid = getattr(engine, "biz_patient_id", None)
                    if sid:
                        data_db.close_session(sid, getattr(engine, "last_session_seconds", 0))
                    if pid:
                        exp = engine.exposure or {}
                        data_db.upsert_daily(
                            pid, time.strftime("%Y-%m-%d"),
                            exp.get("daily_seconds", 0), exp.get("weekly_seconds", 0),
                            getattr(engine, "_cont_high", 0),
                            len(data_db.list_alerts(pid, None, 500)))
                except Exception:                          # noqa: BLE001
                    pass
                finally:
                    engine.biz_session_id = None
            self._json({"ok": ok, "msg": msg, "summary": engine.last_summary})
        elif path == "/api/alert":
            raw = body.get("minutes")
            try:
                minutes = int(float(raw)) if raw is not None else None
            except (TypeError, ValueError):
                minutes = None
            if minutes is None or not (1 <= minutes <= 180):
                self._json({"ok": False, "msg": "提醒时长需为 1~180 分钟的整数"})
                return
            ok, msg = engine.set_alert_minutes(minutes)
            self._json({"ok": ok, "msg": msg})
        elif path == "/api/wrist_side":
            raw = str(body.get("side") or "right").lower()
            norm = "Left" if raw == "left" else "Right"
            ok, msg = engine.set_wrist_side(norm)
            self._json({"ok": ok, "msg": msg})
        elif path == "/api/settings":
            ok, msg = engine.set_settings(
                sound_enabled=body.get("sound_enabled"),
                popup_enabled=body.get("popup_enabled"),
                wrist_side=body.get("wrist_side"))
            self._json({"ok": ok, "msg": msg})
        elif path == "/api/alarm_config":
            ok, msg = engine.set_alarm_config(
                mode=body.get("mode"), custom=body.get("custom"))
            self._json({"ok": ok, "msg": msg, "config": engine.get_alarm_config()})
        elif path == "/api/bt_connect":
            ok, msg = engine.bt_connect()
            self._json({"ok": ok, "msg": msg, "bt": engine._live_bt_status()})
        else:
            self.send_error(404)

    # ---- MJPEG 视频流 ----
    def _serve_mjpeg(self, engine):
        self.close_connection = True          # 流式响应：结束后由服务端关闭连接
        self.send_response(200)
        self.send_header("Content-Type",
                         "multipart/x-mixed-replace; boundary=frame")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()

        last_seq = None
        try:
            while True:
                seq, jpg = engine.latest()
                if seq != last_seq and jpg:
                    last_seq = seq
                    self.wfile.write(
                        b"--frame\r\nContent-Type: image/jpeg\r\n"
                        b"Content-Length: " + str(len(jpg)).encode("ascii") +
                        b"\r\n\r\n" + jpg + b"\r\n")
                elif last_seq is not None and not engine.running:
                    break                      # 监测结束：发完最后一帧后关闭流
                else:
                    time.sleep(0.02)
        except (BrokenPipeError, ConnectionAbortedError, ConnectionResetError):
            pass                               # 浏览器关闭页面，正常现象


def pick_port(start=8765, tries=12):
    """从 start 开始找一个可用端口。"""
    for port in range(start, start + tries):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    return None


LAN_AUTO_PAIR_KEY = "lan_auto_pair"


def _lan_auto_pair_get():
    """读取「允许自动配对」开关。

    默认开启：安卓端已移除配对码流程，统一用账号密码登录（与患者端一致），
    它依赖自动配对接入主机；管理员可在管理端面板显式关闭（写 '0'）恢复严格模式。
    """
    try:
        with auth_db.connect() as c:
            row = c.execute("SELECT value FROM app_settings WHERE key=?",
                            (LAN_AUTO_PAIR_KEY,)).fetchone()
        if not row:
            return True
        return str(row["value"]) != "0"
    except Exception:                                      # noqa: BLE001
        return True


def _lan_auto_pair_set(enabled, user):
    """持久化开关并写审计（只记开关状态，不含敏感值）。"""
    now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    val = "1" if enabled else "0"
    with auth_db.connect() as c:
        c.execute(
            "INSERT INTO app_settings(key, value, updated_at, updated_by) VALUES(?,?,?,?) "
            "ON CONFLICT(key) DO UPDATE SET value=excluded.value, "
            "updated_at=excluded.updated_at, updated_by=excluded.updated_by",
            (LAN_AUTO_PAIR_KEY, val, now, (user or {}).get("id")))
        try:
            c.execute("INSERT INTO audit_log(user_id, action, detail, created_at) "
                      "VALUES(?,?,?,?)",
                      ((user or {}).get("id"), "lan.auto_pair",
                       "enabled={}".format(1 if enabled else 0), now))
        except Exception:                                  # noqa: BLE001
            pass


def build_server(port, engine, host="127.0.0.1", lan_state=None):
    try:
        if not auth_db.DB_PATH:
            auth_db.init_db(os.path.join(core.LOG_DIR, "wristguard.db"))
        data_db.init_db()
        apikey_store.init_db()
        if lan_state is not None:
            lan_state.auto_pair = _lan_auto_pair_get()
    except Exception:                                      # noqa: BLE001
        pass
    server = ThreadingHTTPServer((host, port), WristGuardHandler)
    server.daemon_threads = True
    server.engine = engine
    server.lan_state = lan_state
    return server


def _selftest():
    """
    打包自检：验证冻结后的运行时能加载全部关键依赖与模型文件。
    用法：WristGuard.exe --selftest   （正常使用不会触发）
    返回进程退出码：0 = 全部通过。
    """
    _setup_console_encoding()
    ok = True
    print("=" * 58)
    print(" WristGuard 运行时自检")
    print("=" * 58)
    print(" Python      : {}".format(sys.version.split()[0]))
    print(" 运行方式    : {}".format("打包 exe" if getattr(sys, "frozen", False)
                                      else "源码"))
    print(" 资源目录    : {}".format(core.RES_DIR))
    print(" 数据目录    : {}".format(core.BASE_DIR))

    def check(name, fn):
        nonlocal ok
        t0 = time.time()
        try:
            detail = fn()
            cost = (time.time() - t0) * 1000
            print(" [通过] {:<10} {:>7.0f}ms  {}".format(name, cost, detail or ""))
        except Exception as exc:                            # noqa: BLE001
            cost = (time.time() - t0) * 1000
            ok = False
            print(" [失败] {:<10} {:>7.0f}ms  {}: {}".format(
                name, cost, type(exc).__name__, exc))

    check("opencv", lambda: "cv2 {}".format(cv2.__version__))
    check("numpy", lambda: "numpy {}".format(np.__version__))
    check("mediapipe", lambda: "mediapipe {}".format(mp.__version__))
    check("模型文件", lambda: "{} ({} 字节)".format(
        core.MODEL_PATH, os.path.getsize(core.MODEL_PATH)))

    def load_model():
        lm = core.create_landmarker()
        if lm is None:
            raise RuntimeError("create_landmarker() 返回 None")
        try:
            lm.close()
        except Exception:                                   # noqa: BLE001
            pass
        return "HandLandmarker 创建成功"

    check("模型加载", load_model)

    def check_ble():
        try:
            from bleak import BleakScanner  # noqa: F401
        except Exception as exc:                            # noqa: BLE001
            return "不可用（{}）- 程序会退化为仅摄像头".format(type(exc).__name__)
        return "bleak 可用"

    check("蓝牙 BLE", check_ble)

    def check_db():
        path = auth_db.init_db(os.path.join(core.LOG_DIR, "wristguard.db"))
        return path

    check("账户数据库", check_db)

    print("=" * 58)
    print(" 结论：" + ("全部通过" if ok else "存在失败项，请检查上面的 [失败] 行"))
    print("=" * 58)
    return 0 if ok else 1


def main():
    _setup_console_encoding()
    parser = argparse.ArgumentParser(description="WristGuard 桌面客户端")
    parser.add_argument("--port", type=int, default=None, help="服务端口（默认自动探测）")
    parser.add_argument("--no-browser", action="store_true", help="不自动打开浏览器")
    parser.add_argument("--selftest", action="store_true",
                        help="仅做运行时自检（依赖与模型加载），不启动服务")
    parser.add_argument("--lan", action="store_true",
                        help="局域网模式：绑定 0.0.0.0 并广播，供同网设备发现")
    parser.add_argument("--host", default="127.0.0.1", help="监听地址（默认仅本机）")
    parser.add_argument("--pair-code", default=None,
                        help="局域网配对码（省略则自动生成 6 位）")
    parser.add_argument("--server-name", default=None, help="局域网显示的主机名")
    parser.add_argument("--host-only", action="store_true",
                        help="仅作为局域网主机运行（无界面、无采集），供管理端内置")
    args = parser.parse_args()

    if args.host_only:
        args.lan = True
        args.no_browser = True

    if args.selftest:
        sys.exit(_selftest())

    port = args.port or pick_port()
    if port is None:
        print("错误：8765 起的端口均被占用，请用 --port 指定其他端口。")
        sys.exit(1)

    host = "0.0.0.0" if args.lan else args.host
    lan_state = None
    beacon = None
    if host != "127.0.0.1":
        name = args.server_name or socket.gethostname() or "WristGuard"
        pair_code = args.pair_code if args.pair_code is not None \
            else lan_service.make_pair_code()
        lan_state = lan_service.LanState(name, port, pair_code)
        beacon = lan_service.Beacon(port, name, lan_state.pair_required,
                                    auto_fn=lambda: lan_state.auto_pair)

    if args.host_only and lan_state is not None:
        info = {"port": port, "pair_code": lan_state.pair_code,
                "name": lan_state.name, "lan_ip": lan_service.get_lan_ip(),
                "pid": os.getpid()}
        try:
            os.makedirs(core.LOG_DIR, exist_ok=True)
            with open(os.path.join(core.LOG_DIR, "host_info.json"), "w",
                      encoding="utf-8") as f:
                json.dump(info, f, ensure_ascii=False)
        except Exception:                                  # noqa: BLE001
            pass
        print("HOST_INFO " + json.dumps(info, ensure_ascii=False))

    engine = MonitorEngine()
    server = build_server(port, engine, host=host, lan_state=lan_state)
    if not args.host_only:
        try:
            remote_sync.start_if_configured()
        except Exception:                                  # noqa: BLE001
            pass
    url = "http://127.0.0.1:{}/".format(port)

    print("=" * 58)
    print(" 智能手环 + 桌面视觉 · 腱鞘炎预防与治疗系统（桌面客户端）")
    print(" 服务地址  : {}".format(url))
    if lan_state is not None:
        lan_ip = lan_service.get_lan_ip()
        print(" 局域网地址: http://{}:{}/".format(lan_ip, port))
        print(" 主机名称  : {}".format(lan_state.name))
        print(" 配对码    : {}（其他设备首次连接需输入）".format(lan_state.pair_code)
              if lan_state.pair_required else " 配对码    : 未启用")
        print(" 发现广播  : UDP {}".format(lan_service.BEACON_PORT))
    else:
        print(" 局域网    : 未开启（加 --lan 可让同网设备连接）")
    print(" 模型文件  : {}".format("已就绪" if os.path.exists(core.MODEL_PATH)
                                  else "缺失！请把 hand_landmarker.task 放回项目目录"))
    print(" 提醒阈值  : 默认 {} 分钟（界面可选 10/20/30）".format(
        core.DEFAULT_ALERT_TIME_MIN))
    print(" 停止服务  : 关闭本窗口，或在界面停止监测")
    print("=" * 58)

    if beacon is not None:
        beacon.start()

    if not args.no_browser:
        threading.Timer(1.2, webbrowser.open, (url,)).start()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n正在退出…")
    finally:
        if beacon is not None:
            beacon.stop()
        if engine.running:
            engine.stop()
        server.server_close()
        print("客户端已退出。")


if __name__ == "__main__":
    main()
