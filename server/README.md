# TendonAI 后端（`server/`）

Java 17+ 编写的轻量后端：登录授权、医生工作台、数据运营中心、医患问诊、局域网数据同步和 AI 对话代理，
只依赖 JDK 自带的 `com.sun.net.httpserver` 与 MySQL JDBC 驱动（`lib/mysql-connector-j-8.4.0.jar`），不引第三方框架。

## 目录

```
server/
├── start.bat                       快速启动脚本（JDK 17+ 自动探测，chcp 65001，相对路径）
├── build.gradle                    Gradle 构建脚本（Groovy DSL，Java 17，零第三方框架）
├── settings.gradle / gradle.properties
├── gradlew / gradlew.bat            Gradle 8.9 Wrapper（与 Android_app 同版本，无需另装 Gradle）
├── gradle/wrapper/                  Wrapper jar 与分发配置
├── config.example.properties       MySQL 模式配置模板（提交到仓库；复制为 config.properties 后填写）
├── config.demo.properties          演示配置：auth.store=memory，无需 MySQL
├── config.properties               本机真实配置（已在 .gitignore 中，不入库！）
├── lib/mysql-connector-j-8.4.0.jar JDBC 驱动
├── sql/                            建表脚本（启动时按顺序幂等执行）
│   ├── tendonai_schema.sql         腕带监测、评估等业务表
│   ├── backend_auth.sql            admin_user / app_user / app_credential / user_profile / login_audit / consent_record
│   ├── consult.sql                 doctor_profile / consult_thread / consult_thread_message
│   ├── lan_sync.sql                device_session / device_record / device_alert
│   ├── edu_content.sql             科普视频/文章与阅读记录（含 8 条幂等种子）
│   └── motion_feature.sql          动作衍生特征 wrist_motion_feature 与设备事件 device_event
├── web/                            登录页、医生工作台、运营中心（静态 HTML/CSS/JS）
│   ├── assets/console.css          Wrist Guard Console 风格（移植自 pc/ 子树）
│   └── media/                      科普视频与封面静态目录（支持 Range 206）
└── src/main/java/com/tendonai/backend/
    ├── Main.java                   入口、路由分发、网页登录/App 登录/资料/看板
    ├── LanApi.java                 局域网同步、特征/事件上报与 AI 代理接口
    ├── EduContent.java             科普内容读写与缓存增量接口
    ├── Chat.java                   医患问诊、医生列表
    ├── Ai.java                     Ollama / DeepSeek 代理
    ├── DashboardData.java          医护/运营看板数据
    ├── DB.java / Config.java / HttpUtil.java / Json.java / Password.java / Profile.java / Principal.java / Sessions.java
    └── store/                      AuthStore 接口 + MysqlAuthStore + MemoryAuthStore
```

## 启动

### 演示模式（无需 MySQL）

```bat
cd server
start.bat
```

默认加载 `config.demo.properties`（`auth.store=memory`），数据在内存里，重启即清空。
页面：<http://localhost:8080/login>、`/doctor`、`/operation`；健康检查 `GET /health`。

| 账号 | 口令 | 角色 |
|---|---|---|
| `admin` | `admin123` | ADMIN（运营中心 + 医生工作台，仅演示口令） |
| `doctor` / `doctor2` / `doctor3` | `doctor123` | 演示医生 |
| `patient@tendonai.cn` | `123456` | 演示患者（App 登录用） |

### MySQL 模式

```sql
CREATE DATABASE tendonai DEFAULT CHARACTER SET utf8mb4;
```

```bat
cd server
copy config.example.properties config.properties
:: 修改 config.properties：db.user / db.password / bootstrap.admin.password
start.bat config.properties
```

- `config.properties` 只存在本机，**不要提交**；真实口令只写在这里。
- 启动日志出现 `存储模式 mysql，数据库 可用` 即成功；`db.autoInit=true` 会执行 `sql/*.sql`（`CREATE TABLE IF NOT EXISTS`，可重复执行），
  并补齐演示医生与演示患者账号。
- `bootstrap.admin.*` 只在 `admin_user` 为空时创建管理员，已有账号不会被覆盖；改已有管理员口令请直接操作数据库。

### Gradle 构建与运行（Groovy DSL）

`server/` 独立配置了 Gradle 8.9 + Groovy DSL（`build.gradle`），与 `Android_app/` 共用同一 Wrapper 分发包，无需另装 Gradle。
`start.bat` 仍保留原 javac 直启方式（双击秒启），两种构建并存。

```bat
cd server
gradlew build                              :: 编译并打 fat jar（含 MySQL JDBC 驱动）
gradlew runDemo                            :: 演示模式启动（无需 MySQL）
gradlew runMysql                           :: MySQL 模式启动（读取本机 config.properties）
gradlew run --args=config.demo.properties  :: 自定义配置文件
gradlew installRuntime                     :: 组装 build/runtime
cd build/runtime && java -jar tendonai-server.jar config.demo.properties
```

- `build.gradle` 设置 `options.release = 17`，即便宿主是 JDK 21/25，产物仍兼容 JDK 17。
- `gradle.properties` 中 `org.gradle.java.home=../.tools/jdk17/jdk-17.0.21.1+2` 指向仓库自带 JDK 17
  （Gradle 8.9 的 Groovy 编译器不支持 JDK 25）；换机器若没有该目录，删掉这一行或改成本机 JDK 17/21 路径。
- `build/`、`build/.gradle/` 与 `server/.gradle/` 均已忽略，不入库。

## 配置项（见 `config.example.properties`）

| 配置项 | 说明 |
|---|---|
| `server.port` | 监听端口，默认 `8080` |
| `db.url` / `db.user` / `db.password` | MySQL JDBC 地址与账号 |
| `db.autoInit` | 启动时自动执行 `sql/*.sql`（幂等） |
| `auth.store` | `mysql` 或 `memory` |
| `bootstrap.admin.username/password/display` | 初始管理员 |
| `session.ttlMinutes` | 内存会话有效期，默认 720 分钟 |
| `cors.allowedOrigin` | 跨域白名单（逗号分隔，精确匹配 Origin）。默认只放行本机调试页；留空 = 不输出任何 CORS 头（同源网页与 App 均不受影响）；不要填 `*` |
| `ai.provider` | `ollama` / `deepseek`，留空则 AI 接口返回未配置并让 App 回落本地导诊 |
| `ai.ollama.url/model/think/timeoutSeconds` | 远端 Ollama 原生 `/api/chat` 地址、模型、是否输出思考（`think=false`）与超时（默认 180s） |
| `ai.deepseek.key` | DeepSeek Key（也可用环境变量 `DEEPSEEK_API_KEY`）；只在服务端使用，不下发客户端 |

## 认证与会话

- 口令用 PBKDF2（每账号随机 salt）存库，不存明文；同 IP 连续失败有限流。
- 登录成功后在内存会话表创建随机 token，同时下发：
  - JSON 字段 `token`（Bearer 鉴权）；
  - Cookie `TENON_SESSION` 与 `wg_session`（指向同一个会话，分别供网页工作台与 Android `LanClient` 使用）。
- App 登录（`/api/auth/app-login`）必须带 `consent:true`，每次登录写一条授权记录；撤回授权用 `/api/auth/consent/revoke`。
- 安卓端只保存一份会话 token（`BackendConfig`，prefs `tendonai_backend`）和一份服务器地址（`base_url`），
  App 登录、咨询、AI、局域网同步共用。
- 会话保存在内存里，重启后全部失效，需要重新登录；多实例部署应改为共享存储。

## 接口一览

### 网页账号 / 资料

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/auth/login` | 网页控制台登录 `{username, password}`（同时兼容 Android `LanClient` 的患者账号）；返回 token 并种 Cookie |
| POST | `/api/auth/app-login` | App 登录 `{account, password, consent:true}`；未勾选同意返回 403 |
| POST | `/api/auth/register` | App 注册 `{account, password, displayName, consent:true}`；也接受 `{username, ...}` |
| POST | `/api/auth/logout` | 注销当前会话 |
| GET | `/api/auth/me` | 当前登录用户信息 |
| POST | `/api/auth/consent/revoke` | 撤回上传授权（仅 APP 用户） |
| GET / POST | `/api/user/profile` | 读取 / 保存当前患者健康资料 |
| GET | `/api/dashboard/doctor` | 医生工作台看板数据 |
| GET | `/api/dashboard/operation` | 运营中心看板数据 |
| GET | `/health` | 健康检查：`{ok, db, store}` |

### 医患问诊

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/doctors` | 医生列表 |
| GET / POST | `/api/consult/threads` | 患者查询自己的会话 / 按 `{doctorId}` 新建（或复用）会话 |
| GET / POST | `/api/consult/messages` | 患者拉消息 `?threadId=&sinceId=` / 提问 `{threadId, body}` |
| GET / POST | `/api/doctor/threads` | 医生收件箱 / 回复 `{threadId, body}` |
| GET / POST | `/api/doctor/messages` | 医生拉某会话消息 / 回复 `{threadId, body}` |

路由细节见 `Main.java` 的 `consultApi` / `doctorChatApi`，表结构见 `sql/consult.sql`。

### 科普内容（`EduContent.java`，表 `edu_content` / `edu_content_read`）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/edu/content` | 公开读取已发布内容；`kind=video\|article`、`q=` 搜索、`since=` 按 `updated_at` 增量 |
| GET | `/api/edu/content/{id}` | 详情并累计阅读/播放次数、写一条阅读记录 |
| GET | `/api/edu/content?all=1` | 管理员读取全部状态（含 draft/offline） |
| POST | `/api/edu/content` | 管理员新建内容；`coverUrl`/`mediaUrl` 仅允许 `/media/` 或 `http(s)://` |
| PUT | `/api/edu/content/{id}` | 管理员局部更新（version +1） |
| DELETE | `/api/edu/content/{id}` | 管理员软下架（`status=offline`） |

媒体文件放 `web/media/`，通过 `/media/<文件名>` 访问。`HttpUtil.file()` 支持 png/jpg/webp/gif/svg/mp4/webm MIME
与 HTTP Range（206 Partial Content），Android `VideoView` 可拖动进度；后期迁对象存储只需改 `mediaUrl`/`coverUrl`。
无 MySQL 时接口退回内存种子数据（与 App `strings.xml` 8 条一致），便于演示模式联调。

### 局域网同步、动作特征与 AI（`LanApi.java`）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/patients/me` | 当前账号患者信息（含 `patient.id`） |
| POST | `/api/sessions` | 建/复用监测会话 `{client_id, source, started_at}` |
| POST | `/api/records:batch` | 批量上传采样记录 `{session_id, records:[...]}` |
| POST | `/api/alerts` | 上传告警 |
| POST | `/api/motion/feature` | 每 10 秒上报动作衍生特征（角速度/周期/yaw/微颤/复合暴露/数据质量） |
| POST | `/api/device/event` | 固件 ABCF 上行事件（振动/热敷/校准/NTC/I2C/理疗会话） |
| GET | `/api/ai/status` | AI 是否已配置、当前 provider / model（不含 Key） |
| POST | `/api/ai/chat` | `{messages:[{role, content}]}` → `{ok, content}`；模型异常返回 `ok:false, error, msg` |

## AI 代理说明

- `ai.provider=ollama`：转发到 `ai.ollama.url`（原生 `/api/chat`），`ai.ollama.think=false` 关闭
  `deepseek-r1` 的长篇思考，避免回复为空或超时；`ai.ollama.timeoutSeconds` 默认 180。
- `ai.provider=deepseek`：转发到 DeepSeek Chat Completions，Key 优先取配置，其次环境变量 `DEEPSEEK_API_KEY`。
- 未配置 / 上游失败时返回明确错误，App 会回落到内置本地导诊（`Android_app` 的 `agent` 包）。

## 安全设计

- 口令 PBKDF2 哈希存储；API 错误对「账号不存在 / 口令错误」统一返回 `bad_credentials`，防止枚举。
- 跨域由 `cors.allowedOrigin` 白名单精确控制，只对命中的 Origin 回显并允许携带 Cookie；不使用 `*` + Credentials。
- `config.properties`、真实口令、API Key 不入库；仓库只保留 `config.example.properties` 与演示用 `config.demo.properties`。
- 生产部署前：启用 HTTPS（反向代理终止 TLS）、轮换所有演示口令、限制 `cors.allowedOrigin`、评估会话存储与限流策略。

## 已知边界

- 会话与限流计数都在内存里，重启即清空；无分布式会话。
- 医生回复没有推送通道，App 靠轮询。
- 网页端只面向医生与运营人员，没有患者网页端；患者侧只有安卓 App。
- 50Hz 原始帧（`wrist_frame`）上传接口尚未实现，目前只有会话摘要 / 抽样记录与告警。
- 无自动化测试。
