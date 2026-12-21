package com.tendonai.backend;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tendonai.backend.store.AuthStore;
import com.tendonai.backend.store.MemoryAuthStore;
import com.tendonai.backend.store.MysqlAuthStore;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/** TendonAI 登录后端：登录授权 API + 两张登录后才可访问的看板。 */
public final class Main {
    private static AuthStore store;
    private static Sessions sessions;
    private static Path webDir;
    private static String policy = "data-upload-v1";
    private static final Throttle THROTTLE = new Throttle();

    public static void main(String[] args) throws Exception {
        String configPath = args.length > 0 ? args[0] : "config.properties";
        Config config = new Config(configPath);
        Path base = config.baseDir();

        boolean memory = "memory".equals(config.get("auth.store", "mysql"));
        DB.configure(config);
        Ai.configure(config);
        DB.initSchema(base.resolve("sql"), config.getBool("db.autoInit", true));

        store = memory ? new MemoryAuthStore() : new MysqlAuthStore();
        store.bootstrap(config.get("bootstrap.admin.username", "admin"),
                config.get("bootstrap.admin.password", "admin123"),
                config.get("bootstrap.admin.display", "系统管理员"));
        seedDoctors();
        sessions = new Sessions(config.getInt("session.ttlMinutes", 720));
        EduContent.seedMemory();
        webDir = base.resolve("web");
        // 默认不放开跨域；需要跨域时在 config.properties 的 cors.allowedOrigin 里列白名单
        HttpUtil.setCors(config.get("cors.allowedOrigin", ""));

        int port = config.getInt("server.port", 8080);
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", Main::handle);
        // HttpServer 自己的 dispatcher 是守护线程，线程池又是懒创建；
        // 不预热的话 main 一返回 JVM 就退出（表现为启动日志打完立刻结束）。
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                Math.max(4, Runtime.getRuntime().availableProcessors()),
                Math.max(4, Runtime.getRuntime().availableProcessors()),
                0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>());
        pool.prestartAllCoreThreads();
        server.setExecutor(pool);
        server.start();
        System.out.println("TendonAI backend started: http://localhost:" + port);
        boolean zh = stdoutCanShowHan();
        if (zh) {
            System.out.println("  登录页   http://localhost:" + port + "/login");
            System.out.println("  医生端   http://localhost:" + port + "/doctor");
            System.out.println("  运营端   http://localhost:" + port + "/operation");
            System.out.println("  存储模式 " + (memory ? "memory(演示)" : "mysql")
                    + "，数据库 " + (DB.available() ? "可用" : "不可用"));
            System.out.println("  演示医生 doctor / doctor123（另有 doctor2、doctor3）");
            System.out.println("  AI      " + Ai.label() + (Ai.configured() ? " 已配置（/api/ai/chat 走远端模型）" : " 未配置（App 回落本地导诊）"));
        } else {
            // 控制台代码页（如 437/1252）无法编码汉字，System.out 会把每个汉字替换成 '?'，
            // 与其打出一排问号，不如退回英文，保证信息可读。
            System.out.println("  Login     http://localhost:" + port + "/login");
            System.out.println("  Doctor    http://localhost:" + port + "/doctor");
            System.out.println("  Operation http://localhost:" + port + "/operation");
            System.out.println("  Store     " + (memory ? "memory(demo)" : "mysql")
                    + ", database " + (DB.available() ? "ok" : "unavailable"));
            System.out.println("  Demo doctor: doctor / doctor123 (also doctor2, doctor3)");
            System.out.println("  AI      " + Ai.label() + (Ai.configured() ? " configured (/api/ai/chat online)" : " not configured (app falls back to local agent)"));
        }
    }

    /** 首次启动的演示医生：账号已存在就跳过，不会覆盖改过的资料。 */
    private static void seedDoctors() {
        store.bootstrapDoctor("doctor", "doctor123", "李明远", "康复医学科", "主治医师",
                "腱鞘炎保守治疗、腕关节功能康复", "每周一至周五在线，擅长作业治疗与支具方案");
        store.bootstrapDoctor("doctor2", "doctor123", "陈静", "手外科", "副主任医师",
                "腕管综合征、狭窄性腱鞘炎微创治疗", "周三、周五在线，主要处理需要手术评估的病例");
        store.bootstrapDoctor("doctor3", "doctor123", "王珂", "中医科", "医师",
                "针灸、推拿与中药外敷", "擅长保守理疗与疼痛管理");
        // MySQL 模式下 app_user 原本是空的，App 登录会直接卡在「账号不存在」；
        // appRegister 自带「已存在」判定，重复调用是幂等的。
        AuthStore.Result demo = store.appRegister("patient@tendonai.cn", "123456",
                "演示患者", true, policy, "127.0.0.1");
        if (demo.ok()) System.out.println("[db] 已创建演示患者: patient@tendonai.cn / 123456");
    }

    /** 当前控制台能否真正显示汉字：看 System.out 实际使用的字符集能否编码中文。 */
    private static boolean stdoutCanShowHan() {
        String name = System.getProperty("sun.stdout.encoding");
        if (name == null) name = System.getProperty("native.encoding");
        if (name == null) name = System.getProperty("file.encoding", "UTF-8");
        try {
            return java.nio.charset.Charset.forName(name).newEncoder().canEncode("登录页");
        } catch (Exception e) {
            return false;
        }
    }

    private static void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if ("OPTIONS".equals(method)) {
                HttpUtil.cors(ex);
                ex.sendResponseHeaders(204, -1);
                ex.close();
                return;
            }
            if (path.equals("/health")) {
                HttpUtil.json(ex, 200, Map.of("ok", true, "db", DB.available(),
                        "store", store instanceof MysqlAuthStore ? "mysql" : "memory"));
                return;
            }
            if (path.startsWith("/api/")) {
                api(ex, path, method);
                return;
            }
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                HttpUtil.json(ex, 405, HttpUtil.error("METHOD_NOT_ALLOWED"));
                return;
            }
            page(ex, path);
        } catch (Exception e) {
            System.err.println("[error] " + e);
            try {
                HttpUtil.json(ex, 500, HttpUtil.error("服务器内部错误"));
            } catch (IOException ignored) {}
        } finally {
            ex.close();
        }
    }

    private static void api(HttpExchange ex, String path, String method) throws IOException {
        boolean eduWrite = path.startsWith("/api/edu/")
                && ("PUT".equals(method) || "DELETE".equals(method));
        if (!"POST".equals(method) && !"GET".equals(method) && !eduWrite) {
            HttpUtil.json(ex, 405, HttpUtil.error("METHOD_NOT_ALLOWED"));
            return;
        }
        Map<String, Object> req = new LinkedHashMap<>();
        if ("POST".equals(method) || "PUT".equals(method)) {
            try {
                String body = HttpUtil.body(ex);
                if (!body.isBlank()) req = Json.asObject(Json.parse(body));
            } catch (Exception e) {
                HttpUtil.json(ex, 400, HttpUtil.error("请求不是合法 JSON"));
                return;
            }
        }

        if (path.startsWith("/api/edu/")) {
            EduContent.handle(ex, path, method, req);
            return;
        }
        if (path.equals("/api/doctors")) {
            doctors(ex);
            return;
        }
        if (path.startsWith("/api/consult/")) {
            consultApi(ex, path, method, req);
            return;
        }
        if (path.startsWith("/api/doctor/")) {
            doctorChatApi(ex, path, method, req);
            return;
        }
        // 安卓局域网同步（LanClient / DeviceReporter）走同一套后端，
        // 不再需要另起一个桌面主机进程。
        if (path.startsWith("/api/patients/") || path.startsWith("/api/sessions")
                || path.startsWith("/api/records:batch") || path.startsWith("/api/alerts")
                || path.startsWith("/api/motion/") || path.startsWith("/api/device/")
                || path.startsWith("/api/ai/")) {
            LanApi.handle(ex, path, method, req);
            return;
        }

        switch (path) {
            case "/api/auth/login" -> adminLogin(ex, req);
            case "/api/auth/app-login" -> appLogin(ex, req);
            case "/api/auth/register" -> appRegister(ex, req);
            case "/api/auth/logout" -> logout(ex);
            case "/api/auth/me" -> me(ex);
            case "/api/auth/consent/revoke" -> revoke(ex);
            case "/api/user/profile" -> profileApi(ex, req, method);
            case "/api/dashboard/doctor" -> dashboard(ex, true);
            case "/api/dashboard/operation" -> dashboard(ex, false);
            default -> HttpUtil.json(ex, 404, HttpUtil.error("NO_SUCH_API"));
        }
    }

    private static void adminLogin(HttpExchange ex, Map<String, Object> req) throws IOException {
        String username = Json.string(req, "username", "").trim();
        String password = Json.string(req, "password", "");
        String ip = HttpUtil.ip(ex);
        if (username.isEmpty() || password.isEmpty()) {
            HttpUtil.json(ex, 400, HttpUtil.error("账号和密码不能为空"));
            return;
        }
        String locked = THROTTLE.lock(ip);
        if (locked != null) {
            HttpUtil.json(ex, 429, HttpUtil.error(locked));
            return;
        }
        AuthStore.Result r = store.adminLogin(username, password, ip);
        if (!r.ok()) {
            // LAN 配对登录：安卓 LanClient 也用 /api/auth/login + username/password，
            // 但它没有 consent 字段；配对成功后视为已同意上传（start.bat 日志会提示）。
            // 管理员/医生账号仍优先走上面的分支，不受影响。
            AuthStore.Result app = store.appLogin(username, password, true, policy, ip);
            if (app.ok()) {
                THROTTLE.clear(ip);
                issue(ex, app.principal());
                return;
            }
            THROTTLE.fail(ip);
            HttpUtil.json(ex, 401, HttpUtil.error(reason(r.reason())));
            return;
        }
        THROTTLE.clear(ip);
        issue(ex, r.principal());
    }

    private static void appLogin(HttpExchange ex, Map<String, Object> req) throws IOException {
        String account = Json.string(req, "account", "").trim();
        String password = Json.string(req, "password", "");
        boolean consent = Json.bool(req, "consent");
        String ip = HttpUtil.ip(ex);
        if (account.isEmpty() || password.isEmpty()) {
            HttpUtil.json(ex, 400, HttpUtil.error("账号和密码不能为空"));
            return;
        }
        AuthStore.Result r = store.appLogin(account, password, consent, policy, ip);
        if (!r.ok()) {
            HttpUtil.json(ex, consent ? 401 : 403, HttpUtil.error(reason(r.reason())));
            return;
        }
        issue(ex, r.principal());
    }

    private static void appRegister(HttpExchange ex, Map<String, Object> req) throws IOException {
        String account = Json.string(req, "account", "").trim();
        // LanClient 用 username 字段注册；网页端仍用 account。
        boolean lanPair = account.isEmpty();
        if (lanPair) account = Json.string(req, "username", "").trim();
        String password = Json.string(req, "password", "");
        String name = Json.string(req, "displayName", "");
        if (name.isEmpty()) name = Json.string(req, "name", "患者");
        boolean consent = Json.bool(req, "consent") || lanPair;
        String ip = HttpUtil.ip(ex);
        if (account.isEmpty() || password.length() < 6) {
            HttpUtil.json(ex, 400, HttpUtil.error("账号不能为空，密码至少 6 位"));
            return;
        }
        if (!consent) {
            HttpUtil.json(ex, 403, HttpUtil.error("必须同意数据上传说明才能注册"));
            return;
        }
        AuthStore.Result r = store.appRegister(account, password, name, true, policy, ip);
        if (!r.ok()) {
            HttpUtil.json(ex, 409, HttpUtil.error(reason(r.reason())));
            return;
        }
        issue(ex, r.principal());
    }

    private static void issue(HttpExchange ex, Principal p) throws IOException {
        String token = sessions.create(p);
        String cookieAttrs = "; Path=/; HttpOnly; SameSite=Lax; Max-Age=" + (720 * 60);
        ex.getResponseHeaders().add("Set-Cookie", HttpUtil.COOKIE + "=" + token + cookieAttrs);
        // 安卓 LanClient 从 wg_session 这个 Cookie 里取令牌；两个 Cookie 指向同一个会话。
        ex.getResponseHeaders().add("Set-Cookie", "wg_session=" + token + cookieAttrs);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        data.put("token", token);
        data.put("session_id", token);
        data.put("userId", p.id());
        data.put("account", p.account());
        data.put("name", p.name());
        data.put("role", p.role());
        data.put("consentVersion", p.consentVersion());
        HttpUtil.json(ex, 200, data);
    }

    private static void logout(HttpExchange ex) throws IOException {
        sessions.invalidate(HttpUtil.cookie(ex, HttpUtil.COOKIE));
        ex.getResponseHeaders().add("Set-Cookie", HttpUtil.COOKIE + "=; Path=/; HttpOnly; Max-Age=0");
        ex.getResponseHeaders().add("Set-Cookie", "wg_session=; Path=/; HttpOnly; Max-Age=0");
        HttpUtil.json(ex, 200, Map.of("ok", true));
    }

    private static void me(HttpExchange ex) throws IOException {
        Principal p = current(ex);
        if (p == null) {
            HttpUtil.json(ex, 401, HttpUtil.error("未登录"));
            return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("userId", p.id());
        m.put("account", p.account());
        String name = p.name();
        if ("APP".equals(p.userType())) {
            // 会话里的姓名是登录瞬间的快照，资料页改过名后要读最新的
            Profile pr = store.loadProfile(p);
            if (pr != null && pr.name() != null && !pr.name().isEmpty()) name = pr.name();
        }
        m.put("name", name);
        m.put("role", p.role());
        m.put("userType", p.userType());
        m.put("consentVersion", p.consentVersion());
        HttpUtil.json(ex, 200, m);
    }

    private static void revoke(HttpExchange ex) throws IOException {
        Principal p = current(ex);
        if (p == null || !"APP".equals(p.userType())) {
            HttpUtil.json(ex, 401, HttpUtil.error("需要 App 登录态"));
            return;
        }
        store.revokeConsent(p, HttpUtil.ip(ex));
        HttpUtil.json(ex, 200, Map.of("ok", true, "revoked", true));
    }

    /**
     * 用户资料：GET 拉取、POST 覆盖保存。
     * 只对 App 患者账号开放——医生/管理员没有「自己的健康档案」，
     * 也不允许拿患者 token 去写别人的资料（user_id 只取自会话）。
     */
    private static void profileApi(HttpExchange ex, Map<String, Object> req, String method)
            throws IOException {
        Principal p = current(ex);
        if (p == null) {
            HttpUtil.json(ex, 401, HttpUtil.error("未登录"));
            return;
        }
        if (!"APP".equals(p.userType())) {
            HttpUtil.json(ex, 403, HttpUtil.error("只有 App 患者账号可以维护个人资料"));
            return;
        }
        if ("GET".equals(method)) {
            Profile pr = store.loadProfile(p);
            if (pr == null) {
                HttpUtil.json(ex, 404, HttpUtil.error("账号不存在"));
                return;
            }
            HttpUtil.json(ex, 200, profileJson(p, pr));
            return;
        }

        Profile input;
        try {
            input = Profile.from(req, p.name());
        } catch (IllegalArgumentException e) {
            HttpUtil.json(ex, 400, HttpUtil.error(e.getMessage()));
            return;
        }
        String invalid = Profile.validate(input);
        if (invalid != null) {
            HttpUtil.json(ex, 400, HttpUtil.error(invalid));
            return;
        }
        String fail = store.saveProfile(p, input);
        if (fail != null) {
            HttpUtil.json(ex, 500, HttpUtil.error(reason(fail)));
            return;
        }
        Profile saved = store.loadProfile(p);
        HttpUtil.json(ex, 200, profileJson(p, saved == null ? input : saved));
    }

    private static Map<String, Object> profileJson(Principal p, Profile pr) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("userId", p.id());
        m.put("account", p.account());
        m.put("consentVersion", p.consentVersion());
        m.putAll(pr.toMap());
        return m;
    }

    private static void dashboard(HttpExchange ex, boolean doctor) throws IOException {
        Principal p = current(ex);
        if (p == null) {
            HttpUtil.json(ex, 401, HttpUtil.error("未登录"));
            return;
        }
        if (doctor ? !p.canViewDoctor() : !p.canViewOperation()) {
            HttpUtil.json(ex, 403, HttpUtil.error("当前角色无权访问该看板"));
            return;
        }
        if (doctor) {
            String name = null, title = null;
            if ("DOCTOR".equals(p.role())) {
                name = p.name();
                for (Map<String, Object> d : Chat.doctors()) {
                    if (d.get("id") instanceof Number n && n.longValue() == p.id()) {
                        title = String.valueOf(d.getOrDefault("title", ""));
                        break;
                    }
                }
            }
            HttpUtil.json(ex, 200, DashboardData.doctor(name, title));
            return;
        }
        HttpUtil.json(ex, 200, DashboardData.operation());
    }

    // ============================================================
    // 医患咨询：App 选医生提问，医生端网页收件箱回复
    // ============================================================

    /** 可选医生列表：App 登录后拉这个列表弹选择框。 */
    private static void doctors(HttpExchange ex) throws IOException {
        Principal p = current(ex);
        if (p == null) {
            HttpUtil.json(ex, 401, HttpUtil.error("未登录"));
            return;
        }
        HttpUtil.json(ex, 200, Map.of("ok", true, "doctors", Chat.doctors()));
    }

    /** 患者侧：我的会话线 + 收发消息。 */
    private static void consultApi(HttpExchange ex, String path, String method,
                                   Map<String, Object> req) throws IOException {
        Principal p = current(ex);
        if (p == null) {
            HttpUtil.json(ex, 401, HttpUtil.error("未登录"));
            return;
        }
        if (!"APP".equals(p.userType())) {
            HttpUtil.json(ex, 403, HttpUtil.error("只有 App 患者账号可以发起咨询"));
            return;
        }
        switch (path) {
            case "/api/consult/threads" -> {
                if ("GET".equals(method)) {
                    HttpUtil.json(ex, 200, Map.of("ok", true,
                            "threads", Chat.threadsForPatient(p.id())));
                    return;
                }
                long doctorId = longOf(req, "doctorId", 0);
                if (doctorId <= 0) {
                    HttpUtil.json(ex, 400, HttpUtil.error("请选择一个医生"));
                    return;
                }
                Map<String, Object> thread = Chat.openThread(p, doctorId);
                if (thread == null) {
                    HttpUtil.json(ex, 404, HttpUtil.error("医生不存在或已停诊"));
                    return;
                }
                HttpUtil.json(ex, 200, Map.of("ok", true, "thread", thread));
            }
            case "/api/consult/messages" -> {
                long threadId = "GET".equals(method)
                        ? queryLong(ex, "threadId", 0) : longOf(req, "threadId", 0);
                if (threadId <= 0) {
                    HttpUtil.json(ex, 400, HttpUtil.error("缺少 threadId"));
                    return;
                }
                if (!Chat.patientOwns(p, threadId)) {
                    HttpUtil.json(ex, 403, HttpUtil.error("无权访问该会话"));
                    return;
                }
                if ("GET".equals(method)) {
                    long since = queryLong(ex, "sinceId", 0);
                    HttpUtil.json(ex, 200, Map.of("ok", true, "messages",
                            Chat.messages(threadId, since, Chat.PATIENT)));
                    return;
                }
                Map<String, Object> msg = Chat.post(threadId, Chat.PATIENT, p.id(),
                        Json.string(req, "body", ""));
                if (msg == null) {
                    HttpUtil.json(ex, 400, HttpUtil.error("消息不能为空"));
                    return;
                }
                HttpUtil.json(ex, 200, Map.of("ok", true, "message", msg));
            }
            default -> HttpUtil.json(ex, 404, HttpUtil.error("NO_SUCH_API"));
        }
    }

    /** 医生侧：收件箱、会话消息、回复。管理员可看全部医生的会话。 */
    private static void doctorChatApi(HttpExchange ex, String path, String method,
                                      Map<String, Object> req) throws IOException {
        Principal p = current(ex);
        if (p == null) {
            HttpUtil.json(ex, 401, HttpUtil.error("未登录"));
            return;
        }
        if (!p.canViewDoctor()) {
            HttpUtil.json(ex, 403, HttpUtil.error("需要医生或管理员身份"));
            return;
        }
        boolean all = "ADMIN".equals(p.role());
        switch (path) {
            case "/api/doctor/threads" -> HttpUtil.json(ex, 200, Map.of("ok", true,
                    "threads", Chat.threadsForDoctor(p.id(), all)));
            case "/api/doctor/messages" -> {
                long threadId = "GET".equals(method)
                        ? queryLong(ex, "threadId", 0) : longOf(req, "threadId", 0);
                if (threadId <= 0) {
                    HttpUtil.json(ex, 400, HttpUtil.error("缺少 threadId"));
                    return;
                }
                if (!Chat.doctorCanView(p, threadId)) {
                    HttpUtil.json(ex, 403, HttpUtil.error("这条会话不属于你"));
                    return;
                }
                if ("GET".equals(method)) {
                    long since = queryLong(ex, "sinceId", 0);
                    HttpUtil.json(ex, 200, Map.of("ok", true, "messages",
                            Chat.messages(threadId, since, Chat.DOCTOR)));
                    return;
                }
                Map<String, Object> msg = Chat.post(threadId, Chat.DOCTOR, p.id(),
                        Json.string(req, "body", ""));
                if (msg == null) {
                    HttpUtil.json(ex, 400, HttpUtil.error("回复内容不能为空"));
                    return;
                }
                HttpUtil.json(ex, 200, Map.of("ok", true, "message", msg));
            }
            default -> HttpUtil.json(ex, 404, HttpUtil.error("NO_SUCH_API"));
        }
    }

    private static long longOf(Map<String, Object> req, String key, long def) {
        Object v = req.get(key);
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static long queryLong(HttpExchange ex, String key, long def) {
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty()) return def;
        for (String part : raw.split("&")) {
            int i = part.indexOf('=');
            if (i <= 0 || !part.substring(0, i).equals(key)) continue;
            try {
                return Long.parseLong(java.net.URLDecoder.decode(part.substring(i + 1), "UTF-8"));
            } catch (Exception ignored) {
                return def;
            }
        }
        return def;
    }

    /** 供局域网兼容层按 wg_session Cookie 解析会话使用。 */
    static Principal sessionPrincipal(String token) {
        return token == null || token.isEmpty() ? null : sessions.get(token);
    }

    static Principal current(HttpExchange ex) {
        String token = HttpUtil.cookie(ex, HttpUtil.COOKIE);
        if (token == null || token.isEmpty()) {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (auth != null && auth.startsWith("Bearer ")) token = auth.substring(7).trim();
        }
        return sessions.get(token);
    }

    private static void page(HttpExchange ex, String path) throws IOException {
        String page = switch (path) {
            case "/", "/login", "/login.html" -> "login.html";
            case "/doctor", "/doctor.html" -> "doctor.html";
            case "/operation", "/operation.html" -> "operation.html";
            default -> null;
        };
        if (page != null) {
            if (!page.equals("login.html")) {
                Principal p = current(ex);
                boolean allowed = page.equals("doctor.html")
                        ? p != null && p.canViewDoctor()
                        : p != null && p.canViewOperation();
                if (!allowed) {
                    HttpUtil.redirect(ex, "/login?next=" + path);
                    return;
                }
            }
            HttpUtil.file(ex, webDir, page);
            return;
        }
        if (path.startsWith("/assets/") || path.startsWith("/media/")) {
            HttpUtil.file(ex, webDir, path.substring(1));
            return;
        }
        HttpUtil.html(ex, 404, "<h1>404 Not Found</h1>");
    }

    private static String reason(String code) {
        if (code == null) return "登录失败";
        return switch (code) {
            case "BAD_PASSWORD", "BAD_CREDENTIAL" -> "账号或密码错误";
            case "NO_ACCOUNT" -> "账号不存在";
            case "NO_CONSENT" -> "请先同意数据上传说明";
            case "ACCOUNT_EXISTS" -> "账号已存在";
            case "DISABLED" -> "账号已停用";
            default -> code.startsWith("DB_ERROR") ? "数据库不可用：" + code : code;
        };
    }

    /** 极简登录频率限制：同一 IP 连续失败 5 次后锁定 5 分钟。 */
    private static final class Throttle {
        private final Map<String, Integer> failures = new ConcurrentHashMap<>();
        private final Map<String, Long> lockedUntil = new ConcurrentHashMap<>();

        String lock(String ip) {
            Long until = lockedUntil.get(ip);
            if (until != null) {
                if (System.currentTimeMillis() < until) return "尝试次数过多，请稍后再试（5 分钟）";
                lockedUntil.remove(ip);
                failures.remove(ip);
            }
            return null;
        }

        void fail(String ip) {
            int n = failures.merge(ip, 1, Integer::sum);
            if (n >= 5) {
                lockedUntil.put(ip, System.currentTimeMillis() + 5 * 60_000L);
                failures.remove(ip);
            }
        }

        void clear(String ip) {
            failures.remove(ip);
            lockedUntil.remove(ip);
        }
    }
}
