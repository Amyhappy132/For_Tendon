package com.tendonai.backend;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** JDBC 连接与建表脚本执行。 */
public final class DB {
    private static String url;
    private static String user;
    private static String password;
    private static volatile boolean available;

    private DB() {}

    public static void configure(Config c) {
        url = c.get("db.url", "jdbc:mysql://127.0.0.1:3306/tendonai?serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true");
        user = c.get("db.user", "root");
        password = c.get("db.password", "");
        available = false;
        if ("mysql".equals(c.get("auth.store", "mysql"))) {
            try {
                Class.forName("com.mysql.cj.jdbc.Driver");
                try (Connection ignored = connection()) {
                    available = true;
                }
            } catch (Exception e) {
                System.err.println("[warn] MySQL 不可用: " + e.getMessage());
                System.err.println("[warn] 登录接口将返回 503；可改用 config.demo.properties 启动演示模式。");
            }
        }
    }

    public static boolean available() { return available; }

    public static Connection connection() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    /** 按顺序执行 sql 目录中的脚本，忽略重复建表错误由 IF NOT EXISTS 处理。 */
    public static void initSchema(Path sqlDir, boolean auto) {
        if (!auto || !available) return;
        List<Path> files = new ArrayList<>();
        files.add(sqlDir.resolve("tendonai_schema.sql"));
        files.add(sqlDir.resolve("backend_auth.sql"));
        files.add(sqlDir.resolve("consult.sql"));
        files.add(sqlDir.resolve("lan_sync.sql"));
        files.add(sqlDir.resolve("edu_content.sql"));
        files.add(sqlDir.resolve("motion_feature.sql"));
        for (Path f : files) {
            if (!Files.isRegularFile(f)) {
                System.err.println("[warn] 缺少脚本: " + f);
                continue;
            }
            try {
                String sql = Files.readString(f, StandardCharsets.UTF_8);
                int count = 0;
                try (Connection c = connection(); Statement st = c.createStatement()) {
                    for (String statement : split(sql)) {
                        st.execute(statement);
                        count++;
                    }
                }
                System.out.println("[db] 已执行 " + f.getFileName() + " (" + count + " 条语句)");
            } catch (Exception e) {
                System.err.println("[warn] 执行 " + f.getFileName() + " 失败: " + e.getMessage());
            }
        }
    }

    /** 按分号切分，跳过 -- 注释，忽略字符串内的分号。 */
    static List<String> split(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inString = false;
        boolean inLineComment = false;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
            if (inLineComment) {
                if (ch == '\n') { inLineComment = false; cur.append('\n'); }
                continue;
            }
            if (!inString && ch == '-' && next == '-') { inLineComment = true; i++; continue; }
            if (ch == '\'') { inString = !inString; cur.append(ch); continue; }
            if (ch == ';' && !inString) {
                if (!cur.toString().trim().isEmpty()) out.add(cur.toString().trim());
                cur.setLength(0);
                continue;
            }
            cur.append(ch);
        }
        if (!cur.toString().trim().isEmpty()) out.add(cur.toString().trim());
        return out;
    }
}
