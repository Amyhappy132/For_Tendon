package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * 用户资料的本机缓存，按账号分开存。
 *
 * 未登录时也要能填资料（先存本机），登录后再同步云端；
 * 所以这里不能用 ConsultSession 的登录态做前提。
 */
public final class ProfileStore {

    private static final String PREF = "tendonai_profile";
    private static final String KEY_PREFIX = "profile_";

    private final SharedPreferences prefs;

    private ProfileStore(Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static ProfileStore get(Context context) {
        return new ProfileStore(context);
    }

    public UserProfile load(String account) {
        String key = key(account);
        String raw = prefs.getString(key, "");
        if (raw.isEmpty()) return UserProfile.empty(account);
        try {
            return UserProfile.fromJson(new JSONObject(raw));
        } catch (Exception e) {
            return UserProfile.empty(account);
        }
    }

    public void save(String account, UserProfile profile) {
        if (profile == null) return;
        UserProfile copy = profile;
        copy.account = account == null ? "" : account;
        prefs.edit().putString(key(account), copy.toJson().toString()).apply();
    }

    private static String key(String account) {
        String a = account == null || account.isEmpty() ? "guest" : account;
        return KEY_PREFIX + a;
    }
}
