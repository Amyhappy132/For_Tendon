package com.tendonai.backend;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 看板数据。两张看板的内容来自需求中的 WorkBuddy 页面；
 * 图表明细用页面原值做演示，核心计数在 MySQL 可用时从真实表读取。
 */
public final class DashboardData {
    private DashboardData() {}

    public static Map<String, Object> doctor(String displayName, String title) {
        Map<String, Object> m = demoDoctor();
        // 看板头部显示当前登录医生，而不是写死的演示姓名
        Map<String, Object> doctor = asMap(m, "doctor");
        if (displayName != null && !displayName.isEmpty()) doctor.put("name", displayName);
        if (title != null && !title.isEmpty()) doctor.put("title", title);
        String source = "demo";
        if (DB.available()) {
            try (Connection c = DB.connection(); Statement st = c.createStatement()) {
                long patients = count(st, "SELECT COUNT(*) FROM app_user WHERE status=1");
                long devices = count(st, "SELECT COUNT(*) FROM device WHERE unbound_at IS NULL");
                long pending = count(st, "SELECT COUNT(*) FROM consult_message WHERE sender_role=2 AND DATE(created_at)=CURDATE()");
                long alerts = count(st, "SELECT COUNT(*) FROM wrist_risk_event WHERE handled=0");
                Map<String, Object> stats = new LinkedHashMap<>(asMap(m, "stats"));
                stats.put("patients", patients);
                stats.put("wearDevices", devices);
                stats.put("pending", pending);
                stats.put("alerts", alerts);
                m.put("stats", stats);
                source = "mysql+demo";
            } catch (Exception e) {
                System.err.println("[warn] 医生端统计读取失败: " + e.getMessage());
            }
        }
        m.put("source", source);
        return m;
    }

    public static Map<String, Object> operation() {
        Map<String, Object> m = demoOperation();
        String source = "demo";
        if (DB.available()) {
            try (Connection c = DB.connection(); Statement st = c.createStatement()) {
                long patients = count(st, "SELECT COUNT(*) FROM app_user");
                long devices = count(st, "SELECT COUNT(*) FROM device WHERE unbound_at IS NULL");
                long todayQa = count(st, "SELECT COUNT(*) FROM consult_message WHERE DATE(created_at)=CURDATE()");
                List<Map<String, Object>> stats = new ArrayList<>(asList(m, "stats"));
                set(stats, 0, "value", patients);
                set(stats, 1, "value", devices);
                set(stats, 3, "value", todayQa);
                m.put("stats", stats);
                Map<String, Object> dev = new LinkedHashMap<>(asMap(m, "devices"));
                dev.put("total", devices);
                m.put("devices", dev);
                m.put("updated", java.time.LocalDateTime.now().toString().replace('T', ' '));
                source = "mysql+demo";
            } catch (Exception e) {
                System.err.println("[warn] 运营端统计读取失败: " + e.getMessage());
            }
        }
        m.put("source", source);
        return m;
    }

    private static long count(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Map<?, ?> map ? (Map<String, Object>) map : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asList(Map<String, Object> m, String key) {
        List<Map<String, Object>> out = new ArrayList<>();
        Object v = m.get(key);
        if (v instanceof List<?> list) {
            for (Object o : list) if (o instanceof Map<?, ?> map) out.add((Map<String, Object>) map);
        }
        return out;
    }

    private static void set(List<Map<String, Object>> list, int index, String key, Object value) {
        if (index < list.size()) list.get(index).put(key, value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> demoDoctor() {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> doctor = new LinkedHashMap<>();
        doctor.put("name", "陈志远");
        doctor.put("title", "副主任医师");
        m.put("doctor", doctor);

        Map<String, Object> s = new LinkedHashMap<>();
        s.put("patients", 128); s.put("patientsDelta", "+12.5%");
        s.put("wearDevices", 86); s.put("wearRate", "67.2%");
        s.put("pending", 7); s.put("pendingDelta", "-3");
        s.put("alerts", 3);
        m.put("stats", s);

        m.put("complianceTrend", series(
                new String[]{"周一", "周二", "周三", "周四", "周五", "周六", "周日"},
                new int[]{71, 74, 72, 79, 82, 86, 88}));
        m.put("stages", stages(28, 45, 38, 17));

        List<Map<String, Object>> todos = new ArrayList<>();
        todos.add(item("回复患者「王秀兰」关于夜间佩戴的提问", "10 分钟前"));
        todos.add(item("患者「李建国」腕部活动度连续 3 天下降", "32 分钟前"));
        todos.add(item("查看患者「张敏」的 2 周随访报告", "1 小时前"));
        todos.add(item("回复患者「赵磊」关于康复训练强度的提问", "2 小时前"));
        todos.add(item("审核新患者「周晓彤」的入组申请", "3 小时前"));
        m.put("todos", todos);

        List<Map<String, Object>> alerts = new ArrayList<>();
        alerts.add(alert("李建国", "腕部活动度下降", "ROM 较上周下降 18°，疑似训练过度", "今天 09:42"));
        alerts.add(alert("孙丽", "佩戴时长不足", "连续 2 天佩戴不足 4 小时", "今天 08:15"));
        alerts.add(alert("赵磊", "疼痛评分升高", "VAS 由 3 分升至 6 分", "昨天 21:30"));
        m.put("alerts", alerts);

        List<Map<String, Object>> patients = new ArrayList<>();
        patients.add(patient("王秀兰", "52岁 · 女", "桡骨茎突狭窄性腱鞘炎", "康复期", "WB-240842", "6.8", "52", "正常"));
        patients.add(patient("李建国", "47岁 · 男", "屈指肌腱狭窄性腱鞘炎", "亚急性期", "WB-240917", "5.2", "34", "需关注"));
        patients.add(patient("张敏", "34岁 · 女", "桡骨茎突狭窄性腱鞘炎", "巩固期", "WB-240733", "4.5", "68", "正常"));
        patients.add(patient("赵磊", "41岁 · 男", "腕管综合征伴腱鞘炎", "亚急性期", "WB-241026", "3.1", "41", "需关注"));
        m.put("patients", patients);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> demoOperation() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("updated", "2026/12/03 17:39:39");

        List<Map<String, Object>> stats = new ArrayList<>();
        stats.add(stat("累计患者", 12846, "+12.4%"));
        stats.add(stat("在网设备", 9372, "+8.7%"));
        stats.add(stat("设备在线率", "96.8%", "+1.2%"));
        stats.add(stat("今日答疑", 328, "+23.5%"));
        stats.add(stat("平均依从率", "84.6%", "+3.1%"));
        stats.add(stat("活跃医生", 486, "+5.6%"));
        m.put("stats", stats);

        m.put("growth", series(
                new String[]{"1月", "2月", "3月", "4月", "5月", "6月", "7月", "8月", "9月", "10月", "11月", "12月"},
                new int[]{620, 780, 950, 1100, 1400, 1600, 1900, 2200, 2600, 2900, 3200, 3600}));
        m.put("stages", stages(3210, 4270, 3560, 1806));

        List<Map<String, Object>> regions = new ArrayList<>();
        regions.add(region("广东", 2180)); regions.add(region("江苏", 1650));
        regions.add(region("浙江", 1420)); regions.add(region("山东", 1180));
        regions.add(region("四川", 960)); regions.add(region("北京", 880));
        regions.add(region("上海", 820)); regions.add(region("湖北", 740));
        m.put("regions", regions);

        Map<String, Object> dev = new LinkedHashMap<>();
        dev.put("total", 9372); dev.put("online", 9072);
        dev.put("offline", 210); dev.put("inactive", 90); dev.put("rate", "96.8%");
        m.put("devices", dev);

        List<Map<String, Object>> alerts = new ArrayList<>();
        alerts.add(item("设备 WB-249876 电量低于 10%", "10:42:18"));
        alerts.add(item("患者 李建国 腕部活动度异常下降", "10:38:05"));
        alerts.add(item("华东区域数据同步延迟 2.3s", "10:31:47"));
        alerts.add(item("设备 WB-241033 固件升级成功", "10:25:12"));
        alerts.add(item("新患者 周晓彤 完成入组激活", "10:18:33"));
        alerts.add(item("每日数据备份任务完成", "10:05:00"));
        m.put("alerts", alerts);

        m.put("complianceTrend", series(
                new String[]{"周一", "周二", "周三", "周四", "周五", "周六", "周日"},
                new int[]{78, 80, 79, 83, 85, 84, 85}));
        m.put("qaTrend", series(
                new String[]{"周一", "周二", "周三", "周四", "周五", "周六", "周日"},
                new int[]{210, 245, 238, 276, 291, 318, 328}));
        return m;
    }

    private static Map<String, Object> stat(String label, Object value, String delta) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label); m.put("value", value); m.put("delta", delta);
        return m;
    }

    private static List<Map<String, Object>> series(String[] labels, int[] values) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", labels[i]);
            m.put("value", values[i]);
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> stages(int a, int b, int c, int d) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(stat("急性期", a, ""));
        out.add(stat("亚急性期", b, ""));
        out.add(stat("康复期", c, ""));
        out.add(stat("巩固期", d, ""));
        return out;
    }

    private static Map<String, Object> item(String text, String time) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", text); m.put("time", time);
        return m;
    }

    private static Map<String, Object> alert(String name, String title, String detail, String time) {
        Map<String, Object> m = item(title, time);
        m.put("name", name); m.put("detail", detail);
        return m;
    }

    private static Map<String, Object> patient(String name, String meta, String diagnosis,
                                               String stage, String device, String hours,
                                               String rom, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name); m.put("meta", meta); m.put("diagnosis", diagnosis);
        m.put("stage", stage); m.put("device", device); m.put("hours", hours);
        m.put("rom", rom); m.put("status", status);
        return m;
    }

    private static Map<String, Object> region(String name, int value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name); m.put("value", value);
        return m;
    }
}
