package com.tendonai.backend;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 医患咨询：会话线 + 消息。
 *
 * 一条会话线固定是「一个患者 ↔ 一位医生」，重复提问接在原来的线上，不另开新线；
 * 两侧各有一个未读计数，谁拉消息谁清零。客户端用 sinceId 增量拉取，
 * 所以医生端网页和 App 都不需要 WebSocket，轮询就够。
 *
 * MySQL 可用时走库，不可用时落内存（演示模式），两条路径语义一致。
 */
public final class Chat {

    public static final String PATIENT = "PATIENT";
    public static final String DOCTOR = "DOCTOR";
    private static final int MAX_BODY = 1000;

    private Chat() {}

    private static boolean mysql() { return DB.available(); }

    // ============================================================
    // 医生列表
    // ============================================================

    /** 可接诊的医生：admin_user.role=DOCTOR、启用、且没有关掉在线咨询。 */
    public static List<Map<String, Object>> doctors() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!mysql()) {
            for (Map<String, Object> d : Mem.doctors.values()) {
                if ((Boolean) d.getOrDefault("acceptConsult", true)) out.add(new LinkedHashMap<>(d));
            }
            return out;
        }
        String sql = "SELECT a.id, COALESCE(a.display_name, a.username), "
                + "COALESCE(p.department,''), COALESCE(p.title,''), "
                + "COALESCE(p.specialty,''), COALESCE(p.intro,'') "
                + "FROM admin_user a LEFT JOIN doctor_profile p ON p.admin_id = a.id "
                + "WHERE a.role = 'DOCTOR' AND a.status = 1 AND COALESCE(p.accept_consult, 1) = 1 "
                + "ORDER BY a.id";
        try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rs.getLong(1));
                m.put("name", rs.getString(2));
                m.put("department", rs.getString(3));
                m.put("title", rs.getString(4));
                m.put("specialty", rs.getString(5));
                m.put("intro", rs.getString(6));
                out.add(m);
            }
        } catch (Exception e) {
            System.err.println("[warn] 读取医生列表失败: " + e.getMessage());
        }
        return out;
    }

    // ============================================================
    // 会话线
    // ============================================================

    /** 患者选医生：已有线就复用，没有就建一条。 */
    public static Map<String, Object> openThread(Principal patient, long doctorId) {
        if (!mysql()) return Mem.openThread(patient, doctorId);

        Long id = null;
        try (Connection c = DB.connection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO consult_thread (patient_id, doctor_id) VALUES (?, ?) "
                            + "ON DUPLICATE KEY UPDATE id = LAST_INSERT_ID(id)")) {
                ps.setLong(1, patient.id());
                ps.setLong(2, doctorId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT LAST_INSERT_ID()");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) id = rs.getLong(1);
            }
        } catch (Exception e) {
            System.err.println("[warn] 建立会话失败: " + e.getMessage());
            return null;
        }
        if (id == null || id == 0) return null;
        return threadById(id, patient.id(), PATIENT);
    }

    /** 患者侧的会话列表。 */
    public static List<Map<String, Object>> threadsForPatient(long patientId) {
        return listThreads("t.patient_id = ?", patientId, PATIENT);
    }

    /** 医生侧收件箱；admin 传 0 表示看全部医生的问题。 */
    public static List<Map<String, Object>> threadsForDoctor(long doctorId, boolean all) {
        return all ? listThreads("1 = 1", 0, DOCTOR)
                : listThreads("t.doctor_id = ?", doctorId, DOCTOR);
    }

    private static List<Map<String, Object>> listThreads(String where, long arg, String viewer) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!mysql()) return Mem.listThreads(where, arg, viewer);

        String sql = "SELECT t.id, t.patient_id, COALESCE(u.display_name, u.open_id), "
                + "t.doctor_id, COALESCE(a.display_name, a.username), t.status, "
                + "COALESCE(t.last_message,''), t.last_message_at, "
                + "t.patient_unread, t.doctor_unread, t.created_at "
                + "FROM consult_thread t "
                + "JOIN app_user u ON u.id = t.patient_id "
                + "JOIN admin_user a ON a.id = t.doctor_id "
                + "WHERE " + where + " "
                + "ORDER BY COALESCE(t.last_message_at, t.created_at) DESC LIMIT 100";
        try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql)) {
            if (arg != 0) ps.setLong(1, arg);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(row(rs, viewer));
            }
        } catch (Exception e) {
            System.err.println("[warn] 读取会话列表失败: " + e.getMessage());
        }
        return out;
    }

    private static Map<String, Object> row(ResultSet rs, String viewer) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong(1));
        m.put("patientId", rs.getLong(2));
        m.put("patientName", blankTo(rs.getString(3), "患者"));
        m.put("doctorId", rs.getLong(4));
        m.put("doctorName", blankTo(rs.getString(5), "医生"));
        m.put("status", rs.getString(6));
        m.put("lastMessage", rs.getString(7));
        Timestamp last = rs.getTimestamp(8);
        m.put("lastMessageAt", last == null ? 0L : last.getTime());
        m.put("unread", PATIENT.equals(viewer) ? rs.getInt(9) : rs.getInt(10));
        Timestamp created = rs.getTimestamp(11);
        m.put("createdAt", created == null ? 0L : created.getTime());
        return m;
    }

    private static Map<String, Object> threadById(long threadId, long ownerId, String viewer) {
        for (Map<String, Object> t : viewer.equals(PATIENT)
                ? threadsForPatient(ownerId) : threadsForDoctor(ownerId, false)) {
            if (((Number) t.get("id")).longValue() == threadId) return t;
        }
        return null;
    }

    /** 患者只能看自己的线。 */
    public static boolean patientOwns(Principal p, long threadId) {
        if (!mysql()) return Mem.patientOwns(p.id(), threadId);
        return exists("SELECT 1 FROM consult_thread WHERE id = ? AND patient_id = ?", threadId, p.id());
    }

    /** 医生只能看派给自己的线；管理员可以看全部。 */
    public static boolean doctorCanView(Principal p, long threadId) {
        if ("ADMIN".equals(p.role())) return mysql() ? exists("SELECT 1 FROM consult_thread WHERE id = ?", threadId, 0)
                : Mem.threadExists(threadId);
        if (!mysql()) return Mem.doctorOwns(p.id(), threadId);
        return exists("SELECT 1 FROM consult_thread WHERE id = ? AND doctor_id = ?", threadId, p.id());
    }

    private static boolean exists(String sql, long a, long b) {
        try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, a);
            if (b != 0) ps.setLong(2, b);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (Exception e) {
            return false;
        }
    }

    // ============================================================
    // 消息
    // ============================================================

    /** 拉消息：id > sinceId，最多 200 条；顺手把看的人那一侧未读清零。 */
    public static List<Map<String, Object>> messages(long threadId, long sinceId, String viewer) {
        if (!mysql()) return Mem.messages(threadId, sinceId);
        List<Map<String, Object>> out = new ArrayList<>();
        String sql = "SELECT id, sender_type, sender_id, body, created_at "
                + "FROM consult_thread_message WHERE thread_id = ? AND id > ? "
                + "ORDER BY id LIMIT 200";
        try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, threadId);
            ps.setLong(2, sinceId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong(1));
                    m.put("threadId", threadId);
                    m.put("from", rs.getString(2));
                    m.put("senderId", rs.getLong(3));
                    m.put("body", rs.getString(4));
                    Timestamp t = rs.getTimestamp(5);
                    m.put("time", t == null ? 0L : t.getTime());
                    out.add(m);
                }
            }
        } catch (Exception e) {
            System.err.println("[warn] 读取消息失败: " + e.getMessage());
            return out;
        }
        if (!out.isEmpty()) markRead(threadId, viewer);
        return out;
    }

    private static void markRead(long threadId, String viewer) {
        String col = PATIENT.equals(viewer) ? "patient_unread" : "doctor_unread";
        try (Connection c = DB.connection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE consult_thread SET " + col + " = 0 WHERE id = ?")) {
            ps.setLong(1, threadId);
            ps.executeUpdate();
        } catch (Exception ignored) {
            // 已读标记失败不影响消息本身
        }
    }

    /** 发消息；返回落库后的消息（含 id 与时间），失败返回 null。 */
    public static Map<String, Object> post(long threadId, String senderType, long senderId, String body) {
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) return null;
        if (text.length() > MAX_BODY) text = text.substring(0, MAX_BODY);
        if (!mysql()) return Mem.post(threadId, senderType, senderId, text);

        try (Connection c = DB.connection()) {
            long id;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO consult_thread_message (thread_id, sender_type, sender_id, body) "
                            + "VALUES (?, ?, ?, ?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, threadId);
                ps.setString(2, senderType);
                ps.setLong(3, senderId);
                ps.setString(4, text);
                ps.executeUpdate();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    if (!rs.next()) return null;
                    id = rs.getLong(1);
                }
            }
            boolean fromPatient = PATIENT.equals(senderType);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE consult_thread SET last_message = ?, last_message_at = NOW(3), "
                            + "status = 'OPEN', "
                            + "doctor_unread = doctor_unread + ?, "
                            + "patient_unread = patient_unread + ? WHERE id = ?")) {
                ps.setString(1, preview(text));
                ps.setInt(2, fromPatient ? 1 : 0);
                ps.setInt(3, fromPatient ? 0 : 1);
                ps.setLong(4, threadId);
                ps.executeUpdate();
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("threadId", threadId);
            m.put("from", senderType);
            m.put("senderId", senderId);
            m.put("body", text);
            m.put("time", System.currentTimeMillis());
            return m;
        } catch (Exception e) {
            System.err.println("[warn] 发送消息失败: " + e.getMessage());
            return null;
        }
    }

    private static String preview(String text) {
        String one = text.replace('\n', ' ');
        return one.length() <= 60 ? one : one.substring(0, 60) + "…";
    }

    private static String blankTo(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }

    // ============================================================
    // 内存演示模式
    // ============================================================

    private static final class Mem {
        static final Map<Long, Map<String, Object>> doctors = new LinkedHashMap<>();
        static final Map<Long, Map<String, Object>> threads = new ConcurrentHashMap<>();
        static final Map<Long, List<Map<String, Object>>> msgs = new ConcurrentHashMap<>();
        static final AtomicLong TID = new AtomicLong(1);
        static final AtomicLong MID = new AtomicLong(1);

        static void seedDoctor(long id, String name, String dept, String title, String specialty, String intro) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("id", id);
            d.put("name", name);
            d.put("department", dept);
            d.put("title", title);
            d.put("specialty", specialty);
            d.put("intro", intro);
            d.put("acceptConsult", true);
            doctors.put(id, d);
        }

        static Map<String, Object> openThread(Principal patient, long doctorId) {
            for (Map<String, Object> t : threads.values()) {
                if (((Number) t.get("patientId")).longValue() == patient.id()
                        && ((Number) t.get("doctorId")).longValue() == doctorId) {
                    return new LinkedHashMap<>(t);
                }
            }
            Map<String, Object> doc = doctors.get(doctorId);
            if (doc == null) return null;
            long id = TID.getAndIncrement();
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", id);
            t.put("patientId", patient.id());
            t.put("patientName", patient.name());
            t.put("doctorId", doctorId);
            t.put("doctorName", doc.get("name"));
            t.put("status", "OPEN");
            t.put("lastMessage", "");
            t.put("lastMessageAt", 0L);
            t.put("patientUnread", 0);
            t.put("doctorUnread", 0);
            t.put("createdAt", System.currentTimeMillis());
            threads.put(id, t);
            msgs.put(id, new ArrayList<>());
            return new LinkedHashMap<>(t);
        }

        static List<Map<String, Object>> listThreads(String where, long arg, String viewer) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> t : threads.values()) {
                long patient = ((Number) t.get("patientId")).longValue();
                long doctor = ((Number) t.get("doctorId")).longValue();
                boolean hit = where.startsWith("1 = 1")
                        || (where.startsWith("t.patient_id") && patient == arg)
                        || (where.startsWith("t.doctor_id") && doctor == arg);
                if (!hit) continue;
                Map<String, Object> m = new LinkedHashMap<>(t);
                m.put("unread", PATIENT.equals(viewer) ? t.get("patientUnread") : t.get("doctorUnread"));
                out.add(m);
            }
            out.sort((a, b) -> Long.compare(
                    ((Number) b.getOrDefault("lastMessageAt", 0L)).longValue(),
                    ((Number) a.getOrDefault("lastMessageAt", 0L)).longValue()));
            return out;
        }

        static boolean patientOwns(long patientId, long threadId) {
            Map<String, Object> t = threads.get(threadId);
            return t != null && ((Number) t.get("patientId")).longValue() == patientId;
        }

        static boolean doctorOwns(long doctorId, long threadId) {
            Map<String, Object> t = threads.get(threadId);
            return t != null && ((Number) t.get("doctorId")).longValue() == doctorId;
        }

        static boolean threadExists(long threadId) { return threads.containsKey(threadId); }

        static List<Map<String, Object>> messages(long threadId, long sinceId) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> m : msgs.getOrDefault(threadId, List.of())) {
                if (((Number) m.get("id")).longValue() > sinceId) out.add(new LinkedHashMap<>(m));
            }
            return out;
        }

        static Map<String, Object> post(long threadId, String senderType, long senderId, String text) {
            Map<String, Object> t = threads.get(threadId);
            if (t == null) return null;
            long id = MID.getAndIncrement();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("threadId", threadId);
            m.put("from", senderType);
            m.put("senderId", senderId);
            m.put("body", text);
            m.put("time", System.currentTimeMillis());
            msgs.computeIfAbsent(threadId, k -> new ArrayList<>()).add(m);
            t.put("lastMessage", preview(text));
            t.put("lastMessageAt", m.get("time"));
            t.put("status", "OPEN");
            if (PATIENT.equals(senderType)) {
                t.put("doctorUnread", (Integer) t.get("doctorUnread") + 1);
            } else {
                t.put("patientUnread", (Integer) t.get("patientUnread") + 1);
            }
            return new LinkedHashMap<>(m);
        }
    }

    /** 演示模式的默认医生；MySQL 模式下由 bootstrapDoctor 建真实账号。 */
    static {
        Mem.seedDoctor(9001, "李明远", "康复医学科", "主治医师",
                "腱鞘炎保守治疗、腕关节功能康复", "每周一至周五在线，擅长作业治疗与支具方案");
        Mem.seedDoctor(9002, "陈静", "手外科", "副主任医师",
                "腕管综合征、狭窄性腱鞘炎微创治疗", "周三、周五在线，主要处理需要手术评估的病例");
        Mem.seedDoctor(9003, "王珂", "中医科", "医师",
                "针灸、推拿与中药外敷", "擅长保守理疗与疼痛管理");
    }

    /** 演示模式注册医生：让登录账号的 id 与医生列表里的 id 对齐。 */
    public static void registerDoctor(long id, String name, String department, String title,
                                      String specialty, String intro) {
        Mem.seedDoctor(id, name, department, title, specialty, intro);
    }
}
