# 医院咨询 Agent —— Java 原生接口

这是把原来的 Python 后端（Flask）**用 Java 原生重写**的版本：纯 JDK 实现，**零第三方依赖**（不用 Spring、不用 Maven 拉包），一个 `javac` 就能编译。

> **"Java 原生接口"包含两层含义，本项目都做了：**
> 1. **接口本身由 Java 提供**：`ApiServer.java` 是 Java 写的 HTTP 服务（替代 Python Flask），见下方「一、和 Python 版的关系」；
> 2. **Java 语言层的 `interface`**：`HospitalAgent.java` 是真正的 Java 原生接口，Java 程序直接 `new` 实现类、`调方法` 就能用，**不起服务、不走网络、不拼 JSON**，见下方「零、Java 原生接口」。

## 零、Java 原生接口（interface）—— 推荐用法

如果作业要求是"提供一个 Java 接口给别的类调用"，用这一层就够了，不需要启动任何服务：

```java
// 1. 拿到接口（进程内直连，零网络）
HospitalAgent agent = new LocalHospitalAgent("../data/knowledge_base.json");

// 2. 直接调方法，返回的是强类型对象 ConsultResult，不是 JSON 字符串
ConsultResult r = agent.chat("s1", "最近头晕失眠挂什么科");
System.out.println(r.getAnswer());        // 回答正文
System.out.println(r.getTopDepartment()); // 神经内科
System.out.println(r.isEmergency());      // false

// 3. 其他接口方法
agent.reset("s1");       // 清空会话记忆
agent.chat("那这个科在几楼"); // 自动会话，多轮承接
agent.isReady();         // 健康检查
agent.getMode();         // 运行模式
```

**接口定义 + 两种实现（面向接口编程，切换实现不改业务代码）：**

| 类 | 说明 |
|---|---|
| `HospitalAgent.java` | **Java 原生 `interface`**：`chat / reset / isReady / getMode / currentSession` |
| `ConsultResult.java` | 返回对象 POJO：`getAnswer()`、`getTopDepartment()`、`isEmergency()`、`getDepartments()` 等 |
| `LocalHospitalAgent.java` | 实现①：进程内直连 `AgentEngine`，**零网络、纯 Java 方法调用** |
| `HttpHospitalAgent.java` | 实现②：走 REST 调 `ApiServer`（JDK 内置 HttpClient，跨机器/跨语言时用） |
| `AgentDemo.java` | 演示：同一份业务代码，换个 `new` 就能从本地切到远程 |

运行演示：
```bash
bash build.sh
java -cp lib AgentDemo                         # 纯本地，不启动服务也能跑
java -cp lib AgentDemo /绝对路径/kb.json http://localhost:8000   # 连远程
```

演示结果：分诊（神经内科）、多轮指代（"那这个科在几楼"→神经内科位置）、导航、急症、拒答、reset 全部通过；同一接口换成 `HttpHospitalAgent` 后远程调用也通过（口腔科）。

## 一、和 Python 版的关系

| 对比 | Python 版 (app.py) | Java 原生版 (java-native) |
|---|---|---|
| HTTP 服务 | Flask | JDK 内置 `com.sun.net.httpserver.HttpServer` |
| JSON | flask.jsonify | 手写 `Json.java` 解析器/序列化器 |
| 知识库检索 | retriever.py | `Retriever.java` |
| Agent 核心 | agent.py | `AgentEngine.java` |
| 接口路径 | `/api/v1/...` | **完全一致** `/api/v1/...` |
| 依赖 | flask + flask-cors + requests | 无（只要 JDK 11+） |

接口协议、返回格式 `{code, message, data}`、知识库文件**完全共用**，网页版、Java 客户端都能直接连过来，只是把服务提供方从 Python 换成了 Java。

## 二、编译与启动

```bash
cd /workspace/hospital-agent/java-native
bash build.sh          # 编译（javac -encoding UTF-8 -d lib *.java）
bash run.sh            # 启动，默认 8000 端口
bash run.sh 9000       # 指定端口
```

编译后 `lib/` 下生成 5 个 class 文件，可直接 `java -cp lib ApiServer 8000 ../data/knowledge_base.json` 启动。

## 三、接口清单

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/health` | 健康检查，返回 JDK 版本 |
| POST | `/api/v1/chat` | **核心咨询**：传 `{sessionId, text}`，返回 `{answer, mode, retrieved}` |
| POST | `/api/v1/reset` | 清空某会话记忆 |
| POST | `/api/chat` | 旧版接口（兼容网页） |
| POST | `/api/reset` | 旧版接口 |
| GET | `/` | 网页聊天界面 |

统一响应格式：`{"code":0, "message":"ok", "data":{...}}`，错误时 `code` 非 0（1001 空文本 / 1002 超长）。已开启 CORS 跨域。

### 请求示例

```bash
curl -X POST http://localhost:8000/api/v1/chat \
  -H "Content-Type: application/json" \
  -d '{"sessionId":"s1","text":"最近头晕失眠挂什么科"}'
```

返回：
```json
{"code":0,"message":"ok","data":{
  "sessionId":"s1",
  "answer":"📍 建议挂号科室：神经内科\n（依据：您提到了「头晕、失眠」...）...",
  "mode":"knowledge-base",
  "retrieved":{"departments":[...],"emergency":[],"guides":[],"location":{...}}
}}
```

## 四、Agent 能力（与 Python 版一致）

- **四个检索工具**：症状→科室、急症识别、须知/FAQ、院内导航，`retrieved` 字段带回命中详情（可作"工具调用"证据）；
- **回答优先级**：急症提醒 > 院内导航 > 分诊建议 > 科普提示 > FAQ > 免责兜底；
- **对话记忆**：按 sessionId 保存最近 12 轮，支持"那这个科在几楼"这类多轮指代（从历史取上一轮科室）；
- **风险兜底**：识别"诊断/开药/确诊/吃什么药"等话题直接拒答；急症必带 120 提醒。

## 五、端到端验证结果

| 场景 | 输入 | 结果 |
|---|---|---|
| 急症 | 胸口剧烈疼痛还出汗 | 命中"剧烈疼痛"→ 120/急诊提醒 ✅ |
| 分诊 | 最近头晕失眠挂什么科 | 神经内科（备选心血管内科）✅ |
| 导航 | 眼科在几楼，厕所在哪 | 眼科位置 + 厕所位置 ✅ |
| 拒答 | 我得了什么病，吃什么药 | 拒答 + 引导面诊 ✅ |
| 多轮指代 | 头晕失眠→那这个科在几楼 | 承接上轮推荐神经内科并给位置 ✅ |
| 网页/旧接口/CORS/参数校验 | — | 全部通过 ✅ |

## 六、文件说明

- `HospitalAgent.java`：**Java 原生接口（`interface`）**
- `ConsultResult.java`：接口返回的强类型结果对象
- `LocalHospitalAgent.java`：接口实现①（本地直连，零网络）
- `HttpHospitalAgent.java`：接口实现②（REST 远程调用）
- `AgentDemo.java`：接口用法演示（含多轮/急症/拒答/reset）
- `Json.java`：JSON 解析/序列化（递归下降解析器，支持中文、转义、嵌套）
- `Retriever.java`：知识库加载 + 四个检索工具
- `AgentEngine.java`：回答生成 + 对话记忆 + 拒答 + 多轮指代
- `ApiServer.java`：HTTP 服务 + REST 接口 + 静态网页托管
- `build.sh` / `run.sh`：一键编译/启动
- `static/index.html`：网页聊天界面（接口兼容）
