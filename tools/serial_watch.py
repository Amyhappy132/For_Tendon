#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
serial_watch.py —— 抓一段 ESP32 串口日志，供主控/人工判断姿态是否正常。

用法：
  python tools/serial_watch.py            # COM3，8 秒
  python tools/serial_watch.py COM3 15    # 指定端口和时长

为什么单独写一个脚本：
  PlatformIO 的 monitor 是交互式的，自动化里不好用；这里用 pyserial 读固定时长，
  退出时自动关端口，不会像 monitor 那样把 COM 口一直占住（占住会导致下次烧录
  "Access is denied"）。
"""

import sys
import time

import serial


def main():
    port = sys.argv[1] if len(sys.argv) > 1 else "COM3"
    secs = float(sys.argv[2]) if len(sys.argv) > 2 else 8.0
    baud = 115200

    s = serial.Serial(port, baud, timeout=0.3)
    # ESP32-C3 的 USB-CDC 在复位后会重新枚举，先等它把启动信息吐完
    time.sleep(2.5)
    s.reset_input_buffer()

    buf = b""
    t0 = time.time()
    while time.time() - t0 < secs:
        buf += s.read(4096)
    s.close()

    txt = buf.decode("utf-8", "replace")
    lines = [ln for ln in txt.splitlines() if ln.strip()]
    print(f"--- {port} 共 {len(lines)} 行 / {secs:.0f}s ---")
    for ln in lines:
        print(ln)


if __name__ == "__main__":
    main()
