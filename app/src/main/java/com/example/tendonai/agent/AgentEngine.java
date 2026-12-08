package com.example.tendonai.agent;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.*;

/**
 * 医院基础咨询 Agent 核心（Java 原生版）
 * - 提示词框架：角色 / 任务 / 禁止清单 / 风险兜底（见 SYSTEM_PROMPT 常量）
 * - 对话记忆：每个会话保留最近 12 轮
 * - 回答生成：基于检索结果本地生成（无 Key 也能用），急症优先 > 导航 > 分诊 > FAQ > 兜底
 * - 多轮指代：从历史里取上一轮推荐科室，承接"这个科在几楼"
 */
public class AgentEngine {

    public static final String SYSTEM_PROMPT =
        "你是某三级医院线上咨询台的智能导诊助手，名字叫“医小助”。\n" +
        "【任务】1.分诊引导：推荐挂号科室 2.健康科普 3.流程告知。\n" +
        "【严格禁止】禁止给出诊断结论；禁止推荐药物、剂量、处方；" +
        "禁止判读检查报告；用户追问“我得了什么病”“吃什么药”时必须拒绝并引导就医。\n" +
        "【回答规范】简洁中文口语；先结论再理由再提示；涉及胸痛、呼吸困难、意识丧失、大出血、中风征兆时第一句必须是紧急就医提醒；" +
        "结尾固定加免责声明；只基于知识库回答。";

    private static final int MAX_TURNS = 12;
    private final Retriever retriever;
    private final Map<String, Object> kb;
    // sessionId -> 历史消息 [{role, content}]
    private final ConcurrentHashMap<String, List<Map<String, Object>>> memory = new ConcurrentHashMap<>();

    public AgentEngine(Retriever retriever) {
        this.retriever = retriever;
        this.kb = retriever.kb();
    }

    // ---------- 对话记忆 ----------
    private void remember(String sessionId, String role, String content) {
        List<Map<String, Object>> msgs = memory.computeIfAbsent(sessionId, k -> new ArrayList<>());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        msgs.add(m);
        int max = MAX_TURNS * 2;
        while (msgs.size() > max) msgs.remove(0);
    }

    public List<Map<String, Object>> history(String sessionId) {
        List<Map<String, Object>> msgs = memory.get(sessionId);
        return msgs == null ? new ArrayList<>() : new ArrayList<>(msgs);
    }

    public void clearMemory(String sessionId) { memory.remove(sessionId); }

    /** 从历史里找上一轮推荐的科室 */
    private String lastRecommendedDept(List<Map<String, Object>> history) {
        Pattern p = Pattern.compile("建议挂号科室：([^\\s（，。]+)");
        for (int i = history.size() - 1; i >= 0; i--) {
            Map<String, Object> m = history.get(i);
            if ("assistant".equals(m.get("role"))) {
                Matcher mm = p.matcher(Json.str(m.get("content")));
                if (mm.find()) return mm.group(1);
            }
        }
        return null;
    }

    // ---------- 拒答判断 ----------
    private boolean isRefusalTopic(String text) {
        for (Object t : Json.asList(Json.asMap(kb.get("safety")).get("refuse_topics"))) {
            if (text.contains(Json.str(t))) return true;
        }
        return false;
    }

    // ---------- 本地回答生成 ----------
    @SuppressWarnings("unchecked")
    private String localGenerate(String userText, Map<String, Object> retrieved,
                                 List<Map<String, Object>> history) {
        List<String> parts = new ArrayList<>();
        String disclaimer = Json.str(Json.asMap(kb.get("safety")).get("disclaimer"));

        // 1. 急症最高优先
        List<Object> emergency = Json.asList(retrieved.get("emergency"));
        if (!emergency.isEmpty()) {
            Map<String, Object> em = Json.asMap(kb.get("emergency_action"));
            parts.add("⚠️ 紧急提醒：" + Json.str(em.get("message")));
            for (Object s : Json.asList(em.get("steps"))) parts.add("· " + Json.str(s));
        }

        // 2. 院内导航
        Map<String, Object> loc = Json.asMap(retrieved.get("location"));
        if (Boolean.TRUE.equals(loc.get("is_location_query"))) {
            parts.add("🗺️ 院内导航：");
            List<Object> ld = Json.asList(loc.get("departments"));
            for (int i = 0; i < Math.min(3, ld.size()); i++) {
                Map<String, Object> d = Json.asMap(ld.get(i));
                parts.add("· " + Json.str(d.get("department")) + "：" + Json.str(d.get("location")));
            }
            boolean elevator = Boolean.TRUE.equals(loc.get("elevator"));
            boolean toilet = Boolean.TRUE.equals(loc.get("toilet"));
            Map<String, Object> locations = Json.asMap(kb.get("locations"));
            if (elevator) parts.add("· " + Json.str(locations.get("elevator")));
            if (toilet) parts.add("· " + Json.str(locations.get("toilet")));
            if (!ld.isEmpty() && !elevator && !toilet)
                parts.add("· 前往方式：" + Json.str(locations.get("elevator")));
            if (Boolean.TRUE.equals(loc.get("fallback"))) {
                String lastDept = lastRecommendedDept(history);
                Map<String, Object> bmap = Json.asMap(locations.get("building_map"));
                if (lastDept != null && bmap.containsKey(lastDept)) {
                    parts.add("· " + lastDept + "：" + Json.str(bmap.get(lastDept)));
                    parts.add("· 前往方式：" + Json.str(locations.get("elevator")));
                } else {
                    StringBuilder sample = new StringBuilder();
                    int n = 0;
                    for (Map.Entry<String, Object> e : bmap.entrySet()) {
                        if (n++ >= 4) break;
                        if (sample.length() > 0) sample.append("；");
                        String v = Json.str(e.getValue());
                        sample.append(e.getKey()).append("在").append(v.substring(0, Math.min(14, v.length())));
                    }
                    parts.add("· 我暂时没匹配到您要找的位置，为您举例：" + sample +
                              "……您可以告诉我具体科室名（如“眼科在哪”），我再为您查。");
                }
            }
            parts.add("找不到时可以到 1 层大厅的导医台，或询问穿红马甲的志愿者。");
            List<Object> depts = Json.asList(retrieved.get("departments"));
            if (!depts.isEmpty() && emergency.isEmpty()) {
                Map<String, Object> top = Json.asMap(depts.get(0));
                parts.add("另外，您的症状建议挂：" + Json.str(top.get("department")) +
                          "（" + Json.str(top.get("desc")) + "）");
            }
            parts.add(disclaimer);
            return String.join("\n", parts);
        }

        // 3. 分诊引导
        List<Object> depts = Json.asList(retrieved.get("departments"));
        if (!depts.isEmpty()) {
            Map<String, Object> top = Json.asMap(depts.get(0));
            parts.add("📍 建议挂号科室：" + Json.str(top.get("department")));
            parts.add("（依据：您提到了「" + joinLimit(Json.asList(top.get("matched_symptoms")), 3, "、") +
                      "」；这个科室的诊治范围：" + Json.str(top.get("desc")) + "）");
            List<String> alts = new ArrayList<>();
            for (int i = 1; i < depts.size(); i++)
                alts.add(Json.str(Json.asMap(depts.get(i)).get("department")));
            if (!alts.isEmpty()) parts.add("如症状不典型，也可考虑：" + String.join("、", alts) + "。");
        } else if (emergency.isEmpty()) {
            parts.add("我没有从您的描述中匹配到明确的症状关键词。方便的话请告诉我：①哪里不舒服 ②持续多久了 ③有没有加重，我再帮您推荐科室。");
        }

        // 4. 科普小提示
        if (!depts.isEmpty() && emergency.isEmpty()) {
            parts.add("💡 就医小提示：就诊前记下症状出现的时间、诱因和变化，带上正在服用的药物清单；如需抽血或B超检查，尽量空腹前往。");
        }

        // 5. 须知 / FAQ
        List<Object> guides = Json.asList(retrieved.get("guides"));
        if (!guides.isEmpty()) {
            Map<String, Object> g = Json.asMap(guides.get(0));
            if ("faq".equals(g.get("type")))
                parts.add("❓ " + Json.str(g.get("title")) + "：" + Json.str(g.get("content")));
            else
                parts.add("📋 " + Json.str(g.get("title")) + "：" +
                          joinLimit(Json.asList(g.get("content")), 3, "；"));
        }

        // 6. 兜底免责
        parts.add(disclaimer);
        return String.join("\n", parts);
    }

    // ---------- 主入口 ----------
    public Map<String, Object> chat(String sessionId, String userText) {
        remember(sessionId, "user", userText);
        Map<String, Object> retrieved = retriever.retrieveAll(userText);
        List<Map<String, Object>> history = history(sessionId);
        history.remove(history.size() - 1); // 传给生成器的历史不含本轮

        String answer;
        if (isRefusalTopic(userText)) {
            answer = "很抱歉，我不能进行诊断或推荐药物，这类问题必须由医生面诊判断。\n" +
                     "我可以帮您：① 推荐挂号科室 ② 讲解就诊流程 ③ 做健康科普。请告诉我您哪里不舒服？\n" +
                     Json.str(Json.asMap(kb.get("safety")).get("disclaimer"));
        } else {
            answer = localGenerate(userText, retrieved, history);
        }

        remember(sessionId, "assistant", answer);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answer", answer);
        out.put("retrieved", retrieved);
        out.put("mode", "knowledge-base");
        return out;
    }

    private String joinLimit(List<Object> list, int limit, String sep) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, list.size()); i++) out.add(Json.str(list.get(i)));
        return String.join(sep, out);
    }

    public static void main(String[] args) {
        Retriever r = new Retriever("data/knowledge_base.json");
        AgentEngine a = new AgentEngine(r);
        System.out.println(a.chat("demo", "最近头晕失眠挂什么科").get("answer"));
    }
}
