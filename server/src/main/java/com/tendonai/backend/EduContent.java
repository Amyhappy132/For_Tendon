package com.tendonai.backend;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 科普内容（视频 / 文章）读写接口。
 *
 * <p>GET /api/edu/content           公开读取已发布内容，支持 kind / q / since 增量
 * <p>GET /api/edu/content/{id}      详情并记录一次阅读/播放
 * <p>POST /api/edu/content          管理员新建
 * <p>PUT /api/edu/content/{id}      管理员更新（version +1）
 * <p>DELETE /api/edu/content/{id}   管理员软下架（status=offline）
 *
 * <p>MySQL 不可用时退回内存种子数据，便于演示模式联调；与 MySQL 模式使用同一套 JSON 结构。
 */
public final class EduContent {
    private static final List<Map<String, Object>> MEMORY = new ArrayList<>();
    private static long memorySeq = 100;

    private EduContent() {}

    public static void seedMemory() {
        MEMORY.clear();
        memorySeq = 100;
        String[][] seeds = {
            {"video", "腱鞘炎的日常预防：三个护腕动作", "通过腕部背伸牵伸、拇指放松与前臂旋转，缓解长时间重复动作带来的肌腱负担。每个动作 10 次，每小时做一组。", "", "", "", "03:25", "205", "康复训练,日常预防"},
            {"video", "腕带佩戴位置与松紧怎么调", "传感器贴合腕背、避开骨突，松紧以能插入一指为宜；过紧会影响血液循环，过松则容易晃动影响角度读数。", "", "", "", "05:12", "312", "设备佩戴,校准"},
            {"video", "办公桌前的手腕中立位", "键盘与鼠标齐平、前臂自然平放，避免长时间尺偏或背伸；每工作 40 分钟起身活动 2 分钟。", "", "", "", "02:40", "160", "工效学,DEVIATION_COMBO"},
            {"video", "热敷与冷敷：什么时候用哪个", "急性红肿疼痛期优先冷敷，每次 10 分钟；慢性僵硬酸胀可温热敷 15 分钟，皮肤破损或感觉异常时停用。", "", "", "", "04:08", "248", "物理治疗,热敷"},
            {"article", "手腕负荷指数是怎么算出来的？", "结合关节屈伸角度、高负荷时长与佩戴时间，把一天的腕部负担折算成 0–100 的直观分值。", "负荷指数以腕部屈伸角超过 30° 的累计时间为主要权重，并叠加过度屈曲（>45°）与前臂姿态偏离。分值越高，说明肌腱持续受力越久，需要更早安排休息与牵伸。", "", "", "", "3.2k", "", "负荷指数,SUSTAINED_FLEX"},
            {"article", "前臂侧偏和俯仰，为什么也要看", "手腕不痛但总是酸？可能是前臂长期处于尺偏、旋转的不良姿态。", "打字、握鼠标时前臂若持续侧偏或俯仰，腕部肌腱会在非中立位被拉扯，即使屈伸角度不大也会累积疲劳。把姿态合理占比保持在较高水平，比单纯减少活动量更有效。", "", "", "", "1.8k", "", "姿态,DEVIATION_COMBO"},
            {"article", "出现麻木和夜间痛，该注意什么", "麻木、放射痛与晨僵是需要留意的信号，别只靠休息硬扛。", "若出现持续麻木、手指无力、夜间痛醒或局部明显红肿发热，建议尽快到医院手外科或康复科评估，由医生判断是否需要支具固定或进一步检查。", "", "", "", "956", "", "就医提示,HIGH_FLEX"},
            {"article", "康复训练：循序渐进的三阶段", "从无痛范围内的轻柔活动，到等长收缩，再到耐力恢复，别一开始就猛练。", "第一阶段以休息和轻柔牵伸为主；疼痛减轻后做不引起疼痛的等长收缩；最后逐步恢复日常握力与耐力。任何动作引发锐痛都应立刻停止。", "", "", "", "742", "", "康复训练,LOW_ROM_GUARD"}
        };
        for (int i = 0; i < seeds.length; i++) {
            String[] s = seeds[i];
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", i + 1);
            m.put("kind", s[0]);
            m.put("title", s[1]);
            m.put("summary", s[2]);
            m.put("body", s[3].isEmpty() ? "" : s[3]);
            m.put("coverUrl", s[4]);
            m.put("mediaUrl", s[5]);
            m.put("durationLabel", s[6]);
            m.put("durationSec", 0);
            m.put("author", "");
            m.put("source", "TendonAI 内置科普");
            m.put("reviewerDoctorId", null);
            m.put("reviewedAt", "");
            m.put("disclaimer", "科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。");
            m.put("tags", s[7]);
            m.put("views", 0);
            m.put("sortOrder", 100 - i);
            m.put("status", "published");
            m.put("version", 1);
            m.put("updatedAt", "2026-12-18 12:00:00");
            MEMORY.add(m);
        }
    }

    public static void handle(HttpExchange ex, String path, String method, Map<String, Object> req) throws IOException {
        if ("GET".equals(method)) {
            if (path.equals("/api/edu/content")) {
                list(ex);
            } else if (path.startsWith("/api/edu/content/")) {
                Long id = idOf(path.substring("/api/edu/content/".length()));
                if (id == null) HttpUtil.json(ex, 400, HttpUtil.error("BAD_ID"));
                else detail(ex, id);
            } else {
                HttpUtil.json(ex, 404, HttpUtil.error("NO_SUCH_API"));
            }
            return;
        }

        Principal admin = Main.current(ex);
        if (admin == null || !admin.canViewOperation()) {
            HttpUtil.json(ex, 403, HttpUtil.error("仅管理员可编辑科普内容"));
            return;
        }
        if (path.equals("/api/edu/content") && "POST".equals(method)) {
            create(ex, req, admin);
        } else if (path.startsWith("/api/edu/content/")) {
            Long id = idOf(path.substring("/api/edu/content/".length()));
            if (id == null) {
                HttpUtil.json(ex, 400, HttpUtil.error("BAD_ID"));
            } else if ("PUT".equals(method)) {
                update(ex, id, req);
            } else if ("DELETE".equals(method)) {
                offline(ex, id);
            } else {
                HttpUtil.json(ex, 405, HttpUtil.error("METHOD_NOT_ALLOWED"));
            }
        } else {
            HttpUtil.json(ex, 404, HttpUtil.error("NO_SUCH_API"));
        }
    }

    private static Long idOf(String raw) {
        try {
            long v = Long.parseLong(raw);
            return v > 0 ? v : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> out = new LinkedHashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty()) return out;
        for (String part : raw.split("&")) {
            int i = part.indexOf('=');
            try {
                if (i < 0) out.put(URLDecoder.decode(part, StandardCharsets.UTF_8), "");
                else out.put(URLDecoder.decode(part.substring(0, i), StandardCharsets.UTF_8),
                        URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static void list(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        String kind = q.getOrDefault("kind", "").trim();
        String keyword = q.getOrDefault("q", "").trim();
        String since = q.getOrDefault("since", "").trim().replace('T', ' ');
        boolean includeAll = "1".equals(q.get("all"));
        if (includeAll) {
            Principal p = Main.current(ex);
            if (p == null || !p.canViewOperation()) {
                HttpUtil.json(ex, 403, HttpUtil.error("仅管理员可查看未发布内容"));
                return;
            }
        }
        List<Map<String, Object>> items;
        if (DB.available()) {
            items = listMysql(kind, keyword, since, includeAll);
        } else {
            items = listMemory(kind, keyword, since, includeAll);
        }
        String version = items.isEmpty() ? "" : String.valueOf(items.stream()
                .map(m -> String.valueOf(m.getOrDefault("updatedAt", "")))
                .max(String::compareTo).orElse(""));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("store", DB.available() ? "mysql" : "memory");
        resp.put("count", items.size());
        resp.put("version", version);
        resp.put("items", items);
        HttpUtil.json(ex, 200, resp);
    }

    private static List<Map<String, Object>> listMysql(String kind, String keyword, String since, boolean includeAll) {
        StringBuilder sql = new StringBuilder("SELECT * FROM edu_content WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (!includeAll) sql.append(" AND status='published'");
        if (kind.equals("video") || kind.equals("article")) {
            sql.append(" AND kind=?");
            args.add(kind);
        }
        if (!keyword.isEmpty()) {
            sql.append(" AND (title LIKE ? OR summary LIKE ? OR tags LIKE ?)");
            String like = "%" + keyword + "%";
            args.add(like); args.add(like); args.add(like);
        }
        if (!since.isEmpty()) {
            sql.append(" AND updated_at > ?");
            args.add(since);
        }
        sql.append(" ORDER BY sort_order DESC, updated_at DESC, id DESC LIMIT 500");
        List<Map<String, Object>> out = new ArrayList<>();
        try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(row(rs));
            }
        } catch (Exception e) {
            System.err.println("[edu] 查询失败: " + e.getMessage());
        }
        return out;
    }

    private static List<Map<String, Object>> listMemory(String kind, String keyword, String since, boolean includeAll) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : MEMORY) {
            if (!includeAll && !"published".equals(m.get("status"))) continue;
            if ((kind.equals("video") || kind.equals("article")) && !kind.equals(m.get("kind"))) continue;
            if (!keyword.isEmpty()) {
                String hay = String.valueOf(m.get("title")) + String.valueOf(m.get("summary"))
                        + String.valueOf(m.get("tags"));
                if (!hay.contains(keyword)) continue;
            }
            if (!since.isEmpty() && String.valueOf(m.get("updatedAt")).compareTo(since) <= 0) continue;
            out.add(new LinkedHashMap<>(m));
        }
        out.sort((a, b) -> {
            int c = Integer.compare((int) b.getOrDefault("sortOrder", 0), (int) a.getOrDefault("sortOrder", 0));
            return c != 0 ? c : String.valueOf(b.get("updatedAt")).compareTo(String.valueOf(a.get("updatedAt")));
        });
        return out;
    }

    private static void detail(HttpExchange ex, long id) throws IOException {
        Map<String, Object> item = DB.available() ? detailMysql(id) : detailMemory(id);
        if (item == null) {
            HttpUtil.json(ex, 404, HttpUtil.error("内容不存在或已下架"));
            return;
        }
        Principal p = Main.current(ex);
        if (DB.available()) {
            try (Connection c = DB.connection();
                 PreparedStatement up = c.prepareStatement("UPDATE edu_content SET views=views+1 WHERE id=?")) {
                up.setLong(1, id);
                up.executeUpdate();
                try (PreparedStatement ins = c.prepareStatement(
                        "INSERT INTO edu_content_read (content_id, user_id, device_id) VALUES (?, ?, ?)")) {
                    ins.setLong(1, id);
                    if (p != null && p.userType() != null && "APP".equalsIgnoreCase(p.userType())) {
                        ins.setLong(2, p.id());
                    } else {
                        ins.setNull(2, Types.BIGINT);
                    }
                    ins.setString(3, HttpUtil.cookie(ex, "device_id") == null ? "" : HttpUtil.cookie(ex, "device_id"));
                    ins.executeUpdate();
                }
            } catch (Exception e) {
                System.err.println("[edu] 记录阅读失败: " + e.getMessage());
            }
        } else {
            item.put("views", ((int) item.getOrDefault("views", 0)) + 1);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("item", item);
        HttpUtil.json(ex, 200, resp);
    }

    private static Map<String, Object> detailMysql(long id) {
        try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement("SELECT * FROM edu_content WHERE id=? AND status='published'")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? row(rs) : null;
            }
        } catch (Exception e) {
            System.err.println("[edu] 详情查询失败: " + e.getMessage());
            return null;
        }
    }

    private static Map<String, Object> detailMemory(long id) {
        for (Map<String, Object> m : MEMORY) {
            if (((Number) m.get("id")).longValue() == id && "published".equals(m.get("status"))) {
                return new LinkedHashMap<>(m);
            }
        }
        return null;
    }

    private static void create(HttpExchange ex, Map<String, Object> req, Principal admin) throws IOException {
        String kind = Json.string(req, "kind", "").trim();
        String title = Json.string(req, "title", "").trim();
        if (!kind.equals("video") && !kind.equals("article")) {
            HttpUtil.json(ex, 400, HttpUtil.error("kind 只能是 video 或 article"));
            return;
        }
        if (title.isEmpty()) {
            HttpUtil.json(ex, 400, HttpUtil.error("标题不能为空"));
            return;
        }
        String cover = safeUrl(Json.string(req, "coverUrl", ""));
        String media = safeUrl(Json.string(req, "mediaUrl", ""));
        if (cover == null || media == null) {
            HttpUtil.json(ex, 400, HttpUtil.error("coverUrl/mediaUrl 仅允许 /media/ 或 http(s)://"));
            return;
        }
        String status = Json.string(req, "status", "published").trim();
        if (!status.equals("draft") && !status.equals("published") && !status.equals("offline")) status = "published";
        String reviewer = Json.string(req, "reviewerDoctorId", "").trim();
        Long reviewerId = reviewer.isEmpty() ? null : idOf(reviewer);

        if (DB.available()) {
            String sql = "INSERT INTO edu_content (kind,title,summary,body,cover_url,media_url,duration_label,"
                    + "duration_sec,author,source,reviewer_doctor_id,reviewed_at,disclaimer,tags,sort_order,status,"
                    + "created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
            try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, kind);
                ps.setString(2, cut(title, 200));
                ps.setString(3, cut(Json.string(req, "summary", ""), 500));
                ps.setString(4, Json.string(req, "body", ""));
                ps.setString(5, cut(cover, 512));
                ps.setString(6, cut(media, 512));
                ps.setString(7, cut(Json.string(req, "durationLabel", ""), 16));
                ps.setInt(8, (int) num(req, "durationSec", 0));
                ps.setString(9, cut(Json.string(req, "author", ""), 64));
                ps.setString(10, cut(Json.string(req, "source", ""), 128));
                if (reviewerId == null) ps.setNull(11, Types.BIGINT); else ps.setLong(11, reviewerId);
                String reviewedAt = Json.string(req, "reviewedAt", "").trim().replace('T', ' ');
                if (reviewedAt.isEmpty()) ps.setNull(12, Types.TIMESTAMP);
                else ps.setTimestamp(12, Timestamp.valueOf(reviewedAt.length() == 19 ? reviewedAt + ".0" : reviewedAt));
                ps.setString(13, cut(Json.string(req, "disclaimer", ""), 512));
                ps.setString(14, cut(Json.string(req, "tags", ""), 255));
                ps.setInt(15, (int) num(req, "sortOrder", 0));
                ps.setString(16, status);
                ps.setTimestamp(17, new Timestamp(System.currentTimeMillis()));
                ps.setTimestamp(18, new Timestamp(System.currentTimeMillis()));
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    long newId = keys.next() ? keys.getLong(1) : 0;
                    Map<String, Object> item = detailMysql(newId);
                    HttpUtil.json(ex, 200, Map.of("ok", true, "id", newId, "item", item == null ? Map.of() : item));
                    return;
                }
            } catch (Exception e) {
                HttpUtil.json(ex, 500, HttpUtil.error("创建失败: " + e.getMessage()));
                return;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        long id = ++memorySeq;
        m.put("id", id);
        m.put("kind", kind);
        m.put("title", cut(title, 200));
        m.put("summary", cut(Json.string(req, "summary", ""), 500));
        m.put("body", Json.string(req, "body", ""));
        m.put("coverUrl", cover);
        m.put("mediaUrl", media);
        m.put("durationLabel", Json.string(req, "durationLabel", ""));
        m.put("durationSec", (int) num(req, "durationSec", 0));
        m.put("author", Json.string(req, "author", ""));
        m.put("source", Json.string(req, "source", ""));
        m.put("reviewerDoctorId", reviewerId);
        m.put("reviewedAt", Json.string(req, "reviewedAt", ""));
        m.put("disclaimer", Json.string(req, "disclaimer", ""));
        m.put("tags", Json.string(req, "tags", ""));
        m.put("views", 0);
        m.put("sortOrder", (int) num(req, "sortOrder", 0));
        m.put("status", status);
        m.put("version", 1);
        m.put("updatedAt", now());
        MEMORY.add(m);
        HttpUtil.json(ex, 200, Map.of("ok", true, "id", id, "item", m));
    }

    private static void update(HttpExchange ex, long id, Map<String, Object> req) throws IOException {
        Map<String, Object> old = DB.available() ? rawMysql(id) : rawMemory(id);
        if (old == null) {
            HttpUtil.json(ex, 404, HttpUtil.error("内容不存在"));
            return;
        }
        String kind = req.containsKey("kind") ? Json.string(req, "kind", "") : String.valueOf(old.get("kind"));
        if (!kind.equals("video") && !kind.equals("article")) {
            HttpUtil.json(ex, 400, HttpUtil.error("kind 只能是 video 或 article"));
            return;
        }
        String title = req.containsKey("title") ? Json.string(req, "title", "").trim() : String.valueOf(old.get("title"));
        if (title.isEmpty()) {
            HttpUtil.json(ex, 400, HttpUtil.error("标题不能为空"));
            return;
        }
        String cover = req.containsKey("coverUrl") ? safeUrl(Json.string(req, "coverUrl", "")) : String.valueOf(old.get("coverUrl"));
        String media = req.containsKey("mediaUrl") ? safeUrl(Json.string(req, "mediaUrl", "")) : String.valueOf(old.get("mediaUrl"));
        if (cover == null || media == null) {
            HttpUtil.json(ex, 400, HttpUtil.error("coverUrl/mediaUrl 仅允许 /media/ 或 http(s)://"));
            return;
        }
        String status = req.containsKey("status") ? Json.string(req, "status", "published") : String.valueOf(old.get("status"));
        if (!status.equals("draft") && !status.equals("published") && !status.equals("offline")) status = "published";

        if (DB.available()) {
            String sql = "UPDATE edu_content SET kind=?, title=?, summary=?, body=?, cover_url=?, media_url=?,"
                    + "duration_label=?, duration_sec=?, author=?, source=?, disclaimer=?, tags=?,"
                    + "sort_order=?, status=?, version=version+1, updated_at=? WHERE id=?";
            try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, kind);
                ps.setString(2, cut(title, 200));
                ps.setString(3, cut(strField(req, old, "summary", "summary"), 500));
                ps.setString(4, strField(req, old, "body", "body"));
                ps.setString(5, cut(cover, 512));
                ps.setString(6, cut(media, 512));
                ps.setString(7, cut(strField(req, old, "durationLabel", "duration_label"), 16));
                ps.setInt(8, (int) numField(req, old, "durationSec", "duration_sec"));
                ps.setString(9, cut(strField(req, old, "author", "author"), 64));
                ps.setString(10, cut(strField(req, old, "source", "source"), 128));
                ps.setString(11, cut(strField(req, old, "disclaimer", "disclaimer"), 512));
                ps.setString(12, cut(strField(req, old, "tags", "tags"), 255));
                ps.setInt(13, (int) numField(req, old, "sortOrder", "sort_order"));
                ps.setString(14, status);
                ps.setTimestamp(15, new Timestamp(System.currentTimeMillis()));
                ps.setLong(16, id);
                if (ps.executeUpdate() == 0) {
                    HttpUtil.json(ex, 404, HttpUtil.error("内容不存在"));
                    return;
                }
            } catch (Exception e) {
                HttpUtil.json(ex, 500, HttpUtil.error("更新失败: " + e.getMessage()));
                return;
            }
            HttpUtil.json(ex, 200, Map.of("ok", true, "id", id, "item", detailMysql(id)));
            return;
        }
        old.put("kind", kind);
        old.put("title", cut(title, 200));
        old.put("summary", cut(strField(req, old, "summary", "summary"), 500));
        old.put("body", strField(req, old, "body", "body"));
        old.put("coverUrl", cover);
        old.put("mediaUrl", media);
        old.put("durationLabel", strField(req, old, "durationLabel", "duration_label"));
        old.put("durationSec", (int) numField(req, old, "durationSec", "duration_sec"));
        old.put("author", strField(req, old, "author", "author"));
        old.put("source", strField(req, old, "source", "source"));
        old.put("disclaimer", strField(req, old, "disclaimer", "disclaimer"));
        old.put("tags", strField(req, old, "tags", "tags"));
        old.put("sortOrder", (int) numField(req, old, "sortOrder", "sort_order"));
        old.put("status", status);
        old.put("version", ((int) old.getOrDefault("version", 1)) + 1);
        old.put("updatedAt", now());
        HttpUtil.json(ex, 200, Map.of("ok", true, "id", id, "item", old));
    }

    private static void offline(HttpExchange ex, long id) throws IOException {
        if (DB.available()) {
            try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement(
                    "UPDATE edu_content SET status='offline', version=version+1, updated_at=? WHERE id=?")) {
                ps.setTimestamp(1, new Timestamp(System.currentTimeMillis()));
                ps.setLong(2, id);
                if (ps.executeUpdate() == 0) {
                    HttpUtil.json(ex, 404, HttpUtil.error("内容不存在"));
                    return;
                }
            } catch (Exception e) {
                HttpUtil.json(ex, 500, HttpUtil.error("下架失败: " + e.getMessage()));
                return;
            }
        } else {
            Map<String, Object> m = rawMemory(id);
            if (m == null) {
                HttpUtil.json(ex, 404, HttpUtil.error("内容不存在"));
                return;
            }
            m.put("status", "offline");
            m.put("version", ((int) m.getOrDefault("version", 1)) + 1);
            m.put("updatedAt", now());
        }
        HttpUtil.json(ex, 200, Map.of("ok", true, "id", id, "status", "offline"));
    }

    private static String strField(Map<String, Object> req, Map<String, Object> old, String jsonKey, String dbKey) {
        if (req.containsKey(jsonKey)) return Json.string(req, jsonKey, "");
        Object v = old.get(jsonKey);
        if (v == null) v = old.get(dbKey);
        return v == null ? "" : String.valueOf(v);
    }

    private static double numField(Map<String, Object> req, Map<String, Object> old, String jsonKey, String dbKey) {
        if (req.containsKey(jsonKey)) return num(req, jsonKey, 0);
        Object v = old.get(jsonKey);
        if (v == null) v = old.get(dbKey);
        return v instanceof Number n ? n.doubleValue() : 0;
    }

    private static double num(Map<String, Object> m, String key, double def) {
        Object v = m.get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v == null) return def;
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (Exception e) { return def; }
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String safeUrl(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty() || s.startsWith("/media/") || s.startsWith("http://") || s.startsWith("https://")) return s;
        return null;
    }

    private static String now() {
        return new Timestamp(System.currentTimeMillis()).toString().substring(0, 19);
    }

    private static Map<String, Object> rawMysql(long id) {
        try (Connection c = DB.connection(); PreparedStatement ps = c.prepareStatement("SELECT * FROM edu_content WHERE id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? row(rs) : null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, Object> rawMemory(long id) {
        for (Map<String, Object> m : MEMORY) {
            if (((Number) m.get("id")).longValue() == id) return m;
        }
        return null;
    }

    private static Map<String, Object> row(ResultSet rs) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("kind", rs.getString("kind"));
        m.put("title", rs.getString("title"));
        m.put("summary", nullToEmpty(rs.getString("summary")));
        m.put("body", nullToEmpty(rs.getString("body")));
        m.put("coverUrl", nullToEmpty(rs.getString("cover_url")));
        m.put("mediaUrl", nullToEmpty(rs.getString("media_url")));
        m.put("durationLabel", nullToEmpty(rs.getString("duration_label")));
        m.put("durationSec", rs.getInt("duration_sec"));
        m.put("author", nullToEmpty(rs.getString("author")));
        m.put("source", nullToEmpty(rs.getString("source")));
        Object doctor = rs.getObject("reviewer_doctor_id");
        m.put("reviewerDoctorId", doctor == null ? null : doctor);
        Timestamp reviewed = rs.getTimestamp("reviewed_at");
        m.put("reviewedAt", reviewed == null ? "" : reviewed.toString().substring(0, 19));
        m.put("disclaimer", nullToEmpty(rs.getString("disclaimer")));
        m.put("tags", nullToEmpty(rs.getString("tags")));
        m.put("views", rs.getLong("views"));
        m.put("sortOrder", rs.getInt("sort_order"));
        m.put("status", rs.getString("status"));
        m.put("version", rs.getInt("version"));
        Timestamp u = rs.getTimestamp("updated_at");
        m.put("updatedAt", u == null ? "" : u.toString().substring(0, 19));
        return m;
    }

    private static String nullToEmpty(String s) { return s == null ? "" : s; }
}
