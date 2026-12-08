package com.example.tendonai.fragment;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.example.tendonai.R;
import com.example.tendonai.data.Metrics;
import com.example.tendonai.data.MetricsStore;
import com.google.android.material.progressindicator.CircularProgressIndicator;

import java.util.Locale;

/**
 * 首页：实时姿态 + 今日统计。
 *
 * 所有数字都来自 {@link MetricsStore}，而 MetricsStore 只吃 ESP32 回传的
 * jointDeg（关节相对角）。没有收到帧时一律显示 "--"。
 */
public class HomeFragment extends Fragment implements MetricsStore.Observer {

    /** 环形的满量程：90° 以上视为满圈（人手屈曲很难超过 90°）。 */
    private static final float RING_MAX_DEG = 90f;

    private MetricsStore store;
    /** 原「数据」Tab 的内容，作为首页底部的看板区块。 */
    private HomeDataBoard dataBoard;

    private CircularProgressIndicator ringAngle;
    private View dotLink;
    private TextView tvAngleValue;
    private TextView tvAngleTag;
    private TextView tvLinkState;
    private TextView tvLinkMeta;
    private TextView tvAvgAngle;
    private TextView tvRom;
    private TextView tvFlexTime;
    private TextView tvLoadScore;
    private TextView tvLoadHint;
    private TextView tvAdvice0;
    private TextView tvAdvice1;
    private ProgressBar barLoad;

    private View dotPosture;
    private TextView tvPostureVerdict;
    private TextView tvPostureReason;
    private TextView tvPostureRoll;
    private TextView tvPosturePitch;
    private TextView tvPostureRatio;

    private final ProgressBar[] distBars = new ProgressBar[5];
    private final TextView[] distTexts = new TextView[5];

    public HomeFragment() {
        super(R.layout.fragment_home);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        ringAngle = view.findViewById(R.id.ringAngle);
        dotLink = view.findViewById(R.id.dotLink);
        tvAngleValue = view.findViewById(R.id.tvAngleValue);
        tvAngleTag = view.findViewById(R.id.tvAngleTag);
        tvLinkState = view.findViewById(R.id.tvLinkState);
        tvLinkMeta = view.findViewById(R.id.tvLinkMeta);
        tvAvgAngle = view.findViewById(R.id.tvAvgAngle);
        tvRom = view.findViewById(R.id.tvRom);
        tvFlexTime = view.findViewById(R.id.tvFlexTime);
        tvLoadScore = view.findViewById(R.id.tvLoadScore);
        tvLoadHint = view.findViewById(R.id.tvLoadHint);
        tvAdvice0 = view.findViewById(R.id.tvAdvice0);
        tvAdvice1 = view.findViewById(R.id.tvAdvice1);
        barLoad = view.findViewById(R.id.barLoad);

        dotPosture = view.findViewById(R.id.dotPosture);
        tvPostureVerdict = view.findViewById(R.id.tvPostureVerdict);
        tvPostureReason = view.findViewById(R.id.tvPostureReason);
        tvPostureRoll = view.findViewById(R.id.tvPostureRoll);
        tvPosturePitch = view.findViewById(R.id.tvPosturePitch);
        tvPostureRatio = view.findViewById(R.id.tvPostureRatio);

        distBars[0] = view.findViewById(R.id.barDist0);
        distBars[1] = view.findViewById(R.id.barDist1);
        distBars[2] = view.findViewById(R.id.barDist2);
        distBars[3] = view.findViewById(R.id.barDist3);
        distBars[4] = view.findViewById(R.id.barDist4);

        distTexts[0] = view.findViewById(R.id.tvDist0);
        distTexts[1] = view.findViewById(R.id.tvDist1);
        distTexts[2] = view.findViewById(R.id.tvDist2);
        distTexts[3] = view.findViewById(R.id.tvDist3);
        distTexts[4] = view.findViewById(R.id.tvDist4);

        view.findViewById(R.id.cardLink).setOnClickListener(v -> {
            if (getActivity() instanceof com.example.tendonai.MainActivity) {
                ((com.example.tendonai.MainActivity) getActivity()).openBandTab();
            }
        });

        // 使用指导：第一次用的人基本都会卡在"连上了没数据""热敷不热"上，
        // 首页给一个常驻入口，比藏进设置里更容易找到。
        view.findViewById(R.id.btnGuide).setOnClickListener(v ->
                startActivity(new android.content.Intent(getContext(),
                        com.example.tendonai.GuideActivity.class)));

        // 原数据页：日/周/月趋势，复用首页已有的 MetricsStore 与同一条刷新心跳。
        dataBoard = new HomeDataBoard(view, requireContext(), MetricsStore.get(requireContext()));
    }

    @Override
    public void onStart() {
        super.onStart();
        store = MetricsStore.get(requireContext());
        store.addObserver(this);
    }

    @Override
    public void onStop() {
        super.onStop();
        if (store != null) store.removeObserver(this);
    }

    // ============================================================
    // 渲染
    // ============================================================

    @Override
    public void onMetrics(@NonNull Metrics m) {
        // 心跳/节流通知可能排在 onStop 之后才执行到主线程：此时 Fragment 已 detach，
        // getString()/requireContext() 会抛 IllegalStateException 直接闪退。
        if (!isAdded() || getView() == null || ringAngle == null) return;

        boolean online = store != null && store.isReady();
        // 「连着」和「真在收数据」是两件事：固件侧 I2C 掉线时链路还在，但不再发包。
        // 这时如果继续显示最后一个角度，会被当成实时数据（用户会以为手腕还那样）。
        boolean streaming = online && store.isStreaming();

        // ---- 连接状态 ----
        dotLink.setBackgroundResource(streaming ? R.drawable.bg_dot_green : R.drawable.bg_dot_gray);
        tvLinkState.setText(streaming ? R.string.homev2_conn_online
                : (online ? R.string.homev2_conn_stalled : R.string.homev2_conn_offline));
        // 没连上时，右侧不再挂一个没意义的 "--"：写成「去连接」并把颜色提到主色，
        // 让这一行看起来就是个能点的入口（点了会切到「手环连接」并直接开搜索页）。
        if (online) {
            tvLinkMeta.setText(m.hasData
                    ? getString(R.string.homev2_frames_fmt, m.frames)
                    : getString(R.string.common_na));
            tvLinkMeta.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_tertiary));
        } else {
            tvLinkMeta.setText(R.string.home_link_go);
            tvLinkMeta.setTextColor(ContextCompat.getColor(requireContext(), R.color.primary));
        }

        // ---- 实时角度（只有真实在收帧才认为"实时"）----
        boolean live = streaming && m.hasData;
        float deg = m.currentDeg;
        ringAngle.setProgressCompat(
                live ? Math.round(Math.min(1f, deg / RING_MAX_DEG) * 100f) : 0, true);
        tvAngleValue.setText(live
                ? String.format(Locale.CHINA, "%.0f", deg)
                : getString(R.string.common_na));
        tvAngleTag.setText(live
                ? getString(angleTag(deg))
                : getString(R.string.common_na));

        // ---- 三个统计 ----
        tvAvgAngle.setText(m.hasData
                ? String.format(Locale.CHINA, "%.0f°", m.avgDeg)
                : getString(R.string.common_na));
        tvRom.setText(m.hasData
                ? String.format(Locale.CHINA, "%.0f°", m.rom)
                : getString(R.string.common_na));
        tvFlexTime.setText(m.hasData ? shortDuration(m.flexMillis) : getString(R.string.common_na));

        // ---- 负荷指数 ----
        tvLoadScore.setText(m.hasData
                ? String.format(Locale.CHINA, "%.0f", m.loadScore)
                : getString(R.string.common_na));
        barLoad.setProgress(m.hasData ? Math.round(m.loadScore) : 0);
        tvLoadHint.setText(m.hasData
                ? getString(loadHint(m.loadLevel()))
                : getString(R.string.common_na));

        // ---- 角度分布 ----
        for (int i = 0; i < 5; i++) {
            float ratio = m.bucketRatio(i);
            distBars[i].setProgress(Math.round(ratio * 100f));
            distTexts[i].setText(m.hasData
                    ? String.format(Locale.CHINA, "%.0f%%", ratio * 100f)
                    : getString(R.string.common_na));
        }

        // ---- 姿态评估（roll / pitch）----
        // 只有在线且收到 v2 帧时才下结论：离线时显示上一次的结论会误导。
        boolean postureReady = streaming && m.hasData && m.hasPosture;
        if (postureReady) {
            int level = m.postureLevel();
            int colorRes = level == Metrics.POSTURE_BAD
                    ? R.color.pain
                    : (level == Metrics.POSTURE_WARN ? R.color.tcm : R.color.dot_green);
            int color = ContextCompat.getColor(requireContext(), colorRes);

            dotPosture.setBackgroundTintList(ColorStateList.valueOf(color));
            tvPostureVerdict.setTextColor(color);
            tvPostureVerdict.setText(getString(verdictRes(level)));
            tvPostureReason.setText(reasonText(m));
            tvPostureRoll.setText(getString(R.string.posture_deg_fmt, m.currentRoll));
            tvPosturePitch.setText(getString(R.string.posture_deg_fmt, m.currentPitch));
            tvPostureRatio.setText(getString(R.string.posture_ratio_fmt,
                    Math.round(m.postureRatio() * 100f)));
        } else {
            int idle = ContextCompat.getColor(requireContext(), R.color.text_tertiary);
            dotPosture.setBackgroundTintList(ColorStateList.valueOf(idle));
            tvPostureVerdict.setTextColor(idle);
            tvPostureVerdict.setText(getString(R.string.common_na));
            tvPostureReason.setText(m.hasData && !m.hasPosture
                    ? getString(R.string.posture_legacy)
                    : getString(R.string.common_na));
            tvPostureRoll.setText(getString(R.string.common_na));
            tvPosturePitch.setText(getString(R.string.common_na));
            tvPostureRatio.setText(getString(R.string.common_na));
        }

        // ---- 建议 ----
        if (m.hasData) {
            tvAdvice0.setText(adviceText(m.loadLevel()));
            tvAdvice1.setText(getString(R.string.homev2_advice_detail_fmt,
                    shortDuration(m.activeMillis),
                    shortDuration(m.flexMillis),
                    m.avgDeg));
        } else {
            tvAdvice0.setText(R.string.common_na);
            tvAdvice1.setText(R.string.common_na);
        }

        // 首页底部看板跟随同一帧数据刷新，不单独注册 Observer。
        if (dataBoard != null) dataBoard.render(m);
    }

    /** 0 合理 / 1 需留意 / 2 不良 → 文案。 */
    private int verdictRes(int level) {
        if (level == Metrics.POSTURE_BAD) return R.string.posture_bad;
        if (level == Metrics.POSTURE_WARN) return R.string.posture_warn;
        return R.string.posture_ok;
    }

    /** 挑越界最严重的那一维作为提示理由。 */
    private String reasonText(Metrics m) {
        switch (m.worstIssue()) {
            case Metrics.ISSUE_FLEX:
                return getString(R.string.posture_reason_flex, Math.abs(m.currentDeg));
            case Metrics.ISSUE_ROLL:
                return getString(R.string.posture_reason_roll, m.currentRoll);
            case Metrics.ISSUE_PITCH:
                return getString(R.string.posture_reason_pitch, m.currentPitch);
            default:
                return getString(R.string.posture_reason_ok);
        }
    }

    private int angleTag(float deg) {        if (deg >= Metrics.HIGH_THRESHOLD) return R.string.homev2_tag_over;
        if (deg >= Metrics.FLEX_THRESHOLD) return R.string.homev2_tag_flex;
        if (deg >= 15f) return R.string.homev2_tag_light;
        return R.string.homev2_tag_straight;
    }

    private int loadHint(int level) {
        switch (level) {
            case 1: return R.string.homev2_load_hint_1;
            case 2: return R.string.homev2_load_hint_2;
            case 3: return R.string.homev2_load_hint_3;
            default: return R.string.homev2_load_hint_0;
        }
    }

    private int adviceText(int level) {
        switch (level) {
            case 1: return R.string.homev2_advice_mid;
            case 2: return R.string.homev2_advice_high;
            case 3: return R.string.homev2_advice_over;
            default: return R.string.homev2_advice_low;
        }
    }

    /** 1 分 20 秒 / 2 时 05 分 这类紧凑写法。 */
    static String shortDuration(long ms) {
        if (ms <= 0) return "0 秒";
        long sec = ms / 1000L;
        if (sec < 60) return String.format(Locale.CHINA, "%d 秒", sec);
        long min = sec / 60L;
        if (min < 60) {
            long rest = sec % 60L;
            return rest == 0
                    ? String.format(Locale.CHINA, "%d 分", min)
                    : String.format(Locale.CHINA, "%d 分 %02d 秒", min, rest);
        }
        return String.format(Locale.CHINA, "%d 时 %02d 分", min / 60L, min % 60L);
    }
}
