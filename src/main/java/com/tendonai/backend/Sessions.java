package com.tendonai.backend;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 内存会话表。单机演示足够；多实例部署应换成 Redis。 */
public final class Sessions {
    private final Map<String, Entry> map = new ConcurrentHashMap<>();
    private final long ttlMillis;
    private final SecureRandom random = new SecureRandom();

    public Sessions(long ttlMinutes) {
        this.ttlMillis = ttlMinutes * 60_000L;
    }

    public String create(Principal p) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        map.put(token, new Entry(p, System.currentTimeMillis() + ttlMillis));
        return token;
    }

    public Principal get(String token) {
        if (token == null || token.isEmpty()) return null;
        Entry e = map.get(token);
        if (e == null) return null;
        if (System.currentTimeMillis() > e.expiresAt) {
            map.remove(token);
            return null;
        }
        return e.principal;
    }

    public void invalidate(String token) {
        if (token != null) map.remove(token);
    }

    private record Entry(Principal principal, long expiresAt) {}
}
