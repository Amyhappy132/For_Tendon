package com.example.tendonai.fragment;

import android.os.Bundle;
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

import com.example.tendonai.R;
import com.example.tendonai.data.BackendClient;
import com.example.tendonai.data.ConsultCloud;
import com.example.tendonai.data.ConsultMessage;
import com.example.tendonai.data.ConsultSession;
import com.example.tendonai.data.ConsultStore;

import java.text.SimpleDateFormat;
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

    private View cardLogin;
    private View cardAccount;
    private View quickBar;
    private TextView tabAi;
    private TextView tabHuman;
    private TextView tvModeHint;
    private TextView btnTransfer;
    private TextView tvCloudStatus;
    private TextView tvAccount;
    private TextView tvConsentState;
    private EditText etMessage;
    private RecyclerView recyclerChat;

    public ConsultFragment() {
        super(R.layout.fragment_consult);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        session = ConsultSession.get(requireContext());
        store = ConsultStore.get(requireContext());

        cardLogin = view.findViewById(R.id.cardLogin);
        cardAccount = view.findViewById(R.id.cardAccount);
        quickBar = view.findViewById(R.id.quickBar);
        tabAi = view.findViewById(R.id.tabAi);
        tabHuman = view.findViewById(R.id.tabHuman);
        tvModeHint = view.findViewById(R.id.tvModeHint);
        btnTransfer = view.findViewById(R.id.btnTransfer);
        tvCloudStatus = view.findViewById(R.id.tvCloudStatus);
        tvAccount = view.findViewById(R.id.tvAccount);
        tvConsentState = view.findViewById(R.id.tvConsentState);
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
            ConsultCloud.resetAgentMemory(requireContext(), session.user());
            session.logout();
            refreshLoginUi();
            toast(R.string.consult_logout_ok);
        });
        tabAi.setOnClickListener(v -> switchMode(MODE_AI));
        tabHuman.setOnClickListener(v -> switchMode(MODE_HUMAN));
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
    // 登录 / 授权
    // ============================================================

    private void showLoginDialog() {
        View body = LayoutInflater.from(requireContext())
                .inflate(R.layout.dialog_login, null);
        EditText account = body.findViewById(R.id.etAccount);
        EditText password = body.findViewById(R.id.etPassword);
        CheckBox agree = body.findViewById(R.id.cbConsent);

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
                    } else if (r.offline) {
                        // 后端不可达才降级：本地仍可咨询，但资料与消息都不上云
                        session.login(a, ConsultSession.POLICY_VERSION, "", "");
                    }
                    if (!isAdded()) return;
                    positive.setEnabled(true);
                    positive.setText(R.string.consult_login_agree);
                    if (r.ok) {
                        dialog.dismiss();
                        refreshLoginUi();
                        append(ConsultMessage.SENDER_SYSTEM, getString(R.string.consult_login_ok));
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
        tvModeHint.setText(ai ? R.string.consult_hint_ai : R.string.consult_hint_human);
        etMessage.setHint(ai ? R.string.consult_input_hint_ai : R.string.consult_input_hint_human);
        quickBar.setVisibility(ai ? View.VISIBLE : View.GONE);
        btnTransfer.setVisibility(ai ? View.VISIBLE : View.GONE);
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
        if (!session.isLoggedIn()) {
            showLoginDialog();
            return;
        }

        etMessage.setText("");
        append(ConsultMessage.SENDER_ME, text);

        if (mode == MODE_AI) {
            ConsultCloud.requestAi(requireContext(), text, result -> {
                if (!isAdded() || getView() == null) return;
                append(ConsultMessage.SENDER_AI, result);
            });
        } else {
            ConsultCloud.requestHuman(requireContext(), text, result -> {
                if (!isAdded() || getView() == null) return;
                append(ConsultMessage.SENDER_HUMAN, result);
            });
        }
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
