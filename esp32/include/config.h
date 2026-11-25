#pragma once
/* ============================================================================
 * config.h — 固件的所有"可调旋钮"集中在这里
 *
 * 换板子 / 换接线时只改这个文件，不要动业务代码。
 * ==========================================================================*/

// ---------- 固件与设备名 ----------
#define FW_VERSION "1.1.0"
// 必须与 App 的 BleProtocol.DEVICE_NAME 完全一致，否则按名字扫描时找不到
#define BLE_DEVICE_NAME "ESP32-C3"

// ---------- I2C（两颗 MPU6050 挂同一路总线） ----------
#define PIN_I2C_SDA 4
#define PIN_I2C_SCL 5
#define I2C_CLOCK_HZ 400000

// 两颗传感器靠 AD0 引脚区分地址：AD0 接 GND = 0x68，接 3V3 = 0x69
#define IMU_PROX_ADDR 0x68   // 近端（前臂）传感器
#define IMU_DIST_ADDR 0x69   // 远端（手背/关节）传感器

// ---------- 振动马达 ----------
#define PIN_VIBRATION 3
#define VIBRATION_ACTIVE_HIGH 1

// ---------- 采样与融合 ----------
#define FUSION_HZ 100          // 姿态解算频率
#define TICK_US (1000000UL / FUSION_HZ)
#define NOTIFY_DIVIDER 2       // 每 2 次解算发一帧 → 50Hz，与 App 显示一致

// Mahony 互补滤波增益：Kp 越大越"信加速度计"，跟手快但抖动大
#define MAHONY_KP 1.5f
#define MAHONY_KI 0.02f

// 静止时陀螺零偏标定的采样数（约 300 次 ≈ 0.5 s）
#define GYRO_CALIB_SAMPLES 300

// 上电后多久没有收到校准指令就用启动姿态当零位（毫秒）
#define AUTO_ZERO_DELAY_MS 1500

// ---------- 蓝牙 ----------
// MTU 由 BleLink.h 里的 BleLink::REQ_MTU 统一管理（64），这里不要再定义同名宏，
// 否则预处理器会把 BleLink::REQ_MTU 这个标识符替换掉，编译直接报错。
