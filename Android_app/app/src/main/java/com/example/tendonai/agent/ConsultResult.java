package com.example.tendonai.agent;

import java.util.*;

/**
 * 咨询结果封装（POJO）——Java 原生接口返回的是强类型对象，不是 JSON 字符串。
 */
public final class ConsultResult {

    private final String sessionId;
    private final String answer;
    private final String mode;
    private final Map<String, Object> retrieved;

    public ConsultResult(String sessionId, String answer, String mode, Map<String, Object> retrieved) {
        this.sessionId = sessionId;
        this.answer = answer;
        this.mode = mode;
        this.retrieved = retrieved == null ? new LinkedHashMap<>() : retrieved;
    }

    public String getSessionId() { return sessionId; }
    public String getAnswer() { return answer; }
    public String getMode() { return mode; }
    public Map<String, Object> getRetrieved() { return retrieved; }

    /** 是否命中急症 */
    public boolean isEmergency() {
        return !Json.asList(retrieved.get("emergency")).isEmpty();
    }

    /** 命中的急症关键词 */
    public List<String> getEmergencyKeywords() {
        List<String> out = new ArrayList<>();
        for (Object o : Json.asList(retrieved.get("emergency"))) out.add(Json.str(o));
        return out;
    }

    /** 推荐的首选科室，没有则空串 */
    public String getTopDepartment() {
        List<Object> depts = Json.asList(retrieved.get("departments"));
        return depts.isEmpty() ? "" : Json.str(Json.asMap(depts.get(0)).get("department"));
    }

    /** 命中的科室列表 */
    public List<String> getDepartments() {
        List<String> out = new ArrayList<>();
        for (Object o : Json.asList(retrieved.get("departments")))
            out.add(Json.str(Json.asMap(o).get("department")));
        return out;
    }

    /** 是否为院内位置类提问 */
    public boolean isLocationQuery() {
        return Boolean.TRUE.equals(Json.asMap(retrieved.get("location")).get("is_location_query"));
    }

    @Override
    public String toString() {
        return "ConsultResult{sessionId='" + sessionId + "', mode='" + mode
             + "', emergency=" + isEmergency() + ", departments=" + getDepartments() + "}";
    }
}
