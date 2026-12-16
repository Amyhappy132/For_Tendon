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
 * AI 对话代理，支持两种提供方：
 * <ul>
 *   <li>{@code deepseek}：DeepSeek 云端 Chat Completions（OpenAI 兼容协议）；</li>
 *   <li>{@code ollama}：远程 Ollama 服务（OpenAI 兼容 /v1/chat/completions 或原生 /api/chat）。</li>
 * </ul>
 *
 * <p>Key 只存在服务端配置或环境变量，接口只返回回答文本，永不下发 Key。
 * 未配置可用提供方时返回 no_key，App 会回落到本地导诊 Agent。
 */
public final class Ai {

    private Ai() { }

    private static String provider = "deepseek";
    private static String apiKey = "";
    private static String endpoint = "https://api.deepseek.com/chat/completions";
    private static String model = "deepseek-chat";
    private static int maxTokens = 1024;
    private static int timeoutSeconds = 45;
    /** 是否使用 Ollama 原生 /api/chat 协议（否则走 OpenAI 兼容 /v1/chat/completions）。 */
    private static boolean nativeOllama = false;
    private static boolean ollamaUrlSet = false;
    /** Ollama 思考开关：null=不传，false/true 透传 think 字段（/api/chat 下可关闭深思）。 */
    private static Boolean think = null;

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public static void configure(Config config) {
        String p = config.get("ai.provider", "");
        String ollamaUrl = config.get("ai.ollama.url", "");
        if (p == null || p.isBlank()) {
            // 没显式指定提供方时，配了 Ollama 地址就优先走 Ollama
            p = (ollamaUrl != null && !ollamaUrl.isBlank()) ? "ollama" : "deepseek";
        }
        provider = p.trim().toLowerCase();

        if ("ollama".equals(provider)) {
            String url = ollamaUrl == null ? "" : ollamaUrl.trim();
            ollamaUrlSet = !url.isEmpty();
            if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            nativeOllama = url.endsWith("/api/chat");
            if (!nativeOllama && !url.contains("/v1/chat/completions")) {
                url = url + "/v1/chat/completions";
            }
            endpoint = url;
            String m = config.get("ai.ollama.model", "");
            model = (m == null || m.isBlank()) ? "qwen2.5:7b" : m.trim();
            String key = config.get("ai.ollama.key", "");
            apiKey = key == null ? "" : key.trim();
            int mt = config.getInt("ai.ollama.maxTokens", 1024);
            maxTokens = mt > 0 ? mt : 1024;
            int ts = config.getInt("ai.ollama.timeoutSeconds", 120);
            timeoutSeconds = ts > 0 ? ts : 120;
            think = null;
            String thinkStr = config.get("ai.ollama.think", "");
            if (thinkStr != null && !thinkStr.isBlank()) {
                String t = thinkStr.trim().toLowerCase();
                if ("false".equals(t) || "0".equals(t) || "no".equals(t)) think = Boolean.FALSE;
                else if ("true".equals(t) || "1".equals(t) || "yes".equals(t)) think = Boolean.TRUE;
            }
        } else {
            String key = config.get("ai.deepseek.key", "");
            if (key == null || key.isBlank()) {
                key = System.getenv("DEEPSEEK_API_KEY");
            }
            apiKey = key == null ? "" : key.trim();
            String url = config.get("ai.deepseek.url", "");
            endpoint = (url == null || url.isBlank()) ? "https://api.deepseek.com/chat/completions" : url.trim();
            String m = config.get("ai.deepseek.model", "");
            model = (m == null || m.isBlank()) ? "deepseek-chat" : m.trim();
            int mt = config.getInt("ai.deepseek.maxTokens", 1024);
            maxTokens = mt > 0 ? mt : 1024;
            timeoutSeconds = 45;
            nativeOllama = false;
            think = null;
        }
    }

    public static boolean configured() {
        if ("ollama".equals(provider)) {
            return ollamaUrlSet;
        }
        return !apiKey.isEmpty();
    }

    public static String provider() {
        return provider;
    }

    public static String model() {
        return model;
    }

    /** 启动横幅展示用：如 “Ollama(qwen2.5:7b)” 或 “DeepSeek(deepseek-chat)”。 */
    public static String label() {
        String name = "ollama".equals(provider) ? "Ollama" : "DeepSeek";
        return name + "(" + model + ")";
    }

    /**
     * 调用当前配置的 AI。成功返回 {ok:true, content:"..."}；
     * 失败返回 {ok:false, error:"no_key|upstream_error|empty_response", msg:"..."}。
     */
    public static Map<String, Object> chat(List<Map<String, Object>> messages) {
        Map<String, Object> out = new LinkedHashMap<>();
        String label = "ollama".equals(provider) ? "Ollama" : "DeepSeek";
        if (!configured()) {
            out.put("ok", false);
            out.put("error", "no_key");
            out.put("msg", "管理员尚未配置 " + label + " 服务地址/Key");
            return out;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        body.put("stream", false);
        if ("ollama".equals(provider) && think != null) {
            // /api/chat 原生协议支持 think=false，可关闭推理型模型的长时间深思
            body.put("think", think);
        }
        if (nativeOllama) {
            Map<String, Object> options = new LinkedHashMap<>();
            options.put("num_predict", maxTokens);
            body.put("options", options);
        } else {
            body.put("max_tokens", maxTokens);
        }
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.str(body)));
            if (!apiKey.isEmpty()) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            String raw = resp.body() == null ? "{}" : resp.body();
            Map<String, Object> parsed;
            try {
                parsed = Json.asObject(Json.parse(raw));
            } catch (Exception ignored) {
                parsed = new LinkedHashMap<>();
            }
            if (resp.statusCode() / 100 != 2) {
                String detail;
                Object err = parsed.get("error");
                if (err instanceof Map<?, ?>) {
                    Map<String, Object> errObj = Json.asObject(err);
                    detail = Json.string(errObj, "message", "HTTP " + resp.statusCode());
                } else if (err != null) {
                    detail = String.valueOf(err);
                } else {
                    detail = Json.string(parsed, "message", "HTTP " + resp.statusCode());
                }
                out.put("ok", false);
                out.put("error", "upstream_error");
                out.put("msg", label + " 接口返回 " + resp.statusCode() + "：" + detail);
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
                // Ollama 原生 /api/chat 返回 {"message":{"role":"assistant","content":"..."}}
                Map<String, Object> msg = Json.asObject(parsed.get("message"));
                content = Json.string(msg, "content", "");
            }
            if (content == null || content.trim().isEmpty()) {
                out.put("ok", false);
                out.put("error", "empty_response");
                out.put("msg", label + " 返回内容为空");
                return out;
            }
            out.put("ok", true);
            out.put("content", content);
            out.put("provider", provider);
            out.put("model", model);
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
            out.put("msg", "调用 " + label + " 失败：" + e.getMessage());
            return out;
        }
    }
}
