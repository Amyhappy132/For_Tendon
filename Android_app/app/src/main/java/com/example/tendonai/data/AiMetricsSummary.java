package com.example.tendonai.data;

import java.util.List;
import java.util.Locale;

/**
 * 把 MetricsStore 的真实腕带数据整理成大模型可读的中文摘要。
 *
 * 咨询页（EduConsultFragment）与首页 AI 建议（HomeAiAdvice）共用这一份文本，
 * 保证两处交给模型的今日负荷 / 角度 / 姿态数据口径一致。
 */
public final class AiMetricsSummary {

    private AiMetricsSummary() { }

    /** 咨询页用：带标题并前置空行，直接拼进 system prompt。 */
    public static String forChat(Metrics m, List<DailyRecord> hist,
                                 boolean streaming, boolean ready) {
        return "\n\n【用户腕带设备监测数据（来自 App 本机 ESP32 腕带，回答时请结合这些真实数据）】\n"
                + describe(m, hist, streaming, ready);
    }

    /** 纯数据摘要（每行一条），首页 AI 建议直接复用。 */
    public static String describe(Metrics m, List<DailyRecord> hist,
                                  boolean streaming, boolean ready) {
        StringBuilder sb = new StringBuilder();
        if (m == null || !m.hasData) {
            sb.append("- 今日暂无有效腕带监测数据（设备未连接或尚未采集到有效帧）。\n");
        } else {
            sb.append(String.format(Locale.CHINA,
                    "- 今日采样 %d 帧，有效佩戴约 %.1f 分钟\n",
                    m.frames, m.activeMillis / 60000f));
            sb.append(String.format(Locale.CHINA,
                    "- 今日负荷指数 %.0f/100（%s）；关节屈伸角平均 %.1f°，峰值 %.1f°，谷值 %.1f°，活动度 ROM %.1f°\n",
                    m.loadScore, loadLevelLabel(m.loadLevel()), m.avgDeg, m.maxDeg, m.minDeg, m.rom));
            sb.append(String.format(Locale.CHINA,
                    "- 当前关节屈伸角 %.1f°；高负荷屈曲(>30°)累计 %.1f 分钟，过度屈曲(>45°)累计 %.1f 分钟\n",
                    m.currentDeg, m.flexMillis / 60000f, m.highMillis / 60000f));
            if (m.hasPosture) {
                sb.append(String.format(Locale.CHINA,
                        "- 前臂姿态：当前侧偏 %.1f°、俯仰 %.1f°；今日平均侧偏 %.1f°、俯仰 %.1f°；姿态合理占比 %.0f%%；当前结论：%s\n",
                        m.currentRoll, m.currentPitch, m.avgRoll, m.avgPitch,
                        m.postureRatio() * 100f, postureLabel(m.postureLevel())));
            } else {
                sb.append("- 前臂姿态：暂无姿态数据（老固件或尚未采集）\n");
            }
            // 动作衍生特征（MotionFeatures）：让模型看到「怎么动的」，而不只是「动了多少」
            sb.append("- 动作特征：屈伸往复 ").append(m.cycles).append(" 次，峰值角速度 ")
                    .append(String.format(Locale.CHINA, "%.0f", m.peakAngVel)).append("°/s，角加速度峰值 ")
                    .append(String.format(Locale.CHINA, "%.0f", m.peakAngAcc)).append("°/s²，高频微颤 RMS ")
                    .append(String.format(Locale.CHINA, "%.2f", m.tremorEnergy)).append("°\n");
            sb.append(String.format(Locale.CHINA,
                    "- 复合暴露：屈曲+侧偏 %.1f 分钟，最长不良姿态 %.1f 分钟，低负荷间歇 %.1f 分钟，数据质量 %d/100\n",
                    m.deviationComboMs / 60000f, m.maxStaticMs / 60000f,
                    m.restMs / 60000f, m.dataQuality));
            if (m.dataQuality < 70) {
                sb.append("- 数据可信度提示：质量分偏低，可能存在帧丢失或佩戴松动，建议结合佩戴状态判断\n");
            }
        }
        sb.append("- 腕带连接状态：")
                .append(streaming ? "已连接，正在实时采集"
                        : (ready ? "已连接，但暂无新数据帧" : "未连接"))
                .append("\n");

        StringBuilder days = new StringBuilder();
        if (hist != null) {
            for (DailyRecord d : hist) {
                if (d == null || !d.hasData) continue;
                if (days.length() > 0) days.append("；");
                days.append(d.key).append(" 负荷 ").append(Math.round(d.loadScore))
                        .append("/100（平均 ").append(String.format(Locale.CHINA, "%.1f°", d.avgDeg)).append("）");
            }
        }
        if (days.length() > 0) {
            sb.append("- 近 7 天有记录日负荷：").append(days).append("\n");
        }
        return sb.toString();
    }

    public static String loadLevelLabel(int level) {
        switch (level) {
            case 3: return "过高";
            case 2: return "偏高";
            case 1: return "轻度";
            default: return "正常";
        }
    }

    public static String postureLabel(int level) {
        if (level >= Metrics.POSTURE_BAD) return "不良";
        if (level == Metrics.POSTURE_WARN) return "需留意";
        return "合理";
    }
}
