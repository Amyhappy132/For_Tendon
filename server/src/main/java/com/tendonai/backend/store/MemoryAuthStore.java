package com.tendonai.backend.store;

import com.tendonai.backend.Password;
import com.tendonai.backend.Principal;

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
    private final AtomicLong ids = new AtomicLong(1);
    private final Map<String, Admin> admins = new LinkedHashMap<>();
    private final Map<String, AppUser> apps = new LinkedHashMap<>();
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
    public synchronized void bootstrap(String username, String password, String displayName) {
        if (!admins.isEmpty()) return;
        admins.put(username, new Admin(ids.getAndIncrement(), username, Password.hash(password),
                displayName, "ADMIN"));
    }

    public synchronized int consentCount() { return consents.size(); }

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

    private record AppUser(long id, String account, String hash, String name) {}
}
