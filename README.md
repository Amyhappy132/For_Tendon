# TendonAI — 腱鞘炎 AI 腕关节监测（单仓库）

TendonAI 是「可穿戴双 MPU6050 腕带 + Android App + Java 后端 + 医护网页端」的一体化原型：
腕带以 50Hz 把腕关节屈伸角与前臂姿态经 BLE 回传手机，App 展示监测数据、给出 AI 健康建议与科普内容、
支持 AI 导诊与医生人工问诊；后端提供账号体系、医护工作台、数据运营中心和远端大模型代理。

本仓库是 TendonAI 的**唯一开发仓库**，安卓端、Java 后端、ESP32 固件在同一目录树里，一次提交跨端联动。

## 目录

| 目录 | 内容 | 技术栈 |
|---|---|---|
| `Android_app/` | 安卓 App：首页 / 理疗 / 手环 / 科普·咨询 / 我的，含 BLE 采集、AI 建议与问诊、登录与资料同步 | Java, minSdk 26, targetSdk 34, ViewBinding |
| `server/` | Java 后端：登录授权、医生工作台、运营中心、医患问诊、局域网同步、AI 代理、MySQL 数据层 | JDK 17+, `com.sun.net.httpserver`, JDBC，零第三方框架 |
| `hardware/` | ESP32-C3 双 MPU6050 腕关节姿态固件 + 加热模块，100Hz 融合、50Hz BLE 回传 | PlatformIO, Arduino, NimBLE |
| `pc/` | Wrist Guard Console 桌面三件套子树（`subtree/pc`）：患者端 / 医生端 / 管理端；其医生端与管理端视觉风格已移植到 `server/web` | Python 3.13, Electron 31, 原生 HTML/JS |
| `遗留问题清单.txt` | 待修技术债与「屎山」风险盘点（P0/P1/P2）与整治顺序 | 文本 |

归档/参考目录（**不要在这里改代码**）：

- `Android_app/esp32/`：合并前的旧版多文件固件，见其中的 `ARCHIVED.md`，固件一律改 `hardware/`。
- `Android_app/agent/java-native/`：命令行版导诊 Agent 副本，与 App 内 `agent` 包已分叉，仅作参考。
- `D:\Codes\TendonAI`、`D:\Codes\TendonAI-Backend`：合并前的历史仓库，只读归档。

## 开发约定

1. **只在这里改代码。** 旧仓库、`esp32/`、`java-native/` 都不要再提交业务改动；`pc/` 为 `subtree/pc` 引入的独立子树，如需更新用 `git subtree pull --prefix=pc origin subtree/pc`。
2. 跨端改动放在同一个提交里（例如「后端加接口 + 安卓端调用」），避免只改一半。
3. 提交信息用中文，前缀 `feat` / `fix` / `docs` / `chore`，必要时在正文写清影响的端。
4. **不要提交本机配置与口令**：`server/config.properties`、`Android_app/local.properties`、`.tools/` 均已忽略。

## 当前功能

### Android App（`Android_app/`）

- **首页**：腕带实时数据看板、今日建议。今日建议优先由远端模型根据真实腕带指标生成（「AI 思考中…」状态），
  未登录/超时/失败自动回落本地规则建议，并按「日期 + 指标签名」缓存。
- **理疗**：加热控制与装置反馈（对应固件 `0xBC`/`0xBE` 等指令帧）；`0xBE` 可开启 112 字节原始 IMU 扩展帧。
- **手环**：BLE 连接、实时姿态、蓝牙链路诊断（`状态 → 权限/蓝牙 → CCCD 订阅 → 通知块 → 有效帧 → 最近一帧`）。
- **科普 · 咨询**（`EduConsultFragment`）：同一容器内上下比例分屏，中间把手可拖动（四档吸附）、点击切换全屏；
  上半部分是科普视频横滑与图文列表（搜索过滤、全屏文章/视频详情页），下半部分是咨询面板（AI / 人工问诊、
  非对话区可折叠、分屏比例持久化）。未登录点咨询会跳转「我的」页登录。
  科普内容由 `EduContentRepository` 从后端 MySQL `edu_content` 拉取并本地缓存，断网回落 `strings.xml` 内置 8 条；
  文章支持网络封面与来源/审核署名，视频支持 MediaController 进度拖动、封面海报与加载失败提示。
- **动作特征**：`MotionFeatures` 从现有双 MPU6050 帧补算角速度/角加速度峰值、往复周期、yaw、
  高频微颤、复合姿态暴露、最长不良姿态与数据质量分，每 10 秒上报 `/api/motion/feature`。
- **我的**：账号卡点击弹出登录（云端登录 + 可折叠的「高级：同步腕带数据到电脑」局域网配对）；资料编辑与云端同步；退出登录。

### 后端（`server/`）

- 账号：管理员/医生网页登录（`/api/auth/login`）、App 注册与登录（`/api/auth/register`、`/api/auth/app-login`，登录即写授权记录）、
  PBKDF2 口令、内存会话（Cookie + Bearer 双形态）、同 IP 失败限流。
- 医护网页：`/login`、`/doctor`（医生工作台）、`/operation`（运营中心 + 科普内容管理）。
  医生端与管理端采用 `pc/` 子树的 Wrist Guard Console 视觉风格（白色/深色侧边栏，样式在 `web/assets/console.css`）。
- 医患问诊：患者选医生、提问，医生工作台回复，App 5 秒增量轮询。
- 局域网同步：`/api/patients/me`、`/api/sessions`、`/api/records:batch`、`/api/alerts`，
  以及 `/api/motion/feature`（动作特征）、`/api/device/event`（固件事件闭环）。
- 科普内容：`/api/edu/content`（公开读，支持 kind/q/since 增量；管理员 `all=1` 读草稿与下架、POST/PUT/DELETE 维护），
  媒体文件放 `server/web/media`，通过 `/media/*` 提供 MIME 与 HTTP Range（206）断点播放，后期可直接把 URL 迁到对象存储。
- AI 代理：`/api/ai/status`、`/api/ai/chat`，支持远端 Ollama（`deepseek-r1:7b`，`think=false`）或 DeepSeek；Key 只在服务端。
- 两种存储模式：`auth.store=mysql` 或 `memory`（内存演示，重启清空，不需要 MySQL）。

### 固件（`hardware/`）

- 双 MPU6050 姿态融合（100Hz）、BLE 50Hz 64 字节帧 + CRC、振动/姿势提醒、NTC+PID 加热与安全保护。
- `0xBE` 命令可开启 112 字节原始 IMU 扩展帧（追加两片 MPU6050 原始 acc/gyro）；
  ABCF 状态帧 `[12..14]` 回传设备事件码（振动/热敷/校准/NTC/I2C/理疗会话）、电量与 I2C 失败计数。
- 接线、协议、调试与加热整定见 `hardware/README.md`、`hardware/docs/PROTOCOL.md`、`hardware/docs/DEBUG.md`、`hardware/docs/HEATER.md`。

## 运行环境

- **JDK 17 及以上**：`server/start.bat` 与 `Android_app/build.bat` 自动探测，顺序为
  `JAVA_HOME` → 仓库内 `.tools\jdk17\jdk-*` → `PATH` 里的 `javac`；低于 17 会被跳过。
  仓库内 `.tools/` 不入库，换机器装好 JDK 17+ 或设置 `JAVA_HOME` 即可。
- **Android SDK**：`Android_app/local.properties`（不入库）指向本机 SDK；`minSdk 26 / targetSdk 34`。
- **MySQL 8.0+**（仅 MySQL 模式需要）。
- **PlatformIO**（仅烧录/编译固件需要）。
- 所有 bat 脚本使用相对路径（`%~dp0`、`..\`），仓库整体换盘符也能运行；控制台统一 `chcp 65001`。

## 快速开始

### 1. 后端 · 演示模式（无需 MySQL）

```bat
cd server
start.bat
```

默认加载 `config.demo.properties`（内存存储），打开 <http://localhost:8080/login>：

- 管理员：`admin / admin123`
- 医生：`doctor / doctor123`（另有 `doctor2`、`doctor3`，均为 `doctor123`）
- App 演示患者：`patient@tendonai.cn / 123456`

演示数据在内存中，重启即清空。

也可用 Gradle（Groovy DSL，`server/build.gradle`）构建/启动：`cd server && gradlew build`、
`gradlew runDemo`、`gradlew installRuntime`；详见 `server/README.md`。

### 2. 后端 · MySQL 模式

```sql
CREATE DATABASE tendonai DEFAULT CHARACTER SET utf8mb4;
```

```bat
cd server
copy config.example.properties config.properties
:: 编辑 config.properties：填写 db.password、bootstrap.admin.password（不要用 admin123）
start.bat config.properties
```

- `config.properties` 已被 `.gitignore` 忽略，只存在于本机，**不要提交**；仓库里只保留
  `config.example.properties` 模板和演示用的 `config.demo.properties`。
- 启动日志出现 `存储模式 mysql，数据库 可用` 即成功；`db.autoInit=true` 会依次执行
  `sql/tendonai_schema.sql`、`backend_auth.sql`、`consult.sql`、`lan_sync.sql`
  （均为 `CREATE TABLE IF NOT EXISTS`），并补齐演示医生与演示患者账号。
- 控制台 `admin / admin123` 只用于演示模式；MySQL 模式首次启动会用你在配置里填的管理员口令。

### 3. 安卓端

```bat
cd Android_app
build.bat                        :: 默认 assembleDebug，自动使用仓库内 JDK 17
build.bat clean assembleDebug    :: 需要别的任务就往后传参数
```

产物在 `Android_app/app/build/outputs/apk/debug/`。

- 模拟器默认服务器地址为 `http://10.0.2.2:8080`（指向宿主机）。
- 真机在 App「我的 → 云端连接」里填电脑局域网地址（如 `192.168.0.102:8080`），手机与电脑需在同一 WiFi；
  地址只存一份，咨询、资料同步、手环上报共用。
- 登录：App「我的 → 账号卡」或咨询页未登录提示都会打开同一个登录弹窗；局域网同步在其「高级」折叠区。
- 当前后端是明文 HTTP，`AndroidManifest` 暂保留 `usesCleartextTraffic="true"` 仅用于局域网联调，
  **上线换 HTTPS 后必须删掉**；`allowBackup` 已关闭，避免 token/资料进入系统云备份。

### 4. 固件

```bash
cd hardware
pio run                          # 编译
pio run -t upload                # 烧录（先确认 platformio.ini / 串口）
python tools/fusion_sim.py       # 不接硬件也能验证融合算法
```

## 测试账号一览（演示 / 文档用途）

| 端 | 账号 | 口令 | 说明 |
|---|---|---|---|
| 网页控制台 | `admin` | `admin123` | ADMIN，运营中心 + 医生工作台（演示默认；生产必须在 config 里改掉） |
| 网页控制台 | `doctor` / `doctor2` / `doctor3` | `doctor123` | 医生账号 |
| App / 接口 | `patient@tendonai.cn` | `123456` | 演示患者，`/api/auth/app-login` 需带 `consent:true` |

## 后端配置说明（`server/config.example.properties`）

| 配置项 | 说明 |
|---|---|
| `server.port` | 监听端口，默认 `8080` |
| `db.url` / `db.user` / `db.password` | MySQL 连接；本机值只写在未跟踪的 `config.properties` |
| `db.autoInit` | 启动时自动执行 `sql/*.sql` 建表（幂等） |
| `auth.store` | `mysql` 用数据库；`memory` 为内存演示模式 |
| `bootstrap.admin.username/password/display` | 首次启动且 `admin_user` 为空时创建的管理员 |
| `session.ttlMinutes` | 内存会话有效期，默认 720 分钟 |
| `cors.allowedOrigin` | 浏览器跨域白名单，逗号分隔、精确匹配 Origin；默认只列本机调试页，留空则完全不放开跨域；不要填 `*` |
| `ai.provider` | `ollama` 或 `deepseek`；留空则 App 回落本地导诊 |
| `ai.ollama.url/model/think/timeoutSeconds` | 远端 Ollama 原生 `/api/chat` 地址、模型、是否思考与超时（默认 180s） |
| `ai.deepseek.key` | DeepSeek Key（也可用环境变量 `DEEPSEEK_API_KEY`），只在服务端使用 |

## AI 链路说明

- **首页今日建议**（`HomeAiAdvice`）：登录后拿统一会话 token，经 `BackendClient` Bearer 调后端
  `/api/ai/chat` → 后端转发远端 Ollama/DeepSeek；失败/未登录回落本地规则建议。
- **咨询 AI 对话**（`EduConsultFragment`）：优先 `LanClient.aiChat`（同一后端 `/api/ai/chat`）；
  若编译期注入了 `DEEPSEEK_API_KEY` 可在主机不可用时直连 DeepSeek；最终兜底为 App 内置
  `agent/AgentEngine` 本地导诊（知识库 `Android_app/agent/data/knowledge_base.json`），并把真实腕带指标注入提示词。
- **统一登录态**：会话 token 只保存在 `BackendConfig`（`tendonai_backend` 的 `token`），
  `ConsultSession` 只负责登录态/授权/问诊线程并代理读写同一个 token；服务器地址同样只保留 `base_url` 一个键。
- 远端模型返回为空、超时、未配置时均有明确降级，不会卡住 UI；对话中显示「AI 正在思考…」占位气泡。

## 安全与上线前检查

- [ ] `server/config.properties` 未入库；仓库内无真实口令/Key（历史提交里泄露过的口令已经/应当轮换）。
- [ ] MySQL 使用专用库账号并设置强口令；管理员 `bootstrap` 口令改为强口令，医生演示账号上线前改密或删除。
- [ ] `cors.allowedOrigin` 只列真实前端 Origin（同源网页可留空），不要用 `*`。
- [ ] 反向代理终止 TLS（HTTPS），然后删除 AndroidManifest 的 `usesCleartextTraffic="true"`。
- [ ] `Android_app/local.properties`、`Android_app/dist/` 等本机信息/产物不要提交。
- [ ] 审查 `session.ttlMinutes` 与同 IP 限流策略（当前内存会话，重启会全部失效）。

## 常见问题

- **App 在线登录失败 / 一直走本地降级**：先看后端启动日志是否显示 `数据库 可用`。
  MySQL 报 `Access denied` 说明 `server/config.properties` 的 `db.user/db.password` 与本机 MySQL 不一致；
  修正本机配置后重启。只想调 UI 可直接用默认的演示模式（`start.bat`）。
- **真机连不上电脑**：确认同一 WiFi、IP 是电脑局域网地址（不是虚拟机网卡）、Windows 防火墙放行 8080、
  App 里填的是 `IP:8080`；连错地址时改用「我的 → 云端连接」重新保存。
- **蓝牙收不到数据**：看「手环 → 蓝牙链路诊断」判定链（CCC 订阅、通知块、有效帧、最近一帧）。
- **控制台中文乱码**：两个 bat 已切 `chcp 65001`；直接双击运行时使用默认控制台即可。
- **`app-login` 与网页登录的关系**：患者账号只在 App 登录；医生/管理员账号只用于网页工作台。
  会话 token 对 `/api/*` 通用（`TENON_SESSION` 与 `wg_session` 指向同一会话）。

## 已知缺口

1. 50Hz 原始姿态帧 `wrist_frame` 的上报接口仍未实现；App 只上报会话摘要与 1Hz 抽样（`device_record`）。
2. 会话存在服务端内存里，重启后需要重新登录；多实例部署需替换为共享存储（如 Redis）。
3. 医生回复没有推送通道，App 靠 5 秒轮询；App 在后台时不会主动提醒。
4. 网页端只有医护/运营入口，没有患者网页端。
5. 尚无自动化测试；更完整的遗留问题与整治顺序见 [`遗留问题清单.txt`](遗留问题清单.txt)。

## 文档索引

- `server/README.md` — 后端接口、目录、问诊与局域网同步细节
- `hardware/README.md`、`hardware/docs/{PROTOCOL,DEBUG,HEATER}.md` — 固件接线、协议、调试与加热
- `遗留问题清单.txt` — 遗留问题与「屎山」风险（P0/P1/P2）及修复记录
