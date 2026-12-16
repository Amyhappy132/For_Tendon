#pragma once
// ============================================================
// 加热模块：NTC 测温 + PID + PWM 驱动 MOS
// ------------------------------------------------------------
// 设计约定：
//   - 只用 HeaterConfig.h 里的常量，不在别处硬编码参数
//   - update() 由主循环调用（内部按 CONTROL_PERIOD_MS 节流）
//   - 另有一个独立的 FreeRTOS 任务做安全看门狗：主循环卡死时强制关输出
//   - 温度无效 / 过温 / 加热无效 → 立即输出 0，状态可从串口和 BLE 读到
// ============================================================

#include <Arduino.h>
#include <math.h>
#include "HeaterConfig.h"

class Heater {
public:
    enum class State : uint8_t {
        Disabled = 0,     // HEATER_ENABLE = false，未启用
        Heating,          // 正在升温
        Holding,          // 已到目标附近，微调
        OverTemp,         // 超温，已切断
        SensorFault,     // NTC 读数异常（断线/短路/未接）
        Ineffective,      // 一直在加热但温度不动（NTC 没贴住 / 加热片坏）
        Watchdog,         // 主循环失联，看门狗强制切断
        NotInstalled,     // NTC 未安装/断线（上电悬空自检判定）
        Bench             // 台架测试：定时开环输出，不需要 NTC
    };

    void begin();
    /** 主循环每圈调用，内部按 CONTROL_PERIOD_MS 自我节流。 */
    void update(uint32_t nowMs);

    /** App 下发：设置目标温度（°C）。会夹到 [HEATER_TARGET_MIN_C, HEATER_TARGET_MAX_C]。 */
    void setTargetC(float t);
    /** App 下发：开/关热敷。HEATER_ENABLE=false 时任何开启请求都会被拒绝。 */
    void setEnabled(bool on);
    bool enabled() const { return enabled_; }

    /** 看门狗任务调用：超过 HEATER_WATCHDOG_MS 没喂狗就强制关输出。 */
    void checkWatchdog(uint32_t nowMs);

    float    temperatureC() const { return tempF_; }      // 无效时返回 NAN
    float    targetC()      const { return targetC_; }
    float    duty()         const { return duty_; }       // 当前实际输出 0~1
    State    state()        const { return state_; }
    const char* stateText() const;
    uint16_t lastMilliVolts() const { return mv_; }
    float    ntcOhm()       const { return rNtc_; }
    uint32_t overtempCount() const { return overtempCount_; }
    /** NTC 悬空自检结论：false = 判定未安装/断线，此时绝不加热。 */
    bool     ntcPresent()   const { return sensorPresent_; }
    uint16_t probePullUpMv()   const { return probeUpMv_; }
    uint16_t probePullDownMv() const { return probeDownMv_; }

private:
    void  applyDuty(float d);
    void  emergencyOff();
    bool  readTemperature(float& tC, float& rOhm, uint16_t& mv);
    bool  readMvBias(uint8_t bias, uint16_t& mv);   // 0=悬空 1=上拉 2=下拉
    bool  probeNtc();                               // 悬空自检：true=装着
    void  resetPid();
    float softStartCap(uint32_t nowMs) const;
    void  runBench(uint32_t nowMs);

    State    state_        = State::Disabled;
    float    tempF_        = NAN;
    float    targetC_      = HEATER_TARGET_C;
    bool     enabled_      = HEATER_ENABLE && HEATER_BOOT_ENABLE;
    float    duty_         = 0.0f;
    uint16_t mv_           = 0;
    float    rNtc_         = NAN;

    float    integral_     = 0.0f;
    float    lastTemp_     = NAN;
    float    dFiltered_    = 0.0f;

    uint32_t lastSampleMs_ = 0;
    uint32_t lastUpdateMs_ = 0;
    uint32_t bootMs_       = 0;
    bool     started_      = false;

    uint8_t  sensorFaultStreak_ = 0;
    uint8_t  overtempCount_     = 0;
    bool     overtempLatched_   = false;
    bool     ineffective_       = false;
    bool     watchdogTripped_   = false;
    bool     wasCapped_         = false;   // 上一周期输出是否顶在（软启动的）上限
    bool     paramWarned_       = false;   // 开机参数自检只提示一次

    // NTC 悬空自检
    bool     sensorPresent_ = true;        // 保守初值，begin() 里立刻被真实探测覆盖
    bool     probeWarned_   = false;       // "NTC未安装"只提示一次，别每秒刷屏
    uint32_t lastProbeMs_   = 0;
    uint16_t probeUpMv_     = 0;
    uint16_t probeDownMv_   = 0;

    // 台架测试
    bool     benchDone_     = false;
    uint32_t benchLogMs_    = 0;

    // 加热有效性检查的观察窗
    bool     effWindowActive_ = false;
    uint32_t effWindowStart_  = 0;
    float    effWindowTemp_   = NAN;
};
