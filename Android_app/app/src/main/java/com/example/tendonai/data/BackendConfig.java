package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 主机（管理端）连接配置与会话令牌。
 *
 * 沿用项目现有的 SharedPreferences 方式，不新增数据库、不改网络配置。
 */
public final class BackendConfig {

    private static final String PREF = "tendonai_backend";
    private static final String KEY_BASE = "base";
    private static final String KEY_PAIR = "pair";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_PATIENT = "patient_id";
    private static final String KEY_AUTO_PAIRED = "auto_paired";
    private static final String KEY_ROLE = "role";

    private BackendConfig() { }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String base(Context c) {
        return prefs(c).getString(KEY_BASE, "");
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

    /** 是否通过「自动配对」接入（主机默认允许免配对，无需配对码）。 */
    public static boolean autoPaired(Context c) {
        return prefs(c).getBoolean(KEY_AUTO_PAIRED, false);
    }

    /** 账号角色：patient / doctor / admin（来自登录/注册响应）。 */
    public static String role(Context c) {
        return prefs(c).getString(KEY_ROLE, "patient");
    }

    public static void saveRole(Context c, String role) {
        prefs(c).edit().putString(KEY_ROLE, role == null ? "patient" : role).apply();
    }

    public static void saveServer(Context c, String base, String pair) {
        prefs(c).edit()
                .putString(KEY_BASE, base == null ? "" : base.trim())
                .putString(KEY_PAIR, pair == null ? "" : pair.trim())
                .putBoolean(KEY_AUTO_PAIRED, false)
                .apply();
    }

    /** 自动配对成功后调用：清空配对码并记住「此主机免码接入」。 */
    public static void markAutoPaired(Context c) {
        prefs(c).edit()
                .putString(KEY_PAIR, "")
                .putBoolean(KEY_AUTO_PAIRED, true)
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
        prefs(c).edit().remove(KEY_TOKEN).remove(KEY_PATIENT).remove(KEY_ROLE).apply();
    }
}
