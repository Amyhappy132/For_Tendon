import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * Java 原生接口实现②：通过 REST 调用 ApiServer
 * 和 LocalHospitalAgent 实现同一个 HospitalAgent 接口，业务代码可无缝切换。
 * 用 JDK 11+ 内置 HttpClient，零第三方依赖。
 */
public class HttpHospitalAgent implements HospitalAgent {

    private final String baseUrl;
    private final HttpClient client;
    private final String sessionId = "http-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    public HttpHospitalAgent(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @SuppressWarnings("unchecked")
    @Override
    public ConsultResult chat(String sessionId, String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("text", text);
        Map<String, Object> root = post("/api/v1/chat", body);
        String code = Json.str(root.get("code"));
        if (!code.equals("0") && !code.equals("0.0")) {
            throw new RuntimeException("接口返回错误: " + Json.str(root.get("message")));
        }
        Map<String, Object> data = Json.asMap(root.get("data"));
        return new ConsultResult(Json.str(data.get("sessionId")), Json.str(data.get("answer")),
                Json.str(data.get("mode")), Json.asMap(data.get("retrieved")));
    }

    @Override
    public void reset(String sessionId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        post("/api/v1/reset", body);
    }

    @Override
    public String getMode() { return "knowledge-base(remote)"; }

    @Override
    public boolean isReady() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/health"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> resp = client.send(req,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public String currentSession() { return sessionId; }

    private Map<String, Object> post(String path, Map<String, Object> body) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = client.send(req,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return Json.asMap(Json.parse(resp.body()));
        } catch (Exception e) {
            throw new RuntimeException("调用后端失败: " + e.getMessage(), e);
        }
    }
}
