# -*- coding: utf-8 -*-
"""
蓝牙护腕数据源（与摄像头并行）：协议帧解析 + 真实 BLE 连接。

接入策略（已与用户确认）：
  - 与摄像头并行：护腕戴的那只手以蓝牙角度为准；另一只手仍由摄像头（视觉）判定。
  - 真实 BLE：用 bleak 订阅通知，后台线程收字节流。
  - 帧里是需换算的数据，本模块解析成 (side, raw_angle) 后，由主程序喂给
    SessionMonitor.update()，统计 / CSV / 汇总 / 休息提醒全部复用。

================================================================================
协议帧格式（56 字节，MTU=64 可整帧发送）：
    [0]      = 0xAA                    同步头
    [1..16]  = q0   : 4 × float32 LE  -> 近端(参考)传感器姿态四元数 (x,y,z,w)
    [17..32] = q1   : 4 × float32 LE  -> 远端(关节)传感器姿态四元数 (x,y,z,w)
    [33..48] = qJoint: 4 × float32 LE -> 关节相对姿态(已扣中立姿态)= qRel·conj(qCal)
    [49..52] = jointDeg: float32 LE   -> 关节角(度)= qJoint 的主旋转角
    [53..54] = frame counter (uint16 LE, 每帧 +1)
    [55]     = CRC8 = 第 1~54 字节之和 mod 256（不含头）
注：jointDeg 已扣中立姿态，直接作为偏离中性的角度(度)使用，无需再算四元数。
================================================================================
"""

import math
import queue
import struct
import threading
import time
from typing import Dict, List, Optional, Tuple

# ==================== 可配置常量（按你的设备填写） ====================
WRISTBAND_NAME_HINT = None          # 设备名包含此串即连接；留 None 则按 SERVICE_UUID 自动匹配
WRISTBAND_ADDRESS = None            # 也可直接指定 MAC / BLE 地址，优先于名称匹配
NOTIFY_SERVICE_UUID = "4fafc201-1fb5-459e-8fcc-c5c9c331914b"   # 护腕 GATT 服务 UUID
NOTIFY_CHAR_UUID = "beb5483e-36e1-4688-b7f5-ea07361b26a8"      # 通知特征值 UUID
BLE_SCAN_TIMEOUT = 5.0              # 扫描超时（秒）

# 护腕戴在哪只手（画面侧）。本协议帧不带左右手标志，由佩戴侧决定。
# 视觉判定来自另一只手。
WRISTBAND_SIDE = "Right"            # "Left" / "Right"

# 蓝牙读数“新鲜度”窗口：超过此秒数未收到新帧，则视为该侧失联（交回摄像头 / 标记离开）
BT_FRESH_TTL = 2.0

# 可选角度校准（一般无需改动）：最终角度 = abs(jointDeg * SCALE) + OFFSET
ANGLE_RAW_OFFSET = 0.0
ANGLE_RAW_SCALE = 1.0

# 协议帧定长参数
FRAME_HEADER = 0xAA
FRAME_LEN = 56
CRC_RANGE = slice(1, 55)            # 参与 CRC 的字节范围（第 1~54 字节）
JOINT_DEG_OFF = 49                  # jointDeg(float32 LE) 起始偏移

Detection = Tuple[str, float]       # (side, raw_angle)


def classify_bt_error(exc) -> str:
    """把 bleak 的异常归类为可展示的状态码，便于界面给出明确提示。"""
    msg = str(exc).lower()
    if "powered on" in msg or "powered_off" in msg or "radio" in msg \
            or "not available" in msg or "bluetooth is off" in msg:
        return "bt_off"
    if "not found" in msg or "no device" in msg:
        return "not_found"
    return "error"


class BluetoothFrameError(ValueError):
    """字节流明显损坏 / 不同步时抛出，调用方会丢弃该帧。"""


def parse_frame(raw: bytes, side: str = WRISTBAND_SIDE) -> Optional[Detection]:
    """
    解析一帧蓝牙字节流 -> (side, raw_angle) 或 None。

    参数 side：该帧对应的佩戴侧（画面侧），由调用方按用户选择传入，
    协议帧本身不带左右手标志。

    返回 None 的情况：长度不符、CRC 校验失败、角度非有限值——
    调用方会直接忽略 None，不进统计。
    首字节不是同步头（明显不同步）时抛 BluetoothFrameError。
    """
    if len(raw) != FRAME_LEN:
        return None
    if raw[0] != FRAME_HEADER:
        raise BluetoothFrameError("同步头缺失 (期望 0xAA)")
    # CRC8：第 1~54 字节之和 mod 256
    if (sum(raw[CRC_RANGE]) & 0xFF) != raw[55]:
        return None
    joint_deg = struct.unpack_from("<f", raw, JOINT_DEG_OFF)[0]
    if not math.isfinite(joint_deg):
        return None
    angle = abs(float(joint_deg) * ANGLE_RAW_SCALE) + ANGLE_RAW_OFFSET
    return (side, angle)


def merge_detections(camera: List[Detection],
                     bt_latest: Dict[str, Tuple[float, float]],
                     now: float,
                     ttl: float = BT_FRESH_TTL) -> List[Detection]:
    """
    合并摄像头与蓝牙的检测结果。

    规则：
      - 摄像头结果先入表（side -> angle）；
      - 对蓝牙侧“新鲜”的读数（now - ts <= ttl）覆盖对应 side 的角度；
      - 返回 list[(side, angle)] 供 SessionMonitor.update 使用。
    """
    merged: Dict[str, float] = {}
    for side, angle in camera:
        merged[side] = angle
    for side, (angle, ts) in bt_latest.items():
        if now - ts <= ttl:
            merged[side] = angle
    return list(merged.items())


class BleakWristband:
    """后台线程跑 BLE，解析后的 (side, angle) 通过 queue 传给主循环。"""

    def __init__(self, out_queue: "queue.Queue", side: str = WRISTBAND_SIDE):
        self.out_queue = out_queue
        self.side = side
        self._buf = bytearray()
        self._stop = threading.Event()
        self._thread = None
        self.connected = False
        self.last_error = None
        # 连接状态机：idle / scanning / connected / not_found / bt_off / no_ble / error
        self.state = "idle"
        self.scan_started = None      # 扫描开始时刻（供界面显示进行中）
        self.device_name = None

    # ---- 帧同步：在缓冲里按 0xAA 头 + CRC 校验切出完整帧 ----
    def _extract_frames(self) -> List[bytes]:
        frames: List[bytes] = []
        buf = self._buf
        i = 0
        n = len(buf)
        while i < n:
            if buf[i] != FRAME_HEADER:
                i += 1
                continue
            if i + FRAME_LEN > n:
                break  # 末尾不足一帧，等更多数据
            candidate = bytes(buf[i:i + FRAME_LEN])
            # 用 CRC 校验确认是真实帧（浮点数据里可能碰巧出现 0xAA）
            if (sum(candidate[CRC_RANGE]) & 0xFF) == candidate[55]:
                frames.append(candidate)
                i += FRAME_LEN
            else:
                i += 1  # 假同步头，跳过继续找
        self._buf = buf[i:]
        return frames

    def _on_data(self, _sender, data: bytes):
        self._buf += data
        for frame in self._extract_frames():
            try:
                det = parse_frame(frame, self.side)
            except BluetoothFrameError:
                continue
            if det is not None:
                self.out_queue.put((det[0], det[1], time.time()))

    def start(self):
        self.state = "scanning"
        self.scan_started = time.time()
        self._thread = threading.Thread(target=self._run_thread, daemon=True)
        self._thread.start()

    def _run_thread(self):
        try:
            import asyncio
            asyncio.run(self._run())
        except Exception as e:  # 连接失败等：不致命，主程序继续用摄像头
            self.last_error = e
            self.state = classify_bt_error(e)
            print("[蓝牙] 后台连接失败，仅使用摄像头：", e)

    async def _run(self):
        from bleak import BleakScanner, BleakClient
        device = await self._find_device(BleakScanner)
        if device is None:
            self.state = "not_found"
            print("[蓝牙] 未找到护腕设备（请设置 WRISTBAND_NAME_HINT 或 "
                  "WRISTBAND_ADDRESS，并确认设备已开机 / 可被发现）。")
            return
        async with BleakClient(device) as client:
            self.connected = True
            self.state = "connected"
            self.device_name = getattr(device, "name", None) or device.address
            print("[蓝牙] 已连接：", self.device_name)
            await client.start_notify(NOTIFY_CHAR_UUID, self._on_data)
            while not self._stop.is_set():
                await asyncio.sleep(0.2)
            try:
                await client.stop_notify(NOTIFY_CHAR_UUID)
            except Exception:
                pass

    async def _find_device(self, BleakScanner):
        if WRISTBAND_ADDRESS:
            return await BleakScanner.find_device_by_address(
                WRISTBAND_ADDRESS, timeout=BLE_SCAN_TIMEOUT)
        # 扫描（带广播数据，便于按服务 UUID 匹配设备）
        try:
            scanned = await BleakScanner.discover(
                return_adv=True, timeout=BLE_SCAN_TIMEOUT)
        except TypeError:
            scanned = await BleakScanner.discover(timeout=BLE_SCAN_TIMEOUT)
        pairs = (list(scanned.items()) if isinstance(scanned, dict)
                 else [(d, None) for d in scanned])

        # 优先：设备名匹配
        if WRISTBAND_NAME_HINT:
            for device, _adv in pairs:
                if device.name and WRISTBAND_NAME_HINT in device.name:
                    return device
        # 其次：按广播中携带的服务 UUID 自动匹配（无需设备名）
        for device, adv in pairs:
            uuids = []
            if adv is not None:
                uuids = list(getattr(adv, "service_uuids", []) or [])
            if NOTIFY_SERVICE_UUID.lower() in [u.lower() for u in uuids]:
                return device
        if not WRISTBAND_NAME_HINT:
            print("[蓝牙] 未发现广播中包含服务 UUID {} 的设备；"
                  "可在 bluetooth_source.py 顶部设置 WRISTBAND_NAME_HINT 或 "
                  "WRISTBAND_ADDRESS 精准指定。".format(NOTIFY_SERVICE_UUID))
        return None

    def stop(self):
        self._stop.set()
        self.connected = False
        if self.state not in ("not_found", "bt_off", "no_ble", "error"):
            self.state = "idle"


# bleak 是否可用（主程序据此决定是否启用蓝牙源）
try:
    import bleak  # noqa: F401
    BLE_AVAILABLE = True
except Exception:  # noqa: BLE001
    BLE_AVAILABLE = False
