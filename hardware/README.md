# ESP32-C3 双 MPU6050 腕关节姿态固件

给「腱鞘炎 AI」安卓端提供实时腕关节屈伸角与前臂姿态。两块 MPU6050 分别贴在
前臂（近端）与手背（远端），ESP32-C3 本地以 100Hz 融合、50Hz 通过 BLE 回传。

```
hardware/
├── platformio.ini        board=esp32-c3-devkitm-1，依赖 h2zero/NimBLE-Arduino
├── include/
│   ├── HeaterConfig.h    ★ 加热模块全部可调参数（引脚/NTC/PID/安全阈值）
│   └── Heater.h          加热模块接口
├── src/
│   ├── main.cpp          采集 → 融合 → 关节角 → BLE 回传/指令解析
│   └── Heater.cpp        NTC 测温、PID、PWM、故障保护、安全看门狗
├── tools/
│   ├── fusion_sim.py     融合算法离线仿真（不接硬件也能验证符号/收敛）
│   ├── heater_sim.py     NTC 分压核算 + PID 阶跃仿真/参数扫描
│   └── serial_watch.py   非交互式抓串口，退出即释放 COM 口
└── docs/
    ├── PROTOCOL.md       帧格式、CRC、指令帧、MTU 要求
    ├── DEBUG.md          已修问题的成因、复现方式与串口诊断字段说明
    └── HEATER.md         加热模块接线、参数填写、整定、安全清单
```

## 1. 编译与烧录

```bash
pio run                                   # 编译
pio run -t upload --upload-port COM3      # 烧录
python tools/serial_watch.py COM3 10      # 抓 10 秒日志（不要用 monitor 常驻）
```

> **COM 口被占用**：PlatformIO 的 monitor 会一直占着串口，之后再烧录就报
> `Access is denied`。抓日志请用 `tools/serial_watch.py`，它在结束时关闭端口。

## 2. 接线

| 项目 | 默认值 | 位置 |
|---|---|---|
| I2C SDA / SCL | GPIO8 / GPIO9 | `initMpu()` |
| 振动马达 | GPIO3 | `virpin` |
| 近端 MPU | 0x68（AD0 → GND） | `MPU0_ADDR` |
| 远端 MPU | 0x69（AD0 → 3V3） | `MPU1_ADDR` |
| 加热 PWM | GPIO5 | `HeaterConfig.h` |
| NTC 分压 | GPIO4（ADC1_CH4） | `HeaterConfig.h` |
| 电池电压分压（可选） | GPIO0 或 GPIO1（ADC1_CH0/CH1） | `BatteryConfig.h` |

启动时串口会打印两片的 `WHO_AM_I`。只出现 `0x68` 说明远端 AD0 没接 3V3。

加热模块是独立的一块，接线、参数与整定见 **`docs/HEATER.md`**。
上电默认**不加热**（`HEATER_BOOT_ENABLE=false`），由 App 的「理疗」页下发
`0xBC` 设置帧后才开始控温；`HEATER_ENABLE` 是编译期总许可，关掉它 App 也点不动。

### 电量采样（可选，需外接分压电路）

当前板子没有电池电压采样电路，ABCF 状态帧 `[13]` 固定为 `255`（未知），App 诊断显示「未知」属正常，不会伪造百分比。
要做电池版，接线与配置如下：

```text
VBAT(电池正极，LDO 之前) ──[ R_TOP 100k ]──┬── GPIO0 或 GPIO1 (ADC1)
                                           │
                                         [ R_BOT 100k ]
                                           │
                                          GND
（可选）BATTERY_GATE_PIN ── NMOS 低侧门控，采样时接通，降低待机耗电
```

- 在 `include/BatteryConfig.h` 填 `BATTERY_ADC_PIN`（0 或 1）、`BATTERY_DIVIDER_RATIO`（100k/100k 填 `2.0`）与门控脚；
  **不要测 3V3 轨**，LDO 稳压后读数恒定，测不出电量；GPIO2 是 strapping 脚慎用。
- 固件每秒采样一次、按单节 LiPo 放电曲线换算百分比并低通滤波，低于 20% 发一次低电量事件
  （ABCF `[12]` 事件码 `8`），App 诊断弹窗与 `device_event` 表均已识别。
- 未配置 `BATTERY_ADC_PIN` 时 `Battery::percent()` 始终返回 255，现有 USB 供电板零影响。

> 当前硬件状态：**NTC 还没装**。固件上电会做悬空自检，判定没装就报
> `state=NTC未安装` 并拒绝加热（`temp` 显示 `----`，不会给假温度），
> App 的「装置反馈」也会直接写明"未检测到温度探头"。
> 想先验证 MOS + 加热片，用 `HeaterConfig.h` 里的 `HEATER_BENCH_ENABLE`（≤15s 定时开环）。

姿势提醒（久弯震动）是固件自己判的，参数默认在 **`include/AlertConfig.h`**，
App 通过 `0xBD` 帧运行时改，不依赖手机常驻：

- 触发：`|关节角| >= 阈值`（默认 40°）或 `|侧偏| >= 20°` 或 `|俯仰| >= 35°`；
- 连续保持 5 秒（可调 2~60s）→ 马达震 600ms（可调）；
- 同一次持续只震一次，姿势回到阈值以下 3° 才重新计时；
- 状态通过 `ABCF` 特征 1Hz 上报（当前角度、已持续、提醒次数），
  串口每秒一行 `[P] alert=on hold=2.1/5.0s over=1 joint=+43.2 count=0`。

## 3. 角度是怎么算出来的

```
每片各自融合出 body->world 四元数 q0 / q1
  qRel   = q1 · q0⁻¹                  两段的相对姿态
  qCal   = 校准时刻的 qRel             中立姿态（关节角 = 0）
  qJoint = qRel · qCal⁻¹
  jointDeg = qJoint 绕铰链轴的分量        ← 不是四元数模长！
  roll/pitch = 近端传感器相对中立姿态的偏差
```

**为什么关节角不能用四元数模长**：纯惯性没有磁力计，yaw 不可观测，两片的
yaw 漂移不是共模的，全部残留在 `qRel` 里。用模长的话，板子不动读数也会自己
往上爬；按铰链轴投影后，只有真正的屈伸被计入。`tools/fusion_sim.py` 的 D 组
给了量化对比（yaw 漂 30° 时，模长读 42.2°，投影读 30.0°）。

## 4. 两个可调参数

`src/main.cpp` 顶部：

```cpp
static const int   FLEX_AXIS = 0;      // 0=X 1=Y 2=Z，以近端传感器机体系为准
static const float FLEX_SIGN = 1.0f;   // 屈曲读成负数就改 -1.0f
```

串口的 `[A]` 行会同时打印三个轴的投影 `xyz=(x y z)`，做一次屈伸动作就能看出
哪根轴在动 —— 过程见 `docs/DEBUG.md` 第 4 节。

## 5. 串口诊断输出

每秒 5 行，含义见 `docs/DEBUG.md` 第 3 节。最常用的：

```
[H] temp= 24.3  target= 40.0  duty=  0%  adc=1583mV  R=  9.6k  state=关闭
[A] joint=  -0.1  tot=  0.1  xyz=(  -0.1   -0.1   +0.0)  rOut= -0.0 pOut= -0.0  cal=1  tx=50  i2c=0  sub=1  mtu=247  itv=7.5ms
[B] r0= -20.3 p0=  +6.3 | r1=  +3.2 p1=  +0.8 | st=732/732
[C] a0=(-1.06 -3.35 +9.07) g0=( +0.02  +0.10  +0.01)
[D] a1=(  -0.10 +0.54 +9.94) g1=( +0.03  +0.02  -0.01)  fail0/1=0/0
```

静止时 `joint` 应在 ±0.3° 内；`cal=1` 表示已完成校准；`tx=50` 表示每秒发出
50 帧；`sub=1` 表示手机真的写了 CCCD（`sub=0` + `tx=50` = 板子在空转，
通知全被丢弃）；`itv=7.5ms` 是协商到的连接间隔（手机端需请求高优先级，
否则可能是 48.8ms，帧率会被压到 20Hz）。

`[H]` 是加热模块：`temp` 无效时打印 `----`，`R` 是反算的 NTC 阻值，
和万用表实测值对得上就说明参数填对了。

## 6. 校准

- **自动**：开机两片都静止 1.5s，把当前相对姿态记为零位。
- **手动**：App「指令发送 → 下发校准」写入 1 字节 `0x01`，随时重设零位。
  串口会打印 `[CAL] 已重校准`。

## 7. 版本

| 版本 | 内容 |
|---|---|
| 未发布 | 加热模块：NTC 测温 + PID + PWM；过温 / 传感器故障 / 加热无效 / 看门狗四重保护；BLE 状态特征 `ABCE` |
| v0.1.1 | 修正融合符号、开机加速度计对齐、屈伸角改铰链轴投影、roll/pitch 真正写入帧、DLPF/采样率、串口诊断 |
| v0.1.0 | 64 字节帧（含 roll/pitch）、双 MPU6050、BLE 回传与 0xBB 指令 |
