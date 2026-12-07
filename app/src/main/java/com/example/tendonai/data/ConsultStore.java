package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.List;

/**
 * 咨询消息的本机持久化。
 *
 * 数据只在用户授权（登录）后才产生；未接入云端前全部留在本机，
 * 不让「已发送」变成一句空话。接入云端后这里退化为离线缓存。
 */
public final class ConsultStore {

    private static final String PREF = "tendonai_consult";
    private static final String KEY_MESSAGES = "messages";
    private static final int MAX_MESSAGES = 300;

    private final SharedPreferences prefs;

    private ConsultStore(Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static ConsultStore get(Context context) {
        return new ConsultStore(context);
    }

    public List<ConsultMessage> load() {
        List<ConsultMessage> out = new ArrayList<>();
        String raw = prefs.getString(KEY_MESSAGES, "");
        if (raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                ConsultMessage m = ConsultMessage.fromJson(arr.optJSONObject(i));
                if (m != null) out.add(m);
            }
        } catch (JSONException ignored) {
            // 数据损坏按空会话处理，不让咨询页崩掉
        }
        return out;
    }

    public void append(ConsultMessage message) {
        if (message == null) return;
        List<ConsultMessage> all = load();
        all.add(message);
        while (all.size() > MAX_MESSAGES) all.remove(0);
        save(all);
    }

    public void clear() {
        prefs.edit().remove(KEY_MESSAGES).apply();
    }

    private void save(List<ConsultMessage> all) {
        JSONArray arr = new JSONArray();
        for (ConsultMessage m : all) arr.put(m.toJson());
        prefs.edit().putString(KEY_MESSAGES, arr.toString()).apply();
    }
}
