package com.example.tendonai.fragment;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.example.tendonai.BuildConfig;
import com.example.tendonai.R;
import com.example.tendonai.ai.ChatMessage;
import com.example.tendonai.ai.DeepSeekClient;
import com.example.tendonai.data.BackendClient;
import com.example.tendonai.data.BackendConfig;
import com.example.tendonai.data.ConsultApi;
import com.example.tendonai.data.ConsultCloud;
import com.example.tendonai.data.ConsultMessage;
import com.example.tendonai.data.ConsultSession;
import com.example.tendonai.data.ConsultStore;
import com.example.tendonai.data.DailyRecord;
import com.example.tendonai.data.DeviceReporter;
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
 * 咨询页（替换原数据页）。
 *
 * 设计要点：
 *   1. 登录 = 同意上传：只有勾选授权后才写入登录态与授权记录；
 *   2. AI 与人工共用一条消息流，顶部只切换「下一条由谁回复」，
 *      切换时上下文（历史消息）原样保留，"转人工"不会丢对话；
 *   3. 云端尚未接入时如实显示本机状态，AI 回复明确标注为本地智能建议。
 */
public class ConsultFragment extends Fragment {

    private static final int MODE_AI = 0;
    private static final int MODE_HUMAN = 1;

    private ConsultSession session;
    private ConsultStore store;
    private List<ConsultMessage> messages;
    private ChatAdapter adapter;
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

    private View cardLogin;
    private View cardAccount;
    private View quickBar;
    private View doctorBar;
    private TextView tabAi;
    private TextView tabHuman;
    private TextView tvModeHint;
    private TextView btnTransfer;
    private TextView tvCloudStatus;
    private TextView tvAccount;
    private TextView tvConsentState;
    private TextView tvDoctor;
    private TextView btnPickDoctor;
    private EditText etMessage;
    private RecyclerView recyclerChat;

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

    public ConsultFragment() {
        super(R.layout.fragment_consult);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        session = ConsultSession.get(requireContext());
        store = ConsultStore.get(requireContext());
        deepSeek = new DeepSeekClient();

        cardLogin = view.findViewById(R.id.cardLogin);
        cardAccount = view.findViewById(R.id.cardAccount);
        quickBar = view.findViewById(R.id.quickBar);
        doctorBar = view.findViewById(R.id.doctorBar);
        tabAi = view.findViewById(R.id.tabAi);
        tabHuman = view.findViewById(R.id.tabHuman);
        tvModeHint = view.findViewById(R.id.tvModeHint);
        btnTransfer = view.findViewById(R.id.btnTransfer);
        tvCloudStatus = view.findViewById(R.id.tvCloudStatus);
        tvAccount = view.findViewById(R.id.tvAccount);
        tvConsentState = view.findViewById(R.id.tvConsentState);
        tvDoctor = view.findViewById(R.id.tvDoctor);
        btnPickDoctor = view.findViewById(R.id.btnPickDoctor);
        etMessage = view.findViewById(R.id.etMessage);
        recyclerChat = view.findViewById(R.id.recyclerChat);

        messages = store.load();
        if (messages.isEmpty()) {
            ConsultMessage welcome = new ConsultMessage(ConsultMessage.SENDER_SYSTEM,
                    getString(R.string.consult_sys_welcome));
            messages.add(welcome);
            store.append(welcome);
        }

        adapter = new ChatAdapter(messages);
        recyclerChat.setLayoutManager(new LinearLayoutManager(requireContext()));
        recyclerChat.setAdapter(adapter);
        recyclerChat.scrollToPosition(messages.size() - 1);

        view.findViewById(R.id.btnLogin).setOnClickListener(v -> showLoginDialog());
        view.findViewById(R.id.btnLogout).setOnClickListener(v -> {
            final android.content.Context appCtx = requireContext().getApplicationContext();
            ConsultCloud.resetAgentMemory(appCtx, session.user());
            // 先停局域网上报并撤销主机会话，再清本地登录态
            DeviceReporter.get(appCtx).stop();
            // LanClient.logout 会发网络请求，不能在主线程调（NetworkOnMainThreadException 会直接崩）
            new Thread(() -> {
                try {
                    LanClient.logout(appCtx);
                } finally {
                    if (isAdded()) requireActivity().runOnUiThread(() -> {
                        session.logout();
                        refreshLoginUi();
                        toast(R.string.consult_logout_ok);
                    });
                }
            }, "wg-logout").start();
        });
        tabAi.setOnClickListener(v -> switchMode(MODE_AI));
        tabHuman.setOnClickListener(v -> switchMode(MODE_HUMAN));
        btnPickDoctor.setOnClickListener(v -> pickDoctor());
        btnTransfer.setOnClickListener(v -> {
            switchMode(MODE_HUMAN);
            append(ConsultMessage.SENDER_SYSTEM, getString(R.string.consult_sys_transfer));
        });

        int[] quickIds = {R.id.quick1, R.id.quick2, R.id.quick3};
        int[] quickTexts = {R.string.consult_quick1, R.string.consult_quick2, R.string.consult_quick3};
        for (int i = 0; i < quickIds.length; i++) {
            final String q = getString(quickTexts[i]);
            view.findViewById(quickIds[i]).setOnClickListener(v -> {
                etMessage.setText(q);
                etMessage.setSelection(q.length());
            });
        }

        ((ImageButton) view.findViewById(R.id.btnSend)).setOnClickListener(v -> send());

        applyModeStyle();
        refreshLoginUi();
    }

    // ============================================================
    // 生命周期：只在本页可见时轮询医生回复
    // ============================================================

    @Override
    public void onResume() {
        super.onResume();
        pollHandler.removeCallbacks(pollTask);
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
        // 释放 DeepSeek 的线程池，避免离开页面后还挂着连接
        if (deepSeek != null) deepSeek.shutdown();
        super.onDestroyView();
    }

    // ============================================================
    // 登录 / 授权
    // ============================================================

    private void showLoginDialog() {
        View body = LayoutInflater.from(requireContext())
                .inflate(R.layout.dialog_login, null);
        EditText account = body.findViewById(R.id.etAccount);
        EditText password = body.findViewById(R.id.etPassword);
        CheckBox agree = body.findViewById(R.id.cbConsent);

        // 服务器地址：模拟器 10.0.2.2，真机填电脑局域网 IP
        TextView serverRow = body.findViewById(R.id.tvServer);
        serverRow.setText(getString(R.string.consult_server_fmt,
                BackendClient.baseUrl(requireContext())));
        serverRow.setOnClickListener(v -> showServerDialog(() ->
                serverRow.setText(getString(R.string.consult_server_fmt,
                        BackendClient.baseUrl(requireContext())))));

        // 局域网主机（与 PC 端三端共用同一个 wristguard.db）：可选，勾选才接入
        CheckBox lanBox = body.findViewById(R.id.cbLan);
        EditText lanHost = body.findViewById(R.id.etLanHost);
        EditText lanPair = body.findViewById(R.id.etLanPair);
        // 老版本只在「服务器地址」里填过地址：这里兜底带出来，避免用户再手输一遍。
        String lanBase = BackendConfig.base(requireContext());
        if (lanBase.isEmpty()) lanBase = BackendClient.baseUrl(requireContext());
        lanHost.setText(lanBase);
        lanPair.setText(BackendConfig.pair(requireContext()));
        lanBox.setChecked(BackendConfig.configured(requireContext()));
        lanBox.setOnCheckedChangeListener((b, checked) -> {
            int vis = checked ? View.VISIBLE : View.GONE;
            lanHost.setVisibility(vis);
            lanPair.setVisibility(vis);
        });
        int lanVis = lanBox.isChecked() ? View.VISIBLE : View.GONE;
        lanHost.setVisibility(lanVis);
        lanPair.setVisibility(lanVis);

        AlertDialog dialog = new AlertDialog.Builder(requireContext())
                .setTitle(R.string.consult_login_title)
                .setView(body)
                .setNegativeButton(R.string.consult_cancel, null)
                .setPositiveButton(R.string.consult_login_agree, null)
                .create();

        // 校验失败时不能让对话框自动消失，所以在 onShow 里自己接管 positive 按钮
        dialog.setOnShowListener(d -> {
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            Button negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            // 弹窗按钮默认取 colorPrimary；浅/暗主题都强制成「实底 + 反色文字」，
            // 避免夜间模式下深绿文字压在深灰弹窗上看不清。
            positive.setBackgroundResource(R.drawable.bg_button_primary);
            positive.setTextColor(ContextCompat.getColor(requireContext(), R.color.on_primary));
            int pad = getResources().getDimensionPixelSize(R.dimen.space_10);
            positive.setPadding(pad, 0, pad, 0);
            negative.setTextColor(ContextCompat.getColor(requireContext(), R.color.primary));
            positive.setOnClickListener(v -> {
                String a = account.getText().toString().trim();
                String p = password.getText().toString();
                if (a.isEmpty()) {
                    toast(R.string.consult_err_account);
                    return;
                }
                if (p.isEmpty()) {
                    toast(R.string.consult_err_password);
                    return;
                }
                if (!agree.isChecked()) {
                    toast(R.string.consult_err_consent);
                    return;
                }
                // 先调后端：勾选同意 + 账号校验通过后，后端才写 consent_record 并签发 token
                positive.setEnabled(false);
                positive.setText(R.string.consult_logging_in);
                BackendClient.loginAsync(requireContext(), a, p, r -> {
                    // 先落登录态：即使请求返回时页面已被销毁，授权事实也不能丢
                    if (r.ok) {
                        session.login(a, ConsultSession.POLICY_VERSION, r.token, r.name);
                        connectLanIfNeeded(lanBox, lanHost, lanPair, a, p);
                    } else if (r.offline) {
                        // 后端不可达才降级：本地仍可咨询，但资料与消息都不上云
                        session.login(a, ConsultSession.POLICY_VERSION, "", "");
                        connectLanIfNeeded(lanBox, lanHost, lanPair, a, p);
                    }
                    if (!isAdded()) return;
                    positive.setEnabled(true);
                    positive.setText(R.string.consult_login_agree);
                    if (r.ok) {
                        dialog.dismiss();
                        refreshLoginUi();
                        append(ConsultMessage.SENDER_SYSTEM, getString(R.string.consult_login_ok));
                        resumePolling();
                    } else if (r.offline) {
                        dialog.dismiss();
                        refreshLoginUi();
                        append(ConsultMessage.SENDER_SYSTEM, getString(R.string.consult_login_offline));
                    } else {
                        // 账号/密码/授权被后端拒绝时不能降级，否则等于绕过校验
                        toastText(r.error.isEmpty()
                                ? getString(R.string.consult_login_fail) : r.error);
                    }
                });
            });
        });
        dialog.show();
    }

    /**
     * 可选：把账号与腕带检测数据同步到局域网 PC 主机（管理端），与医生端/管理端共用一份库。
     *
     * 单独一条链路，不复用 ConsultSession.token()——那是云端后端的 Bearer token，
     * 两者协议不同（局域网主机走 Cookie wg_session + X-Pair-Code），混用会互相 401。
     * 失败不影响本机咨询，只提示一句。
     */
    private void connectLanIfNeeded(CheckBox box, EditText hostInput, EditText pairInput,
                                    String account, String password) {
        if (box == null || !box.isChecked()) return;

        final String base = normalizeLanBase(hostInput.getText().toString());
        final String pair = pairInput.getText().toString().trim();
        if (base.isEmpty()) {
            append(ConsultMessage.SENDER_SYSTEM, getString(R.string.consult_lan_need_host));
            return;
        }

        BackendConfig.saveServer(requireContext(), base, pair);
        final android.content.Context ctx = requireContext().getApplicationContext();

        new Thread(() -> {
            String err = null;
            try {
                LanClient.Resp r = LanClient.loginOrRegister(ctx, account, password);
                if (!r.ok()) {
                    err = r.msg();
                } else {
                    LanClient.Resp me = LanClient.me(ctx);
                    if (me.ok()) {
                        String pid = me.patient().optString("id", "");
                        if (!pid.isEmpty()) BackendConfig.savePatient(ctx, pid);
                    }
                }
            } catch (IOException e) {
                err = e.getMessage() == null ? "网络不可达" : e.getMessage();
            }

            final String ferr = err;
            if (!isAdded()) return;
            requireActivity().runOnUiThread(() -> {
                if (ferr == null) {
                    append(ConsultMessage.SENDER_SYSTEM,
                            getString(R.string.consult_lan_ok_fmt, BackendConfig.base(requireContext())));
                    // 账号就绪后开始 1Hz 上报腕带数据
                    DeviceReporter.get(requireContext()).start();
                } else {
                    append(ConsultMessage.SENDER_SYSTEM,
                            getString(R.string.consult_lan_fail_fmt, ferr));
                }
            });
        }, "wg-lan-login").start();
    }

    /**
     * 局域网主机地址：只填 IP 时补 http:// 与后端端口 8080。
     *
     * 现在设备上报与咨询共用 server/ 的同一个进程，默认端口不再是旧管理端的 8770。
     * 用户改过「服务器地址」后 lanHost 会自动同步，这里只负责容错。
     */
    private static String normalizeLanBase(String s) {
        if (s == null) return "";
        String v = s.trim();
        if (v.isEmpty()) return "";
        String scheme = v.startsWith("https://") ? "https://" : "http://";
        String host = v.replaceFirst("^https?://", "").replaceAll("/+$", "");
        if (host.isEmpty()) return "";
        boolean hasPort = host.matches(".*:\\d+$");
        return scheme + host + (hasPort ? "" : ":8080");
    }

    private void refreshLoginUi() {
        boolean loggedIn = session.isLoggedIn();
        cardLogin.setVisibility(loggedIn ? View.GONE : View.VISIBLE);
        cardAccount.setVisibility(loggedIn ? View.VISIBLE : View.GONE);
        if (loggedIn) {
            tvAccount.setText(getString(R.string.consult_account_fmt, session.user()));
            tvConsentState.setText(getString(R.string.consult_consent_fmt,
                    timeText(session.consentAt())));
        }
        tvCloudStatus.setText(ConsultCloud.syncStatusRes(requireContext(), session));
        refreshDoctorBar();
    }

    // ============================================================
    // 服务器地址
    // ============================================================

    private void showServerDialog(Runnable after) {
        EditText input = new EditText(requireContext());
        input.setText(BackendClient.baseUrl(requireContext()));
        input.setHint(R.string.consult_server_hint);
        input.setSelection(input.getText().length());
        int pad = getResources().getDimensionPixelSize(R.dimen.space_20);
        input.setPadding(pad, pad, pad, pad);

        new AlertDialog.Builder(requireContext())
                .setTitle(R.string.consult_server_title)
                .setView(input)
                .setMessage(R.string.consult_server_note)
                .setNegativeButton(R.string.consult_cancel, null)
                .setPositiveButton(R.string.consult_login_save, (d, w) -> {
                    String url = input.getText().toString().trim();
                    if (url.isEmpty()) return;
                    BackendClient.setBaseUrl(requireContext(), url);
                    toast(R.string.consult_server_saved);
                    if (after != null) after.run();
                })
                .show();
    }

    // ============================================================
    // 选医生
    // ============================================================

    private void refreshDoctorBar() {
        if (tvDoctor == null) return;
        String name = session.doctorName();
        long thread = session.threadId();
        tvDoctor.setText(thread > 0 && !name.isEmpty()
                ? getString(R.string.consult_doctor_fmt, name, getString(R.string.consult_sender_human))
                : getString(R.string.consult_doctor_none));
        btnPickDoctor.setText(thread > 0 ? R.string.consult_doctor_change : R.string.consult_doctor_pick);
    }

    private void pickDoctor() {
        if (!session.isLoggedIn() || !session.hasToken()) {
            toast(R.string.consult_need_token);
            showLoginDialog();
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
    // 会话
    // ============================================================

    private void switchMode(int newMode) {
        mode = newMode;
        applyModeStyle();
    }

    private void applyModeStyle() {
        if (tabAi == null) return;
        boolean ai = mode == MODE_AI;
        styleTab(tabAi, ai);
        styleTab(tabHuman, !ai);
        boolean liveHuman = !ai && session.hasToken();
        tvModeHint.setText(ai ? R.string.consult_hint_ai
                : (liveHuman ? R.string.consult_hint_human_live : R.string.consult_hint_human));
        etMessage.setHint(ai ? R.string.consult_input_hint_ai : R.string.consult_input_hint_human);
        quickBar.setVisibility(ai ? View.VISIBLE : View.GONE);
        btnTransfer.setVisibility(ai ? View.VISIBLE : View.GONE);
        doctorBar.setVisibility(ai ? View.GONE : View.VISIBLE);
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
        String text = etMessage.getText().toString().trim();
        if (text.isEmpty()) {
            toast(R.string.consult_err_empty);
            return;
        }
        if (mode == MODE_AI && thinkingIndex >= 0) {
            toastText(getString(R.string.consult_ai_busy));
            return;
        }
        if (!session.isLoggedIn()) {
            showLoginDialog();
            return;
        }

        etMessage.setText("");
        append(ConsultMessage.SENDER_ME, text);

        if (mode == MODE_AI) {
            requestAi(text);
            return;
        }

        // 人工：必须登录云端 + 选好医生，消息才会进医生的收件箱
        if (!session.hasToken()) {
            append(ConsultMessage.SENDER_SYSTEM, getString(R.string.consult_need_token));
            showLoginDialog();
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
        recyclerChat.scrollToPosition(thinkingIndex);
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
        Metrics m = ms.getToday();
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n【用户腕带设备监测数据（来自 App 本机 ESP32 腕带，回答时请结合这些真实数据）】\n");
        if (!m.hasData) {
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
        }
        sb.append("- 腕带连接状态：")
                .append(ms.isStreaming() ? "已连接，正在实时采集"
                        : (ms.isReady() ? "已连接，但暂无新数据帧" : "未连接"))
                .append("\n");

        List<DailyRecord> hist = ms.history(7);
        StringBuilder days = new StringBuilder();
        for (DailyRecord d : hist) {
            if (!d.hasData) continue;
            if (days.length() > 0) days.append("；");
            days.append(d.key).append(" 负荷 ").append(Math.round(d.loadScore))
                    .append("/100（平均 ").append(String.format(Locale.CHINA, "%.1f°", d.avgDeg)).append("）");
        }
        if (days.length() > 0) {
            sb.append("- 近 7 天有记录日负荷：").append(days).append("\n");
        }
        return sb.toString();
    }

    private static String loadLevelLabel(int level) {
        switch (level) {
            case 3: return "过高";
            case 2: return "偏高";
            case 1: return "轻度";
            default: return "正常";
        }
    }

    private static String postureLabel(int level) {
        if (level >= Metrics.POSTURE_BAD) return "不良";
        if (level == Metrics.POSTURE_WARN) return "需留意";
        return "合理";
    }

    private void append(int sender, String text) {
        ConsultMessage m = new ConsultMessage(sender, text);
        messages.add(m);
        store.append(m);
        adapter.notifyItemInserted(messages.size() - 1);
        recyclerChat.scrollToPosition(messages.size() - 1);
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

    private static class ChatAdapter extends RecyclerView.Adapter<ChatAdapter.VH> {

        private final List<ConsultMessage> data;
        private final SimpleDateFormat timeFmt =
                new SimpleDateFormat("HH:mm", Locale.CHINA);

        ChatAdapter(List<ConsultMessage> data) {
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
