#include "Heater.h"
#include "HeaterConfig.h"

#include <math.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>
#include <esp_arduino_version.h>

// LEDC 通道：振动马达用的是 digitalWrite，不占 LEDC，这里用通道 1 留出 0 备用
static constexpr uint8_t  HEATER_LEDC_CH = 1;
static constexpr uint32_t HEATER_DUTY_MAX_CODE = (1u << HEATER_PWM_RES_BITS) - 1u;

static Heater* sHeater = nullptr;

// Arduino-ESP32 3.x 起 LEDC 改为「按引脚」API：ledcAttachChannel / ledcWrite(pin, duty)。
// 2.x 仍是「按通道」API：ledcSetup / ledcAttachPin / ledcWrite(channel, duty)。
// 这里集中适配，业务代码只调 writeLedcDuty()。
static void writeLedcDuty(uint32_t code) {
#if ESP_ARDUINO_VERSION_MAJOR >= 3
    ledcWrite(HEATER_PWM_PIN, code);
#else
    ledcWrite(HEATER_LEDC_CH, code);
#endif
}

// ============================================================
// 安全看门狗
// ------------------------------------------------------------
// 主循环里任何一处卡死（Wire 等待、Serial 阻塞、NimBLE 内部死锁），
// PWM 会保持最后一次写入的占空比 —— 对加热片来说就是"一直全功率烧"。
// 这个任务只做一件事：发现主循环超过 HEATER_WATCHDOG_MS 没调用 update()
// 就立刻把输出打到 0，不依赖主循环。
// ============================================================
static void heaterWatchdogTask(void*) {
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(200));
        if (sHeater) sHeater->checkWatchdog(millis());
    }
}

// ============================================================
// 初始化
// ============================================================
void Heater::begin() {
    // 先把栅极拉到"关断"电平，再交给 LEDC。
    // GPIO 复位后是悬空的，MOS 栅极悬空可能被感应电平点一下，加热片会瞬间通电。
    pinMode(HEATER_PWM_PIN, OUTPUT);
    digitalWrite(HEATER_PWM_PIN, HEATER_ACTIVE_HIGH ? LOW : HIGH);

#if ESP_ARDUINO_VERSION_MAJOR >= 3
    if (!ledcAttachChannel(HEATER_PWM_PIN, HEATER_PWM_FREQ_HZ,
                           HEATER_PWM_RES_BITS, HEATER_LEDC_CH)) {
        Serial.println("[H] LEDC 绑定失败，加热输出不可用");
    }
#else
    ledcSetup(HEATER_LEDC_CH, HEATER_PWM_FREQ_HZ, HEATER_PWM_RES_BITS);
    ledcAttachPin(HEATER_PWM_PIN, HEATER_LEDC_CH);
#endif
    writeLedcDuty(HEATER_ACTIVE_HIGH ? 0 : HEATER_DUTY_MAX_CODE);

    analogReadResolution(ADC_BITS);
    analogSetPinAttenuation(NTC_ADC_PIN, ADC_11db);

    if (NTC_POWER_PIN >= 0) {
        pinMode(NTC_POWER_PIN, OUTPUT);
        digitalWrite(NTC_POWER_PIN, LOW);   // 空闲断电，采样前才给
    }

    bootMs_       = millis();
    lastUpdateMs_ = bootMs_;
    lastSampleMs_ = bootMs_ - CONTROL_PERIOD_MS;   // 让第一次 update 立刻采样
    started_      = true;

    // 上电立刻做一次悬空自检：NTC 没装时必须马上说出来，不能显示一个假温度。
    const bool present = probeNtc();

    sHeater = this;
    xTaskCreate(heaterWatchdogTask, "heater_wd", 2048, nullptr, 1, nullptr);

    Serial.printf("[H] 加热模块初始化: PWM=GPIO%d %uHz/%ubit  NTC=GPIO%d  R0=%.0fΩ B=%.0f  Rser=%.0fΩ\n",
                  (int)HEATER_PWM_PIN, (unsigned)HEATER_PWM_FREQ_HZ, (unsigned)HEATER_PWM_RES_BITS,
                  (int)NTC_ADC_PIN, NTC_R0_OHM, NTC_B_VALUE, NTC_SERIES_OHM);
    Serial.printf("[H] NTC 自检: 上拉=%umV 下拉=%umV 差值=%+dmV → %s\n",
                  (unsigned)probeUpMv_, (unsigned)probeDownMv_,
                  (int)probeUpMv_ - (int)probeDownMv_,
                  present ? "已安装" : "未安装/断线");
    if (!present) {
        Serial.printf("[H] ⚠ 判定 NTC 未安装：不会加热（阈值 %umV，悬空时差值约 3V）。"
                      "装好后 %lus 内自动重新检测，不用重启。\n",
                      (unsigned)NTC_FLOAT_DELTA_MV, (unsigned long)(NTC_REPROBE_MS / 1000));
    }
    Serial.println("[H] 注意：当前 NTC_R0_OHM / B 值是待实测默认值，装好后用万用表核对（见 docs/HEATER.md 第 2 节）");

    if (!HEATER_ENABLE) {
        Serial.println("[H] HEATER_ENABLE=false：只测温、不加热（总许可关闭，App 也无法开启）");
    } else {
        Serial.printf("[H] 目标 %.1f°C（可调 %.0f~%.0f°C），上限 %.1f°C，最大占空比 %.0f%%，上电%s\n",
                      targetC_, HEATER_TARGET_MIN_C, HEATER_TARGET_MAX_C,
                      HEATER_MAX_TEMP_C, HEATER_MAX_DUTY * 100.0f,
                      enabled_ ? "自动控温" : "待 App 下达开启命令");
    }
}

// ============================================================
// App 运行时设定（0xBC 理疗帧）
// ============================================================
void Heater::setTargetC(float t) {
    if (!isfinite(t)) return;
    if (t < HEATER_TARGET_MIN_C) t = HEATER_TARGET_MIN_C;
    if (t > HEATER_TARGET_MAX_C) t = HEATER_TARGET_MAX_C;
    if (fabsf(t - targetC_) < 0.05f) return;

    targetC_ = t;
    // 目标变了，原来攒的积分是按旧目标算的，留着会冲过头
    integral_  = 0.0f;
    effWindowActive_ = false;
    Serial.printf("[H] 目标温度改为 %.1f°C\n", targetC_);
}

void Heater::setEnabled(bool on) {
    if (on && !HEATER_ENABLE) {
        Serial.println("[H] 拒绝开启：HEATER_ENABLE=false（编译期总许可）");
        return;
    }
    if (on == enabled_) return;

    enabled_ = on;
    if (on) {
        resetPid();
        Serial.printf("[H] 热敷开启，目标 %.1f°C\n", targetC_);
    } else {
        emergencyOff();
        state_ = State::Disabled;
        Serial.println("[H] 热敷关闭，输出已归零");
    }
}

// ============================================================
// NTC 悬空自检
// ------------------------------------------------------------
// 引脚悬空时，芯片内部 ~45kΩ 上/下拉能把电位直接拉到两条轨；
// 真实分压节点的阻抗只有几百 Ω ~ 几 kΩ，同样的上下拉几乎拉不动。
// 所以两次读数差值大 = 没装/断线。这不依赖 NTC 参数，也不依赖室温，
// 因此在参数还没标定的时候也能可靠地判定"根本没装"。
// ============================================================
bool Heater::readMvBias(uint8_t bias, uint16_t& mv) {
    switch (bias) {
        case 1:  pinMode(NTC_ADC_PIN, INPUT_PULLUP);   break;
        case 2:  pinMode(NTC_ADC_PIN, INPUT_PULLDOWN); break;
        default: pinMode(NTC_ADC_PIN, INPUT);          break;
    }
    delay(2);   // 45k 对上 pF 级输入电容是即时的，2ms 只是留余量
    uint32_t sum = 0;
    for (uint8_t i = 0; i < 8; i++) sum += analogReadMilliVolts(NTC_ADC_PIN);
    mv = (uint16_t)(sum / 8);
    return true;
}

bool Heater::probeNtc() {
    if (!NTC_PRESENCE_CHECK) {
        sensorPresent_ = true;
        return true;
    }
    readMvBias(1, probeUpMv_);
    readMvBias(2, probeDownMv_);
    readMvBias(0, mv_);          // 恢复悬空，并留一个原始读数给 [H] 诊断
    pinMode(NTC_ADC_PIN, INPUT);

    const int32_t delta = (int32_t)probeUpMv_ - (int32_t)probeDownMv_;
    sensorPresent_ = (delta < (int32_t)NTC_FLOAT_DELTA_MV);
    lastProbeMs_ = millis();
    return sensorPresent_;
}

// ============================================================
// 台架测试：NTC 还没装时验证 MOS + 加热片
// ============================================================
void Heater::runBench(uint32_t nowMs) {
    const uint32_t el = nowMs - bootMs_;
    if (el < HEATER_BENCH_MS) {
        float d = HEATER_BENCH_DUTY;
        if (HEATER_BENCH_RAMP_MS > 0 && el < HEATER_BENCH_RAMP_MS)
            d *= (float)el / (float)HEATER_BENCH_RAMP_MS;
        state_ = State::Bench;
        applyDuty(d);
        if ((uint32_t)(nowMs - benchLogMs_) >= 1000 || benchLogMs_ == 0) {
            benchLogMs_ = nowMs;
            Serial.printf("[H] 台架测试 %lu.%lus/%lus  duty=%.0f%%（开环，不看 NTC）\n",
                          (unsigned long)(el / 1000), (unsigned long)((el % 1000) / 100),
                          (unsigned long)(HEATER_BENCH_MS / 1000), d * 100.0f);
        }
        return;
    }
    if (!benchDone_) {
        benchDone_ = true;
        applyDuty(0.0f);
        state_ = State::Disabled;
        Serial.println("[H] 台架测试结束，输出已关断（要再测就复位，或改大 HEATER_BENCH_MS，上限 15s）");
    }
}

// ============================================================
// 温度采样
// ============================================================
bool Heater::readTemperature(float& tC, float& rOhm, uint16_t& mv) {
    if (NTC_POWER_PIN >= 0) {
        digitalWrite(NTC_POWER_PIN, HIGH);
        delay(1);           // 给分压节点充电（ADC 采样电容很小，1ms 足够）
    }

    uint32_t sum = 0;
    for (uint8_t i = 0; i < ADC_OVERSAMPLE; i++) {
        sum += analogReadMilliVolts(NTC_ADC_PIN);
    }
    mv = (uint16_t)(sum / ADC_OVERSAMPLE);

    if (NTC_POWER_PIN >= 0) digitalWrite(NTC_POWER_PIN, LOW);

    const float v   = mv / 1000.0f;
    const float vcc = ADC_VREF_MV / 1000.0f;

    // 贴轨读数一定是没接好：分压中点不可能等于 0 或电源电压
    if (v <= 0.02f || v >= vcc - 0.02f) return false;

    rOhm = NTC_ON_LOW_SIDE ? (NTC_SERIES_OHM * v / (vcc - v))
                           : (NTC_SERIES_OHM * (vcc - v) / v);
    if (!isfinite(rOhm) || rOhm <= 1.0f) return false;

    if (NTC_USE_STEINHART_HART) {
        const float lnR = logf(rOhm);
        const float invT = NTC_SH_A + NTC_SH_B * lnR + NTC_SH_C * lnR * lnR * lnR;
        if (invT <= 0.0f) return false;
        tC = 1.0f / invT - 273.15f;
    } else {
        const float invT = 1.0f / (NTC_T0_C + 273.15f) + logf(rOhm / NTC_R0_OHM) / NTC_B_VALUE;
        if (invT <= 0.0f) return false;
        tC = 1.0f / invT - 273.15f;
    }

    return isfinite(tC);
}

// ============================================================
// 输出
// ============================================================
void Heater::applyDuty(float d) {
    if (d < 0.0f) d = 0.0f;
    if (d > 1.0f) d = 1.0f;
    duty_ = d;

    uint32_t code = (uint32_t)lroundf(d * (float)HEATER_DUTY_MAX_CODE);
    if (code > HEATER_DUTY_MAX_CODE) code = HEATER_DUTY_MAX_CODE;
    if (!HEATER_ACTIVE_HIGH) code = HEATER_DUTY_MAX_CODE - code;   // P 沟道：低电平导通
    writeLedcDuty(code);
}

void Heater::emergencyOff() {
    applyDuty(0.0f);
    integral_ = 0.0f;      // 停机时清积分，避免恢复瞬间冲一下
}

void Heater::resetPid() {
    integral_    = 0.0f;
    lastTemp_    = NAN;
    dFiltered_   = 0.0f;
    wasCapped_   = false;
    effWindowActive_ = false;
}

float Heater::softStartCap(uint32_t nowMs) const {
    if (HEATER_SOFT_START_MS == 0) return HEATER_MAX_DUTY;
    const uint32_t elapsed = nowMs - bootMs_;
    if (elapsed >= HEATER_SOFT_START_MS) return HEATER_MAX_DUTY;
    return HEATER_MAX_DUTY * ((float)elapsed / (float)HEATER_SOFT_START_MS);
}

void Heater::checkWatchdog(uint32_t nowMs) {
    if (!started_) return;
    if ((uint32_t)(nowMs - lastUpdateMs_) <= HEATER_WATCHDOG_MS) return;

    if (!watchdogTripped_) {
        watchdogTripped_ = true;
        Serial.println("[H] ⚠ 主循环超过看门狗时限，强制关断加热");
    }
    state_ = State::Watchdog;
    emergencyOff();
}

// ============================================================
// 主控制
// ============================================================
void Heater::update(uint32_t nowMs) {
    if (!started_) return;

    // 喂狗放在最前面：只要主循环还在转，就不该被看门狗打断
    lastUpdateMs_ = nowMs;
    if (watchdogTripped_) {
        watchdogTripped_ = false;
        Serial.println("[H] 主循环已恢复，重新接管加热");
    }

    if ((uint32_t)(nowMs - lastSampleMs_) < CONTROL_PERIOD_MS) return;
    lastSampleMs_ = nowMs;

    // ---------- 台架测试（开环，不依赖 NTC） ----------
    if (HEATER_BENCH_ENABLE && !benchDone_) {
        runBench(nowMs);
        return;
    }

    // ---------- NTC 悬空自检闸门 ----------
    // 没装 NTC 时 ADC 读到的是悬空引脚的漂移值，看着像温度、其实跟温度无关。
    // 这种情况下任何 PID 输出都是"盲加热"，所以直接判故障并拒绝输出。
    // 每 NTC_REPROBE_MS 再探一次，用户把 NTC 焊上去后自动恢复，不用重启。
    if (!sensorPresent_) {
        if ((uint32_t)(nowMs - lastProbeMs_) >= NTC_REPROBE_MS) {
            if (probeNtc()) {
                Serial.printf("[H] NTC 已检测到（上拉=%umV 下拉=%umV），恢复测温\n",
                              (unsigned)probeUpMv_, (unsigned)probeDownMv_);
                probeWarned_ = false;
            }
        }
        if (!sensorPresent_) {
            tempF_ = NAN;
            rNtc_  = NAN;
            state_ = State::NotInstalled;
            emergencyOff();
            if (!probeWarned_) {
                probeWarned_ = true;
                Serial.printf("[H] ⚠ NTC 未安装/断线（上拉=%umV 下拉=%umV 差值=%+dmV ≥ %umV）：拒绝加热\n",
                              (unsigned)probeUpMv_, (unsigned)probeDownMv_,
                              (int)probeUpMv_ - (int)probeDownMv_,
                              (unsigned)NTC_FLOAT_DELTA_MV);
            }
            return;
        }
    } else if (duty_ <= 1e-4f &&
               (uint32_t)(nowMs - lastProbeMs_) >= NTC_REPROBE_MS) {
        // 输出为 0 时顺便复核一次（这时探测不会干扰控温）。
        // 运行中被拔掉 NTC 的极端情况，靠这一条 + 加热无效检测兜底。
        if (!probeNtc()) {
            tempF_ = NAN;
            rNtc_  = NAN;
            state_ = State::NotInstalled;
            emergencyOff();
            Serial.println("[H] ⚠ NTC 读数期间掉线（悬空自检判定未安装），已切断加热");
            return;
        }
    }

    // ---------- 未开启（上电默认 / App 关闭）：只测温，不输出 ----------
    if (!enabled_) {
        float t, r; uint16_t mv;
        if (readTemperature(t, r, mv)) { tempF_ = t; rNtc_ = r; mv_ = mv; }
        state_ = State::Disabled;
        applyDuty(0.0f);
        return;
    }

    // ---------- 采样 ----------
    float t, r; uint16_t mv;
    const bool ok = readTemperature(t, r, mv);
    mv_ = mv;

    if (ok) {
        sensorFaultStreak_ = 0;
        rNtc_ = r;
        // 一阶低通：ADC 噪声能压掉，代价是响应慢一点（α=0.25 时约 0.4s）
        tempF_ = isnan(tempF_) ? t : (tempF_ + TEMP_FILTER_ALPHA * (t - tempF_));
    } else {
        if (sensorFaultStreak_ < 255) sensorFaultStreak_++;
        if (sensorFaultStreak_ >= SENSOR_FAULT_CONFIRM) {
            tempF_ = NAN;              // 明确失效，界面不能显示旧温度
            state_ = State::SensorFault;
            emergencyOff();
            return;
        }
    }

    // 读数在合理电压区间之外也算故障（NTC 断线时 ADC 常贴 0 或贴满量程）
    if (mv < SENSOR_MV_MIN || mv > SENSOR_MV_MAX) {
        if (sensorFaultStreak_ < 255) sensorFaultStreak_++;
        if (sensorFaultStreak_ >= SENSOR_FAULT_CONFIRM) {
            tempF_ = NAN;
            state_ = State::SensorFault;
            emergencyOff();
            return;
        }
    }

    if (isnan(tempF_)) {         // 故障计数还没满，先不动作
        state_ = State::SensorFault;
        emergencyOff();
        return;
    }

    // ---------- 开机参数自检 ----------
    // 刚上电还没加热时，读数应该接近环境温度。如果算出来 70°C 或 -20°C，
    // 几乎一定是 NTC_R0_OHM / NTC_SERIES_OHM / NTC_ON_LOW_SIDE 填错了，
    // 而不是环境真的这么极端。提示一次，避免"参数错→算成超温→永远不加热"查半天。
    if (!paramWarned_ && (uint32_t)(nowMs - bootMs_) < 10000) {
        paramWarned_ = true;
        if (tempF_ > 60.0f || tempF_ < -10.0f) {
            Serial.printf("[H] ⚠ 开机温度 %.1f°C 不像环境温度（%.0fmV）："
                          "检查 NTC_R0_OHM=%.0fΩ / NTC_SERIES_OHM=%.0fΩ / NTC_ON_LOW_SIDE=%d\n",
                          tempF_, (double)mv_, NTC_R0_OHM, NTC_SERIES_OHM,
                          (int)NTC_ON_LOW_SIDE);
        }
    }

    // ---------- 过温保护 ----------
    if (tempF_ > HEATER_MAX_TEMP_C) {
        if (!overtempLatched_) {
            overtempLatched_ = true;
            overtempCount_++;
            Serial.printf("[H] ⚠ 超温 %.1f°C > %.1f°C，切断输出（第 %u 次）\n",
                          tempF_, HEATER_MAX_TEMP_C, (unsigned)overtempCount_);
        }
        state_ = State::OverTemp;
        emergencyOff();
        return;
    }
    if (overtempLatched_ && tempF_ < HEATER_MAX_TEMP_C - HEATER_OVERTEMP_HYST_C) {
        if (overtempCount_ >= OVERTEMP_TRIP_LIMIT) {
            // 反复超温说明控制链路有问题（比如 NTC 与实际发热体脱开），
            // 不再自动恢复，必须人工检查后重启。
            state_ = State::OverTemp;
            emergencyOff();
            return;
        }
        overtempLatched_ = false;
        resetPid();
        Serial.printf("[H] 温度回落到 %.1f°C，恢复控温\n", tempF_);
    }
    if (overtempLatched_) {
        state_ = State::OverTemp;
        emergencyOff();
        return;
    }

    // ---------- 加热无效检测 ----------
    if (INEFFECTIVE_CHECK_ENABLE && !ineffective_) {
        const bool heatingHard = duty_ >= INEFFECTIVE_MIN_DUTY;
        if (heatingHard && tempF_ < targetC_ - 2.0f) {
            if (!effWindowActive_) {
                effWindowActive_ = true;
                effWindowStart_  = nowMs;
                effWindowTemp_   = tempF_;
            } else if ((uint32_t)(nowMs - effWindowStart_) >= INEFFECTIVE_WINDOW_MS) {
                const float rise = tempF_ - effWindowTemp_;
                if (rise < INEFFECTIVE_RISE_C) {
                    ineffective_ = true;
                    Serial.printf("[H] ⚠ 加热 %.0fs 温度只变化 %.2f°C（阈值 %.1f），"
                                  "判定加热无效：检查 NTC 是否贴住、加热片是否通电\n",
                                  INEFFECTIVE_WINDOW_MS / 1000.0f, rise, INEFFECTIVE_RISE_C);
                    state_ = State::Ineffective;
                    emergencyOff();
                    return;
                }
                // 有明显升温：重新开一个观察窗，继续盯
                effWindowStart_ = nowMs;
                effWindowTemp_  = tempF_;
            }
        } else {
            effWindowActive_ = false;
        }
    }
    if (ineffective_) {
        state_ = State::Ineffective;
        emergencyOff();
        return;
    }

    // ---------- PID ----------
    const float dt = CONTROL_PERIOD_MS / 1000.0f;
    float err = targetC_ - tempF_;
    if (fabsf(err) < PID_DEADBAND_C) err = 0.0f;

    // 软启动：限制上电初期的最大功率
    const float cap = softStartCap(nowMs);

    // 条件积分（抗积分饱和）：
    // 升温阶段输出一直顶在 100%，如果这时继续累加积分，到达目标后要靠反向误差
    // 慢慢把积分"卸载"下来，表现就是"到了目标还在继续爬"，而且爬得很慢。
    // 仿真里这一条会让 12 分钟末温从 40.2°C 一路爬到 50°C 以上。
    // 规则：输出已经在上限、误差还指向同一方向时，不积分。
    // wasCapped_ 由上一周期记录（软启动期间上限是斜坡，不能直接和 HEATER_MAX_DUTY 比）。
    const bool atFloor = duty_ <= 1e-4f;
    const bool canIntegrate = (err > 0.0f && !wasCapped_) || (err < 0.0f && !atFloor);

    if (canIntegrate && fabsf(err) < PID_I_BAND_C) {
        integral_ += err * dt;
        if (PID_KI > 0.0f) {
            const float iMax = PID_I_LIMIT / PID_KI;
            if (integral_ >  iMax) integral_ =  iMax;
            if (integral_ < -iMax) integral_ = -iMax;
        }
    }

    // 微分取"测量值的变化"而不是误差变化：目标温度是常量，两者等价，
    // 但测量微分在目标突变时不会有冲击。温度噪声大，再做一次低通。
    float dTerm = 0.0f;
    if (!isnan(lastTemp_)) {
        const float raw = -(tempF_ - lastTemp_) / dt;
        dFiltered_ += 0.2f * (raw - dFiltered_);
        dTerm = dFiltered_;
    }
    lastTemp_ = tempF_;

    float out = PID_KP * err + PID_KI * integral_ + PID_KD * dTerm;
    if (out > cap) out = cap;
    if (out < 0.0f) out = 0.0f;
    wasCapped_ = (out >= cap - 1e-4f);

    state_ = (err > PID_DEADBAND_C) ? State::Heating : State::Holding;
    applyDuty(out);
}

// ============================================================
const char* Heater::stateText() const {
    switch (state_) {
        case State::Disabled:     return "关闭";
        case State::Heating:      return "升温";
        case State::Holding:      return "恒温";
        case State::OverTemp:     return "超温";
        case State::SensorFault: return "传感器故障";
        case State::Ineffective:  return "加热无效";
        case State::Watchdog:     return "看门狗";
        case State::NotInstalled: return "NTC未安装";
        case State::Bench:        return "台架测试";
    }
    return "未知";
}
