package com.tendonai.backend.store;

import com.tendonai.backend.Chat;
import com.tendonai.backend.Password;
import com.tendonai.backend.Principal;
import com.tendonai.backend.Profile;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 无数据库演示模式：行为与 MySQL 版一致，但重启后数据清空。
 * 用于本机没有 MySQL 时验证登录、授权和页面权限。
 */
public final class MemoryAuthStore implements AuthStore {
    /** 医生账号预留 id 段，避免和 app_user / admin 的连续 id 撞车。 */
    private static final AtomicLong DOCTOR_ID = new AtomicLong(9000);
    private final AtomicLong ids = new AtomicLong(1);
    private final Map<String, Admin> admins = new LinkedHashMap<>();
    private final Map<String, AppUser> apps = new LinkedHashMap<>();
    private final Map<Long, Profile> profiles = new LinkedHashMap<>();
    private final List<String> consents = new ArrayList<>();

    public MemoryAuthStore() {
        // 便于直接试用 App 登录接口
        apps.put("patient@tendonai.cn",
                new AppUser(ids.getAndIncrement(), "patient@tendonai.cn",
                        Password.hash("123456"), "演示患者"));
    }

    @Override
    public synchronized Result adminLogin(String username, String password, String ip) {
        Admin a = admins.get(username);
        if (a == null || !a.enabled) return Result.fail("BAD_CREDENTIAL");
        if (!Password.verify(password, a.hash)) return Result.fail("BAD_PASSWORD");
        a.lastLogin = System.currentTimeMillis();
        return Result.ok(new Principal(a.id, a.username, a.name, "ADMIN", a.role, null));
    }

    @Override
    public synchronized Result appLogin(String account, String password, boolean consent,
                                        String version, String ip) {
        AppUser u = apps.get(account);
        if (u == null) return Result.fail("NO_ACCOUNT");
        if (!Password.verify(password, u.hash)) return Result.fail("BAD_PASSWORD");
        if (!consent) return Result.fail("NO_CONSENT");
        consents.add(u.id + "|" + version + "|1|" + ip + "|" + System.currentTimeMillis());
        return Result.ok(new Principal(u.id, u.account, u.name, "APP", "PATIENT", version));
    }

    @Override
    public synchronized Result appRegister(String account, String password, String displayName,
                                           boolean consent, String version, String ip) {
        if (apps.containsKey(account)) return Result.fail("ACCOUNT_EXISTS");
        AppUser u = new AppUser(ids.getAndIncrement(), account, Password.hash(password),
                displayName == null || displayName.isBlank() ? account : displayName);
        apps.put(account, u);
        if (consent) {
            consents.add(u.id + "|" + version + "|1|" + ip + "|" + System.currentTimeMillis());
        }
        return Result.ok(new Principal(u.id, u.account, u.name, "APP", "PATIENT",
                consent ? version : null));
    }

    @Override
    public synchronized void revokeConsent(Principal p, String ip) {
        consents.add(p.id() + "|" + p.consentVersion() + "|0|" + ip + "|" + System.currentTimeMillis());
    }

    @Override
    public synchronized Profile loadProfile(Principal p) {
        Profile saved = profiles.get(p.id());
        if (saved != null) return saved;
        AppUser u = byId(p.id());
        return Profile.empty(u != null ? u.name : p.name());
    }

    @Override
    public synchronized String saveProfile(Principal p, Profile profile) {
        AppUser u = byId(p.id());
        if (u == null) return "NO_ACCOUNT";
        u.name = profile.name();
        profiles.put(p.id(), profile.withUpdatedAt(Instant.now().toString()));
        return null;
    }

    @Override
    public synchronized void bootstrap(String username, String password, String displayName) {
        if (!admins.isEmpty()) return;
        admins.put(username, new Admin(ids.getAndIncrement(), username, Password.hash(password),
                displayName, "ADMIN"));
    }

    /**
     * 演示医生：id 从 9001 起，和 Chat 内存模式里预置的医生 id 对齐，
     * 这样演示模式下「App 选的医生」和「网页登录的医生」是同一个人。
     */
    @Override
    public synchronized void bootstrapDoctor(String username, String password, String displayName,
                                             String department, String title,
                                             String specialty, String intro) {
        if (admins.containsKey(username)) return;
        long id = DOCTOR_ID.incrementAndGet();
        admins.put(username, new Admin(id, username, Password.hash(password), displayName, "DOCTOR"));
        Chat.registerDoctor(id, displayName, department, title, specialty, intro);
    }

    public synchronized int consentCount() { return consents.size(); }

    private AppUser byId(long id) {
        for (AppUser u : apps.values()) {
            if (u.id == id) return u;
        }
        return null;
    }

    private static final class Admin {
        final long id;
        final String username;
        final String hash;
        final String name;
        final String role;
        boolean enabled = true;
        long lastLogin;

        Admin(long id, String username, String hash, String name, String role) {
            this.id = id;
            this.username = username;
            this.hash = hash;
            this.name = name;
            this.role = role;
        }
    }

    private static final class AppUser {
        final long id;
        final String account;
        final String hash;
        String name;

        AppUser(long id, String account, String hash, String name) {
            this.id = id;
            this.account = account;
            this.hash = hash;
            this.name = name;
        }
    }
}
