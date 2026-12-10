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
 * 接入真实云端认证后，把 login() 换成服务端登录成功回调再调用即可，
 * UI 层只依赖 isLoggedIn() / consentVersion()。
 */
public final class ConsultSession {

    /** 隐私说明版本：文案变更时必须改这里，旧授权需要用户重新确认。 */
    public static final String POLICY_VERSION = "data-upload-v1";

    private static final String PREF = "tendonai_consult";
    private static final String KEY_USER = "user";
    private static final String KEY_LOGIN_AT = "login_at";
    private static final String KEY_CONSENT_VER = "consent_version";
    private static final String KEY_CONSENT_AT = "consent_at";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_NAME = "display_name";
    private static final String KEY_THREAD = "thread_id";
    private static final String KEY_DOCTOR = "doctor_id";
    private static final String KEY_DOCTOR_NAME = "doctor_name";
    private static final String KEY_LAST_MSG = "last_msg_id";

    private final SharedPreferences prefs;

    private ConsultSession(Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE);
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

    /** 后端签发的 Bearer token；本地降级登录时为空，资料无法同步。 */
    public String token() {
        return prefs.getString(KEY_TOKEN, "");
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
     * 完整登录：同时保存后端 token 与姓名。
     * token 为空表示后端不可达，本次是本地降级登录，资料只留本机。
     */
    public void login(String account, String policyVersion, String token, String name) {
        long now = System.currentTimeMillis();
        prefs.edit()
                .putString(KEY_USER, account)
                .putLong(KEY_LOGIN_AT, now)
                .putString(KEY_CONSENT_VER, policyVersion)
                .putLong(KEY_CONSENT_AT, now)
                .putString(KEY_TOKEN, token == null ? "" : token)
                .putString(KEY_NAME, name == null ? "" : name)
                .apply();
    }

    /** 退出登录不删除对话，也不撤销已产生的本地消息。 */
    public void logout() {
        prefs.edit()
                .remove(KEY_USER)
                .remove(KEY_LOGIN_AT)
                .remove(KEY_TOKEN)
                .remove(KEY_NAME)
                .remove(KEY_THREAD)
                .remove(KEY_DOCTOR)
                .remove(KEY_DOCTOR_NAME)
                .remove(KEY_LAST_MSG)
                .apply();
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
