# 医院基础咨询 Agent —— REST 接口 & Java 客户端

## 一、接口总览

Agent 后端是一个运行中的 Flask 服务，默认地址 `http://localhost:8000`，对外暴露标准 HTTP/JSON 接口。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/health` | 健康检查，确认后端在线 |
| POST | `/api/v1/chat` | **核心咨询接口**：提问 + 会话 ID → 导诊回答 |
| POST | `/api/v1/reset` | 清空指定会话的记忆，开启新一轮对话 |

> 另有 `/api/chat`、`/api/reset` 为旧版接口，供内置网页聊天界面使用，Java 客户端请用 `/api/v1/*`。

### 1. 健康检查

```http
GET /api/v1/health
```

响应：
```json
{"code": 0, "message": "ok", "data": {"status": "UP", "service": "hospital-consult-agent", "version": "1.0"}}
```

### 2. 咨询接口（核心）

```http
POST /api/v1/chat
Content-Type: application/json; charset=UTF-8
```

请求体：
```json
{
  "sessionId": "java-a1b2c3d4",
  "text": "最近头晕失眠，挂什么科？"
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| `sessionId` | string | 否 | 会话标识；不传则服务端自动生成。同一 ID 多次请求可保持多轮上下文 |
| `text` | string | 是 | 用户提问，最长 1000 字符 |

成功响应（HTTP 200）：
```json
{
  "code": 0,
  "message": "ok",
  "sessionId": "java-a1b2c3d4",
  "data": {
    "sessionId": "java-a1b2c3d4",
    "answer": "📍 建议挂号科室：神经内科\n（依据：您提到了「头晕、失眠」…）…",
    "mode": "knowledge-base",
    "retrieved": {
      "departments": [{"department": "神经内科", "desc": "...", "matched_symptoms": ["头晕","失眠"]}],
      "emergency": [],
      "guides": [],
      "location": {"is_location_query": false, "departments": [], "elevator": false, "toilet": false}
    }
  }
}
```

| 字段 | 说明 |
|------|------|
| `code` | 0 = 成功；非 0 = 失败 |
| `message` | 结果说明 |
| `data.answer` | Agent 回答正文（导诊/科普/流程/院内导航） |
| `data.mode` | `knowledge-base`（内置知识库）或 `llm`（已配置大模型） |
| `data.retrieved` | 知识库检索命中详情，可用于展示“工具调用”过程 |

错误响应：
```json
{"code": 1001, "message": "text 不能为空", "data": null}
```

### 3. 重置会话

```http
POST /api/v1/reset
Content-Type: application/json
```
```json
{"sessionId": "java-a1b2c3d4"}
```
```json
{"code": 0, "message": "ok", "data": {"sessionId": "java-a1b2c3d4", "reset": true}}
```

---

## 二、Java 客户端

文件：`java/HospitalAgentClient.java`（纯 JDK 11+，无第三方依赖）。

### 编译与运行

```bash
cd java
javac HospitalAgentClient.java
java HospitalAgentClient                       # 默认连 http://localhost:8000
java HospitalAgentClient http://192.168.1.10:8000   # 指定后端地址
```

### 核心用法

```java
// 1. 创建客户端（baseUrl 为后端地址）
HospitalAgentClient client = new HospitalAgentClient("http://localhost:8000");

// 2. 健康检查
if (!client.health()) throw new RuntimeException("后端未启动");

// 3. 单轮咨询
HospitalAgentClient.ConsultResult r = client.chat("最近头晕失眠，挂什么科？");
System.out.println(r.getAnswer());        // 回答正文
System.out.println(r.getRetrieved());     // 检索命中（工具调用证据）

// 4. 多轮对话：同一 client 自动复用会话，可承接上文
client.chat("那这个科在几楼？");            // 能理解“这个科”=上一轮的神经内科

// 5. 异步调用（不阻塞）
client.chatAsync("牙疼挂什么科？").thenAccept(x -> System.out.println(x.getAnswer()));

// 6. 按用户维度管理会话（服务端场景）
client.chat("user-1001", "孩子发烧39度");
client.reset("user-1001");                 // 清空该用户会话

// 7. 结果判读
if (r.isSuccess()) { ... } else { System.out.println(r.getCode() + ": " + r.getMessage()); }
```

### 客户端提供的 API

| 方法 | 说明 |
|------|------|
| `consultResult chat(String text)` | 咨询，自动复用当前会话 |
| `consultResult chat(String sessionId, String text)` | 咨询，指定会话 ID |
| `CompletableFuture<ConsultResult> chatAsync(String text)` | 异步咨询 |
| `boolean reset()` / `reset(String sessionId)` | 清空会话 |
| `boolean health()` | 健康检查 |
| `String getSessionId()` | 获取当前会话 ID |

`ConsultResult` 常用方法：`isSuccess()`、`getCode()`、`getAnswer()`、`getMode()`、`getRetrieved()`、`getSessionId()`。

### 设计要点

- 使用 JDK 内置的 `java.net.http.HttpClient`，无需引入 Gson/Jackson 等第三方库；
- 内置轻量 JSON 转义与解析（支持字符串中引号、换行、中文转义），能正确取回回答正文和嵌套的检索结果；
- 连接超时 5 秒、读取超时 30 秒；`health()` 失败返回 `false` 而非抛异常，便于做服务可用性探测；
- 回答中的急症警示、院内导航、免责声明均由后端生成，客户端只负责传输与展示。

---

## 三、启动后端

```bash
cd hospital-agent
pip install flask flask-cors
python app.py        # 监听 0.0.0.0:8000
```

配置大模型（可选，不配则走内置知识库）：
```bash
export OPENAI_API_KEY=sk-xxx
export OPENAI_BASE_URL=https://api.openai.com/v1   # 或其他兼容接口
export OPENAI_MODEL=gpt-4o-mini
```

## 四、测试

```bash
cd hospital-agent
python test_agent.py    # 19 个用例：安全性 / 分诊 / 急症 / 流程 / 院内导航
```
