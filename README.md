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
sql/backend_auth.sql        后端认证扩展表：admin_user / app_credential / login_audit
src/main/java/...           服务端源码
web/login.html              登录页（控制台 + App 两种入口）
web/doctor.html             医生工作台（需 DOCTOR/ADMIN）
web/operation.html          数据运营中心（需 ADMIN）
```

## 快速启动

### 1. 无 MySQL 演示模式（开箱即用）

Windows 下直接双击 `start.bat`（或命令行 `start.bat config.demo.properties`）；脚本会自动找 JDK、首次自动编译，然后启动服务。MySQL 模式用 `start.bat config.properties`。

Git Bash / Linux 下：

```bash
bash build.sh
bash run.sh config.demo.properties
```

打开 http://localhost:8080/login

- 控制台：`admin / admin123`
- App：`patient@tendonai.cn / 123456`（也可在登录页直接注册新账号）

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

`db.autoInit=true` 时启动会依次执行 `sql/tendonai_schema.sql` 和 `sql/backend_auth.sql`（都是 `IF NOT EXISTS`，可重复执行）。首次启动若 `admin_user` 为空，会创建配置里的默认管理员；上线前请改密码并插入自己的医生/运营账号：

```sql
-- 密码哈希可用服务端 Password.hash() 生成，格式为 迭代次数$saltB64$hashB64
INSERT INTO admin_user(username,password_hash,display_name,role,status)
VALUES ('doctor01', '<PBKDF2_HASH>', '陈志远', 'DOCTOR', 1);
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
| GET | `/api/dashboard/doctor` | 医生端数据（DOCTOR/ADMIN） |
| GET | `/api/dashboard/operation` | 运营端数据（仅 ADMIN） |
| GET | `/health` | 健康检查与数据库状态 |

会话写在 `HttpOnly; SameSite=Lax` Cookie 里，同时返回 token 供 App 用 `Authorization: Bearer <token>` 调用接口。

### App 端对接

`ConsultFragment` / `ConsultCloud` 里把本地登录换成：

1. `POST /api/auth/app-login`，请求体含 `consent: true` 和 `consentVersion: "data-upload-v1"`；
2. 成功后保存返回的 token，`isLoggedIn()` 依赖服务端校验结果；
3. 上传腕部帧前调用 `/api/auth/me` 确认 `consentVersion` 非空；
4. 退出登录调 `/api/auth/logout`，用户主动撤回授权调 `/api/auth/consent/revoke`。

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

## 已知边界

- 会话表在内存里，进程重启即失效；多实例部署请换 Redis。
- 未启用 HTTPS，生产环境需在反向代理层终止 TLS。
- 当前没有实现逐帧上传接口，只集成了表结构和登录链路；上传接口可直接往 `wrist_frame_batch` + `wrist_frame` 写。
- 看板图表是演示数据，不能作为真实业务结论。
