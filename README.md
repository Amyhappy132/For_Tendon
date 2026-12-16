
# TendonAI — 腱鞘炎 AI 腕关节监测（单一仓库）

本仓库是 TendonAI 的**唯一开发仓库**。安卓端、Java 后端、ESP32 固件三部分都在这里，
一次提交即可跨端联动，不再分散在多个仓库里各改各的。

## 目录

| 目录 | 内容 | 技术栈 |
|---|---|---|
| `Android_app/` | 安卓 App（首页 / 理疗 / 手环 / 咨询 / 我的），含 BLE 采集、AI 问诊、云端登录与资料同步 | Java, minSdk 26, ViewBinding |
| `server/` | Java 后端：登录授权、医生工作台、运营中心、MySQL 数据层 | JDK 17, `com.sun.net.httpserver`, JDBC，零第三方依赖 |
| `hardware/` | ESP32-C3 双 MPU6050 腕关节姿态固件，100Hz 融合、50Hz BLE 回传 | PlatformIO, Arduino, NimBLE |
| `pc/` | PC 端三件套：患者端（`patient/`，Python 主机/客户端）+ 医生端、管理端（`desktop/`，Electron 外壳） | Python 3.13 标准库 + MediaPipe + PyInstaller；Electron 31 |

> `Android_app/esp32/` 是合并前的旧版固件（多文件拆分），已标 `ARCHIVED.md`，只作对照，固件一律改 `hardware/`。

### `pc/` 目录的 subtree 约定

`pc/` 通过 **git subtree** 接入，来源是本仓库的 `subtree/pc` 分支（该分支根目录即 `pc/` 的内容）。
在分支上直接改 `pc/` 的普通提交照常可用；需要与来源分支显式同步时：

```bash
# 拉取 subtree/pc 的更新到 pc/
git subtree pull --prefix=pc https://github.com/Amyhappy132/For_Tendon.git subtree/pc --squash

# 把当前分支里 pc/ 的改动回推（推送）到 subtree/pc
git subtree push --prefix=pc https://github.com/Amyhappy132/For_Tendon.git subtree/pc
```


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

## 医患问诊（App ⇄ 医生端）

用户在 App「咨询 → 人工问诊」里选一位医生提问，医生在网页工作台「患者咨询」里看到并回复，
App 每 5 秒增量拉一次新消息。表结构与接口见 `server/sql/consult.sql`、`server/README.md`。

| 环节 | 接口 |
|---|---|
| App 拉医生列表 | `GET /api/doctors` |
| App 选医生开会话 | `POST /api/consult/threads {doctorId}` |
| App 提问 | `POST /api/consult/messages {threadId, body}` |
| 医生收件箱 | `GET /api/doctor/threads` |
| 医生回复 | `POST /api/doctor/messages {threadId, body}` |
| App 收回复 | `GET /api/consult/messages?threadId=&sinceId=` |

演示账号：App 端 `patient@tendonai.cn / 123456`；医生端 `doctor / doctor123`（另有 `doctor2`、`doctor3`）。

## 已知缺口

1. 逐帧数据上传接口未实现，`wrist_frame` 目前只有表结构，App 只上传会话摘要。
2. 会话存在内存里，后端重启后网页需要重新登录（App 的 token 也会失效，需要重新登录）。
3. MySQL 分支已在真实实例上跑通；`config.demo.properties` 仍是内存演示模式。
4. 网页登录页只面向医生与运营人员，**没有患者网页端**（患者侧只有安卓 App）。
5. 医生回复没有推送通道，靠 App 轮询；App 在后台时不会主动提醒。
