#include "Battery.h"
#include "BatteryConfig.h"
#include <Arduino.h>

namespace {
    bool   configured      = false;
    bool   lowState        = false;
    bool   lowEventPending = false;
    float  filteredMv      = 0.0f;
    uint8_t percentVal  = 255;

    // 单节 LiPo 放电曲线（开路电压近似，负载下会偏低；按 3 个实测点校准更好）
    struct Point { float mv; float pct; };
    static const Point CURVE[] = {
        { 4200.0f, 100.0f },
        { 4000.0f,  80.0f },
        { 3850.0f,  60.0f },
        { 3700.0f,  40.0f },
        { 3550.0f,  20.0f },
        { 3400.0f,   8.0f },
        { 3300.0f,   0.0f }
    };

    float curveToPercent(float mv) {
        if (mv >= CURVE[0].mv) return 100.0f;
        if (mv <= CURVE[sizeof(CURVE) / sizeof(CURVE[0]) - 1].mv) return 0.0f;
        for (size_t i = 1; i < sizeof(CURVE) / sizeof(CURVE[0]); i++) {
            if (mv >= CURVE[i].mv) {
                float t = (mv - CURVE[i].mv) / (CURVE[i - 1].mv - CURVE[i].mv);
                return CURVE[i].pct + t * (CURVE[i - 1].pct - CURVE[i].pct);
            }
        }
        return 0.0f;
    }
}

namespace Battery {

void begin() {
    if (BATTERY_ADC_PIN < 0) return;
    analogReadResolution(12);
    analogSetPinAttenuation(BATTERY_ADC_PIN, ADC_11db);
    if (BATTERY_GATE_PIN >= 0) {
        pinMode(BATTERY_GATE_PIN, OUTPUT);
        digitalWrite(BATTERY_GATE_PIN, LOW);
    }
    configured = true;
}

void update() {
    if (!configured) return;

    if (BATTERY_GATE_PIN >= 0) {
        digitalWrite(BATTERY_GATE_PIN, HIGH);
        delay(2);   // 给分压节点充电
    }
    uint32_t sum = 0;
    for (uint8_t i = 0; i < BATTERY_SAMPLES; i++) {
        sum += analogReadMilliVolts(BATTERY_ADC_PIN);
        delay(1);
    }
    if (BATTERY_GATE_PIN >= 0) digitalWrite(BATTERY_GATE_PIN, LOW);

    // 分压中点悬空/贴轨视为接线异常，不报假电量
    float adcMv = (float)sum / BATTERY_SAMPLES;
    if (adcMv < 100.0f || adcMv > 3100.0f) {
        percentVal = 255;
        return;
    }
    float rawMv = adcMv * BATTERY_DIVIDER_RATIO;
    filteredMv = filteredMv <= 0.0f ? rawMv
               : filteredMv + BATTERY_ALPHA * (rawMv - filteredMv);

    int pct = (int)lroundf(curveToPercent(filteredMv));
    if (pct < 0) pct = 0;
    if (pct > 100) pct = 100;
    percentVal = (uint8_t)pct;

    if (pct <= BATTERY_LOW_PERCENT) {
        if (!lowState) { lowState = true; lowEventPending = true; }
    } else if (pct > BATTERY_LOW_PERCENT + 5) {
        lowState = false;   // 迟滞 5%，防止临界反复触发
    }
}

uint8_t percent() { return percentVal; }
float  voltageMv() { return filteredMv; }
bool   isLow() { return configured && percentVal != 255 && percentVal <= BATTERY_LOW_PERCENT; }

bool consumeLowEvent() {
    if (!lowEventPending) return false;
    lowEventPending = false;
    return true;
}

} // namespace Battery
