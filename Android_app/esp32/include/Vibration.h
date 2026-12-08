#pragma once
/* ============================================================================
 * Vibration.h — 非阻塞振动马达驱动
 *
 * 关键点：不要在 loop 里 delay() 等振动结束。50Hz 采样一旦被 delay 打断，
 * 姿态解算的 dt 就会忽大忽小，关节角跟着跳。这里用 millis() 计时。
 * ==========================================================================*/
#include <Arduino.h>

class Vibration {
public:
    void begin(uint8_t pin, bool activeHigh = true) {
        pin_        = pin;
        activeHigh_ = activeHigh;
        pinMode(pin_, OUTPUT);
        write(false);
    }

    /** 振动 ms 毫秒；重复调用会重新计时（后到先得）。 */
    void pulse(uint32_t ms) {
        if (ms == 0) return;
        dur_    = ms;
        start_  = millis();
        active_ = true;
        write(true);
    }

    /** 每轮 loop() 调一次。 */
    void update() {
        if (active_ && (millis() - start_) >= dur_) {
            active_ = false;
            write(false);
        }
    }

    bool busy() const { return active_; }

private:
    void write(bool on) {
        if (pin_ == 0xFF) return;
        const bool level = activeHigh_ ? on : !on;
        digitalWrite(pin_, level ? HIGH : LOW);
    }

    uint8_t  pin_        = 0xFF;
    bool     activeHigh_ = true;
    bool     active_     = false;
    uint32_t start_      = 0;
    uint32_t dur_        = 0;
};
