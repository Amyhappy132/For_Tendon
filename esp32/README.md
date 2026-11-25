# TendonAI 手环固件（ESP32-C3 + PlatformIO）

这颗 ESP32 负责：读两颗 MPU6050 → 算手腕关节角 → 通过 BLE 把姿态帧推给 Android App。
本目录是**完整可编译的 PlatformIO 工程**，不再依赖 `.ino` / Arduino IDE / 手动装库。

```
esp32/
├── platformio.ini        # board / lib_deps(NimBLE-Arduino) / 串口
├── include/
│   ├── config.h          # ★ 引脚、地址、频率、滤波增益，只改这里
│   ├── Mpu6050.h         # 寄存器级驱动（无第三方 IMU 库）
│   ├── Quat.h            # 四元数工具，统一 {x,y,z,w}
│   ├── Mahony.h          # 互补滤波姿态解算
│   ├── Vibration.h       # 非阻塞振动
│   └── BleLink.h         # BLE 服务/特征/56 字节帧/指令解析
└── src/main.cpp          # 100Hz 采集 → 50Hz 推送
```

## 编译 / 下载 / 看日志

```bash
cd esp32
pio run                 # 编译
pio run -t upload       # 下载（USB 线插 C3 的原生 USB 口）
pio device monitor      # 串口日志 115200
```

或者用 VSCode：装 PlatformIO 插件 → 打开 `esp32/` → 左下角 ✓ 编译、→ 下载、🔌 串口监视器。

## 接线

| 信号 | 默认引脚 | 说明 |
|---|---|---|
| I2C SDA | GPIO4 | 两颗传感器共用 |
| I2C SCL | GPIO5 | 两颗传感器共用 |
| 振动马达 | GPIO3 | 高电平有效（可在 config.h 改） |
| 近端 MPU6050 AD0 | GND | 地址 0x68 |
| 远端 MPU6050 AD0 | 3V3 | 地址 0x69 |

ESP32-C3 只有一路硬件 I2C，所以两颗传感器**必须挂同一条总线并用 AD0 区分地址**。
上电时串口会打印 I2C 扫描结果，正常应看到 `0x68 0x69`；只看到 `0x68` 就是远端 AD0 没接 3V3。

> 引脚按你实物改 `include/config.h` 里的 4 个宏即可，其他代码不用动。

## 与 App 的协议（必须与 `BleProtocol.java` 完全一致）

Service `4fafc201-1fb5-459e-8fcc-c5c9c331914b`

**DATA** `beb5483e-36e1-4688-b7f5-ea07361b26a8` — READ / WRITE / NOTIFY
- ESP32 → App：**64 字节帧**，NOTIFY，50Hz
- App → ESP32：1 字节 `0x01` = 校准（当前姿态记为零位，写入 NVS 掉电保存）

```
[0]      0xAA
[1..16]  q0     4 × float32 LE  近端四元数 (x,y,z,w)
[17..32] q1     4 × float32 LE  远端四元数 (x,y,z,w)
[33..48] qJoint 4 × float32 LE  关节相对姿态
[49..52] jointDeg  float32 LE   关节角(度) 0~180
[53..54] counter   uint16 LE    帧计数
[55..58] roll     float32 LE    近端 roll(度)  —— 前臂侧偏
[59..62] pitch    float32 LE    近端 pitch(度) —— 前臂俯仰
[63]     CRC8 = sum(byte[1..54]) & 0xFF   （不含头，也不含 roll/pitch）
```

> 64 字节帧 + 3 字节 ATT 头要求 **MTU ≥ 67**，所以 `BleLink` 里 `setMTU(247)`。
> App 端有分包重组兜底，MTU 谈小了也不会丢帧，但会多几倍空口包。

**INS** `0000ABCD-0000-1000-8000-00805F9B34FB` — WRITE / INDICATE
- App → ESP32：12 字节指令帧

```
[0]     0xBB
[1..4]  bits     uint32 LE   位掩码，bit1 = 振动
[5..8]  ms       uint32 LE   振动时长（整数毫秒）
[9..10] 保留 0
[11]    CRC8 = sum(byte[0..10]) & 0xFF
```

广播名固定 `ESP32-C3`，同时广播 Service UUID，App 两种过滤方式都能扫到。
MTU 设 64（56 字节帧 + 3 字节 ATT 头，默认 23 会分片，App 会丢帧）。

## 关键设计点

- **零位**：`qRel = qProx⁻¹ ⊗ qDist` 是两段肢体之间的相对姿态；`qJoint = qZero⁻¹ ⊗ qRel`
  把"手腕伸直"扣掉。`qZero` 存在 NVS，App 点「校准」时更新。
- **陀螺零偏**：上电静止标定 300 次（约 1s），串口会打印三轴零偏值。
  标定时手在动，角度会缓慢漂——重新上电或点一次校准即可。
- **50Hz**：解算 100Hz，`NOTIFY_DIVIDER=2` 抽帧。降低到 25Hz 只需要把该宏改成 4。
- **roll/pitch**：取自近端（前臂）传感器的欧拉角。App 用它判断「前臂侧偏 / 前臂俯仰」是否越界，
  与关节屈伸角一起决定姿态是否合理。
- **断线重播**：`advertiseOnDisconnect(true)` + `onDisconnect` 里再兜底调一次，
  否则 App 断开一次就再也扫不到设备。
- **振动不阻塞**：`Vibration::pulse()` 只置标志，`update()` 在 loop 里到点关断，
  避免 `delay()` 打乱 100Hz 节拍（会让角度跳变）。
- **Mahony 的符号别乱改**：本项目 q 定义为 body→world（与标准旋转矩阵一致），
  所以重力估计是 `v = R(q)ᵀ·(0,0,1)` 且误差项是 `v × a`。
  网上常见的 x-io 版本用的是 `a × v` + `vx=2(xz-wy)`（对应 q 为 world→body），
  直接抄过来会让姿态**收敛到反向**——角度数值看着正常，方向全反，非常难查。
  改动这段后建议用仿真先验：给一个已知姿态 40°，看 500 步内误差是否收敛到 0。

## 迁到你现有的 PlatformIO 工程

如果你已经有一个自己的 ESP32 工程，只想要 BLE 部分：

1. 把 `include/BleLink.h` 拷进去；
2. `platformio.ini` 的 `lib_deps` 加一行 `h2zero/NimBLE-Arduino@^2.5.1`；
3. `setup()` 里设好两个 hook 再 `BleLink::begin("ESP32-C3")`；
4. `loop()` 里每次算完角度调 `BleLink::pushFrame(q0, q1, qJoint, deg, counter++)`。

## 常见坑

| 现象 | 原因 |
|---|---|
| 编译报 `NimBLEConnInfo` 未定义 | 库是 1.x，`lib_deps` 写死 `^2.5.1` 别用 `@latest` |
| App 能连上但一直 0 帧 | 没订阅成功：看串口 `通知订阅=1`；或 MTU 没谈成 64 |
| App 写指令失败 | 特征属性必须是 `WRITE`（App 用带响应写），不能只有 `WRITE_NR` |
| 角度慢慢漂 | 陀螺零偏没标定好，或标定时手在动 |
| 角度跳变/抖动 | 采样节拍被 `delay()` 打断，检查 loop 里没有阻塞调用 |
| 串口没输出 | 用的是 UART 口而不是 USB 口，或反过来；见 `platformio.ini` 里 USB CDC 两行 |
