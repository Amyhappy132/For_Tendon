package com.tendonai.backend;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * App 用户健康档案。
 *
 * 姓名写回 app_user.display_name（登录、会话、医生端都读这一列），
 * 性别/年龄/身高/体重/惯用手落在 user_profile，两者用 user_id 关联。
 * 0 表示「未填写」，不伪造默认值。
 */
public record Profile(String name, int gender, int age, int heightCm, int weightKg,
                      int dominantHand, String updatedAt) {

    public static final int UNSET = 0;
    public static final int GENDER_MALE = 1;
    public static final int GENDER_FEMALE = 2;
    public static final int HAND_LEFT = 1;
    public static final int HAND_RIGHT = 2;

    public static Profile empty(String name) {
        return new Profile(name == null ? "" : name, UNSET, 0, 0, 0, UNSET, null);
    }

    public Profile withUpdatedAt(String ts) {
        return new Profile(name, gender, age, heightCm, weightKg, dominantHand, ts);
    }

    public static Profile from(Map<String, Object> req, String fallbackName) {
        String name = Json.string(req, "name", fallbackName == null ? "" : fallbackName).trim();
        return new Profile(name,
                intField(req, "gender", UNSET),
                intField(req, "age", 0),
                intField(req, "heightCm", 0),
                intField(req, "weightKg", 0),
                intField(req, "dominantHand", UNSET),
                null);
    }

    private static int intField(Map<String, Object> m, String key, int def) {
        Object v = m.get(key);
        if (v == null) return def;
        if (v instanceof Number n) return n.intValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return def;
        try {
            return (int) Math.round(Double.parseDouble(s));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 需要是数字");
        }
    }

    public static String validate(Profile p) {
        if (p.name() == null || p.name().isEmpty()) return "姓名不能为空";
        if (p.name().length() > 24) return "姓名不能超过 24 个字符";
        if (p.gender() < 0 || p.gender() > 2) return "性别取值不合法";
        if (p.age() < 0 || p.age() > 120) return "年龄需在 0-120 之间";
        if (p.heightCm() != 0 && (p.heightCm() < 50 || p.heightCm() > 250)) return "身高需在 50-250cm 之间";
        if (p.weightKg() != 0 && (p.weightKg() < 20 || p.weightKg() > 300)) return "体重需在 20-300kg 之间";
        if (p.dominantHand() < 0 || p.dominantHand() > 2) return "惯用手取值不合法";
        return null;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("gender", gender);
        m.put("age", age);
        m.put("heightCm", heightCm);
        m.put("weightKg", weightKg);
        m.put("dominantHand", dominantHand);
        m.put("updatedAt", updatedAt);
        return m;
    }
}
