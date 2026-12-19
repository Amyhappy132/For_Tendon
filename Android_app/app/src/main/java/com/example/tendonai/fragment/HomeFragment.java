package com.example.tendonai.fragment;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.example.tendonai.R;
import com.example.tendonai.data.HomeAiAdvice;
import com.example.tendonai.data.Metrics;
import com.example.tendonai.data.MetricsStore;
import com.google.android.material.progressindicator.CircularProgressIndicator;

import java.text.SimpleDateFormat;
import java.util.Date;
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

    // ---- 核心依赖 ----
    /** 指标仓库，onStart 时注册观察者、onStop 时注销，避免页面不可见时空跑刷新。 */
    private MetricsStore store;
    /** 原「数据」Tab 的内容，作为首页底部的看板区块。 */
    private HomeDataBoard dataBoard;

    // ---- 连接状态卡片相关视图 ----
    /** 左上角实时角度环形进度条（0~90° 映射到 0~100%）。 */
    private CircularProgressIndicator ringAngle;
    /** 连接状态指示小圆点（绿=在收数据，灰=离线/停滞）。 */
    private View dotLink;
    /** 实时角度数值。 */
    private TextView tvAngleValue;
    /** 实时角度档位标签（过屈 / 屈曲 / 轻度 / 伸直）。 */
    private TextView tvAngleTag;
    /** 连接状态文字（在线 / 链路在但无数据 / 离线）。 */
    private TextView tvLinkState;
    /** 连接状态右侧附加信息：在线时显示收帧数，离线时显示「去连接」。 */
    private TextView tvLinkMeta;

    // ---- 今日统计卡片相关视图 ----
    /** 今日平均角度。 */
    private TextView tvAvgAngle;
    /** 今日最大活动度 ROM。 */
    private TextView tvRom;
    /** 今日屈曲累计时长。 */
    private TextView tvFlexTime;
    /** 今日负荷指数数值。 */
    private TextView tvLoadScore;
    /** 负荷指数等级提示文案。 */
    private TextView tvLoadHint;
    /** 今日建议主文案（AI 建议优先，本地规则兜底）。 */
    private TextView tvAdvice0;
    /** 今日建议明细行（活跃时长 / 屈曲时长 / 平均角度）。 */
    private TextView tvAdvice1;
    /** 建议来源标签（「思考中…」/「AI 建议」/「本地建议」）。 */
    private TextView tvAdviceTag;
    /** 负荷指数进度条。 */
    private ProgressBar barLoad;

    // ---- 今日建议：远端模型（1.ariseserver.lol）生成 + 本地规则建议兜底 ----
    /** 远端模型回复是推理模型，可能十几秒；同一天同一指标签名只请求一次，失败 60 秒后再试。 */
    private static final long AI_MIN_INTERVAL_MS = 45_000L;
    /** AI 请求失败后的重试冷却时间（同一指标签名 60 秒内不重复请求）。 */
    private static final long AI_RETRY_MS = 60_000L;
    /** 「思考中」标签的省略号动画帧。 */
    private static final String[] THINK_DOTS = {"", ".", "..", "..."};
    /** 主线程 Handler，用于驱动「思考中…」的省略号轮播动画。 */
    private final Handler adviceHandler = new Handler(Looper.getMainLooper());
    /** 当前省略号动画帧下标，每 450ms 自增一次并取模。 */
    private int tagPhase = 0;
    /** 当前展示/缓存的 AI 建议；null 表示还在用本地规则建议。 */
    private String aiAdviceText;
    /** 当前 aiAdviceText 对应的指标签名，用于判断是否需要重新请求。 */
    private String aiAdviceSig = "";
    /** 当前建议所属日期（yyyy-MM-dd）；跨天后重置当天所有 AI 建议状态。 */
    private String adviceDay = "";
    /** 本地规则生成的建议文案，AI 未返回或失败时兜底显示。 */
    private String localAdvice;
    /** 最近一帧数据计算出的指标签名（AI 回复期间数据可能变化，用它记账最新签名）。 */
    private String latestSig = "";
    /** 是否有 AI 请求正在路上（防止重复并发请求）。 */
    private boolean advicePending;
    /** 当前进行中的 AI 请求对应的指标签名。 */
    private String advicePendingSig = "";
    /** 上一次发起 AI 请求的时间戳，用于 45 秒节流。 */
    private long adviceLastReqAt;
    /** 上一次 AI 请求失败的时间戳，用于 60 秒重试冷却。 */
    private long adviceFailAt;
    /** 上一次失败请求对应的指标签名。 */
    private String adviceFailSig = "";
    /** 「思考中…」动画任务：请求期间每 450ms 更新一次标签上的点数。 */
    private final Runnable tagTask = new Runnable() {
        @Override
        public void run() {
            // 请求已结束或视图已销毁时停止动画。
            if (!advicePending || tvAdviceTag == null) return;
            // 轮换省略号帧并更新标签文字。
            tagPhase = (tagPhase + 1) % THINK_DOTS.length;
            tvAdviceTag.setText(getString(R.string.home_advice_tag_thinking) + THINK_DOTS[tagPhase]);
            // 继续下一帧。
            adviceHandler.postDelayed(this, 450L);
        }
    };

    // ---- 姿态评估卡片视图 ----
    /** 姿态状态指示小圆点。 */
    private View dotPosture;
    /** 姿态结论文案（合理 / 需留意 / 不良）。 */
    private TextView tvPostureVerdict;
    /** 触发该结论的原因说明（哪一维越界最严重）。 */
    private TextView tvPostureReason;
    /** 当前 roll 角度。 */
    private TextView tvPostureRoll;
    /** 当前 pitch 角度。 */
    private TextView tvPosturePitch;
    /** 姿态合理时长占比。 */
    private TextView tvPostureRatio;

    // ---- 角度分布区间（5 个区间，各一根柱 + 一个百分比文本）----
    /** 5 个角度区间的进度条。 */
    private final ProgressBar[] distBars = new ProgressBar[5];
    /** 5 个角度区间对应的百分比文本。 */
    private final TextView[] distTexts = new TextView[5];

    /** 无参构造：指定布局为 fragment_home。 */
    public HomeFragment() {
        super(R.layout.fragment_home);
    }

    /**
     * 视图创建完成：绑定所有子视图、挂载点击事件，并初始化底部数据看板。
     */
    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        // ---- 绑定连接状态与统计卡片视图 ----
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
        tvAdviceTag = view.findViewById(R.id.tvAdviceTag);
        barLoad = view.findViewById(R.id.barLoad);

        // ---- 绑定姿态评估卡片视图 ----
        dotPosture = view.findViewById(R.id.dotPosture);
        tvPostureVerdict = view.findViewById(R.id.tvPostureVerdict);
        tvPostureReason = view.findViewById(R.id.tvPostureReason);
        tvPostureRoll = view.findViewById(R.id.tvPostureRoll);
        tvPosturePitch = view.findViewById(R.id.tvPosturePitch);
        tvPostureRatio = view.findViewById(R.id.tvPostureRatio);

        // ---- 绑定 5 个角度分布区间的进度条 ----
        distBars[0] = view.findViewById(R.id.barDist0);
        distBars[1] = view.findViewById(R.id.barDist1);
        distBars[2] = view.findViewById(R.id.barDist2);
        distBars[3] = view.findViewById(R.id.barDist3);
        distBars[4] = view.findViewById(R.id.barDist4);

        // ---- 绑定 5 个角度分布区间的百分比文本 ----
        distTexts[0] = view.findViewById(R.id.tvDist0);
        distTexts[1] = view.findViewById(R.id.tvDist1);
        distTexts[2] = view.findViewById(R.id.tvDist2);
        distTexts[3] = view.findViewById(R.id.tvDist3);
        distTexts[4] = view.findViewById(R.id.tvDist4);

        // 点击连接卡片：切到「手环」Tab（并直接进入搜索页），把离线用户引导去连接设备。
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

    /**
     * 页面可见：拿到仓库实例并注册观察者，开始接收 1Hz 指标回调。
     */
    @Override
    public void onStart() {
        super.onStart();
        store = MetricsStore.get(requireContext());
        store.addObserver(this);
    }

    /**
     * 页面不可见：注销观察者，防止后台继续刷新 UI。
     */
    @Override
    public void onStop() {
        super.onStop();
        if (store != null) store.removeObserver(this);
    }

    /**
     * 销毁视图：停掉「思考中」动画并复位请求标记，避免 Handler 持有已销毁视图造成泄漏。
     */
    @Override
    public void onDestroyView() {
        adviceHandler.removeCallbacks(tagTask);
        advicePending = false;
        super.onDestroyView();
    }

    // ============================================================
    // 渲染
    // ============================================================

    /**
     * 指标仓库的核心回调：每收到一帧新数据（或状态变化）就会在主线程被调用一次，
     * 本方法负责把这一帧 {@link Metrics} 映射到首页所有区块的 UI 上。
     *
     * 这个方法很长，按区块分成几段：
     * 1. 生命周期保护 → 2. 计算在线/是否在收帧 → 3. 连接状态 →
     * 4. 实时角度环形图 → 5. 三个统计 → 6. 负荷指数 → 7. 角度分布 →
     * 8. 姿态评估 → 9. 今日建议 → 10. 底部数据看板。
     *
     * @param m 最新的指标聚合结果（可能 hasData=false，表示还没收到有效帧）
     */
    @Override
    public void onMetrics(@NonNull Metrics m) {
        // 心跳/节流通知可能排在 onStop 之后才执行到主线程：此时 Fragment 已 detach，
        // getString()/requireContext() 会抛 IllegalStateException 直接闪退。
        if (!isAdded() || getView() == null || ringAngle == null) return;

        // 「连着」和「真在收数据」是两件事：固件侧 I2C 掉线时链路还在，但不再发包。
        // online = BLE 连接就绪；streaming = 近期确实有帧到达。
        boolean online = store != null && store.isReady();
        // 这时如果继续显示最后一个角度，会被当成实时数据（用户会以为手腕还那样）。
        boolean streaming = online && store.isStreaming();

        // ---- 1. 连接状态 ----
        // 圆点：正在收帧显示绿色，否则灰色。
        dotLink.setBackgroundResource(streaming ? R.drawable.bg_dot_green : R.drawable.bg_dot_gray);
        // 状态文案区分三种：在线收帧 / 链路在但停滞 / 离线。
        tvLinkState.setText(streaming ? R.string.homev2_conn_online
                : (online ? R.string.homev2_conn_stalled : R.string.homev2_conn_offline));
        // 没连上时，右侧不再挂一个没意义的 "--"：写成「去连接」并把颜色提到主色，
        // 让这一行看起来就是个能点的入口（点了会切到「手环连接」并直接开搜索页）。
        if (online) {
            // 在线：有数据时显示累计收帧数，没数据时显示 "--"，颜色用弱化的三级文字色。
            tvLinkMeta.setText(m.hasData
                    ? getString(R.string.homev2_frames_fmt, m.frames)
                    : getString(R.string.common_na));
            tvLinkMeta.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_tertiary));
        } else {
            // 离线：显示主色的「去连接」引导文案。
            tvLinkMeta.setText(R.string.home_link_go);
            tvLinkMeta.setTextColor(ContextCompat.getColor(requireContext(), R.color.primary));
        }

        // ---- 2. 实时角度（只有真实在收帧才认为"实时"）----
        boolean live = streaming && m.hasData;
        float deg = m.currentDeg;
        // 环形进度：当前角度 / 90°，钳到 0~1 后转成 0~100 的整数；非实时状态直接归零。
        ringAngle.setProgressCompat(
                live ? Math.round(Math.min(1f, deg / RING_MAX_DEG) * 100f) : 0, true);
        // 中间大数字：实时显示角度（取整），否则显示 "--"。
        tvAngleValue.setText(live
                ? String.format(Locale.CHINA, "%.0f", deg)
                : getString(R.string.common_na));
        // 角度档位标签：按角度大小映射到对应文案，非实时显示 "--"。
        tvAngleTag.setText(live
                ? getString(angleTag(deg))
                : getString(R.string.common_na));

        // ---- 3. 三个统计（平均角度 / 活动度 ROM / 屈曲时长）----
        // 有数据才显示数值，否则统一 "--"。
        tvAvgAngle.setText(m.hasData
                ? String.format(Locale.CHINA, "%.0f°", m.avgDeg)
                : getString(R.string.common_na));
        tvRom.setText(m.hasData
                ? String.format(Locale.CHINA, "%.0f°", m.rom)
                : getString(R.string.common_na));
        tvFlexTime.setText(m.hasData ? shortDuration(m.flexMillis) : getString(R.string.common_na));

        // ---- 4. 负荷指数（数值 + 进度条 + 等级提示）----
        tvLoadScore.setText(m.hasData
                ? String.format(Locale.CHINA, "%.0f", m.loadScore)
                : getString(R.string.common_na));
        // 进度条按负荷分取整，无数据时为 0。
        barLoad.setProgress(m.hasData ? Math.round(m.loadScore) : 0);
        // 提示文案由 loadLevel()（0~3 档）映射得到。
        tvLoadHint.setText(m.hasData
                ? getString(loadHint(m.loadLevel()))
                : getString(R.string.common_na));

        // ---- 5. 角度分布（5 个区间）----
        for (int i = 0; i < 5; i++) {
            // bucketRatio(i) 返回该区间的时长占比（0~1）。
            float ratio = m.bucketRatio(i);
            // 进度条用百分比整数。
            distBars[i].setProgress(Math.round(ratio * 100f));
            // 文本显示取整百分比；无数据时显示 "--"。
            distTexts[i].setText(m.hasData
                    ? String.format(Locale.CHINA, "%.0f%%", ratio * 100f)
                    : getString(R.string.common_na));
        }

        // ---- 6. 姿态评估（roll / pitch）----
        // 只有在线且收到 v2 帧时才下结论：离线时显示上一次的结论会误导。
        boolean postureReady = streaming && m.hasData && m.hasPosture;
        if (postureReady) {
            // 姿态等级：0 合理 / 1 需留意 / 2 不良，对应 绿 / 黄 / 红 三种状态色。
            int level = m.postureLevel();
            int colorRes = level == Metrics.POSTURE_BAD
                    ? R.color.pain
                    : (level == Metrics.POSTURE_WARN ? R.color.tcm : R.color.dot_green);
            int color = ContextCompat.getColor(requireContext(), colorRes);

            // 圆点、结论文字统一使用该状态色。
            dotPosture.setBackgroundTintList(ColorStateList.valueOf(color));
            tvPostureVerdict.setTextColor(color);
            // 结论文案 + 越界最严重维度的原因说明。
            tvPostureVerdict.setText(getString(verdictRes(level)));
            tvPostureReason.setText(reasonText(m));
            // roll / pitch 当前角度，以及合理姿态时长占比。
            tvPostureRoll.setText(getString(R.string.posture_deg_fmt, m.currentRoll));
            tvPosturePitch.setText(getString(R.string.posture_deg_fmt, m.currentPitch));
            tvPostureRatio.setText(getString(R.string.posture_ratio_fmt,
                    Math.round(m.postureRatio() * 100f)));
        } else {
            // 无姿态数据：全部回到灰色的 "--" 空闲态。
            int idle = ContextCompat.getColor(requireContext(), R.color.text_tertiary);
            dotPosture.setBackgroundTintList(ColorStateList.valueOf(idle));
            tvPostureVerdict.setTextColor(idle);
            tvPostureVerdict.setText(getString(R.string.common_na));
            // 如果收到了数据但帧里没有姿态字段，说明是旧固件，单独提示 legacy 文案。
            tvPostureReason.setText(m.hasData && !m.hasPosture
                    ? getString(R.string.posture_legacy)
                    : getString(R.string.common_na));
            tvPostureRoll.setText(getString(R.string.common_na));
            tvPosturePitch.setText(getString(R.string.common_na));
            tvPostureRatio.setText(getString(R.string.common_na));
        }

        // ---- 7. 建议：先立即显示本地规则建议，远端模型生成后无缝替换为 AI 建议 ----
        if (m.hasData) {
            renderAdvice(m);
        } else {
            // 没数据：清掉本地建议缓存，建议区全部显示 "--" 与「本地建议」标签。
            localAdvice = null;
            tvAdvice0.setText(R.string.common_na);
            tvAdvice1.setText(R.string.common_na);
            tvAdviceTag.setText(R.string.home_advice_tag_local);
        }

        // ---- 8. 底部数据看板跟随同一帧数据刷新，不单独注册 Observer ----
        if (dataBoard != null) dataBoard.render(m);
    }

    // ============================================================
    // 今日建议（AI + 本地兜底）
    // ============================================================

    /**
     * 渲染今日建议区：
     * - 先根据负荷档位生成一条本地规则建议（立即可显示，也是 AI 失败时的兜底）；
     * - 跨天时清空所有 AI 建议状态与缓存；
     * - 计算当前指标签名，命中本地缓存则直接采用；
     * - 满足节流条件时异步请求远端模型，返回后替换为 AI 建议。
     *
     * @param m 当前帧的指标聚合结果
     */
    private void renderAdvice(Metrics m) {
        final android.content.Context ctx = requireContext();
        // 本地规则建议：按负荷档位选文案。
        localAdvice = getString(adviceText(m.loadLevel()));
        // 第二行明细：活跃时长 / 屈曲时长 / 平均角度，始终来自实时数据。
        tvAdvice1.setText(getString(R.string.homev2_advice_detail_fmt,
                shortDuration(m.activeMillis),
                shortDuration(m.flexMillis),
                m.avgDeg));

        // 取今天的日期字符串；如果和上次渲染不在同一天，说明跨天了，重置全部 AI 建议状态。
        String day = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date());
        if (!day.equals(adviceDay)) {
            adviceDay = day;
            aiAdviceText = null;
            aiAdviceSig = "";
            adviceFailAt = 0L;
            adviceFailSig = "";
            adviceLastReqAt = 0L;
            advicePending = false;
            advicePendingSig = "";
            adviceHandler.removeCallbacks(tagTask);
        }

        // 根据当前数据算一个粗粒度签名，只有签名变化才值得重新问模型。
        String sig = adviceSignature(m);
        latestSig = sig;
        // 同一天同一份数据：直接命中本机缓存，不用再等模型
        String cached = HomeAiAdvice.cached(ctx, day, sig);
        if (!cached.isEmpty() && !sig.equals(aiAdviceSig)) {
            aiAdviceText = cached;
            aiAdviceSig = sig;
        }
        // 尝试发起（或跳过）远端请求；真正的网络调用是异步的，不阻塞这里。
        maybeRequestAdvice(ctx, m, sig, day);

        // 主文案：有 AI 建议用 AI 的，否则用本地规则建议。
        tvAdvice0.setText(aiAdviceText != null ? aiAdviceText : localAdvice);
        // 来源标签：请求中显示动态省略号；否则显示「AI 建议」或「本地建议」。
        if (advicePending) {
            tvAdviceTag.setText(getString(R.string.home_advice_tag_thinking) + THINK_DOTS[tagPhase]);
        } else {
            adviceHandler.removeCallbacks(tagTask);
            tvAdviceTag.setText(aiAdviceText != null
                    ? R.string.home_advice_tag_ai : R.string.home_advice_tag_local);
        }
    }

    /**
     * 指标签名：负荷档位 / 负荷指数每 10 分一档 / 姿态档位 / 屈曲累计每 10 分钟一档。
     * 只有这些粗粒度状态变化才重新问模型，避免每帧都发请求。
     */
    private static String adviceSignature(Metrics m) {
        // 姿态档位：没有姿态数据时用 -1 表示，与正常档位区分开。
        int posture = m.hasPosture ? m.postureLevel() : -1;
        // 屈曲累计按 10 分钟（600000ms）分桶。
        int flexBucket = (int) (m.flexMillis / 600000L);
        // 负荷指数按 10 分一档四舍五入。
        int loadBucket = Math.round(m.loadScore / 10f);
        // 四段拼成字符串签名，任一维度跨档位即视为新状态。
        return m.loadLevel() + "-" + loadBucket + "-" + posture + "-" + flexBucket;
    }

    /**
     * 判断是否需要向远端模型发起今日建议请求，满足条件时异步发起。
     *
     * 以下任一情况直接跳过（保持本地/缓存建议）：
     * 视图未就绪、已有请求在途、当前签名已拿到过 AI 建议、配额/开关不可用、
     * 距离上次请求不足 45 秒、同一失败签名仍在 60 秒冷却期内。
     */
    private void maybeRequestAdvice(android.content.Context ctx, Metrics m, String sig, String day) {
        // 视图已销毁/未附着时不发请求，避免回调更新空视图。
        if (!isAdded() || getView() == null) return;
        // 已有请求在途，不并发重复请求。
        if (advicePending) return;
        // 当前签名已经有对应的 AI 建议，不必再问。
        if (sig.equals(aiAdviceSig)) return;
        // 远端服务开关或当日调用额度不足时跳过。
        if (!HomeAiAdvice.canRequest(ctx)) return;
        long now = System.currentTimeMillis();
        // 请求节流：两次请求至少间隔 45 秒。
        if (now - adviceLastReqAt < AI_MIN_INTERVAL_MS) return;
        // 同一签名失败后 60 秒内不重试，避免模型异常时频繁打请求。
        if (sig.equals(adviceFailSig) && now - adviceFailAt < AI_RETRY_MS) return;

        // ---- 进入请求中状态：打标记并启动「思考中…」省略号动画 ----
        advicePending = true;
        advicePendingSig = sig;
        adviceLastReqAt = now;
        tagPhase = 0;
        adviceHandler.removeCallbacks(tagTask);
        adviceHandler.postDelayed(tagTask, 450L);

        // 用 ApplicationContext 发请求，避免持有 Fragment/Activity 导致内存泄漏。
        final android.content.Context app = ctx.getApplicationContext();
        // 异步请求远端模型，回调在主线程执行。
        HomeAiAdvice.request(app, m, (advice, error) -> {
            // 回调到达时页面可能已销毁，先做保护再碰视图。
            if (!isAdded() || getView() == null) return;
            advicePending = false;
            adviceHandler.removeCallbacks(tagTask);
            if (advice != null && !advice.isEmpty()) {
                // ---- 成功：更新展示并缓存 ----
                aiAdviceText = advice;
                // 以当前最新指标签名记账：模型回复期间数据略有变化也不再连环重发
                aiAdviceSig = latestSig != null && !latestSig.isEmpty() ? latestSig : advicePendingSig;
                // 清空失败冷却记录。
                adviceFailAt = 0L;
                adviceFailSig = "";
                // 按「发起请求时的签名」写入本机缓存，下次同日同签名可直接命中。
                HomeAiAdvice.save(app, day, advicePendingSig, advice);
                tvAdvice0.setText(advice);
                tvAdviceTag.setText(R.string.home_advice_tag_ai);
            } else {
                // ---- 失败（含超时/解析失败，error 里是错误信息）----
                // 记录失败时间与签名，进入 60 秒冷却；回退显示本地规则建议。
                adviceFailAt = System.currentTimeMillis();
                adviceFailSig = advicePendingSig;
                if (localAdvice != null) tvAdvice0.setText(localAdvice);
                tvAdviceTag.setText(R.string.home_advice_tag_local);
            }
        });
    }

    /** 0 合理 / 1 需留意 / 2 不良 → 文案。 */
    private int verdictRes(int level) {
        if (level == Metrics.POSTURE_BAD) return R.string.posture_bad;
        if (level == Metrics.POSTURE_WARN) return R.string.posture_warn;
        return R.string.posture_ok;
    }

    /** 挑越界最严重的那一维作为提示理由。 */
    private String reasonText(Metrics m) {
        // worstIssue() 返回当前越界最严重的维度：屈曲 / roll / pitch / 无问题。
        switch (m.worstIssue()) {
            case Metrics.ISSUE_FLEX:
                // 屈曲越界：用角度绝对值展示。
                return getString(R.string.posture_reason_flex, Math.abs(m.currentDeg));
            case Metrics.ISSUE_ROLL:
                // roll 越界。
                return getString(R.string.posture_reason_roll, m.currentRoll);
            case Metrics.ISSUE_PITCH:
                // pitch 越界。
                return getString(R.string.posture_reason_pitch, m.currentPitch);
            default:
                // 没有维度越界：显示姿态良好原因。
                return getString(R.string.posture_reason_ok);
        }
    }

    /**
     * 按当前角度返回实时档位文案资源：过屈 / 屈曲 / 轻度 / 伸直。
     */
    private int angleTag(float deg) {
        // 达到高危阈值 → 过屈。
        if (deg >= Metrics.HIGH_THRESHOLD) return R.string.homev2_tag_over;
        // 达到屈曲阈值 → 屈曲。
        if (deg >= Metrics.FLEX_THRESHOLD) return R.string.homev2_tag_flex;
        // 15° 以上但未到屈曲阈值 → 轻度。
        if (deg >= 15f) return R.string.homev2_tag_light;
        // 其余视为接近伸直。
        return R.string.homev2_tag_straight;
    }

    /** 负荷等级 0~3 → 对应提示文案资源。 */
    private int loadHint(int level) {
        switch (level) {
            case 1: return R.string.homev2_load_hint_1;
            case 2: return R.string.homev2_load_hint_2;
            case 3: return R.string.homev2_load_hint_3;
            default: return R.string.homev2_load_hint_0;
        }
    }

    /** 负荷等级 0~3 → 对应本地建议文案资源。 */
    private int adviceText(int level) {
        switch (level) {
            case 1: return R.string.homev2_advice_mid;
            case 2: return R.string.homev2_advice_high;
            case 3: return R.string.homev2_advice_over;
            default: return R.string.homev2_advice_low;
        }
    }

    /**
     * 1 分 20 秒 / 2 时 05 分 这类紧凑写法。
     * 规则：不足 1 分钟显示秒；不足 1 小时显示「分 [秒]」（整分省略秒）；超过 1 小时显示「时 分」。
     */
    static String shortDuration(long ms) {
        // 非正时长统一显示 "0 秒"。
        if (ms <= 0) return "0 秒";
        long sec = ms / 1000L;
        // 1 分钟以内：只显示秒。
        if (sec < 60) return String.format(Locale.CHINA, "%d 秒", sec);
        long min = sec / 60L;
        // 1 小时以内：显示分，余秒非 0 时补两位秒。
        if (min < 60) {
            long rest = sec % 60L;
            return rest == 0
                    ? String.format(Locale.CHINA, "%d 分", min)
                    : String.format(Locale.CHINA, "%d 分 %02d 秒", min, rest);
        }
        // 超过 1 小时：显示「时 分」，秒被省略。
        return String.format(Locale.CHINA, "%d 时 %02d 分", min / 60L, min % 60L);
    }
}
