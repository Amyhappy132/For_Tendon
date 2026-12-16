#pragma once

// ============================================================
// 姿势提醒（久弯震动）默认参数
// ------------------------------------------------------------
// 这些值只在开机时生效；App 会通过 0xBD 帧在运行时覆盖，
// 调完不需要重新编译固件。改这里的意义是：
//   - 没有 App 时的出厂默认值；
//   - App 连上之前，装置已经按这套参数工作。
//
// 触发条件（任一项持续满足）：
//   |关节屈伸角| >= ALERT_THRESHOLD_DEG
//   |前臂侧偏|   >= ALERT_ROLL_LIMIT_DEG
//   |前臂俯仰|   >= ALERT_PITCH_LIMIT_DEG
//
// 连续保持 >= ALERT_HOLD_MS 后震一下；同一次持续只提醒一次，
// 姿势回到阈值以下 ALERT_EXIT_HYST_DEG 才重新计时。
// ============================================================

static constexpr bool     ALERT_BOOT_ENABLE     = false;   // 上电默认不提醒，等 App 下发（避免第一次戴就乱震）
static constexpr float    ALERT_THRESHOLD_DEG   = 40.0f;   // 屈伸角阈值（°）
static constexpr uint32_t ALERT_HOLD_MS         = 5000;    // 连续保持多久才提醒
static constexpr uint32_t ALERT_PULSE_MS        = 600;     // 单次提醒震动时长

// 侧偏 / 俯仰的固定上限：和 App 端「不良姿态」判据一致（Metrics.ROLL_BAD / PITCH_BAD）
static constexpr float    ALERT_ROLL_LIMIT_DEG  = 20.0f;
static constexpr float    ALERT_PITCH_LIMIT_DEG = 35.0f;

// 回落滞回：必须低于「阈值 - 3°」才认为姿势恢复了，
// 否则手臂停在阈值附近抖动会反复开始/结束一次持续。
static constexpr float    ALERT_EXIT_HYST_DEG   = 3.0f;

// 运行时允许范围（App 传来的值会被夹到这里，坏帧不能把装置变成永动机）
static constexpr float    ALERT_THRESHOLD_MIN   = 15.0f;
static constexpr float    ALERT_THRESHOLD_MAX   = 60.0f;
static constexpr uint32_t ALERT_HOLD_MIN_MS     = 2000;
static constexpr uint32_t ALERT_HOLD_MAX_MS     = 60000;
static constexpr uint32_t ALERT_PULSE_MIN_MS    = 200;
static constexpr uint32_t ALERT_PULSE_MAX_MS    = 3000;

static_assert(ALERT_THRESHOLD_DEG >= ALERT_THRESHOLD_MIN
              && ALERT_THRESHOLD_DEG <= ALERT_THRESHOLD_MAX,
              "默认阈值必须落在允许范围内");
static_assert(ALERT_HOLD_MS >= ALERT_HOLD_MIN_MS
              && ALERT_HOLD_MS <= ALERT_HOLD_MAX_MS,
              "默认持续时间必须落在允许范围内");
static_assert(ALERT_PULSE_MS >= ALERT_PULSE_MIN_MS
              && ALERT_PULSE_MS <= ALERT_PULSE_MAX_MS,
              "默认脉冲长度必须落在允许范围内");
