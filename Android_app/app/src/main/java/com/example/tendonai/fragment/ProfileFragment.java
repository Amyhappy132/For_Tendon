package com.example.tendonai.fragment;

import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.example.tendonai.MainActivity;
import com.example.tendonai.R;
import com.example.tendonai.data.BackendClient;
import com.example.tendonai.data.ConsultCloud;
import com.example.tendonai.data.ConsultSession;
import com.example.tendonai.data.ProfileStore;
import com.example.tendonai.data.UserProfile;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 「我的」页：编辑个人资料并同步云端。
 *
 * 数据流向：
 *   填写 → 先存本机（未登录也能用）→ 已登录且有 token 时 POST /api/user/profile；
 *   进入页面时若已登录，会从云端拉一次最新资料覆盖表单（避免多设备各改一半）。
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
        btnProfileLogin.setOnClickListener(v ->
                ((MainActivity) requireActivity()).openConsultTab());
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
        ConsultCloud.resetAgentMemory(requireContext(), session.user());
        session.logout();
        pulledFor = "";
        loadLocal();
        refreshAccountUi();
        tvSyncState.setText("");
        Toast.makeText(requireContext(), R.string.profile_logout_ok, Toast.LENGTH_SHORT).show();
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
