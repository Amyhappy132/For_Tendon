#include <Arduino.h>
#include <NimBLEDevice.h>
#include <Wire.h>
#include <math.h>
#include "Heater.h"
#include "AlertConfig.h"
#include "Battery.h"
// ============================================================
// BLE 服务 / 特征值 UUID（必须与 Android 端完全一致）
// ============================================================
#define SERVICE_UUID                "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define CHARACTERISTIC_UUID         "beb5483e-36e1-4688-b7f5-ea07361b26a8"
#define CHARACTERISTIC_UUID_FOR_INS "ABCD"
// 加热模块状态（只读 + 通知），不影响原有 0xAA 数据帧的解析
#define CHARACTERISTIC_UUID_HEATER  "ABCE"
// 姿势提醒状态（只读 + 通知），同样走独立特征
#define CHARACTERISTIC_UUID_ALERT   "ABCF"

// ============================================================
// 数据帧协议（与 Android BleManager 对齐）
//   [0]       = 0xAA                  同步头
//   [1..16]   = q0  : 4 × float32 LE  -> 近端(参考)传感器姿态四元数 (x,y,z,w)
//   [17..32]  = q1  : 4 × float32 LE  -> 远端(关节)传感器姿态四元数 (x,y,z,w)
//   [33..48]  = qJoint: 4 × float32 LE -> 纯铰链旋转（只含屈伸，已扣中立姿态）
//               渲染端直接拿它当铰链角，与 jointDeg 符号/大小完全一致
//   [49..52]  = jointDeg: float32 LE  -> 带符号屈伸角(度)，屈曲为正、背伸为负
//   [53..54]  = frame counter (uint16 LE, 每帧 +1)
//   [55..58]  = roll  float32 LE      -> 前臂侧偏(度)，相对中立姿态
//   [59..62]  = pitch float32 LE      -> 前臂俯仰(度)，相对中立姿态
//   [63]      = CRC8 = 第 1~54 字节之和 mod 256（不含头）
//   总长度 = 64 字节（MTU=64 可整帧发送）
//
// 设计要点：
//   - 每个 MPU6050 在 ESP32 本地以精准固定周期融合出自身绝对姿态四元数。
//   - 关节角 = 两段姿态之差：qRel = q1·conj(q0)。因为两块板共用重力参考、
//     陀螺零偏在"相减"时互相抵消，qRel 几乎不漂 —— 这是纯惯性 IMU 能做的最稳的量。
//   - 位移二次积分会漂，本场景不需要，已移除。
//   - 校准：开机若两端都静止 ~1s，自动把当前 qRel 记为中立姿态(关节角=0)；
//     手机端"校准"按钮写 0x01 触发随时重校准。
// ============================================================

//esp32端配置帧协议
//   [0]0xBB   同步头
//   [1..4]   bool commands 共32个bool
//   [5..8]   viration time float32
//   [11]    crc8
//================================================================

static const uint8_t FRAME_HEADER = 0xAA;
static const uint8_t FRAME_LEN    = 64;  // 基础帧：增加 roll/pitch 字段
// 原始 IMU 扩展帧（App 用 0xBE 命令开启后生效）：
//   [0..63]  与基础帧完全一致（老 App 仍可按 64 字节解析）
//   [64..75] s0 原始加速度 fax/fay/faz + 陀螺 fgx/fgy/fgz（6 × float32 LE）
//   [76..87] s1 同上（6 × float32 LE）
//   [88..110] 保留
//   [111]    CRC8 = sum[64..110]（[63] 仍为 sum[1..54]，保持向后兼容）
static const uint8_t FRAME_EXT_LEN  = 112;
static const uint8_t OFFSET_RAW_IMU = 64;
static const uint8_t OFFSET_CRC_EXT = 111;
static bool     rawImuEnabled    = false;  // 默认关闭，避免 MTU 较小的链路分包
static uint8_t  pendingEventCode = 0;      // 最近一次设备事件码（由 ABCF 状态帧带出）

// 采样 / 融合 / 回传周期：50Hz（dt 用 micros() 实测，精准无抖动）
static const uint32_t TICK_INTERVAL_MS = 20;

// ============================================================
// MPU6050（两个，I2C 改 AD0 地址区分）
// ============================================================
#define MPU0_ADDR 0x68   // AD0 = GND
#define MPU1_ADDR 0x69   // AD0 = VCC

static const float ACCEL_SENS   = 16384.0f;                 // ±2g -> LSB/g
static const float GYRO_SENS    = 131.0f;                   // ±250°/s -> LSB/(°/s)
static const float G_TO_MS2     = 9.80665f;                 // g -> m/s^2
static const float DEG_TO_RAD_F = 3.14159265358979f / 180.0f;  //和core自带的DEG_TO_RAD区分
static const float RAD_TO_DEG_F = 180.0f / 3.14159265358979f;

// ============================================================
// 融合算法参数（与单 IMU 版本一致，去掉了位移积分）
// ============================================================
static const float G             = 9.81f;
static const float LP            = 0.12f;    // 输入 EMA 低通
static const float GYRO_STATIC   = 0.20f;    // 静止检测：|陀螺| rad/s
static const float ACC_STATIC    = 0.60f;    // 静止检测：|合加速度-1g| m/s^2
static const int   STATIC_NEEDED = 20;       // 连续 ~0.4s 才算静止
static const float ACC_TILT      = 1.2f;     // 倾角修正窗口
static const float BETA_TILT     = 0.015f;   // 互补倾角修正强度
static const float GYRO_DEADBAND = 0.005f;   // 陀螺死区（抹零）

// ============================================================
// 关节角提取参数（v0.1.1 新增）
// ------------------------------------------------------------
// 关节角必须只取"绕铰链轴"的分量。原因：
//   纯惯性没有磁力计，yaw 不可观测，两个传感器各自的 yaw 漂移
//   不是共模的，会残留在相对姿态里。若用四元数模长(整条旋转角)
//   当关节角，板子明明水平不动，角度也会自己一路往上爬。
//
// FLEX_AXIS：屈伸轴，取近端传感器(0x68)的机体系。
//   0 = X，1 = Y，2 = Z。传感器平放、板子长边沿手臂时一般是 X。
// FLEX_SIGN：屈曲方向。装好后若"手腕下弯读成负数"，改成 -1.0f。
// ============================================================
static const int   FLEX_AXIS = 0;
static const float FLEX_SIGN = 1.0f;


// ============================================================
//振动参数
// ============================================================

int virpin = 3;
uint32_t vibrationTime = 0;     // 当前这一次脉冲的长度
bool isvibrating = false;
uint32_t lastvirbatetime;

// 理疗会话：按固定间隔重复「脉冲」，到时间自动收尾。
// App 里「脉冲时长」= 每次震多久，「理疗时长」= 一共做多久。
static const uint32_t VIB_PULSE_MIN_MS    = 50;
static const uint32_t VIB_PULSE_MAX_MS    = 5000;
static const uint32_t VIB_SESSION_MAX_S   = 1200;    // 20 分钟硬上限
static const uint32_t VIB_INTERVAL_MIN_MS = 2000;    // 两次脉冲至少隔 2s，别把马达连续烧
static const uint32_t VIB_INTERVAL_MAX_MS = 60000;

bool     vibSession    = false;
uint32_t vibSessionEnd = 0;
uint32_t vibNextPulse  = 0;
uint16_t vibPulseMs    = 300;
uint16_t vibIntervalMs = 3000;

// ============================================================
// 姿势提醒（久弯震动）运行时状态
// ------------------------------------------------------------
// 参数默认值在 include/AlertConfig.h，App 用 0xBD 帧运行时可改。
// ============================================================
static bool     alertEnabled   = ALERT_BOOT_ENABLE;
static float    alertThreshold = ALERT_THRESHOLD_DEG;
static uint32_t alertHoldMs    = ALERT_HOLD_MS;
static uint32_t alertPulseMs   = ALERT_PULSE_MS;

static bool     alertHigh      = false;   // 当前是否处于超限姿势
static bool     alertNotified  = false;   // 本次持续里是否已经震过（一次持续只提醒一次）
static uint32_t alertHighSince = 0;
static uint32_t alertHoldNow   = 0;       // 本次已持续多久（ms）
static uint8_t  alertCount     = 0;       // 本次上电以来的提醒次数
static float    alertLastDeg   = 0.0f;    // 最近一次关节角（状态帧用）

// 0xBC / 0xBD 设置帧的处理要访问 gHeater、pCharAlert（定义在后面），先声明
void applyTherapyFrame(const std::string& f);
void applyAlertFrame(const std::string& f);
void applyDiagnosticsFrame(const std::string& f);

// ============================================================
// 解析客户端的指令帧
// ============================================================
// 振动时长上限：坏帧 / 误码可能给出一个巨大的毫秒数，把马达一直开着。
static const uint32_t VIB_MAX_MS = 5000;

void resolveFrame(std::string frame){
    if (frame.size() < 12) return;
    if ((uint8_t)frame[0] != 0xBB) return;

    // 校验 CRC8（App 端 buildCommandFrame 按 sum[0..10] 算）
    uint8_t crc = 0;
    for (int i = 0; i < 11; i++) crc = (uint8_t)(crc + (uint8_t)frame[i]);
    if ((uint8_t)frame[11] != crc) {
        Serial.printf("[CMD] CRC 错误 %02X != %02X，已忽略\n",
                      (uint8_t)frame[11], crc);
        return;
    }

    uint32_t Rtime = 0;
    uint32_t ins = 0;
    memcpy(&Rtime,&frame[5],4);
    memcpy(&ins,&frame[1],4);

    if (Rtime > VIB_MAX_MS) Rtime = VIB_MAX_MS;   // 夹住，防止马达长转
    vibrationTime = Rtime;
    if (Rtime) vibPulseMs = (uint16_t)Rtime;      // 同时作为会话脉冲长度的默认值

    for(int i = 0;i<32;i++){
        if((ins >> i) & 1){
            switch (i)
            {
            case 1:
                isvibrating = true;
                lastvirbatetime = millis();
                break;
            
            default:
                break;
            }
        }
    }
    Serial.printf("收到的震动时间:%lu\n",(unsigned long)Rtime);
}

// ---- 单传感器融合状态 ----
struct Imu {
    float qx = 0, qy = 0, qz = 0, qw = 1;   // 姿态四元数
    float fgx = 0, fgy = 0, fgz = 0;         // 低通后陀螺
    float fax = 0, fay = 0, faz = 0;         // 低通后加速度
    float bgx = 0, bgy = 0, bgz = 0;         // 陀螺零偏（静止学习）
    bool  initialized = false;
    int   staticCount = 0;
    float roll = 0;                            //  roll angle (rad -> deg)
    float pitch = 0;                           //  pitch angle (rad -> deg)
};

static Imu s0, s1;

// 相对姿态与校准
static float qRel[4]  = {0, 0, 0, 1};
static float qCal[4]  = {0, 0, 0, 1};   // 中立姿态下的 qRel（关节角=0 参考）
static bool  calibrated    = false;
static bool  calibrateReq  = false;     // 手机写入 0x01 触发
static int   bootStillCnt  = 0;         // 开机静止计数（用于自动校准）
static float calRoll       = 0.0f;      // 中立姿态下近端传感器的 roll
static float calPitch      = 0.0f;      // 中立姿态下近端传感器的 pitch

// ============================================================
// 全局对象
// ============================================================
static NimBLECharacteristic* pCharacteristic = nullptr;
static NimBLECharacteristic* pCharacteristic_For_Ins = nullptr; 
static uint32_t lastTick = 0;
static uint32_t lastUs = 0;
static uint32_t lastDbg = 0;
static uint16_t frameCount = 0;   // monotonically increasing, wraps at 65536
static uint32_t diagFrames = 0;   // 诊断用：这一秒发出的帧数
static uint32_t diagI2cFail = 0;  // 诊断用：这一秒 I2C 读失败次数
static uint32_t diagNotifyFail = 0;  // 诊断用：这一秒 notify 返回 false 的次数
static int      i2cFailStreak  = 0;  // 连续 I2C 读失败次数（ABCF [14] 上报）
// 手机是否真的写了 CCCD 订阅通知。
// 必须单独跟踪：NimBLE 的 notify() 在没有任何订阅者时依然返回 true
// （内部走 ble_gatts_chr_updated，rc 恒为 0），只看返回值会误判成"发得很正常"。
static volatile bool     subscribed = false;

// 单机使用场景：同一时刻只允许一条连接。
// 手机侧超时重连时旧链路可能还没被回收，板子会同时挂着两条；
// notify() 只发给"订阅过的那条"（常常是已死的旧链路），手机端就永远收不到数据。
// 在 onConnect 里记下要踢掉的 handle，回主循环再执行（回调里直接断开不安全）。
static NimBLEServer*     gServer = nullptr;
static volatile uint16_t kickHandle = 0xFFFF;

// 连接参数迟滞检查：连上 3 秒后再看实际间隔，只在确实太慢时补一次请求
static volatile uint16_t activeHandle = 0xFFFF;
static bool     paramChecked = false;
static uint32_t paramCheckAt = 0;
static uint16_t connInterval = 0;    // 诊断用：协商到的连接间隔 (1.25ms)
static uint16_t connMtu = 0;         // 诊断用：协商到的 MTU

// ============================================================
// BLE 回调
// ============================================================
class MyServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo) override {
        // 打印"当前一共有几条连接"：
        // 手机侧超时重连时，如果旧连接没被及时回收，板子会同时挂着两条链路，
        // notify() 仍然只发给"订阅过的那条"（往往是已经死掉的那条），
        // 手机端表现就是「连着但一帧都收不到」。有这个计数一眼能看出来。
        uint8_t n = pServer->getConnectedCount();
        Serial.printf("设备已连接: %s  当前连接数=%u\n",
                      connInfo.getAddress().toString().c_str(), (unsigned)n);

        if (n > 1) {
            for (uint16_t h : pServer->getPeerDevices()) {
                if (h != connInfo.getConnHandle()) {
                    kickHandle = h;   // 回主循环里断开，避免在回调里重入协议栈
                    Serial.printf("[CONN] 旧连接 handle=%u 将被断开\n", h);
                }
            }
        }
        connMtu = connInfo.getMTU();
        connInterval = connInfo.getConnInterval();
        Serial.printf("[CONN] MTU=%u  interval=%u(%.1fms)\n",
                      connMtu, connInterval, connInterval * 1.25f);

        // 不在连接瞬间抢着改参数：手机连上后自己会请求一次（App 侧 HIGH 优先级），
        // 两边同时请求会让链路在最初几秒反复重协商（7.5→15→15ms），
        // 重协商期间的通知很容易丢。改成 3 秒后看实际间隔，太慢才补一次。
        activeHandle  = connInfo.getConnHandle();
        paramChecked  = false;
        paramCheckAt  = millis() + 3000;
    }
    void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
        // 打印断开原因，别只写"已断开"：
        //   0x08 连接监督超时（空口丢了、手机以为还连着）
        //   0x13 手机主动断开（App 关闭/重连/用户点刷新）
        //   0x3D MIC 校验失败（加密参数没协商好，重启后第一次配常常见）
        //   0x16 本机主动断开
        Serial.printf("设备已断开 reason=0x%02X (%d)，重新开始广播...\n", reason, reason);
        subscribed = false;      // 新的连接必须重新订阅，不能沿用上一次的状态
        activeHandle = 0xFFFF;
        paramChecked = false;
        connMtu = 0;
        connInterval = 0;
        NimBLEDevice::startAdvertising();
    }
    // 手机发起 ATT MTU 交换后真正生效的值在这里，onConnect 里读到的还是 23
    void onMTUChange(uint16_t MTU, NimBLEConnInfo& connInfo) override {
        connMtu = MTU;
        connInterval = connInfo.getConnInterval();
        Serial.printf("[CONN] MTU=%u  interval=%.1fms\n", MTU, connInterval * 1.25f);
    }
};

class MyCharCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* pC, NimBLEConnInfo& connInfo) override {
        std::string value = pC->getValue();
        if (!value.empty() && (value[0] == '1' || value[0] == 0x01)) {
            calibrateReq = true;   // 下一 tick 把当前 qRel 记为中立姿态
            Serial.println("收到校准指令：将当前姿态设为关节零位");
        }
    }

    // CCCD 被写入时才会触发。subValue: 0=关闭, 1=notify, 2=indicate。
    // 这是判断"手机到底有没有订阅上"的唯一可靠依据。
    void onSubscribe(NimBLECharacteristic* pC, NimBLEConnInfo& connInfo,
                     uint16_t subValue) override {
        subscribed = (subValue & 0x01) != 0;
        Serial.printf("[SUB] sub=%u  订阅%s（手机端订阅状态变化）\n",
                      subValue, subscribed ? "已开启" : "已关闭");
    }
};

class instrumentCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* pC, NimBLEConnInfo& connInfo) override {
        std::string value = pC->getValue();
        Serial.printf("[W] 收到写入 len=%u head=0x%02X\n",
                      (unsigned)value.size(),
                      value.empty() ? 0u : (unsigned)(uint8_t)value[0]);

        // 只认 0xBB 指令帧；以前还放过了字符 '1'，任意一字节指令都可能被当帧解析
        if (!value.empty() && (uint8_t)value[0] == 0xBB) {
            resolveFrame(value);                  //在回调中处理解析帧和指令
            Serial.println("收到帧");
        } else if (!value.empty() && (uint8_t)value[0] == 0xBC) {
            applyTherapyFrame(value);             // 理疗设置（温度 / 脉冲 / 会话）
        } else if (!value.empty() && (uint8_t)value[0] == 0xBD) {
            applyAlertFrame(value);               // 姿势提醒设置（开关 / 阈值 / 持续）
        } else if (!value.empty() && (uint8_t)value[0] == 0xBE) {
            applyDiagnosticsFrame(value);         // 原始 IMU 扩展帧开关（0xBE）
        }
    }
};

// ============================================================
// 小工具
// ============================================================
static float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

/** 角度卷绕到 (-180, 180] */
static float wrapDeg180(float d) {
    while (d > 180.0f) d -= 360.0f;
    while (d <= -180.0f) d += 360.0f;
    return d;
}

/** v' = q * v * q^-1（四元数旋转向量） */
static void rotByQuat(float qx, float qy, float qz, float qw,
                      float vx, float vy, float vz,
                      float& ox, float& oy, float& oz) {
    float tx = 2.0f * (qy * vz - qz * vy);
    float ty = 2.0f * (qz * vx - qx * vz);
    float tz = 2.0f * (qx * vy - qy * vx);
    ox = vx + qw * tx + (qy * tz - qz * ty);
    oy = vy + qw * ty + (qz * tx - qx * tz);
    oz = vz + qw * tz + (qx * ty - qy * tx);
}

/** out = a * b （四元数乘法，xyzw 顺序） */
static void quatMul(const float a[4], const float b[4], float out[4]) {
    float ax = a[0], ay = a[1], az = a[2], aw = a[3];
    float bx = b[0], by = b[1], bz = b[2], bw = b[3];
    out[0] = aw * bx + ax * bw + ay * bz - az * by;
    out[1] = aw * by - ax * bz + ay * bw + az * bx;
    out[2] = aw * bz + ax * by - ay * bx + az * bw;
    out[3] = aw * bw - ax * bx - ay * by - az * bz;
}

/** out = conj(q) */
static void quatConj(const float q[4], float out[4]) {
    out[0] = -q[0]; out[1] = -q[1]; out[2] = -q[2]; out[3] = q[3];
}

/** 四元数主旋转角（度），范围 [0,180] */
static float quatAngleDeg(const float q[4]) {
    float w = fabsf(q[3]);
    if (w > 1.0f) w = 1.0f;
    return 2.0f * acosf(w) * 180.0f / 3.14159265358979f;
}

/**
 * 取 q 在指定轴上的旋转分量（度，带符号）。
 *
 * 与 quatAngleDeg 的区别：quatAngleDeg 是整条旋转的模长，会把 yaw 漂移
 * 一起算进去；这里只读旋转矩阵里与该轴相关的那两项，等价于把旋转投影到
 * 铰链轴上，因此 yaw 漂移再大也不影响屈伸角。
 *
 * 推导（axis=X）：绕 X 转 θ 时 R[2][1]=sinθ、R[1][2]=-sinθ、R[1][1]+R[2][2]=2cosθ
 *   θ = atan2(R[2][1]-R[1][2], R[1][1]+R[2][2])
 */
static float hingeAngleDeg(const float q[4], int axis) {
    const float x = q[0], y = q[1], z = q[2], w = q[3];
    const float r00 = 1.0f - 2.0f * (y * y + z * z);
    const float r01 = 2.0f * (x * y - w * z);
    const float r02 = 2.0f * (x * z + w * y);
    const float r10 = 2.0f * (x * y + w * z);
    const float r11 = 1.0f - 2.0f * (x * x + z * z);
    const float r12 = 2.0f * (y * z - w * x);
    const float r20 = 2.0f * (x * z - w * y);
    const float r21 = 2.0f * (y * z + w * x);
    const float r22 = 1.0f - 2.0f * (x * x + y * y);

    float s, c;
    switch (axis) {
        case 1:  s = r02 - r20; c = r00 + r22; break;   // Y
        case 2:  s = r10 - r01; c = r00 + r11; break;   // Z
        default: s = r21 - r12; c = r11 + r22; break;   // X
    }
    if (fabsf(s) < 1e-9f && fabsf(c) < 1e-9f) return 0.0f;
    return atan2f(s, c) * RAD_TO_DEG_F;
}

/** 由轴角构造四元数（度），xyzw */
static void quatFromAxis(float ax, float ay, float az, float deg, float out[4]) {
    const float half = deg * DEG_TO_RAD_F * 0.5f;
    const float s = sinf(half);
    out[0] = ax * s;
    out[1] = ay * s;
    out[2] = az * s;
    out[3] = cosf(half);
}

/** 由 ZYX 欧拉角（度）构造四元数，xyzw */
static void quatFromEuler(float rollDeg, float pitchDeg, float yawDeg, float out[4]) {
    const float cr = cosf(rollDeg  * DEG_TO_RAD_F * 0.5f);
    const float sr = sinf(rollDeg  * DEG_TO_RAD_F * 0.5f);
    const float cp = cosf(pitchDeg * DEG_TO_RAD_F * 0.5f);
    const float sp = sinf(pitchDeg * DEG_TO_RAD_F * 0.5f);
    const float cy = cosf(yawDeg   * DEG_TO_RAD_F * 0.5f);
    const float sy = sinf(yawDeg   * DEG_TO_RAD_F * 0.5f);
    out[0] = sr * cp * cy - cr * sp * sy;
    out[1] = cr * sp * cy + sr * cp * sy;
    out[2] = cr * cp * sy - sr * sp * cy;
    out[3] = cr * cp * cy + sr * sp * sy;
}

/**
 * 用加速度计直接对齐初始姿态（yaw 取 0）。
 *
 * 为什么必须这么做：滤波器若从 identity 起步，靠 BETA_TILT=0.015 一点点往真值爬，
 * 时间常数约 1.3s，而开机自动校准在 1s 时就执行了 —— 校准瞬间记下的是"还没收敛的
 * 相对姿态"，之后即使收敛了，jointDeg 也会留下一个几度到十几度的固定偏置。
 *
 * 推导（body->world，ZYX，yaw=0）：a_body = (-g sin p, g sin r cos p, g cos r cos p)
 *   roll  = atan2(ay, az)
 *   pitch = asin(-ax / |a|)
 */
static bool resetFromAccel(Imu& s, float ax, float ay, float az) {
    const float amag = sqrtf(ax * ax + ay * ay + az * az);
    if (!(amag > 0.5f * G && amag < 1.5f * G)) return false;   // 明显在动，先不对齐
    const float roll  = atan2f(ay, az) * RAD_TO_DEG_F;
    float sinp = -ax / amag;
    sinp = clampf(sinp, -1.0f, 1.0f);
    const float pitch = asinf(sinp) * RAD_TO_DEG_F;
    float q[4];
    quatFromEuler(roll, pitch, 0.0f, q);
    s.qx = q[0]; s.qy = q[1]; s.qz = q[2]; s.qw = q[3];
    s.roll = roll;
    s.pitch = pitch;
    return true;
}

// ============================================================
// 读取单个 MPU6050（按地址）并换算：ax,ay,az(m/s²)；gx,gy,gz(rad/s)
// ============================================================
bool readImu(uint8_t addr, float& ax, float& ay, float& az, float& gx, float& gy, float& gz) {
    Wire.beginTransmission(addr);
    Wire.write(0x3B);            // ACCEL_XOUT_H
    if (Wire.endTransmission(false) != 0) {
        // 事务没收尾时，接收缓冲里可能留着上一次的半截数据；
        // 不清掉的话下一帧会从错位的字节开始读，角速度直接变成跳变值。
        while (Wire.available()) Wire.read();
        return false;
    }
    if (Wire.requestFrom((int)addr, 14) != 14) {
        while (Wire.available()) Wire.read();   // 同上：丢弃残包，避免错位
        return false;
    }

    int16_t axr = (int16_t)(Wire.read() << 8 | Wire.read());
    int16_t ayr = (int16_t)(Wire.read() << 8 | Wire.read());
    int16_t azr = (int16_t)(Wire.read() << 8 | Wire.read());
    Wire.read(); Wire.read();    // 丢弃温度
    int16_t gxr = (int16_t)(Wire.read() << 8 | Wire.read());
    int16_t gyr = (int16_t)(Wire.read() << 8 | Wire.read());
    int16_t gzr = (int16_t)(Wire.read() << 8 | Wire.read());

    ax = axr / ACCEL_SENS * G_TO_MS2;
    ay = ayr / ACCEL_SENS * G_TO_MS2;
    az = azr / ACCEL_SENS * G_TO_MS2;
    gx = gxr / GYRO_SENS * DEG_TO_RAD_F;
    gy = gyr / GYRO_SENS * DEG_TO_RAD_F;
    gz = gzr / GYRO_SENS * DEG_TO_RAD_F;
    return true;
}

/**
 * 带重试的 IMU 读取。
 *
 * 串口实测：两块传感器会"整秒同时失败"（fail0/1=1/1 与正常秒交替），
 * 单次事务失败就放弃会让这一秒一帧都发不出去。这里在 1ms 内重试 3 次，
 * 绝大多数瞬态错误都能救回来；真掉线时才交给 recoverI2c() 重建总线。
 */
static bool readImuRetry(uint8_t addr, float& ax, float& ay, float& az,
                         float& gx, float& gy, float& gz) {
    for (int i = 0; i < 3; i++) {
        if (readImu(addr, ax, ay, az, gx, gy, gz)) return true;
        delayMicroseconds(300);
    }
    return false;
}

// ============================================================
// 核心：单传感器一步融合
// ============================================================
static void imuStep(Imu& s, float dt, float ax, float ay, float az, float gx, float gy, float gz) {
    if (!isfinite(ax) || !isfinite(ay) || !isfinite(az) ||
        !isfinite(gx) || !isfinite(gy) || !isfinite(gz)) return; //没用就丢
    if (fabsf(gx) > 50 || fabsf(gy) > 50 || fabsf(gz) > 50) return;
    if (fabsf(ax) > 200 || fabsf(ay) > 200 || fabsf(az) > 200) return;

    if (!s.initialized) {
        s.fgx = gx; s.fgy = gy; s.fgz = gz;
        s.fax = ax; s.fay = ay; s.faz = az;
        s.bgx = gx; s.bgy = gy; s.bgz = gz;
        // 第一帧就用重力对齐，避免从 identity 慢慢爬（那会让开机校准记错零位）
        resetFromAccel(s, ax, ay, az);
        s.initialized = true;
        return;
    }

    // 1) 低通滤波
    s.fgx += (gx - s.fgx) * LP; s.fgy += (gy - s.fgy) * LP; s.fgz += (gz - s.fgz) * LP;
    s.fax += (ax - s.fax) * LP; s.fay += (ay - s.fay) * LP; s.faz += (az - s.faz) * LP;

    float amag = sqrtf(s.fax * s.fax + s.fay * s.fay + s.faz * s.faz); //加速度

    // 2) 静止检测
    bool stationary = fabsf(s.fgx) < GYRO_STATIC && fabsf(s.fgy) < GYRO_STATIC &&
                      fabsf(s.fgz) < GYRO_STATIC && fabsf(amag - G) < ACC_STATIC;
    if (stationary) s.staticCount++; else s.staticCount = 0;
    bool isStatic = s.staticCount > STATIC_NEEDED;

    // 3) 静止时慢速学习陀螺零偏
    if (isStatic) {
        s.bgx += (s.fgx - s.bgx) * 0.01f;
        s.bgy += (s.fgy - s.bgy) * 0.01f;
        s.bgz += (s.fgz - s.bgz) * 0.01f;
    }

    // 4) 姿态：陀螺积分（静止时冻结）
    float wx = s.fgx - s.bgx, wy = s.fgy - s.bgy, wz = s.fgz - s.bgz;  //角速度
    if (fabsf(wx) < GYRO_DEADBAND) wx = 0;
    if (fabsf(wy) < GYRO_DEADBAND) wy = 0;
    if (fabsf(wz) < GYRO_DEADBAND) wz = 0;  //防抖
    if (!isStatic && (wx != 0 || wy != 0 || wz != 0)) {
        float wlen = sqrtf(wx * wx + wy * wy + wz * wz);  //角速度大小
        float ha = wlen * dt * 0.5f;
        float sh = sinf(ha) / wlen;  // sin(半角)/|ω|，给下面构造 dq 用
        float dqx = wx * sh, dqy = wy * sh, dqz = wz * sh, dqw = cosf(ha);  //构造积分四元数

        float nx = s.qw * dqx + s.qx * dqw + s.qy * dqz - s.qz * dqy;
        float ny = s.qw * dqy - s.qx * dqz + s.qy * dqw + s.qz * dqx;
        float nz = s.qw * dqz + s.qx * dqy - s.qy * dqw + s.qz * dqx;
        float nw = s.qw * dqw - s.qx * dqx - s.qy * dqy - s.qz * dqz; 
        float inv = 1.0f / sqrtf(nx * nx + ny * ny + nz * nz + nw * nw); 
        s.qx = nx * inv; s.qy = ny * inv; s.qz = nz * inv; s.qw = nw * inv; //归一化
    }

    // 5) 互补倾角修正（roll/pitch 绝对化；yaw 无磁力计交给陀螺） 用重力修复
    if (fabsf(amag - G) < ACC_TILT) {
        float inv = 1.0f / (amag + 1e-9f);
        float mx = s.fax * inv, my = s.fay * inv, mz = s.faz * inv;  // 实测"上"
        float prx, pry, prz;
        rotByQuat(s.qx, s.qy, s.qz, -s.qw, 0.0f, 0.0f, -1.0f, prx, pry, prz); // 预测重力方向
        float tx = -mx, ty = -my, tz = -mz;                          // 实测重力方向
        // 修正轴 = t × pr（实测重力 → 预测重力）
        // 关键：q 是 body->world，右乘 dq 时重力向量是按 dq^-1 转的，
        // 所以轴必须取 t×pr 才能把预测值推向实测值。若取 pr×t，
        // 修正方向整个反过来，误差会指数发散（40° 会被推到 -99°）。
        // 复现：python tools/fusion_sim.py 的 A/B 两组。
        float crx = ty * prz - tz * pry;
        float cry = tz * prx - tx * prz;
        float crz = tx * pry - ty * prx;
        float clen = sqrtf(crx * crx + cry * cry + crz * crz);
        if (clen > 1e-6f) {
        float dot = clampf(prx*tx + pry*ty + prz*tz, -1.0f, 1.0f);
        float ang = acosf(dot) * BETA_TILT;

        // 限幅，防止单帧大修正
        const float MAX_CORR = 0.5f * DEG_TO_RAD_F;
        if (ang > MAX_CORR) ang = MAX_CORR;

        float sh = sinf(ang * 0.5f) / clen;

        // 轴取 t × pr，机体系
        float dqx = crx * sh;
        float dqy = cry * sh;
        float dqz = crz * sh;
        float dqw = cosf(ang * 0.5f);

        // q_new = q * dq（右乘）
        float nqx = s.qw*dqx + s.qx*dqw + s.qy*dqz - s.qz*dqy;
        float nqy = s.qw*dqy - s.qx*dqz + s.qy*dqw + s.qz*dqx;
        float nqz = s.qw*dqz + s.qx*dqy - s.qy*dqx + s.qz*dqw;
        float nqw = s.qw*dqw - s.qx*dqx - s.qy*dqy - s.qz*dqz;

        float nrm = 1.0f / sqrtf(nqx*nqx + nqy*nqy + nqz*nqz + nqw*nqw);
        s.qx = nqx*nrm;
        s.qy = nqy*nrm;
        s.qz = nqz*nrm;
        s.qw = nqw*nrm;
}
    }

    // 自愈：被毒化就复位
    if (!(isfinite(s.qx) && isfinite(s.qy) && isfinite(s.qz) && isfinite(s.qw))) {
        s.qx = 0; s.qy = 0; s.qz = 0; s.qw = 1;
    }

    // 6) 计算欧拉角：roll 和 pitch (不包含 yaw)
    float sinr_cosp = 2.0f * (s.qw * s.qx + s.qy * s.qz);
    float cosr_cosp = 1.0f - 2.0f * (s.qx * s.qx + s.qy * s.qy);
    s.roll = atan2f(sinr_cosp, cosr_cosp) * RAD_TO_DEG_F;

    float sinp = 2.0f * (s.qw * s.qy - s.qz * s.qx);
    if (fabsf(sinp) >= 1.0f) {
        s.pitch = copysignf(90.0f, sinp) * RAD_TO_DEG_F; // 万向锁
    } else {
        s.pitch = asinf(sinp) * RAD_TO_DEG_F;
    }
}

// ============================================================
// 构造帧并发送（64 字节）
//   qJoint / jointDeg —— 纯铰链屈伸（已扣中立姿态）
//   roll / pitch      —— 近端传感器姿态相对中立姿态的偏差（度）
// ============================================================
void sendFrame(const float qJoint[4], float jointDeg, float roll, float pitch) {
    uint8_t frame[FRAME_EXT_LEN];
    memset(frame, 0, sizeof(frame));   // 未写到的字节必须是 0，不能留栈上垃圾
    frame[0] = FRAME_HEADER;

    memcpy(&frame[1],  &s0.qx, 4);
    memcpy(&frame[5],  &s0.qy, 4);
    memcpy(&frame[9],  &s0.qz, 4);
    memcpy(&frame[13], &s0.qw, 4);

    memcpy(&frame[17], &s1.qx, 4);
    memcpy(&frame[21], &s1.qy, 4);
    memcpy(&frame[25], &s1.qz, 4);
    memcpy(&frame[29], &s1.qw, 4);

    // 关节相对姿态（已扣中立姿态）：渲染端直接作铰链弯角，与 jointDeg 完全一致。
    // 这样方块不再裹两块板子的安装偏角，起点是"直的"，只画真实的关节弯角。
    memcpy(&frame[33], &qJoint[0], 4);
    memcpy(&frame[37], &qJoint[1], 4);
    memcpy(&frame[41], &qJoint[2], 4);
    memcpy(&frame[45], &qJoint[3], 4);

    memcpy(&frame[49], &jointDeg, 4);

    // [55..58] = roll：前臂侧偏（度）
    memcpy(&frame[55], &roll, 4);
    // [59..62] = pitch：前臂俯仰（度）
    memcpy(&frame[59], &pitch, 4);

    uint16_t fc = frameCount++;
    frame[53] = (uint8_t)(fc & 0xFF);
    frame[54] = (uint8_t)((fc >> 8) & 0xFF);

    // [63] = CRC8 over bytes 1~54 (exclude header at index 0)
    // 注：CRC 仅覆盖 bytes 1~54 (原始传感器数据)，不包含 roll/pitch
    uint8_t crc = 0;
    for (uint8_t i = 1; i <= 54; i++) {
        crc = (crc + frame[i]) & 0xFF;
    }
    frame[63] = crc;

    if (rawImuEnabled) {
        // App 通过 0xBE 开启：追加两片 MPU6050 的低通原始 acc/gyro，供冲击频谱与加速度差计算
        const float raw[12] = {
            s0.fax, s0.fay, s0.faz, s0.fgx, s0.fgy, s0.fgz,
            s1.fax, s1.fay, s1.faz, s1.fgx, s1.fgy, s1.fgz
        };
        for (uint8_t i = 0; i < 12; i++) {
            memcpy(&frame[OFFSET_RAW_IMU + i * 4], &raw[i], 4);
        }
        uint8_t crcExt = 0;
        for (uint8_t i = OFFSET_RAW_IMU; i < OFFSET_CRC_EXT; i++) {
            crcExt = (crcExt + frame[i]) & 0xFF;
        }
        frame[OFFSET_CRC_EXT] = crcExt;
    }

    pCharacteristic->setValue(frame, rawImuEnabled ? FRAME_EXT_LEN : FRAME_LEN);
    if (!pCharacteristic->notify()) diagNotifyFail++;
}

// ============================================================
// 加热模块
// ============================================================
static Heater gHeater;
static NimBLECharacteristic* pCharHeater = nullptr;
// 姿势提醒状态（ABCF）。和 ABCE 一样是独立特征，App 不订阅也不影响原有功能。
static NimBLECharacteristic* pCharAlert  = nullptr;

// 加热状态帧（独立特征，14 字节，MTU 23 下也能单包发完）：
//   [0..3]  温度 float32 LE（无效时为 NaN）
//   [4..7]  目标温度 float32 LE
//   [8..11] 实际占空比 float32 LE（0~1）
//   [12]    状态枚举（见 Heater::State）
//   [13]    CRC8 = 前 13 字节之和 mod 256
static void sendHeaterStatus() {
    if (pCharHeater == nullptr) return;

    uint8_t buf[14];
    float t  = gHeater.temperatureC();
    float tg = gHeater.targetC();
    float d  = gHeater.duty();
    memcpy(&buf[0],  &t,  4);
    memcpy(&buf[4],  &tg, 4);
    memcpy(&buf[8],  &d,  4);
    buf[12] = (uint8_t)gHeater.state();

    uint8_t crc = 0;
    for (uint8_t i = 0; i < 13; i++) crc = (uint8_t)(crc + buf[i]);
    buf[13] = crc;

    pCharHeater->setValue(buf, sizeof(buf));
    pCharHeater->notify();   // 与 0xAA 帧同理：无订阅者时返回值也不可靠，不计入诊断
}

// ============================================================
// 0xBC 理疗设置帧（16 字节，WRITE 到 INS 特征）
//   原来的 0xBB 帧一个字节都没动，App 继续可以只发 0xBB。
//   [0]      0xBC
//   [1]      flags: bit0 热敷开, bit1 热敷关, bit2 开始振动会话, bit3 停止振动
//   [2]      目标温度 °C（0 = 不修改）
//   [3..4]   脉冲时长 ms u16 LE（0 = 不修改）
//   [5..6]   会话时长 s  u16 LE（0 = 10 分钟）
//   [7..8]   脉冲间隔 s  u16 LE（0 = 保持上次）
//   [9..14]  保留
//   [15]     CRC8 = sum[0..14] mod 256
//
// 为什么单独开一个帧而不是塞进 0xBB：0xBB 只剩 2 个保留字节，
// 塞不下「温度 + 脉冲 + 会话 + 间隔」四项，硬塞会把老固件解析搞错。
// ============================================================
void applyTherapyFrame(const std::string& f) {
    if (f.size() < 16) { Serial.println("[T] 帧长不足 16，忽略"); return; }

    uint8_t crc = 0;
    for (int i = 0; i < 15; i++) crc = (uint8_t)(crc + (uint8_t)f[i]);
    if ((uint8_t)f[15] != crc) {
        Serial.printf("[T] CRC 错误 %02X != %02X，已忽略\n", (uint8_t)f[15], crc);
        return;
    }

    const uint8_t flags   = (uint8_t)f[1];
    const uint8_t targetC = (uint8_t)f[2];
    uint16_t pulseMs = 0, sessionSec = 0, intervalSec = 0;
    memcpy(&pulseMs,     f.data() + 3, 2);
    memcpy(&sessionSec,  f.data() + 5, 2);
    memcpy(&intervalSec, f.data() + 7, 2);

    if (pulseMs) {
        uint32_t v = pulseMs;
        if (v < VIB_PULSE_MIN_MS) v = VIB_PULSE_MIN_MS;
        if (v > VIB_PULSE_MAX_MS) v = VIB_PULSE_MAX_MS;
        vibPulseMs = (uint16_t)v;
    }
    if (intervalSec) {
        uint32_t v = (uint32_t)intervalSec * 1000u;
        if (v < VIB_INTERVAL_MIN_MS) v = VIB_INTERVAL_MIN_MS;
        if (v > VIB_INTERVAL_MAX_MS) v = VIB_INTERVAL_MAX_MS;
        vibIntervalMs = (uint16_t)v;
    }

    if (targetC)          gHeater.setTargetC((float)targetC);
    if (flags & 0x01)     { gHeater.setEnabled(true);  pendingEventCode = 2; }
    if (flags & 0x02)     { gHeater.setEnabled(false); pendingEventCode = 2; }

    const uint32_t now = millis();
    if (flags & 0x04) {
        uint32_t s = sessionSec ? sessionSec : 600;
        if (s > VIB_SESSION_MAX_S) s = VIB_SESSION_MAX_S;
        vibSession    = true;
        pendingEventCode = 6;
        vibSessionEnd = now + s * 1000u;
        vibNextPulse  = now;            // 立刻来第一下，用户按了就有反馈
        Serial.printf("[T] 会话开始 %lus：脉冲 %ums，间隔 %ums\n",
                      (unsigned long)s, (unsigned)vibPulseMs, (unsigned)vibIntervalMs);
    }
    if (flags & 0x08) {
        vibSession  = false;
        isvibrating = false;
        digitalWrite(virpin, LOW);
        Serial.println("[T] 已停止振动");
    }

    if ((flags & 0x01) && !gHeater.ntcPresent()) {
        pendingEventCode = 4;
        Serial.println("[T] 注意：NTC 未安装/断线，热敷不会启动（状态会显示 NTC未安装）");
    }
}


// 0xBE 诊断扩展设置帧（16 字节，WRITE 到 INS 特征）
//   [0]      0xBE
//   [1]      flags: bit0 开启 0xAA 原始 IMU 扩展帧(112B) / bit1 关闭
//   [2..14]  保留
//   [15]     CRC8 = sum[0..14] mod 256
void applyDiagnosticsFrame(const std::string& f) {
    if (f.size() < 16) { Serial.println("[D] 帧长不足 16，忽略"); return; }
    uint8_t crc = 0;
    for (int i = 0; i < 15; i++) crc = (uint8_t)(crc + (uint8_t)f[i]);
    if ((uint8_t)f[15] != crc) {
        Serial.printf("[D] CRC 错误 %02X != %02X，已忽略\n", (uint8_t)f[15], crc);
        return;
    }
    const uint8_t flags = (uint8_t)f[1];
    if (flags & 0x01) rawImuEnabled = true;
    if (flags & 0x02) rawImuEnabled = false;
    Serial.printf("[D] 原始 IMU 扩展帧 %s（%u 字节/帧）\n",
                  rawImuEnabled ? "开启" : "关闭",
                  (unsigned)(rawImuEnabled ? FRAME_EXT_LEN : FRAME_LEN));
}

// ============================================================
// 姿势提醒（久弯震动）
// ------------------------------------------------------------
// 判断放在固件里，不依赖手机：手机放兜里、App 被后台杀掉、甚至没连 App，
// 只要戴着装置，超限姿势保持够久就会震一下。
//
// 触发（任一项持续满足）：
//   |关节屈伸角| >= alertThreshold（App 可设 15~60°，默认 40°）
//   |前臂侧偏|   >= 20°（与 App 的「不良」判据一致）
//   |前臂俯仰|   >= 35°
// 持续 >= alertHoldMs（默认 5s）→ 振 alertPulseMs（默认 600ms）。
//
// 一次持续只提醒一次：震过之后必须等姿势回到「阈值 - 3°」以下才重新武装，
// 否则伏案工作时会每隔几秒震一次。
// ============================================================

static void resetPostureAlert() {
    alertHigh      = false;
    alertNotified  = false;
    alertHighSince = 0;
    alertHoldNow   = 0;
}

/**
 * 每个采样节拍调用一次。joint/roll/pitch 都是「相对校准零位」的角度。
 * 调用方必须保证数据有效（两块 IMU 都读到、且已完成校准），
 * 数据无效时调 resetPostureAlert()，不要拿 0° 当"姿势正常"。
 */
static void updatePostureAlert(uint32_t now, float joint, float roll, float pitch) {
    alertLastDeg = joint;

    if (!alertEnabled) {
        resetPostureAlert();
        return;
    }

    const float d = fabsf(joint);
    const float r = fabsf(roll);
    const float p = fabsf(pitch);

    const bool over = (d >= alertThreshold)
                   || (r >= ALERT_ROLL_LIMIT_DEG)
                   || (p >= ALERT_PITCH_LIMIT_DEG);

    if (!alertHigh) {
        if (!over) {
            alertHoldNow = 0;
            return;
        }
        alertHigh      = true;
        alertNotified  = false;
        alertHighSince = now;
        alertHoldNow   = 0;
        return;                      // 从下一个节拍开始计时
    }

    // 滞回：三项都回到「阈值 - 3°」以下才算这次超限结束
    const bool cleared = (d <= alertThreshold - ALERT_EXIT_HYST_DEG)
                      && (r <= ALERT_ROLL_LIMIT_DEG - ALERT_EXIT_HYST_DEG)
                      && (p <= ALERT_PITCH_LIMIT_DEG - ALERT_EXIT_HYST_DEG);
    if (cleared) {
        resetPostureAlert();
        return;
    }

    alertHoldNow = now - alertHighSince;
    if (alertNotified || alertHoldNow < alertHoldMs) return;

    // 正在做理疗（会话震动或单次脉冲）就先不叠加，等马达空下来再提醒
    if (vibSession || isvibrating) return;

    vibrationTime   = alertPulseMs;
    isvibrating     = true;
    lastvirbatetime = now;
    alertNotified   = true;
    pendingEventCode = 1;               // 姿势提醒振动事件
    if (alertCount < 255) alertCount++;

    Serial.printf("[P] 姿势超限 %.1fs（关节 %+.1f° 侧偏 %+.1f° 俯仰 %+.1f°）→ 震动 %lums，本次上电第 %u 次\n",
                  alertHoldNow / 1000.0f, joint, roll, pitch,
                  (unsigned long)alertPulseMs, (unsigned)alertCount);
}

// 姿势提醒状态帧（ABCF，16 字节，1Hz）
//   [0]      flags: bit0 已开启 / bit1 当前超限 / bit2 本次已提醒 / bit3 理疗会话中
//   [1]      阈值（°）
//   [2]      持续时间设定（s）
//   [3]      本次上电以来的提醒次数
//   [4..5]   当前已持续 ms uint16 LE（超过 65.5s 封顶）
//   [6..7]   提醒脉冲 ms uint16 LE
//   [8..11]  当前关节角 float32 LE
//   [12]     最近一次设备事件码（0=无 1=姿势提醒振动 2=热敷变化 3=校准完成
//            4=NTC 未安装 5=I2C 连续失败 6=理疗会话 7=手动振动命令 8=低电量），发完清零
//   [13]     电量百分比（255=未知；接好 VBAT 分压并在 BatteryConfig.h 配置引脚后生效）
//   [14]     i2cFailStreak 当前值（0~255）
//   [15]     CRC8 = sum[0..14] mod 256
static void sendAlertStatus() {
    if (pCharAlert == nullptr) return;

    uint8_t buf[16] = {0};
    uint8_t flags = 0;
    if (alertEnabled)  flags |= 0x01;
    if (alertHigh)     flags |= 0x02;
    if (alertNotified) flags |= 0x04;
    if (vibSession)    flags |= 0x08;

    buf[0] = flags;
    buf[1] = (uint8_t)lroundf(alertThreshold);
    buf[2] = (uint8_t)(alertHoldMs / 1000);
    buf[3] = alertCount;

    uint16_t hold  = (uint16_t)(alertHoldNow > 65535u ? 65535u : alertHoldNow);
    uint16_t pulse = (uint16_t)alertPulseMs;
    memcpy(&buf[4], &hold,  2);
    memcpy(&buf[6], &pulse, 2);

    float deg = alertLastDeg;
    memcpy(&buf[8], &deg, 4);

    buf[12] = pendingEventCode;
    buf[13] = Battery::percent();                   // 255=未知（未接电池采样电路）
    buf[14] = (uint8_t)(i2cFailStreak > 255 ? 255 : i2cFailStreak);
    pendingEventCode = 0;                           // 本次事件已随状态帧发出

    uint8_t crc = 0;
    for (uint8_t i = 0; i < 15; i++) crc = (uint8_t)(crc + buf[i]);
    buf[15] = crc;

    pCharAlert->setValue(buf, sizeof(buf));
    pCharAlert->notify();
}

// 0xBD 姿势提醒设置帧（16 字节，WRITE 到 INS 特征）
//   [0]      0xBD
//   [1]      flags: bit0 开启, bit1 关闭, bit2 清零提醒次数
//   [2]      阈值 °（0 = 不修改，15~60）
//   [3]      持续时间 s（0 = 不修改，2~60）
//   [4..5]   提醒脉冲 ms u16 LE（0 = 不修改，200~3000）
//   [6..14]  保留
//   [15]     CRC8 = sum[0..14] mod 256
void applyAlertFrame(const std::string& f) {
    if (f.size() < 16) { Serial.println("[P] 帧长不足 16，忽略"); return; }

    uint8_t crc = 0;
    for (int i = 0; i < 15; i++) crc = (uint8_t)(crc + (uint8_t)f[i]);
    if ((uint8_t)f[15] != crc) {
        Serial.printf("[P] CRC 错误 %02X != %02X，已忽略\n", (uint8_t)f[15], crc);
        return;
    }

    const uint8_t flags = (uint8_t)f[1];
    const uint8_t th    = (uint8_t)f[2];
    const uint8_t holdS = (uint8_t)f[3];
    uint16_t pulse = 0;
    memcpy(&pulse, f.data() + 4, 2);

    bool changed = false;

    if (th) {
        const float v = clampf((float)th, ALERT_THRESHOLD_MIN, ALERT_THRESHOLD_MAX);
        if (v != alertThreshold) { alertThreshold = v; changed = true; }
    }
    if (holdS) {
        uint32_t v = (uint32_t)holdS * 1000u;
        if (v < ALERT_HOLD_MIN_MS) v = ALERT_HOLD_MIN_MS;
        if (v > ALERT_HOLD_MAX_MS) v = ALERT_HOLD_MAX_MS;
        if (v != alertHoldMs) { alertHoldMs = v; changed = true; }
    }
    if (pulse) {
        uint32_t v = pulse;
        if (v < ALERT_PULSE_MIN_MS) v = ALERT_PULSE_MIN_MS;
        if (v > ALERT_PULSE_MAX_MS) v = ALERT_PULSE_MAX_MS;
        alertPulseMs = (uint16_t)v;
    }

    if (flags & 0x01) { alertEnabled = true;  changed = true; }
    if (flags & 0x02) { alertEnabled = false; changed = true; }
    if (flags & 0x04) { alertCount = 0; }

    // 参数一变，正在计时的这一次作废，否则用旧阈值进的事件会按新阈值判退出
    if (changed) resetPostureAlert();

    Serial.printf("[P] 设置：%s  阈值 %.0f°  持续 %.1fs  脉冲 %lums\n",
                  alertEnabled ? "开启" : "关闭", alertThreshold,
                  alertHoldMs / 1000.0f, (unsigned long)alertPulseMs);
}


// ============================================================
// 初始化 BLE
// ============================================================
void initBle() {
    NimBLEDevice::init("ESP32-C3");

    NimBLEServer* pServer = NimBLEDevice::createServer();
    gServer = pServer;
    pServer->setCallbacks(new MyServerCallbacks());

    NimBLEService* pService = pServer->createService(SERVICE_UUID);

    pCharacteristic = pService->createCharacteristic(
        CHARACTERISTIC_UUID,
        NIMBLE_PROPERTY::READ |
        NIMBLE_PROPERTY::WRITE |
        NIMBLE_PROPERTY::NOTIFY
    );

    pCharacteristic->setCallbacks(new MyCharCallbacks());
    pCharacteristic->setValue("Hello NimBLE");
    
    pCharacteristic_For_Ins = pService->createCharacteristic(
        CHARACTERISTIC_UUID_FOR_INS,
        NIMBLE_PROPERTY::INDICATE |
        NIMBLE_PROPERTY::WRITE
    );

    pCharacteristic_For_Ins->setCallbacks(new instrumentCallbacks());

    // 加热状态：只读 + 通知，App 未订阅时对原有功能零影响
    pCharHeater = pService->createCharacteristic(
        CHARACTERISTIC_UUID_HEATER,
        NIMBLE_PROPERTY::READ |
        NIMBLE_PROPERTY::NOTIFY
    );

    // 姿势提醒状态：只读 + 通知，1Hz 推 16 字节（开关/阈值/已持续/次数/当前角度）
    pCharAlert = pService->createCharacteristic(
        CHARACTERISTIC_UUID_ALERT,
        NIMBLE_PROPERTY::READ |
        NIMBLE_PROPERTY::NOTIFY
    );

    NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
    pAdvertising->addServiceUUID(SERVICE_UUID);
    pAdvertising->setName("ESP32-C3");
    pAdvertising->setMinInterval(160);   // 100ms
    pAdvertising->setMaxInterval(160);

    NimBLEDevice::setMTU(247);
    
    pAdvertising->start();

    Serial.println("BLE 广播已启动，等待连接...");
}

// I2C 时钟：默认 400kHz。杜邦线较长 / 传感器供电偏弱时总线会撑不住，
// 自愈逻辑会在反复掉线后自动降速（见 recoverI2c）。
// 两块 MPU6050 挂在同一条杜邦线总线，400kHz 在长线下会周期性整秒读失败
// （串口实测 fail0/1=1/1 与正常秒交替）。默认降到 100kHz 换取稳定，
// 50Hz 读取 2×14 字节的带宽完全够用。
static uint32_t i2cClockHz = 100000;

/**
 * 把一块 MPU6050 的必要寄存器写一遍。
 * 抽出来是为了让「开机初始化」和「I2C 掉线后的自愈」复用同一份配置，
 * 避免两处寄存器值不一致。
 */
static bool mpuConfigure(uint8_t addr) {
    static const uint8_t regs[5][2] = {
        {0x6B, 0x00},   // PWR_MGMT_1：唤醒（清 SLEEP）
        {0x1C, 0x00},   // ACCEL_CONFIG：±2g
        {0x1B, 0x00},   // GYRO_CONFIG：±250°/s
        {0x1A, 0x03},   // CONFIG：数字低通 44Hz(acc)/42Hz(gyro)
        {0x19, 0x09},   // SMPLRT_DIV：1kHz/(1+9)=100Hz
    };
    bool ok = true;
    for (int i = 0; i < 5; i++) {
        Wire.beginTransmission(addr);
        Wire.write(regs[i][0]);
        Wire.write(regs[i][1]);
        if (Wire.endTransmission() != 0) ok = false;
    }
    return ok;
}

// ============================================================
// 初始化两个 MPU6050（同一 I2C 总线，不同地址）
// ============================================================
void initMpu() {
    Wire.begin(8, 9);    // SDA=8, SCL=9（ESP32-C3）
    Wire.setClock(i2cClockHz);
    Wire.setTimeout(5);  // 单字节事务最多等 5ms，避免总线卡死拖住整个 50Hz 循环

    // MPU6050 上电后要一点时间才响应 WHO_AM_I；立即读会得到 0x00，
    // 容易被误判成"没焊好"。等 20ms 再报，和后面的寄存器配置分开看。
    delay(20);

    // 先报一遍 WHO_AM_I：远端那块 AD0 没接 3V3 时只会看到 0x68，接线问题一眼可见
    uint8_t addrs[2] = { MPU0_ADDR, MPU1_ADDR };
    for (uint8_t addr : addrs) {
        uint8_t who = 0;
        Wire.beginTransmission(addr);
        Wire.write(0x75);
        if (Wire.endTransmission(false) == 0 && Wire.requestFrom((int)addr, 1) == 1) {
            who = (uint8_t)Wire.read();
        }
        Serial.printf("[MPU] addr=0x%02X WHO_AM_I=0x%02X %s\n",
                      addr, who, (who == 0x68 || who == 0x70 || who == 0x98) ? "OK" : "未识别");
    }

    for (uint8_t addr : addrs) {
        mpuConfigure(addr);
    }
    delay(100);
}

// ============================================================
// I2C 自愈
// ------------------------------------------------------------
// 实测（5 分钟串口记录）：设备跑到 ~132 秒时 I2C 突然开始连续返回 Error -1，
// 之后再也没有恢复，BLE 还连着但一帧都发不出去 —— App 那边表现成"数据冻住"。
// 原因通常是总线被从机拉低（传感器供电抖动 / 杜邦线接触不良）导致控制器卡死，
// 单纯重试 readImu 是救不回来的，必须：
//   1) 用 9 个 SCL 时钟把卡在半途的从机"顶"出当前字节（释放 SDA）；
//   2) end() 掉重新 begin()，让控制器重新初始化；
//   3) 重写一遍 MPU6050 寄存器（掉线期间寄存器可能被复位）。
//
// 策略：连续失败 10 次（≈200ms）先静默 500ms（避免 50Hz 刷屏把串口灌满），
//       每秒最多重建一次总线；10 秒内反复掉 3 次就把时钟从 400kHz 降到 100kHz。
// ============================================================
static uint32_t i2cCooldownUntil = 0;
static uint32_t i2cRecoverAt     = 0;
static uint32_t i2cLastRecoverAt = 0;
static int      i2cRecoverBurst  = 0;

/** 从机把 SDA 拉低不放时，手动打时钟把它顶出来（标准 I2C 总线恢复流程）。 */
static void i2cBusClear() {
    pinMode(9, OUTPUT);          // SCL
    pinMode(8, INPUT_PULLUP);    // SDA
    for (int i = 0; i < 9; i++) {
        digitalWrite(9, LOW);  delayMicroseconds(5);
        digitalWrite(9, HIGH); delayMicroseconds(5);
    }
    // 补一个 STOP：SCL 高电平期间 SDA 由低变高
    pinMode(8, OUTPUT);
    digitalWrite(8, LOW);  delayMicroseconds(5);
    digitalWrite(9, HIGH); delayMicroseconds(5);
    digitalWrite(8, HIGH); delayMicroseconds(5);
    pinMode(8, INPUT_PULLUP);
}

static void recoverI2c() {
    uint32_t now = millis();
    // 10 秒内反复掉线 → 线材/供电撑不住 400kHz，降速换稳定性
    if (now - i2cLastRecoverAt < 10000) i2cRecoverBurst++;
    else i2cRecoverBurst = 1;
    i2cLastRecoverAt = now;
    if (i2cRecoverBurst >= 3 && i2cClockHz > 100000) {
        i2cClockHz = 100000;
        Serial.println("[I2C] 10s 内反复掉线，时钟降到 100kHz");
    }

    Serial.printf("[I2C] 连续读失败，重建总线（clock=%lukHz）\n",
                  (unsigned long)(i2cClockHz / 1000));
    Wire.end();
    i2cBusClear();
    Wire.begin(8, 9);
    Wire.setClock(i2cClockHz);
    Wire.setTimeout(5);

    const bool okA = mpuConfigure(MPU0_ADDR);
    const bool okB = mpuConfigure(MPU1_ADDR);
    if (!okA || !okB) {
        Serial.printf("[I2C] 重配失败 0x%02X=%d 0x%02X=%d（检查供电/接线）\n",
                      MPU0_ADDR, (int)okA, MPU1_ADDR, (int)okB);
    }
    delay(5);
}

//震动功能

inline void vibratea(){
    digitalWrite(virpin,HIGH);
}
inline void unviratea(){
    digitalWrite(virpin,LOW);
}
void smart_virbate(uint32_t now){
    // ---------- 理疗会话调度 ----------
    // 会话期间每隔 vibIntervalMs 起一次 vibPulseMs 的脉冲；到点自动收尾。
    // 用有符号差值比较，millis() 回绕时也不会误判。
    if (vibSession) {
        if ((int32_t)(now - vibSessionEnd) >= 0) {
            vibSession = false;
            Serial.println("[T] 会话结束，振动已停止");
        } else if (!isvibrating && (int32_t)(now - vibNextPulse) >= 0) {
            vibrationTime   = vibPulseMs;
            isvibrating     = true;
            lastvirbatetime = now;
            vibNextPulse    = now + vibIntervalMs;
        }
    }

    if(isvibrating){
        vibratea();
        if((now - lastvirbatetime) > vibrationTime){
            isvibrating = false;
            unviratea();
        }
    }
}
void setup() {
    // 先把振动脚初始化为低电平：GPIO3 复位后是悬空的，马达驱动管输入浮空时
    // 可能被感应电平点一下，表现为开机瞬间"嗡"一声。初始化顺序提到最前面。
    pinMode(virpin, OUTPUT);
    digitalWrite(virpin, LOW);

    // 加热 MOS 栅极同理，而且后果更严重：悬空导通就是一直全功率加热。
    // 这里在 Serial / I2C 初始化之前就把它钉死在关断电平。
    pinMode(HEATER_PWM_PIN, OUTPUT);
    digitalWrite(HEATER_PWM_PIN, HEATER_ACTIVE_HIGH ? LOW : HIGH);

    Serial.begin(115200);
    Serial.println("ESP32-C3 双 MPU6050 关节姿态检测启动...");

    gHeater.begin();
    Battery::begin();
    initMpu();
    initBle();

    lastTick = millis();
    lastUs = micros();
}

void loop() {
    uint32_t now = millis();

    // 加热控制独立于 IMU 节拍：loop 里下面那个 `return` 会让 50Hz 之外的
    // 迭代直接跳过，如果把 update 放在 return 之后，控温就变成每秒几次了。
    gHeater.update(now);

    // 新连接进来时发现还有旧链路：在主循环里断开，避免污染新连接的通知
    if (kickHandle != 0xFFFF && gServer != nullptr) {
        uint16_t h = kickHandle;
        kickHandle = 0xFFFF;
        gServer->disconnect(h);
        Serial.printf("[CONN] 已断开旧连接 handle=%u\n", h);
    }

    // 连上 3 秒后检查一次实际连接间隔：手机已经按 HIGH 优先级降到 7.5~15ms 就不用管；
    // 若还是默认的 30~50ms（部分 ROM 会忽略请求），再补一次 15~30ms 的请求。
    if (!paramChecked && activeHandle != 0xFFFF
            && (int32_t)(now - paramCheckAt) >= 0) {
        paramChecked = true;
        if (connInterval > 20) {          // 单位 1.25ms，>20 即 >25ms
            gServer->updateConnParams(activeHandle, 12, 24, 0, 600);
            Serial.printf("[CONN] 间隔偏大 %.1fms，主动请求 15~30ms\n", connInterval * 1.25f);
        } else {
            Serial.printf("[CONN] 间隔 %.1fms 已够快，不再改参数\n", connInterval * 1.25f);
        }
    }

    if (now - lastTick < TICK_INTERVAL_MS) {
        smart_virbate(now);
        delay(1);          // 让出 CPU 1ms
        return;
    }
    lastTick = now;

    // dt 用 micros() 实测 —— 精准、无 BLE 抖动
    uint32_t us = micros();
    float dt = (us - lastUs) * 1e-6f;
    lastUs = us;
    if (!(dt > 0.001f && dt < 0.05f)) dt = 0.02f;

    float a[2][3] = {}, g[2][3] = {};
    bool ok0 = false, ok1 = false;

    // 冷却期内不碰总线：一颗传感器彻底掉线时，50Hz 重试会让串口每秒刷 50 行长错误，
    // 把 115200 带宽占满，连正常日志都看不到。
    const bool attempted = (now >= i2cCooldownUntil);
    if (attempted) {
        ok0 = readImuRetry(MPU0_ADDR, a[0][0], a[0][1], a[0][2], g[0][0], g[0][1], g[0][2]);
        // 两块传感器背靠背事务偶发失败，中间留 100us 让总线释放。
        delayMicroseconds(100);
        ok1 = readImuRetry(MPU1_ADDR, a[1][0], a[1][1], a[1][2], g[1][0], g[1][1], g[1][2]);
        if (ok0 && ok1) {
            i2cFailStreak = 0;
        } else {
            diagI2cFail++;
            if (i2cFailStreak < 100) i2cFailStreak++;
        }
    }

    float jointDeg = 0.0f, rollOut = 0.0f, pitchOut = 0.0f, totalDeg = 0.0f;
    float ax3 = 0.0f, ay3 = 0.0f, az3 = 0.0f;   // 三个轴的投影，仅诊断用

    if (!ok0 || !ok1) {
        // 没有可信姿态，提醒计时作废：不能拿上一次的角度继续累计
        resetPostureAlert();

        // 连续失败到阈值才重建总线。加了 readImuRetry 后，偶发单次错误
        // 不会再触发重建；阈值从 10 提到 25，避免"重建完又立刻失败"的震荡。
        if (attempted && i2cFailStreak == 25) pendingEventCode = 5;
        if (attempted && i2cFailStreak >= 25) {
            i2cCooldownUntil = now + 800;   // 800ms 内不再碰总线，压掉错误刷屏
            if (now - i2cRecoverAt >= 1000) {
                i2cRecoverAt = now;
                recoverI2c();
            }
        }
    } else {
        imuStep(s0, dt, a[0][0], a[0][1], a[0][2], g[0][0], g[0][1], g[0][2]);
        imuStep(s1, dt, a[1][0], a[1][1], a[1][2], g[1][0], g[1][1], g[1][2]);

        if (s0.initialized && s1.initialized) {
            // 相对姿态 qRel = q1 · conj(q0)
            float q0arr[4] = { s0.qx, s0.qy, s0.qz, s0.qw };
            float q0c[4]; quatConj(q0arr, q0c);
            float q1arr[4] = { s1.qx, s1.qy, s1.qz, s1.qw };
            quatMul(q1arr, q0c, qRel);

            // 校准：手机写 0x01 立即校准；否则开机两端都静止 ~1s 自动校准
            bool bothStatic = s0.staticCount > STATIC_NEEDED && s1.staticCount > STATIC_NEEDED;
            if (calibrateReq) {
                memcpy(qCal, qRel, sizeof(qRel));
                calRoll = s0.roll; calPitch = s0.pitch;
                calibrated = true;
                calibrateReq = false;
                pendingEventCode = 3;
                Serial.println("[CAL] 已重校准：当前姿态 = 关节零位");
            } else if (!calibrated && bothStatic) {
                bootStillCnt++;
                if (bootStillCnt > 75) {   // ~1.5s
                    memcpy(qCal, qRel, sizeof(qRel));
                    calRoll = s0.roll; calPitch = s0.pitch;
                    bootStillCnt = 0;
                    calibrated = true;
                    pendingEventCode = 3;
                    Serial.println("[CAL] 开机自动校准：当前姿态 = 关节零位");
                }
            } else if (bothStatic) {
                bootStillCnt = 0;
            }

            // 相对姿态（已扣中立姿态）
            float qCalC[4]; quatConj(qCal, qCalC);
            float qJointRaw[4]; quatMul(qRel, qCalC, qJointRaw);

            // 关节角只取绕铰链轴的分量；整条旋转模长会把 yaw 漂移算进去
            jointDeg = FLEX_SIGN * hingeAngleDeg(qJointRaw, FLEX_AXIS);
            totalDeg = quatAngleDeg(qJointRaw);       // 仅用于诊断
            ax3 = hingeAngleDeg(qJointRaw, 0);
            ay3 = hingeAngleDeg(qJointRaw, 1);
            az3 = hingeAngleDeg(qJointRaw, 2);

            // 只把屈伸这一层回传，避免 yaw 漂移被渲染成"扭腕"
            float axis[3] = { 0.0f, 0.0f, 0.0f };
            axis[FLEX_AXIS] = 1.0f;
            float qHinge[4]; quatFromAxis(axis[0], axis[1], axis[2], jointDeg, qHinge);

            // 前臂姿态 = 近端传感器相对中立姿态的偏差
            if (calibrated) {
                rollOut  = wrapDeg180(s0.roll  - calRoll);
                pitchOut = wrapDeg180(s0.pitch - calPitch);
                // 姿势提醒必须在 50Hz 节拍里判：1Hz 判会把「5 秒」变成 5~6 秒，
                // 也抓不到两次诊断之间恢复过又弯回去的情况。
                updatePostureAlert(now, jointDeg, rollOut, pitchOut);
            } else {
                resetPostureAlert();   // 未校准的角度没有意义
            }

            sendFrame(qHinge, jointDeg, rollOut, pitchOut);
            diagFrames++;
        }
    }

    // ---------- 1Hz 诊断输出（串口调试的唯一依据） ----------
    if (now - lastDbg >= 1000) {
        lastDbg = now;

        // ---------- 加热模块诊断（1Hz） ----------
        // 温度无效时打印 ---- 而不是上一次的值：传感器掉了不能看起来还正常。
        {
            const float t = gHeater.temperatureC();
            if (isnan(t)) {
                Serial.printf("[H] temp=  ----  target=%5.1f  duty=%3.0f%%  adc=%umV  state=%s\n",
                              gHeater.targetC(), gHeater.duty() * 100.0f,
                              (unsigned)gHeater.lastMilliVolts(), gHeater.stateText());
            } else {
                Serial.printf("[H] temp=%5.1f  target=%5.1f  duty=%3.0f%%  adc=%umV  R=%5.1fk  state=%s\n",
                              t, gHeater.targetC(), gHeater.duty() * 100.0f,
                              (unsigned)gHeater.lastMilliVolts(),
                              gHeater.ntcOhm() / 1000.0f, gHeater.stateText());
            }
            sendHeaterStatus();
        }

        // ---------- 电池采样 + 姿势提醒诊断（1Hz） ----------
        Battery::update();
        if (Battery::consumeLowEvent()) {
            pendingEventCode = 8;
            Serial.printf("[B] 低电量告警：%u%% (%.0fmV)\n",
                          (unsigned)Battery::percent(), Battery::voltageMv());
        }
        sendAlertStatus();
        if (alertEnabled) {
            Serial.printf("[P] alert=on  hold=%.1f/%.1fs  over=%d  joint=%+.1f  count=%u\n",
                          alertHoldNow / 1000.0f, alertHoldMs / 1000.0f,
                          (int)alertHigh, alertLastDeg, (unsigned)alertCount);
        }
        if (diagFrames > 0) {
            Serial.printf("[A] joint=%+6.1f  tot=%5.1f  xyz=(%+6.1f %+6.1f %+6.1f)  rOut=%+5.1f pOut=%+5.1f  cal=%d  tx=%lu  i2c=%lu  sub=%d  mtu=%u  itv=%.1fms\n",
                          jointDeg, totalDeg, ax3, ay3, az3, rollOut, pitchOut, (int)calibrated,
                          (unsigned long)diagFrames, (unsigned long)diagI2cFail,
                          (int)subscribed, connMtu, connInterval * 1.25f);
        } else {
            // 这一秒一帧都没发出去：此时 jointDeg 只是本 tick 的局部 0，
            // 直接打印会被误读成"角度真的是 0°"，所以显式标出来。
            Serial.printf("[A] joint=  ----  本秒 0 帧（I2C 故障）  i2c=%lu  streak=%d  clock=%lukHz\n",
                          (unsigned long)diagI2cFail,
                          i2cFailStreak, (unsigned long)(i2cClockHz / 1000));
        }
        Serial.printf("[B] r0=%+6.1f p0=%+6.1f | r1=%+6.1f p1=%+6.1f | st=%d/%d\n",
                      s0.roll, s0.pitch, s1.roll, s1.pitch,
                      s0.staticCount, s1.staticCount);
        Serial.printf("[C] a0=(%+5.2f %+5.2f %+5.2f) g0=(%+6.2f %+6.2f %+6.2f)\n",
                      a[0][0], a[0][1], a[0][2], g[0][0], g[0][1], g[0][2]);
        Serial.printf("[D] a1=(%+5.2f %+5.2f %+5.2f) g1=(%+6.2f %+6.2f %+6.2f)  fail0/1=%d/%d\n",
                      a[1][0], a[1][1], a[1][2], g[1][0], g[1][1], g[1][2], (int)!ok0, (int)!ok1);
        diagFrames = 0;
        diagI2cFail = 0;
        diagNotifyFail = 0;
    }

    smart_virbate(now);

    delay(1); //让出cpu 1ms
}
