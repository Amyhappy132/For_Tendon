# TendonAI Backend

TendonAI 的 Java 登录后端：账号登录 / 注册 / 会话鉴权 / 「登录即授权」审计，并把两张业务看板放在登录之后。

零框架、零构建工具，只依赖 MySQL JDBC 驱动（已放在 `lib/`）。JDK 17+ 即可编译运行。

## 目录

```
config.properties           MySQL 模式配置（默认）
config.demo.properties      无数据库演示配置
build.sh / run.sh           编译 / 启动脚本
lib/mysql-connector-j-*.jar MySQL 8 驱动
sql/tendonai_schema.sql     从 TendonAI 项目复制的腕部逐帧/风险表结构
sql/backend_auth.sql        后端扩展表：admin_user / app_credential / login_audit / user_profile
sql/consult.sql             医患咨询三张表（启动自动建表）
sql/lan_sync.sql            手机局域网同步：device_session / device_record / device_alert
src/main/java/...           服务端源码
web/login.html              登录页（医生 / 运营人员入口，不面向患者）
web/doctor.html             医生工作台（需 DOCTOR/ADMIN）
web/operation.html          数据运营中心（需 ADMIN）
```

三页共用 `web/assets/app.css` 与 `web/assets/common.js`（含 SVG 折线图、环形图），无第三方前端依赖，离线可用。

## 快速启动

### 1. 无 MySQL 演示模式（开箱即用）

Windows 下直接双击 `start.bat`（或命令行 `start.bat config.demo.properties`）；脚本会自动找 JDK、首次自动编译，然后启动服务。MySQL 模式用 `start.bat config.properties`。

Git Bash / Linux 下：

```bash
bash build.sh
bash run.sh config.demo.properties
```

打开 http://localhost:8080/login

- 控制台：`admin / admin123`（ADMIN，可进运营中心与医生工作台）
- App 账号不在网页登录，改由 Android 端调用 `/api/auth/app-login`；演示模式内存里预置了 `patient@tendonai.cn / 123456` 供接口联调

演示模式数据存内存，重启清空；用于验证登录、授权勾选、角色权限和页面。

### 2. MySQL 模式

先建库并按需修改 `config.properties`：

```sql
CREATE DATABASE tendonai DEFAULT CHARACTER SET utf8mb4;
```

```bash
bash build.sh
bash run.sh config.properties
```

`db.autoInit=true` 时启动会依次执行 `sql/tendonai_schema.sql`、`sql/backend_auth.sql`、`sql/consult.sql` 和 `sql/lan_sync.sql`（都是 `IF NOT EXISTS`，可重复执行）。首次启动若 `admin_user` 为空，会创建配置里的默认管理员，并补齐三个演示医生：

| 账号 | 密码 | 角色 | 科室 |
|---|---|---|---|
| `admin` | `admin123` | ADMIN（运营中心 + 工作台） | — |
| `doctor` | `doctor123` | DOCTOR | 康复医学科 · 李明远 |
| `doctor2` | `doctor123` | DOCTOR | 手外科 · 陈静 |
| `doctor3` | `doctor123` | DOCTOR | 中医科 · 王珂 |

上线前请改密码并插入自己的医生/运营账号：

```sql
-- 密码哈希可用服务端 Password.hash() 生成，格式为 迭代次数$saltB64$hashB64
INSERT INTO admin_user(username,password_hash,display_name,role,status)
VALUES ('doctor01', '<PBKDF2_HASH>', '陈志远', 'DOCTOR', 1);
INSERT INTO doctor_profile(admin_id,department,title,specialty)
SELECT id,'康复医学科','主治医师','腱鞘炎保守治疗' FROM admin_user WHERE username='doctor01';
```

Windows 下脚本用 Git Bash 执行；若已装 JDK 17+ 并设好 `JAVA_HOME`，也可直接用 `javac`/`java`。

## API

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/auth/login` | 控制台登录 `{username,password}` → Cookie + token + role |
| POST | `/api/auth/app-login` | App 登录 `{account,password,consent:true}`；未勾选同意返回 403 |
| POST | `/api/auth/register` | App 注册 `{account,password,displayName,consent:true}` |
| GET | `/api/auth/me` | 当前登录态 |
| POST | `/api/auth/logout` | 注销会话 |
| POST | `/api/auth/consent/revoke` | 撤回上传授权，写一条 `action=0` 的 `consent_record` |
| GET | `/api/user/profile` | 读当前 App 用户资料（姓名/性别/年龄/身高/体重/惯用手） |
| POST | `/api/user/profile` | 覆盖保存资料；姓名同时写回 `app_user.display_name` |
| GET | `/api/dashboard/doctor` | 医生端数据（DOCTOR/ADMIN） |
| GET | `/api/dashboard/operation` | 运营端数据（仅 ADMIN） |
| GET | `/api/doctors` | 可接诊医生列表（App 选医生用） |
| GET | `/api/consult/threads` | 患者自己的咨询会话线 |
| POST | `/api/consult/threads` | 患者选医生 `{doctorId}`，同一对组合复用同一条会话 |
| GET | `/api/consult/messages?threadId=&sinceId=` | 患者增量拉消息（`sinceId` 为 0 时拿全量） |
| POST | `/api/consult/messages` | 患者提问 `{threadId,body}` |
| GET | `/api/doctor/threads` | 医生收件箱（ADMIN 看全部，DOCTOR 只看自己的） |
| GET | `/api/doctor/messages?threadId=&sinceId=` | 医生增量拉消息 |
| POST | `/api/doctor/messages` | 医生回复 `{threadId,body}` |
| GET | `/health` | 健康检查与数据库状态 |

会话写在 `HttpOnly; SameSite=Lax` Cookie 里，同时返回 token 供 App 用 `Authorization: Bearer <token>` 调用接口。

`/api/user/profile` 只对 App 患者账号开放：医生/管理员访问返回 403，未登录返回 401，
`user_id` 只从会话取，不接受客户端传入，防止改别人的资料。

### App 端对接（已实现）

Android 端 `BackendClient` + `ConsultFragment` + `ProfileFragment` 已经接上：

1. 登录弹窗勾选同意后调 `POST /api/auth/app-login`，成功则保存返回的 token 与姓名；
   后端不可达（连接失败）才降级为本地登录，账号密码被拒（401/403）不会降级；
2. token 存在 `ConsultSession`，资料页保存时带 `Authorization: Bearer <token>` 调 `POST /api/user/profile`；
3. 资料页进入时若已登录，会先 `GET /api/user/profile` 拉一次云端值覆盖表单；
4. 退出登录调 `POST /api/auth/logout` 并清本地 token（本地对话与资料缓存保留）。

服务器地址在「我的 → 云端连接」里可改：模拟器用 `http://10.0.2.2:8080`（指向宿主机），
真机填电脑局域网 IP。当前是明文 HTTP，Manifest 开了 `usesCleartextTraffic`，上线必须换 HTTPS 并关掉。

### 医患问诊（已实现）

数据流是一条直线，没有消息队列也没有 WebSocket：

```
App 选医生  →  POST /api/consult/threads        建/复用 consult_thread
App 提问    →  POST /api/consult/messages       consult_thread_message(insert) + doctor_unread+1
医生端网页  →  GET  /api/doctor/threads         收件箱（5 秒轮询）
医生回复    →  POST /api/doctor/messages        insert + patient_unread+1
App 收回复  →  GET  /api/consult/messages?sinceId=  5 秒轮询，拉到后 patient_unread 清零
```

- 权限：患者只能读写自己的会话；医生只能读写派给自己的；ADMIN 可看全部（用于兜底）。
- 未读：会话线上有 `patient_unread` / `doctor_unread` 两个计数，谁拉消息谁清零。
- 增量：消息 id 单调递增，客户端记 `sinceId`，轮询只回新消息，不会重复渲染历史。
- AI 问诊不落这张表：`consult_message` 只记录 App 本地 AI 会话，医生收件箱里只有患者主动提的问题。

服务端每次 App 登录都会往 `consent_record` 写一条 `source=app_login` 授权记录，成功/失败登录都写 `login_audit`。

## 安全设计

- 密码 PBKDF2WithHmacSHA256，120000 次迭代 + 每账号随机 salt，数据库不存明文。
- 会话 token 32 字节安全随机，服务端内存表 + TTL；浏览器侧 HttpOnly Cookie。
- 同一 IP 连续失败 5 次锁定 5 分钟。
- 角色分级：医生端只能看医生看板，运营中心仅 ADMIN 可见；页面和 API 双重校验。
- 授权版本 `data-upload-v1` 与 Android 端 `ConsultSession.POLICY_VERSION` 对齐。

## 看板来源与数据口径

两张页面还原自需求中的 WorkBuddy 分享页：

- 医生端：<https://www.workbuddy.cn/space/d/eDfUThdIv6f3D8yRjtO9Mi?source=2&activity_share_code=71b9b141d629e6291af829f770ecfbd6>
- 运营中心：<https://www.workbuddy.cn/space/d/X77edZD9S3H3t26tIXAleh?source=2&activity_share_code=9026ed82c32b1ef1bb746c03a5802eae>

页面文案、颜色和图表结构与原页面一致；图表明细使用原页面数值作为演示数据。连接 MySQL 后，核心计数（用户数、设备数、今日答疑、待答问题、风险预警）自动改为从 `app_user` / `device` / `consult_message` / `wrist_risk_event` 实时统计，页面底部会标注数据来源。

## 手机局域网同步（Android → 本后端 → 医生网页）

安卓端合入的 `LanClient` / `DeviceReporter` 原先按桌面主机 `wristguard.db` 那套协议调用，
仓库里并没有那个主机进程。现在把这些接口直接映射到本后端，手机和医生网页共用一个服务：

```
ESP32-C3 --BLE--> Android --HTTP--> server:8080 --MySQL--> 医生网页
```

| 接口 | 作用 |
|---|---|
| `POST /api/auth/login\|register` | 兼容 `username/password`，同时下发 `TENON_SESSION` 和 `wg_session` 两个 Cookie |
| `GET /api/patients/me` | 返回 `patient.id`（安卓端保存为 patient_id） |
| `POST /api/sessions` | 按 `client_id` 幂等建会话 |
| `POST /api/records:batch` | 1Hz 腕带抽样批量写入 `device_record` |
| `POST /api/alerts` | 风险告警写入 `device_alert` |
| `GET /api/ai/status`、`POST /api/ai/chat` | 未配置 Key 时明确返回 `no_key`，安卓回落本地导诊 Agent |

配置方法：

1. 电脑和手机连同一个 WiFi，查电脑局域网 IP（`ipconfig`，如 `192.168.0.102`）。注意虚拟机网卡
   （`192.168.196.x`）不是手机能访问的那个地址。
2. 双击 `server\start.bat config.properties`，服务监听 `0.0.0.0:8080`，局域网可直连。
3. App「咨询 → 服务器」或「我的 → 云端连接」填 `192.168.0.102:8080`，账号
   `patient@tendonai.cn / 123456`，勾选同意。局域网配对登录视为已同意上传。
4. 手环页连上 ESP32-C3 后，App 每 1 秒抽样、每 10 条批量上报；断网进本地 outbox，恢复后重传。

蓝牙收不到数据时，在 App「手环连接 → 蓝牙链路诊断」查看判定链：
`状态 → 权限/蓝牙 → CCCD 订阅 → 通知块 → 有效帧 → 最近一帧`。

- 通知块为 0：订阅/连接问题（ROM 拒写 CCCD、设备没广播、连错设备）。
- 通知块在涨、有效帧停在 0：协议或 CRC 问题（固件与 App 版本不一致）。
- 有效帧来过但「最近一帧」持续增大：固件侧 I2C 传感器掉线，看 ESP32 串口 `[A] 本秒 0 帧（I2C 故障）`。

## 已知边界

- 会话表在内存里，进程重启即失效；多实例部署请换 Redis。
- 未启用 HTTPS，生产环境需在反向代理层终止 TLS。
- 手机上报的是 1Hz 抽样（`device_record`），**50Hz 原始姿态帧 `wrist_frame` 的上传接口仍未实现**；医生端姿态曲线目前是演示数据。
- 看板图表是演示数据，不能作为真实业务结论。
