package com.example.tendonai.agent;

import android.content.Context;

import java.io.InputStream;

/**
 * Android 侧 Agent 装配入口。
 *
 * 知识库放在 app/src/main/assets/agent/knowledge_base.json，随 APK 一起打包，
 * 因此本地导诊不依赖网络、不依赖外部文件路径。引擎单例复用，避免每次提问
 * 都重新解析 JSON；对话记忆由 AgentEngine 按 sessionId 管理。
 */
public final class AgentBridge {

    private static final Object LOCK = new Object();
    private static volatile HospitalAgent sAgent;
    private static volatile boolean sFailed;

    private AgentBridge() { }

    /** 返回本地导诊引擎；知识库缺失或解析失败时返回 null，由调用方降级。 */
    public static HospitalAgent get(Context context) {
        HospitalAgent agent = sAgent;
        if (agent != null) return agent;
        if (sFailed) return null;
        synchronized (LOCK) {
            if (sAgent != null) return sAgent;
            if (sFailed) return null;
            try {
                InputStream in = context.getApplicationContext()
                        .getAssets().open("agent/knowledge_base.json");
                sAgent = new LocalHospitalAgent(in);
            } catch (Exception e) {
                sFailed = true;
            }
            return sAgent;
        }
    }

    public static boolean isReady(Context context) {
        return get(context) != null;
    }

    /** 退出登录时清掉该用户的对话记忆，防止下一位用户看到上文。 */
    public static void reset(Context context, String sessionId) {
        HospitalAgent agent = get(context);
        if (agent != null && sessionId != null && !sessionId.isEmpty()) {
            agent.reset(sessionId);
        }
    }
}
