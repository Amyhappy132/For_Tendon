package com.example.tendonai.agent;

/**
 * 医院咨询 Agent —— Java 原生接口（interface）
 *
 * 这是给 Java 程序直接调用的接口：不需要起 HTTP 服务、不需要拼 JSON、不需要网络，
 * 直接 new 一个实现类，调用 chat() 就能拿到 ConsultResult 对象。
 *
 *   HospitalAgent agent = new LocalHospitalAgent("../data/knowledge_base.json");
 *   ConsultResult r = agent.chat("s1", "最近头晕失眠挂什么科");
 *   System.out.println(r.getAnswer());
 *
 * 同时提供两种实现：
 *   LocalHospitalAgent  —— 进程内直连，零网络（推荐，纯 Java 原生）
 *   HttpHospitalAgent   —— 走 REST 调用 ApiServer（跨机器/跨语言时用）
 * 业务代码只依赖本接口，换实现不用改一行。
 */
public interface HospitalAgent {

    /** 咨询（指定会话，带多轮记忆） */
    ConsultResult chat(String sessionId, String text);

    /** 咨询（自动管理会话） */
    default ConsultResult chat(String text) {
        return chat(currentSession(), text);
    }

    /** 清空指定会话的记忆 */
    void reset(String sessionId);

    /** 当前运行模式：knowledge-base / llm */
    String getMode();

    /** 健康检查 */
    boolean isReady();

    /** 当前会话 ID（供默认方法使用） */
    String currentSession();
}
