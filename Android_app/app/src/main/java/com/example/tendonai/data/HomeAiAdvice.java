package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.List;

/**
 * 首页「今日建议」的 AI 生成通道：远端模型（后端 /api/ai/chat 代理 1.ariseserver.lol 上的模型）
 * 根据腕带真实数据生成一句可执行建议；远端不可用、未登录或超时由首页回落本地规则建议。
 *
 * 请求复用 App 已有鉴权：
 *   1) 咨询页登录拿到的云端 token → BackendClient Bearer 调 /api/ai/chat；
 *   2) 局域网主机会话（wg_session Cookie）→ LanClient.aiChat；
 * 结果按「日期 + 指标签名」缓存在本机，同一份数据不会重复请求模型。
 */
public final class HomeAiAdvice {

    public interface Callback {
        /** advice 非空表示远端模型生成成功；否则 error 说明失败原因（调用方保持本地建议）。 */
        void done(String advice, String error);
    }

    private static final String PREF = "tendonai_home_ai";
    private static final String K_DAY = "day";
    private static final String K_SIG = "sig";
    private static final String K_TEXT = "text";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 首页建议的系统提示词：只输出一条正文，避免把长篇推理塞进卡片。 */
    private static final String SYSTEM_PROMPT =
            "你是\"腱鞘AI助手\"，根据用户腕带传感器采集的真实监测数据，给出今日手腕健康建议。"
            + "要求：1) 不做医学诊断、不开处方；"
            + "2) 结合今日负荷、屈伸角度、高/过度屈曲时长、前臂姿态，只给 1 条今天就能执行的具体建议"
            + "（做什么动作、持续多久、做几次或频率）；"
            + "3) 负荷偏高或过度屈曲较多时优先休息、放松、冷敷或调整姿势；"
            + "4) 出现持续剧痛、麻木、红肿发热时提醒尽快就医；"
            + "5) 必须使用简体中文输出，只输出一句建议正文（50 字以内），"
            + "禁止英文、禁止标题、禁止分点、禁止 markdown、禁止输出思考过程。";

    private HomeAiAdvice() { }

    // ============================================================
    // 本机缓存（按日 + 指标签名）
    // ============================================================

    public static String cached(Context c, String day, String sig) {
        if (c == null || day == null || sig == null) return "";
        SharedPreferences p = c.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE);
        if (!day.equals(p.getString(K_DAY, ""))) return "";
        if (!sig.equals(p.getString(K_SIG, ""))) return "";
        return p.getString(K_TEXT, "");
    }

    public static void save(Context c, String day, String sig, String advice) {
        if (c == null || day == null || sig == null || advice == null || advice.isEmpty()) return;
        c.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(K_DAY, day)
                .putString(K_SIG, sig)
                .putString(K_TEXT, advice)
                .apply();
    }

    public static void clear(Context c) {
        if (c == null) return;
        c.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().clear().apply();
    }

    // ============================================================
    // 请求
    // ============================================================

    /** 有任一可用登录态才调后端；未登录直接走本地建议，不弹任何错误。 */
    public static boolean canRequest(Context c) {
        if (c == null) return false;
        if (ConsultSession.get(c).hasToken()) return true;
        return BackendConfig.loggedIn(c) && !BackendConfig.token(c).isEmpty();
    }

    /**
     * 用当前腕带数据向远端模型要一条今日建议。回调已切回主线程。
     * 未登录 / 无数据 / 网络失败都会回调 advice=null，不抛异常。
     */
    public static void request(Context c, Metrics m, Callback cb) {
        if (cb == null) return;
        if (c == null || m == null || !m.hasData) {
            cb.done(null, "no_data");
            return;
        }
        final Context app = c.getApplicationContext();
        JSONArray messages;
        try {
            messages = buildMessages(app, m);
        } catch (JSONException e) {
            cb.done(null, e.getMessage());
            return;
        }

        // 1) 咨询页登录 token：Bearer 调同一个后端的 /api/ai/chat
        String token = ConsultSession.get(app).token();
        if (token != null && !token.isEmpty()) {
            JSONObject body = new JSONObject();
            try {
                body.put("messages", messages);
            } catch (JSONException e) {
                cb.done(null, e.getMessage());
                return;
            }
            BackendClient.requestAsync(app, "POST", "/api/ai/chat", body, token, res -> {
                if (res.offline || res.code != 200) {
                    cb.done(null, res.error());
                    return;
                }
                deliver(parseReply(res.body), cb);
            });
            return;
        }

        // 2) 局域网主机会话：Cookie wg_session 调同一路径
        final String lanToken = BackendConfig.token(app);
        if (BackendConfig.loggedIn(app) && !lanToken.isEmpty()) {
            new Thread(() -> {
                String reply = null;
                String err = null;
                try {
                    LanClient.Resp r = LanClient.aiChat(app, messages);
                    if (r.ok()) {
                        reply = r.str("content");
                        if (reply == null || reply.trim().isEmpty()) {
                            err = r.msg();
                        }
                    } else {
                        err = r.msg();
                    }
                } catch (IOException e) {
                    err = e.getMessage() == null ? "网络不可达" : e.getMessage();
                }
                final String fReply = reply;
                final String fErr = err;
                MAIN.post(() -> deliver(fReply, cb, fErr));
            }, "home-ai-advice").start();
            return;
        }

        cb.done(null, "unauth");
    }

    private static JSONArray buildMessages(Context app, Metrics m) throws JSONException {
        MetricsStore ms = MetricsStore.get(app);
        List<DailyRecord> hist = ms.history(7);
        String summary = AiMetricsSummary.describe(m, hist, ms.isStreaming(), ms.isReady());

        JSONArray arr = new JSONArray();
        arr.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));
        arr.put(new JSONObject().put("role", "user").put("content",
                "下面是我今天的腕带监测数据：\n" + summary
                        + "\n请用简体中文根据这些真实数据，只输出一条给我今天的手腕健康建议。"));
        return arr;
    }

    /** 解析后端统一返回 {"ok":true,"content":"..."} 或 {"ok":false,"error":...,"msg":...}。 */
    private static String[] parseReply(String body) {
        try {
            JSONObject o = new JSONObject(body == null ? "" : body);
            if (o.optBoolean("ok", false)) {
                String content = clean(o.optString("content", ""));
                if (!content.isEmpty()) return new String[]{content, null};
            }
            String err = o.optString("msg", "");
            if (err.isEmpty()) err = o.optString("error", "");
            if (err.isEmpty()) err = "empty_reply";
            return new String[]{null, err};
        } catch (Exception e) {
            return new String[]{null, "bad_reply"};
        }
    }

    private static void deliver(String[] parsed, Callback cb) {
        deliver(parsed[0], cb, parsed[1]);
    }

    private static void deliver(String reply, Callback cb, String err) {
        String text = clean(reply);
        // 推理模型偶尔会用英文作答；卡片是中文界面，非中文结果按失败处理，回落本地建议
        if (text != null && !text.isEmpty() && hasChinese(text)) cb.done(text, null);
        else if (text != null && !text.isEmpty()) cb.done(null, "non_chinese");
        else cb.done(null, err == null || err.isEmpty() ? "empty_reply" : err);
    }

    /** 是否包含中文汉字（判断模型是否按要求用中文作答）。 */
    static boolean hasChinese(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '\u4e00' && ch <= '\u9fff') return true;
        }
        return false;
    }

    /** 清掉模型偶尔带出的 markdown 修饰、引号与多余空行，卡片只展示正文。 */
    static String clean(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        s = s.replace("**", "").replace("__", "").replace("`", "");
        s = s.replaceAll("^[\"“”'‘’]+|[\"“”'‘’]+$", "");
        s = s.replaceAll("(?m)^\\s*[#>\\-*•]+\\s*", "");
        s = s.replaceAll("\\s*\\n\\s*", " ");
        s = s.replaceAll("[ \\t]{2,}", " ").trim();
        if (s.length() > 300) s = s.substring(0, 300) + "…";
        return s;
    }
}
