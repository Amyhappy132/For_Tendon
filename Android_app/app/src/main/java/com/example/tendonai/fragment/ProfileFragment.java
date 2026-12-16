package com.example.tendonai.fragment;

import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.example.tendonai.MainActivity;
import com.example.tendonai.R;
import com.example.tendonai.ble.BleManager;
import com.example.tendonai.data.LanClient;
import com.example.tendonai.data.BackendConfig;
import com.example.tendonai.data.ConsultSession;
import com.example.tendonai.data.DeviceReporter;
import com.example.tendonai.data.LanConnector;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 「我的」页：账户信息 + 个人设备。
 *
 * 登录逻辑统一为「账号 + 密码」：
 *   - 与患者端（PC 主程序）使用同一张 users 表、同一套账号密码；
 *   - 不再需要配对码：打开本页自动搜索局域网主机并静默完成免码接入（LanConnector）；
 *   - 首次使用可切到「注册」页签，注册成功后自动登录；
 *   - 登录成功写入 ConsultSession（含上传授权）并启动腕带数据上报。
 *
 * 咨询页未登录时不再弹登录框，而是直接跳到本页。
 */
public class ProfileFragment extends Fragment {

    private ConsultSession session;

    private View loginBox;
    private View accountBox;
    private TextView tabLogin;
    private TextView tabRegister;
    private EditText etUsername;
    private EditText etPassword;
    private EditText etPassword2;
    private CheckBox cbConsent;
    private Button btnSubmit;
    private TextView tvMsg;
    private TextView tvHostStatus;
    private TextView tvHostRetry;
    private TextView tvHostManual;
    private TextView tvName;
    private TextView tvRole;
    private TextView tvHost;
    private TextView tvConsent;
    private Button btnLogout;
    private TextView tvBandState;
    private TextView tvBandAddr;
    private Button btnManageBand;

    private boolean registerMode = false;
    private boolean submitting = false;
    private boolean discovering = false;

    private BleManager.Listener bleListener;

    public ProfileFragment() {
        super(R.layout.fragment_profile);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        session = ConsultSession.get(requireContext());

        loginBox = view.findViewById(R.id.profileLoginBox);
        accountBox = view.findViewById(R.id.profileAccountBox);
        tabLogin = view.findViewById(R.id.profileTabLogin);
        tabRegister = view.findViewById(R.id.profileTabRegister);
        etUsername = view.findViewById(R.id.profileUsername);
        etPassword = view.findViewById(R.id.profilePassword);
        etPassword2 = view.findViewById(R.id.profilePassword2);
        cbConsent = view.findViewById(R.id.profileConsent);
        btnSubmit = view.findViewById(R.id.profileSubmit);
        tvMsg = view.findViewById(R.id.profileMsg);
        tvHostStatus = view.findViewById(R.id.profileHostStatus);
        tvHostRetry = view.findViewById(R.id.profileHostRetry);
        tvHostManual = view.findViewById(R.id.profileHostManual);
        tvName = view.findViewById(R.id.profileName);
        tvRole = view.findViewById(R.id.profileRole);
        tvHost = view.findViewById(R.id.profileHost);
        tvConsent = view.findViewById(R.id.profileConsentInfo);
        btnLogout = view.findViewById(R.id.profileLogout);
        tvBandState = view.findViewById(R.id.profileBandState);
        tvBandAddr = view.findViewById(R.id.profileBandAddr);
        btnManageBand = view.findViewById(R.id.profileManageBand);

        tabLogin.setOnClickListener(v -> setMode(false));
        tabRegister.setOnClickListener(v -> setMode(true));
        btnSubmit.setOnClickListener(v -> submit());
        tvHostRetry.setOnClickListener(v -> discoverHost());
        tvHostManual.setOnClickListener(v -> showManualHostDialog());
        btnLogout.setOnClickListener(v -> doLogout());
        btnManageBand.setOnClickListener(v -> {
            if (getActivity() instanceof MainActivity) {
                ((MainActivity) getActivity()).selectTab(R.id.nav_band);
            }
        });

        setMode(false);
        refreshAccountUi();

        bleListener = new BleManager.Listener() {
            @Override
            public void onStateChanged(BleManager.State state, String message) {
                if (isAdded()) refreshDeviceUi();
            }

            @Override
            public void onFrame(com.example.tendonai.ble.BleProtocol.ImuFrame frame) { }

            @Override
            public void onSignal(int rssiDbm, int fps) { }

            @Override
            public void onError(String message) { }
        };
        BleManager.get(requireContext()).addListener(bleListener);
        refreshDeviceUi();

        discoverHost();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (session != null) refreshAccountUi();
        if (tvBandState != null) refreshDeviceUi();
    }

    @Override
    public void onDestroyView() {
        if (bleListener != null) {
            BleManager.get(requireContext()).removeListener(bleListener);
            bleListener = null;
        }
        super.onDestroyView();
    }

    // ============================================================
    // 登录 / 注册
    // ============================================================

    private void setMode(boolean register) {
        registerMode = register;
        if (etPassword2 != null) etPassword2.setVisibility(register ? View.VISIBLE : View.GONE);
        if (btnSubmit != null) {
            btnSubmit.setText(register ? R.string.profile_register_btn : R.string.profile_login_btn);
        }
        styleTab(tabLogin, !register);
        styleTab(tabRegister, register);
        if (tvMsg != null) tvMsg.setText("");
    }

    private void styleTab(TextView v, boolean on) {
        if (v == null) return;
        if (on) {
            v.setBackgroundResource(R.drawable.bg_pill_primary_light);
        } else {
            v.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        }
        v.setTextColor(ContextCompat.getColor(requireContext(), on ? R.color.primary : R.color.text_secondary));
        v.setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
    }

    private void setMsg(String text) {
        if (tvMsg != null) tvMsg.setText(text == null ? "" : text);
    }

    private void submit() {
        if (submitting || btnSubmit == null) return;
        final String user = etUsername.getText().toString().trim();
        final String pwd = etPassword.getText().toString();
        final String pwd2 = etPassword2.getText().toString();
        if (user.isEmpty()) { setMsg(getString(R.string.profile_err_username)); return; }
        if (pwd.isEmpty()) { setMsg(getString(R.string.profile_err_password)); return; }
        if (registerMode && !pwd.equals(pwd2)) {
            setMsg(getString(R.string.profile_err_password2));
            return;
        }
        if (!cbConsent.isChecked()) { setMsg(getString(R.string.profile_err_consent)); return; }
        if (BackendConfig.base(requireContext()).isEmpty()) {
            setMsg(getString(R.string.profile_err_host));
            if (!discovering) discoverHost();
            return;
        }

        submitting = true;
        btnSubmit.setEnabled(false);
        btnSubmit.setText(registerMode ? R.string.profile_registering : R.string.profile_logging_in);
        setMsg("");
        final boolean isReg = registerMode;
        final android.content.Context ctx = requireContext().getApplicationContext();
        final String pairOffMsg = getString(R.string.profile_err_pair_off);

        new Thread(() -> {
            String err = null;
            String role = "patient";
            try {
                LanClient.Resp r = isReg
                        ? LanClient.register(ctx, user, pwd)
                        : LanClient.login(ctx, user, pwd);
                if (!r.ok()) {
                    // 主机被管理员关闭了「允许自动配对」时给出可操作提示
                    err = "pair_required".equals(r.err()) ? pairOffMsg : r.msg();
                } else {
                    if (r.json != null && r.json.optJSONObject("user") != null) {
                        role = r.json.optJSONObject("user").optString("role", "patient");
                    }
                    // 登录成功顺手取 patient_id，写进配置供上报使用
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
            final String frole = role;
            if (!isAdded()) return;
            requireActivity().runOnUiThread(() -> {
                submitting = false;
                if (btnSubmit == null) return;
                btnSubmit.setEnabled(true);
                btnSubmit.setText(isReg ? R.string.profile_register_btn : R.string.profile_login_btn);
                if (ferr != null) {
                    // 失败不改本地登录态，把原因摆出来让用户改
                    setMsg("登录失败：" + ferr);
                    return;
                }
                // 登录成功即记录授权；随后开始腕带数据上报
                BackendConfig.saveRole(requireContext(), frole);
                session.login(user, ConsultSession.POLICY_VERSION);
                etPassword.setText("");
                etPassword2.setText("");
                setMsg("");
                refreshAccountUi();
                DeviceReporter.get(requireContext()).start();
                toast(isReg ? R.string.profile_register_ok : R.string.profile_login_ok);
            });
        }, "wg-profile-login").start();
    }

    private void doLogout() {
        ConsultCloudHelper.forgetUser(requireContext(), session.user());
        DeviceReporter.get(requireContext()).stop();
        LanClient.logout(requireContext().getApplicationContext());
        session.logout();
        setMsg("");
        refreshAccountUi();
        toast(R.string.profile_logout_ok);
    }

    private void refreshAccountUi() {
        if (loginBox == null) return;
        boolean loggedIn = session.isLoggedIn();
        loginBox.setVisibility(loggedIn ? View.GONE : View.VISIBLE);
        accountBox.setVisibility(loggedIn ? View.VISIBLE : View.GONE);
        if (loggedIn) {
            tvName.setText(getString(R.string.profile_account_name_fmt, session.user()));
            tvRole.setText(roleLabel(BackendConfig.role(requireContext())));
            String base = BackendConfig.base(requireContext());
            tvHost.setText(getString(R.string.profile_account_host_fmt, base.isEmpty() ? "—" : base));
            tvConsent.setText(getString(R.string.profile_account_consent_fmt, timeText(session.consentAt())));
        } else {
            refreshHostStatus();
        }
    }

    private int roleLabel(String role) {
        if ("admin".equals(role)) return R.string.profile_role_admin;
        if ("doctor".equals(role)) return R.string.profile_role_doctor;
        return R.string.profile_role_patient;
    }

    private static String timeText(long millis) {
        if (millis <= 0L) return "--";
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(millis));
    }

    // ============================================================
    // 主机自动发现（无配对码；主机端默认允许自动接入）
    // ============================================================

    private void discoverHost() {
        if (discovering || tvHostStatus == null) return;
        discovering = true;
        tvHostStatus.setText(R.string.profile_host_searching);
        tvHostRetry.setEnabled(false);
        final android.content.Context ctx = requireContext().getApplicationContext();
        new Thread(() -> {
            final LanConnector.Result r = LanConnector.autoPair(ctx, 3500L);
            if (!isAdded()) return;
            requireActivity().runOnUiThread(() -> {
                discovering = false;
                if (tvHostStatus == null) return;
                tvHostRetry.setEnabled(true);
                if (r.ok) {
                    String base = BackendConfig.base(requireContext());
                    tvHostStatus.setText(getString(R.string.profile_host_ready_fmt,
                            base.isEmpty() ? r.base : base));
                    if (!session.isLoggedIn()) refreshAccountUi();
                } else {
                    tvHostStatus.setText(r.message);
                }
            });
        }, "wg-profile-discover").start();
    }

    private void refreshHostStatus() {
        if (tvHostStatus == null) return;
        String base = BackendConfig.base(requireContext());
        if (!base.isEmpty()) {
            tvHostStatus.setText(getString(R.string.profile_host_ready_fmt, base));
        }
    }

    /** 极端网络（Wi-Fi 开了 AP 隔离）收不到广播时，手动填主机地址兜底；仍然不需要配对码。 */
    private void showManualHostDialog() {
        final EditText input = new EditText(requireContext());
        input.setHint(R.string.profile_host_manual_hint);
        input.setText(BackendConfig.base(requireContext()));
        input.setSelection(input.getText().length());
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        int pad = getResources().getDimensionPixelSize(R.dimen.space_20);
        input.setPadding(pad, pad, pad, pad);

        final AlertDialog dialog = new AlertDialog.Builder(requireContext())
                .setTitle(R.string.profile_host_manual)
                .setView(input)
                .setNegativeButton(R.string.consult_cancel, null)
                .setPositiveButton(R.string.profile_save, null)
                .create();

        dialog.setOnShowListener(d -> {
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            positive.setOnClickListener(v -> {
                final String base = normalizeBase(input.getText().toString().trim());
                if (base.isEmpty()) {
                    toast(R.string.profile_host_manual_bad);
                    return;
                }
                positive.setEnabled(false);
                final android.content.Context ctx = requireContext().getApplicationContext();
                new Thread(() -> {
                    String err = null;
                    try {
                        LanClient.Resp info = LanClient.lanInfo(base);
                        if (info.json == null || !info.ok()) {
                            err = "该地址不是可用的 WristGuard 主机";
                        } else {
                            boolean pairRequired = info.json.optBoolean("pair_required", true);
                            boolean auto = info.json.optBoolean("auto_pair", false);
                            if (pairRequired && !auto) {
                                err = "该主机未开启「允许自动配对」，请在管理端面板开启后再试";
                            }
                        }
                    } catch (IOException e) {
                        err = e.getMessage() == null ? "网络不可达" : e.getMessage();
                    }
                    final String ferr = err;
                    if (!isAdded()) return;
                    requireActivity().runOnUiThread(() -> {
                        Button b = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                        if (b != null) b.setEnabled(true);
                        if (ferr != null) {
                            tvHostStatus.setText(ferr);
                            return;
                        }
                        BackendConfig.saveServer(ctx, base, "");
                        BackendConfig.markAutoPaired(ctx);
                        tvHostStatus.setText(getString(R.string.profile_host_ready_fmt, base));
                        dialog.dismiss();
                    });
                }, "wg-host-manual").start();
            });
        });
        dialog.show();
    }

    /** 只填 IP 自动补 http:// 与默认端口 8770（管理端/主机端口）。 */
    private static String normalizeBase(String s) {
        if (s == null) return "";
        String v = s.trim();
        if (v.isEmpty()) return "";
        if (!v.startsWith("http://") && !v.startsWith("https://")) v = "http://" + v;
        String scheme = v.startsWith("https://") ? "https://" : "http://";
        String host = v.replaceFirst("^https?://", "").replaceAll("/+$", "");
        if (host.isEmpty()) return "";
        boolean hasPort = host.matches(".*:\\d+$");
        return scheme + host + (hasPort ? "" : ":8770");
    }

    // ============================================================
    // 个人设备
    // ============================================================

    private void refreshDeviceUi() {
        if (tvBandState == null) return;
        BleManager ble = BleManager.get(requireContext());
        BleManager.State st = ble.getState();
        String addr = ble.getConnectedAddress();
        if (addr == null || addr.isEmpty()) addr = ble.getSavedAddress();
        boolean bound = addr != null && !addr.isEmpty();

        tvBandAddr.setText(bound
                ? getString(R.string.profile_device_addr_fmt, addr)
                : getString(R.string.profile_device_addr_none));

        int label;
        if (st == BleManager.State.READY) {
            label = R.string.profile_band_connected;
        } else if (st == BleManager.State.CONNECTING || st == BleManager.State.CONNECTED) {
            label = R.string.profile_band_connecting;
        } else if (st == BleManager.State.SCANNING) {
            label = R.string.profile_band_scanning;
        } else if (bound) {
            label = R.string.profile_band_bound;
        } else {
            label = R.string.profile_band_disconnected;
        }
        tvBandState.setText(label);
        tvBandState.setTextColor(ContextCompat.getColor(requireContext(),
                st == BleManager.State.READY ? R.color.primary : R.color.text_secondary));
    }

    private void toast(int res) {
        Toast.makeText(requireContext(), res, Toast.LENGTH_SHORT).show();
    }

    /** 退出登录时清掉该账号在本机 AI 引擎里的多轮记忆（复用原咨询页逻辑）。 */
    private static final class ConsultCloudHelper {
        static void forgetUser(android.content.Context ctx, String user) {
            try {
                com.example.tendonai.data.ConsultCloud.resetAgentMemory(ctx, user);
            } catch (Throwable ignored) {
                // 本地 Agent 未就绪时清记忆失败不影响退出
            }
        }
    }
}
