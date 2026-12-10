# TendonAI — 腱鞘炎 AI 腕关节监测（单一仓库）

本仓库是 TendonAI 的**唯一开发仓库**。安卓端、Java 后端、ESP32 固件三部分都在这里，
一次提交即可跨端联动，不再分散在多个仓库里各改各的。

## 目录

| 目录 | 内容 | 技术栈 |
|---|---|---|
| `Android_app/` | 安卓 App（首页 / 理疗 / 手环 / 咨询 / 我的），含 BLE 采集、AI 问诊、云端登录与资料同步 | Java, minSdk 26, ViewBinding |
| `server/` | Java 后端：登录授权、医生工作台、运营中心、MySQL 数据层 | JDK 17, `com.sun.net.httpserver`, JDBC，零第三方依赖 |
| `hardware/` | ESP32-C3 双 MPU6050 腕关节姿态固件，100Hz 融合、50Hz BLE 回传 | PlatformIO, Arduino, NimBLE |

> `Android_app/esp32/` 是合并前的旧版固件（多文件拆分），已标 `ARCHIVED.md`，只作对照，固件一律改 `hardware/`。

## 开发约定

1. **只在这里改代码。** `D:\Codes\TendonAI`、`D:\Codes\TendonAI-Backend` 是合并前的历史仓库，
   已归档为只读，不再提交任何改动；需要旧历史时用 `git log` 查本仓库的合并提交即可。
2. 跨端改动放在同一个提交里（例如「后端加接口 + 安卓端调用」），避免只改一半。
3. 提交信息用中文，前缀分类：`feat` / `fix` / `docs` / `chore`，必要时在正文写清影响端。

## 运行环境

- **JDK 17**：放在仓库内 `.tools\jdk17\jdk-*`（已被 `.gitignore` 忽略，不入库）。
  两个 bat 都用相对路径自动探测 `..\.tools\jdk17`，找不到才回退 `JAVA_HOME`，**不用手配环境变量**。
- **Android SDK**：`Android_app\local.properties` 里是本机 SDK 路径，换机器需要改这一行（不纳入版本控制）。
- 所有脚本只用 `%~dp0` / `..\` 这类相对路径，仓库整体搬到别的盘符也能直接跑。

## 快速开始

### 后端（演示模式，无需 MySQL）

```bat
cd server
start.bat                 :: 默认 config.demo.properties，端口 8080
```

浏览器打开 <http://localhost:8080/login>，账号 `admin / admin123`。
演示模式数据在内存里，重启即清空；要看登录页 / 医生端 / 运营中心够用。

接真库时把 `server/config.properties` 里的 `auth.store` 改成 `mysql` 并填好连接串，
先执行 `server/sql/backend_auth.sql` 与 `server/sql/tendonai_schema.sql`。

### 安卓端

```bat
cd Android_app
build.bat                        :: 默认 assembleDebug，自动带上仓库内 JDK 17
build.bat clean assembleDebug    :: 需要别的任务就往后传参数
```

产物在 `app/build/outputs/apk/debug/`。也可以直接用 `gradlew.bat`，但要自己设好 `JAVA_HOME`。

### 固件

```bash
cd hardware
pio run                          # 编译
pio run -t upload                # 烧录（先改 platformio.ini 的上传口）
python tools/fusion_sim.py       # 不接硬件也能验证融合算法
```

协议与调试字段见 `hardware/docs/PROTOCOL.md`、`hardware/docs/DEBUG.md`。

## 已知缺口

1. 逐帧数据上传接口未实现，`wrist_frame` 目前只有表结构，App 只上传会话摘要。
2. 医生端人工回复的写回接口未实现，人工对话当前是本地回显。
3. 会话存在内存里，后端重启需要重新登录。
4. MySQL 分支代码已就绪，但未在真实实例上跑通；当前跑的是 memory 演示模式。
5. 网页登录页只面向医生与运营人员，**没有患者网页端**（患者侧只有安卓 App）。
