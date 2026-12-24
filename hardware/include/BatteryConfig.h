#pragma once
#include <Arduino.h>

// ============================================================
// 电池电压采样配置（默认关闭：未接分压电路时 ABCF[13] 保持 255=未知）
//
// 必须测 LDO 之前的 VBAT，不能测 3V3 轨：3V3 被稳压后恒定 3.3V，
// 无论电池还剩多少电，ADC 读数几乎不变。
//
// 典型接法（单节 3.7V LiPo）：
//   VBAT ──[ R_TOP 100k ]──┬── BATTERY_ADC_PIN (GPIO0 或 GPIO1)
//                          │
//                        [ R_BOT 100k ]
//                          │
//   BATTERY_GATE_PIN ── NMOS ── GND   （可选，采样时才接通，避免持续耗电）
//
// 分压比 = (R_TOP + R_BOT) / R_BOT；100k/100k = 2.0，
// 4.2V 满电时 ADC 端 2.1V，在 ESP32-C3 11dB 衰减量程（约 0~3.3V）内。
//
// 引脚选择：ESP32-C3 的 ADC1 只有 GPIO0~4；当前 GPIO3=振动、GPIO4=NTC，
// 可用 GPIO0 / GPIO1（USB-CDC 已接管日志串口，UART0 脚空闲）。
// GPIO2 是 strapping 脚，上电电平会影响启动模式，分压电阻可能拉低它，慎用。
// ============================================================
static constexpr int8_t   BATTERY_ADC_PIN        = -1;     // 接好分压后改成 0 或 1
static constexpr int8_t   BATTERY_GATE_PIN       = -1;     // 用了门控 MOS 就填对应 GPIO，否则 -1
static constexpr float    BATTERY_DIVIDER_RATIO  = 2.0f;   // (R_TOP + R_BOT) / R_BOT
static constexpr uint16_t BATTERY_ADC_VREF_MV    = 3300;   // 实测 3V3 轨电压可微调
static constexpr uint8_t  BATTERY_SAMPLES        = 8;
static constexpr float    BATTERY_ALPHA          = 0.30f;  // 一阶低通系数
static constexpr int      BATTERY_LOW_PERCENT    = 20;     // 低于此值发一次低电事件（事件码 8）
