/* ============================================================================
 * TendonAI 手环固件（ESP32-C3 / PlatformIO）
 *
 * 数据流：
 *   两颗 MPU6050（近端 0x68 / 远端 0x69）
 *        ↓ I2C 400kHz，100Hz
 *   Mahony 姿态解算 → 各自绝对四元数 qProx / qDist
 *        ↓ qRel = qProx⁻¹ ⊗ qDist          （两段之间的相对姿态）
 *        ↓ qJoint = qZero⁻¹ ⊗ qRel         （扣掉"手腕伸直"零位）
 *   关节角 jointDeg + qJoint
 *        ↓ 每 2 帧取 1 帧 → 50Hz
 *   BLE NOTIFY 64 字节帧（含 roll/pitch）→ Android App
 *
 * App 下发的两种指令：
 *   0x01（写到 DATA）        → 校准，把当前 qRel 记为零位并写 NVS
 *   0xBB 12 字节（写到 INS）  → 位掩码；bit1 = 振动，后 4 字节是毫秒
 * ==========================================================================*/
#include <Arduino.h>
#include <Wire.h>
#include <Preferences.h>

#include "config.h"
#include "Mpu6050.h"
#include "Mahony.h"
#include "Quat.h"
#include "Vibration.h"
#include "BleLink.h"

// ---------------------------------------------------------------------------
// 全局对象
// ---------------------------------------------------------------------------
static Mpu6050     imuProx;      // 近端：前臂
static Mpu6050     imuDist;      // 远端：手背
static MahonyAhrs  ahrsProx;
static MahonyAhrs  ahrsDist;
static Vibration   motor;
static Preferences nvs;

// 零位：手腕伸直时 qRel 的取值
static float qZero[4] = {0.0f, 0.0f, 0.0f, 1.0f};
static bool  zeroValid = false;

// 从 BLE 回调（NimBLE 任务）传过来的标志，只在 loop 里消费
static volatile bool calibRequest = false;

// 运行状态
static float    gyroBiasProx[3] = {0, 0, 0};
static float    gyroBiasDist[3] = {0, 0, 0};
static bool     imuReady        = false;
static uint32_t lastRetryMs     = 0;
static uint32_t lastTickUs      = 0;
static uint16_t frameCounter    = 0;
static uint8_t  notifyDiv       = 0;
static float    lastJointDeg    = 0.0f;

// ---------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------
static void scanI2CBus() {
    Serial.print("[I2C] 扫描总线:");
    uint8_t found = 0;
    for (uint8_t a = 1; a < 127; ++a) {
        Wire.beginTransmission(a);
        if (Wire.endTransmission() == 0) {
            Serial.printf(" 0x%02X", a);
            ++found;
        }
    }
    if (found == 0) Serial.print("  (空)");
    Serial.println();
}

static void loadZero() {
    nvs.begin("tendonai", false);
    if (nvs.getBytesLength("qz") == (size_t)sizeof(qZero)) {
        nvs.getBytes("qz", qZero, sizeof(qZero));
        if (fabsf(quat::norm(qZero) - 1.0f) < 0.05f) {
            zeroValid = true;
            Serial.println("[CAL] 已载入上次保存的零位");
            return;
        }
    }
    quat::identity(qZero);
    zeroValid = false;
    Serial.println("[CAL] 无零位记录，将以启动姿态为零位");
}

static void saveZero() {
    nvs.putBytes("qz", qZero, sizeof(qZero));
    Serial.println("[CAL] 零位已写入 NVS");
}

/** 初始化两颗 IMU 并标定陀螺零偏；失败返回 false，由 loop 定期重试。 */
static bool startImus() {
    const bool okP = imuProx.begin(IMU_PROX_ADDR);
    const bool okD = imuDist.begin(IMU_DIST_ADDR);

    if (!okP || !okD) {
        Serial.println("[IMU] 初始化失败");
        if (!okP) Serial.printf("[IMU] 0x%02X 无响应：查 SDA=%d / SCL=%d / 3V3 / GND\n",
                                IMU_PROX_ADDR, PIN_I2C_SDA, PIN_I2C_SCL);
        if (!okD) Serial.printf("[IMU] 0x%02X 无响应：远端模块 AD0 必须接 3V3\n", IMU_DIST_ADDR);
        return false;
    }

    // 标定期间必须静止，否则零偏会把"手在动"当成漂移扣掉
    Serial.println("[IMU] 标定陀螺零偏，请保持手环静止…");
    delay(250);
    imuProx.calibrateGyro(GYRO_CALIB_SAMPLES, gyroBiasProx);
    imuDist.calibrateGyro(GYRO_CALIB_SAMPLES, gyroBiasDist);

    ahrsProx.initialized = false;
    ahrsDist.initialized = false;
    Serial.println("[IMU] 就绪");
    return true;
}

/** 近端姿态的 roll（度），绕 X 轴，范围 ±180。 */
static float rollDeg(const float q[4]) {
    return atan2f(2.0f * (q[3] * q[0] + q[1] * q[2]),
                  1.0f - 2.0f * (q[0] * q[0] + q[1] * q[1])) * (180.0f / (float)M_PI);
}

/** 近端姿态的 pitch（度），绕 Y 轴，范围 ±90。 */
static float pitchDeg(const float q[4]) {
    float s = 2.0f * (q[3] * q[1] - q[2] * q[0]);
    if (s > 1.0f) s = 1.0f;
    if (s < -1.0f) s = -1.0f;
    return asinf(s) * (180.0f / (float)M_PI);
}

// ---------------------------------------------------------------------------
// setup
// ---------------------------------------------------------------------------
void setup() {
    Serial.begin(115200);
    delay(300);
    Serial.println();
    Serial.printf("=== TendonAI 手环固件 %s ===\n", FW_VERSION);

    motor.begin(PIN_VIBRATION, VIBRATION_ACTIVE_HIGH);

    Wire.begin(PIN_I2C_SDA, PIN_I2C_SCL, I2C_CLOCK_HZ);
    Wire.setClock(I2C_CLOCK_HZ);
    scanI2CBus();

    loadZero();
    imuReady = startImus();

    BleLink::bleOnCalibrate = []() {
        calibRequest = true;       // 回调里不碰 I2C/滤波，交给 loop
    };
    BleLink::bleOnCommand = [](uint32_t bits, uint32_t ms) {
        if (bits & BleLink::BIT_VIBRATE) {
            motor.pulse(ms > 0 ? ms : 300);
        }
    };
    BleLink::begin(BLE_DEVICE_NAME);

    lastTickUs = micros();
    Serial.println("=== 启动完成，开始推送姿态帧 ===");
}

// ---------------------------------------------------------------------------
// loop：固定 100Hz 节拍，绝不 delay
// ---------------------------------------------------------------------------
void loop() {
    motor.update();

    // IMU 掉线时每 2s 重连一次，期间 BLE 保持可用（App 仍能连上）
    if (!imuReady) {
        if (millis() - lastRetryMs >= 2000) {
            lastRetryMs = millis();
            imuReady = startImus();
            lastTickUs = micros();
        }
        delay(2);
        return;
    }

    const uint32_t nowUs = micros();
    if ((uint32_t)(nowUs - lastTickUs) < (uint32_t)TICK_US) return;

    float dt = (nowUs - lastTickUs) * 1e-6f;
    lastTickUs = nowUs;
    if (dt <= 0.0f || dt > 0.1f) dt = 1.0f / (float)FUSION_HZ;   // 异常兜底

    // ---------- 1. 采样 ----------
    float aProx[3], gProx[3], aDist[3], gDist[3];
    if (!imuProx.read(aProx, gProx) || !imuDist.read(aDist, gDist)) {
        Serial.println("[IMU] 读取失败，准备重连");
        imuReady = false;
        return;
    }
    for (int i = 0; i < 3; ++i) {
        gProx[i] -= gyroBiasProx[i];
        gDist[i] -= gyroBiasDist[i];
    }

    // ---------- 2. 姿态解算 ----------
    ahrsProx.update(gProx, aProx, dt, MAHONY_KP, MAHONY_KI);
    ahrsDist.update(gDist, aDist, dt, MAHONY_KP, MAHONY_KI);

    // ---------- 3. 相对姿态与关节角 ----------
    float qInv[4], qRel[4];
    quat::conj(ahrsProx.q, qInv);
    quat::mul(qInv, ahrsDist.q, qRel);

    // 首次运行、且 NVS 里没有零位 → 以启动姿态为零位
    if (!zeroValid) {
        memcpy(qZero, qRel, sizeof(qZero));
        zeroValid = true;
        Serial.println("[CAL] 已用启动姿态作为零位");
    }

    // App 的「校准」按钮
    if (calibRequest) {
        calibRequest = false;
        memcpy(qZero, qRel, sizeof(qZero));
        saveZero();
        motor.pulse(120);          // 给用户一个触觉反馈
    }

    float qJoint[4];
    quat::conj(qZero, qInv);
    quat::mul(qInv, qRel, qJoint);
    quat::normalize(qJoint);

    const float jointDeg = quat::angleDeg(qJoint);
    lastJointDeg = jointDeg;

    // 近端（前臂）的 roll / pitch 一起发出去，App 用它们判断姿态是否合理
    const float roll  = rollDeg(ahrsProx.q);
    const float pitch = pitchDeg(ahrsProx.q);

    // ---------- 4. 每 2 帧发一帧 → 50Hz ----------
    if (++notifyDiv >= NOTIFY_DIVIDER) {
        notifyDiv = 0;
        BleLink::pushFrame(ahrsProx.q, ahrsDist.q, qJoint, jointDeg,
                           roll, pitch, frameCounter++);
    }

    // ---------- 5. 每秒一次串口统计 ----------
    static uint32_t statMs     = 0;
    static uint32_t statFrames = 0;
    ++statFrames;
    if (millis() - statMs >= 1000) {
        const uint32_t fps = statFrames * 1000UL / (millis() - statMs + 1);
        Serial.printf("[STAT] 角度 %5.1f°  roll=%6.1f  pitch=%6.1f  conn=%d sub=%d  fps=%lu  tx=%lu\n",
                      lastJointDeg, rollDeg(ahrsProx.q), pitchDeg(ahrsProx.q),
                      (int)BleLink::isConnected(),
                      (int)BleLink::isSubscribed(), (unsigned long)fps,
                      (unsigned long)BleLink::txFrames());
        statMs     = millis();
        statFrames = 0;
    }
}
