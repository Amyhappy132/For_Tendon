package com.example.tendonai.fragment;

import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.example.tendonai.R;
import com.example.tendonai.data.DailyRecord;
import com.example.tendonai.data.Metrics;
import com.example.tendonai.data.MetricsStore;
import com.example.tendonai.widget.TrendBarsView;

import java.util.List;
import java.util.Locale;

/**
 * 数据页：日 / 周 / 月三种尺度的真实统计。
 *
 *   日   → 今天每小时的负荷指数（MetricsStore 的小时桶）
 *   周   → 近 7 天的日汇总
 *   月   → 近 30 天的日汇总
 *
 * 没有任何示例数据；没有记录的时间段就是空柱 / "--"。
 */
public class DataFragment extends Fragment implements MetricsStore.Observer {

    private static final int RANGE_DAY = 0;
    private static final int RANGE_WEEK = 1;
    private static final int RANGE_MONTH = 2;

    private int range = RANGE_DAY;
    private MetricsStore store;

    private TextView tvRangeSub;
    private TextView tvDataAvg;
    private TextView tvDataPosture;
    private TextView tvDataFlex;
    private TextView tvDataActive;
    private TextView segDay;
    private TextView segWeek;
    private TextView segMonth;
    private TrendBarsView trendBars;

    public DataFragment() {
        super(R.layout.fragment_data);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        tvRangeSub = view.findViewById(R.id.tvRangeSub);
        tvDataAvg = view.findViewById(R.id.tvDataAvg);
        tvDataPosture = view.findViewById(R.id.tvDataPosture);
        tvDataFlex = view.findViewById(R.id.tvDataFlex);
        tvDataActive = view.findViewById(R.id.tvDataActive);
        segDay = view.findViewById(R.id.seg_day);
        segWeek = view.findViewById(R.id.seg_week);
        segMonth = view.findViewById(R.id.seg_month);
        trendBars = view.findViewById(R.id.trendBars);

        segDay.setOnClickListener(v -> selectRange(RANGE_DAY));
        segWeek.setOnClickListener(v -> selectRange(RANGE_WEEK));
        segMonth.setOnClickListener(v -> selectRange(RANGE_MONTH));

        applySegStyle();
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

    private void selectRange(int r) {
        if (range == r) return;
        range = r;
        applySegStyle();
        if (store != null) render(store.getToday());
    }

    private void applySegStyle() {
        if (segDay == null) return;
        styleSeg(segDay, range == RANGE_DAY);
        styleSeg(segWeek, range == RANGE_WEEK);
        styleSeg(segMonth, range == RANGE_MONTH);
    }

    private void styleSeg(TextView v, boolean selected) {
        int color = ContextCompat.getColor(requireContext(),
                selected ? R.color.primary : R.color.text_secondary);
        v.setTextColor(color);
        if (selected) {
            v.setBackgroundResource(R.drawable.bg_pill_primary_light);
        } else {
            v.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        }
        v.setTypeface(null, selected
                ? android.graphics.Typeface.BOLD
                : android.graphics.Typeface.NORMAL);
    }

    // ============================================================
    // 渲染
    // ============================================================

    @Override
    public void onMetrics(@NonNull Metrics m) {
        // 同 HomeFragment：心跳可能在 detach 之后才投递，先挡住再取资源
        if (!isAdded() || getView() == null || trendBars == null) return;
        render(m);
    }

    private void render(Metrics today) {
        if (range == RANGE_DAY) {
            renderDay(today);
        } else {
            renderRange(range == RANGE_WEEK ? 7 : 30);
        }
    }

    private void renderDay(Metrics m) {
        tvRangeSub.setText(R.string.datav2_range_today);

        setStat(tvDataAvg, m.hasData ? String.format(Locale.CHINA, "%.0f°", m.avgDeg) : na());
        setStat(tvDataPosture, m.hasData && m.hasPosture ? ratioText(m.reasonableMillis, m.activeMillis) : na());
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
                getString(R.string.datav2_empty), 100f);
    }

    private void renderRange(int days) {
        List<DailyRecord> list = store != null ? store.history(days) : null;

        String label = getString(days == 7 ? R.string.datav2_range_week : R.string.datav2_range_month);
        if (list == null || list.isEmpty()) {
            tvRangeSub.setText(label);
            setStat(tvDataAvg, na());
            setStat(tvDataPosture, na());
            setStat(tvDataFlex, na());
            setStat(tvDataActive, na());
            trendBars.setData(new float[0], new String[0], getString(R.string.datav2_empty), 100f);
            return;
        }

        tvRangeSub.setText(getString(R.string.datav2_sub_fmt,
                label + " · " + list.get(0).shortKey() + " — " + list.get(list.size() - 1).shortKey()));

        double sumAvgWeighted = 0d;
        long sumActive = 0L;
        long sumFlex = 0L;
        float maxRom = 0f;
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
                if (d.rom > maxRom) maxRom = d.rom;
            }
        }

        if (!hasAny) {
            setStat(tvDataAvg, na());
            setStat(tvDataPosture, na());
            setStat(tvDataFlex, na());
            setStat(tvDataActive, na());
            trendBars.setData(new float[0], labels, getString(R.string.datav2_empty), 100f);
            return;
        }

        float avg = sumActive > 0 ? (float) (sumAvgWeighted / sumActive) : 0f;
        setStat(tvDataAvg, String.format(Locale.CHINA, "%.0f°", avg));
        setStat(tvDataPosture, ratioText(sumReasonable, sumActiveRaw));
        setStat(tvDataFlex, HomeFragment.shortDuration(sumFlex));
        setStat(tvDataActive, HomeFragment.shortDuration(sumActive));

        trendBars.setData(values, labels, getString(R.string.datav2_empty), 100f);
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
        return getString(R.string.common_na);
    }
}
