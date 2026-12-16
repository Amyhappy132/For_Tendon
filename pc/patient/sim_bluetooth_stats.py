# -*- coding: utf-8 -*-
"""
蓝牙帧 -> 数据统计模块 整链路仿真（无需真实设备 / 无需 bleak / 无需摄像头）。

验证：
  1) parse_frame：合法帧解析正确、CRC 错误返回 None、长度错误返回 None、
     同步头缺失抛异常、负值角度取绝对值。
  2) 帧同步：缓冲里嵌有伪 0xAA 头时仍能切出真实帧。
  3) 全链路：蓝牙角度(35°, 高风险) 持续喂入 SessionMonitor，验证
     累计高风险时长增长、风险判定为 HIGH、到达阈值触发休息提醒、CSV 落盘。
"""

import math
import os
import struct
import tempfile

import bluetooth_source as bt
from smart_wrist_monitor import SessionMonitor, merge_detections, WRISTBAND_SIDE


def build_frame(joint_deg, counter=0, *, corrupt_crc=False, qvals=None):
    """构造一帧合法 56 字节协议帧。"""
    buf = bytearray(56)
    buf[0] = bt.FRAME_HEADER
    if qvals is None:
        qvals = [0.0] * 12  # 3 个四元数 × 4
    off = 1
    for v in qvals:
        struct.pack_into("<f", buf, off, v)
        off += 4
    struct.pack_into("<f", buf, bt.JOINT_DEG_OFF, float(joint_deg))
    struct.pack_into("<H", buf, 53, counter)
    crc = sum(buf[bt.CRC_RANGE]) & 0xFF
    if corrupt_crc:
        crc ^= 0xFF
    buf[55] = crc
    return bytes(buf)


def test_parse_frame():
    # 合法帧：jointDeg=35 -> (side, 35.0)
    f = build_frame(35.0, counter=7)
    det = bt.parse_frame(f)
    assert det is not None, "合法帧应解析成功"
    assert det[0] == WRISTBAND_SIDE, "side 应为 WRISTBAND_SIDE"
    assert abs(det[1] - 35.0) < 1e-6, "角度应等于 35.0"

    # 负值角度取绝对值
    f2 = build_frame(-40.0)
    assert abs(bt.parse_frame(f2)[1] - 40.0) < 1e-6, "负值应取绝对值"

    # CRC 错误 -> None
    assert bt.parse_frame(build_frame(35.0, corrupt_crc=True)) is None, "CRC 错误应返回 None"

    # 长度错误 -> None
    assert bt.parse_frame(f[:-1]) is None, "长度不足应返回 None"
    assert bt.parse_frame(f + b"\x00") is None, "长度超出应返回 None"

    # 同步头缺失 -> 抛异常
    bad = bytearray(f); bad[0] = 0xAB
    try:
        bt.parse_frame(bytes(bad))
        raise AssertionError("同步头缺失应抛 BluetoothFrameError")
    except bt.BluetoothFrameError:
        pass
    print("[PASS] parse_frame 各项校验")


def test_frame_sync():
    # 构造一帧，再在前方塞一个含 0xAA 的“伪头部”噪声（用浮点数据制造 0xAA 字节）
    real = build_frame(22.0)
    noise = struct.pack("<f", 1.337)  # 某些浮点的字节里可能含 0xAA
    # 人为保证噪声里有一个 0xAA 开头以测试跳过（构造一个 0xAA 开头的假帧残片）
    fake_head = b"\xAA" + bytes(40) + b"\x00"  # 故意 0xAA 开头但 CRC 不对
    stream = fake_head + real
    src = bt.BleakWristband.__new__(bt.BleakWristband)  # 不启动线程，仅测切帧
    src._buf = bytearray()
    src._buf += stream
    frames = src._extract_frames()
    assert len(frames) == 1, "应只切出 1 个真实帧，实际 {}".format(len(frames))
    assert abs(bt.parse_frame(frames[0])[1] - 22.0) < 1e-6, "切出的帧角度应为 22.0"
    print("[PASS] 帧同步（含伪 0xAA 头）正确切帧")


def test_full_pipeline():
    tmp = tempfile.mkdtemp(prefix="wristguard_sim_")
    mon = SessionMonitor(alert_minutes=1)  # 1 分钟阈值，便于触发提醒
    mon.open_log(directory=tmp)

    now = 1000.0
    alert_triggered = False
    for i in range(140):  # 140 × 0.5s = 70s > 60s 阈值
        now += 0.5
        # 模拟蓝牙每帧送达，覆盖 Right 侧
        bt_latest = {WRISTBAND_SIDE: (35.0, now)}
        detections = merge_detections([], bt_latest, now, bt.BT_FRESH_TTL)
        for _ in mon.update(detections, now):
            alert_triggered = True

    # 注：达到阈值后 SessionMonitor 会清零累计时长（重新开始计时周期），
    # 故用“最长连续高风险”和“提醒次数”来证明链路正确。
    t = mon.hands[WRISTBAND_SIDE]
    assert t.longest_high >= 60.0, "最长连续高风险应达到 60s（证明持续高危）"
    assert t.high_seconds > 0.0, "清零后应有新的累计（证明持续计入）"
    assert t.risk == "HIGH", "35° 应判为 HIGH"
    assert alert_triggered and mon.rest_alert_count >= 1, "应触发至少一次休息提醒"

    mon.close_log()
    # 检查 CSV 是否落盘且含 35.0
    csv_path = mon.csv_path
    assert csv_path and os.path.exists(csv_path), "CSV 应已生成"
    with open(csv_path, "r", encoding="utf-8-sig") as fh:
        content = fh.read()
    assert "35.0" in content, "CSV 应包含角度 35.0"
    assert "HIGH" in content, "CSV 应包含 HIGH 风险等级"
    print("[PASS] 全链路：帧->角度->统计->高风险累计->休息提醒->CSV 落盘")
    print("       累计高风险 {:.1f}s，休息提醒 {} 次".format(
        mon.hands[WRISTBAND_SIDE].high_seconds, mon.rest_alert_count))


if __name__ == "__main__":
    test_parse_frame()
    test_frame_sync()
    test_full_pipeline()
    print("\nALL_SIM_TESTS_OK")
