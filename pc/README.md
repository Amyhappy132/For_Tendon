# PC 端三件套：患者端 · 医生端 · 管理端

本目录是 PC 桌面端的完整源码，与 `Android_app/`（安卓）、`server/`（Java 后端）、`hardware/`（固件）并列，
不改变原有目录结构。三端共用同一套局域网主机协议（UDP 8767 发现 + 配对码 + Cookie `wg_session`）。

| 目录 | 软件 | 技术栈 | 说明 |
|---|---|---|---|
| `patient/` | **患者端**（WristGuard 主程序） | Python 3.13，标准库 `http.server` 零框架；OpenCV + MediaPipe；Bleak；PyInstaller 打包 | 本机 HTTP 服务 + 浏览器界面；同时是可被管理端内置的「局域网主机」（`--host-only`） |
| `desktop/app-doctor/` | **医生端** exe | Electron 31（Node 20）+ 原生 HTML/JS 注入 | 只看不改，连主机看患者数据 |
| `desktop/app-admin/` | **管理端** exe | Electron 31 + 内置 `host/WristGuard.exe`（患者端 `--host-only`） | 局域网主机；管理员专属 API Key 管理面板 |

## patient/ 患者端

运行（Windows，需 Python 3.13 + 依赖）：

```bat
pip install -r requirements.txt
run_wristguard.bat            :: 普通单机模式，浏览器打开 127.0.0.1:8765
run_wristguard_lan.bat        :: 局域网主机模式（被医生端/管理端连接）
```

关键文件：

- `wristguard_client.py` 主程序：监测引擎、HTTP 接口、页面、局域网接口
- `smart_wrist_monitor.py` 视觉/腕带监测算法（角度平滑、迟滞分级、累计高风险）
- `auth_db.py` 账号/凭据（scrypt）/会话（不透明令牌 SHA-256 入库）/审计；角色 `patient/doctor/admin`
- `data_db.py` 患者、监测会话、采样、告警、日汇总
- `apikey_store.py` DeepSeek API Key 服务端存管（密文落库）、在线检测、`/api/ai/chat` 代理
- `lan_service.py` / `lan_cli.py` 发现、配对、心跳、CLI
- `remote_sync.py` 患者端 → 主机增量同步
- `packaging/` PyInstaller 打包配置（`wristguard_onefile.spec` 产出单文件 `WristGuard.exe`）
- `hand_landmarker.task` MediaPipe 手部模型（运行必需）

## desktop/ 医生端 / 管理端

```bat
:: 1) 先准备患者端单文件 exe（PyInstaller）
::    产物复制为 desktop\app-admin\host\WristGuard.exe（管理端内置主机）
:: 2) 注入登录遮罩与管理员 API Key 面板
node _inject_auth.js
node _inject_apikey.js
:: 3) 打包（需 electron 运行时，node 20）
node pack.js
```

- `_auth_gate.html` + `_inject_auth.js`：登录/配对遮罩，注入到 `app-*/ui/index.html`
- `_apikey_panel.html` + `_inject_apikey.js`：管理员专属 DeepSeek API Key 面板（仅 `role=admin` 可见，权限校验在主机端）
- `app-admin/`、`app-doctor/`：`main.js`（主进程/内置主机）、`preload.js`（contextBridge）、`lan-client.js`（HTTP 客户端）、`ui/index.html`（React 后台 + 注入面板）
- 未入库的产物：Electron 运行时（`build/`、`dist/`）、`host/WristGuard.exe`、`_src/`（反编译参考），按上面步骤生成。

## 安全约定

- 仓库内**不含**任何真实 API Key、管理员密码或令牌；`local.properties`、`logs/`、`*.db`、`__pycache__`、构建产物均已忽略。
- DeepSeek Key 只在主机端加密存储（`logs/.wg_master.key` + `app_settings`），接口只返回掩码。
