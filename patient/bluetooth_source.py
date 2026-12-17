# -*- coding: utf-8 -*-
"""
蓝牙护腕数据源（硬件姿态）与摄像头数据的融合。

接入策略：
  - 真实 BLE：用 bleak 订阅通知（特征 beb5483e-...），后台线程收字节流；
  - 固件帧支持 v1 56 字节与 v2 64 字节（硬件 hardware/ 固件当前发 64 字节，
    多了 roll/pitch，jointDeg 偏移不变，CRC 仍覆盖第 1~54 字节）；
  - 融合（fuse_detections）：硬件在线（GATT 已连接且 2 秒内有新有效帧）时，
    与摄像头角度加权融合：fused = α·hw + (1-α)·cam（α = FUSION_ALPHA_HW，默认 0.8）；
    摄像头看不到该手时取硬件角度；硬件未连接/超时失联则回退为纯摄像头角度。

================================================================================
协议帧格式（v1 = 56 字节 / v2 = 64 字节，小端）：
    [0]      = 0xAA                    同步头
    [1..16]  = q0   : 4 × float32 LE  -> 近端(参考)传感器姿态四元数 (x,y,z,w)
    [17..32] = q1   : 4 × float32 LE  -> 远端(关节)传感器姿态四元数 (x,y,z,w)
    [33..48] = qJoint: 4 × float32 LE -> 关节相对姿态(已扣中立姿态)
    [49..52] = jointDeg: float32 LE   -> 关节角(度，屈曲为正、背伸为负)
    [53..54] = frame counter (uint16 LE, 每帧 +1)
    v1: [55] = CRC8；v2: [55..62] = roll/pitch(未纳入 CRC)，[63] = CRC8
    CRC8 = sum(byte[1..54]) & 0xFF（不含头；v1/v2 同一算法、不同存放位置）
注：jointDeg 已扣中立姿态，取绝对值后作为偏离中性的角度(度)使用。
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

# 融合权重：硬件在线且摄像头也可用时，硬件角度占 80%、摄像头占 20%
FUSION_ALPHA_HW = 0.8

# 协议帧参数：v1=56 字节，v2=64 字节（当前硬件固件输出 v2）
FRAME_HEADER = 0xAA
FRAME_LEN_V1 = 56
FRAME_LEN_V2 = 64
FRAME_LEN = FRAME_LEN_V2           # 默认按最新固件 v2 帧长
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


def parse_frame_full(raw: bytes, side: str = WRISTBAND_SIDE) -> Optional[dict]:
    """解析完整帧（v1 56B / v2 64B）→ dict（含 q0/q1 四元数、jointDeg、计数等）。

    返回 None：长度不符、CRC 失败、含非有限值。
    首字节不是同步头（明显不同步）时抛 BluetoothFrameError。
    四元数按协议顺序 (x, y, z, w) 原样返回，调用方转 Quaternion 时注意顺序。
    """
    if len(raw) not in (FRAME_LEN_V1, FRAME_LEN_V2):
        return None
    if raw[0] != FRAME_HEADER:
        raise BluetoothFrameError("同步头缺失 (期望 0xAA)")
    # CRC8：第 1~54 字节之和 mod 256；v1 存在 [55]，v2 存在 [63]
    if (sum(raw[CRC_RANGE]) & 0xFF) != raw[len(raw) - 1]:
        return None
    q0 = struct.unpack_from("<4f", raw, 1)     # 近端(前臂) x,y,z,w
    q1 = struct.unpack_from("<4f", raw, 17)    # 远端(手背) x,y,z,w
    qj = struct.unpack_from("<4f", raw, 33)
    joint_deg = struct.unpack_from("<f", raw, JOINT_DEG_OFF)[0]
    counter = struct.unpack_from("<H", raw, 53)[0]
    roll = pitch = 0.0
    if len(raw) == FRAME_LEN_V2:
        roll, pitch = struct.unpack_from("<2f", raw, 55)
    vals = list(q0) + list(q1) + list(qj) + [joint_deg, roll, pitch]
    if not all(math.isfinite(v) for v in vals):
        return None
    return {
        "side": side,
        "q0": q0, "q1": q1, "qJoint": qj,
        "joint_deg": float(joint_deg),
        "joint_deg_abs": abs(float(joint_deg) * ANGLE_RAW_SCALE) + ANGLE_RAW_OFFSET,
        "counter": int(counter),
        "roll": float(roll), "pitch": float(pitch),
        "is_v2": len(raw) == FRAME_LEN_V2,
    }


def parse_frame(raw: bytes, side: str = WRISTBAND_SIDE) -> Optional[Detection]:
    """兼容旧接口：解析为 (side, raw_angle) 或 None。"""
    f = parse_frame_full(raw, side)
    if f is None:
        return None
    return (side, f["joint_deg_abs"])


def fuse_detections(camera: List[Detection],
                    bt_latest: Dict[str, Tuple[float, float]],
                    now: float,
                    ttl: float = BT_FRESH_TTL,
                    alpha_hw: float = FUSION_ALPHA_HW):
    """
    融合摄像头检测与硬件（蓝牙护腕）姿态，返回 (detections, meta)。

    融合规则（逐手、逐帧）：
      - 硬件读数需“新鲜”（now - ts <= ttl）才参与，否则视为硬件未连接/失联；
      - 硬件在线 + 摄像头可见：fused = α·hw + (1-α)·cam，α = alpha_hw（默认 0.8），
        source = "fusion"（硬件精度高、摄像头提供视觉锚点与平滑）；
      - 硬件在线 + 摄像头没看到该手：fused = hw，source = "hardware"；
      - 硬件不在线 + 摄像头可见：fused = cam，source = "camera"（回退纯摄像头）；
      - 两侧都没有：不产生该手结果。

    meta: side -> {
        "source": "fusion" | "hardware" | "camera",
        "angle": 融合后角度, "camera_angle": 摄像头角度或 None,
        "hardware_angle": 硬件角度或 None, "alpha_hw": 实际硬件权重,
    }
    调用方据 meta 在界面/报告/CSV 中标注数据来源。
    """
    cam_map: Dict[str, float] = {}
    for side, angle in camera:
        cam_map[side] = float(angle)

    hw_map: Dict[str, float] = {}
    for side, (angle, ts) in (bt_latest or {}).items():
        if now - ts <= ttl:
            hw_map[side] = float(angle)

    detections: List[Detection] = []
    meta: Dict[str, dict] = {}

    for side in sorted(set(cam_map) | set(hw_map)):
        cam = cam_map.get(side)
        hw = hw_map.get(side)
        if hw is not None and cam is not None:
            a = max(0.0, min(1.0, float(alpha_hw)))
            fused = a * hw + (1.0 - a) * cam
            src = "fusion"
            used_alpha = a
        elif hw is not None:
            fused = hw
            src = "hardware"
            used_alpha = 1.0
        else:
            fused = cam
            src = "camera"
            used_alpha = 0.0
        detections.append((side, fused))
        meta[side] = {
            "source": src,
            "angle": fused,
            "camera_angle": cam,
            "hardware_angle": hw,
            "alpha_hw": used_alpha,
        }
    return detections, meta


def merge_detections(camera: List[Detection],
                     bt_latest: Dict[str, Tuple[float, float]],
                     now: float,
                     ttl: float = BT_FRESH_TTL) -> List[Detection]:
    """兼容旧调用：只返回融合后的 [(side, angle)]，等价于 fuse_detections()[0]。"""
    detections, _meta = fuse_detections(camera, bt_latest, now, ttl)
    return detections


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
        # 可选：完整帧回调（含 q0/q1），供腕关节运动学算法使用
        self.on_imu_frame = None

    # ---- 帧同步：在缓冲里按 0xAA 头 + CRC 校验切出完整帧 ----
    def _extract_frames(self) -> List[bytes]:
        """在字节流里按 0xAA 头 + CRC 切帧，同时兼容 v1(56B) 与 v2(64B)。"""
        frames: List[bytes] = []
        buf = self._buf
        i = 0
        n = len(buf)
        while i < n:
            if buf[i] != FRAME_HEADER:
                i += 1
                continue
            rest = n - i
            if rest < FRAME_LEN_V1:
                break  # 连最短一帧都不够，等更多数据
            matched = None
            # 先试 v2(64B)，再试 v1(56B)：CRC 只覆盖 1~54 字节，放在帧尾
            for flen in (FRAME_LEN_V2, FRAME_LEN_V1):
                if rest < flen:
                    continue
                candidate = bytes(buf[i:i + flen])
                if (sum(candidate[CRC_RANGE]) & 0xFF) == candidate[flen - 1]:
                    matched = candidate
                    break
            if matched is not None:
                frames.append(matched)
                i += len(matched)
            elif rest < FRAME_LEN_V2:
                break  # 56~63 字节且 56B 校验失败：可能是 v2 还没收全，等下一包
            else:
                i += 1  # 假同步头，跳过继续找
        self._buf = buf[i:]
        return frames

    def _on_data(self, _sender, data: bytes):
        self._buf += data
        for frame in self._extract_frames():
            now = time.time()
            try:
                full = parse_frame_full(frame, self.side)
            except BluetoothFrameError:
                continue
            if full is None:
                continue
            self.out_queue.put((full["side"], full["joint_deg_abs"], now))
            cb = self.on_imu_frame
            if cb is not None:
                full = dict(full)
                full["timestamp"] = now
                try:
                    cb(full)
                except Exception:                          # noqa: BLE001
                    pass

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
