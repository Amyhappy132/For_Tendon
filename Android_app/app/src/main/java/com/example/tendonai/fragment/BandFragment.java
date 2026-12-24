package com.example.tendonai.fragment;

import android.app.Dialog;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.Animation;
import android.view.animation.LinearInterpolator;
import android.view.animation.RotateAnimation;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.example.tendonai.R;
import com.example.tendonai.ble.BleManager;
import com.example.tendonai.ble.BleProtocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 手环连接 (Band connection) tab —— 已接入真实 BLE 链路。
 *
 * 布局：res/layout/fragment_band.xml（雷达盘见 include_device_radar.xml）
 *       「添加设备」页：res/layout/dialog_add_device.xml + item_scan_device.xml
 * 链路：com.example.tendonai.ble.BleManager（单例，跨 Tab 保持连接）
 *
 * 已实现：
 *   - 运行时权限（Android 12+ BLUETOOTH_SCAN/CONNECT；Android 11- 定位权限）
 *   - 蓝牙开关检查与引导开启
 *   - 扫描 ESP32-C3 并自动连接 / 「添加设备」列表选择连接
 *   - 50Hz 关节角实时显示、RSSI、帧率、连接状态
 *   - 下行：重新校准（0x01）、振动指令（0xBB 帧）
 *
 * 仍为占位（业务层，需自行实现）：
 *   - openWearGuide() 佩戴引导页
 *   - 监测数据的本地存储 / 上报（见 startMonitoring() 的 TODO）
 */
public class BandFragment extends Fragment implements BleManager.Listener {

    private BleManager ble;

    // 视图
    private TextView tvSignal, tvPosture, tvFps;
    private TextView tvCalib1, tvCalib2, tvCalib3;
    private ProgressBar barCalib1, barCalib2, barCalib3;
    private float lastAngleDeg;
    private boolean hasAngle;
    private TextView tvBandState, tvBandHint, tvBandStatus, tvBandSub;
    private TextView tvDev1Name, tvDev1Sub, tvDev1Status;
    private TextView tvRadarLabel;
    private TextView btnStartMonitor;
    private TextView btnConnectAction;
    private View dotBandConnected;
    private View radarSweep;

    // 「添加设备」全屏页
    private AlertDevicePicker picker;

    // 姿态文案刷新节流（50Hz 数据不必每帧刷 UI）
    private long lastPostureUiUpdate;

    private boolean monitoring;
    /** 每个 Fragment 实例只自动发起一次连接流程，避免权限弹窗/扫描被重复触发。 */
    private boolean autoConnectDone;

    /**
     * 从首页「未连接装置」点进来：进页面直接打开「搜索附近设备」，
     * 而不是静默扫描等它自己连上。
     *
     * <p>权限 / 蓝牙开关没打开时会保持为 true，等用户授权回来后继续补开，
     * 不会出现"授权完了却什么都没发生"。
     */
    private boolean wantPickerOnEnter;

    private static final String ARG_OPEN_PICKER = "arg_open_picker";

    public static BandFragment newInstance(boolean openPicker) {
        BandFragment f = new BandFragment();
        if (openPicker) {
            Bundle args = new Bundle();
            args.putBoolean(ARG_OPEN_PICKER, true);
            f.setArguments(args);
        }
        return f;
    }

    /** 雷达扇形旋转动画（每个 View 各自持有实例，不能共用同一个 Animation）。 */
    private RotateAnimation mainRadarAnimation;

    public BandFragment() {
        super(R.layout.fragment_band);
    }

    // ============================================================
    // 权限 / 蓝牙开关
    // ============================================================

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                if (ble == null || !isAdded()) return;
                boolean granted = !result.isEmpty();
                for (Map.Entry<String, Boolean> e : result.entrySet()) {
                    if (!Boolean.TRUE.equals(e.getValue())) { granted = false; break; }
                }
                if (granted) {
                    // 从首页「去连接」进来的，授权完要继续把装置列表打开
                    if (wantPickerOnEnter) addDevice();
                    else checkBluetoothThenScan();
                } else {
                    wantPickerOnEnter = false;
                    toast(R.string.ble_need_permission);
                    renderState(BleManager.State.IDLE, getString(R.string.ble_state_idle));
                }
            });

    private final ActivityResultLauncher<Intent> enableBtLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (ble == null || !isAdded()) return;
                if (ble.isBluetoothEnabled()) {
                    if (wantPickerOnEnter) addDevice();
                    else checkBluetoothThenScan();
                } else {
                    toast(R.string.ble_enable_bluetooth);
                }
            });

    // ============================================================
    // 生命周期
    // ============================================================

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ble = BleManager.get(requireContext());
        Bundle args = getArguments();
        wantPickerOnEnter = args != null && args.getBoolean(ARG_OPEN_PICKER, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        tvSignal  = view.findViewById(R.id.tvSignal);
        tvPosture = view.findViewById(R.id.tvPosture);
        tvFps     = view.findViewById(R.id.tvFps);
        tvCalib1  = view.findViewById(R.id.tvCalib1);
        tvCalib2  = view.findViewById(R.id.tvCalib2);
        tvCalib3  = view.findViewById(R.id.tvCalib3);
        barCalib1 = view.findViewById(R.id.barCalib1);
        barCalib2 = view.findViewById(R.id.barCalib2);
        barCalib3 = view.findViewById(R.id.barCalib3);
        tvBandState  = view.findViewById(R.id.tvBandState);
        tvBandHint   = view.findViewById(R.id.tvBandHint);
        tvBandStatus = view.findViewById(R.id.tvBandStatus);
        tvBandSub    = view.findViewById(R.id.tvBandSub);
        tvDev1Name   = view.findViewById(R.id.tvDev1Name);
        tvDev1Sub    = view.findViewById(R.id.tvDev1Sub);
        tvDev1Status = view.findViewById(R.id.tvDev1Status);
        tvRadarLabel = view.findViewById(R.id.tvRadarLabel);
        btnStartMonitor = view.findViewById(R.id.btnStartMonitor);
        btnConnectAction = view.findViewById(R.id.btnConnectAction);
        view.findViewById(R.id.btnWristMotion).setOnClickListener(v ->
                startActivity(new android.content.Intent(requireContext(),
                        com.example.tendonai.WristMotionActivity.class)));
        dotBandConnected = view.findViewById(R.id.dotBandConnected);
        radarSweep = view.findViewById(R.id.radarSweep);

        view.findViewById(R.id.btnRefresh).setOnClickListener(v -> refreshConnection());
        view.findViewById(R.id.btnAddDevice).setOnClickListener(v -> addDevice());
        btnConnectAction.setOnClickListener(v -> onConnectAction());
        view.findViewById(R.id.btnStartMonitor).setOnClickListener(v -> startMonitoring());
        view.findViewById(R.id.btnWearGuide).setOnClickListener(v -> openWearGuide());
        view.findViewById(R.id.btnBleDiag).setOnClickListener(v -> showBleDiagnostics());
        view.findViewById(R.id.btnCalibrate).setOnClickListener(v -> onCalibrate());
        view.findViewById(R.id.cardCalib).setOnClickListener(v -> onCalibrate());
        view.findViewById(R.id.rowDev1).setOnClickListener(v -> onDeviceClick(0));

        ble.addListener(this);

        // 首次进入：先用当前状态渲染；连接流程统一放到 onResume 触发一次
        renderState(ble.getState(), stateText(ble.getState()));
    }

    @Override
    public void onResume() {
        super.onResume();
        if (ble == null || autoConnectDone || ble.isReady() || !isAdded()) return;
        autoConnectDone = true;

        if (wantPickerOnEnter) {
            // 从首页点「去连接」进来的：直接把装置列表摆出来让他挑，
            // 不再走"静默扫描 → 自己连上"那条路（用户看不见发生了什么）。
            addDevice();
        } else {
            ensureConnection();
        }
    }

    @Override
    public void onDestroyView() {
        if (ble != null) ble.removeListener(this);
        if (picker != null) { picker.dismiss(); picker = null; }
        if (radarSweep != null) radarSweep.clearAnimation();
        super.onDestroyView();
    }

    // ============================================================
    // 连接流程
    // ============================================================

    /** 权限 → 蓝牙开关 → 扫描，任一步缺失都会引导用户。 */
    private void ensureConnection() {
        ensureConnection(false);
    }

    /**
     * @param userTriggered 是否是用户主动点的。主动点的时候多说一句「正在搜索」，
     *                      否则点了之后只有雷达转，看着像没反应。
     */
    private void ensureConnection(boolean userTriggered) {
        if (!isAdded()) return;
        if (ble.isReady()) return;                       // 已经连上，不重复扫

        if (!ble.isBleAvailable()) { toast(R.string.ble_not_supported); return; }
        if (!ble.hasAllPermissions()) {
            permissionLauncher.launch(BleManager.requiredPermissions());
            return;
        }
        checkBluetoothThenScan(userTriggered);
    }

    private void checkBluetoothThenScan() {
        checkBluetoothThenScan(false);
    }

    private void checkBluetoothThenScan(boolean userTriggered) {
        if (!ble.isBluetoothEnabled()) {
            try {
                enableBtLauncher.launch(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            } catch (SecurityException | android.content.ActivityNotFoundException e) {
                // 部分系统不允许 ACTION_REQUEST_ENABLE，退回系统蓝牙设置页
                try {
                    enableBtLauncher.launch(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
                } catch (Exception ignored) {
                    toast(R.string.ble_enable_bluetooth);
                }
            }
            return;
        }
        if (!ble.isLocationServiceOn()) {
            toast(R.string.ble_need_location);
            return;
        }
        ble.startScan();
        if (userTriggered) toast(R.string.band_scan_toast);
    }

    /**
     * 主按钮：同一个位置走完「搜索 → 连接 → 断开」，用户不用记下一步该点哪。
     * 状态由 BleManager 决定，按钮文案跟着变（见 renderConnectAction）。
     */
    private void onConnectAction() {
        if (!isAdded() || ble == null) return;
        BleManager.State s = ble.getState();

        switch (s) {
            case READY:
            case CONNECTING:
            case CONNECTED:
                ble.disconnect();
                toast(R.string.band_disconnected_toast);
                return;
            case SCANNING:
                ble.stopScan();
                return;
            default:
                ensureConnection(true);
        }
    }

    /** 点击刷新：断开后重新扫描连接。 */
    private void refreshConnection() {
        if (!isAdded()) return;
        if (!ble.hasAllPermissions()) {
            ensureConnection();
            return;
        }
        ble.disconnect();
        monitoring = false;
        btnStartMonitor.setText(R.string.band_start);
        checkBluetoothThenScan();
    }

    /** 点击「搜索附近设备」：打开全屏扫描页，用户手动选择设备连接。 */
    private void addDevice() {
        if (!isAdded()) return;
        if (!ble.isBleAvailable()) { toast(R.string.ble_not_supported); return; }
        if (!ble.hasAllPermissions()) { ensureConnection(true); return; }
        if (!ble.isBluetoothEnabled()) { checkBluetoothThenScan(true); return; }
        if (!ble.isLocationServiceOn()) { toast(R.string.ble_need_location); return; }

        if (picker == null) picker = new AlertDevicePicker();
        wantPickerOnEnter = false;
        picker.show();
        ble.startScanForDevices();
    }

    /** 点击「重新校准」：写 0x01 到数据特征，固件把当前姿态设为关节零位。 */
    private void onCalibrate() {
        if (!ble.isReady()) {
            toast(R.string.ble_monitor_need_connect);
            return;
        }
        ble.calibrate();
        toast(R.string.ble_calibrate_sent);
    }

    /** 点击「开始今日监测」。 */
    private void startMonitoring() {
        if (!ble.isReady()) {
            toast(R.string.ble_monitor_need_connect);
            ensureConnection();
            return;
        }
        monitoring = !monitoring;
        if (monitoring) {
            btnStartMonitor.setText(R.string.ble_monitor_started);
            // 用一次短振动作为「已开始」的硬件反馈，同时验证 0xBB 下行通道
            ble.vibrate(300);
            toast(R.string.ble_monitor_started);
        } else {
            btnStartMonitor.setText(R.string.band_start);
        }
        // TODO: implement — 在这里开启本地采样会话（写数据库 / 记录起止时间 / 上报），
        //       实时帧已经通过 onFrame(BleProtocol.ImuFrame) 回调送达，可直接消费。
    }

    /**
     * 蓝牙链路诊断：把扫描/连接/订阅/收包/解帧的结果直接呈现给使用者。
     * 固件正常但传感器 I2C 挂掉时，这里会显示「通知块有、有效帧停」，能一眼区分协议问题和硬件问题。
     */
    private void showBleDiagnostics() {
        new AlertDialog.Builder(requireContext())
                .setTitle(R.string.band_diag_title)
                .setMessage(getString(R.string.band_diag_hint) + "\n\n" + ble.getDiagnostics())
                .setPositiveButton(R.string.consult_cancel, null)
                .show();
    }

    /** 点击「查看佩戴指引」——预留业务页。 */
    private void openWearGuide() {
        // TODO: implement — 打开佩戴指引（图文 / 视频）
        toast(R.string.ble_guide_todo);
    }

    /** 点击已保存的设备：连着就问「断开 / 忘记」，没连就进搜索页。 */
    private void onDeviceClick(int index) {
        if (!isAdded() || ble == null) return;
        if (index != 0) { addDevice(); return; }

        BleManager.State s = ble.getState();
        boolean linked = s == BleManager.State.READY
                || s == BleManager.State.CONNECTING
                || s == BleManager.State.CONNECTED;
        if (!linked) {
            addDevice();
            return;
        }

        showDeviceActions();
    }

    /** 已连接装置的操作卡：断开 / 忘记 / 取消。 */
    private void showDeviceActions() {
        if (!isAdded()) return;

        View root = LayoutInflater.from(requireContext())
                .inflate(R.layout.dialog_device_actions, null);
        final Dialog dlg = new Dialog(requireContext());
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(root);

        String addr = ble.getConnectedAddress() != null
                ? ble.getConnectedAddress() : ble.getSavedAddress();
        TextView tvAddr = root.findViewById(R.id.tvActAddr);
        if (tvAddr != null) {
            tvAddr.setText(addr == null
                    ? getString(R.string.band_dev1)
                    : getString(R.string.ble_device_default, addr));
        }

        root.findViewById(R.id.btnActCancel).setOnClickListener(v -> dlg.dismiss());
        root.findViewById(R.id.btnActDisconnect).setOnClickListener(v -> {
            dlg.dismiss();
            ble.disconnect();
            toast(R.string.band_disconnected_toast);
        });
        root.findViewById(R.id.btnActForget).setOnClickListener(v -> {
            dlg.dismiss();
            // 忘记 = 清掉保存的地址 + 断开，否则下次开机又会自动连回来
            ble.forgetAddress();
            ble.disconnect();
            toast(R.string.band_forgotten);
            renderState(ble.getState(), stateText(ble.getState()));
        });

        Window w = dlg.getWindow();
        if (w != null) w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        dlg.show();
    }

    // ============================================================
    // 雷达盘扫描动画
    // ============================================================

    private static RotateAnimation newRadarAnimation() {
        RotateAnimation anim = new RotateAnimation(0f, 360f,
                Animation.RELATIVE_TO_SELF, 0.5f,
                Animation.RELATIVE_TO_SELF, 0.5f);
        anim.setDuration(3600);
        anim.setRepeatCount(Animation.INFINITE);
        anim.setInterpolator(new LinearInterpolator());
        return anim;
    }

    private static void startRadar(View sweep, RotateAnimation anim) {
        if (sweep == null || anim == null) return;
        sweep.clearAnimation();
        sweep.setAlpha(1f);
        sweep.startAnimation(anim);
    }

    private static void stopRadar(View sweep) {
        if (sweep == null) return;
        sweep.clearAnimation();
        sweep.setAlpha(0.5f);
    }

    // ============================================================
    // BleManager.Listener
    // ============================================================

    @Override
    public void onStateChanged(BleManager.State state, String message) {
        if (!isAdded() || getView() == null) return;
        renderState(state, message);
    }

    @Override
    public void onFrame(BleProtocol.ImuFrame frame) {
        if (!isAdded() || getView() == null) return;

        // 节流到 ~10Hz，避免 50Hz 下频繁刷 TextView
        long now = System.currentTimeMillis();
        if (now - lastPostureUiUpdate >= 100L) {
            lastPostureUiUpdate = now;
            tvPosture.setText(frame.postureText());
            lastAngleDeg = Math.abs(frame.jointDeg);
            hasAngle = true;
            renderCalibRows();
        }
    }

    @Override
    public void onSignal(int rssiDbm, int fps) {
        if (!isAdded() || getView() == null) return;
        if (rssiDbm != Integer.MIN_VALUE && tvSignal != null) {
            tvSignal.setText(getString(R.string.ble_signal_value, rssiDbm));
        }
        if (tvFps != null) {
            // 数据停了就别再显示最后那次算出来的帧率（那会让"卡住"看起来像"在跑"）
            tvFps.setText(ble.isStreaming()
                    ? getString(R.string.band_fps_value_fmt, fps)
                    : getString(R.string.band_fps_idle));
        }
        // RSSI 每 2 秒回调一次：正好用来把「数据是否还在流动」的最新状态刷到界面上
        renderCalibRows();
    }

    @Override
    public void onError(String message) {
        if (isAdded() && getView() != null && message != null) toast(message);
    }

    @Override
    public void onDeviceFound(String name, String address, int rssiDbm) {
        if (picker != null) picker.add(name, address, rssiDbm);
    }

    // ============================================================
    // UI 渲染
    // ============================================================

    private void renderState(BleManager.State state, String message) {
        // BLE 回调可能在 onDestroyView 之后仍投递到主线程队列里，
        // 此时所有 view 引用都已失效，任何一处解引用都会 NPE 闪退。
        if (tvBandState == null || tvBandHint == null || tvBandStatus == null
                || tvBandSub == null || tvDev1Name == null || tvDev1Sub == null
                || tvDev1Status == null || btnStartMonitor == null) {
            return;
        }
        // 主标题只放短状态；「未找到 ESP32-C3，请确认…」这种长句子挪到副标题，
        // 否则标题被撑成两行，整页重心全乱了。
        tvBandState.setText(stateText(state));

        boolean ready = state == BleManager.State.READY;
        tvBandSub.setText(ready ? R.string.band_sub_online : R.string.band_sub_offline);
        boolean scanning = state == BleManager.State.SCANNING;
        boolean busy = scanning || state == BleManager.State.CONNECTING
                || state == BleManager.State.CONNECTED;

        // 扫描时旋转雷达扇形；就绪后保留一圈很淡的扫描光
        if (scanning) {
            // 每次进入扫描都换一个新动画实例，避免复用已结束的 Animation 不重启
            mainRadarAnimation = newRadarAnimation();
            startRadar(radarSweep, mainRadarAnimation);
        } else {
            stopRadar(radarSweep);
        }
        if (tvRadarLabel != null) {
            tvRadarLabel.setText(scanning ? R.string.band_scanning : R.string.band_model);
        }

        if (scanning) {
            tvBandHint.setText(R.string.ble_status_scanning);
            tvBandStatus.setText(R.string.ble_status_scanning);
        } else if (busy) {
            tvBandHint.setText(R.string.ble_state_connected);
            tvBandStatus.setText(R.string.ble_state_connected);
        } else if (ready) {
            tvBandHint.setText(R.string.band_ready_sub);
            tvBandStatus.setText(R.string.ble_status_ready);
        } else {
            tvBandHint.setText(R.string.band_ready_sub);
            tvBandStatus.setText(R.string.ble_status_offline);
        }

        // 失败原因（超时 / 权限 / 蓝牙没开）放在副标题里说明，这是用户唯一能看到的解释
        if (message != null && !message.isEmpty()
                && !message.contentEquals(tvBandState.getText())) {
            tvBandHint.setText(message);
        }

        // 固件 56 字节帧只包含姿态四元数与关节角、帧计数；
        // 温度/电量/佩戴时长并未上报，因此这一屏只展示真实可测的三个量。
        boolean streaming = ble.isStreaming();
        if (tvFps != null) {
            tvFps.setText(streaming
                    ? getString(R.string.band_fps_value_fmt, ble.getCurrentFps())
                    : getString(R.string.band_fps_idle));
        }

        if (dotBandConnected != null) {
            dotBandConnected.setBackgroundResource(ready
                    ? R.drawable.bg_dot_green : R.drawable.bg_dot_gray);
        }

        // 断开后不能继续把上一次的角度/信号留在页面上，否则「未连接」旁边还跟着
        // 一个 -38 dBm 和 -0.1°，看着像还在收数据。
        if (!streaming) {
            hasAngle = false;
            if (tvPosture != null) tvPosture.setText(R.string.common_na);
            if (tvSignal != null) tvSignal.setText(R.string.common_na);
        }

        renderConnectAction(state);

        // 设备行：连上 / 搜索中 / 记得但没连 / 从没添加过，四种说法都不一样。
        // 只显示 MAC 是不够的 —— 用户需要知道「现在该点什么」。
        String addr = ble.getConnectedAddress();
        if (addr == null) addr = ble.getSavedAddress();

        if (ready && addr != null) {
            tvDev1Name.setText(getString(R.string.ble_device_default, addr));
            tvDev1Sub.setText(R.string.band_row_ready);
            tvDev1Status.setText(R.string.band_status_connected);
            tvDev1Status.setBackgroundResource(R.drawable.bg_chip_green);
            tvDev1Status.setTextColor(ContextCompat.getColor(requireContext(), R.color.primary));
        } else if (scanning) {
            tvDev1Name.setText(addr != null
                    ? getString(R.string.ble_device_default, addr)
                    : getString(R.string.band_dev1));
            tvDev1Sub.setText(R.string.band_row_scanning);
            tvDev1Status.setText(R.string.ble_status_scanning);
            tvDev1Status.setBackgroundResource(R.drawable.bg_tag_neutral);
            tvDev1Status.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_tertiary));
        } else if (addr != null) {
            tvDev1Name.setText(getString(R.string.ble_device_default, addr));
            tvDev1Sub.setText(R.string.band_row_off);
            tvDev1Status.setText(R.string.ble_device_offline);
            tvDev1Status.setBackgroundResource(R.drawable.bg_tag_neutral);
            tvDev1Status.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_tertiary));
        } else {
            tvDev1Name.setText(R.string.band_dev1);
            tvDev1Sub.setText(R.string.band_row_off);
            tvDev1Status.setText(R.string.ble_device_offline);
            tvDev1Status.setBackgroundResource(R.drawable.bg_tag_neutral);
            tvDev1Status.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_tertiary));
        }

        renderCalibRows();

        if (!ready && monitoring) {
            monitoring = false;
            btnStartMonitor.setText(R.string.band_start);
        }
    }

    /**
     * 主按钮的文案与样式：扫描中/连接中 → 「停止」，就绪 → 「断开」，其余 → 「搜索并连接」。
     * 一个按钮覆盖全流程，页面上永远有一个「下一步该点这里」。
     */
    private void renderConnectAction(BleManager.State state) {
        if (btnConnectAction == null || !isAdded()) return;

        int textId;
        boolean primary = true;
        switch (state) {
            case SCANNING:
                textId = R.string.band_cta_scanning;
                break;
            case CONNECTING:
            case CONNECTED:
                textId = R.string.band_cta_connecting;
                break;
            case READY:
                textId = R.string.band_cta_ready;
                primary = false;
                break;
            default:
                textId = R.string.band_cta_connect;
        }

        btnConnectAction.setText(textId);
        int fg = ContextCompat.getColor(requireContext(),
                primary ? R.color.on_primary : R.color.primary);
        btnConnectAction.setTextColor(fg);
        btnConnectAction.setBackgroundResource(primary
                ? R.drawable.bg_pill_green_dark : R.drawable.bg_pill_outline);
        btnConnectAction.setCompoundDrawableTintList(ColorStateList.valueOf(fg));
    }

    /**
     * 「佩戴校准」卡片的三行：连接状态 / 当前姿态角 / 采样帧率。
     * 固件不上报温度、电量、贴合压力等字段，所以这里只显示真实能拿到的量。
     */
    private void renderCalibRows() {
        if (tvCalib1 == null || barCalib1 == null || tvCalib2 == null
                || barCalib2 == null || tvCalib3 == null || barCalib3 == null) {
            return;
        }
        boolean ready = ble.isReady();
        boolean streaming = ble.isStreaming();
        // 数据停了（I2C 掉线 / 传感器松）就别再显示上一次的角度：
        // 第三行帧率已经会变成 "--"，第二行还留着实时的角度会自相矛盾。
        if (!streaming) hasAngle = false;

        tvCalib1.setText(ready ? R.string.band_online_short : R.string.band_offline_short);
        barCalib1.setProgress(ready ? 100 : 0);

        tvCalib2.setText(hasAngle
                ? String.format(java.util.Locale.CHINA, "%.0f°", lastAngleDeg)
                : getString(R.string.common_na));
        barCalib2.setProgress(hasAngle
                ? Math.round(Math.min(1f, lastAngleDeg / 90f) * 100f) : 0);

        int fps = ble.getCurrentFps();
        tvCalib3.setText(streaming
                ? getString(R.string.band_fps_value_fmt, fps)
                : getString(R.string.common_na));
        barCalib3.setProgress(streaming ? Math.min(100, fps * 2) : 0);
    }

    private String stateText(BleManager.State s) {
        switch (s) {
            case SCANNING:     return getString(R.string.ble_state_scanning);
            case CONNECTING:   return getString(R.string.ble_state_connecting);
            case CONNECTED:    return getString(R.string.ble_state_connected);
            case READY:        return getString(R.string.ble_state_ready);
            case DISCONNECTED: return getString(R.string.ble_state_disconnected);
            default:           return getString(R.string.ble_state_idle);
        }
    }

    /**
     * 当前真正处于连接链路中的地址；没连上（哪怕之前连过）返回 null。
     * 断开后 BleManager 仍保留 connectedAddress 以便重连，所以不能直接用它判断。
     */
    private String linkedAddress() {
        if (ble == null) return null;
        switch (ble.getState()) {
            case READY:
            case CONNECTING:
            case CONNECTED:
                return ble.getConnectedAddress();
            default:
                return null;
        }
    }

    private void toast(int resId) { toast(getString(resId)); }
    private void toast(String msg) {
        if (isAdded() && msg != null) {
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show();
        }
    }

    // ============================================================
    // 「搜索装置」全屏页
    // ============================================================

    /** 扫描列表里的一台装置（用来按信号排序、去重）。 */
    private static final class ScanDev {
        final String address;
        String name;
        int rssi;

        ScanDev(String address, String name, int rssi) {
            this.address = address;
            this.name = name;
            this.rssi = rssi;
        }
    }

    private final class AlertDevicePicker {
        private final List<ScanDev> devs = new ArrayList<>();
        private Dialog dialog;
        private View root;
        private LinearLayout list;
        private TextView empty, count;
        private View sweep;
        private RotateAnimation anim;
        /** 列表里实际显示了几行（含「已连接」那一行），用来决定空态和计数。 */
        private int shownCount;

        /** 搜了 6 秒还是空的，就把「没找到怎么办」写进空态，别让人对着转圈干等。 */
        private final Runnable hintTask = () -> {
            if (empty != null && shownCount == 0) {
                empty.setText(R.string.band_scan_none);
            }
        };

        void show() {
            if (!isAdded()) return;
            devs.clear();
            shownCount = 0;

            root = LayoutInflater.from(requireContext())
                    .inflate(R.layout.dialog_add_device, null);
            list  = root.findViewById(R.id.llScanDevices);
            empty = root.findViewById(R.id.tvScanEmpty);
            count = root.findViewById(R.id.tvScanCount);
            sweep = root.findViewById(R.id.radarSweep);

            TextView label = root.findViewById(R.id.tvRadarLabel);
            if (label != null) label.setText(R.string.band_scanning);
            View dot = root.findViewById(R.id.dotBandConnected);
            if (dot != null) dot.setBackgroundResource(R.drawable.bg_dot_gray);

            root.findViewById(R.id.btnCloseScan).setOnClickListener(v -> {
                ble.stopScan();
                dismiss();
            });
            View rescan = root.findViewById(R.id.btnRescan);
            if (rescan != null) rescan.setOnClickListener(v -> rescan());

            if (dialog != null && dialog.isShowing()) dialog.dismiss();
            dialog = new Dialog(requireContext());
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setContentView(root);
            dialog.setOnDismissListener(d -> {
                ble.stopScan();
                picker = null;
            });
            Window w = dialog.getWindow();
            if (w != null) {
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT);
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            }
            dialog.show();

            anim = newRadarAnimation();
            startRadar(sweep, anim);
            refreshListState();
            root.removeCallbacks(hintTask);
            root.postDelayed(hintTask, 6000L);
        }

        /** 重新搜一遍：清空列表、重新转雷达，不用退出重进这个页面。 */
        private void rescan() {
            if (!isAdded() || root == null) return;
            devs.clear();
            shownCount = 0;
            if (list != null) list.removeAllViews();
            if (empty != null) {
                empty.setText(R.string.band_scan_searching);
                empty.setVisibility(View.VISIBLE);
            }
            refreshListState();
            if (anim == null) anim = newRadarAnimation();
            startRadar(sweep, anim);
            ble.startScanForDevices();
            root.removeCallbacks(hintTask);
            root.postDelayed(hintTask, 6000L);
        }

        void add(String name, String address, int rssi) {
            // 扫描回调可能在 Fragment 已 detach 时才到达，
            // 此时 requireContext() 会抛 IllegalStateException。
            if (address == null || root == null || list == null || !isAdded()) return;

            for (int i = 0; i < devs.size(); i++) {
                ScanDev d = devs.get(i);
                if (d.address.equals(address)) {
                    // 同一台会被反复上报：只更新信号，不重复插行
                    if (d.rssi != rssi) { d.rssi = rssi; renderList(); }
                    return;
                }
            }
            devs.add(new ScanDev(address, name, rssi));
            renderList();
        }

        /**
         * 整表重画：按信号从强到弱排，最强的那台标「信号最好」并给实心按钮。
         * 装置一般只有一两台，重画比维护插入顺序简单也不会错。
         *
         * <p>已经连着的那台单独排在最前面：装置连上之后通常就停止广播了，
         * 只按扫描结果画会出现「明明连着，搜索页却一台都没有」的怪现象。
         */
        private void renderList() {
            if (list == null || !isAdded()) return;
            list.removeAllViews();
            Collections.sort(devs, (a, b) -> Integer.compare(b.rssi, a.rssi));

            // 只有「链路还在」的时候才算已连接：BleManager 断开后仍会保留
            // connectedAddress（供重连用），直接拿它判断会把刚断开的装置
            // 标成「已连接」，按钮也就点不动了。
            final String linked = linkedAddress();
            List<ScanDev> shown = new ArrayList<>();
            if (linked != null) {
                boolean listed = false;
                for (ScanDev d : devs) {
                    if (d.address.equals(linked)) { listed = true; break; }
                }
                if (!listed) {
                    // 已连接但已经停止广播：用当前 RSSI 补一条，RSSI 未知时按中等信号兜底，
                    // 免得算出一个几公里的"距离"
                    int rssi = ble.getCurrentRssi();
                    if (rssi == Integer.MIN_VALUE || rssi < -100) rssi = -70;
                    shown.add(new ScanDev(linked, null, rssi));
                }
            }
            shown.addAll(devs);
            shownCount = shown.size();

            int rank = 0;   // 只在「未连接的装置」里排名，用来标信号最好
            for (final ScanDev d : shown) {
                View row = LayoutInflater.from(requireContext())
                        .inflate(R.layout.item_scan_device, list, false);
                TextView tvName = row.findViewById(R.id.tvScanName);
                TextView tvSub  = row.findViewById(R.id.tvScanSub);
                TextView btn    = row.findViewById(R.id.btnPair);
                TextView badge  = row.findViewById(R.id.tvScanBadge);
                ImageView icon  = row.findViewById(R.id.ivScanIcon);

                String label = (d.name == null || d.name.trim().isEmpty())
                        ? getString(R.string.ble_device_name) : d.name.trim();
                // RSSI → 粗略距离（1m 处标定 -59dBm，路径损耗指数 2）
                double distance = Math.pow(10d, (-59 - d.rssi) / 20.0);
                tvName.setText(label);
                // 普通人看不懂 dBm，换成「信号强 / 一般 / 弱 + 大概几米」
                tvSub.setText(getString(R.string.band_scan_item_fmt,
                        signalWord(d.rssi), distance));

                boolean isConnected = d.address.equals(linked);
                boolean isBest = !isConnected && rank == 0;
                if (!isConnected) rank++;

                if (badge != null) badge.setVisibility(isBest ? View.VISIBLE : View.GONE);

                if (isConnected) {
                    btn.setText(R.string.band_scan_already);
                    btn.setBackgroundResource(R.drawable.bg_tag_neutral);
                    btn.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_tertiary));
                    btn.setEnabled(false);
                    if (icon != null) icon.setAlpha(1f);
                } else {
                    btn.setText(R.string.band_pair);
                    btn.setBackgroundResource(isBest
                            ? R.drawable.bg_pill_green_dark : R.drawable.bg_pill_pair_outline);
                    btn.setTextColor(ContextCompat.getColor(requireContext(),
                            isBest ? R.color.on_primary : R.color.primary));
                    if (icon != null) icon.setAlpha(isBest ? 1f : 0.75f);

                    final String target = d.address;
                    View.OnClickListener pair = v -> {
                        ble.stopScan();
                        ble.saveAddress(target);
                        ble.connect(target);
                        toast(R.string.ble_device_saved);
                        dismiss();
                    };
                    btn.setOnClickListener(pair);
                    // 整行都能点：不用非得瞄准那个小按钮
                    row.setOnClickListener(pair);
                }

                list.addView(row);
            }
            refreshListState();
        }

        private String signalWord(int rssi) {
            if (rssi >= -65) return getString(R.string.band_scan_sig_strong);
            if (rssi >= -80) return getString(R.string.band_scan_sig_mid);
            return getString(R.string.band_scan_sig_weak);
        }

        private void refreshListState() {
            if (empty != null) empty.setVisibility(shownCount == 0 ? View.VISIBLE : View.GONE);
            if (count != null) count.setText(String.valueOf(shownCount));
        }

        void dismiss() {
            stopRadar(sweep);
            if (root != null) root.removeCallbacks(hintTask);
            if (dialog != null && dialog.isShowing()) dialog.dismiss();
            dialog = null;
            root = null;
            list = null;
            empty = null;
            count = null;
            sweep = null;
            devs.clear();
        }
    }
}
