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
| GET | `/api/user/profile` | 读当前 App 用户资料（姓名/性别/年龄/身高/体重/惯用手） |
| POST | `/api/user/profile` | 覆盖保存资料；姓名同时写回 `app_user.display_name` |
| GET | `/api/dashboard/doctor` | 医生端数据（DOCTOR/ADMIN） |
| GET | `/api/dashboard/operation` | 运营端数据（仅 ADMIN） |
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
