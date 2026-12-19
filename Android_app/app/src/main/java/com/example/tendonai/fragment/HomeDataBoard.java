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

    // ---- 看板时间范围枚举（用 int 表示，避免额外对象分配）----
    /** 日视图：显示今日 24 小时负荷柱状图。 */
    private static final int RANGE_DAY = 0;
    /** 周视图：显示近 7 天日汇总。 */
    private static final int RANGE_WEEK = 1;
    /** 月视图：显示近 30 天日汇总。 */
    private static final int RANGE_MONTH = 2;

    // ---- 依赖与视图引用（在构造时一次性绑定，后续只更新内容）----
    /** 用于取字符串资源和颜色的上下文（来自宿主 Fragment）。 */
    private final Context context;
    /** 指标仓库：所有展示数据都从这里取，保证与首页实时数据同源。 */
    private final MetricsStore store;
    /** 看板副标题，例如「今日」或「周 · 12-01 — 12-07」。 */
    private final TextView tvRangeSub;
    /** 「平均角度」统计项的数值文本。 */
    private final TextView tvDataAvg;
    /** 「姿态合理率」统计项的数值文本。 */
    private final TextView tvDataPosture;
    /** 「屈曲时长」统计项的数值文本。 */
    private final TextView tvDataFlex;
    /** 「活跃时长」统计项的数值文本。 */
    private final TextView tvDataActive;
    /** 分段按钮：日。 */
    private final TextView segDay;
    /** 分段按钮：周。 */
    private final TextView segWeek;
    /** 分段按钮：月。 */
    private final TextView segMonth;
    /** 底部趋势柱状图（日视图 24 根，周/月视图按天数）。 */
    private final TrendBarsView trendBars;

    /** 当前选中的时间范围，默认「日」。切换时只改这个值并重绘。 */
    private int range = RANGE_DAY;

    /**
     * 构造看板：绑定布局中的各个子视图，并给「日/周/月」分段按钮挂上点击事件。
     *
     * @param root    首页 Fragment 的根视图（看板区块嵌在其中）
     * @param context 上下文，用于资源和颜色
     * @param store   指标仓库，之后 render/切换范围都从它取数
     */
    public HomeDataBoard(View root, Context context, MetricsStore store) {
        this.context = context;
        this.store = store;

        // 一次性拿到所有需要刷新的视图，避免每次渲染都 findViewById。
        tvRangeSub = root.findViewById(R.id.tvRangeSub);
        tvDataAvg = root.findViewById(R.id.tvDataAvg);
        tvDataPosture = root.findViewById(R.id.tvDataPosture);
        tvDataFlex = root.findViewById(R.id.tvDataFlex);
        tvDataActive = root.findViewById(R.id.tvDataActive);
        segDay = root.findViewById(R.id.seg_day);
        segWeek = root.findViewById(R.id.seg_week);
        segMonth = root.findViewById(R.id.seg_month);
        trendBars = root.findViewById(R.id.trendBars);

        // 三个分段按钮分别切到 日 / 周 / 月 视图。
        segDay.setOnClickListener(v -> selectRange(RANGE_DAY));
        segWeek.setOnClickListener(v -> selectRange(RANGE_WEEK));
        segMonth.setOnClickListener(v -> selectRange(RANGE_MONTH));

        // 初始化分段按钮的高亮样式（默认选中「日」）。
        applySegStyle();
    }

    /** 由 HomeFragment 的 onMetrics 驱动，跟随同一条 1Hz 心跳刷新。 */
    public void render(Metrics today) {
        if (range == RANGE_DAY) {
            // 日视图直接用最新的今日汇总数据，不必再查历史列表。
            renderDay(today);
        } else {
            // 周视图取 7 天，月视图取 30 天。
            renderRange(range == RANGE_WEEK ? 7 : 30);
        }
    }

    /**
     * 切换时间范围：相同范围直接忽略；不同则更新选中态并立即用当前今日数据重绘一次。
     */
    private void selectRange(int r) {
        if (range == r) return;
        range = r;
        applySegStyle();
        if (store != null) render(store.getToday());
    }

    /** 根据当前 range 刷新三个分段按钮的选中样式。 */
    private void applySegStyle() {
        styleSeg(segDay, range == RANGE_DAY);
        styleSeg(segWeek, range == RANGE_WEEK);
        styleSeg(segMonth, range == RANGE_MONTH);
    }

    /**
     * 设置单个分段按钮的样式：选中为主色加粗并带胶囊底色，未选中为次要色常规字重、透明底。
     */
    private void styleSeg(TextView v, boolean selected) {
        // 选中态用主色，未选中用次要文字色，保证视觉层级清晰。
        int color = ContextCompat.getColor(context,
                selected ? R.color.primary : R.color.text_secondary);
        v.setTextColor(color);
        // 选中时铺一层浅主色胶囊背景，未选中时去掉背景。
        if (selected) {
            v.setBackgroundResource(R.drawable.bg_pill_primary_light);
        } else {
            v.setBackgroundColor(Color.TRANSPARENT);
        }
        // 选中态加粗，进一步强化当前范围。
        v.setTypeface(null, selected
                ? android.graphics.Typeface.BOLD
                : android.graphics.Typeface.NORMAL);
    }

    /**
     * 渲染「日」视图：
     * 上方四个统计数字取自今日 Metrics，下方 24 根柱子取自 MetricsStore.hourlyLoad() 的逐小时负荷。
     */
    private void renderDay(Metrics m) {
        // 副标题固定显示「今日」。
        tvRangeSub.setText(R.string.datav2_range_today);

        // 四项统计：没有数据时统一显示 "--"；姿态合理率还要求设备支持姿态数据。
        setStat(tvDataAvg, m.hasData ? String.format(Locale.CHINA, "%.0f°", m.avgDeg) : na());
        setStat(tvDataPosture,
                m.hasData && m.hasPosture ? ratioText(m.reasonableMillis, m.activeMillis) : na());
        setStat(tvDataFlex, m.hasData ? HomeFragment.shortDuration(m.flexMillis) : na());
        setStat(tvDataActive, m.hasData ? HomeFragment.shortDuration(m.activeMillis) : na());

        // 取今日 24 小时负荷数组，并生成 0~23 的横轴标签。
        float[] values = store != null ? store.hourlyLoad() : new float[24];
        String[] labels = new String[24];
        for (int i = 0; i < 24; i++) labels[i] = String.valueOf(i);

        // 检查是否至少有一个小时有负荷：全为 0 时传空数组，让图表显示空态文案。
        boolean any = false;
        for (float v : values) {
            if (v > 0f) {
                any = true;
                break;
            }
        }
        // 满量程 100，用于柱状图高度归一化。
        trendBars.setData(any ? values : new float[0], labels,
                context.getString(R.string.datav2_empty), 100f);
    }

    /**
     * 渲染「周/月」视图（近 N 天的日汇总）：
     * 1. 从仓库取历史记录；2. 累加各项指标并按活跃时长加权平均角度；
     * 3. 更新四项统计与趋势柱状图；无记录或无有效数据时全部回退为 "--" 与空图。
     *
     * @param days 7 表示周视图，30 表示月视图
     */
    private void renderRange(int days) {
        // 取最近 days 天的每日记录；store 为空时按无数据处理。
        List<DailyRecord> list = store != null ? store.history(days) : null;
        // 根据天数决定范围名称（周 / 月），用于副标题。
        String label = context.getString(days == 7
                ? R.string.datav2_range_week : R.string.datav2_range_month);

        // 情况一：完全没有任何历史记录 → 清零所有统计并显示空态图表。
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

        // 有条目时，副标题显示「范围 · 起始日期 — 结束日期」。
        tvRangeSub.setText(context.getString(R.string.datav2_sub_fmt,
                label + " · " + list.get(0).shortKey() + " — " + list.get(list.size() - 1).shortKey()));

        // ---- 汇总累加器 ----
        /** 平均角度的加权分子：Σ(avgDeg × 活跃时长)，用 double 防止长时间累加溢出精度。 */
        double sumAvgWeighted = 0d;
        /** 加权用活跃时长总和（每小时至少按 1ms 计，避免除零）。 */
        long sumActive = 0L;
        /** 屈曲时长总和。 */
        long sumFlex = 0L;
        /** 姿态合理时长总和。 */
        long sumReasonable = 0L;
        /** 未经 Math.max 处理的原始活跃时长总和，用于计算姿态合理率的分母。 */
        long sumActiveRaw = 0L;
        /** 是否至少有一天存在有效数据。 */
        boolean hasAny = false;

        // 图表数据：每天一根柱，值为当天的负荷分；标签为短日期。
        float[] values = new float[list.size()];
        String[] labels = new String[list.size()];

        // 遍历每一天，只累加 hasData 为真的记录；无数据的日期柱值为 0 且不参与统计。
        for (int i = 0; i < list.size(); i++) {
            DailyRecord d = list.get(i);
            labels[i] = d.shortKey();
            if (d.hasData) {
                hasAny = true;
                values[i] = d.loadScore;
                // 平均角度按活跃时长加权；activeMillis 至少按 1 计，保证只有 1ms 记录也能参与。
                sumAvgWeighted += d.avgDeg * (double) Math.max(1L, d.activeMillis);
                sumActive += Math.max(1L, d.activeMillis);
                sumFlex += d.flexMillis;
                sumReasonable += d.reasonableMillis;
                sumActiveRaw += d.activeMillis;
            }
        }

        // 情况二：有日期条目但全都 hasData=false → 与完全无数据一样显示 "--" 和空柱图（保留日期标签）。
        if (!hasAny) {
            setStat(tvDataAvg, na());
            setStat(tvDataPosture, na());
            setStat(tvDataFlex, na());
            setStat(tvDataActive, na());
            trendBars.setData(new float[0], labels,
                    context.getString(R.string.datav2_empty), 100f);
            return;
        }

        // ---- 用汇总结果计算四项统计 ----
        // 加权平均角度：加权和 ÷ 加权时长；时长异常时为 0。
        float avg = sumActive > 0 ? (float) (sumAvgWeighted / sumActive) : 0f;
        setStat(tvDataAvg, String.format(Locale.CHINA, "%.0f°", avg));
        // 姿态合理率 = 合理时长 / 原始活跃时长。
        setStat(tvDataPosture, ratioText(sumReasonable, sumActiveRaw));
        // 屈曲时长、活跃时长沿用首页统一的紧凑时长格式（加权用的 sumActive，与平均角度口径一致）。
        setStat(tvDataFlex, HomeFragment.shortDuration(sumFlex));
        setStat(tvDataActive, HomeFragment.shortDuration(sumActive));
        // 最后刷新趋势柱状图。
        trendBars.setData(values, labels, context.getString(R.string.datav2_empty), 100f);
    }

    /** 安全地给 TextView 设置文本（视图为空时什么都不做）。 */
    private void setStat(TextView v, String text) {
        if (v != null) v.setText(text);
    }

    /** 姿态合理时长 / 采样时长 → 「62%」；没有姿态数据返回 "--"。 */
    private String ratioText(long reasonableMillis, long activeMillis) {
        // 分母或分子非正都视为没有有效姿态数据。
        if (activeMillis <= 0L || reasonableMillis <= 0L) return na();
        // 比例上限钳到 100%，避免个别脏数据导致超过 100%。
        float ratio = Math.min(1f, reasonableMillis / (float) activeMillis);
        return String.format(Locale.CHINA, "%.0f%%", ratio * 100f);
    }

    /** 统一的「无数据」占位文案（"--"）。 */
    private String na() {
        return context.getString(R.string.common_na);
    }
}
