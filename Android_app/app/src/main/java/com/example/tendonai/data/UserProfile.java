package com.example.tendonai.data;

import org.json.JSONObject;

/**
 * 用户资料：姓名 + 风险评估要用的个人参数。
 *
 * 0 表示「未填写」，和云端 user_profile 的约定一致；
 * 姓名是唯一必填项，其余字段允许空着，不编造默认值。
 */
public final class UserProfile {

    public static final int UNSET = 0;
    public static final int MALE = 1;
    public static final int FEMALE = 2;
    public static final int LEFT = 1;
    public static final int RIGHT = 2;

    public String account = "";
    public String name = "";
    public int gender = UNSET;
    public int age;
    public int heightCm;
    public int weightKg;
    public int dominantHand = UNSET;
    public String updatedAt = "";

    public static UserProfile empty(String account) {
        UserProfile p = new UserProfile();
        p.account = account == null ? "" : account;
        return p;
    }

    public static UserProfile fromJson(JSONObject o) {
        UserProfile p = new UserProfile();
        if (o == null) return p;
        p.account = o.optString("account", "");
        p.name = o.optString("name", "");
        p.gender = o.optInt("gender", UNSET);
        p.age = o.optInt("age", 0);
        p.heightCm = o.optInt("heightCm", 0);
        p.weightKg = o.optInt("weightKg", 0);
        p.dominantHand = o.optInt("dominantHand", UNSET);
        p.updatedAt = o.optString("updatedAt", "");
        return p;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("account", account);
            o.put("name", name);
            o.put("gender", gender);
            o.put("age", age);
            o.put("heightCm", heightCm);
            o.put("weightKg", weightKg);
            o.put("dominantHand", dominantHand);
            o.put("updatedAt", updatedAt);
        } catch (Exception ignored) {
            // JSONObject 只在 key 为 null 时抛异常，这里的 key 都是常量
        }
        return o;
    }

    /** 姓名会不会太长，和后端 24 字符的限制保持一致。 */
    public boolean nameTooLong() {
        return name != null && name.length() > 24;
    }
}
