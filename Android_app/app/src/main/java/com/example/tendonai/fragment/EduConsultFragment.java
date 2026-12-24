package com.example.tendonai.fragment;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.interpolator.view.animation.FastOutSlowInInterpolator;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.example.tendonai.ArticleDetailActivity;
import com.example.tendonai.BuildConfig;
import com.example.tendonai.MainActivity;
import com.example.tendonai.VideoDetailActivity;
import com.example.tendonai.R;
import com.example.tendonai.ai.ChatMessage;
import com.example.tendonai.ai.DeepSeekClient;
import com.example.tendonai.ble.BleProtocol;
import com.example.tendonai.data.AiMetricsSummary;
import com.example.tendonai.data.BackendClient;
import com.example.tendonai.data.BackendConfig;
import com.example.tendonai.data.ConsultApi;
import com.example.tendonai.data.ConsultCloud;
import com.example.tendonai.data.ConsultMessage;
import com.example.tendonai.data.ConsultSession;
import com.example.tendonai.data.ConsultStore;
import com.example.tendonai.data.DailyRecord;
import com.example.tendonai.data.EduContent;
import com.example.tendonai.data.EduContentRepository;
import com.example.tendonai.data.EduRecommendation;
import com.example.tendonai.data.LanClient;
import com.example.tendonai.data.Metrics;
import com.example.tendonai.data.MetricsStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 第三页：科普 + 咨询分屏页。
 *
 * 设计要点：
 *   1. 根 LinearLayout(vertical) 把 eduScroll(科普) 与 consultPanel(咨询) 放进同一个容器，
 *      两者用 layout_weight 按分屏比例分配高度；中间的 splitHandle 既是分隔条，
 *      也是右端半露的「咨询」小窗 splitToggle：
 *      - 上下拖动把手 → 连续调节科普/咨询比例，松手吸附到四档（纯科普 / 小咨询 / 均衡 / 纯咨询）；
 *      - 轻点把手 → 在科普全屏与咨询全屏之间一键切换；
 *   2. 咨询区非对话内容（标题、AI/人工切换、模式提示、医生栏、云同步状态、快捷问题）
 *      统一收进 consultOptions，小咨询窗时自动折叠，常驻栏提供「展开选项」手动控制，
 *      把空间尽量留给 recyclerMessages 与输入栏；
 *   3. 登录（同意上传）入口已迁到「我的」页 ProfileFragment；
 *   4. AI 与人工共用一条消息流，顶部只切换「下一条由谁回复」，
 *      切换时上下文（历史消息）原样保留，"转人工"不会丢对话。
 */
public class EduConsultFragment extends Fragment {

    private static final int MODE_AI = 0;
    private static final int MODE_HUMAN = 1;
    /** 分屏比例在 SharedPreferences 里的 key；沿用旧值，避免升级后丢失已保存比例。 */
    private static final String PREF_SPLIT_SHARE = "split_chat_share";

    private ConsultSession session;
    private ConsultStore store;
    private List<ConsultMessage> messages;
    private MessageAdapter adapter;
    private int mode = MODE_AI;
    private DeepSeekClient deepSeek;

    /** AI 咨询的系统提示词：只谈手腕健康，不做诊断、不给处方。 */
    private static final String AI_SYSTEM_PROMPT =
            "你是\"腱鞘AI助手\"，服务于腱鞘炎的预防与康复。"
            + "只回答与手腕健康、康复训练、休息节奏、护腕设备使用相关的问题。"
            + "要求：1) 不做医学诊断、不开具处方；"
            + "2) 给出可执行建议（动作、时长、频率）；"
            + "3) 出现持续剧痛、麻木、红肿发热时，明确建议尽快就医；"
            + "4) 中文回答，简洁分点，避免夸大。";

    /** 分屏吸附档位：咨询区占可用高度的比例（纯科普 / 小咨询窗 / 均衡分屏 / 纯咨询）。 */
    private static final float[] SPLIT_SNAPS = {0f, 0.34f, 0.58f, 1f};
    private static final int SNAP_EDU_ONLY = 0;
    private static final int SNAP_CHAT_SMALL = 1;
    private static final int SNAP_BALANCED = 2;
    private static final int SNAP_CHAT_ONLY = 3;

    private View consultPanel;
    private View eduScroll;
    private View splitRoot;
    private View splitHandle;
    private View consultOptions;
    private TextView btnToggleConsultOptions;
    private float consultShare = 0f; // 咨询区占比 0..1
    private int splitSnapIndex = SNAP_EDU_ONLY;
    private boolean optionsCollapsed = true;
    private ValueAnimator splitAnimator;
    private View splitToggle;
    private TextView tvSplitToggle;
    private LinearLayout videoRow;
    private LinearLayout articleList;
    private TextView tvEduEmpty;
    private EditText etEduSearch;
    /** 科普内容列表：首次来自本地缓存/内置兜底，随后由后端 /api/edu/content 刷新。 */
    private final java.util.List<EduContent> eduItems = new ArrayList<>();
    private String eduQuery = "";
    private View eduRecommendCard;
    private TextView tvEduRecommendReason;
    private TextView tvEduRecommendTitle;
    private EduContent recommendedContent;
    private View aiQuickBar;
    private View consultDoctorBar;
    private TextView tabConsultAi;
    private TextView tabConsultHuman;
    private TextView tvConsultModeHint;
    private TextView btnTransferHuman;
    private TextView tvConsultCloudStatus;
    private TextView tvConsultConsentState;
    private TextView tvConsultDoctor;
    private TextView btnPickConsultDoctor;
    private EditText etConsultInput;
    private RecyclerView recyclerMessages;

    /** AI 思考占位气泡（不写入本地存储）；thinkingIndex 指向它在 messages 中的位置。 */
    private static final String[] THINK_DOTS = {"", ".", "..", "..."};
    private final Handler thinkingHandler = new Handler(Looper.getMainLooper());
    private int thinkingIndex = -1;
    private int thinkingPhase = 0;
    private final Runnable thinkingTask = new Runnable() {
        @Override
        public void run() {
            if (thinkingIndex < 0 || thinkingIndex >= messages.size() || adapter == null) return;
            ConsultMessage old = messages.get(thinkingIndex);
            if (old.sender != ConsultMessage.SENDER_AI) {
                thinkingIndex = -1;
                return;
            }
            thinkingPhase = (thinkingPhase + 1) % THINK_DOTS.length;
            messages.set(thinkingIndex, new ConsultMessage(old.time, ConsultMessage.SENDER_AI,
                    getString(R.string.consult_ai_thinking) + THINK_DOTS[thinkingPhase]));
            adapter.notifyItemChanged(thinkingIndex);
            thinkingHandler.postDelayed(this, 450L);
        }
    };

    /** 医生回复靠轮询拉，5 秒一次，页面不可见时停掉。 */
    private static final long POLL_MS = 5000L;
    private final Handler pollHandler = new Handler(Looper.getMainLooper());
    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            pullDoctorReplies();
            pollHandler.postDelayed(this, POLL_MS);
        }
    };

    public EduConsultFragment() {
        super(R.layout.fragment_edu_consult);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        session = ConsultSession.get(requireContext());
        store = ConsultStore.get(requireContext());
        deepSeek = new DeepSeekClient();

        splitRoot = view.findViewById(R.id.splitRoot);
        eduScroll = view.findViewById(R.id.eduScroll);
        splitHandle = view.findViewById(R.id.splitHandle);
        consultPanel = view.findViewById(R.id.consultPanel);
        consultOptions = view.findViewById(R.id.consultOptions);
        btnToggleConsultOptions = view.findViewById(R.id.btnToggleConsultOptions);
        splitToggle = view.findViewById(R.id.splitToggle);
        tvSplitToggle = view.findViewById(R.id.tvSplitToggle);
        videoRow = view.findViewById(R.id.videoRow);
        articleList = view.findViewById(R.id.articleList);
        tvEduEmpty = view.findViewById(R.id.tvEduEmpty);
        etEduSearch = view.findViewById(R.id.etEduSearch);
        eduRecommendCard = view.findViewById(R.id.eduRecommendCard);
        tvEduRecommendReason = view.findViewById(R.id.tvEduRecommendReason);
        tvEduRecommendTitle = view.findViewById(R.id.tvEduRecommendTitle);
        aiQuickBar = view.findViewById(R.id.aiQuickBar);
        consultDoctorBar = view.findViewById(R.id.consultDoctorBar);
        tabConsultAi = view.findViewById(R.id.tabConsultAi);
        tabConsultHuman = view.findViewById(R.id.tabConsultHuman);
        tvConsultModeHint = view.findViewById(R.id.tvConsultModeHint);
        btnTransferHuman = view.findViewById(R.id.btnTransferHuman);
        tvConsultCloudStatus = view.findViewById(R.id.tvConsultCloudStatus);
        tvConsultConsentState = view.findViewById(R.id.tvConsultConsentState);
        tvConsultDoctor = view.findViewById(R.id.tvConsultDoctor);
        btnPickConsultDoctor = view.findViewById(R.id.btnPickConsultDoctor);
        etConsultInput = view.findViewById(R.id.etConsultInput);
        recyclerMessages = view.findViewById(R.id.recyclerMessages);

        messages = store.load();
        if (messages.isEmpty()) {
            ConsultMessage welcome = new ConsultMessage(ConsultMessage.SENDER_SYSTEM,
                    getString(R.string.consult_sys_welcome));
            messages.add(welcome);
            store.append(welcome);
        }

        adapter = new MessageAdapter(messages);
        recyclerMessages.setLayoutManager(new LinearLayoutManager(requireContext()));
        recyclerMessages.setAdapter(adapter);
        recyclerMessages.scrollToPosition(messages.size() - 1);

        setupSplitHandle();
        btnToggleConsultOptions.setOnClickListener(v -> applyOptionsCollapsed(!optionsCollapsed));
        view.findViewById(R.id.btnCollapseConsult).setOnClickListener(v -> animateSplitTo(0f));
        setupEduInteractions();

        tabConsultAi.setOnClickListener(v -> switchMode(MODE_AI));
        tabConsultHuman.setOnClickListener(v -> switchMode(MODE_HUMAN));
        btnPickConsultDoctor.setOnClickListener(v -> pickDoctor());
        btnTransferHuman.setOnClickListener(v -> {
            switchMode(MODE_HUMAN);
            append(ConsultMessage.SENDER_SYSTEM, getString(R.string.consult_sys_transfer));
        });

        int[] aiQuickIds = {R.id.aiQuick1, R.id.aiQuick2, R.id.aiQuick3};
        int[] aiQuickTexts = {R.string.consult_quick1, R.string.consult_quick2, R.string.consult_quick3};
        for (int i = 0; i < aiQuickIds.length; i++) {
            final String q = getString(aiQuickTexts[i]);
            view.findViewById(aiQuickIds[i]).setOnClickListener(v -> {
                etConsultInput.setText(q);
                etConsultInput.setSelection(q.length());
            });
        }

        ((ImageButton) view.findViewById(R.id.btnSendConsult)).setOnClickListener(v -> send());

        applyModeStyle();
        refreshLoginUi();
        // 系统深色模式切换会重建 Activity / 新建 Fragment，从偏好里恢复上次分屏比例
        float savedShare = requireContext()
                .getSharedPreferences("tendonai_ui", Context.MODE_PRIVATE)
                .getFloat(PREF_SPLIT_SHARE, 0f);
        onSplitSettled(savedShare);
    }

    // ============================================================
    // 生命周期：只在本页可见时轮询医生回复
    // ============================================================

    @Override
    public void onResume() {
        super.onResume();
        pollHandler.removeCallbacks(pollTask);
        refreshLoginUi();
        if (session != null && session.isLoggedIn() && session.hasToken()
                && session.threadId() > 0) {
            pollHandler.postDelayed(pollTask, 800L);
        }
    }

    @Override
    public void onPause() {
        pollHandler.removeCallbacks(pollTask);
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        pollHandler.removeCallbacks(pollTask);
        thinkingHandler.removeCallbacks(thinkingTask);
        thinkingIndex = -1;
        if (splitAnimator != null) splitAnimator.cancel();
        // 释放 DeepSeek 的线程池，避免离开页面后还挂着连接
        if (deepSeek != null) deepSeek.shutdown();
        super.onDestroyView();
    }

    // ============================================================
    // 上下比例分屏：把手拖动吸附 + 轻点切换科普/咨询 + 咨询非对话区折叠
    // ============================================================

    /**
     * 分隔把手（含右侧半露「咨询」小窗）手势：
     * - 上下拖动：按手指位移实时改 eduScroll / consultPanel 的 layout_weight 实现比例分屏；
     *   松手按「甩动速度 + 最近档位」吸附到 SPLIT_SNAPS 四档。
     * - 轻点（位移 < touchSlop 且速度很小）：科普全屏 ↔ 咨询全屏一键切换。
     * 只监听条状把手，不与 eduScroll / recyclerMessages 自身的上下滚动抢手势。
     */
    private void setupSplitHandle() {
        final VelocityTracker tracker = VelocityTracker.obtain();
        splitHandle.setOnTouchListener(new View.OnTouchListener() {
            private float startY;
            private float startShare;
            private boolean tracking;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        if (splitAnimator != null) splitAnimator.cancel();
                        tracker.clear();
                        tracker.addMovement(e);
                        startY = e.getRawY();
                        startShare = consultShare;
                        tracking = true;
                        return true;

                    case MotionEvent.ACTION_MOVE:
                        tracker.addMovement(e);
                        float available = splitAvailableHeight();
                        if (available <= 0) return true;
                        // 上滑为正：咨询区变高、科普区变矮
                        setConsultShare(startShare + (startY - e.getRawY()) / available);
                        return true;

                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (!tracking) return true;
                        tracking = false;
                        tracker.addMovement(e);
                        tracker.computeCurrentVelocity(1000);
                        float upSpeed = -tracker.getYVelocity(); // 上滑为正
                        float moved = Math.abs(startY - e.getRawY());
                        int slop = ViewConfiguration.get(requireContext()).getScaledTouchSlop();
                        float target;
                        if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                            target = SPLIT_SNAPS[splitSnapIndex];
                        } else if (moved < slop && Math.abs(upSpeed) < 100f) {
                            // 轻点把手：在科普全屏与咨询全屏之间切换
                            target = consultShare >= 0.5f ? 0f : 1f;
                        } else if (upSpeed > 700f) {
                            target = SPLIT_SNAPS[Math.min(SPLIT_SNAPS.length - 1,
                                    nearestSnapIndex(consultShare) + 1)];
                        } else if (upSpeed < -700f) {
                            target = SPLIT_SNAPS[Math.max(0,
                                    nearestSnapIndex(consultShare) - 1)];
                        } else {
                            target = SPLIT_SNAPS[nearestSnapIndex(consultShare)];
                        }
                        animateSplitTo(target);
                        return true;

                    default:
                        return false;
                }
            }
        });
    }

    /** 根容器扣除把手高度后，可分配给科普与咨询的总高度。 */
    private float splitAvailableHeight() {
        return Math.max(1f, splitRoot.getHeight() - splitHandle.getLayoutParams().height);
    }

    /** 用 layout_weight 分配高度：科普 (1-share) : 咨询 share，输入框始终留在咨询区底部。 */
    private void setConsultShare(float share) {
        consultShare = Math.max(0f, Math.min(1f, share));
        LinearLayout.LayoutParams eduLp = (LinearLayout.LayoutParams) eduScroll.getLayoutParams();
        LinearLayout.LayoutParams consultLp = (LinearLayout.LayoutParams) consultPanel.getLayoutParams();
        eduLp.height = 0;
        consultLp.height = 0;
        eduLp.weight = 1f - consultShare;
        consultLp.weight = consultShare;
        eduScroll.setLayoutParams(eduLp);
        consultPanel.setLayoutParams(consultLp);
    }

    private int nearestSnapIndex(float share) {
        int best = 0;
        float min = Float.MAX_VALUE;
        for (int i = 0; i < SPLIT_SNAPS.length; i++) {
            float d = Math.abs(SPLIT_SNAPS[i] - share);
            if (d < min) {
                min = d;
                best = i;
            }
        }
        return best;
    }

    private void animateSplitTo(float targetShare) {
        if (splitAnimator != null) {
            splitAnimator.cancel();
            splitAnimator = null;
        }
        float from = consultShare;
        if (Math.abs(from - targetShare) < 0.001f) {
            onSplitSettled(targetShare);
            return;
        }
        splitAnimator = ValueAnimator.ofFloat(from, targetShare);
        splitAnimator.setDuration(260L);
        splitAnimator.setInterpolator(new FastOutSlowInInterpolator());
        splitAnimator.addUpdateListener(a -> setConsultShare((float) a.getAnimatedValue()));
        splitAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                onSplitSettled(targetShare);
            }
        });
        splitAnimator.start();
    }

    /** 吸附完成后同步档位、小窗文字、非对话区折叠状态与消息滚动。 */
    private void onSplitSettled(float share) {
        setConsultShare(share);
        requireContext().getSharedPreferences("tendonai_ui", Context.MODE_PRIVATE)
                .edit().putFloat(PREF_SPLIT_SHARE, consultShare).apply();
        splitSnapIndex = nearestSnapIndex(share);
        tvSplitToggle.setText(consultShare >= 0.5f
                ? R.string.split_toggle_to_edu : R.string.split_toggle_to_consult);
        // 只要不是「纯咨询」全屏，就自动折叠非对话内容，把分屏空间留给对话；
        // 仍可用常驻栏的「展开/折叠选项」手动覆盖。
        applyOptionsCollapsed(splitSnapIndex < SNAP_CHAT_ONLY);
        if (consultShare > 0f) {
            refreshLoginUi();
            recyclerMessages.scrollToPosition(messages.size() - 1);
        }
    }

    /** 折叠/展开咨询区除消息流与输入栏之外的全部内容。 */
    private void applyOptionsCollapsed(boolean collapsed) {
        optionsCollapsed = collapsed;
        consultOptions.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        btnToggleConsultOptions.setText(collapsed
                ? R.string.consult_options_expand : R.string.consult_options_collapse);
    }

    /** 登录入口在「我的」页：未登录时引导过去，不在这里弹登录框。 */
    private void goProfileToLogin() {
        toast(R.string.edu_login_first);
        if (requireActivity() instanceof MainActivity) {
            ((MainActivity) requireActivity()).openProfileTab();
        }
    }

    private void refreshLoginUi() {
        if (session == null || tvConsultCloudStatus == null) return;
        if (session.isLoggedIn()) {
            tvConsultConsentState.setText(getString(R.string.consult_consent_fmt,
                    timeText(session.consentAt())));
        } else {
            tvConsultConsentState.setText("");
        }
        tvConsultCloudStatus.setText(ConsultCloud.syncStatusRes(requireContext(), session));
        refreshDoctorBar();
    }

    // ============================================================
    // 选医生
    // ============================================================

    private void refreshDoctorBar() {
        if (tvConsultDoctor == null) return;
        String name = session.doctorName();
        long thread = session.threadId();
        tvConsultDoctor.setText(thread > 0 && !name.isEmpty()
                ? getString(R.string.consult_doctor_fmt, name, getString(R.string.consult_sender_human))
                : getString(R.string.consult_doctor_none));
        btnPickConsultDoctor.setText(thread > 0 ? R.string.consult_doctor_change : R.string.consult_doctor_pick);
    }

    private void pickDoctor() {
        if (!session.isLoggedIn() || !session.hasToken()) {
            goProfileToLogin();
            return;
        }
        ConsultApi.doctors(requireContext(), session.token(), list -> {
            if (!isAdded() || getView() == null) return;
            if (list.isEmpty()) {
                toast(R.string.consult_doctor_empty);
                return;
            }
            String[] items = new String[list.size()];
            for (int i = 0; i < list.size(); i++) {
                ConsultApi.Doctor d = list.get(i);
                items[i] = getString(R.string.consult_doctor_item_fmt,
                        d.name, d.subtitle(), d.specialty);
            }
            new AlertDialog.Builder(requireContext())
                    .setTitle(R.string.consult_doctor_pick)
                    .setItems(items, (dlg, which) -> openThread(list.get(which)))
                    .setNegativeButton(R.string.consult_cancel, null)
                    .show();
        });
    }

    private void openThread(ConsultApi.Doctor doctor) {
        ConsultApi.openThread(requireContext(), session.token(), doctor.id, t -> {
            if (!isAdded() || getView() == null) return;
            if (t == null) {
                toast(R.string.consult_doctor_empty);
                return;
            }
            session.setThread(t.id, t.doctorId, t.doctorName);
            refreshDoctorBar();
            append(ConsultMessage.SENDER_SYSTEM,
                    getString(R.string.consult_doctor_selected_fmt, t.doctorName));
            syncHistory();
            resumePolling();
        });
    }

    // ============================================================
    // 医生回复：增量拉取
    // ============================================================

    private void resumePolling() {
        pollHandler.removeCallbacks(pollTask);
        if (session.isLoggedIn() && session.hasToken() && session.threadId() > 0) {
            pollHandler.postDelayed(pollTask, 500L);
        }
    }

    /** 切到某位医生时补一次历史，之后只拉 id 更大的新消息。 */
    private void syncHistory() {
        long threadId = session.threadId();
        if (threadId <= 0 || !session.hasToken()) return;
        boolean fresh = session.lastMessageId() == 0L;
        ConsultApi.messages(requireContext(), session.token(), threadId,
                fresh ? 0L : session.lastMessageId(), list -> {
                    if (!isAdded() || getView() == null || list.isEmpty()) return;
                    for (ConsultApi.Msg m : list) {
                        session.setLastMessageId(m.id);
                        if (m.fromDoctor()) {
                            append(ConsultMessage.SENDER_HUMAN, m.body);
                        } else if (fresh) {
                            // 只有第一次补历史时才回显自己发过的问题，避免重复
                            append(ConsultMessage.SENDER_ME, m.body);
                        }
                    }
                });
    }

    private void pullDoctorReplies() {
        if (!isAdded() || getView() == null) return;
        long threadId = session.threadId();
        if (!session.isLoggedIn() || !session.hasToken() || threadId <= 0) return;
        ConsultApi.messages(requireContext(), session.token(), threadId,
                session.lastMessageId(), list -> {
                    if (!isAdded() || getView() == null || list.isEmpty()) return;
                    for (ConsultApi.Msg m : list) {
                        session.setLastMessageId(m.id);
                        if (m.fromDoctor()) append(ConsultMessage.SENDER_HUMAN, m.body);
                    }
                });
    }

    // ============================================================
    // 科普内容：搜索 / 更多 / 详情
    // ============================================================

    /**
     * 一次性给科普页绑定事件并加载内容。
     *
     * 内容来源优先级：本地缓存 / strings.xml 内置兜底（立即显示） → 后端 MySQL edu_content（异步刷新）。
     * 列表由 renderEdu() 按数据动态生成（item_edu_video / item_edu_article），
     * 管理端新增、修改或下架内容后，App 下次刷新即可生效，无需发版。
     */
    private void setupEduInteractions() {
        renderEdu(EduContentRepository.cached(requireContext()));
        EduContentRepository.refreshAsync(requireContext(), (items, fromCloud) -> {
            if (!isAdded()) return;
            renderEdu(items);
        });

        // 区块右侧「更多 ›」：videos=true 走视频列表，false 走文章列表
        requireView().findViewById(R.id.btnMoreVideos).setOnClickListener(v -> showMoreDialog(true));
        requireView().findViewById(R.id.btnMoreArticles).setOnClickListener(v -> showMoreDialog(false));
        eduRecommendCard.setOnClickListener(v -> {
            if (recommendedContent == null) return;
            if (recommendedContent.isVideo()) openVideo(recommendedContent);
            else openArticle(recommendedContent);
        });

        // 搜索框：只关心 afterTextChanged，实时过滤；trim() 去掉首尾空格
        etEduSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                filterEdu(s.toString().trim());
            }
        });
    }

    /**
     * 按当前 eduQuery 把 EduContent 列表渲染成横滑视频卡片 + 左文右图文章行。
     * 云端条目数量不固定，因此清空旧的静态 XML 子节点后按数据 inflate；
     * 无封面 URL 时 ImageView 保持 GONE，由布局中的渐变背景占位。
     */
    private void renderEdu(List<EduContent> items) {
        if (!isAdded() || items == null) return;
        eduItems.clear();
        eduItems.addAll(items);
        videoRow.removeAllViews();
        articleList.removeAllViews();
        LayoutInflater inf = LayoutInflater.from(requireContext());
        float density = getResources().getDisplayMetrics().density;
        int shown = 0;

        for (EduContent item : eduItems) {
            if (!item.matches(eduQuery)) continue;
            if (item.isVideo()) {
                View card = inf.inflate(R.layout.item_edu_video, videoRow, false);
                ((TextView) card.findViewById(R.id.tvEduVideoTitle)).setText(item.title);
                ((TextView) card.findViewById(R.id.tvEduVideoMeta)).setText(
                        item.durationLabel.isEmpty() ? item.metaLine() : item.durationLabel);
                EduContentRepository.loadImageAsync(requireContext(), item.coverUrl,
                        (ImageView) card.findViewById(R.id.ivEduVideoCover));
                card.setTag(item.id);
                card.setOnClickListener(v -> openVideo(item));
                videoRow.addView(card);
            } else {
                if (articleList.getChildCount() > 0) {
                    View line = new View(requireContext());
                    int h = Math.max(1, (int) (density + 0.5f));
                    int m = (int) (14 * density + 0.5f);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, h);
                    lp.setMargins(m, 0, m, 0);
                    line.setLayoutParams(lp);
                    line.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.divider));
                    articleList.addView(line);
                }
                View row = inf.inflate(R.layout.item_edu_article, articleList, false);
                ((TextView) row.findViewById(R.id.tvEduArticleTitle)).setText(item.title);
                ((TextView) row.findViewById(R.id.tvEduArticleSummary)).setText(item.summary);
                ((TextView) row.findViewById(R.id.tvEduArticleMeta)).setText(item.metaLine());
                EduContentRepository.loadImageAsync(requireContext(), item.coverUrl,
                        (ImageView) row.findViewById(R.id.ivEduArticleThumb));
                row.setTag(item.id);
                row.setOnClickListener(v -> openArticle(item));
                articleList.addView(row);
            }
            shown++;
        }
        tvEduEmpty.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);
        updateRecommendation();
    }

    /**
     * 按当前腕带指标从科普内容里挑出一条最相关的推荐并显示。
     * 搜索时、无有效数据或云端内容未命中标签时隐藏卡片，不打扰用户。
     */
    private void updateRecommendation() {
        recommendedContent = null;
        if (eduRecommendCard == null) return;
        if (!eduQuery.isEmpty() || eduItems.isEmpty() || !isAdded()) {
            eduRecommendCard.setVisibility(View.GONE);
            return;
        }
        MetricsStore metricsStore = MetricsStore.get(requireContext());
        Metrics m = metricsStore.getToday();
        BleProtocol.AlertStatus alert = metricsStore.alertStatus();
        for (EduRecommendation.Hint hint : EduRecommendation.evaluate(m, alert)) {
            EduContent hit = EduRecommendation.match(eduItems, hint);
            if (hit != null) {
                recommendedContent = hit;
                tvEduRecommendReason.setText(getString(R.string.edu_recommend_prefix) + hint.reason);
                tvEduRecommendTitle.setText(hit.title);
                eduRecommendCard.setVisibility(View.VISIBLE);
                return;
            }
        }
        eduRecommendCard.setVisibility(View.GONE);
    }

    /**
     * 按关键词实时过滤云端/本地科普内容并重新渲染。
     * 匹配范围包括标题、摘要、标签与来源（见 EduContent.matches），
     * 空关键词表示不过滤；无命中时显示 tvEduEmpty。
     *
     * @param q 搜索框输入（已 trim），空字符串表示不过滤
     */
    private void filterEdu(String q) {
        eduQuery = q;
        renderEdu(eduItems);
    }

    /** 「更多 ›」：从当前云端/本地内容列表中列出全部对应类型条目标题。 */
    private void showMoreDialog(boolean videos) {
        List<EduContent> list = new ArrayList<>();
        for (EduContent item : eduItems) {
            if (item.isVideo() == videos) list.add(item);
        }
        if (list.isEmpty()) {
            Toast.makeText(requireContext(), R.string.edu_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) items[i] = list.get(i).title;
        new AlertDialog.Builder(requireContext())
                .setTitle(videos ? R.string.edu_section_videos : R.string.edu_section_articles)
                .setItems(items, (d, which) -> {
                    if (videos) openVideo(list.get(which));
                    else openArticle(list.get(which));
                })
                .setNegativeButton(R.string.consult_cancel, null)
                .show();
    }

    /** 打开视频全屏详情页：标题/时长/简介/来源/封面/视频地址全部来自内容表。 */
    private void openVideo(EduContent item) {
        Intent i = new Intent(requireContext(), VideoDetailActivity.class);
        i.putExtra(VideoDetailActivity.EXTRA_TITLE, item.title);
        i.putExtra(VideoDetailActivity.EXTRA_META,
                item.durationLabel.isEmpty() ? item.metaLine() : item.durationLabel + " · " + item.metaLine());
        i.putExtra(VideoDetailActivity.EXTRA_DESC, item.summary.isEmpty() ? item.body : item.summary);
        i.putExtra(VideoDetailActivity.EXTRA_VIDEO_URL,
                EduContentRepository.resolveUrl(requireContext(), item.mediaUrl));
        i.putExtra(VideoDetailActivity.EXTRA_POSTER_URL, item.coverUrl);
        i.putExtra(VideoDetailActivity.EXTRA_SOURCE, item.source);
        i.putExtra(VideoDetailActivity.EXTRA_DISCLAIMER, item.disclaimer);
        startActivity(i);
    }

    /** 打开文章全屏详情页：标题/元信息/摘要/正文/封面全部来自内容表。 */
    private void openArticle(EduContent item) {
        Intent i = new Intent(requireContext(), ArticleDetailActivity.class);
        i.putExtra(ArticleDetailActivity.EXTRA_TITLE, item.title);
        i.putExtra(ArticleDetailActivity.EXTRA_META, item.metaLine());
        i.putExtra(ArticleDetailActivity.EXTRA_SUMMARY, item.summary);
        i.putExtra(ArticleDetailActivity.EXTRA_BODY,
                item.body.isEmpty() ? item.summary : item.body);
        i.putExtra(ArticleDetailActivity.EXTRA_COVER_URL, item.coverUrl);
        i.putExtra(ArticleDetailActivity.EXTRA_DISCLAIMER, item.disclaimer);
        startActivity(i);
    }

    // ============================================================
    // 会话
    // ============================================================

    private void switchMode(int newMode) {
        mode = newMode;
        applyModeStyle();
    }

    private void applyModeStyle() {
        if (tabConsultAi == null) return;
        boolean ai = mode == MODE_AI;
        styleTab(tabConsultAi, ai);
        styleTab(tabConsultHuman, !ai);
        boolean liveHuman = !ai && session.hasToken();
        tvConsultModeHint.setText(ai ? R.string.consult_hint_ai
                : (liveHuman ? R.string.consult_hint_human_live : R.string.consult_hint_human));
        etConsultInput.setHint(ai ? R.string.consult_input_hint_ai : R.string.consult_input_hint_human);
        aiQuickBar.setVisibility(ai ? View.VISIBLE : View.GONE);
        btnTransferHuman.setVisibility(ai ? View.VISIBLE : View.GONE);
        consultDoctorBar.setVisibility(ai ? View.GONE : View.VISIBLE);
    }

    private void styleTab(TextView v, boolean selected) {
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

    private void send() {
        String text = etConsultInput.getText().toString().trim();
        if (text.isEmpty()) {
            toast(R.string.consult_err_empty);
            return;
        }
        if (mode == MODE_AI && thinkingIndex >= 0) {
            toastText(getString(R.string.consult_ai_busy));
            return;
        }
        if (!session.isLoggedIn()) {
            goProfileToLogin();
            return;
        }

        etConsultInput.setText("");
        append(ConsultMessage.SENDER_ME, text);

        if (mode == MODE_AI) {
            requestAi(text);
            return;
        }

        // 人工：必须登录云端 + 选好医生，消息才会进医生的收件箱
        if (!session.hasToken()) {
            append(ConsultMessage.SENDER_SYSTEM, getString(R.string.consult_need_token));
            goProfileToLogin();
            return;
        }
        if (session.threadId() <= 0) {
            toast(R.string.consult_doctor_need);
            pickDoctor();
            return;
        }
        ConsultApi.send(requireContext(), session.token(), session.threadId(), text, r -> {
            if (!isAdded() || getView() == null) return;
            if (r.msg != null) {
                session.setLastMessageId(r.msg.id);
                append(ConsultMessage.SENDER_SYSTEM, getString(R.string.consult_wait_doctor));
            } else {
                append(ConsultMessage.SENDER_SYSTEM,
                        getString(R.string.consult_send_fail_fmt, r.error));
            }
        });
    }

    // ============================================================
    // AI 咨询：DeepSeek 优先，失败/未配置回落到本机 Agent
    // ============================================================

    private void requestAi(String text) {
        List<ChatMessage> payload = buildAiContext(text);
        showAiThinking();
        // 1) 已接入局域网主机：优先走主机代理（Key 由管理员在管理端配置，客户端不持有）
        if (BackendConfig.loggedIn(requireContext())) {
            requestAiViaHost(payload, text);
            return;
        }
        requestAiDirect(payload, text);
    }

    /** 走主机代理：服务端持 Key 调 DeepSeek，返回内容；失败再按原有路径兜底。 */
    private void requestAiViaHost(final List<ChatMessage> payload, final String text) {
        final android.content.Context ctx = requireContext().getApplicationContext();
        new Thread(() -> {
            boolean ok = false;
            String reply = null;
            String unreachable = null;
            try {
                JSONArray arr = new JSONArray();
                for (ChatMessage m : payload) {
                    JSONObject o = new JSONObject();
                    o.put("role", m.role);
                    o.put("content", m.content);
                    arr.put(o);
                }
                LanClient.Resp r = LanClient.aiChat(ctx, arr);
                if (r.ok()) {
                    reply = r.str("content");
                    ok = reply != null && !reply.trim().isEmpty();
                } else {
                    String err = r.str("error");
                    // no_key：管理员还没配；其他：模型服务异常
                    unreachable = r.msg();
                    if ("no_key".equals(err)) {
                        unreachable = "管理员尚未配置 DeepSeek API Key";
                    }
                }
            } catch (IOException | org.json.JSONException e) {
                unreachable = e.getMessage();
            }

            final boolean fok = ok;
            final String freply = reply;
            final String funreach = unreachable;
            if (!isAdded()) return;
            requireActivity().runOnUiThread(() -> {
                if (fok) {
                    hideAiThinking();
                    append(ConsultMessage.SENDER_AI, freply);
                    return;
                }
                // 主机不可用/未配置：尝试本机已编译的 Key（若启用），否则回落到本机导诊引擎
                if (BuildConfig.DEEPSEEK_API_KEY != null && !BuildConfig.DEEPSEEK_API_KEY.trim().isEmpty()) {
                    requestAiDirect(payload, text);
                } else {
                    if (funreach != null && funreach.contains("API Key")) {
                        append(ConsultMessage.SENDER_SYSTEM, funreach);
                    }
                    fallbackAi(text);
                }
            });
        }, "wg-ai").start();
    }

    /** 原有的直连路径：使用 BuildConfig 注入的 Key（命令行/本地配置注入，不写死源码）。 */
    private void requestAiDirect(List<ChatMessage> payload, final String text) {
        String key = BuildConfig.DEEPSEEK_API_KEY;
        if (key == null || key.trim().isEmpty()) {
            fallbackAi(text);
            return;
        }
        deepSeek.chat(key.trim(), payload, new DeepSeekClient.Callback() {
            @Override
            public void onSuccess(String answer) {
                if (!isAdded() || getView() == null) return;
                hideAiThinking();
                append(ConsultMessage.SENDER_AI, answer);
            }

            @Override
            public void onError(String message) {
                if (!isAdded() || getView() == null) return;
                // 网络/额度/鉴权失败都回落，保证断网也能拿到本机建议
                append(ConsultMessage.SENDER_SYSTEM,
                        "在线模型暂不可用（" + message + "），已切换本机建议");
                fallbackAi(text);
            }
        });
    }

    /** 取最近 12 条对话做上下文，避免 token 越滚越大。 */
    private List<ChatMessage> buildAiContext(String text) {
        List<ChatMessage> ctx = new ArrayList<>();
        ctx.add(ChatMessage.system(AI_SYSTEM_PROMPT + buildMetricsContext()));
        int from = Math.max(0, messages.size() - 12);
        for (int i = from; i < messages.size(); i++) {
            ConsultMessage m = messages.get(i);
            if (m.sender == ConsultMessage.SENDER_ME) {
                ctx.add(ChatMessage.user(m.text));
            } else if (m.sender == ConsultMessage.SENDER_AI) {
                ctx.add(ChatMessage.assistant(m.text));
            }
        }
        // send() 已把用户这句话 append 进 messages，上面循环已包含，不能再补一遍
        return ctx;
    }

    /** 本机导诊引擎兜底：不需要联网，也不需要 Key。 */
    private void fallbackAi(String text) {
        ConsultCloud.requestAi(requireContext(), text, result -> {
            if (!isAdded() || getView() == null) return;
            hideAiThinking();
            append(ConsultMessage.SENDER_AI, result);
        });
    }

    /** 在 AI 回复位置插入「AI 正在思考」气泡并做点号动画，不写入本地消息存储。 */
    private void showAiThinking() {
        if (adapter == null || thinkingIndex >= 0) return;
        ConsultMessage m = new ConsultMessage(ConsultMessage.SENDER_AI,
                getString(R.string.consult_ai_thinking));
        messages.add(m);
        thinkingIndex = messages.size() - 1;
        thinkingPhase = 0;
        adapter.notifyItemInserted(thinkingIndex);
        recyclerMessages.scrollToPosition(thinkingIndex);
        thinkingHandler.removeCallbacks(thinkingTask);
        thinkingHandler.postDelayed(thinkingTask, 450L);
    }

    /** 移除思考占位气泡（成功、失败、回落本地都调用，幂等）。 */
    private void hideAiThinking() {
        thinkingHandler.removeCallbacks(thinkingTask);
        int idx = thinkingIndex;
        thinkingIndex = -1;
        if (idx >= 0 && idx < messages.size() && adapter != null) {
            ConsultMessage m = messages.get(idx);
            if (m.sender == ConsultMessage.SENDER_AI && m.text != null
                    && m.text.startsWith(getString(R.string.consult_ai_thinking))) {
                messages.remove(idx);
                adapter.notifyItemRemoved(idx);
            }
        }
    }

    /**
     * 把 App 本机腕带数据整理成上下文交给大模型，让 AI 回答能引用真实的今日负荷、
     * 关节角度与姿态数据，而不是空泛套话。数据源与数据页/手环页一致。
     */
    private String buildMetricsContext() {
        if (!isAdded()) return "";
        MetricsStore ms = MetricsStore.get(requireContext());
        return AiMetricsSummary.forChat(ms.getToday(), ms.history(7),
                ms.isStreaming(), ms.isReady());
    }

    private void append(int sender, String text) {
        ConsultMessage m = new ConsultMessage(sender, text);
        messages.add(m);
        store.append(m);
        adapter.notifyItemInserted(messages.size() - 1);
        recyclerMessages.scrollToPosition(messages.size() - 1);
    }

    private void toast(int res) {
        Toast.makeText(requireContext(), res, Toast.LENGTH_SHORT).show();
    }

    private void toastText(String text) {
        Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT).show();
    }

    private static String timeText(long millis) {
        if (millis <= 0L) return "--";
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(millis));
    }

    // ============================================================
    // 消息列表
    // ============================================================

    private static class MessageAdapter extends RecyclerView.Adapter<MessageAdapter.VH> {

        private final List<ConsultMessage> data;
        private final SimpleDateFormat timeFmt =
                new SimpleDateFormat("HH:mm", Locale.CHINA);

        MessageAdapter(List<ConsultMessage> data) {
            this.data = data;
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_chat_message, parent, false);
            return new VH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int position) {
            ConsultMessage m = data.get(position);
            boolean me = m.sender == ConsultMessage.SENDER_ME;
            boolean system = m.sender == ConsultMessage.SENDER_SYSTEM;

            h.root.setGravity(me ? Gravity.END
                    : (system ? Gravity.CENTER_HORIZONTAL : Gravity.START));
            h.meta.setGravity(me || system ? Gravity.CENTER_HORIZONTAL : Gravity.START);
            h.bubble.setGravity(me || system ? Gravity.CENTER : Gravity.START);

            int senderRes;
            int badgeBg;
            int badgeColor;
            int bubbleBg;
            int bubbleColor;
            switch (m.sender) {
                case ConsultMessage.SENDER_ME:
                    senderRes = R.string.consult_sender_me;
                    badgeBg = R.drawable.bg_pill_gray;
                    badgeColor = R.color.text_secondary;
                    bubbleBg = R.drawable.bg_chat_out;
                    bubbleColor = R.color.on_primary;
                    break;
                case ConsultMessage.SENDER_HUMAN:
                    senderRes = R.string.consult_sender_human;
                    badgeBg = R.drawable.bg_badge_human;
                    badgeColor = R.color.tcm_deep;
                    bubbleBg = R.drawable.bg_chat_human;
                    bubbleColor = R.color.tcm_deep;
                    break;
                case ConsultMessage.SENDER_SYSTEM:
                    senderRes = R.string.consult_sender_system;
                    badgeBg = R.drawable.bg_chat_system;
                    badgeColor = R.color.text_tertiary;
                    bubbleBg = R.drawable.bg_chat_system;
                    bubbleColor = R.color.text_secondary;
                    break;
                case ConsultMessage.SENDER_AI:
                default:
                    senderRes = R.string.consult_sender_ai;
                    badgeBg = R.drawable.bg_badge_ai;
                    badgeColor = R.color.primary;
                    bubbleBg = R.drawable.bg_chat_in;
                    bubbleColor = R.color.text_primary;
                    break;
            }

            h.sender.setText(senderRes);
            h.sender.setBackgroundResource(badgeBg);
            h.sender.setTextColor(ContextCompat.getColor(h.itemView.getContext(), badgeColor));
            h.bubble.setBackgroundResource(bubbleBg);
            h.bubble.setTextColor(ContextCompat.getColor(h.itemView.getContext(), bubbleColor));
            h.bubble.setText(m.text);
            h.time.setText(timeFmt.format(new Date(m.time)));
        }

        @Override
        public int getItemCount() {
            return data.size();
        }

        static class VH extends RecyclerView.ViewHolder {
            final LinearLayout root;
            final LinearLayout meta;
            final TextView sender;
            final TextView time;
            final TextView bubble;

            VH(View itemView) {
                super(itemView);
                root = (LinearLayout) itemView.findViewById(R.id.chatRoot);
                meta = itemView.findViewById(R.id.chatMeta);
                sender = itemView.findViewById(R.id.tvSender);
                time = itemView.findViewById(R.id.tvTime);
                bubble = itemView.findViewById(R.id.tvBubble);
            }
        }
    }
}
