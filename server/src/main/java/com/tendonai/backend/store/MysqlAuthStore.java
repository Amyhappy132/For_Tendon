package com.tendonai.backend.store;

import com.tendonai.backend.DB;
import com.tendonai.backend.Password;
import com.tendonai.backend.Principal;
import com.tendonai.backend.Profile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** MySQL 登录与授权实现，直接复用 TendonAI 的表结构。 */
public final class MysqlAuthStore implements AuthStore {
    private static final String SCOPE = "wrist_frame,consult_message";
    private static final String POLICY = "data-upload-v1";

    @Override
    public Result adminLogin(String username, String password, String ip) {
        Connection c = null;
        try {
            c = DB.connection();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id,username,password_hash,display_name,role,status FROM admin_user WHERE username=?")) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return fail(c, username, "ADMIN", ip, "NO_ACCOUNT");
                    if (rs.getInt("status") != 1) return fail(c, username, "ADMIN", ip, "DISABLED");
                    if (!Password.verify(password, rs.getString("password_hash"))) {
                        return fail(c, username, "ADMIN", ip, "BAD_PASSWORD");
                    }
                    long id = rs.getLong("id");
                    String name = rs.getString("display_name");
                    String role = rs.getString("role");
                    try (PreparedStatement up = c.prepareStatement(
                            "UPDATE admin_user SET last_login_at=CURRENT_TIMESTAMP(3) WHERE id=?")) {
                        up.setLong(1, id);
                        up.executeUpdate();
                    }
                    audit(c, username, "ADMIN", ip, true, null);
                    return Result.ok(new Principal(id, username, name, "ADMIN", role, null));
                }
            }
        } catch (SQLException e) {
            return Result.fail("DB_ERROR:" + e.getMessage());
        } finally {
            close(c);
        }
    }

    @Override
    public Result appLogin(String account, String password, boolean consent, String version, String ip) {
        Connection c = null;
        try {
            c = DB.connection();
            String sql = "SELECT cr.password_hash,cr.user_id,u.display_name,u.status "
                    + "FROM app_credential cr JOIN app_user u ON u.id=cr.user_id WHERE cr.account=?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, account);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return fail(c, account, "APP", ip, "NO_ACCOUNT");
                    if (rs.getInt("status") != 1) return fail(c, account, "APP", ip, "DISABLED");
                    if (!Password.verify(password, rs.getString("password_hash"))) {
                        return fail(c, account, "APP", ip, "BAD_PASSWORD");
                    }
                    if (!consent) return fail(c, account, "APP", ip, "NO_CONSENT");
                    long userId = rs.getLong("user_id");
                    String name = rs.getString("display_name");
                    String ver = version == null || version.isBlank() ? POLICY : version;
                    insertConsent(c, userId, ver, 1, "app_login", ip);
                    audit(c, account, "APP", ip, true, null);
                    return Result.ok(new Principal(userId, account, name, "APP", "PATIENT", ver));
                }
            }
        } catch (SQLException e) {
            return Result.fail("DB_ERROR:" + e.getMessage());
        } finally {
            close(c);
        }
    }

    @Override
    public Result appRegister(String account, String password, String displayName, boolean consent,
                              String version, String ip) {
        Connection c = null;
        try {
            c = DB.connection();
            c.setAutoCommit(false);
            try (PreparedStatement check = c.prepareStatement(
                    "SELECT 1 FROM app_credential WHERE account=?")) {
                check.setString(1, account);
                try (ResultSet rs = check.executeQuery()) {
                    if (rs.next()) {
                        c.rollback();
                        return fail(c, account, "APP", ip, "ACCOUNT_EXISTS");
                    }
                }
            }
            String openId = sha256(account);
            long userId;
            try (PreparedStatement ins = c.prepareStatement(
                    "INSERT INTO app_user(open_id,display_name,status) VALUES(?,?,1)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ins.setString(1, openId);
                ins.setString(2, displayName == null || displayName.isBlank() ? account : displayName);
                ins.executeUpdate();
                try (ResultSet keys = ins.getGeneratedKeys()) {
                    if (!keys.next()) throw new SQLException("无法获取 user_id");
                    userId = keys.getLong(1);
                }
            }
            try (PreparedStatement ins = c.prepareStatement(
                    "INSERT INTO app_credential(account,password_hash,user_id) VALUES(?,?,?)")) {
                ins.setString(1, account);
                ins.setString(2, Password.hash(password));
                ins.setLong(3, userId);
                ins.executeUpdate();
            }
            String ver = version == null || version.isBlank() ? POLICY : version;
            if (consent) insertConsent(c, userId, ver, 1, "app_login", ip);
            c.commit();
            audit(c, account, "APP", ip, true, null);
            return Result.ok(new Principal(userId, account,
                    displayName == null || displayName.isBlank() ? account : displayName,
                    "APP", "PATIENT", consent ? ver : null));
        } catch (SQLException e) {
            try {
                if (c != null) c.rollback();
            } catch (SQLException ignored) {}
            return Result.fail("DB_ERROR:" + e.getMessage());
        } finally {
            close(c);
        }
    }

    @Override
    public void revokeConsent(Principal p, String ip) {
        try (Connection c = DB.connection()) {
            insertConsent(c, p.id(), p.consentVersion() == null ? POLICY : p.consentVersion(),
                    0, "app_revoke", ip);
        } catch (SQLException e) {
            System.err.println("[warn] 记录撤回授权失败: " + e.getMessage());
        }
    }

    @Override
    public Profile loadProfile(Principal p) {
        try (Connection c = DB.connection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT u.display_name,up.gender,up.age,up.height_cm,up.weight_kg,"
                             + "up.dominant_hand,up.updated_at "
                             + "FROM app_user u LEFT JOIN user_profile up ON up.user_id=u.id WHERE u.id=?")) {
            ps.setLong(1, p.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new Profile(rs.getString("display_name"),
                        rs.getInt("gender"), rs.getInt("age"), rs.getInt("height_cm"),
                        rs.getInt("weight_kg"), rs.getInt("dominant_hand"),
                        rs.getString("updated_at"));
            }
        } catch (SQLException e) {
            System.err.println("[warn] 读取用户资料失败: " + e.getMessage());
            return null;
        }
    }

    @Override
    public String saveProfile(Principal p, Profile profile) {
        Connection c = null;
        try {
            c = DB.connection();
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE app_user SET display_name=? WHERE id=?")) {
                ps.setString(1, profile.name());
                ps.setLong(2, p.id());
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO user_profile(user_id,gender,age,height_cm,weight_kg,dominant_hand) "
                            + "VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE gender=VALUES(gender),"
                            + "age=VALUES(age),height_cm=VALUES(height_cm),weight_kg=VALUES(weight_kg),"
                            + "dominant_hand=VALUES(dominant_hand),updated_at=CURRENT_TIMESTAMP(3)")) {
                ps.setLong(1, p.id());
                ps.setInt(2, profile.gender());
                ps.setInt(3, profile.age());
                ps.setInt(4, profile.heightCm());
                ps.setInt(5, profile.weightKg());
                ps.setInt(6, profile.dominantHand());
                ps.executeUpdate();
            }
            c.commit();
            return null;
        } catch (SQLException e) {
            try {
                if (c != null) c.rollback();
            } catch (SQLException ignored) {}
            return "DB_ERROR:" + e.getMessage();
        } finally {
            close(c);
        }
    }

    @Override
    public void bootstrap(String username, String password, String displayName) {
        try (Connection c = DB.connection()) {
            int count;
            try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM admin_user");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                count = rs.getInt(1);
            }
            if (count > 0) return;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO admin_user(username,password_hash,display_name,role,status) "
                            + "VALUES(?,?,?,'ADMIN',1)")) {
                ps.setString(1, username);
                ps.setString(2, Password.hash(password));
                ps.setString(3, displayName);
                ps.executeUpdate();
            }
            System.out.println("[db] 已创建默认管理员: " + username);
        } catch (SQLException e) {
            System.err.println("[warn] 初始化管理员失败: " + e.getMessage());
        }
    }

    @Override
    public void bootstrapDoctor(String username, String password, String displayName,
                                String department, String title, String specialty, String intro) {
        try (Connection c = DB.connection()) {
            long id = 0;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id FROM admin_user WHERE username = ?")) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) id = rs.getLong(1);
                }
            }
            if (id == 0) {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO admin_user(username,password_hash,display_name,role,status) "
                                + "VALUES(?,?,?,'DOCTOR',1)", Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, username);
                    ps.setString(2, Password.hash(password));
                    ps.setString(3, displayName);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) return;
                        id = keys.getLong(1);
                    }
                }
                System.out.println("[db] 已创建演示医生: " + username + " / " + password);
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO doctor_profile(admin_id,department,title,specialty,intro) "
                            + "VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE "
                            + "department = IFNULL(NULLIF(department,''), VALUES(department)), "
                            + "title = IFNULL(NULLIF(title,''), VALUES(title)), "
                            + "specialty = IFNULL(NULLIF(specialty,''), VALUES(specialty)), "
                            + "intro = IFNULL(NULLIF(intro,''), VALUES(intro))")) {
                ps.setLong(1, id);
                ps.setString(2, department);
                ps.setString(3, title);
                ps.setString(4, specialty);
                ps.setString(5, intro);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            System.err.println("[warn] 初始化演示医生失败: " + e.getMessage());
        }
    }

    private static void insertConsent(Connection c, long userId, String version,
                                      int action, String source, String ip) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO consent_record(user_id,consent_version,scope,action,source,client_ip) "
                        + "VALUES(?,?,?,?,?,?)")) {
            ps.setLong(1, userId);
            ps.setString(2, version);
            ps.setString(3, SCOPE);
            ps.setInt(4, action);
            ps.setString(5, source);
            ps.setString(6, ip);
            ps.executeUpdate();
        }
    }

    private static void audit(Connection c, String principal, String type,
                              String ip, boolean success, String reason) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO login_audit(principal,user_type,client_ip,success,reason) VALUES(?,?,?,?,?)")) {
            ps.setString(1, principal);
            ps.setString(2, type);
            ps.setString(3, ip);
            ps.setInt(4, success ? 1 : 0);
            ps.setString(5, reason);
            ps.executeUpdate();
        }
    }

    private static Result fail(Connection c, String principal, String type,
                               String ip, String reason) throws SQLException {
        audit(c, principal, type, ip, false, reason);
        return Result.fail(reason);
    }

    private static String sha256(String s) throws SQLException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder(64);
            for (byte x : digest) b.append(String.format("%02x", x));
            return b.toString();
        } catch (Exception e) {
            throw new SQLException("open_id 生成失败", e);
        }
    }

    private static void close(Connection c) {
        if (c == null) return;
        try {
            c.setAutoCommit(true);
        } catch (SQLException ignored) {}
        try {
            c.close();
        } catch (SQLException ignored) {}
    }
}
