package com.example.tendonai.agent;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 知识库检索器（Agent 的工具调用层）——Java 原生版，对应 Python 的 retriever.py
 * 四个工具：症状→科室 / 急症识别 / 须知FAQ / 院内导航
 */
public class Retriever {

    private final Map<String, Object> kb;

    /** 桌面 / 命令行用法：从文件路径加载。 */
    public Retriever(String kbPath) {
        try {
            this.kb = loadKb(new FileInputStream(kbPath));
        } catch (FileNotFoundException e) {
            throw new RuntimeException("知识库加载失败: " + kbPath + " - " + e.getMessage(), e);
        }
    }

    /** Android 用法：从 assets 的输入流加载，避免 /sdcard 或相对路径问题。 */
    public Retriever(InputStream kbStream) {
        this.kb = loadKb(kbStream);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadKb(InputStream in) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            return (Map<String, Object>) Json.parse(text);
        } catch (Exception e) {
            throw new RuntimeException("知识库加载失败: " + e.getMessage(), e);
        } finally {
            try { in.close(); } catch (IOException ignored) { }
        }
    }

    public Map<String, Object> kb() { return kb; }

    private boolean hit(String text, String word) {
        return word != null && !word.isEmpty() && text.contains(word);
    }

    /** 工具1：症状匹配科室，按命中数排序，最多3个 */
    @SuppressWarnings("unchecked")
    public List<Object> matchDepartments(String text) {
        Map<String, Object> depts = Json.asMap(kb.get("departments"));
        Map<String, Double> scores = new LinkedHashMap<>();
        Map<String, List<String>> reasons = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : depts.entrySet()) {
            String dept = e.getKey();
            Map<String, Object> info = Json.asMap(e.getValue());
            List<String> hits = new ArrayList<>();
            for (Object wObj : Json.asList(info.get("symptoms"))) {
                String w = Json.str(wObj);
                if (hit(text, w)) hits.add(w);
            }
            if (!hits.isEmpty()) {
                int maxLen = 0;
                for (String w : hits) maxLen = Math.max(maxLen, w.length());
                scores.put(dept, hits.size() + maxLen * 0.1);
                reasons.put(dept, hits);
            }
        }
        // 按分数降序
        List<String> keys = new ArrayList<>(scores.keySet());
        keys.sort((a, b) -> Double.compare(scores.get(b), scores.get(a)));
        List<Object> result = new ArrayList<>();
        for (String dept : keys.subList(0, Math.min(3, keys.size()))) {
            Map<String, Object> info = Json.asMap(depts.get(dept));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("department", dept);
            item.put("desc", Json.str(info.get("desc")));
            item.put("matched_symptoms", new ArrayList<Object>(reasons.get(dept)));
            result.add(item);
        }
        return result;
    }

    /** 工具2：急症识别 */
    public List<Object> checkEmergency(String text) {
        List<Object> hits = new ArrayList<>();
        for (Object wObj : Json.asList(kb.get("emergency_keywords"))) {
            String w = Json.str(wObj);
            if (hit(text, w)) hits.add(w);
        }
        return hits;
    }

    /** 工具3：就医须知 / FAQ 检索 */
    public List<Object> getGuide(String text) {
        List<Object> results = new ArrayList<>();
        Map<String, List<String>> faqKw = new LinkedHashMap<>();
        faqKw.put("挂号怎么挂", Arrays.asList("挂号", "预约", "怎么挂号", "挂什么号"));
        faqKw.put("住院怎么办理", Arrays.asList("住院", "办住院", "住院手续"));
        faqKw.put("体检报告怎么看", Arrays.asList("体检", "报告", "化验单", "检查结果"));
        faqKw.put("医院几点上班", Arrays.asList("几点", "上班", "开诊", "营业", "门诊时间"));
        for (Map.Entry<String, Object> e : Json.asMap(kb.get("faq")).entrySet()) {
            String key = e.getKey();
            List<String> kws = faqKw.getOrDefault(key, Collections.singletonList(key));
            if (anyHit(text, kws)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("type", "faq");
                item.put("title", key);
                item.put("content", Json.str(e.getValue()));
                results.add(item);
            }
        }
        Map<String, List<String>> guideKw = new LinkedHashMap<>();
        guideKw.put("就诊流程", Arrays.asList("流程", "怎么就诊", "步骤", "看病流程"));
        guideKw.put("就诊须知", Arrays.asList("须知", "注意事项", "带什么", "准备", "空腹"));
        guideKw.put("急诊须知", Collections.singletonList("急诊"));
        for (Map.Entry<String, Object> e : Json.asMap(kb.get("guides")).entrySet()) {
            List<String> kws = guideKw.get(e.getKey());
            if (kws != null && anyHit(text, kws)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("type", "guide");
                item.put("title", e.getKey());
                item.put("content", Json.asList(e.getValue()));
                results.add(item);
            }
        }
        return results;
    }

    /** 工具4：院内导航 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> matchLocation(String text) {
        Map<String, Object> loc = Json.asMap(kb.get("locations"));
        boolean intent = anyHit(text, toStringList(Json.asList(loc.get("intent_words"))));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("is_location_query", intent);
        result.put("departments", new ArrayList<Object>());
        result.put("elevator", false);
        result.put("toilet", false);
        if (!intent) return result;

        for (Map.Entry<String, Object> e : Json.asMap(loc.get("building_map")).entrySet()) {
            String dept = e.getKey();
            String shortName = dept.length() >= 3 ? dept.substring(0, dept.length() - 2) : "";
            if (text.contains(dept) || (!shortName.isEmpty() && text.contains(shortName))) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("department", dept);
                item.put("location", Json.str(e.getValue()));
                ((List<Object>) result.get("departments")).add(item);
            }
        }
        if (Arrays.asList("电梯", "直梯", "扶梯").stream().anyMatch(text::contains))
            result.put("elevator", true);
        if (Arrays.asList("厕所", "洗手间", "卫生间", "WC", "wc").stream().anyMatch(text::contains))
            result.put("toilet", true);

        List<Object> depts = (List<Object>) result.get("departments");
        if (depts.isEmpty() && !Boolean.TRUE.equals(result.get("elevator"))
                && !Boolean.TRUE.equals(result.get("toilet"))) {
            result.put("fallback", true);
        }
        return result;
    }

    /** 一次调用返回四类检索结果 */
    public Map<String, Object> retrieveAll(String text) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("departments", matchDepartments(text));
        r.put("emergency", checkEmergency(text));
        r.put("guides", getGuide(text));
        r.put("location", matchLocation(text));
        return r;
    }

    // ---------- 小工具 ----------
    private boolean anyHit(String text, List<String> words) {
        for (String w : words) if (hit(text, w)) return true;
        return false;
    }

    private List<String> toStringList(List<Object> list) {
        List<String> out = new ArrayList<>();
        for (Object o : list) out.add(Json.str(o));
        return out;
    }
}
