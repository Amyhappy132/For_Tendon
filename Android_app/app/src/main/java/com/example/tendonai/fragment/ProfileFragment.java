package com.example.tendonai.fragment;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.example.tendonai.R;
import com.example.tendonai.data.BackendClient;
import com.example.tendonai.data.BackendConfig;
import com.example.tendonai.data.ConsultCloud;
import com.example.tendonai.data.ConsultMessage;
import com.example.tendonai.data.ConsultSession;
import com.example.tendonai.data.ConsultStore;
import com.example.tendonai.data.DeviceReporter;
import com.example.tendonai.data.LanClient;
import com.example.tendonai.data.ProfileStore;
import com.example.tendonai.data.UserProfile;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 「我的」页：登录（同意上传）+ 编辑个人资料并同步云端。
 *
 * 数据流向：
 *   填写 → 先存本机（未登录也能用）→ 已登录且有 token 时 POST /api/user/profile；
 *   进入页面时若已登录，会从云端拉一次最新资料覆盖表单（避免多设备各改一半）。
 *   登录入口也从原来的咨询页迁到这里：登录即记录上传授权。
 *
 * 姓名是唯一必填项；性别/年龄/身高/体重/惯用手可空，
 * 空值以 0 上传，后端不会替用户编默认值。
 */
public class ProfileFragment extends Fragment {

    /** 拉取过的账号：同一个账号不重复拉，避免覆盖用户正在编辑的表单。 */
    private String pulledFor = "";

    /** 当前表单对应的账号（未登录时是 guest），用于判断是否需要重新装载。 */
    private String loadedAccount = "";

    private ConsultSession session;
    private ProfileStore store;
    private UserProfile profile;

    private View cardProfileAccount;
    private ImageView ivAccountChevron;
    private TextView tvProfileName;
    private TextView tvProfileAccount;
    private TextView tvProfileState;
    private TextView btnProfileLogin;
    private Button btnProfileLogout;
    private TextView tvSyncState;
    private Button btnSaveProfile;

    private EditText etName;
    private EditText etAge;
    private EditText etHeight;
    private EditText etWeight;
    private EditText etServerUrl;

    private TextView chipGenderMale;
    private TextView chipGenderFemale;
    private TextView chipGenderUnset;
    private TextView chipHandLeft;
    private TextView chipHandRight;
    private TextView chipHandUnset;

    private int gender = UserProfile.UNSET;
    private int dominantHand = UserProfile.UNSET;

    public ProfileFragment() {
        super(R.layout.fragment_profile);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        session = ConsultSession.get(requireContext());
        store = ProfileStore.get(requireContext());

        cardProfileAccount = view.findViewById(R.id.cardProfileAccount);
        ivAccountChevron = view.findViewById(R.id.ivAccountChevron);
        tvProfileName = view.findViewById(R.id.tvProfileName);
        tvProfileAccount = view.findViewById(R.id.tvProfileAccount);
        tvProfileState = view.findViewById(R.id.tvProfileState);
        btnProfileLogin = view.findViewById(R.id.btnProfileLogin);
        btnProfileLogout = view.findViewById(R.id.btnProfileLogout);
        tvSyncState = view.findViewById(R.id.tvSyncState);
        btnSaveProfile = view.findViewById(R.id.btnSaveProfile);

        etName = view.findViewById(R.id.etName);
        etAge = view.findViewById(R.id.etAge);
        etHeight = view.findViewById(R.id.etHeight);
        etWeight = view.findViewById(R.id.etWeight);
        etServerUrl = view.findViewById(R.id.etServerUrl);

        chipGenderMale = view.findViewById(R.id.chipGenderMale);
        chipGenderFemale = view.findViewById(R.id.chipGenderFemale);
        chipGenderUnset = view.findViewById(R.id.chipGenderUnset);
        chipHandLeft = view.findViewById(R.id.chipHandLeft);
        chipHandRight = view.findViewById(R.id.chipHandRight);
        chipHandUnset = view.findViewById(R.id.chipHandUnset);

        etServerUrl.setText(BackendClient.baseUrl(requireContext()));

        chipGenderMale.setOnClickListener(v -> setGender(UserProfile.MALE));
        chipGenderFemale.setOnClickListener(v -> setGender(UserProfile.FEMALE));
        chipGenderUnset.setOnClickListener(v -> setGender(UserProfile.UNSET));
        chipHandLeft.setOnClickListener(v -> setHand(UserProfile.LEFT));
        chipHandRight.setOnClickListener(v -> setHand(UserProfile.RIGHT));
        chipHandUnset.setOnClickListener(v -> setHand(UserProfile.UNSET));

        btnSaveProfile.setOnClickListener(v -> save());
        cardProfileAccount.setOnClickListener(v -> {
            if (!session.isLoggedIn()) showLoginDialog();
        });
        btnProfileLogin.setOnClickListener(v -> showLoginDialog());
        btnProfileLogout.setOnClickListener(v -> logout());

        loadLocal();
        refreshAccountUi();
        pullFromCloud();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (getView() == null || session == null) return;
        // 在咨询页登录/退出后回到这里，登录态和账号都变了
        String account = currentAccount();
        if (!account.equals(loadedAccount)) {
            loadLocal();
            pullFromCloud();
        }
        refreshAccountUi();
    }

    // ============================================================
    // 数据装载
    // ============================================================

    private String currentAccount() {
        return session.isLoggedIn() ? session.user() : "guest";
    }

    private void loadLocal() {
        loadedAccount = currentAccount();
        profile = store.load(loadedAccount);
        if (profile.name.isEmpty() && session.isLoggedIn()) {
            // 刚登录时姓名可能只在会话里（后端返回），补进来但不当成用户已保存
            profile.name = session.storedName();
        }
        fillForm(profile);
    }

    private void fillForm(UserProfile p) {
        gender = p.gender;
        dominantHand = p.dominantHand;
        etName.setText(p.name);
        etAge.setText(p.age > 0 ? String.valueOf(p.age) : "");
        etHeight.setText(p.heightCm > 0 ? String.valueOf(p.heightCm) : "");
        etWeight.setText(p.weightKg > 0 ? String.valueOf(p.weightKg) : "");
        applyChipStyle(chipGenderMale, gender == UserProfile.MALE);
        applyChipStyle(chipGenderFemale, gender == UserProfile.FEMALE);
        applyChipStyle(chipGenderUnset, gender == UserProfile.UNSET);
        applyChipStyle(chipHandLeft, dominantHand == UserProfile.LEFT);
        applyChipStyle(chipHandRight, dominantHand == UserProfile.RIGHT);
        applyChipStyle(chipHandUnset, dominantHand == UserProfile.UNSET);
        updateNameHeader();
    }

    private void refreshAccountUi() {
        boolean logged = session.isLoggedIn();
        btnProfileLogin.setVisibility(logged ? View.GONE : View.VISIBLE);
        btnProfileLogout.setVisibility(logged ? View.VISIBLE : View.GONE);
        ivAccountChevron.setVisibility(logged ? View.GONE : View.VISIBLE);
        cardProfileAccount.setClickable(!logged);
        cardProfileAccount.setFocusable(!logged);
        tvProfileAccount.setText(logged ? session.user() : getString(R.string.profile_account_guest));
        tvProfileState.setText(logged
                ? (session.hasToken() ? R.string.profile_state_logged : R.string.profile_state_offline)
                : R.string.profile_state_guest);
        updateNameHeader();
    }

    private void updateNameHeader() {
        String name = profile == null || profile.name == null ? "" : profile.name.trim();
        tvProfileName.setText(name.isEmpty() ? getString(R.string.profile_name_unset) : name);
    }

    /** 已登录且有 token 时拉一次云端资料；失败静默，继续用本机缓存。 */
    private void pullFromCloud() {
        if (!session.isLoggedIn() || !session.hasToken()) return;
        String account = session.user();
        if (account.equals(pulledFor)) return;
        pulledFor = account;

        BackendClient.fetchProfileAsync(requireContext(), session.token(), p -> {
            if (!isAdded() || p == null || !session.isLoggedIn()
                    || !account.equals(session.user())) {
                return;
            }
            // 云端是本机缓存的权威来源：覆盖表单与本机副本
            p.account = account;
            profile = p;
            store.save(account, p);
            if (!p.name.isEmpty()) session.setName(p.name);
            fillForm(p);
            tvSyncState.setText(R.string.profile_pull_ok);
        });
    }

    // ============================================================
    // 保存 / 退出
    // ============================================================

    private void save() {
        String name = etName.getText().toString().trim();
        if (name.isEmpty()) {
            tvSyncState.setText(R.string.profile_err_name);
            return;
        }
        if (name.length() > 24) {
            tvSyncState.setText(R.string.profile_err_name_long);
            return;
        }
        Integer age = intField(etAge, 1, 120);
        if (age == null) {
            tvSyncState.setText(R.string.profile_err_age);
            return;
        }
        Integer height = intField(etHeight, 50, 250);
        if (height == null) {
            tvSyncState.setText(R.string.profile_err_height);
            return;
        }
        Integer weight = intField(etWeight, 20, 300);
        if (weight == null) {
            tvSyncState.setText(R.string.profile_err_weight);
            return;
        }

        // 地址和资料一起保存：改完地址点保存即可让后续请求生效
        BackendClient.setBaseUrl(requireContext(), etServerUrl.getText().toString());

        profile = new UserProfile();
        profile.account = currentAccount();
        profile.name = name;
        profile.gender = gender;
        profile.age = age;
        profile.heightCm = height;
        profile.weightKg = weight;
        profile.dominantHand = dominantHand;
        store.save(profile.account, profile);
        updateNameHeader();

        if (!session.isLoggedIn()) {
            tvSyncState.setText(R.string.profile_sync_need_login);
            return;
        }
        if (!session.hasToken()) {
            tvSyncState.setText(R.string.profile_sync_offline);
            return;
        }

        btnSaveProfile.setEnabled(false);
        btnSaveProfile.setText(R.string.profile_saving);
        tvSyncState.setText(R.string.profile_sync_ing);
        BackendClient.saveProfileAsync(requireContext(), session.token(), profile, r -> {
            if (!isAdded()) return;
            btnSaveProfile.setEnabled(true);
            btnSaveProfile.setText(R.string.profile_save);
            if (r.ok) {
                session.setName(profile.name);
                tvSyncState.setText(getString(R.string.profile_sync_ok, timeText()));
                refreshAccountUi();
            } else {
                tvSyncState.setText(getString(R.string.profile_sync_fail, r.error));
            }
        });
    }

    private void logout() {
        final android.content.Context appCtx = requireContext().getApplicationContext();
        ConsultCloud.resetAgentMemory(appCtx, session.user());
        DeviceReporter.get(appCtx).stop();
        // LanClient.logout 会发网络请求，必须在后台线程执行
        new Thread(() -> {
            try {
                LanClient.logout(appCtx);
            } finally {
                if (isAdded()) requireActivity().runOnUiThread(() -> {
                    session.logout();
                    pulledFor = "";
                    loadLocal();
                    refreshAccountUi();
                    tvSyncState.setText("");
                    Toast.makeText(requireContext(), R.string.profile_logout_ok,
                            Toast.LENGTH_SHORT).show();
                });
            }
        }, "wg-logout").start();
    }

    // ============================================================
    // 登录 / 授权（原咨询页入口已迁到这里）
    // ============================================================

    private void showLoginDialog() {
        View body = LayoutInflater.from(requireContext())
                .inflate(R.layout.dialog_login, null);
        EditText account = body.findViewById(R.id.etAccount);
        EditText password = body.findViewById(R.id.etPassword);
        CheckBox agree = body.findViewById(R.id.cbConsent);

        TextView serverRow = body.findViewById(R.id.tvServer);
        serverRow.setText(getString(R.string.consult_server_fmt,
                BackendClient.baseUrl(requireContext())));
        serverRow.setOnClickListener(v -> showServerDialog(() ->
                serverRow.setText(getString(R.string.consult_server_fmt,
                        BackendClient.baseUrl(requireContext())))));

        TextView btnToggleAdvanced = body.findViewById(R.id.btnToggleAdvanced);
        View advancedLanBox = body.findViewById(R.id.advancedLanBox);
        btnToggleAdvanced.setOnClickListener(v -> {
            boolean open = advancedLanBox.getVisibility() != View.VISIBLE;
            advancedLanBox.setVisibility(open ? View.VISIBLE : View.GONE);
            btnToggleAdvanced.setText(open
                    ? R.string.consult_lan_advanced_hide : R.string.consult_lan_advanced);
        });

        CheckBox lanBox = body.findViewById(R.id.cbLan);
        EditText lanHost = body.findViewById(R.id.etLanHost);
        EditText lanPair = body.findViewById(R.id.etLanPair);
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

        dialog.setOnShowListener(d -> {
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            Button negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            positive.setBackgroundResource(R.drawable.bg_button_primary);
            positive.setTextColor(ContextCompat.getColor(requireContext(), R.color.on_primary));
            int pad = getResources().getDimensionPixelSize(R.dimen.space_10);
            positive.setPadding(pad, 0, pad, 0);
            negative.setTextColor(ContextCompat.getColor(requireContext(), R.color.primary));
            positive.setOnClickListener(v -> {
                String a = account.getText().toString().trim();
                String pw = password.getText().toString();
                if (a.isEmpty()) {
                    Toast.makeText(requireContext(), R.string.consult_err_account,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (pw.isEmpty()) {
                    Toast.makeText(requireContext(), R.string.consult_err_password,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!agree.isChecked()) {
                    Toast.makeText(requireContext(), R.string.consult_err_consent,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                positive.setEnabled(false);
                positive.setText(R.string.consult_logging_in);
                BackendClient.loginAsync(requireContext(), a, pw, r -> {
                    if (r.ok) {
                        session.login(a, ConsultSession.POLICY_VERSION, r.token, r.name);
                        connectLanIfNeeded(lanBox, lanHost, lanPair, a, pw);
                    } else if (r.offline) {
                        session.login(a, ConsultSession.POLICY_VERSION, "", "");
                        connectLanIfNeeded(lanBox, lanHost, lanPair, a, pw);
                    }
                    if (!isAdded()) return;
                    positive.setEnabled(true);
                    positive.setText(R.string.consult_login_agree);
                    if (r.ok) {
                        dialog.dismiss();
                        afterLogin(true);
                    } else if (r.offline) {
                        dialog.dismiss();
                        afterLogin(false);
                    } else {
                        Toast.makeText(requireContext(),
                                r.error.isEmpty() ? getString(R.string.consult_login_fail) : r.error,
                                Toast.LENGTH_SHORT).show();
                    }
                });
            });
        });
        dialog.show();
    }

    private void afterLogin(boolean online) {
        pulledFor = "";
        loadLocal();
        refreshAccountUi();
        pullFromCloud();
        ConsultStore.get(requireContext()).append(new ConsultMessage(
                ConsultMessage.SENDER_SYSTEM,
                getString(online ? R.string.consult_login_ok : R.string.consult_login_offline)));
        Toast.makeText(requireContext(),
                online ? R.string.consult_login_ok : R.string.consult_login_offline,
                Toast.LENGTH_SHORT).show();
    }

    /** 可选：把账号与腕带检测数据同步到局域网 PC 主机，与医生端/管理端共用一份库。 */
    private void connectLanIfNeeded(CheckBox box, EditText hostInput, EditText pairInput,
                                    String account, String password) {
        if (box == null || !box.isChecked()) return;
        final String base = normalizeLanBase(hostInput.getText().toString());
        final String pair = pairInput.getText().toString().trim();
        if (base.isEmpty()) {
            appendSystem(getString(R.string.consult_lan_need_host));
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
                    appendSystem(getString(R.string.consult_lan_ok_fmt,
                            BackendConfig.base(requireContext())));
                    DeviceReporter.get(requireContext()).start();
                } else {
                    appendSystem(getString(R.string.consult_lan_fail_fmt, ferr));
                }
            });
        }, "wg-lan-login").start();
    }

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
                    etServerUrl.setText(url);
                    Toast.makeText(requireContext(), R.string.consult_server_saved,
                            Toast.LENGTH_SHORT).show();
                    if (after != null) after.run();
                })
                .show();
    }

    private void appendSystem(String text) {
        ConsultStore.get(requireContext())
                .append(new ConsultMessage(ConsultMessage.SENDER_SYSTEM, text));
    }

    // ============================================================
    // 小工具
    // ============================================================

    private void setGender(int value) {
        gender = value;
        applyChipStyle(chipGenderMale, value == UserProfile.MALE);
        applyChipStyle(chipGenderFemale, value == UserProfile.FEMALE);
        applyChipStyle(chipGenderUnset, value == UserProfile.UNSET);
    }

    private void setHand(int value) {
        dominantHand = value;
        applyChipStyle(chipHandLeft, value == UserProfile.LEFT);
        applyChipStyle(chipHandRight, value == UserProfile.RIGHT);
        applyChipStyle(chipHandUnset, value == UserProfile.UNSET);
    }

    private void applyChipStyle(TextView chip, boolean selected) {
        chip.setBackgroundResource(selected
                ? R.drawable.bg_chip_selected
                : R.drawable.bg_pill_outline);
        chip.setTextColor(ContextCompat.getColor(requireContext(),
                selected ? R.color.primary : R.color.text_secondary));
        chip.setTypeface(null, selected
                ? android.graphics.Typeface.BOLD
                : android.graphics.Typeface.NORMAL);
    }

    /** 留空返回 0（未填写）；超出范围或非数字返回 null。 */
    private static Integer intField(EditText et, int min, int max) {
        String raw = et.getText().toString().trim();
        if (raw.isEmpty()) return 0;
        try {
            int v = Integer.parseInt(raw);
            return v >= min && v <= max ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String timeText() {
        return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date());
    }
}
