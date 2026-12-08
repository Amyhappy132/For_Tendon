#pragma once
/* ============================================================================
 * BleLink.h — ESP32-C3 侧 BLE 连接层（NimBLE-Arduino 2.x）
 *
 * 与 App 端 com.example.tendonai.ble.BleProtocol / BleManager 严格一一对应：
 *
 *   Service  4fafc201-1fb5-459e-8fcc-c5c9c331914b
 *   DATA     beb5483e-36e1-4688-b7f5-ea07361b26a8   READ | WRITE | NOTIFY
 *            ├─ App 订阅 CCCD 后收 64 字节姿态帧（含 roll/pitch）
 *            └─ App 写 1 字节 0x01 → 校准（把当前相对姿态记为零位）
 *   INS      0000ABCD-0000-1000-8000-00805F9B34FB   WRITE | INDICATE
 *            └─ App 写 12 字节 0xBB 指令帧 → 振动 / 位掩码指令
 *   广播名   "ESP32-C3"（App 按名字或 Service UUID 过滤）
 *   MTU      247（64 字节帧 + 3 字节 ATT 头，必须 ≥ 67；默认 23 会被分片）
 *
 * 注意 App 的写入用的是 WRITE_TYPE_DEFAULT（带响应），所以特征必须是
 * WRITE（不是 WRITE_NR），否则 Android 侧 writeCharacteristic 直接返回 false。
 *
 * ---------------------------------------------------------------------------
 * 用法（见 src/main.cpp）：
 *
 *   BleLink::bleOnCalibrate = []() { ... };
 *   BleLink::bleOnCommand   = [](uint32_t bits, uint32_t ms) { ... };
 *   BleLink::begin();
 *   ...
 *   BleLink::pushFrame(q0, q1, qJoint, jointDeg, counter++);
 *
 * API 版本：NimBLE-Arduino 2.5.x（回调签名带 NimBLEConnInfo&）。
 * 若你降到 1.x，需要把 onConnect/onWrite 的签名改回不带 ConnInfo 的版本，
 * 并把 server->start() 换成 pService->start()。
 * ==========================================================================*/
#include <Arduino.h>
#include <NimBLEDevice.h>
#include <cstdint>
#include <cstring>

namespace BleLink {

// ---------- 协议常量（必须与 BleProtocol.java 一致） ----------
static const char* SVC_UUID  = "4fafc201-1fb5-459e-8fcc-c5c9c331914b";
static const char* DATA_UUID = "beb5483e-36e1-4688-b7f5-ea07361b26a8";
static const char* INS_UUID  = "0000ABCD-0000-1000-8000-00805F9B34FB";

// 64 字节帧 + 3 字节 ATT 头 → MTU 至少 67，这里给到 247 留足余量
static const uint16_t REQ_MTU     = 247;
static const uint8_t  FRAME_LEN   = 64;
static const uint8_t  FRAME_HEAD  = 0xAA;
static const uint8_t  CMD_LEN     = 12;
static const uint8_t  CMD_HEAD    = 0xBB;
static const uint8_t  CMD_CALIB   = 0x01;
static const uint32_t BIT_VIBRATE = 1u << 1;   // 与 App 的 CMD_BIT_VIBRATE 一致

// ---------- 用户挂钩（在 setup() 里赋值） ----------
using CalibrateHook = void (*)();
using CommandHook   = void (*)(uint32_t bits, uint32_t vibrationMs);
static CalibrateHook bleOnCalibrate = nullptr;
static CommandHook   bleOnCommand   = nullptr;

// ---------- 连接状态 ----------
static NimBLEServer*         server    = nullptr;
static NimBLECharacteristic* dataChar  = nullptr;
static NimBLECharacteristic* insChar   = nullptr;
static volatile bool         connected = false;
static volatile bool         subscribed = false;
static volatile uint32_t     txCount   = 0;   // 已发出帧数，串口统计用

inline bool isConnected()  { return connected; }
inline bool isSubscribed() { return subscribed; }
inline uint32_t txFrames() { return txCount; }

// ---------- 服务端回调：连接 / 断开 ----------
class ServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* s, NimBLEConnInfo& info) override {
        connected  = true;
        subscribed = false;
        // 15~30ms 连接间隔，才跑得动 50Hz NOTIFY
        s->updateConnParams(info.getConnHandle(), 12, 24, 0, 200);
        Serial.println("[BLE] 已连接");
    }

    void onDisconnect(NimBLEServer* /*s*/, NimBLEConnInfo& /*info*/, int reason) override {
        connected  = false;
        subscribed = false;          // CCCD 订阅随连接一起丢失
        Serial.printf("[BLE] 已断开 reason=%d，重新广播\n", reason);
        NimBLEDevice::startAdvertising();   // 兜底：断开后必须重新广播
    }
};

// ---------- DATA 特征：校准写入 + NOTIFY 订阅状态 ----------
class DataCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& /*info*/) override {
        NimBLEAttValue v = c->getValue();
        if (v.size() >= 1 && v[0] == CMD_CALIB) {
            if (bleOnCalibrate) bleOnCalibrate();
            Serial.println("[BLE] 收到校准指令");
        } else if (v.size() >= 1) {
            Serial.printf("[BLE] DATA 收到未知指令 0x%02X\n", (unsigned)v[0]);
        }
    }

    void onSubscribe(NimBLECharacteristic* /*c*/, NimBLEConnInfo& /*info*/,
                     uint16_t subValue) override {
        // 0x0001 = NOTIFY, 0x0002 = INDICATE
        subscribed = (subValue & 0x0001) != 0;
        Serial.printf("[BLE] 通知订阅=%d (0x%04X)\n", (int)subscribed, subValue);
    }
};

// ---------- INS 特征：12 字节指令帧 ----------
class InsCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& /*info*/) override {
        NimBLEAttValue v = c->getValue();
        if (v.size() < CMD_LEN) {
            Serial.printf("[BLE] 指令帧太短: %u\n", (unsigned)v.size());
            return;
        }
        if (v[0] != CMD_HEAD) {
            Serial.printf("[BLE] 指令帧头错误: 0x%02X\n", (unsigned)v[0]);
            return;
        }

        // CRC8 = sum(byte[0..10]) & 0xFF，与 App 的 buildCommandFrame() 一致
        uint8_t crc = 0;
        for (int i = 0; i < CMD_LEN - 1; ++i) crc = (uint8_t)(crc + v[i]);
        if (crc != v[CMD_LEN - 1]) {
            Serial.printf("[BLE] 指令 CRC 不符: got 0x%02X want 0x%02X\n",
                          (unsigned)v[CMD_LEN - 1], (unsigned)crc);
            return;
        }

        uint32_t bits = 0, ms = 0;
        memcpy(&bits, v.data() + 1, 4);   // ESP32-C3 小端，与 App 的 LE 一致
        memcpy(&ms,   v.data() + 5, 4);   // 整数毫秒，不是 float
        Serial.printf("[BLE] 指令 bits=0x%08X ms=%u\n", (unsigned)bits, (unsigned)ms);

        if (bleOnCommand) bleOnCommand(bits, ms);
    }
};

// ---------- 初始化 ----------
inline bool begin(const char* deviceName) {
    NimBLEDevice::init(deviceName);
    NimBLEDevice::setMTU(REQ_MTU);          // 必须在连接建立前设置

    server = NimBLEDevice::createServer();
    server->setCallbacks(new ServerCallbacks());
    server->advertiseOnDisconnect(true);    // 断开后自动重开广播

    NimBLEService* svc = server->createService(SVC_UUID);

    dataChar = svc->createCharacteristic(
        DATA_UUID,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::NOTIFY);
    dataChar->setCallbacks(new DataCallbacks());
    dataChar->setValue((uint8_t)0x00);

    insChar = svc->createCharacteristic(
        INS_UUID,
        NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::INDICATE);
    insChar->setCallbacks(new InsCallbacks());

    server->start();                        // 2.x：一次启动所有 service

    NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
    adv->addServiceUUID(SVC_UUID);          // App 的第二种过滤方式
    adv->setName(deviceName);               // App 的第一种过滤方式
    adv->enableScanResponse(true);
    adv->setMinInterval(0x20);              // 32 × 0.625ms = 20ms
    adv->setMaxInterval(0x40);              // 64 × 0.625ms = 40ms
    NimBLEDevice::startAdvertising();

    Serial.printf("[BLE] 广播中：%s，MTU=%u\n", deviceName, (unsigned)REQ_MTU);
    return true;
}

// ---------- 推送 64 字节姿态帧 ----------
// q0 / q1 / qJoint 均为 {x,y,z,w}；jointDeg 为关节角；roll/pitch 为近端姿态欧拉角（度）
inline bool pushFrame(const float q0[4], const float q1[4],
                      const float qJoint[4], float jointDeg,
                      float roll, float pitch, uint16_t counter) {
    if (!connected || !subscribed || dataChar == nullptr) return false;

    uint8_t f[FRAME_LEN];
    f[0] = FRAME_HEAD;
    memcpy(f + 1,  q0,     16);
    memcpy(f + 17, q1,     16);
    memcpy(f + 33, qJoint, 16);
    memcpy(f + 49, &jointDeg, 4);
    f[53] = (uint8_t)(counter & 0xFF);
    f[54] = (uint8_t)(counter >> 8);
    memcpy(f + 55, &roll,  4);
    memcpy(f + 59, &pitch, 4);

    // CRC8 = 第 1~54 字节之和 mod 256（不含同步头，也不含 roll/pitch）
    uint8_t crc = 0;
    for (int i = 1; i <= 54; ++i) crc = (uint8_t)(crc + f[i]);
    f[63] = crc;

    const bool ok = dataChar->notify(f, FRAME_LEN);
    if (ok) ++txCount;
    return ok;
}

/** 便于在 App「手环连接」页看到信号/状态：由固件主动断开（调试用）。 */
inline void disconnectAll() {
    if (server != nullptr) server->disconnect(0);
}

}  // namespace BleLink
