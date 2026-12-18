package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 主机（管理端）连接配置与登录令牌的唯一读写入口。
 *
 * 约定：
 *  - 服务器地址只存一个键 {@code base_url}；早期版本写过的 {@code base} 键在首次读取时就地迁移；
 *  - 会话 token 只存一个键 {@code token}。App 登录（/api/auth/app-login）、咨询接口、
 *    局域网同步（LanClient / DeviceReporter）都用同一个后端会话，不再各自保存一份；
 *    旧版本存在 ConsultSession（tendonai_consult）里的 token 由 ConsultSession 构造时迁移过来。
 */
public final class BackendConfig {

    private static final String PREF = "tendonai_backend";
    private static final String KEY_BASE = "base_url";
    /** 旧版本地址键，仅用于读取迁移，写入时只写 base_url。 */
    private static final String LEGACY_KEY_BASE = "base";
    private static final String KEY_PAIR = "pair";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_PATIENT = "patient_id";

    private BackendConfig() { }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String base(Context c) {
        SharedPreferences p = prefs(c);
        String b = p.getString(KEY_BASE, "");
        if (b.isEmpty()) {
            String legacy = p.getString(LEGACY_KEY_BASE, "");
            if (!legacy.isEmpty()) {
                b = legacy;
                p.edit().putString(KEY_BASE, b).remove(LEGACY_KEY_BASE).apply();
            }
        }
        return b;
    }

    public static String pair(Context c) {
        return prefs(c).getString(KEY_PAIR, "");
    }

    public static String token(Context c) {
        return prefs(c).getString(KEY_TOKEN, "");
    }

    public static String patientId(Context c) {
        return prefs(c).getString(KEY_PATIENT, "");
    }

    public static void saveServer(Context c, String base, String pair) {
        String b = base == null ? "" : base.trim();
        prefs(c).edit()
                .putString(KEY_BASE, b)
                .remove(LEGACY_KEY_BASE)
                .putString(KEY_PAIR, pair == null ? "" : pair.trim())
                .apply();
    }

    public static void saveToken(Context c, String token) {
        prefs(c).edit().putString(KEY_TOKEN, token == null ? "" : token).apply();
    }

    public static void savePatient(Context c, String patientId) {
        prefs(c).edit().putString(KEY_PATIENT, patientId == null ? "" : patientId).apply();
    }

    public static boolean configured(Context c) {
        return !base(c).isEmpty();
    }

    public static boolean loggedIn(Context c) {
        return configured(c) && !token(c).isEmpty();
    }

    public static void clearToken(Context c) {
        prefs(c).edit().remove(KEY_TOKEN).remove(KEY_PATIENT).apply();
    }
}
