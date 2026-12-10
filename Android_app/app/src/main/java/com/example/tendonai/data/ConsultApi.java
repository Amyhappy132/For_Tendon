package com.example.tendonai.data;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 医患咨询接口：拉医生列表、选医生开会话、收发消息。
 *
 * 与 AI 咨询分开：AI 走本机 Agent（ConsultCloud），人工走这里，
 * 消息落库到后端 consult_thread_message，医生端网页能看到并回复。
 * 回调都在主线程，调用方直接操作 View。
 */
public final class ConsultApi {

    private ConsultApi() { }

    public static final class Doctor {
        public final long id;
        public final String name;
        public final String department;
        public final String title;
        public final String specialty;

        Doctor(long id, String name, String department, String title, String specialty) {
            this.id = id;
            this.name = name;
            this.department = department;
            this.title = title;
            this.specialty = specialty;
        }

        /** 对话框里显示两行：姓名 + 科室职称。 */
        public String subtitle() {
            StringBuilder sb = new StringBuilder();
            if (!department.isEmpty()) sb.append(department);
            if (!title.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(title);
            }
            return sb.toString();
        }
    }

    public static final class Thread {
        public final long id;
        public final long doctorId;
        public final String doctorName;

        Thread(long id, long doctorId, String doctorName) {
            this.id = id;
            this.doctorId = doctorId;
            this.doctorName = doctorName;
        }
    }

    public static final class Msg {
        public final long id;
        public final String from;
        public final String body;
        public final long time;

        Msg(long id, String from, String body, long time) {
            this.id = id;
            this.from = from;
            this.body = body;
            this.time = time;
        }

        public boolean fromDoctor() { return "DOCTOR".equals(from); }
    }

    /** 发送结果：msg 为空时看 error。 */
    public static final class SendResult {
        public final Msg msg;
        public final String error;

        SendResult(Msg msg, String error) {
            this.msg = msg;
            this.error = error == null ? "" : error;
        }
    }

    public interface Cb<T> {
        void done(T value);
    }

    // ============================================================

    public static void doctors(Context context, String token, Cb<List<Doctor>> cb) {
        BackendClient.requestAsync(context, "GET", "/api/doctors", null, token, r -> {
            List<Doctor> out = new ArrayList<>();
            if (r.ok()) {
                JSONArray arr = parseArray(r.body, "doctors");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    out.add(new Doctor(o.optLong("id"), o.optString("name"),
                            o.optString("department"), o.optString("title"),
                            o.optString("specialty")));
                }
            }
            cb.done(out);
        });
    }

    /** 选医生：后端按 (患者, 医生) 复用会话线，重复调用不会建多条。 */
    public static void openThread(Context context, String token, long doctorId,
                                  Cb<Thread> cb) {
        JSONObject body = new JSONObject();
        try {
            body.put("doctorId", doctorId);
        } catch (Exception ignored) {
            // doctorId 是 long，不会失败
        }
        BackendClient.requestAsync(context, "POST", "/api/consult/threads", body, token, r -> {
            Thread t = null;
            if (r.ok()) {
                JSONObject o = parseObject(r.body, "thread");
                if (o != null) {
                    t = new Thread(o.optLong("id"), o.optLong("doctorId"),
                            o.optString("doctorName"));
                }
            }
            cb.done(t);
        });
    }

    /** 增量拉消息：只取 id > sinceId 的，第一次传 0 拿全量。 */
    public static void messages(Context context, String token, long threadId, long sinceId,
                                Cb<List<Msg>> cb) {
        String path = "/api/consult/messages?threadId=" + threadId + "&sinceId=" + sinceId;
        BackendClient.requestAsync(context, "GET", path, null, token, r -> {
            List<Msg> out = new ArrayList<>();
            if (r.ok()) out.addAll(parseMessages(r.body));
            cb.done(out);
        });
    }

    public static void send(Context context, String token, long threadId, String text,
                            Cb<SendResult> cb) {
        JSONObject body = new JSONObject();
        try {
            body.put("threadId", threadId);
            body.put("body", text == null ? "" : text);
        } catch (Exception ignored) {
            // 字符串写入不会失败
        }
        BackendClient.requestAsync(context, "POST", "/api/consult/messages", body, token, r -> {
            if (r.ok()) {
                JSONObject o = parseObject(r.body, "message");
                if (o != null) {
                    cb.done(new SendResult(toMsg(o), ""));
                    return;
                }
            }
            cb.done(new SendResult(null, r.error()));
        });
    }

    // ============================================================

    static List<Msg> parseMessages(String body) {
        List<Msg> out = new ArrayList<>();
        JSONArray arr = parseArray(body, "messages");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(toMsg(o));
        }
        return out;
    }

    private static Msg toMsg(JSONObject o) {
        return new Msg(o.optLong("id"), o.optString("from"),
                o.optString("body"), o.optLong("time"));
    }

    private static JSONArray parseArray(String body, String key) {
        try {
            JSONObject o = new JSONObject(body);
            JSONArray arr = o.optJSONArray(key);
            return arr == null ? new JSONArray() : arr;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static JSONObject parseObject(String body, String key) {
        try {
            return new JSONObject(body).optJSONObject(key);
        } catch (Exception e) {
            return null;
        }
    }
}
