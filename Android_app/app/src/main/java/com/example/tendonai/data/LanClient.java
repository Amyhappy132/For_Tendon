package com.example.tendonai.data;

// 说明：本类原名 BackendClient，为不与项目既有的云端后端客户端
// （连 server/ 那套 /api/auth/login 返回 token 的接口）冲突，
// 合入时改名为 LanClient，专职负责「局域网 PC 主机」这条链路。

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 管理端主机（wristguard.db）的轻量客户端。
 *
 * 只使用 HttpURLConnection + org.json，不引入第三方网络库；
 * 服务器地址、配对码、会话令牌统一存放在 {@link BackendConfig}（SharedPreferences）。
 *
 * 与桌面端保持同一套协议：
 *   - 传输：HTTP + JSON
 *   - 鉴权：Cookie wg_session（服务端走不透明令牌 + SHA-256 入库）
 *   - 局域网准入：请求头 X-Pair-Code
 */
public final class LanClient {

    /** 统一的响应包装：HTTP 状态码 + 已解析的 JSON 体。 */
    public static final class Resp {
        public final int code;
        public final JSONObject json;

        Resp(int code, JSONObject json) {
            this.code = code;
            this.json = json;
        }

        public boolean ok() {
            return code >= 200 && code < 300 && json != null && json.optBoolean("ok", true);
        }

        public String msg() {
            if (json == null) return "HTTP " + code;
            String m = json.optString("msg", "");
            if (m.isEmpty()) m = json.optString("error", "");
            if (m.isEmpty()) m = json.optString("message", "");
            return m.isEmpty() ? ("HTTP " + code) : m;
        }

        /** 服务端业务错误码，如 bad_credentials / username_taken / pair_required。 */
        public String err() {
            return json == null ? "" : json.optString("error", "");
        }

        /** 取顶层字段（如 session_id / inserted / server_time）。 */
        public String str(String key) {
            return json == null ? "" : json.optString(key, "");
        }

        /** /api/patients/me 把档案放在 patient 下，单独取。 */
        public JSONObject patient() {
            if (json == null) return new JSONObject();
            JSONObject p = json.optJSONObject("patient");
            return p != null ? p : new JSONObject();
        }
    }

    private LanClient() { }

    // ---------------------------------------------------------------- 认证

    /**
     * 先登录，账号不存在时自动注册，成功后令牌已由 request() 落库到 BackendConfig。
     *
     * 服务端对「无此用户」和「口令错误」统一返回 bad_credentials（防枚举），
     * 所以这里只有在注册返回 username_taken 时才判定为口令错误并把登录结果回给调用方。
     */
    public static Resp loginOrRegister(Context c, String user, String pass) throws IOException {
        Resp login = request(c, "POST", "/api/auth/login", body(user, pass));
        if (login.ok()) return login;
        if (!"bad_credentials".equals(login.err())) return login;

        Resp reg = request(c, "POST", "/api/auth/register", body(user, pass));
        if (reg.ok()) return reg;
        if ("username_taken".equals(reg.err())) return login;   // 账号存在但口令不对
        return reg;
    }

    /** 仅登录（账号不存在不会自动注册）——「我的」页登录按钮使用。 */
    public static Resp login(Context c, String user, String pass) throws IOException {
        return request(c, "POST", "/api/auth/login", body(user, pass));
    }

    /** 仅注册（服务端注册接口会同时下发会话 Cookie，等同登录成功）。 */
    public static Resp register(Context c, String user, String pass) throws IOException {
        return request(c, "POST", "/api/auth/register", body(user, pass));
    }

    /** 校验当前令牌是否仍然有效，并返回患者档案（含 patient_id）。 */
    public static Resp me(Context c) throws IOException {
        return request(c, "GET", "/api/patients/me", null);
    }

    public static void logout(Context c) {
        try {
            request(c, "POST", "/api/auth/logout", null);
        } catch (IOException ignored) {
            // 网络不可达时也要能本地登出
        }
        BackendConfig.clearToken(c);
    }

    // ------------------------------------------------------------ 业务数据

    /** 建/复用监测会话（client_id 幂等，服务端 ON CONFLICT 不会重复插入）。 */
    public static Resp ensureSession(Context c, String clientId, String startedAt) throws IOException {
        JSONObject b = new JSONObject();
        try {
            b.put("client_id", clientId);
            b.put("source", "android");
            b.put("started_at", startedAt);
        } catch (JSONException ignored) { }
        return request(c, "POST", "/api/sessions", b);
    }

    /** 批量写采样点，记录内自带 client_id 保证重传幂等。 */
    public static Resp pushRecords(Context c, String sessionId, List<JSONObject> records) throws IOException {
        JSONArray arr = new JSONArray();
        if (records != null) {
            for (JSONObject o : records) arr.put(o);
        }
        JSONObject b = new JSONObject();
        try {
            b.put("session_id", sessionId);
            b.put("records", arr);
        } catch (JSONException ignored) { }
        return request(c, "POST", "/api/records:batch", b);
    }

    /** 推送一条告警（tier: 1/2/3），client_id 用于幂等（服务端字段名即 client_id）。 */
    /**
     * 推送一条告警。tier 用与 PC 端一致的档位标签（"轻度·提示"/"中度·警告"/"重度·严重"），
     * client_id 用于多端幂等去重。
     */
    public static Resp pushAlert(Context c, String sessionId, String tierLabel, String message,
                                 long tsMillis, String clientId) throws IOException {
        JSONObject b = new JSONObject();
        try {
            if (sessionId != null && !sessionId.isEmpty()) b.put("session_id", sessionId);
            b.put("tier", tierLabel);
            b.put("message", message);
            b.put("ts", tsMillis / 1000.0);
            b.put("client_id", clientId);
        } catch (JSONException ignored) { }
        return request(c, "POST", "/api/alerts", b);
    }

    // ---------------------------------------------------------------- AI 代理

    /** 查询主机端是否已由管理员配置 DeepSeek Key（只返回布尔，不含任何 Key 内容）。 */
    public static Resp aiStatus(Context c) throws IOException {
        return request(c, "GET", "/api/ai/status", null);
    }

    /**
     * 经局域网主机代理调用 DeepSeek：Key 只存在主机端，客户端拿不到明文。
     * messages 为 [{"role":"system|user|assistant","content":"..."}]。
     */
    public static Resp aiChat(Context c, JSONArray messages) throws IOException {
        JSONObject b = new JSONObject();
        try {
            b.put("messages", messages);
        } catch (JSONException ignored) { }
        return request(c, "POST", "/api/ai/chat", b);
    }

    // ---------------------------------------------------------------- 局域网发现 / 自动配对

    /** 探测任意主机地址的 /api/lan/info（未保存配置也可用）。 */
    public static Resp lanInfo(String base) throws IOException {
        return requestRaw(null, base, "GET", "/api/lan/info", null, "", "", false, 3000, 4000);
    }

    /** 请求主机免码自动配对（主机端默认允许；管理端可关闭）。 */
    public static Resp lanPairAuto(String base) throws IOException {
        JSONObject b = new JSONObject();
        try { b.put("auto", true); } catch (JSONException ignored) { }
        return requestRaw(null, base, "POST", "/api/lan/pair", b, "", "", false, 4000, 6000);
    }

    /** 用指定配对码向主机配对（兼容历史数据，新流程不再要求用户输入）。 */
    public static Resp lanPairCode(String base, String code) throws IOException {
        JSONObject b = new JSONObject();
        try { b.put("code", code == null ? "" : code); } catch (JSONException ignored) { }
        return requestRaw(null, base, "POST", "/api/lan/pair", b, "", "", false, 4000, 6000);
    }

    // ---------------------------------------------------------------- 底层

    private static JSONObject body(String user, String pass) throws IOException {
        try {
            return new JSONObject().put("username", user).put("password", pass);
        } catch (JSONException e) {
            throw new IOException("参数错误");
        }
    }

    private static Resp request(Context c, String method, String path, JSONObject body) throws IOException {
        String base = BackendConfig.base(c);
        if (base.isEmpty()) throw new IOException("未配置主机地址");
        return requestRaw(c, base, method, path, body,
                BackendConfig.pair(c), BackendConfig.token(c),
                BackendConfig.autoPaired(c), 8000, 12000);
    }

    /** 统一的 HTTP 执行：base 可临时指定，pair/token/auto 由调用方给出。 */
    private static Resp requestRaw(Context c, String base, String method, String path, JSONObject body,
                                   String pair, String token, boolean autoPair,
                                   int connectMs, int readMs) throws IOException {
        String url = base.replaceAll("/+$", "") + path;

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");

            if (pair != null && !pair.isEmpty()) conn.setRequestProperty("X-Pair-Code", pair);
            if (autoPair) conn.setRequestProperty("X-Auto-Pair", "1");

            if (token != null && !token.isEmpty()) conn.setRequestProperty("Cookie", "wg_session=" + token);

            if (body != null) {
                conn.setDoOutput(true);
                OutputStream os = conn.getOutputStream();
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.close();
            }

            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String raw = readAll(is);

            JSONObject json = null;
            if (raw != null && !raw.isEmpty()) {
                try {
                    json = new JSONObject(raw);
                } catch (JSONException ignored) { }
            }

            // 登录/注册成功时服务端下发 wg_session，这里直接落库，调用方无需再关心令牌
            if (c != null) captureSessionCookie(c, conn.getHeaderField("Set-Cookie"));

            return new Resp(code, json);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 从 Set-Cookie 中取出 wg_session 并写入配置；登出（值为空）时清除。 */
    private static void captureSessionCookie(Context c, String cookie) {
        if (cookie == null || cookie.isEmpty()) return;
        for (String part : cookie.split(";")) {
            String s = part.trim();
            if (!s.startsWith("wg_session=")) continue;
            String v = s.substring("wg_session=".length());
            if (v.isEmpty()) BackendConfig.clearToken(c);
            else BackendConfig.saveToken(c, v);
            return;
        }
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }
}
