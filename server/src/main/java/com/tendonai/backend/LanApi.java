package com.tendonai.backend;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 安卓「局域网主机同步」（LanClient / DeviceReporter）兼容接口。
 *
 * <p>合入的安卓端按 PC 主机 wristguard.db 那套协议调用下面这些路径。这里把它们
 * 映射到本项目的 tendonai 库，使手机与医生网页共用同一个后端，不再需要额外起
 * 一个桌面主机进程。主链路：
 *
 * <pre>
 * ESP32-C3 --BLE--> Android --HTTP--> 本后端 --MySQL--> 医生网页
 * </pre>
 *
 * <p>无 MySQL 时退化为内存存储，保证演示模式下接口仍然可用（重启后记录清空）。
 */
public final class LanApi {

    private LanApi() { }

    /** 演示模式下的内存记录；用 synchronizedList 保护并发写。 */
    private static final List<Map<String, Object>> memRecords =
            Collections.synchronizedList(new ArrayList<>());
    private static final List<Map<String, Object>> memAlerts =
            Collections.synchronizedList(new ArrayList<>());

    public static void handle(HttpExchange ex, String path, String method,
                              Map<String, Object> req) throws IOException {
        Principal p = current(ex);
        if (p == null) {
            HttpUtil.json(ex, 401, withError("bad_credentials", "未登录或会话已过期"));
            return;
        }

        switch (path) {
            case "/api/patients/me" -> {
                Map<String, Object> patient = new LinkedHashMap<>();
                patient.put("id", p.id());
                patient.put("patient_id", p.id());
                patient.put("name", p.name());
                Map<String, Object> data = ok();
                data.put("patient", patient);
                HttpUtil.json(ex, 200, data);
            }
            case "/api/sessions" -> {
                String clientId = Json.string(req, "client_id", "");
                if (clientId.isEmpty()) {
                    HttpUtil.json(ex, 400, withError("bad_request", "缺少 client_id"));
                    return;
                }
                Map<String, Object> data = ok();
                data.put("session_id", clientId);
                HttpUtil.json(ex, 200, data);
            }
            case "/api/records:batch" -> pushRecords(ex, req, p);
            case "/api/alerts" -> pushAlert(ex, req, p);
            case "/api/motion/feature" -> pushFeature(ex, req, p);
            case "/api/device/event" -> pushDeviceEvent(ex, req, p);
            case "/api/ai/status" -> {
                Map<String, Object> data = ok();
                data.put("configured", Ai.configured());
                data.put("provider", Ai.provider());
                data.put("model", Ai.model());
                HttpUtil.json(ex, 200, data);
            }
            case "/api/ai/chat" -> aiChat(ex, req);
            default -> HttpUtil.json(ex, 404, withError("not_found", "接口不存在"));
        }
    }

    /** 校验 messages 后转发 DeepSeek；失败明确回 error+msg，由 App 回落本机 Agent。 */
    private static void aiChat(HttpExchange ex, Map<String, Object> req) throws IOException {
        Object raw = req.get("messages");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            HttpUtil.json(ex, 400, withError("bad_request", "messages 必须是非空数组"));
            return;
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            String role = str(m, "role");
            String content = str(m, "content");
            if (content.isEmpty()) continue;
            if (!"system".equals(role) && !"user".equals(role) && !"assistant".equals(role)) {
                role = "user";
            }
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("role", role);
            msg.put("content", content);
            messages.add(msg);
        }
        if (messages.isEmpty()) {
            HttpUtil.json(ex, 400, withError("bad_request", "messages 中没有有效内容"));
            return;
        }
        Map<String, Object> result = Ai.chat(messages);
        // Ai.chat 已返回 ok/content 或 ok:false + error + msg
        HttpUtil.json(ex, 200, result);
    }

    private static void pushRecords(HttpExchange ex, Map<String, Object> req, Principal p)
            throws IOException {
        Object raw = req.get("records");
        if (!(raw instanceof List<?> records)) {
            HttpUtil.json(ex, 400, withError("bad_request", "records 必须是数组"));
            return;
        }
        String sessionId = Json.string(req, "session_id", "");
        int inserted = 0;
        for (Object item : records) {
            if (!(item instanceof Map<?, ?> m)) continue;
            String id = str(m, "id");
            double ts = num(m, "ts");
            String hand = str(m, "hand");
            double angle = num(m, "angle");
            String risk = str(m, "risk");
            String source = str(m, "source");

            boolean ok;
            if (DB.available()) {
                ok = insertRecordDb(p.id(), sessionId, id, ts, hand, angle, risk, source);
            } else {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", id);
                row.put("session_id", sessionId);
                row.put("ts", ts);
                memRecords.add(row);
                ok = true;
            }
            if (ok) inserted++;
        }
        Map<String, Object> data = ok();
        data.put("inserted", inserted);
        HttpUtil.json(ex, 200, data);
    }

    private static boolean insertRecordDb(long userId, String sessionId, String id,
                                          double ts, String hand, double angle,
                                          String risk, String source) {
        String sql = "INSERT IGNORE INTO device_record"
                + "(id,user_id,session_id,ts,hand,angle,risk,source) VALUES(?,?,?,?,?,?,?,?)";
        try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setLong(2, userId);
            ps.setString(3, sessionId);
            ps.setDouble(4, ts);
            ps.setString(5, hand);
            ps.setDouble(6, angle);
            ps.setString(7, risk);
            ps.setString(8, source);
            return ps.executeUpdate() == 1;
        } catch (Exception e) {
            System.err.println("[lan] 写入 device_record 失败: " + e.getMessage());
            return false;
        }
    }

    private static void pushAlert(HttpExchange ex, Map<String, Object> req, Principal p)
            throws IOException {
        String id = Json.string(req, "client_id", "");
        String sessionId = Json.string(req, "session_id", "");
        String tier = Json.string(req, "tier", "");
        String message = Json.string(req, "message", "");
        double ts = 0;
        try { ts = Double.parseDouble(Json.string(req, "ts", "0")); } catch (NumberFormatException ignored) { }

        boolean ok;
        if (DB.available()) {
            String sql = "INSERT IGNORE INTO device_alert"
                    + "(id,user_id,session_id,tier,message,ts) VALUES(?,?,?,?,?,?)";
            try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, id);
                ps.setLong(2, p.id());
                ps.setString(3, sessionId);
                ps.setString(4, tier);
                ps.setString(5, message);
                ps.setDouble(6, ts);
                ok = ps.executeUpdate() == 1;
            } catch (Exception e) {
                System.err.println("[lan] 写入 device_alert 失败: " + e.getMessage());
                ok = false;
            }
        } else {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            row.put("tier", tier);
            row.put("message", message);
            memAlerts.add(row);
            ok = true;
        }
        Map<String, Object> data = ok();
        data.put("inserted", ok ? 1 : 0);
        HttpUtil.json(ex, 200, data);
    }

    /** 动作衍生特征上报（MotionFeatures 每 10 秒一次）。 */
    private static void pushFeature(HttpExchange ex, Map<String, Object> req, Principal p)
            throws IOException {
        boolean ok;
        if (DB.available()) {
            String sql = "INSERT INTO wrist_motion_feature"
                    + "(user_id,session_id,peak_ang_vel,peak_ang_acc,avg_yaw,tremor_energy,"
                    + "cycles,deviation_combo_ms,max_static_ms,rest_ms,data_quality,side)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)";
            try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, p.id());
                ps.setString(2, str(req, "session_id"));
                ps.setFloat(3, (float) num(req, "peakAngVel"));
                ps.setFloat(4, (float) num(req, "peakAngAcc"));
                ps.setFloat(5, (float) num(req, "avgYaw"));
                ps.setFloat(6, (float) num(req, "tremorEnergy"));
                ps.setLong(7, (long) num(req, "cycles"));
                ps.setLong(8, (long) num(req, "deviationComboMs"));
                ps.setInt(9, (int) num(req, "maxStaticMs"));
                ps.setLong(10, (long) num(req, "restMs"));
                ps.setInt(11, (int) num(req, "dataQuality"));
                ps.setString(12, str(req, "side"));
                ok = ps.executeUpdate() == 1;
            } catch (Exception e) {
                System.err.println("[lan] 写入 wrist_motion_feature 失败: " + e.getMessage());
                ok = false;
            }
        } else {
            ok = true;
        }
        Map<String, Object> data = ok();
        data.put("inserted", ok ? 1 : 0);
        HttpUtil.json(ex, 200, data);
    }

    /** 固件上行事件（ABCF [12..14]），供干预闭环与设备运维回看。 */
    private static void pushDeviceEvent(HttpExchange ex, Map<String, Object> req, Principal p)
            throws IOException {
        boolean ok;
        if (DB.available()) {
            String sql = "INSERT INTO device_event"
                    + "(user_id,session_id,event_code,battery_pct,i2c_failures,joint_deg)"
                    + " VALUES(?,?,?,?,?,?)";
            try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, p.id());
                ps.setString(2, str(req, "session_id"));
                ps.setInt(3, (int) num(req, "eventCode"));
                ps.setInt(4, (int) num(req, "batteryPct"));
                ps.setInt(5, (int) num(req, "i2cFailures"));
                ps.setFloat(6, (float) num(req, "jointDeg"));
                ok = ps.executeUpdate() == 1;
            } catch (Exception e) {
                System.err.println("[lan] 写入 device_event 失败: " + e.getMessage());
                ok = false;
            }
        } else {
            ok = true;
        }
        Map<String, Object> data = ok();
        data.put("inserted", ok ? 1 : 0);
        HttpUtil.json(ex, 200, data);
    }

    /** 兼容 wg_session Cookie 和 Bearer Token 两种鉴权。 */
    private static Principal current(HttpExchange ex) {
        String wg = HttpUtil.cookie(ex, "wg_session");
        if (wg != null && !wg.isEmpty()) {
            Principal p = Main.sessionPrincipal(wg);
            if (p != null) return p;
        }
        return Main.current(ex);
    }

    private static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }

    private static Map<String, Object> withError(String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", code);
        m.put("msg", message);
        return m;
    }

    private static String str(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private static double num(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (v instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(v)); }
        catch (Exception ignored) { return 0; }
    }
}
