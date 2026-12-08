package com.example.tendonai.data;

/** 某一天（yyyy-MM-dd）聚合出来的记录，用于「日/周/月」趋势。 */
public final class DailyRecord {

    public final String key;        // yyyy-MM-dd
    public final boolean hasData;
    public final float avgDeg;
    public final float rom;
    public final float loadScore;
    public final long flexMillis;
    public final long activeMillis;
    /** 姿态判为「合理」的累计时长。老数据为 0。 */
    public final long reasonableMillis;

    public DailyRecord(String key, boolean hasData, float avgDeg, float rom,
                       float loadScore, long flexMillis, long activeMillis,
                       long reasonableMillis) {
        this.key = key;
        this.hasData = hasData;
        this.avgDeg = avgDeg;
        this.rom = rom;
        this.loadScore = loadScore;
        this.flexMillis = flexMillis;
        this.activeMillis = activeMillis;
        this.reasonableMillis = reasonableMillis;
    }

    public static DailyRecord empty(String key) {
        return new DailyRecord(key, false, 0f, 0f, 0f, 0L, 0L, 0L);
    }

    /** 姿态合理占比（0~1）；没有姿态数据时返回 -1，界面显示 "--"。 */
    public float postureRatio() {
        if (!hasData || activeMillis <= 0 || reasonableMillis <= 0) return -1f;
        return Math.min(1f, reasonableMillis / (float) activeMillis);
    }

    /** 仅用于图表 X 轴：MM-dd。 */
    public String shortKey() {
        return key.length() >= 10 ? key.substring(5) : key;
    }
}
