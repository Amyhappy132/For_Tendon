#pragma once
// ============================================================
// 加热模块参数（10kΩ NTC + 5V 加热片 + AO2300/AO3400 N-MOS 低边开关）
// ------------------------------------------------------------
// 这个文件是唯一需要你改的地方。改完直接 pio run -t upload 即可。
// 每一项都写了「怎么确定这个值」，不确定就先用默认值跑，看串口 [H] 行再调。
//
// 硬件接线（默认配置，NTC 在低侧）：
//
//        3V3 ──[ R_SERIES 10k ]──┬── GPIO4 (ADC)
//                                │
//                            [ NTC 10k ]
//                                │
//                               GND
//
//  加热片：5V ── 加热片 ── MOS 漏极(D) ；MOS 源极(S) ── GND ；栅极(G) ── GPIO5
//          （栅极串 100Ω~1kΩ，栅极对 GND 并 10k 下拉，防止上电瞬间误导通）
//
// ⚠️ 第一次上电前务必确认：NTC 已接好、MOS 栅极下拉电阻已装。
//    HEATER_ENABLE 默认 false，填 true 才会开始控温。
// ============================================================

#include <Arduino.h>

// ────────────────────────────────────────────────────────────
// 1. 引脚
// ────────────────────────────────────────────────────────────
static constexpr int8_t HEATER_PWM_PIN  = 5;    // MOS 栅极（PWM）
static constexpr int8_t NTC_ADC_PIN     = 4;    // NTC 分压中点（ESP32-C3 ADC1_CH4）
// 如果 NTC 分压由某个 GPIO 供电（采样时才通电，可完全消除自热）：
// 填那个 GPIO 号；不用就保持 -1（直接接 3V3）。
static constexpr int8_t NTC_POWER_PIN   = -1;

// MOS 是高电平导通（N 沟道低边）→ true。
// 若你改用 P 沟道高边开关（栅极拉低导通），改成 false。
static constexpr bool   HEATER_ACTIVE_HIGH = true;

// ────────────────────────────────────────────────────────────
// 2. NTC 参数（这几项按你手上那颗电阻的规格书填）
// ────────────────────────────────────────────────────────────
// ⚠ 实测标定（2026-11-25，当前这块板）：
//   上电后串口 [H] 读到 adc≈410mV，按 10k 分压反算 NTC = 1.42kΩ。
//   - 若按 10k 型号算 → 76.5°C（室温不可能这么高，说明参数不对）
//   - 若按 1k  型号算 → 17.3°C（合理室温）✅
//   所以默认按 1kΩ 型号。你消息里写的是 10000Ω，若确认手上确实是 10k，
//   把 NTC_R0_OHM 改成 10000.0f 即可（改完看 [H] 行温度是否变成室温）。
static constexpr float  NTC_R0_OHM      = 1000.0f;    // 25°C 时的标称阻值
static constexpr float  NTC_T0_C        = 25.0f;      // 标称温度
static constexpr float  NTC_B_VALUE     = 3950.0f;    // B 值：常见 3435 / 3950，看规格书

// 分压电阻阻值。
// 现在这块板是 10k。对 1k NTC 来说 10k 偏大：40°C 时只有 166mV，
// 灵敏度仅 6.4mV/°C（10mV 噪声 ≈ 1.6°C）。换 1kΩ 分压后 40°C 有 1143mV、
// 30mV/°C，精度好 5 倍。方便改硬件就换成 1kΩ，不方便也能用（见下面过采样）。
static constexpr float  NTC_SERIES_OHM  = 10000.0f;

// NTC 接在低侧（NTC 到 GND，分压电阻到 3V3）→ true，与上面的接线图一致。
// 若你的板子是 NTC 接 3V3、分压电阻到 GND，改成 false。
static constexpr bool   NTC_ON_LOW_SIDE = true;

// 分压供电电压（mV）。用 USB 供电时实测 3V3 轨可能是 3250~3350，
// 想更准就用万用表量一下 3V3 到 GND 的实际电压填进来。
static constexpr uint16_t ADC_VREF_MV   = 3300;
static constexpr uint8_t  ADC_BITS      = 12;
// 1k NTC + 10k 分压时，40°C 附近灵敏度只有 6.4mV/°C，必须多取几次平均压噪声。
// 16 次平均把噪声从 ~1.6°C 压到 ~0.4°C。若你换成 1kΩ 分压，8 次就够。
static constexpr uint8_t  ADC_OVERSAMPLE = 16;

// 默认用 Beta 公式（0~60°C 内误差约 ±0.5°C，够用）。
// 若要更准，把下面改成 true 并填 Steinhart-Hart 三系数（规格书或厂家工具给）。
static constexpr bool   NTC_USE_STEINHART_HART = false;
static constexpr float  NTC_SH_A = 0.7331522e-3f;
static constexpr float  NTC_SH_B = 2.1674304e-4f;
static constexpr float  NTC_SH_C = 0.9280234e-7f;

// ────────────────────────────────────────────────────────────
// 3. 控制目标与 PID
// ────────────────────────────────────────────────────────────
static constexpr bool   HEATER_ENABLE   = false;      // ← 接线确认后改 true
static constexpr float  HEATER_TARGET_C = 40.0f;      // 目标温度（°C）

// 输出上限（0~1）。电源带不动、或想限制最高功率时调小。
static constexpr float  HEATER_MAX_DUTY = 1.0f;

// PWM：加热片热惯性大，10Hz 足够平滑；改高没有好处（开关损耗反而增加）。
static constexpr uint16_t HEATER_PWM_FREQ_HZ  = 10;
static constexpr uint8_t  HEATER_PWM_RES_BITS = 10;   // 10 位 = 0.1% 分辨率

static constexpr uint16_t CONTROL_PERIOD_MS = 100;    // 控温周期（温度变化慢，100ms 足够）
static constexpr float    TEMP_FILTER_ALPHA = 0.25f;  // 温度一阶低通，越小越平滑但越滞后

// PID 默认值偏保守，能跑起来不振荡；正确做法是现场整定（见 docs/HEATER.md）。
//   Kp 太大 → 温度在目标附近来回过冲；太小 → 升温慢、到不了目标
//   Ki 用来消静差；太大会积分饱和、过冲
//   Kd 一般给 0（温度噪声大，微分容易放大噪声）
static constexpr float  PID_KP        = 1.2f;
static constexpr float  PID_KI        = 0.03f;
static constexpr float  PID_KD        = 0.0f;
static constexpr float  PID_I_LIMIT   = 0.8f;   // 积分项上限（占空比单位），抗饱和
static constexpr float  PID_I_BAND_C  = 8.0f;   // 误差超过这个值时不积分（大偏差只管升温）
// 1k NTC + 10k 分压在 40°C 附近只有 6.4mV/°C，16 次平均后噪声仍有约 0.4°C。
// 死区定 0.2°C 会让 PID 一直追着噪声动，输出抖动；0.5°C 对这种热敷类应用足够。
static constexpr float  PID_DEADBAND_C = 0.5f;  // 误差小于这个值视为到位，停止调节

// 软启动：上电后 duty 上限在这么长时间内从 0 线性升到 HEATER_MAX_DUTY，
// 避免 5V 电源被瞬间拉垮（尤其是和 ESP32 共用一个 USB 口时）。
static constexpr uint32_t HEATER_SOFT_START_MS = 2000;

// ────────────────────────────────────────────────────────────
// 4. 安全保护（不要随意放大）
// ────────────────────────────────────────────────────────────
// 硬件允许的最高温度：超过立即切断，降到 (MAX - 回差) 以下才恢复。
// 这个值只防"控制失控"，不能替代硬件温控开关/保险丝。
static constexpr float  HEATER_MAX_TEMP_C   = 55.0f;
static constexpr float  HEATER_OVERTEMP_HYST_C = 5.0f;
static constexpr uint8_t OVERTEMP_TRIP_LIMIT = 3;   // 反复超温这么多次就永久锁死（需重启）

// 传感器合理性区间：超出视为断线/短路/未接。
// 1k NTC + 10k 分压的典型电压：25°C≈300mV、40°C≈166mV、55°C≈95mV、65°C≈62mV。
// 下限必须明显低于 55°C 对应的电压，否则温度一接近上限就会被误判成
// "传感器故障"而提前切断（这个坑很容易踩：阈值定 100mV 时 55°C 就触发）。
// 40mV 约对应 72°C，仍能可靠区分"没接"（未接时 ADC 会贴 0 或贴满量程）。
static constexpr uint16_t SENSOR_MV_MIN = 40;
static constexpr uint16_t SENSOR_MV_MAX = 3150;
static constexpr uint8_t  SENSOR_FAULT_CONFIRM = 3;  // 连续几次异常才判定故障（300ms）

// 加热有效性检查：占空比够大、持续这么久，温度却几乎没动 → 判定 NTC 没贴住 / 加热片没工作。
// 冷启动时正常升温远快于这个阈值，误判概率很低。
static constexpr bool     INEFFECTIVE_CHECK_ENABLE = true;
static constexpr uint32_t INEFFECTIVE_WINDOW_MS    = 60000;
static constexpr float    INEFFECTIVE_RISE_C       = 0.5f;
static constexpr float    INEFFECTIVE_MIN_DUTY     = 0.5f;

// 主循环看门狗：独立任务监控，超过这个时间没喂狗就强制关加热。
// 防止 Wire / Serial 卡死时 PWM 停在最后一个占空比上一直烧。
static constexpr uint32_t HEATER_WATCHDOG_MS = 1500;

// ────────────────────────────────────────────────────────────
// 5. 编译期自检（填错会直接编译失败，比上电烧片子好）
// ────────────────────────────────────────────────────────────
static_assert(HEATER_TARGET_C > 0.0f, "目标温度必须 > 0");
static_assert(HEATER_TARGET_C <= HEATER_MAX_TEMP_C - 5.0f,
              "目标温度至少要比 HEATER_MAX_TEMP_C 低 5°C，否则永远在超温边缘");
static_assert(HEATER_MAX_DUTY > 0.0f && HEATER_MAX_DUTY <= 1.0f, "HEATER_MAX_DUTY 必须在 (0,1]");
static_assert(NTC_R0_OHM > 0.0f && NTC_SERIES_OHM > 0.0f, "NTC 阻值/分压电阻必须 > 0");
static_assert(NTC_B_VALUE > 1000.0f && NTC_B_VALUE < 10000.0f, "B 值单位是 K，常见 3435/3950");
static_assert(ADC_BITS >= 9 && ADC_BITS <= 12, "ESP32-C3 ADC 只支持 9~12 位");
static_assert(HEATER_WATCHDOG_MS >= 3 * CONTROL_PERIOD_MS, "看门狗超时至少要是控制周期的 3 倍");
