package com.tendonai.backend;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DeepSeek Chat Completions 代理（OpenAI 兼容协议）。
 *
 * <p>Key 只存在服务端配置（ai.deepseek.key）或环境变量 DEEPSEEK_API_KEY，
 * 接口只返回回答文本，永不下发 Key。未配置时返回 no_key，App 会回落到本地导诊 Agent。
 */
public final class Ai {

    private Ai() { }

    private static String apiKey = "";
    private static String endpoint = "https://api.deepseek.com/chat/completions";
    private static String model = "deepseek-chat";
    private static int maxTokens = 1024;

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public static void configure(Config config) {
        String key = config.get("ai.deepseek.key", "");
        if (key == null || key.isBlank()) {
            key = System.getenv("DEEPSEEK_API_KEY");
        }
        apiKey = key == null ? "" : key.trim();

        String url = config.get("ai.deepseek.url", "");
        if (url != null && !url.isBlank()) endpoint = url.trim();

        String m = config.get("ai.deepseek.model", "");
        if (m != null && !m.isBlank()) model = m.trim();

        int mt = config.getInt("ai.deepseek.maxTokens", 1024);
        if (mt > 0) maxTokens = mt;
    }

    public static boolean configured() {
        return !apiKey.isEmpty();
    }

    /**
     * 调用 DeepSeek。成功返回 {ok:true, content:"..."}；
     * 失败返回 {ok:false, error:"no_key|upstream_error|empty_response", msg:"..."}。
     */
    public static Map<String, Object> chat(List<Map<String, Object>> messages) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!configured()) {
            out.put("ok", false);
            out.put("error", "no_key");
            out.put("msg", "管理员尚未配置 DeepSeek API Key");
            return out;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        body.put("stream", false);
        body.put("max_tokens", maxTokens);
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(45))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(Json.str(body)))
                    .build();
            HttpResponse<String> resp = CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            String raw = resp.body() == null ? "{}" : resp.body();
            Map<String, Object> parsed;
            try {
                parsed = Json.asObject(Json.parse(raw));
            } catch (Exception ignored) {
                parsed = new LinkedHashMap<>();
            }
            if (resp.statusCode() / 100 != 2) {
                Map<String, Object> errObj = Json.asObject(parsed.get("error"));
                String detail = Json.string(errObj, "message", "HTTP " + resp.statusCode());
                out.put("ok", false);
                out.put("error", "upstream_error");
                out.put("msg", "DeepSeek 接口返回 " + resp.statusCode() + "：" + detail);
                return out;
            }
            String content = null;
            Object choices = parsed.get("choices");
            if (choices instanceof List<?> list && !list.isEmpty()) {
                Map<String, Object> first = Json.asObject(list.get(0));
                Map<String, Object> msg = Json.asObject(first.get("message"));
                content = Json.string(msg, "content", "");
            }
            if (content == null || content.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "empty_response");
                out.put("msg", "DeepSeek 返回内容为空");
                return out;
            }
            out.put("ok", true);
            out.put("content", content);
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out.put("ok", false);
            out.put("error", "interrupted");
            out.put("msg", "请求被中断");
            return out;
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", "upstream_error");
            out.put("msg", "调用 DeepSeek 失败：" + e.getMessage());
            return out;
        }
    }
}
