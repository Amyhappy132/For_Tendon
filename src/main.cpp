#include <Arduino.h>
#include <NimBLEDevice.h>
#include <Wire.h>
#include <math.h>
#include <vector>
// ============================================================
// BLE 服务 / 特征值 UUID（必须与 Android 端完全一致）
// ============================================================
#define SERVICE_UUID                "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define CHARACTERISTIC_UUID         "beb5483e-36e1-4688-b7f5-ea07361b26a8"
#define CHARACTERISTIC_UUID_FOR_INS "ABCD"

// ============================================================
// 数据帧协议（与 Android BleManager 对齐）
//   [0]       = 0xAA                  同步头
//   [1..16]   = q0  : 4 × float32 LE  -> 近端(参考)传感器姿态四元数 (x,y,z,w)
//   [17..32]  = q1  : 4 × float32 LE  -> 远端(关节)传感器姿态四元数 (x,y,z,w)
//   [33..48]  = qJoint: 4 × float32 LE -> 关节相对姿态(已扣中立姿态) = qRel·conj(qCal)
//               渲染端直接用它作铰链弯角，与 jointDeg 完全一致（不再裹安装偏角）
//   [49..52]  = jointDeg: float32 LE  -> 关节角(度) = qJoint 的主旋转角
//   [53..54]  = frame counter (uint16 LE, 每帧 +1)
//   [55..58]  = roll 姿态相对欧拉角
//   [59..62]  = pitch 姿态相对欧拉角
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
static const uint8_t FRAME_LEN    = 64;  // 扩展帧：增加 roll/pitch 字段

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
//振动参数
// ============================================================

int virpin = 3;
uint32_t vibrationTime = 0;
bool isvibrating = false;
uint32_t lastvirbatetime;

// ============================================================
// 解析客户端的指令帧
// ============================================================
void resolveFrame(std::string frame){
    if (frame.size() < 12) return;
    uint32_t Rtime = 0;
    uint32_t ins = 0;
    memcpy(&Rtime,&frame[5],4);
    memcpy(&ins,&frame[1],4);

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
    Serial.printf("收到的震动时间:%d\n",Rtime);
    vibrationTime = Rtime;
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

// ============================================================
// 全局对象
// ============================================================
static NimBLECharacteristic* pCharacteristic = nullptr;
static NimBLECharacteristic* pCharacteristic_For_Ins = nullptr; 
static uint32_t lastTick = 0;
static uint32_t lastUs = 0;
static uint32_t lastDbg = 0;
static uint16_t frameCount = 0;   // monotonically increasing, wraps at 65536

// ============================================================
// BLE 回调
// ============================================================
class MyServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo) override {
        Serial.printf("设备已连接: %s\n", connInfo.getAddress().toString().c_str());
        pServer->updateConnParams(connInfo.getConnHandle(), 12, 16, 0, 200);
    }
    void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
        Serial.println("设备已断开，重新开始广播...");
        NimBLEDevice::startAdvertising();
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
};

class instrumentCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* pC, NimBLEConnInfo& connInfo) override {
        std::string value = pC->getValue();
        if (!value.empty() && (value[0] == '1' || value[0] == 0xBB)) {
            resolveFrame(value);                  //在回调中处理解析帧和指令
            Serial.println("收到帧");
        }
    }
};

// ============================================================
// 小工具
// ============================================================
static float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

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

// ============================================================
// 读取单个 MPU6050（按地址）并换算：ax,ay,az(m/s²)；gx,gy,gz(rad/s)
// ============================================================
bool readImu(uint8_t addr, float& ax, float& ay, float& az, float& gx, float& gy, float& gz) {
    Wire.beginTransmission(addr);
    Wire.write(0x3B);            // ACCEL_XOUT_H
    if (Wire.endTransmission(false) != 0) return false;
    if (Wire.requestFrom((int)addr, 14) != 14) return false;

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
        float crx = pry * tz - prz * ty;
        float cry = prz * tx - prx * tz;
        float crz = prx * ty - pry * tx;
        float clen = sqrtf(crx * crx + cry * cry + crz * crz);
        if (clen > 1e-6f) {
        float dot = clampf(prx*tx + pry*ty + prz*tz, -1.0f, 1.0f);
        float ang = acosf(dot) * BETA_TILT;

        // 限幅，防止单帧大修正
        const float MAX_CORR = 0.5f * DEG_TO_RAD_F;
        if (ang > MAX_CORR) ang = MAX_CORR;

        float sh = sinf(ang * 0.5f) / clen;

        // 轴取 pr × t，机体系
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
// 构造帧并发送（56 字节）
// ============================================================
void sendFrame(const float qJoint[4], float jointDeg) {
    uint8_t frame[FRAME_LEN];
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

    memcpy(&frame[49], &jointDeg, 4);    // [55..58] = roll: 姿态相对欧拉角 (相对姿态的 roll)\n    memcpy(&frame[55], &s0.roll, 4);\n\n    // [59..62] = pitch: 姿态相对欧拉角 (相对姿态的 pitch)\n    memcpy(&frame[59], &s0.pitch, 4);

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

    pCharacteristic->setValue(frame, FRAME_LEN);
    pCharacteristic->notify();
}


// ============================================================
// 初始化 BLE
// ============================================================
void initBle() {
    NimBLEDevice::init("ESP32-C3");

    NimBLEServer* pServer = NimBLEDevice::createServer();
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

    NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
    pAdvertising->addServiceUUID(SERVICE_UUID);
    pAdvertising->setName("ESP32-C3");
    pAdvertising->setMinInterval(160);   // 100ms
    pAdvertising->setMaxInterval(160);

    NimBLEDevice::setMTU(247);
    
    pAdvertising->start();

    Serial.println("BLE 广播已启动，等待连接...");
}

// ============================================================
// 初始化两个 MPU6050（同一 I2C 总线，不同地址）
// ============================================================
void initMpu() {
    Wire.begin(8, 9);    // SDA=8, SCL=9（ESP32-C3）

    uint8_t addrs[2] = { MPU0_ADDR, MPU1_ADDR };
    for (uint8_t addr : addrs) {
        // 唤醒（清除 SLEEP 位）
        Wire.beginTransmission(addr);
        Wire.write(0x6B); Wire.write(0x00);
        Wire.endTransmission();
        // 加速度计量程 ±2g
        Wire.beginTransmission(addr);
        Wire.write(0x1C); Wire.write(0x00);
        Wire.endTransmission();
        // 陀螺仪量程 ±250°/s
        Wire.beginTransmission(addr);
        Wire.write(0x1B); Wire.write(0x00);
        Wire.endTransmission();
    }
    delay(100);
}

//震动功能

inline void vibratea(){
    digitalWrite(virpin,HIGH);
}
inline void unviratea(){
    digitalWrite(virpin,LOW);
}
void smart_virbate(uint32_t now){
        if(isvibrating){
        vibratea();
        if((now - lastvirbatetime) > vibrationTime){
            isvibrating = false;
            unviratea();
        }
    }
}
void setup() {
    Serial.begin(115200);
    Serial.println("ESP32-C3 双 MPU6050 关节姿态检测启动...");

    initMpu();
    initBle();

    lastTick = millis();
    lastUs = micros();

    pinMode(virpin,OUTPUT);
}

void loop() {
    uint32_t now = millis();
    if (now - lastTick >= TICK_INTERVAL_MS) {
        lastTick = now;

        // dt 用 micros() 实测 —— 精准、无 BLE 抖动
        uint32_t us = micros();
        float dt = (us - lastUs) * 1e-6f;
        lastUs = us;
        if (!(dt > 0.001f && dt < 0.05f)) dt = 0.02f;

        float a[2][3], g[2][3];
        bool ok0 = readImu(MPU0_ADDR, a[0][0], a[0][1], a[0][2], g[0][0], g[0][1], g[0][2]);
        bool ok1 = readImu(MPU1_ADDR, a[1][0], a[1][1], a[1][2], g[1][0], g[1][1], g[1][2]);
        if (!ok0 || !ok1) return;   // 任一读取失败则跳过本帧

        imuStep(s0, dt, a[0][0], a[0][1], a[0][2], g[0][0], g[0][1], g[0][2]);
        imuStep(s1, dt, a[1][0], a[1][1], a[1][2], g[1][0], g[1][1], g[1][2]);

        if (!s0.initialized || !s1.initialized) return;

        // 相对姿态 qRel = q1 · conj(q0)
        float q0arr[4] = { s0.qx, s0.qy, s0.qz, s0.qw };
        float q0c[4]; quatConj(q0arr, q0c); //四元数求共轭
        float q1arr[4] = { s1.qx, s1.qy, s1.qz, s1.qw };
        quatMul(q1arr, q0c, qRel);

        // 校准：手动请求，或开机两端都静止 ~1s 自动校准到中立姿态
        bool bothStatic = s0.staticCount > STATIC_NEEDED && s1.staticCount > STATIC_NEEDED;
        if (calibrateReq) {
            memcpy(qCal, qRel, sizeof(qRel));
            calibrated = true;
            calibrateReq = false;
            Serial.println("已重校准：当前姿态 = 关节零位");
        } else if (!calibrated && bothStatic) {
            bootStillCnt++;
            if (bootStillCnt > 50) {   // ~1s
                memcpy(qCal, qRel, sizeof(qRel));
                bootStillCnt = 0;
                calibrated = true;
                Serial.println("开机自动校准：当前姿态 = 关节零位");
            }
        } else if (bothStatic) {
            bootStillCnt = 0;
        }

        // 关节角 = qRel 相对 qCal 的主旋转角
        float qCalC[4]; quatConj(qCal, qCalC);
        float qJoint[4]; quatMul(qRel, qCalC, qJoint);  //给机器渲染
        float jointDeg = quatAngleDeg(qJoint);  //给人看

        // 回传已校准的 qJoint（方块与 HUD 用同一个量，避免"安装偏角被画进去"）
        sendFrame(qJoint, jointDeg);

        if (now - lastDbg >= 1000) {
            lastDbg = now;
            Serial.printf("q0=%.2f,%.2f,%.2f,%.2f  q1=%.2f,%.2f,%.2f,%.2f  joint=%.1f deg\n",
                          s0.qx, s0.qy, s0.qz, s0.qw,
                          s1.qx, s1.qy, s1.qz, s1.qw,
                          jointDeg);
            Serial.printf("pitch:%.2f",s0.pitch-s1.pitch);
        }
    }

    smart_virbate(now);

    delay(1); //让出cpu 1ms
}
