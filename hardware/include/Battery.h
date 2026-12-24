#pragma once
#include <stdint.h>

/** 电池电压采样：未配置 BATTERY_ADC_PIN 时全部返回「未知」，保持老硬件零影响。 */
namespace Battery {
    void   begin();
    void   update();           // 1Hz 调用一次
    uint8_t percent();         // 0~100；255 = 未知（未配置或读数异常）
    float  voltageMv();        // 电池端电压 mV；0 = 未知
    bool   isLow();
    bool   consumeLowEvent();  // 跨越低电阈值时返回一次 true
}
