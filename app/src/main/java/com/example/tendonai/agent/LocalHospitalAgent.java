package com.example.tendonai.agent;

import java.io.InputStream;
import java.util.*;

/**
 * Java 原生接口实现①：进程内直连
 * 内部直接调用 AgentEngine，零网络、零 HTTP、零 JSON 传输，纯 Java 方法调用。
 * 适合：Java 课程作业、桌面程序、后端系统里直接嵌入这个 Agent。
 */
public class LocalHospitalAgent implements HospitalAgent {

    private final AgentEngine engine;
    private final String sessionId = "local-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    public LocalHospitalAgent(String kbPath) {
        this.engine = new AgentEngine(new Retriever(kbPath));
    }

    /** Android 用法：知识库放在 assets 中，用 InputStream 读入，不依赖文件路径。 */
    public LocalHospitalAgent(InputStream kbStream) {
        this.engine = new AgentEngine(new Retriever(kbStream));
    }

    @Override
    public ConsultResult chat(String sessionId, String text) {
        Map<String, Object> r = engine.chat(sessionId, text);
        return new ConsultResult(sessionId, Json.str(r.get("answer")),
                Json.str(r.get("mode")), Json.asMap(r.get("retrieved")));
    }

    @Override
    public void reset(String sessionId) { engine.clearMemory(sessionId); }

    @Override
    public String getMode() { return "knowledge-base"; }

    @Override
    public boolean isReady() { return engine != null; }

    @Override
    public String currentSession() { return sessionId; }

    /** 便于演示：返回底层引擎（一般业务代码不需要） */
    public AgentEngine engine() { return engine; }
}
