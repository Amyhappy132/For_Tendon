package com.example.tendonai.data;

import org.json.JSONException;
import org.json.JSONObject;

/** 咨询会话里的一条消息；AI 与人工共用同一个会话流。 */
public final class ConsultMessage {

    public static final int SENDER_ME = 0;
    public static final int SENDER_AI = 1;
    public static final int SENDER_HUMAN = 2;
    public static final int SENDER_SYSTEM = 3;

    public final long time;
    public final int sender;
    public final String text;

    public ConsultMessage(int sender, String text) {
        this(System.currentTimeMillis(), sender, text);
    }

    public ConsultMessage(long time, int sender, String text) {
        this.time = time;
        this.sender = sender;
        this.text = text == null ? "" : text;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("time", time);
            o.put("sender", sender);
            o.put("text", text);
        } catch (JSONException ignored) {
            // 这三个字段都是基础类型，不会抛
        }
        return o;
    }

    public static ConsultMessage fromJson(JSONObject o) {
        if (o == null) return null;
        try {
            long t = o.optLong("time", System.currentTimeMillis());
            int s = o.optInt("sender", SENDER_SYSTEM);
            String text = o.optString("text", "");
            if (s < SENDER_ME || s > SENDER_SYSTEM) return null;
            return new ConsultMessage(t, s, text);
        } catch (Exception ignored) {
            return null;
        }
    }
}
