#pragma once
// ============================================================
// 加热模块参数（NTC + 5V 加热片 + AO2300 N-MOS 低边开关）
// ------------------------------------------------------------
// 这个文件是唯一需要你改的地方。改完直接 pio run -t upload 即可。
//
// 硬件接线（默认配置，NTC 在低侧）：
//
//        3V3 ──[ R_SERIES 10k ]──┬── GPIO4 (ADC)
//                                │
//                            [ NTC ]
//                                │
//                               GND
//
//  加热片：5V ── 加热片 ── MOS 漏极(D) ；MOS 源极(S) ── GND ；栅极(G) ── GPIO5
//          （栅极串 100Ω~1kΩ，栅极对 GND 并 10k 下拉，防止上电瞬间误导通）
//
// ⚠️ 当前硬件状态（2026-11-25）：**NTC 还没装**。
//    没有 NTC 时 GPIO4 是悬空的，ADC 读到的是漂移的假值（上次看到的 410mV
//    就是这么来的），**不能用来标定 NTC_R0_OHM**，更不能拿来控温。
//    现在的默认参数按最常见的 10kΩ / B=3950 填，属于「待实测」，
//    装好 NTC 后按 docs/HEATER.md 第 2 节重新核对。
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
// 2. NTC 参数（装好之后按实物核对，现在是待实测默认值）
// ────────────────────────────────────────────────────────────
// 默认按最常见的 10kΩ @25°C、B=3950 填。
// 装好后用万用表量一次（室温下把 NTC 拆下来量，或量分压中点反算），
// 再和串口 [H] 行的 R= 对照，两者一致就说明这组参数对了。
static constexpr float  NTC_R0_OHM      = 10000.0f;   // 25°C 时的标称阻值
static constexpr float  NTC_T0_C        = 25.0f;      // 标称温度
static constexpr float  NTC_B_VALUE     = 3950.0f;    // B 值：常见 3435 / 3950，看规格书

// 分压电阻阻值（板上实际焊的那颗，默认 10k）。
static constexpr float  NTC_SERIES_OHM  = 10000.0f;

// NTC 接在低侧（NTC 到 GND，分压电阻到 3V3）→ true，与上面的接线图一致。
// 若你的板子是 NTC 接 3V3、分压电阻到 GND，改成 false。
static constexpr bool   NTC_ON_LOW_SIDE = true;

// 分压供电电压（mV）。用 USB 供电时实测 3V3 轨可能是 3250~3350，
// 想更准就用万用表量一下 3V3 到 GND 的实际电压填进来。
static constexpr uint16_t ADC_VREF_MV   = 3300;
static constexpr uint8_t  ADC_BITS      = 12;
// 10k NTC + 10k 分压：25°C≈1650mV、40°C≈1143mV，40°C 附近灵敏度约 33mV/°C，
// 噪声已经很小，8 次平均足够（16 次更稳，代价只是 100ms 周期里多花几 ms）。
static constexpr uint8_t  ADC_OVERSAMPLE = 16;

// 默认用 Beta 公式（0~60°C 内误差约 ±0.5°C，够用）。
// 若要更准，把下面改成 true 并填 Steinhart-Hart 三系数（规格书或厂家工具给）。
static constexpr bool   NTC_USE_STEINHART_HART = false;
static constexpr float  NTC_SH_A = 0.7331522e-3f;
static constexpr float  NTC_SH_B = 2.1674304e-4f;
static constexpr float  NTC_SH_C = 0.9280234e-7f;

// ── NTC 是否真的装上（引脚悬空自检）────────────────────────
// 原理：真实分压节点的交流阻抗只有几百 Ω ~ 几 kΩ，芯片内部 ~45kΩ 的
// 上/下拉电阻几乎拉不动它；而引脚悬空（NTC 和分压电阻都没装）时，
// 上拉能把它顶到 3.3V、下拉能把它拽到 0V，两次读数差 3V 左右。
// 所以「开上拉读一次、开下拉读一次，差值超过阈值」= 没装/断线，
// 这时拒绝加热，状态报「NTC未安装」。
// 实测参考：10k NTC 装着时差值约 250~500mV，悬空时约 2900~3300mV。
static constexpr bool     NTC_PRESENCE_CHECK  = true;
static constexpr uint16_t NTC_FLOAT_DELTA_MV  = 1200;   // 判定为悬空的差值阈值
static constexpr uint32_t NTC_REPROBE_MS      = 5000;   // 判定未装后，每 5s 再探一次（装上就自动恢复）

// ────────────────────────────────────────────────────────────
// 3. 控制目标与 PID
// ────────────────────────────────────────────────────────────
// HEATER_ENABLE：加热功能的「总许可」。false 时 App 怎么点都不会加热（只测温）。
// 默认 true，但上电后仍然不会加热 —— 还要 App 明确下发「开启热敷」，
// 而且必须先通过 NTC 悬空自检。第一次装机建议先看 [H] 读数是否等于室温。
static constexpr bool   HEATER_ENABLE   = true;
static constexpr float  HEATER_TARGET_C = 40.0f;      // 默认目标温度（°C），App 可改
// App 可设置的温度范围（运行时还会再夹一次）。上限必须低于 HEATER_MAX_TEMP_C - 5。
static constexpr float  HEATER_TARGET_MIN_C = 30.0f;
static constexpr float  HEATER_TARGET_MAX_C = 48.0f;
// 上电后是否直接开始控温。false = 等 App 下令（安全默认，避免插上电就自己烧）。
static constexpr bool   HEATER_BOOT_ENABLE = false;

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
// 10k NTC + 10k 分压的典型电压：25°C≈1650mV、40°C≈1143mV、55°C≈758mV、65°C≈583mV。
// 下限必须明显低于 55°C 对应的电压，否则温度一接近上限就会被误判成
// "传感器故障"而提前切断（这个坑很容易踩：阈值定 200mV 时参数一错就触发）。
// 40mV 约对应 95°C 以上，仍能可靠区分"短路"。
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
// 5. 台架测试（NTC 还没装时，用来验 MOS + 加热片通不通）
// ────────────────────────────────────────────────────────────
// 开环定时加热，不依赖任何传感器：上电后按设定占空比输出一小段时间就自动关断。
// 用途：确认 AO2300 能导通、加热片会热、5V 电源不被拉垮、电流在预算内。
// 默认关闭。只在「手里拿着板子盯着看」的时候临时打开，测完改回 false。
// 硬上限写在 static_assert 里：占空比 ≤30%，时长 ≤15s，改不大。
static constexpr bool     HEATER_BENCH_ENABLE = false;
static constexpr float    HEATER_BENCH_DUTY   = 0.20f;   // 20% ≈ 5V 加热片 1/5 功率
static constexpr uint32_t HEATER_BENCH_MS     = 8000;    // 8 秒
static constexpr uint16_t HEATER_BENCH_RAMP_MS = 500;    // 前 0.5s 线性升到设定占空比

// ────────────────────────────────────────────────────────────
// 6. 编译期自检（填错会直接编译失败，比上电烧片子好）
// ────────────────────────────────────────────────────────────
static_assert(HEATER_TARGET_C > 0.0f, "目标温度必须 > 0");
static_assert(HEATER_TARGET_C <= HEATER_MAX_TEMP_C - 5.0f,
              "目标温度至少要比 HEATER_MAX_TEMP_C 低 5°C，否则永远在超温边缘");
static_assert(HEATER_TARGET_MIN_C >= 25.0f && HEATER_TARGET_MAX_C <= HEATER_MAX_TEMP_C - 5.0f,
              "App 可设温度范围必须落在 (25, MAX-5) 内");
static_assert(!HEATER_BOOT_ENABLE || HEATER_ENABLE,
              "HEATER_ENABLE=false 时上电自动加热没有意义");
static_assert(HEATER_MAX_DUTY > 0.0f && HEATER_MAX_DUTY <= 1.0f, "HEATER_MAX_DUTY 必须在 (0,1]");
static_assert(NTC_R0_OHM > 0.0f && NTC_SERIES_OHM > 0.0f, "NTC 阻值/分压电阻必须 > 0");
static_assert(NTC_B_VALUE > 1000.0f && NTC_B_VALUE < 10000.0f, "B 值单位是 K，常见 3435/3950");
static_assert(ADC_BITS >= 9 && ADC_BITS <= 12, "ESP32-C3 ADC 只支持 9~12 位");
static_assert(HEATER_WATCHDOG_MS >= 3 * CONTROL_PERIOD_MS, "看门狗超时至少要是控制周期的 3 倍");
static_assert(NTC_FLOAT_DELTA_MV > 300 && NTC_FLOAT_DELTA_MV < 3000,
              "悬空判定阈值要在 300~3000mV 之间：太小会把正常分压误判成没装，太大就失去意义");
static_assert(HEATER_BENCH_DUTY > 0.0f && HEATER_BENCH_DUTY <= 0.30f,
              "台架测试占空比不得超过 30%");
static_assert(HEATER_BENCH_MS <= 15000, "台架测试时长不得超过 15 秒");
static_assert(!(HEATER_BOOT_ENABLE && HEATER_BENCH_ENABLE),
              "台架测试和上电自动控温不能同时开：二选一，测完记得改回去");
