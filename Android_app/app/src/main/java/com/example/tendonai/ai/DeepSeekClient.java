package com.example.tendonai.ai;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * DeepSeek Chat Completions 客户端（OpenAI 兼容协议）。
 *
 * 只依赖 JDK/Android 自带的 HttpURLConnection 与 org.json，不新增第三方依赖。
 * 所有网络请求在单线程池执行，结果切回主线程回调。
 */
public class DeepSeekClient {

    public interface Callback {
        void onSuccess(String reply);
        void onError(String message);
    }

    private static final String ENDPOINT = "https://api.deepseek.com/chat/completions";
    private static final String MODEL = "deepseek-chat";
    private static final int MAX_TOKENS = 800;

    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    public void chat(final String apiKey, final List<ChatMessage> messages, final Callback cb) {
        pool.execute(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    JSONArray array = new JSONArray();
                    for (ChatMessage m : messages) {
                        JSONObject item = new JSONObject();
                        item.put("role", m.role);
                        item.put("content", m.content);
                        array.put(item);
                    }

                    JSONObject body = new JSONObject();
                    body.put("model", MODEL);
                    body.put("messages", array);
                    body.put("temperature", 0.6);
                    body.put("max_tokens", MAX_TOKENS);
                    body.put("stream", false);

                    conn = (HttpURLConnection) new URL(ENDPOINT).openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(60000);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey);

                    OutputStream os = conn.getOutputStream();
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    os.close();

                    int code = conn.getResponseCode();
                    InputStream is = (code >= 200 && code < 300)
                            ? conn.getInputStream() : conn.getErrorStream();
                    String raw = readAll(is);

                    if (code == 200) {
                        JSONObject json = new JSONObject(raw);
                        JSONArray choices = json.optJSONArray("choices");
                        String reply = null;
                        if (choices != null && choices.length() > 0) {
                            JSONObject message = choices.getJSONObject(0).optJSONObject("message");
                            if (message != null) reply = message.optString("content", "");
                        }
                        if (reply == null || reply.trim().isEmpty()) {
                            postError(cb, "接口返回为空，请稍后重试");
                        } else {
                            postSuccess(cb, reply.trim());
                        }
                    } else {
                        postError(cb, friendlyError(code, raw));
                    }
                } catch (Exception e) {
                    postError(cb, "网络异常：" + e.getMessage());
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        });
    }

    public void shutdown() {
        pool.shutdownNow();
    }

    private String friendlyError(int code, String raw) {
        if (code == 401) return "API Key 无效或已失效（401）";
        if (code == 402) return "账户余额不足（402）";
        if (code == 429) return "请求过于频繁，请稍后再试（429）";
        if (code >= 500) return "服务端繁忙（" + code + "）";
        String snippet = raw == null ? "" : raw.trim();
        if (snippet.length() > 120) snippet = snippet.substring(0, 120);
        return "请求失败（" + code + "）：" + snippet;
    }

    private String readAll(InputStream is) {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        } catch (Exception ignored) {
            // 读取失败时返回已读内容即可
        }
        return sb.toString();
    }

    private void postSuccess(final Callback cb, final String text) {
        main.post(new Runnable() {
            @Override public void run() { cb.onSuccess(text); }
        });
    }

    private void postError(final Callback cb, final String text) {
        main.post(new Runnable() {
            @Override public void run() { cb.onError(text); }
        });
    }
}
