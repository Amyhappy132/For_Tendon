package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 后端 HTTP 客户端（HttpURLConnection + org.json，不引第三方网络库）。
 *
 * 只做三件事：App 登录拿 token、读资料、写资料。
 * 所有请求都在后台线程执行，回调切回主线程，调用方不用自己管线程。
 *
 * 地址可改：模拟器用 http://10.0.2.2:8080 指向宿主机，
 * 真机填电脑局域网 IP。当前是明文 HTTP，生产必须换成 HTTPS。
 */
public final class BackendClient {

    /** 登录结果：offline=true 表示后端根本连不上，可降级为本地登录。 */
    public static final class LoginResult {
        public final boolean ok;
        public final boolean offline;
        public final String token;
        public final String name;
        public final String error;

        private LoginResult(boolean ok, boolean offline, String token, String name, String error) {
            this.ok = ok;
            this.offline = offline;
            this.token = token == null ? "" : token;
            this.name = name == null ? "" : name;
            this.error = error == null ? "" : error;
        }

        static LoginResult ok(String token, String name) {
            return new LoginResult(true, false, token, name, "");
        }

        static LoginResult fail(String error) {
            return new LoginResult(false, false, "", "", error);
        }

        static LoginResult offline(String error) {
            return new LoginResult(false, true, "", "", error);
        }
    }

    public static final class SaveResult {
        public final boolean ok;
        public final String error;

        SaveResult(boolean ok, String error) {
            this.ok = ok;
            this.error = error == null ? "" : error;
        }
    }

    public interface Cb<T> {
        void done(T value);
    }

    private static final String PREF = "tendonai_backend";
    private static final String KEY_BASE = "base_url";
    private static final String DEFAULT_BASE = "http://10.0.2.2:8080";
    private static final int TIMEOUT_CONNECT = 4000;
    private static final int TIMEOUT_READ = 6000;

    private static final ExecutorService EXEC = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "tendonai-backend");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private BackendClient() { }

    // ============================================================
    // 地址
    // ============================================================

    public static String baseUrl(Context context) {
        SharedPreferences p = context.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String url = p.getString(KEY_BASE, "");
        // 兼容旧数据：早期版本只写 BackendConfig 的 base 键，或只写本类的 base_url 键。
        if (url == null || url.trim().isEmpty()) url = BackendConfig.base(context);
        if (url == null || url.trim().isEmpty()) url = DEFAULT_BASE;
        return normalize(url);
    }

    public static void setBaseUrl(Context context, String url) {
        String normalized = normalize(url);
        context.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_BASE, normalized)
                .apply();
        // 服务端已把「云端咨询」与「局域网设备上报」合并到同一个进程、同一个端口。
        // 用户只应改一次地址：这里同步给 LanClient，否则手环数据仍发往旧的 8770 主机。
        BackendConfig.saveServer(context, normalized, BackendConfig.pair(context));
    }

    /** 容错：没写协议补 http://，去掉末尾斜杠，空值回落到默认地址。 */
    private static String normalize(String url) {
        String u = url == null ? "" : url.trim();
        if (u.isEmpty()) return DEFAULT_BASE;
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    // ============================================================
    // 业务接口
    // ============================================================

    /** App 登录：必须带 consent=true，后端会写一条授权记录。 */
    public static void loginAsync(Context context, String account, String password,
                                  Cb<LoginResult> cb) {
        final Context app = context.getApplicationContext();
        EXEC.execute(() -> {
            LoginResult result;
            try {
                JSONObject body = new JSONObject();
                body.put("account", account == null ? "" : account.trim());
                body.put("password", password == null ? "" : password);
                body.put("consent", true);
                Reply reply = request(app, "POST", "/api/auth/app-login", body.toString(), null);
                if (reply.code == 200) {
                    JSONObject o = new JSONObject(reply.body);
                    result = LoginResult.ok(o.optString("token"), o.optString("name"));
                } else {
                    result = LoginResult.fail(errorOf(reply));
                }
            } catch (IOException e) {
                result = LoginResult.offline(e.getMessage());
            } catch (Exception e) {
                result = LoginResult.fail(e.getMessage());
            }
            final LoginResult out = result;
            MAIN.post(() -> cb.done(out));
        });
    }

    /** 读取云端资料；失败（含未登录、网络不可达）返回 null。 */
    public static void fetchProfileAsync(Context context, String token, Cb<UserProfile> cb) {
        final Context app = context.getApplicationContext();
        EXEC.execute(() -> {
            UserProfile profile = null;
            if (token != null && !token.isEmpty()) {
                try {
                    Reply reply = request(app, "GET", "/api/user/profile", null, token);
                    if (reply.code == 200) {
                        profile = UserProfile.fromJson(new JSONObject(reply.body));
                    }
                } catch (Exception ignored) {
                    // 拉取失败就继续用本机缓存，不打扰用户
                }
            }
            final UserProfile out = profile;
            MAIN.post(() -> cb.done(out));
        });
    }

    /** 保存资料到云端。 */
    public static void saveProfileAsync(Context context, String token, UserProfile profile,
                                        Cb<SaveResult> cb) {
        final Context app = context.getApplicationContext();
        EXEC.execute(() -> {
            SaveResult result;
            try {
                JSONObject body = new JSONObject();
                body.put("name", profile.name);
                body.put("gender", profile.gender);
                body.put("age", profile.age);
                body.put("heightCm", profile.heightCm);
                body.put("weightKg", profile.weightKg);
                body.put("dominantHand", profile.dominantHand);
                Reply reply = request(app, "POST", "/api/user/profile", body.toString(), token);
                if (reply.code == 200) {
                    result = new SaveResult(true, "");
                } else {
                    result = new SaveResult(false, errorOf(reply));
                }
            } catch (IOException e) {
                result = new SaveResult(false, "网络不可达");
            } catch (Exception e) {
                result = new SaveResult(false, e.getMessage());
            }
            final SaveResult out = result;
            MAIN.post(() -> cb.done(out));
        });
    }

    // ============================================================
    // 通用请求（咨询接口用）
    // ============================================================

    /** 原始响应：code=0 且 offline=true 表示根本没连上服务器。 */
    public static final class ApiResult {
        public final int code;
        public final String body;
        public final boolean offline;

        ApiResult(int code, String body, boolean offline) {
            this.code = code;
            this.body = body == null ? "" : body;
            this.offline = offline;
        }

        public boolean ok() { return !offline && code == 200; }

        public String error() {
            if (offline) return "服务器不可达";
            try {
                String err = new JSONObject(body).optString("error", "");
                if (!err.isEmpty()) return err;
            } catch (Exception ignored) {
                // 非 JSON，用状态码兜底
            }
            return "服务返回 " + code;
        }
    }

    /** 后台线程发请求，回调切回主线程。path 以 / 开头。 */
    public static void requestAsync(Context context, String method, String path,
                                    JSONObject body, String token, Cb<ApiResult> cb) {
        final Context app = context.getApplicationContext();
        EXEC.execute(() -> {
            ApiResult result;
            try {
                Reply reply = request(app, method, path,
                        body == null ? null : body.toString(), token);
                result = new ApiResult(reply.code, reply.body, false);
            } catch (IOException e) {
                result = new ApiResult(0, "", true);
            } catch (Exception e) {
                result = new ApiResult(0, "", true);
            }
            final ApiResult out = result;
            MAIN.post(() -> cb.done(out));
        });
    }

    // ============================================================
    // HTTP 细节
    // ============================================================

    private static final class Reply {
        final int code;
        final String body;

        Reply(int code, String body) {
            this.code = code;
            this.body = body == null ? "" : body;
        }
    }

    private static Reply request(Context context, String method, String path,
                                 String body, String token) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl(context) + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            // AI 建议/问答走远端模型（1.ariseserver.lol 上的推理模型）可能耗时数十秒，
            // 与普通资料接口分开超时；否则首页/咨询会在模型返回前就判定失败。
            boolean ai = path != null && path.startsWith("/api/ai/");
            conn.setConnectTimeout(ai ? 8000 : TIMEOUT_CONNECT);
            conn.setReadTimeout(ai ? 180000 : TIMEOUT_READ);
            conn.setRequestProperty("Accept", "application/json");
            if (token != null && !token.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            return new Reply(code, readAll(is));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        try (InputStream in = is; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    /** 后端统一返回 {"ok":false,"error":"..."}，拿不到就用状态码兜底。 */
    private static String errorOf(Reply reply) {
        try {
            JSONObject o = new JSONObject(reply.body);
            String err = o.optString("error", "");
            if (!err.isEmpty()) return err;
        } catch (Exception ignored) {
            // 非 JSON 响应，走状态码兜底
        }
        return "服务返回 " + reply.code;
    }
}
