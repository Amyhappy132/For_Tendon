import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Executors;

/**
 * 医院咨询 Agent —— Java 原生 REST 服务（零第三方依赖）
 * 接口：
 *   GET  /api/v1/health   健康检查
 *   POST /api/v1/chat     统一咨询接口（code/message/data）
 *   POST /api/v1/reset    清空会话
 *   POST /api/chat        旧版接口（兼容网页）
 *   POST /api/reset       旧版接口
 *   GET  /                网页聊天界面（静态资源）
 */
public class ApiServer {

    private static AgentEngine agent;
    private static Path staticDir;

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8000;
        String kbPath = args.length > 1 ? args[1] : "data/knowledge_base.json";

        Retriever retriever = new Retriever(kbPath);
        agent = new AgentEngine(retriever);
        staticDir = Paths.get("static").toAbsolutePath().normalize();

        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        server.createContext("/api/v1/health", ApiServer::health);
        server.createContext("/api/v1/chat", ApiServer::v1Chat);
        server.createContext("/api/v1/reset", ApiServer::v1Reset);
        server.createContext("/api/chat", ApiServer::oldChat);
        server.createContext("/api/reset", ApiServer::oldReset);
        server.createContext("/", ApiServer::staticFile);
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.start();
        System.out.println("[医小助] Java 原生服务已启动: http://localhost:" + port);
        System.out.println("[医小助] 知识库: " + Paths.get(kbPath).toAbsolutePath());
    }

    /** 统一成功响应 */
    private static Map<String, Object> ok(Object data) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("code", 0);
        r.put("message", "ok");
        r.put("data", data);
        return r;
    }

    private static Map<String, Object> fail(int code, String message) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("code", code);
        r.put("message", message);
        r.put("data", null);
        return r;
    }

    private static String newSession() {
        return "java-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    // ---------- 接口处理 ----------
    private static void health(HttpExchange ex) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "UP");
        data.put("service", "hospital-consult-agent-java");
        data.put("version", "1.0");
        data.put("runtime", "JDK " + System.getProperty("java.version"));
        sendJson(ex, 200, ok(data));
    }

    private static void v1Chat(HttpExchange ex) throws IOException {
        Map<String, Object> body = readJson(ex);
        String text = Json.str(body.get("text")).trim();
        String sid = Json.str(body.get("sessionId"));
        if (sid.isEmpty()) sid = Json.str(body.get("session_id")).trim();
        if (sid.isEmpty()) sid = newSession();
        if (text.isEmpty()) { sendJson(ex, 400, fail(1001, "text 不能为空")); return; }
        if (text.length() > 1000) { sendJson(ex, 400, fail(1002, "text 长度不能超过 1000 字符")); return; }

        Map<String, Object> result = agent.chat(sid, text);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessionId", sid);
        data.put("answer", result.get("answer"));
        data.put("mode", result.get("mode"));
        data.put("retrieved", result.get("retrieved"));
        sendJson(ex, 200, ok(data));
    }

    private static void v1Reset(HttpExchange ex) throws IOException {
        Map<String, Object> body = readJson(ex);
        String sid = Json.str(body.get("sessionId"));
        if (sid.isEmpty()) sid = Json.str(body.get("session_id")).trim();
        if (sid.isEmpty()) { sendJson(ex, 400, fail(1001, "sessionId 不能为空")); return; }
        agent.clearMemory(sid);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessionId", sid);
        data.put("reset", true);
        sendJson(ex, 200, ok(data));
    }

    private static void oldChat(HttpExchange ex) throws IOException {
        Map<String, Object> body = readJson(ex);
        String text = Json.str(body.get("text")).trim();
        String sid = Json.str(body.get("session_id"));
        if (sid.isEmpty()) sid = "web-" + newSession();
        if (text.isEmpty()) { sendJson(ex, 400, fail(1001, "empty")); return; }
        Map<String, Object> result = agent.chat(sid, text);
        result.put("session_id", sid);
        sendJson(ex, 200, result);
    }

    private static void oldReset(HttpExchange ex) throws IOException {
        Map<String, Object> body = readJson(ex);
        agent.clearMemory(Json.str(body.get("session_id")));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        sendJson(ex, 200, r);
    }

    /** 托管静态网页 */
    private static void staticFile(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (path.equals("/") || path.isEmpty()) path = "/index.html";
        Path file = staticDir.resolve(path.substring(1)).normalize();
        if (!file.startsWith(staticDir) || !Files.exists(file)) {
            sendBytes(ex, 404, "text/plain; charset=utf-8", "Not Found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String ct = path.endsWith(".html") ? "text/html; charset=utf-8"
                  : path.endsWith(".js") ? "application/javascript; charset=utf-8"
                  : path.endsWith(".css") ? "text/css; charset=utf-8"
                  : "application/octet-stream";
        sendBytes(ex, 200, ct, Files.readAllBytes(file));
    }

    // ---------- 通用收发 ----------
    private static Map<String, Object> readJson(HttpExchange ex) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[4096];
        int n;
        while ((n = ex.getRequestBody().read(tmp)) != -1) buf.write(tmp, 0, n);
        String body = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim();
        if (body.isEmpty()) return new LinkedHashMap<>();
        try {
            return Json.asMap(Json.parse(body));
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static void sendJson(HttpExchange ex, int status, Object obj) throws IOException {
        byte[] bytes = Json.stringify(obj).getBytes(StandardCharsets.UTF_8);
        sendBytes(ex, status, "application/json; charset=utf-8", bytes);
    }

    private static void sendBytes(HttpExchange ex, int status, String contentType, byte[] bytes) throws IOException {
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", contentType);
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        h.set("Access-Control-Allow-Headers", "Content-Type");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }
}
