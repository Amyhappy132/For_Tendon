package com.example.tendonai.fragment;

import android.app.Dialog;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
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
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.example.tendonai.R;
import com.example.tendonai.ble.BleManager;
import com.example.tendonai.ble.BleProtocol;

import java.util.ArrayList;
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
    private View dotBandConnected;
    private View radarSweep;

    // 「添加设备」全屏页
    private AlertDevicePicker picker;

    // 姿态文案刷新节流（50Hz 数据不必每帧刷 UI）
    private long lastPostureUiUpdate;

    private boolean monitoring;
    /** 每个 Fragment 实例只自动发起一次连接流程，避免权限弹窗/扫描被重复触发。 */
    private boolean autoConnectDone;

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
                    checkBluetoothThenScan();
                } else {
                    toast(R.string.ble_need_permission);
                    renderState(BleManager.State.IDLE, getString(R.string.ble_state_idle));
                }
            });

    private final ActivityResultLauncher<Intent> enableBtLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (ble == null || !isAdded()) return;
                if (ble.isBluetoothEnabled()) checkBluetoothThenScan();
                else toast(R.string.ble_enable_bluetooth);
            });

    // ============================================================
    // 生命周期
    // ============================================================

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ble = BleManager.get(requireContext());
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
        dotBandConnected = view.findViewById(R.id.dotBandConnected);
        radarSweep = view.findViewById(R.id.radarSweep);

        view.findViewById(R.id.btnRefresh).setOnClickListener(v -> refreshConnection());
        view.findViewById(R.id.btnAddDevice).setOnClickListener(v -> addDevice());
        view.findViewById(R.id.btnStartMonitor).setOnClickListener(v -> startMonitoring());
        view.findViewById(R.id.btnWearGuide).setOnClickListener(v -> openWearGuide());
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
        if (ble != null && !autoConnectDone && !ble.isReady() && isAdded()) {
            autoConnectDone = true;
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
        if (!isAdded()) return;
        if (ble.isReady()) return;                       // 已经连上，不重复扫

        if (!ble.isBleAvailable()) { toast(R.string.ble_not_supported); return; }
        if (!ble.hasAllPermissions()) {
            permissionLauncher.launch(BleManager.requiredPermissions());
            return;
        }
        checkBluetoothThenScan();
    }

    private void checkBluetoothThenScan() {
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

    /** 点击「+ 添加设备」：打开全屏扫描页，用户手动选择设备连接。 */
    private void addDevice() {
        if (!isAdded()) return;
        if (!ble.hasAllPermissions()) { ensureConnection(); return; }
        if (!ble.isBluetoothEnabled()) { checkBluetoothThenScan(); return; }

        if (picker == null) picker = new AlertDevicePicker();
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

    /** 点击「查看佩戴指引」——预留业务页。 */
    private void openWearGuide() {
        // TODO: implement — 打开佩戴指引（图文 / 视频）
        toast(R.string.ble_guide_todo);
    }

    /** 点击某个已保存设备。index 0=当前设备 1/2=设计稿里的其它设备。 */
    private void onDeviceClick(int index) {
        if (index == 0) {
            if (ble.isReady()) {
                toast(getString(R.string.ble_connected_device,
                        String.valueOf(ble.getConnectedAddress())));
            } else {
                ensureConnection();
            }
        } else {
            // 设计稿里的「加强款 / 轻量版」暂无对应硬件，走扫描添加流程
            addDevice();
        }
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
        tvBandState.setText(message != null ? message : stateText(state));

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

        // 断开后不能继续把上一次的角度留在「当前姿态角」里，否则看着像实时的
        if (!streaming) hasAngle = false;

        String addr = ble.getConnectedAddress();
        if (ready && addr != null) {
            tvDev1Name.setText(getString(R.string.ble_device_default, addr));
            tvDev1Sub.setText(R.string.ble_status_ready);
            tvDev1Status.setText(R.string.band_status_connected);
            tvDev1Status.setBackgroundResource(R.drawable.bg_chip_green);
            tvDev1Status.setTextColor(ContextCompat.getColor(requireContext(), R.color.primary));
        } else if (state == BleManager.State.DISCONNECTED || state == BleManager.State.IDLE) {
            // 之前只改了右边的小胶囊，副标题还留着「连接稳定 · 实时 50Hz」
            tvDev1Sub.setText(R.string.ble_device_offline);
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

    private void toast(int resId) { toast(getString(resId)); }

    private void toast(String msg) {
        if (isAdded() && msg != null) {
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show();
        }
    }

    // ============================================================
    // 「添加设备」全屏扫描页
    // ============================================================

    private final class AlertDevicePicker {
        private final List<String> addresses = new ArrayList<>();
        private Dialog dialog;
        private View root;
        private LinearLayout list;
        private TextView empty, count;
        private View sweep;
        private RotateAnimation anim;

        void show() {
            if (!isAdded()) return;
            addresses.clear();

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
        }

        void add(String name, String address, int rssi) {
            if (addresses.contains(address)) return;
            addresses.add(address);
            if (root == null || list == null) return;
            // 扫描回调可能在 Fragment 已 detach 时才到达，
            // 此时 requireContext() 会抛 IllegalStateException。
            if (!isAdded()) return;

            View row = LayoutInflater.from(requireContext())
                    .inflate(R.layout.item_scan_device, list, false);
            TextView tvName = row.findViewById(R.id.tvScanName);
            TextView tvSub  = row.findViewById(R.id.tvScanSub);
            TextView btn    = row.findViewById(R.id.btnPair);
            ImageView icon  = row.findViewById(R.id.ivScanIcon);

            String label = (name == null || name.trim().isEmpty())
                    ? getString(R.string.ble_device_name) : name.trim();
            // RSSI → 粗略距离（1m 处标定 -59dBm，路径损耗指数 2）
            double distance = Math.pow(10d, (-59 - rssi) / 20.0);
            tvName.setText(label);
            tvSub.setText(getString(R.string.band_scan_item_fmt, address, rssi, distance));

            // 第一台（信号最好）用实心按钮，其余用描边按钮，和设计稿一致
            if (addresses.size() == 1) {
                btn.setBackgroundResource(R.drawable.bg_pill_green_dark);
                btn.setTextColor(getResources().getColor(R.color.on_primary, null));
                if (icon != null) icon.setAlpha(1f);
            } else {
                btn.setBackgroundResource(R.drawable.bg_pill_pair_outline);
                btn.setTextColor(getResources().getColor(R.color.primary, null));
            }

            final String target = address;
            btn.setOnClickListener(v -> {
                ble.stopScan();
                ble.saveAddress(target);
                ble.connect(target);
                toast(R.string.ble_device_saved);
                dismiss();
            });

            list.addView(row);
            refreshListState();
        }

        private void refreshListState() {
            if (empty != null) empty.setVisibility(addresses.isEmpty() ? View.VISIBLE : View.GONE);
            if (count != null) count.setText(String.valueOf(addresses.size()));
        }

        void dismiss() {
            stopRadar(sweep);
            if (dialog != null && dialog.isShowing()) dialog.dismiss();
            dialog = null;
            root = null;
            list = null;
            empty = null;
            count = null;
            sweep = null;
        }
    }
}
