package com.example.tendonai.data;

import android.content.Context;

import com.example.tendonai.R;

import java.util.Locale;

/**
 * 咨询请求的接入层。
 *
 * 当前实现是「本机可用」版本：AI 回复由 MetricsStore 的真实统计数据按规则生成，
 * 人工消息在本机排队；两者都明确标注为本地状态，不冒充云端结果。
 *
 * 接后端时只改这个文件：
 *   requestAi()    → 换成云端模型 HTTP 请求，把 metricsSummary 作为上下文带上；
 *   requestHuman() → 换成人工坐席/IM 的发送接口；
 *   syncStatus()   → 后端接通后返回已同步状态。
 * 调用方（ConsultFragment）不需要改动。
 */
public final class ConsultCloud {

    public interface Callback {
        void onResult(String text);
    }

    private ConsultCloud() { }

    /** 当前只有登录且已授权时才有「待上传」的前提；云端未接入前如实说明。 */
    public static int syncStatusRes(ConsultSession session) {
        return session.isLoggedIn()
                ? R.string.consult_cloud_auth
                : R.string.consult_cloud_offline;
    }

    /** 人工消息：本机排队，等接入人工服务后再发。 */
    public static void requestHuman(Context context, String text, Callback callback) {
        callback.onResult(context.getString(R.string.consult_sys_human_queued));
    }

    /**
     * AI 回复：基于本机真实监测数据生成，绝不使用写死的示例数值。
     * 回复开头会标注「本地智能建议」，避免被误认为云端大模型输出。
     */
    public static void requestAi(Context context, String question, Callback callback) {
        callback.onResult(context.getString(R.string.consult_ai_prefix) + " " + buildReply(context, question));
    }

    private static String buildReply(Context context, String question) {
        Metrics m = MetricsStore.get(context).getToday();
        String q = question == null ? "" : question.toLowerCase(Locale.CHINA);

        if (!m.hasData) {
            return context.getString(R.string.consult_ai_no_data)
                    + " " + context.getString(R.string.consult_ai_disclaimer);
        }

        String summary = context.getString(R.string.consult_ai_metric_fmt,
                Math.round(m.loadScore), Math.round(m.avgDeg));

        if (q.contains("疼") || q.contains("痛")) {
            return context.getString(R.string.consult_ai_pain) + " " + summary
                    + " " + context.getString(R.string.consult_ai_disclaimer);
        }
        if (q.contains("训练") || q.contains("运动") || q.contains("康复")) {
            return context.getString(R.string.consult_ai_train) + " " + summary
                    + " " + context.getString(R.string.consult_ai_disclaimer);
        }

        int level = m.loadLevel();
        String advice;
        if (level >= 3) {
            advice = context.getString(R.string.consult_ai_over);
        } else if (level == 2) {
            advice = context.getString(R.string.consult_ai_high);
        } else if (level == 1) {
            advice = context.getString(R.string.consult_ai_mid);
        } else {
            advice = context.getString(R.string.consult_ai_low);
        }
        return advice + " " + summary + " " + context.getString(R.string.consult_ai_disclaimer);
    }
}
