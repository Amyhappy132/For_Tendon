package com.example.tendonai.data;

import com.example.tendonai.ble.BleProtocol;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 根据真实腕带指标，从云端/本地科普内容里挑出最相关的一条「为你推荐」。
 *
 * 规则与后端 wrist_risk_event.event_type 及 edu_content.tags 对齐：
 *   SUSTAINED_FLEX  → 负荷指数相关文章
 *   DEVIATION_COMBO → 手腕中立位视频 / 前臂姿态文章
 *   REPETITION_BURST → 康复训练 / 日常预防
 *   LOW_ROM_GUARD   → 循序渐进牵伸
 *   HIGH_FLEX       → 就医提示
 *   DEVICE_WEAR     → 佩戴与校准（数据质量偏低时）
 *
 * 纯计算，不依赖网络；云端内容替换后只要保留对应标签即可自动生效。
 */
public final class EduRecommendation {

    public static final class Hint {
        /** 与 edu_content.tags 对应的标签（不区分大小写）。 */
        public final String tag;
        /** 面向用户的推荐理由（已含真实数据，不写死数字）。 */
        public final String reason;
        public final int priority;

        Hint(String tag, String reason, int priority) {
            this.tag = tag;
            this.reason = reason;
            this.priority = priority;
        }
    }

    private EduRecommendation() { }

    /** 返回最多 2 条按优先级排序的推荐线索；没有足够数据或没有触发规则时返回空列表。 */
    public static List<Hint> evaluate(Metrics m, BleProtocol.AlertStatus alert) {
        List<Hint> out = new ArrayList<>();
        if (m == null || !m.hasData) return out;

        if (m.dataQuality < 70) {
            out.add(new Hint("设备佩戴", "数据质量偏低（" + m.dataQuality + " 分），建议检查佩戴松紧或重新校准", 95));
        }
        if (m.highMillis >= 60_000L) {
            out.add(new Hint("HIGH_FLEX", "过度屈曲累计 " + fmtMin(m.highMillis) + " 分钟，建议留意手部麻木与夜间痛", 90));
        }
        if (m.deviationComboMs >= 60_000L) {
            out.add(new Hint("DEVIATION_COMBO", "检测到屈曲 + 侧偏复合暴露 " + fmtMin(m.deviationComboMs) + " 分钟", 85));
        }
        if (m.maxStaticMs >= 180_000L && m.rom < 30f) {
            out.add(new Hint("LOW_ROM_GUARD", "最长不良姿态持续 " + fmtMin(m.maxStaticMs) + " 分钟且活动度偏低", 80));
        }
        if (m.cycles >= 120 || m.peakAngVel >= 240f) {
            out.add(new Hint("康复训练", "往复动作 " + m.cycles + " 次、峰值角速度 " + Math.round(m.peakAngVel) + "°/s", 75));
        }
        if (m.flexMillis >= 300_000L || m.loadScore >= 60f) {
            out.add(new Hint("SUSTAINED_FLEX", "持续屈曲 " + fmtMin(m.flexMillis) + " 分钟，今日负荷指数 " + Math.round(m.loadScore), 70));
        }
        if (alert != null && alert.eventCode == BleProtocol.EVENT_NTC_MISSING) {
            out.add(new Hint("设备佩戴", "装置报告温度探头未安装或断线，热敷不会启动", 98));
        }

        out.sort(Comparator.comparingInt((Hint h) -> h.priority).reversed());
        return out.size() > 2 ? out.subList(0, 2) : out;
    }

    /** 在内容列表中按标签找到最匹配的一条；没有则退回标题/摘要关键词匹配。 */
    public static EduContent match(List<EduContent> items, Hint hint) {
        if (items == null || hint == null) return null;
        String tag = hint.tag.toLowerCase(Locale.CHINA);
        for (EduContent item : items) {
            if (item == null) continue;
            for (String t : item.tags.split("[,，;；]")) {
                if (t.trim().toLowerCase(Locale.CHINA).equals(tag)) return item;
            }
        }
        for (EduContent item : items) {
            if (item != null && (item.title + " " + item.summary)
                    .toLowerCase(Locale.CHINA).contains(tag)) return item;
        }
        return null;
    }

    /** 设备事件码的中文解释（复用协议层定义）。 */
    public static String eventLabel(int code) {
        return BleProtocol.eventLabel(code);
    }

    private static String fmtMin(long ms) {
        return String.format(Locale.CHINA, "%.1f", ms / 60000f);
    }
}
