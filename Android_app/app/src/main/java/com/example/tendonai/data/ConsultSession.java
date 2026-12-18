package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 咨询页的登录态与「上传授权」。
 *
 * 约定：登录动作本身就是一次授权记录——只有用户勾选同意后才会写入
 * consent_version / consent_at；没有这两个值就不算授权，咨询接口不可用。
 * 这里只保存登录态与授权事实，不保存密码，也不伪造云端身份。
 *
 * token 不再单独存放在本类的 SharedPreferences 里：统一由 {@link BackendConfig#token(Context)}
 * 读写，与局域网登录（LanClient）共用同一个后端会话；token 为空表示本地降级登录，资料只留本机。
 */
public final class ConsultSession {

    /** 隐私说明版本：文案变更时必须改这里，旧授权需要用户重新确认。 */
    public static final String POLICY_VERSION = "data-upload-v1";

    private static final String PREF = "tendonai_consult";
    private static final String KEY_USER = "user";
    private static final String KEY_LOGIN_AT = "login_at";
    private static final String KEY_CONSENT_VER = "consent_version";
    private static final String KEY_CONSENT_AT = "consent_at";
    /** 旧版本存 token 的键，仅用于启动迁移，不再写入。 */
    private static final String LEGACY_KEY_TOKEN = "token";
    private static final String KEY_NAME = "display_name";
    private static final String KEY_THREAD = "thread_id";
    private static final String KEY_DOCTOR = "doctor_id";
    private static final String KEY_DOCTOR_NAME = "doctor_name";
    private static final String KEY_LAST_MSG = "last_msg_id";

    private final Context app;
    private final SharedPreferences prefs;

    private ConsultSession(Context context) {
        app = context.getApplicationContext();
        prefs = app.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        // 一次性迁移：旧版本把 token 存在 tendonai_consult；现在统一交给 BackendConfig 保管
        String legacy = prefs.getString(LEGACY_KEY_TOKEN, "");
        if (!legacy.isEmpty()) {
            if (BackendConfig.token(app).isEmpty()) BackendConfig.saveToken(app, legacy);
            prefs.edit().remove(LEGACY_KEY_TOKEN).apply();
        }
    }

    public static ConsultSession get(Context context) {
        return new ConsultSession(context);
    }

    public boolean isLoggedIn() {
        return !user().isEmpty() && hasConsent();
    }

    public String user() {
        return prefs.getString(KEY_USER, "");
    }

    /** 后端签发的会话 token（与局域网登录共用同一份）；本地降级登录时为空，资料无法同步。 */
    public String token() {
        return BackendConfig.token(app);
    }

    public boolean hasToken() {
        return !token().isEmpty();
    }

    /** 后端返回的姓名（资料页修改后会更新）；没有就回落到账号。 */
    public String displayName() {
        String n = storedName();
        return n.isEmpty() ? user() : n;
    }

    /** 只取存下来的姓名，不回落账号——资料页要区分「没填名字」和「名字等于账号」。 */
    public String storedName() {
        return prefs.getString(KEY_NAME, "");
    }

    public void setName(String name) {
        prefs.edit().putString(KEY_NAME, name == null ? "" : name).apply();
    }

    public long loginAt() {
        return prefs.getLong(KEY_LOGIN_AT, 0L);
    }

    public boolean hasConsent() {
        return !prefs.getString(KEY_CONSENT_VER, "").isEmpty();
    }

    public String consentVersion() {
        return prefs.getString(KEY_CONSENT_VER, "");
    }

    public long consentAt() {
        return prefs.getLong(KEY_CONSENT_AT, 0L);
    }

    /** 记录一次「登录即同意上传」；仅在用户勾选同意且登录成功后调用。 */
    public void login(String account, String policyVersion) {
        login(account, policyVersion, "", "");
    }

    /**
     * 完整登录：保存本机登录态、授权事实与姓名，并把后端 token 写入 BackendConfig。
     * token 为空表示后端不可达，本次是本地降级登录（会清掉上一次残留的会话 token）。
     */
    public void login(String account, String policyVersion, String token, String name) {
        long now = System.currentTimeMillis();
        prefs.edit()
                .putString(KEY_USER, account)
                .putLong(KEY_LOGIN_AT, now)
                .putString(KEY_CONSENT_VER, policyVersion)
                .putLong(KEY_CONSENT_AT, now)
                .putString(KEY_NAME, name == null ? "" : name)
                .apply();
        if (token == null || token.isEmpty()) BackendConfig.clearToken(app);
        else BackendConfig.saveToken(app, token);
    }

    /** 退出登录不删除对话，也不撤销已产生的本地消息；同时清掉共用的后端会话 token。 */
    public void logout() {
        prefs.edit()
                .remove(KEY_USER)
                .remove(KEY_LOGIN_AT)
                .remove(LEGACY_KEY_TOKEN)
                .remove(KEY_NAME)
                .remove(KEY_THREAD)
                .remove(KEY_DOCTOR)
                .remove(KEY_DOCTOR_NAME)
                .remove(KEY_LAST_MSG)
                .apply();
        BackendConfig.clearToken(app);
    }

    // ============================================================
    // 人工问诊：当前会话线（患者 ↔ 某位医生）
    // ============================================================

    public long threadId() {
        return prefs.getLong(KEY_THREAD, 0L);
    }

    public long doctorId() {
        return prefs.getLong(KEY_DOCTOR, 0L);
    }

    public String doctorName() {
        return prefs.getString(KEY_DOCTOR_NAME, "");
    }

    /** 记住已拉到的最后一条消息 id，重启后只补增量，不会重复刷历史。 */
    public long lastMessageId() {
        return prefs.getLong(KEY_LAST_MSG, 0L);
    }

    public void setThread(long threadId, long doctorId, String doctorName) {
        prefs.edit()
                .putLong(KEY_THREAD, threadId)
                .putLong(KEY_DOCTOR, doctorId)
                .putString(KEY_DOCTOR_NAME, doctorName == null ? "" : doctorName)
                .putLong(KEY_LAST_MSG, 0L)
                .apply();
    }

    public void setLastMessageId(long id) {
        if (id > lastMessageId()) {
            prefs.edit().putLong(KEY_LAST_MSG, id).apply();
        }
    }
}
