package com.example.tendonai.data;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.example.tendonai.R;
import com.example.tendonai.agent.AgentBridge;
import com.example.tendonai.agent.HospitalAgent;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 咨询请求的接入层。
 *
 * AI 回复现在由打包进 APK 的本地导诊 Agent 生成（医院知识库 + 多轮记忆），
 * 并追加 MetricsStore 的真实监测数据摘要；Agent 不可用时回退到纯本地规则回复。
 * 人工消息仍在本地排队。云端认证/数据库/大模型尚未接入，界面状态如实标注。
 *
 * 接后端时只改这个文件：
 *   requestAi()    → 换成云端模型 HTTP 请求，把 Agent 答案与 metricsSummary 作为上下文；
 *   requestHuman() → 换成人工坐席/IM 的发送接口；
 *   syncStatus()   → 后端接通后返回已同步状态。
 * 调用方（EduConsultFragment）不需要改动。
 */
public final class ConsultCloud {

    public interface Callback {
        void onResult(String text);
    }

    private static final ExecutorService AI_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tendonai-agent");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private ConsultCloud() { }

    /** 本地 Agent 已就绪不等于云端已接入，状态栏要区分两者。 */
    public static int syncStatusRes(Context context, ConsultSession session) {
        if (session.isLoggedIn() && session.hasToken()) {
            // 真拿到后端 token 了，资料同步可用；对话仍由本地 Agent 生成
            return R.string.consult_cloud_live;
        }
        if (AgentBridge.isReady(context)) {
            return session.isLoggedIn()
                    ? R.string.consult_agent_status_auth
                    : R.string.consult_agent_status_guest;
        }
        return session.isLoggedIn()
                ? R.string.consult_cloud_auth
                : R.string.consult_cloud_offline;
    }

    /** 人工消息：本机排队，等接入人工服务后再发。 */
    public static void requestHuman(Context context, String text, Callback callback) {
        callback.onResult(context.getString(R.string.consult_sys_human_queued));
    }

    /** 退出登录时清掉该用户在本机 Agent 中的多轮记忆。 */
    public static void resetAgentMemory(Context context, String user) {
        if (user == null || user.isEmpty()) return;
        AgentBridge.reset(context, agentSessionId(user));
    }

    /**
     * AI 回复：后台线程跑本地导诊引擎，结果切回主线程回调。
     * 回复前缀标明是本机 Agent，避免被误认为云端大模型输出。
     */
    public static void requestAi(Context context, String question, Callback callback) {
        final Context app = context.getApplicationContext();
        AI_EXECUTOR.execute(() -> {
            String result;
            try {
                result = buildReply(app, question);
            } catch (Exception e) {
                result = app.getString(R.string.consult_ai_error);
            }
            final String out = result;
            MAIN.post(() -> callback.onResult(out));
        });
    }

    private static String buildReply(Context context, String question) {
        HospitalAgent agent = AgentBridge.get(context);
        if (agent == null) {
            return buildMetricsReply(context, question);
        }

        String q = question == null ? "" : question;
        String answer = agent.chat(agentSessionId(ConsultSession.get(context).user()), q).getAnswer();

        StringBuilder sb = new StringBuilder();
        sb.append(context.getString(R.string.consult_ai_agent_prefix))
                .append(" ").append(answer);

        Metrics m = MetricsStore.get(context).getToday();
        if (m.hasData) {
            sb.append("\n\n")
                    .append(context.getString(R.string.consult_ai_metric_fmt,
                            Math.round(m.loadScore), Math.round(m.avgDeg)));
            if (m.hasPosture) {
                sb.append(context.getString(R.string.consult_ai_metric_ext_fmt,
                        Math.round(m.rom), Math.round(m.flexMillis / 60000f),
                        Math.round(m.postureRatio() * 100f)));
            } else {
                sb.append(context.getString(R.string.consult_ai_metric_ext_noposture_fmt,
                        Math.round(m.rom), Math.round(m.flexMillis / 60000f)));
            }
            sb.append("\n").append(loadAdvice(context, m));
        }
        return sb.toString();
    }

    private static String agentSessionId(String user) {
        return "tendonai-" + (user == null || user.isEmpty() ? "guest" : user);
    }

    /** Agent 不可用时的降级回复：只用本机真实数据，不写死示例数值。 */
    private static String buildMetricsReply(Context context, String question) {
        Metrics m = MetricsStore.get(context).getToday();
        String q = question == null ? "" : question.toLowerCase(Locale.CHINA);

        if (!m.hasData) {
            return context.getString(R.string.consult_ai_prefix) + " "
                    + context.getString(R.string.consult_ai_no_data)
                    + " " + context.getString(R.string.consult_ai_disclaimer);
        }

        String summary = context.getString(R.string.consult_ai_metric_fmt,
                Math.round(m.loadScore), Math.round(m.avgDeg));

        if (q.contains("疼") || q.contains("痛")) {
            return context.getString(R.string.consult_ai_prefix) + " "
                    + context.getString(R.string.consult_ai_pain) + " " + summary
                    + " " + context.getString(R.string.consult_ai_disclaimer);
        }
        if (q.contains("训练") || q.contains("运动") || q.contains("康复")) {
            return context.getString(R.string.consult_ai_prefix) + " "
                    + context.getString(R.string.consult_ai_train) + " " + summary
                    + " " + context.getString(R.string.consult_ai_disclaimer);
        }

        return context.getString(R.string.consult_ai_prefix) + " "
                + loadAdvice(context, m) + " " + summary
                + " " + context.getString(R.string.consult_ai_disclaimer);
    }

    private static String loadAdvice(Context context, Metrics m) {
        int level = m.loadLevel();
        if (level >= 3) return context.getString(R.string.consult_ai_over);
        if (level == 2) return context.getString(R.string.consult_ai_high);
        if (level == 1) return context.getString(R.string.consult_ai_mid);
        return context.getString(R.string.consult_ai_low);
    }
}
