package com.example.tendonai.fragment;

import android.content.Context;
import android.graphics.Color;
import android.view.View;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.example.tendonai.R;
import com.example.tendonai.data.DailyRecord;
import com.example.tendonai.data.Metrics;
import com.example.tendonai.data.MetricsStore;
import com.example.tendonai.widget.TrendBarsView;

import java.util.List;
import java.util.Locale;

/**
 * 首页底部的数据看板控制器（原「数据」Tab 的内容）。
 *
 * 从 git 历史中的 DataFragment 原样迁移渲染逻辑：日 = 今日 24 小时负荷，
 * 周/月 = 近 7/30 天日汇总。所有数值仍来自 MetricsStore，没有写死示例值。
 * 作为 HomeFragment 的子区块使用，不再单独注册 Observer，避免重复刷新。
 */
public final class HomeDataBoard {

    private static final int RANGE_DAY = 0;
    private static final int RANGE_WEEK = 1;
    private static final int RANGE_MONTH = 2;

    private final Context context;
    private final MetricsStore store;
    private final TextView tvRangeSub;
    private final TextView tvDataAvg;
    private final TextView tvDataPosture;
    private final TextView tvDataFlex;
    private final TextView tvDataActive;
    private final TextView segDay;
    private final TextView segWeek;
    private final TextView segMonth;
    private final TrendBarsView trendBars;

    private int range = RANGE_DAY;

    public HomeDataBoard(View root, Context context, MetricsStore store) {
        this.context = context;
        this.store = store;
        tvRangeSub = root.findViewById(R.id.tvRangeSub);
        tvDataAvg = root.findViewById(R.id.tvDataAvg);
        tvDataPosture = root.findViewById(R.id.tvDataPosture);
        tvDataFlex = root.findViewById(R.id.tvDataFlex);
        tvDataActive = root.findViewById(R.id.tvDataActive);
        segDay = root.findViewById(R.id.seg_day);
        segWeek = root.findViewById(R.id.seg_week);
        segMonth = root.findViewById(R.id.seg_month);
        trendBars = root.findViewById(R.id.trendBars);

        segDay.setOnClickListener(v -> selectRange(RANGE_DAY));
        segWeek.setOnClickListener(v -> selectRange(RANGE_WEEK));
        segMonth.setOnClickListener(v -> selectRange(RANGE_MONTH));
        applySegStyle();
    }

    /** 由 HomeFragment 的 onMetrics 驱动，跟随同一条 1Hz 心跳刷新。 */
    public void render(Metrics today) {
        if (range == RANGE_DAY) {
            renderDay(today);
        } else {
            renderRange(range == RANGE_WEEK ? 7 : 30);
        }
    }

    private void selectRange(int r) {
        if (range == r) return;
        range = r;
        applySegStyle();
        if (store != null) render(store.getToday());
    }

    private void applySegStyle() {
        styleSeg(segDay, range == RANGE_DAY);
        styleSeg(segWeek, range == RANGE_WEEK);
        styleSeg(segMonth, range == RANGE_MONTH);
    }

    private void styleSeg(TextView v, boolean selected) {
        int color = ContextCompat.getColor(context,
                selected ? R.color.primary : R.color.text_secondary);
        v.setTextColor(color);
        if (selected) {
            v.setBackgroundResource(R.drawable.bg_pill_primary_light);
        } else {
            v.setBackgroundColor(Color.TRANSPARENT);
        }
        v.setTypeface(null, selected
                ? android.graphics.Typeface.BOLD
                : android.graphics.Typeface.NORMAL);
    }

    private void renderDay(Metrics m) {
        tvRangeSub.setText(R.string.datav2_range_today);

        setStat(tvDataAvg, m.hasData ? String.format(Locale.CHINA, "%.0f°", m.avgDeg) : na());
        setStat(tvDataPosture,
                m.hasData && m.hasPosture ? ratioText(m.reasonableMillis, m.activeMillis) : na());
        setStat(tvDataFlex, m.hasData ? HomeFragment.shortDuration(m.flexMillis) : na());
        setStat(tvDataActive, m.hasData ? HomeFragment.shortDuration(m.activeMillis) : na());

        float[] values = store != null ? store.hourlyLoad() : new float[24];
        String[] labels = new String[24];
        for (int i = 0; i < 24; i++) labels[i] = String.valueOf(i);

        boolean any = false;
        for (float v : values) {
            if (v > 0f) {
                any = true;
                break;
            }
        }
        trendBars.setData(any ? values : new float[0], labels,
                context.getString(R.string.datav2_empty), 100f);
    }

    private void renderRange(int days) {
        List<DailyRecord> list = store != null ? store.history(days) : null;
        String label = context.getString(days == 7
                ? R.string.datav2_range_week : R.string.datav2_range_month);

        if (list == null || list.isEmpty()) {
            tvRangeSub.setText(label);
            setStat(tvDataAvg, na());
            setStat(tvDataPosture, na());
            setStat(tvDataFlex, na());
            setStat(tvDataActive, na());
            trendBars.setData(new float[0], new String[0],
                    context.getString(R.string.datav2_empty), 100f);
            return;
        }

        tvRangeSub.setText(context.getString(R.string.datav2_sub_fmt,
                label + " · " + list.get(0).shortKey() + " — " + list.get(list.size() - 1).shortKey()));

        double sumAvgWeighted = 0d;
        long sumActive = 0L;
        long sumFlex = 0L;
        long sumReasonable = 0L;
        long sumActiveRaw = 0L;
        boolean hasAny = false;

        float[] values = new float[list.size()];
        String[] labels = new String[list.size()];

        for (int i = 0; i < list.size(); i++) {
            DailyRecord d = list.get(i);
            labels[i] = d.shortKey();
            if (d.hasData) {
                hasAny = true;
                values[i] = d.loadScore;
                sumAvgWeighted += d.avgDeg * (double) Math.max(1L, d.activeMillis);
                sumActive += Math.max(1L, d.activeMillis);
                sumFlex += d.flexMillis;
                sumReasonable += d.reasonableMillis;
                sumActiveRaw += d.activeMillis;
            }
        }

        if (!hasAny) {
            setStat(tvDataAvg, na());
            setStat(tvDataPosture, na());
            setStat(tvDataFlex, na());
            setStat(tvDataActive, na());
            trendBars.setData(new float[0], labels,
                    context.getString(R.string.datav2_empty), 100f);
            return;
        }

        float avg = sumActive > 0 ? (float) (sumAvgWeighted / sumActive) : 0f;
        setStat(tvDataAvg, String.format(Locale.CHINA, "%.0f°", avg));
        setStat(tvDataPosture, ratioText(sumReasonable, sumActiveRaw));
        setStat(tvDataFlex, HomeFragment.shortDuration(sumFlex));
        setStat(tvDataActive, HomeFragment.shortDuration(sumActive));
        trendBars.setData(values, labels, context.getString(R.string.datav2_empty), 100f);
    }

    private void setStat(TextView v, String text) {
        if (v != null) v.setText(text);
    }

    /** 姿态合理时长 / 采样时长 → 「62%」；没有姿态数据返回 "--"。 */
    private String ratioText(long reasonableMillis, long activeMillis) {
        if (activeMillis <= 0L || reasonableMillis <= 0L) return na();
        float ratio = Math.min(1f, reasonableMillis / (float) activeMillis);
        return String.format(Locale.CHINA, "%.0f%%", ratio * 100f);
    }

    private String na() {
        return context.getString(R.string.common_na);
    }
}
