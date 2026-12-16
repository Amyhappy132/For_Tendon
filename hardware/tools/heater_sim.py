#!/usr/bin/env python3
"""
加热模块参数检查器（无需额外依赖，纯标准库）。

用途：
  1) 算给定 NTC 参数下，各温度对应的分压电压 / ADC 码 / 分辨率，
     确认你的分压电阻选得合理、目标温度落在 ADC 的可用区间内；
  2) 用一阶热模型跑一遍固件里的同一套 PID，看默认参数会不会振荡、多久到位。

参数全部从 include/HeaterConfig.h 里抄过来，改这里等于改固件，方便先试后填。

用法：  python tools/heater_sim.py
"""

import math

# ── 与 HeaterConfig.h 保持一致（改固件参数后同步改这里）──────────────
# 注意：NTC 还没装，下面的 R0 是「按最常见 10k/B3950 填的待实测值」，
# 不是实测结果（2026-11-25 之前的 410mV→1.42kΩ 是悬空引脚的假读数，已作废）。
NTC_R0 = 10000.0
NTC_T0_C = 25.0
NTC_B = 3950.0
R_SERIES = 10000.0
VCC = 3.300
ADC_BITS = 12
ADC_OVERSAMPLE = 16
NTC_ON_LOW_SIDE = True
SENSOR_MV_MIN = 40      # 与 HeaterConfig.h 的传感器合理性下限一致
SENSOR_MV_MAX = 3150

TARGET = 40.0
MAX_DUTY = 1.0
KP, KI, KD = 1.2, 0.03, 0.0
I_LIMIT = 0.8
I_BAND = 8.0
DEADBAND = 0.5
PERIOD = 0.1

# 热模型（用于验证控制参数，不代表你的真实模块）
HEATER_WATTS = 5.0      # 5V 加热片额定功率
RTH = 10.0              # 热阻 °C/W（贴住物体、有保温时更小）
C_TH = 20.0             # 热容 J/K
T_AMB = 25.0

# ── NTC 计算 ────────────────────────────────────────────────────────
def ntc_resistance(t_c: float) -> float:
    t = t_c + 273.15
    return NTC_R0 * math.exp(NTC_B * (1.0 / t - 1.0 / (NTC_T0_C + 273.15)))

def divider_mv(t_c: float) -> float:
    r = ntc_resistance(t_c)
    v = VCC * r / (R_SERIES + r) if NTC_ON_LOW_SIDE else VCC * R_SERIES / (R_SERIES + r)
    return v * 1000.0

def temp_from_mv(mv: float) -> float:
    v = mv / 1000.0
    if v <= 0.02 or v >= VCC - 0.02:
        return float("nan")
    r = R_SERIES * v / (VCC - v) if NTC_ON_LOW_SIDE else R_SERIES * (VCC - v) / v
    inv_t = 1.0 / (NTC_T0_C + 273.15) + math.log(r / NTC_R0) / NTC_B
    return 1.0 / inv_t - 273.15

def report_ntc():
    print("=" * 78)
    print("1) NTC 分压表（确认目标温度附近 ADC 有足够分辨率）")
    print("=" * 78)
    print(f"{'温度°C':>7} {'R_ntc':>9} {'电压mV':>8} {'ADC码':>6} {'灵敏度mV/°C':>12} {'是否在安全区间':>12}")
    codes = []
    for t in range(-10, 101, 5):
        mv = divider_mv(t)
        code = int(mv / VCC / 1000.0 * (1 << ADC_BITS))
        d_mv = (divider_mv(t + 0.5) - divider_mv(t - 0.5))
        ok = "是" if SENSOR_MV_MIN <= mv <= SENSOR_MV_MAX else "⚠ 超范围"
        print(f"{t:>7} {ntc_resistance(t):>9.0f} {mv:>8.1f} {code:>6} {d_mv:>12.1f} {ok:>12}")
        codes.append(code)

    # 目标温度附近的实际分辨率
    mv_lo, mv_hi = divider_mv(TARGET - 0.5), divider_mv(TARGET + 0.5)
    lsb_mv = VCC * 1000.0 / (1 << ADC_BITS)
    deg_per_lsb = 1.0 / abs(mv_hi - mv_lo) if mv_hi != mv_lo else 0
    noise_mv = 10.0   # ESP32-C3 ADC 实际噪声量级
    print()
    print(f"目标 {TARGET:.1f}°C 附近：1 LSB = {lsb_mv:.2f} mV ≈ {deg_per_lsb:.3f} °C")
    print(f"ADC 噪声按 {noise_mv:.0f} mV 估计 ≈ {noise_mv * deg_per_lsb:.2f} °C"
          f"（{ADC_OVERSAMPLE} 次平均后 ≈ {noise_mv * deg_per_lsb / math.sqrt(ADC_OVERSAMPLE):.2f} °C）")
    print(f"→ 温度死区 {DEADBAND}°C {'合理' if noise_mv * deg_per_lsb / math.sqrt(ADC_OVERSAMPLE) < DEADBAND else '偏小，建议加大 DEADBAND'}")

def simulate(target=TARGET, minutes=12, kp=KP, ki=KI, kd=KD, i_limit=I_LIMIT,
             condition_integrate=True, verbose=True):
    t = T_AMB
    integral = 0.0
    duty = 0.0
    dt = PERIOD
    log = []
    next_log = 0.0
    peak = t
    for step in range(int(minutes * 60 / dt)):
        err = target - t
        if abs(err) < DEADBAND:
            err = 0.0

        # 条件积分：输出已经顶到上限且误差还指向同一方向时，不要再积分。
        # 否则升温段的积分会一路堆到限幅，到目标后要靠反向误差慢慢卸载，
        # 表现为"到了目标还继续爬"（积分饱和 / windup）。
        if abs(err) < I_BAND:
            allow = True
            if condition_integrate:
                if err > 0 and duty >= MAX_DUTY - 1e-6:
                    allow = False
                if err < 0 and duty <= 1e-6:
                    allow = False
            if allow:
                integral += err * dt
                if ki > 0:
                    i_max = i_limit / ki
                    integral = max(-i_max, min(i_max, integral))

        out = kp * err + ki * integral
        out = max(0.0, min(MAX_DUTY, out))
        duty = out

        power = duty * HEATER_WATTS
        t += (power - (t - T_AMB) / RTH) * dt / C_TH
        peak = max(peak, t)

        ts = step * dt
        if ts >= next_log:
            log.append((ts, t, duty, integral))
            next_log += 30.0

    final = log[-1][1] if log else t
    settle = None
    for (ts, temp, d, integ) in log:
        if abs(temp - target) <= 0.5:
            settle = ts
            break
    overshoot = peak - target

    if verbose:
        print()
        print("=" * 78)
        print("2) PID 阶跃响应（一阶热模型，仅供整定参考）")
        print("=" * 78)
        print(f"模型：{HEATER_WATTS:.1f}W 加热片，热阻 {RTH:.0f}°C/W，热容 {C_TH:.0f}J/K，"
              f"环境 {T_AMB:.0f}°C")
        print(f"PID：Kp={kp} Ki={ki} Kd={kd} I_limit={i_limit}  目标 {target:.1f}°C  "
              f"死区 ±{DEADBAND}°C  条件积分={'开' if condition_integrate else '关'}")
        print()
        print(f"{'时间s':>6} {'温度°C':>8} {'占空比':>8} {'积分项':>10}")
        for (ts, temp, d, integ) in log:
            print(f"{ts:>6.0f} {temp:>8.2f} {d*100:>7.1f}% {integ:>10.2f}")

    return dict(final=final, peak=peak, overshoot=overshoot, settle=settle)


def sweep():
    print()
    print("=" * 78)
    print("3) 参数扫描（条件积分开启，看哪组既不过冲又不太慢）")
    print("=" * 78)
    print(f"{'Kp':>5} {'Ki':>6} {'I_lim':>6} {'过冲°C':>8} {'12min末温':>9} {'到位s':>7}")
    for kp in (1.2, 2.0, 3.0):
        for ki in (0.03, 0.05, 0.08):
            for ilim in (0.2, 0.35):
                r = simulate(kp=kp, ki=ki, i_limit=ilim, verbose=False)
                settle = f"{r['settle']:.0f}" if r["settle"] is not None else ">720"
                print(f"{kp:>5} {ki:>6} {ilim:>6} {r['overshoot']:>8.2f} "
                      f"{r['final']:>9.2f} {settle:>7}")


if __name__ == "__main__":
    report_ntc()
    r = simulate()
    print()
    print(f"最高温度 {r['peak']:.2f}°C，过冲 {r['overshoot']:.2f}°C，"
          f"末温 {r['final']:.2f}°C，稳态误差 {TARGET - r['final']:+.2f}°C")
    if r["settle"] is not None:
        print(f"首次进入 ±0.5°C 的时间：{r['settle']:.0f}s")
    else:
        print("12 分钟内未进入 ±0.5°C")
    if r["overshoot"] > 3.0:
        print("⚠ 过冲偏大：把 PID_KP 调小 20~30%，或先只调 Kp 到刚要振荡再减半")
    sweep()
