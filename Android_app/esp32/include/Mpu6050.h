#pragma once
/* ============================================================================
 * Mpu6050.h — MPU6050 最小驱动（寄存器级，不依赖任何第三方 IMU 库）
 *
 * 为什么自己写：PlatformIO 里 Adafruit_MPU6050 / MPU6050_tockn 版本差异大，
 * 引脚、量程、DMP 支持各不相同，换台机器容易编不过。这里只用到 14 字节
 * 突发读 + 4 个配置寄存器，200 行搞定，行为完全可控。
 *
 * 量程固定：加速度 ±2g（16384 LSB/g），陀螺 ±500 dps（65.5 LSB/dps）
 * ==========================================================================*/
#include <Arduino.h>
#include <Wire.h>

class Mpu6050 {
public:
    /** 初始化：复位 → 唤醒 → 配置量程与 DLPF → 校验 WHO_AM_I。 */
    bool begin(uint8_t addr);

    /** 突发读一帧。accel 单位 g，gyro 单位 °/s（未减零偏）。 */
    bool read(float accel[3], float gyro[3], float* tempC = nullptr);

    /** 静止标定陀螺零偏，结果存在内部，read() 不自动扣，由调用方减。 */
    bool calibrateGyro(uint16_t samples, float gyroBiasDps[3]);

    uint8_t address() const { return addr_; }
    bool    present() const { return present_; }

private:
    bool writeReg(uint8_t reg, uint8_t value);
    bool readRegs(uint8_t reg, uint8_t* buf, size_t len);

    uint8_t addr_    = 0x68;
    bool    present_ = false;
};

// ---------------------------------------------------------------------------
// 实现（header-only，避免多一个 .cpp）
// ---------------------------------------------------------------------------

inline bool Mpu6050::writeReg(uint8_t reg, uint8_t value) {
    Wire.beginTransmission(addr_);
    Wire.write(reg);
    Wire.write(value);
    return Wire.endTransmission() == 0;
}

inline bool Mpu6050::readRegs(uint8_t reg, uint8_t* buf, size_t len) {
    Wire.beginTransmission(addr_);
    Wire.write(reg);
    if (Wire.endTransmission(false) != 0) return false;
    if (Wire.requestFrom((uint16_t)addr_, (uint8_t)len) != len) return false;
    for (size_t i = 0; i < len; ++i) {
        if (Wire.available() == 0) return false;
        buf[i] = (uint8_t)Wire.read();
    }
    return true;
}

inline bool Mpu6050::begin(uint8_t addr) {
    addr_    = addr;
    present_ = false;

    // 1. 复位（PWR_MGMT_1 bit7 = DEVICE_RESET）
    if (!writeReg(0x6B, 0x80)) return false;
    delay(80);

    // 2. 校验身份。MPU6050 = 0x68；兼容部分国产替代/MPU6500(0x70/0x72)
    uint8_t who = 0;
    if (!readRegs(0x75, &who, 1)) return false;
    if (who != 0x68 && who != 0x69 && who != 0x70 && who != 0x72 && who != 0x98) {
        Serial.printf("[IMU] 0x%02X WHO_AM_I=0x%02X，不是 MPU6050\n", addr_, who);
        return false;
    }

    // 3. 唤醒并选 PLL 时钟（内部 8MHz 时钟抖动大）
    if (!writeReg(0x6B, 0x01)) return false;
    delay(10);

    // 4. 采样率 / 低通 / 量程
    writeReg(0x19, 0x00);   // SMPLRT_DIV = 0 → 1kHz 采样
    writeReg(0x1A, 0x03);   // DLPF_CFG = 3 → 陀螺 42Hz / 加速度 44Hz，压掉手抖高频
    writeReg(0x1B, 0x08);   // 陀螺 ±500 dps  (65.5 LSB/(°/s))
    writeReg(0x1C, 0x00);   // 加速度 ±2g     (16384 LSB/g)
    writeReg(0x38, 0x00);   // 关中断，我们轮询

    present_ = true;
    Serial.printf("[IMU] 0x%02X 就绪 (WHO_AM_I=0x%02X)\n", addr_, who);
    return true;
}

inline bool Mpu6050::read(float accel[3], float gyro[3], float* tempC) {
    uint8_t b[14];
    if (!readRegs(0x3B, b, 14)) {
        present_ = false;   // 掉线，让上层去重连
        return false;
    }

    const int16_t ax = (int16_t)((b[0]  << 8) | b[1]);
    const int16_t ay = (int16_t)((b[2]  << 8) | b[3]);
    const int16_t az = (int16_t)((b[4]  << 8) | b[5]);
    const int16_t t  = (int16_t)((b[6]  << 8) | b[7]);
    const int16_t gx = (int16_t)((b[8]  << 8) | b[9]);
    const int16_t gy = (int16_t)((b[10] << 8) | b[11]);
    const int16_t gz = (int16_t)((b[12] << 8) | b[13]);

    accel[0] = ax / 16384.0f;
    accel[1] = ay / 16384.0f;
    accel[2] = az / 16384.0f;

    gyro[0] = gx / 65.5f;
    gyro[1] = gy / 65.5f;
    gyro[2] = gz / 65.5f;

    if (tempC) *tempC = t / 340.0f + 36.53f;
    return true;
}

inline bool Mpu6050::calibrateGyro(uint16_t samples, float gyroBiasDps[3]) {
    if (!present_ || samples == 0) return false;

    double sum[3] = {0, 0, 0};
    float  a[3], g[3];
    uint16_t got = 0;

    for (uint16_t i = 0; i < samples; ++i) {
        if (!read(a, g)) return false;
        sum[0] += g[0];
        sum[1] += g[1];
        sum[2] += g[2];
        ++got;
        delay(2);
    }
    if (got == 0) return false;

    gyroBiasDps[0] = (float)(sum[0] / got);
    gyroBiasDps[1] = (float)(sum[1] / got);
    gyroBiasDps[2] = (float)(sum[2] / got);

    Serial.printf("[IMU] 0x%02X 零偏 %.2f / %.2f / %.2f dps\n", addr_,
                  gyroBiasDps[0], gyroBiasDps[1], gyroBiasDps[2]);
    return true;
}
