package com.example.tendonai.ble;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.example.tendonai.motion.WristMotionEngine;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * ESP32-C3 BLE 连接管理（单例，进程内共享一条 GATT 连接）。
 *
 * 职责：
 *   - 运行时权限判断（Android 12+ / Android 11- 两套）
 *   - 扫描并过滤 ESP32-C3（按广播名或 Service UUID）
 *   - 连接 GATT、请求 MTU 517（固件侧给到 247）、发现服务、订阅 64 字节 NOTIFY 帧
 *   - 解析帧并分发给 Listener（主线程回调）
 *   - 下行：校准指令、0xBB 指令帧（振动等）
 *   - RSSI 轮询、帧率统计、断线自动重连
 *
 * 用法：
 *   BleManager mgr = BleManager.get(context);
 *   mgr.addListener(listener);
 *   mgr.startScan();                       // 找到后自动连接
 *   mgr.connect(savedAddress);            // 或直连已保存设备
 *   mgr.calibrate();
 *   mgr.vibrate(300);
 *
 * 所有回调都在主线程，可直接更新 UI。
 */
public final class BleManager {
    private static final String TAG = "BleManager";


    // ============================================================
    // 状态与回调
    // ============================================================

    public enum State {
        IDLE,           // 未连接
        SCANNING,       // 扫描中
        CONNECTING,     // 正在建立 GATT
        CONNECTED,      // GATT 已连上，等待服务发现
        READY,          // NOTIFY 已开启，正在收 50Hz 数据
        DISCONNECTED    // 已断开
    }

    public interface Listener {
        /** 连接状态变化；message 为可直接展示的中文提示。 */
        void onStateChanged(State state, String message);

        /** 收到一帧有效姿态数据（已通过 CRC 校验）。 */
        void onFrame(BleProtocol.ImuFrame frame);

        /** 信号质量与实时帧率（约每 1~2 秒一次）。 */
        void onSignal(int rssiDbm, int fps);

        /** 非致命异常 / 需要用户处理的提示。 */
        void onError(String message);

        /** 加热模块状态（ABCE，1Hz）。老固件没有这个特征，不会回调。 */
        default void onHeaterStatus(BleProtocol.HeaterStatus status) { }

        /** 姿势提醒状态（ABCF，1Hz）。老固件没有这个特征，不会回调。 */
        default void onAlertStatus(BleProtocol.AlertStatus status) { }

        /** 「添加设备」扫描模式下每发现一台 ESP32-C3 回调一次（不自动连接）。 */
        default void onDeviceFound(String name, String address, int rssiDbm) { }
    }

    private static final String PREF_NAME = "tendonai_ble";
    private static final String PREF_LAST_ADDRESS = "last_device_address";

    private static final long SCAN_TIMEOUT_MS   = 12_000L;
    private static final long RSSI_PERIOD_MS    = 2_000L;
    private static final long MTU_FALLBACK_MS   = 1_500L;
    private static final int  MAX_RECONNECT     = 3;

    private static volatile BleManager sInstance;

    /** 获取单例。请在有权限之后使用场景中使用；构造本身不触发任何蓝牙调用。 */
    public static BleManager get(Context context) {
        if (sInstance == null) {
            synchronized (BleManager.class) {
                if (sInstance == null) sInstance = new BleManager(context.getApplicationContext());
            }
        }
        return sInstance;
    }

    // ============================================================
    // 字段
    // ============================================================

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private final BluetoothManager btManager;
    private final BluetoothAdapter adapter;

    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic dataChar;
    private BluetoothGattCharacteristic insChar;
    /** 加热状态特征（ABCE）。老固件没有 → 为 null，界面显示"设备未上报"。 */
    private BluetoothGattCharacteristic heaterChar;
    private boolean heaterNotifyTried;
    private volatile BleProtocol.HeaterStatus heaterStatus;

    /** 姿势提醒状态特征（ABCF）。同样可选，老固件为 null。 */
    private BluetoothGattCharacteristic alertChar;
    private boolean alertNotifyTried;
    private volatile BleProtocol.AlertStatus alertStatus;

    private volatile State state = State.IDLE;
    private volatile String connectedAddress;
    private volatile BleProtocol.ImuFrame lastFrame;
    /** 最近一帧到达时的 elapsedRealtime；用来判断「已连接但数据停了」。 */
    private volatile long lastFrameElapsedMs;

    private boolean userInitiatedDisconnect;
    private boolean servicesDiscoveryStarted;
    private int discoveryRetries;
    private int reconnectAttempts;

    /**
     * CCCD 写入是否已被系统确认。
     * 只有它为 true（或已经收到帧）才算真正订阅上 —— 不能凭"服务发现完了"就认为能收数据。
     */
    private boolean notifyConfirmed;
    /** 数据停摆后已经做过的自救次数（0 未做 / 1 已重订阅 / 2 已重建连接）。 */
    private int stallRecoveries;
    /** 本次 GATT 连上的时刻（elapsedRealtime），用于判断「连上多久了还没订阅成功」。 */
    private long connectedAtMs;
    /** 连续多少次「连上但订阅不上」。用来在硬件/固件彻底不对时停止无谓重连。 */
    private int subscribeFailStreak;
    /** 收包计数：用来区分"根本没收到字节"和"收到字节但解析失败"。 */
    private long recvChunks;

    /** true = 「添加设备」模式：只上报发现的设备，不自动连接。 */
    private volatile boolean pickerMode;
    private final java.util.Set<String> pickerSeen = java.util.Collections.synchronizedSet(
            new java.util.HashSet<String>());

    // 帧率统计
    private long fpsWindowStart;
    private int fpsFrameCount;
    private volatile int currentFps;
    private volatile int currentRssi = Integer.MIN_VALUE;

    // 部分机型在 API 33+ 会同时回调新旧两个 onCharacteristicChanged，
    // 用「帧计数 + 时间窗」去重，避免关节角重复刷新 / 帧率翻倍
    private int lastFrameCounter = -1;
    private long lastFrameAtMs;

    /**
     * 64 字节帧在 MTU 不够时会被协议栈拆成多个 NOTIFY，这里负责拼回整帧。
     * 见 BleProtocol.FrameAssembler。
     */
    private final BleProtocol.FrameAssembler assembler = new BleProtocol.FrameAssembler();

    private BleManager(Context appContext) {
        this.app = appContext;
        this.prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        this.btManager = (BluetoothManager) appContext.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = (btManager != null) ? btManager.getAdapter() : null;
    }

    // ============================================================
    // 权限 / 环境
    // ============================================================

    /** 当前系统需要的运行时权限数组。 */
    public static String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {   // Android 12+
            return new String[] {
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
            };
        }
        return new String[] { Manifest.permission.ACCESS_FINE_LOCATION };
    }

    /** 是否所有必需权限都已授予。 */
    public boolean hasAllPermissions() {
        for (String p : requiredPermissions()) {
            if (ContextCompat.checkSelfPermission(app, p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    public boolean isBleAvailable() {
        return adapter != null && app.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE);
    }

    /**
     * 蓝牙是否开启。
     *
     * Android 12+ 上 adapter.isEnabled() 需要 BLUETOOTH_CONNECT 权限；权限被系统
     * 撤销、或部分 ROM 在权限竞态时会抛 SecurityException。这里必须吞掉并返回
     * false，否则从 onStart() 的静默重连路径一路抛到主线程直接闪退。
     */
    public boolean isBluetoothEnabled() {
        if (adapter == null) return false;
        try {
            return adapter.isEnabled();
        } catch (SecurityException e) {
            return false;
        }
    }

    /** Android 11 及以下：BLE 扫描还要求系统定位开关处于开启状态。 */
    public boolean isLocationServiceOn() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return true;
        android.location.LocationManager lm =
                (android.location.LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return lm.isLocationEnabled();
        try {
            return android.provider.Settings.Secure.getInt(app.getContentResolver(),
                    android.provider.Settings.Secure.LOCATION_MODE)
                    != android.provider.Settings.Secure.LOCATION_MODE_OFF;
        } catch (android.provider.Settings.SettingNotFoundException e) {
            return false;
        }
    }

    // ============================================================
    // Listener 注册
    // ============================================================

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        if (l != null) listeners.remove(l);
    }

    /** 保证回调一定在主线程执行，UI 可直接更新。 */
    private void runOnMain(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) action.run();
        else main.post(action);
    }

    private void emitState(State s, String msg) {
        state = s;
        // 状态机的副作用集中在这里，避免各个入口各写一遍：
        // 连上就开始盯「有没有真的订阅上、数据有没有真的在流」，断开立刻停掉。
        if (s == State.CONNECTED || s == State.READY) {
            if (s == State.READY) subscribeFailStreak = 0;   // 成功一次，失败计数作废
            startSupervisor();
        } else if (s == State.DISCONNECTED || s == State.IDLE) {
            stopSupervisor();
        }
        runOnMain(() -> {
            for (Listener l : listeners) l.onStateChanged(s, msg);
        });
    }

    private void emitFrame(BleProtocol.ImuFrame f) {
        runOnMain(() -> {
            for (Listener l : listeners) l.onFrame(f);
        });
    }

    private void emitSignal() {
        int rssi = currentRssi;
        int fps = currentFps;
        runOnMain(() -> {
            for (Listener l : listeners) l.onSignal(rssi, fps);
        });
    }

    private void emitError(String msg) {
        runOnMain(() -> {
            for (Listener l : listeners) l.onError(msg);
        });
    }

    private void emitHeaterStatus(BleProtocol.HeaterStatus s) {
        runOnMain(() -> {
            for (Listener l : listeners) l.onHeaterStatus(s);
        });
    }

    private void emitAlertStatus(BleProtocol.AlertStatus s) {
        runOnMain(() -> {
            for (Listener l : listeners) l.onAlertStatus(s);
        });
    }

    private void emitDeviceFound(String name, String address, int rssi) {
        runOnMain(() -> {
            for (Listener l : listeners) l.onDeviceFound(name, address, rssi);
        });
    }

    // ============================================================
    // 扫描
    // ============================================================

    private final Runnable scanTimeout = new Runnable() {
        @Override
        public void run() {
            if (state == State.SCANNING) {
                boolean wasPicker = pickerMode;
                stopScanInternal();
                if (wasPicker) {
                    // 「添加设备」列表里保留已发现的设备，不弹"未找到"提示
                    emitState(State.IDLE, app.getString(com.example.tendonai.R.string.ble_state_idle));
                } else {
                    emitState(State.IDLE, app.getString(com.example.tendonai.R.string.ble_scan_timeout));
                }
            }
        }
    };

    /** 开始扫描；命中 ESP32-C3 后自动连接。 */
    public void startScan() {
        startScan(false);
    }

    /** 「添加设备」模式：持续上报发现的设备，由 UI 列表让用户选择后再连接。 */
    public void startScanForDevices() {
        pickerSeen.clear();
        startScan(true);
    }

    @SuppressLint("MissingPermission")
    private void startScan(boolean picker) {
        pickerMode = picker;
        if (!isBleAvailable()) {
            emitError(app.getString(com.example.tendonai.R.string.ble_not_supported));
            return;
        }
        if (!hasAllPermissions()) {
            emitError(app.getString(com.example.tendonai.R.string.ble_need_permission));
            return;
        }
        if (!isBluetoothEnabled()) {
            emitError(app.getString(com.example.tendonai.R.string.ble_enable_bluetooth));
            return;
        }
        if (!isLocationServiceOn()) {
            emitError(app.getString(com.example.tendonai.R.string.ble_need_location));
            return;
        }

        userInitiatedDisconnect = false;
        reconnectAttempts = 0;
        stopScanInternal();
        main.removeCallbacks(scanTimeout);

        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            emitError(app.getString(com.example.tendonai.R.string.ble_not_supported));
            return;
        }

        // 不加 ScanFilter：部分机型对名称过滤支持不一致，统一在回调里按
        // 广播名 / Service UUID 过滤，兼容性最好。
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build();

        emitState(State.SCANNING, app.getString(com.example.tendonai.R.string.ble_state_scanning));
        scanner.startScan(null, settings, scanCallback);
        main.postDelayed(scanTimeout, SCAN_TIMEOUT_MS);
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (state != State.SCANNING) return;
            BluetoothDevice device = result.getDevice();
            if (!isTargetDevice(result)) return;

            if (pickerMode) {
                if (pickerSeen.add(device.getAddress())) {
                    String name = safeDeviceName(result);
                    emitDeviceFound(name, device.getAddress(), result.getRssi());
                }
                return;
            }

            // 命中目标：停扫描并连接
            stopScanInternal();
            connect(device);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (state != State.SCANNING) return;
            for (ScanResult r : results) {
                if (!isTargetDevice(r)) continue;
                BluetoothDevice d = r.getDevice();
                if (pickerMode) {
                    if (pickerSeen.add(d.getAddress())) {
                        emitDeviceFound(safeDeviceName(r), d.getAddress(), r.getRssi());
                    }
                } else {
                    stopScanInternal();
                    connect(d);
                    return;
                }
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            stopScanInternal();
            emitState(State.IDLE, String.format(Locale.getDefault(), "扫描失败 (code=%d)", errorCode));
        }
    };

    @SuppressLint("MissingPermission")
    private boolean isTargetDevice(ScanResult result) {
        BluetoothDevice d = result.getDevice();
        ScanRecord rec = result.getScanRecord();

        String name = null;
        try { name = d.getName(); } catch (SecurityException ignored) { }
        if (name == null && rec != null) name = rec.getDeviceName();
        if (name != null && name.contains(BleProtocol.DEVICE_NAME)) return true;

        if (rec != null && rec.getServiceUuids() != null) {
            for (ParcelUuid pu : rec.getServiceUuids()) {
                if (pu != null && BleProtocol.SERVICE_UUID.equals(pu.getUuid())) return true;
            }
        }
        return false;
    }

    @SuppressLint("MissingPermission")
    private String safeDeviceName(ScanResult result) {
        ScanRecord rec = result.getScanRecord();
        String name = null;
        try { name = result.getDevice().getName(); } catch (SecurityException ignored) { }
        if (name == null && rec != null) name = rec.getDeviceName();
        return (name == null || name.isEmpty()) ? BleProtocol.DEVICE_NAME : name;
    }

    private void stopScanInternal() {
        main.removeCallbacks(scanTimeout);
        if (scanner != null && hasAllPermissions() && isBluetoothEnabled()) {
            try { scanner.stopScan(scanCallback); } catch (SecurityException ignored) { }
        }
        scanner = null;
    }

    public void stopScan() {
        pickerMode = false;
        stopScanInternal();
        if (state == State.SCANNING) emitState(State.IDLE, app.getString(com.example.tendonai.R.string.ble_state_idle));
    }

    // ============================================================
    // 连接
    // ============================================================

    /** 直连已保存的设备地址（MAC）。 */
    @SuppressLint("MissingPermission")
    public void connect(String address) {
        if (address == null || !BluetoothAdapter.checkBluetoothAddress(address)) return;
        if (!hasAllPermissions() || !isBluetoothEnabled()) {
            emitError(app.getString(com.example.tendonai.R.string.ble_enable_bluetooth));
            return;
        }
        connect(adapter.getRemoteDevice(address));
    }

    @SuppressLint("MissingPermission")
    public void connect(BluetoothDevice device) {
        if (device == null) return;
        if (!hasAllPermissions()) {
            emitError(app.getString(com.example.tendonai.R.string.ble_need_permission));
            return;
        }
        if (!isBluetoothEnabled()) {
            emitError(app.getString(com.example.tendonai.R.string.ble_enable_bluetooth));
            return;
        }
        pickerMode = false;
        stopScanInternal();
        closeGatt();

        userInitiatedDisconnect = false;
        connectedAddress = device.getAddress();
        servicesDiscoveryStarted = false;
        discoveryRetries = 0;
        dataChar = null;
        insChar = null;
        // 上一次连接留下的「刚收到帧」时间戳必须清掉：
        // 否则重连后 2 秒内 isStreaming() 会返回 true，界面会先把旧角度当成新数据。
        lastFrame = null;
        lastFrameElapsedMs = 0L;
        currentFps = 0;
        fpsWindowStart = 0L;
        fpsFrameCount = 0;
        notifyConfirmed = false;
        stallRecoveries = 0;
        recvChunks = 0L;

        emitState(State.CONNECTING, app.getString(com.example.tendonai.R.string.ble_state_connecting));
        // autoConnect=false：连接更快、更可控；TRANSPORT_LE 强制走 BLE
        gatt = device.connectGatt(app, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        if (gatt == null) {
            emitState(State.IDLE, app.getString(com.example.tendonai.R.string.ble_state_error));
            scheduleReconnect();
        }
    }

    /**
     * 静默重连：仅在「权限已授予 + 蓝牙已开 + 有已保存设备 + 当前未连接」时连接。
     * 适合在 Activity.onStart() 调用，不会在首次安装时弹出权限框。
     */
    public void autoReconnectIfPossible() {
        if (isReady() || state == State.CONNECTING || state == State.SCANNING) return;
        if (!hasAllPermissions() || !isBluetoothEnabled()) return;
        String saved = getSavedAddress();
        if (saved != null) connect(saved);
    }

    /** 主动断开（不会触发自动重连）。 */
    @SuppressLint("MissingPermission")
    public void disconnect() {
        userInitiatedDisconnect = true;
        subscribeFailStreak = 0;   // 用户手动断开过，下次连接重新计数
        stopScanInternal();
        stopRssiPolling();
        closeGatt();
        emitState(State.DISCONNECTED, app.getString(com.example.tendonai.R.string.ble_state_disconnected));
    }

    @SuppressLint("MissingPermission")
    private void closeGatt() {
        notifyConfirmed = false;
        heaterNotifyTried = false;
        alertNotifyTried = false;
        heaterChar = null;
        alertChar = null;
        insChar = null;
        dataChar = null;
        heaterStatus = null;   // 断开后不让界面继续显示上一次的温度
        alertStatus = null;
        stopSupervisor();
        if (gatt != null) {
            try {
                gatt.disconnect();
                gatt.close();
            } catch (SecurityException ignored) { }
            gatt = null;
        }
    }

    private void scheduleReconnect() {
        if (userInitiatedDisconnect) return;
        if (reconnectAttempts >= MAX_RECONNECT) return;
        String addr = connectedAddress;
        if (addr == null) addr = prefs.getString(PREF_LAST_ADDRESS, null);
        if (addr == null) return;

        reconnectAttempts++;
        final String target = addr;
        main.postDelayed(() -> {
            if (!userInitiatedDisconnect && state != State.READY && state != State.CONNECTING) {
                emitState(State.IDLE, app.getString(com.example.tendonai.R.string.ble_connect_failed));
                connect(target);
            }
        }, 2000L * reconnectAttempts);
    }

    // ============================================================
    // GATT 回调
    // ============================================================

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            main.post(() -> {
                // 关键：只处理「当前这条」GATT 的回调。
                // closeGatt()/重新 connect() 之后，旧 GATT 的 DISCONNECTED 回调还会
                // 迟到 1~2 秒才投递到主线程；不拦掉就会出现「刚连上又被置为断开」、
                // 甚至触发一次多余的重连（表现为界面上状态来回跳）。
                if (g != gatt) return;

                // 非 0 状态码（133/8/62 这些）经常是「既没连上、也没报断开」：
                // 原来只处理 CONNECTED/DISCONNECTED 两个分支，状态就永远停在
                // CONNECTING，界面一直转圈、也不会触发重连。
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "GATT 连接异常 status=" + status + " newState=" + newState);
                    stopRssiPolling();
                    dataChar = null;
                    insChar = null;
                    assembler.reset();
                    closeGatt();
                    emitState(State.DISCONNECTED,
                            app.getString(com.example.tendonai.R.string.ble_state_disconnected));
                    if (!userInitiatedDisconnect) scheduleReconnect();
                    return;
                }

                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (connectedAddress != null) {
                        prefs.edit().putString(PREF_LAST_ADDRESS, connectedAddress).apply();
                    }
                    reconnectAttempts = 0;
                    connectedAtMs = SystemClock.elapsedRealtime();
                    emitState(State.CONNECTED, app.getString(com.example.tendonai.R.string.ble_state_connected));

                    // 64 字节整帧需要 MTU ≥ 67（+3 字节 ATT 头）。
                    // 拿不到大 MTU 也能工作：FrameAssembler 会把碎片拼起来。
                    assembler.reset();

                    // 关键：默认连接间隔由手机主导（实测荣耀 Note 10 给到 48.8ms），
                    // 一个间隔只能送一包 64 字节帧 → 实测只有 19Hz。
                    // 请求 HIGH 优先级后间隔降到 11.25~15ms，才跑得满 50Hz。
                    requestHighPriority(g);

                    boolean mtuRequested = false;
                    try { mtuRequested = g.requestMtu(BleProtocol.REQUEST_MTU); }
                    catch (SecurityException ignored) { }

                    if (!mtuRequested) startServicesDiscovery(g);
                    main.postDelayed(() -> { if (!servicesDiscoveryStarted) startServicesDiscovery(g); },
                            MTU_FALLBACK_MS);

                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    stopRssiPolling();
                    dataChar = null;
                    insChar = null;
                    assembler.reset();      // 丢掉半帧，避免下次连上后拼错
                    // 断开后必须 close()：否则这条 GATT 客户端会一直挂在系统里，
                    // 反复重连几十次后部分机型会 connectGatt 返回 null（连接数用尽）。
                    closeGatt();
                    emitState(State.DISCONNECTED,
                            app.getString(com.example.tendonai.R.string.ble_state_disconnected));
                    if (!userInitiatedDisconnect) scheduleReconnect();
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            main.post(() -> {
                if (g != gatt) return;
                startServicesDiscovery(g);
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            main.post(() -> {
                if (g != gatt) return;
                servicesDiscoveryStarted = true;
                Log.i(TAG, "服务发现回调 status=" + status);
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    // 少数 ROM 在刚连上 + 请求 MTU 后立刻 discovery 会返回失败，
                    // 此时直接放弃会让界面永远停在“已连接”但没有任何特征。
                    if (discoveryRetries < 2 && state != State.READY) {
                        discoveryRetries++;
                        servicesDiscoveryStarted = false;
                        main.postDelayed(() -> {
                            if (g == gatt && state != State.READY) startServicesDiscovery(g);
                        }, 800L);
                    } else {
                        emitError(app.getString(com.example.tendonai.R.string.ble_service_missing));
                    }
                    return;
                }
                boolean ok = bindCharacteristics(g);
                if (!ok) {
                    // 服务表里没有约定的特征：刚连上时系统偶尔给的是缓存的旧服务表，
                    // 清掉标志重新发现一次比直接放弃靠谱（不必让用户重开 App）。
                    if (discoveryRetries < 2) {
                        discoveryRetries++;
                        servicesDiscoveryStarted = false;
                        Log.w(TAG, "未找到 DATA 特征，第 " + discoveryRetries + " 次重新发现服务");
                        main.postDelayed(() -> {
                            if (g == gatt && state != State.READY) startServicesDiscovery(g);
                        }, 800L);
                    } else {
                        Log.w(TAG, "重新发现仍找不到 DATA 特征，放弃本次连接");
                        emitError(app.getString(com.example.tendonai.R.string.ble_service_missing));
                    }
                    return;
                }
                notifyConfirmed = false;
                heaterNotifyTried = false;
                enableNotifications(g, dataChar);
                // 这里不要再请求一次连接优先级：连着发两次参数更新会让链路在
                // 建立初期反复重协商（日志里就是 7.5ms→15ms→15ms 连跳三次），
                // 荣耀这类 ROM 在重协商期间容易丢通知，表现为"刚连上就没数据"。
                scheduleSubscriptionCheck(g, 0);
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            main.post(() -> {
                if (g != gatt) return;
                BluetoothGattCharacteristic ch = d.getCharacteristic();

                // 加热状态是第二个订阅：它的 CCCD 结果不影响主体数据是否 READY。
                if (ch != null && BleProtocol.isHeaterCharacteristic(ch.getUuid())) {
                    Log.i(TAG, "加热状态订阅 " + (status == BluetoothGatt.GATT_SUCCESS ? "成功" : "失败 status=" + status));
                    subscribeNextOptional(g);
                    return;
                }

                // 姿势提醒是第三个订阅，同样不影响 READY。
                if (ch != null && BleProtocol.isAlertCharacteristic(ch.getUuid())) {
                    Log.i(TAG, "姿势提醒订阅 " + (status == BluetoothGatt.GATT_SUCCESS ? "成功" : "失败 status=" + status));
                    return;
                }

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "CCCD 写入失败 status=" + status);
                    return;
                }
                notifyConfirmed = true;
                Log.i(TAG, "CCCD 已确认，通知已开启");
                if (state != State.READY) {
                    emitState(State.READY, app.getString(com.example.tendonai.R.string.ble_state_ready));
                    startRssiPolling();
                }

                // 一个 GATT 连接同一时间只能有一个描述符写操作在飞，
                // 服务发现后连着写两个 CCCD，第二个必被拒（以前就是这样丢订阅的）。
                // 所以等数据特征的 CCCD 确认之后，再串行订阅可选的 ABCE / ABCF。
                subscribeNextOptional(g);
            });
        }

        /**
         * 串行订阅可选特征（ABCE → ABCF）。
         *
         * <p>每确认一个才发下一个：荣耀等 ROM 上并发写描述符会被直接拒掉，
         * 表现为"已连接但姿势提醒状态永远是 —"。
         */
        private void subscribeNextOptional(BluetoothGatt g) {
            if (g == null || g != gatt) return;

            if (heaterChar != null && !heaterNotifyTried) {
                heaterNotifyTried = true;
                main.postDelayed(() -> {
                    if (g == gatt) enableNotifications(g, heaterChar);
                }, 250L);
                return;
            }
            if (alertChar != null && !alertNotifyTried) {
                alertNotifyTried = true;
                main.postDelayed(() -> {
                    if (g == gatt) enableNotifications(g, alertChar);
                }, 250L);
            }
        }

        // API < 33
        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (g != gatt) return;
            if (BleProtocol.isHeaterCharacteristic(c.getUuid())) {
                handleHeaterValue(c.getValue());
            } else if (BleProtocol.isAlertCharacteristic(c.getUuid())) {
                handleAlertValue(c.getValue());
            } else {
                handleIncoming(c.getValue());
            }
        }

        // API 33+
        @Override
        public void onCharacteristicChanged(BluetoothGatt g,
                                            BluetoothGattCharacteristic c,
                                            byte[] value) {
            if (g != gatt) return;
            if (BleProtocol.isHeaterCharacteristic(c.getUuid())) {
                handleHeaterValue(value);
            } else if (BleProtocol.isAlertCharacteristic(c.getUuid())) {
                handleAlertValue(value);
            } else {
                handleIncoming(value);
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            // 下行指令完成确认；如需重试可在这里处理
        }

        @Override
        public void onReadRemoteRssi(BluetoothGatt g, int rssi, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                main.post(() -> {
                    currentRssi = rssi;
                    emitSignal();
                });
            }
        }
    };

    /**
     * 加热状态帧（14 字节）。它走独立特征，绝不能喂给姿态帧的 FrameAssembler，
     * 否则 0xAA 对齐逻辑会把这 14 字节当成脏数据反复丢掉，还污染整帧缓存。
     */
    private void handleHeaterValue(byte[] raw) {
        BleProtocol.HeaterStatus s = BleProtocol.parseHeaterStatus(raw);
        if (s == null) return;
        heaterStatus = s;
        emitHeaterStatus(s);
    }

    /**
     * 姿势提醒状态帧（16 字节）。同样必须走独立特征：它的第 0 字节不是 0xAA，
     * 混进 FrameAssembler 会被当脏数据丢掉，还会把正在拼的姿态帧切断。
     */
    private void handleAlertValue(byte[] raw) {
        BleProtocol.AlertStatus s = BleProtocol.parseAlertStatus(raw);
        if (s == null) return;
        alertStatus = s;
        emitAlertStatus(s);
    }

    private void handleIncoming(byte[] raw) {
        if (raw == null || raw.length == 0) return;

        // 诊断：定期回报「收到多少个通知块 / 最近一帧多久以前」。
        // 收到块但解析不出帧 = 协议/CRC 问题；连块都收不到 = 订阅或链路问题。
        recvChunks++;
        if (recvChunks % 500L == 0L) {
            Log.i(TAG, "已收 " + recvChunks + " 个通知块，最近一帧距今 "
                    + lastFrameAgeMs() + "ms，组装缓存 " + assembler.buffered() + " 字节");
        }

        assembler.feed(raw);
        BleProtocol.ImuFrame f;
        while ((f = assembler.next()) != null) {
            handleFrame(f);
        }
    }

    private synchronized void handleFrame(BleProtocol.ImuFrame f) {
        // 去重：同一帧计数在极短时间内重复到达（新旧回调同时触发）只算一次
        long stamp = f.receivedAtMs;
        if (f.frameCounter == lastFrameCounter && (stamp - lastFrameAtMs) < 5L) return;
        lastFrameCounter = f.frameCounter;
        lastFrameAtMs = stamp;
        lastFrame = f;
        lastFrameElapsedMs = SystemClock.elapsedRealtime();

        // 112B 原始双 IMU 扩展帧（0xBE 开启）同时喂给运动学引擎与置信门控负荷计算器；
        // 默认 64B 帧 rawAcc0==null，走原有链路，零影响。
        if (f.rawAcc0 != null && f.rawAcc1 != null) {
            WristMotionEngine engine = WristMotionEngine.get(app);
            engine.onImuFrame(f);
            engine.addRawSample(f.receivedAtMs / 1000.0,
                    f.rawAcc1, f.rawGyro1, f.rawAcc0, f.rawGyro0, f.jointDeg);
        }

        // 帧率统计（1 秒窗口）
        long now = System.currentTimeMillis();
        if (fpsWindowStart == 0) fpsWindowStart = now;
        fpsFrameCount++;
        if (now - fpsWindowStart >= 1000L) {
            currentFps = (int) (fpsFrameCount * 1000L / (now - fpsWindowStart));
            fpsFrameCount = 0;
            fpsWindowStart = now;
            emitSignal();
        }

        emitFrame(f);
    }

    @SuppressLint("MissingPermission")
    /**
     * 请求高优先级连接（连接间隔尽量小）。
     *
     * 不调用的话，连接间隔由手机与系统共同决定；荣耀 / 华为在 Android 9 上
     * 常见 48.8ms，一个间隔只送得走一包 64 字节帧，50Hz 会被压成 20Hz 左右，
     * 界面上的「采样帧率」就一直上不去，柱状图也显得很稀。
     */
    private void requestHighPriority(BluetoothGatt g) {
        if (g == null) return;
        try {
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
            Log.i(TAG, "已请求高优先级连接（目标连接间隔 11.25~15ms）");
        } catch (SecurityException e) {
            Log.w(TAG, "请求高优先级连接被拒绝: " + e.getMessage());
        }
    }

    private void startServicesDiscovery(BluetoothGatt g) {
        if (servicesDiscoveryStarted || g == null) return;
        servicesDiscoveryStarted = true;
        try {
            boolean sent = g.discoverServices();
            Log.i(TAG, "开始发现服务 sent=" + sent);
        } catch (SecurityException e) {
            Log.w(TAG, "发现服务缺少权限: " + e.getMessage());
            servicesDiscoveryStarted = false;
        }
    }

    /** 找到约定的服务 / 数据特征 / 指令特征。 */
    private boolean bindCharacteristics(BluetoothGatt g) {
        BluetoothGattService service = g.getService(BleProtocol.SERVICE_UUID);
        if (service == null) return false;

        dataChar = service.getCharacteristic(BleProtocol.DATA_UUID);

        // INS 特征用短 UUID "ABCD" 声明，部分 NimBLE 版本暴露形式不同 → 兜底遍历
        insChar = service.getCharacteristic(BleProtocol.INS_UUID);
        if (insChar == null) {
            for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                if (BleProtocol.isInsCharacteristic(c.getUuid())) {
                    insChar = c;
                    break;
                }
            }
        }

        // 加热状态特征：可选。老固件没有它，不能因此判定连接失败。
        heaterChar = service.getCharacteristic(BleProtocol.HEATER_UUID);
        if (heaterChar == null) {
            for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                if (BleProtocol.isHeaterCharacteristic(c.getUuid())) {
                    heaterChar = c;
                    break;
                }
            }
        }

        // 姿势提醒状态特征：同样可选。
        alertChar = service.getCharacteristic(BleProtocol.ALERT_UUID);
        if (alertChar == null) {
            for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                if (BleProtocol.isAlertCharacteristic(c.getUuid())) {
                    alertChar = c;
                    break;
                }
            }
        }
        return dataChar != null;
    }

    @SuppressLint("MissingPermission")
    private boolean enableNotifications(BluetoothGatt g, BluetoothGattCharacteristic c) {
        if (g == null || c == null || !hasAllPermissions()) return false;
        try {
            g.setCharacteristicNotification(c, true);
            BluetoothGattDescriptor cccd = c.getDescriptor(BleProtocol.CCCD_UUID);
            if (cccd == null) {
                Log.w(TAG, "CCCD 描述符不存在，无法开启通知");
                return false;
            }

            boolean queued;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // API 33+ 返回 BluetoothStatusCodes 而不是 boolean
                int rc = g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                queued = (rc == BluetoothStatusCodes.SUCCESS);
            } else {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                queued = g.writeDescriptor(cccd);
            }
            // 返回 false 表示"队列里已有一个 GATT 操作没完成"，这次写入根本没发出去。
            // 以前不看返回值，结果 CCCD 一直没写上，界面却显示已连接、一帧都收不到。
            if (!queued) {
                Log.w(TAG, "CCCD 写入被拒绝（上一个 GATT 操作未完成），稍后重试");
                return false;
            }
            return true;
        } catch (SecurityException e) {
            Log.w(TAG, "CCCD 写入缺少权限: " + e.getMessage());
            return false;
        }
    }

    /**
     * 订阅确认 + 兜底重试。
     *
     * 原来的做法是「服务发现完等 800ms 就直接置 READY」，这在荣耀等 ROM 上会出问题：
     * writeDescriptor 常被上一个未完成的 GATT 操作挡掉（返回 false），CCCD 根本没写进去，
     * 界面显示"已连接"，但通知永远收不到，且没有任何重试。
     *
     * 现在的判定顺序：
     *   1) CCCD 回调确认（notifyConfirmed）
     *   2) 已经收到过帧（收到帧本身就证明订阅成功）
     *   3) 两者都没有 → 重写 CCCD，最多 3 次；仍失败就重建整条连接
     */
    private void scheduleSubscriptionCheck(BluetoothGatt g, int attempt) {
        main.postDelayed(() -> {
            if (g != gatt || state == State.DISCONNECTED || state == State.IDLE) return;
            if (state == State.READY) { startRssiPolling(); return; }

            if (notifyConfirmed || lastFrameAgeMs() < 3000L) {
                emitState(State.READY, app.getString(com.example.tendonai.R.string.ble_state_ready));
                startRssiPolling();
                return;
            }

            if (attempt >= 3) {
                rebuildConnection("CCCD 连写 3 次仍未确认");
                return;
            }

            Log.w(TAG, "CCCD 未确认，第 " + (attempt + 1) + " 次重写");
            notifyConfirmed = false;
            enableNotifications(g, dataChar);
            scheduleSubscriptionCheck(g, attempt + 1);
        }, attempt == 0 ? 800L : 1000L);
    }

    /**
     * 重建整条连接。
     *
     * 连续重建 3 次仍然拿不到数据，说明不是偶发的 ROM 抽风（很可能是固件特征/属性不对、
     * 或传感器彻底挂了），此时停止自动重连并把错误抛给界面 —— 无限重连只会耗电。
     */
    private void rebuildConnection(String why) {
        Log.w(TAG, why + "，重建连接");
        closeGatt();
        emitState(State.DISCONNECTED,
                app.getString(com.example.tendonai.R.string.ble_state_disconnected));

        if (++subscribeFailStreak >= 3) {
            Log.w(TAG, "连续 " + subscribeFailStreak + " 次失败，停止自动重连");
            emitError(app.getString(com.example.tendonai.R.string.ble_service_missing));
            return;
        }
        if (!userInitiatedDisconnect) scheduleReconnect();
    }

    /**
     * 连接监护器：从「连上」一直盯到「真的有数据」，覆盖三种卡死点。
     *
     * 1) CONNECTED 之后 8 秒还没进入 READY
     *    → 服务发现失败 / 特征绑定失败 / MTU 交换没回来（实测荣耀上偶发），
     *      这些都是"看起来连着但没有通知"，只能重建。
     * 2) READY 但 5 秒没有新帧 → 重写一次 CCCD（订阅丢了）
     * 3) 再 3 秒仍无帧 → 重建连接（固件侧传感器挂了）
     *
     * 之前的问题是：服务发现只挂在 MTU 回调上，MTU 交换没完成就永远不发现服务；
     * 而 bindCharacteristics 失败时只弹个错就结束，没有任何重试 —— 界面停在
     * "未连接装置"，用户只能重开 App。
     */
    private final Runnable supervisorTask = new Runnable() {
        @Override
        public void run() {
            if (state == State.READY) {
                long age = lastFrameAgeMs();
                if (age > 5000L) {
                    if (stallRecoveries == 0) {
                        Log.w(TAG, "READY 但 " + age + "ms 没有新帧，重写 CCCD");
                        notifyConfirmed = false;
                        enableNotifications(gatt, dataChar);
                        stallRecoveries = 1;
                    } else {
                        stallRecoveries = 2;
                        rebuildConnection("重订阅无效");
                        return;
                    }
                } else if (age < 1500L) {
                    stallRecoveries = 0;
                }
                main.postDelayed(this, 3000L);
                return;
            }

            if (state == State.CONNECTED) {
                long since = SystemClock.elapsedRealtime() - connectedAtMs;
                if (since > 8000L) {
                    rebuildConnection("连上 " + since + "ms 仍未订阅成功");
                    return;
                }
                main.postDelayed(this, 2000L);
            }
            // IDLE / CONNECTING / DISCONNECTED：不轮询，等下一次状态变化
        }
    };

    private void startSupervisor() {
        main.removeCallbacks(supervisorTask);
        stallRecoveries = 0;
        main.postDelayed(supervisorTask, 2500L);
    }

    private void stopSupervisor() {
        main.removeCallbacks(supervisorTask);
    }

    // ============================================================
    // 下行指令
    // ============================================================

    /** 下发校准指令（写 0x01 到 DATA 特征），固件把当前姿态记为关节零位。 */
    public void calibrate() {
        writeTo(dataChar, BleProtocol.calibrationCommand());
    }

    /** 触发一次振动提醒。durationMs 为整数毫秒。 */
    public void vibrate(int durationMs) {
        writeTo(insChar, BleProtocol.vibrationCommand(durationMs));
    }

    /** 通用 0xBB 指令帧（自定义位掩码）。 */
    public void sendCommand(int commandBits, int vibrationMs) {
        writeTo(insChar, BleProtocol.buildCommandFrame(commandBits, vibrationMs));
    }

    /**
     * 下发理疗设置（0xBC）：热敷开关 / 目标温度 / 脉冲时长 / 会话时长 / 间隔。
     * 返回 false 表示当前没有可写的指令特征（未连接或固件太老）。
     */
    public boolean sendTherapy(int flags, int targetC, int pulseMs, int sessionSec, int intervalSec) {
        if (insChar == null) return false;
        writeTo(insChar, BleProtocol.therapyFrame(flags, targetC, pulseMs, sessionSec, intervalSec));
        return true;
    }

    /** 下发 0xBE 诊断设置：开启/关闭 112 字节原始 IMU 扩展帧（需 MTU >= 112）。 */
    public boolean setRawImuEnabled(boolean enable) {
        if (insChar == null) return false;
        writeTo(insChar, BleProtocol.diagnosticsFrame(enable));
        return true;
    }

    /** 设备是否暴露了加热状态特征（老固件为 false）。 */
    public boolean hasHeaterChannel() {
        return heaterChar != null;
    }

    /** 最近一次加热状态；未收到过返回 null。 */
    public BleProtocol.HeaterStatus heaterStatus() {
        return heaterStatus;
    }

    /**
     * 下发姿势提醒设置（0xBD）：开关 / 阈值 / 持续时长 / 提醒脉冲。
     * 返回 false 表示当前没有可写的指令特征（未连接或固件太老）。
     */
    public boolean sendAlert(boolean enabled, int thresholdDeg, int holdSec, int pulseMs) {
        if (insChar == null) {
            Log.w(TAG, "sendAlert 跳过：INS 特征为空（未连接？）");
            return false;
        }
        Log.i(TAG, "下发姿势提醒 enabled=" + enabled + " 阈值=" + thresholdDeg
                + "° 持续=" + holdSec + "s 脉冲=" + pulseMs + "ms");
        writeTo(insChar, BleProtocol.alertFrame(enabled, thresholdDeg, holdSec, pulseMs, false));
        return true;
    }

    /** 设备是否暴露了姿势提醒状态特征（老固件为 false）。 */
    public boolean hasAlertChannel() {
        return alertChar != null;
    }

    /** 最近一次姿势提醒状态；未收到过返回 null。 */
    public BleProtocol.AlertStatus alertStatus() {
        return alertStatus;
    }

    @SuppressLint("MissingPermission")
    private void writeTo(BluetoothGattCharacteristic c, byte[] value) {
        if (gatt == null || c == null || value == null) {
            Log.w(TAG, "writeTo 跳过：gatt/特征为空");
            return;
        }
        if (!hasAllPermissions()) {
            Log.w(TAG, "writeTo 跳过：缺少蓝牙权限");
            return;
        }
        final byte head = value[0];
        main.post(() -> {
            try {
                boolean ok;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ok = gatt.writeCharacteristic(c, value,
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                            == BluetoothStatusCodes.SUCCESS;
                } else {
                    c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                    c.setValue(value);
                    ok = gatt.writeCharacteristic(c);
                }
                // 返回 false 不是异常，是"队列里还有操作没完成"——静默失败最坑，
                // 以前 0xBD 就是在这里被丢掉的（订阅 ABCE/ABCF 期间连着写）。
                if (!ok) {
                    Log.w(TAG, String.format("writeCharacteristic 被拒 head=0x%02X（上一个 GATT 操作未完成）", head));
                } else {
                    Log.i(TAG, String.format("writeCharacteristic 已排队 head=0x%02X len=%d", head, value.length));
                }
            } catch (SecurityException e) {
                Log.w(TAG, "writeCharacteristic 缺少权限: " + e.getMessage());
            }
        });
    }

    // ============================================================
    // RSSI 轮询
    // ============================================================

    private final Runnable rssiTask = new Runnable() {
        @Override
        public void run() {
            if (gatt != null && (state == State.READY || state == State.CONNECTED)) {
                try {
                    if (hasAllPermissions()) gatt.readRemoteRssi();
                } catch (SecurityException ignored) { }
                main.postDelayed(this, RSSI_PERIOD_MS);
            }
        }
    };

    private void startRssiPolling() {
        main.removeCallbacks(rssiTask);
        main.post(rssiTask);
    }

    private void stopRssiPolling() {
        main.removeCallbacks(rssiTask);
    }

    // ============================================================
    // 只读状态
    // ============================================================

    public State getState() { return state; }
    public boolean isReady() { return state == State.READY; }
    public BleProtocol.ImuFrame getLastFrame() { return lastFrame; }
    public int getCurrentRssi() { return currentRssi; }
    public int getCurrentFps() { return currentFps; }
    public String getConnectedAddress() { return connectedAddress; }

    /**
     * 距离上一帧过了多久（毫秒）。从来没收到过帧返回 Long.MAX_VALUE。
     *
     * 为什么需要：BLE 链路本身可能还「连着」，但固件那边 I2C 掉线 / 传感器松动后
     * 就不再发包了。此时 state 仍是 READY、界面上的角度会永远停在最后一个值，
     * 会被误认为是实时数据。用这个值判定「数据中断」。
     */
    public long lastFrameAgeMs() {
        long t = lastFrameElapsedMs;
        return t == 0L ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - t;
    }

    /** 连接正常且 2 秒内有新帧，才算真正的「有实时数据」。 */
    public boolean isStreaming() {
        return state == State.READY && lastFrameAgeMs() < 2000L;
    }

    /**
     * 一句话可读的链路诊断，供「手环连接 → 蓝牙诊断」弹窗展示。
     *
     * <p>判定顺序与真实链路一致：扫描 → 连接 → 服务发现 → CCCD 订阅 → 通知块 → 整帧。
     * 用户把这段文本发过来，就能直接定位卡在哪一环，不用反复猜。
     */
    public String getDiagnostics() {
        long age = lastFrameAgeMs();
        String ageText = age == Long.MAX_VALUE ? "从未收到"
                : (age + " ms 前");
        return "协议自检：" + (BleProtocol.selfTest() ? "通过" : "失败（APK 与固件版本不一致）") + "\n"
                + "状态：" + state + "\n"
                + "设备：" + (connectedAddress == null ? "未连接" : connectedAddress) + "\n"
                + "权限：" + (hasAllPermissions() ? "齐全" : "缺失") + "\n"
                + "蓝牙：" + (isBluetoothEnabled() ? "已开" : "未开") + "\n"
                + "CCCD 订阅：" + (notifyConfirmed ? "已确认" : "未确认") + "\n"
                + "通知块：" + recvChunks + " 个\n"
                + "有效帧：" + (lastFrame == null ? 0 : lastFrame.frameCounter) + "（编号）\n"
                + "最近一帧：" + ageText + "\n"
                + "当前帧率：" + currentFps + " Hz\n"
                + "重组缓存：" + assembler.buffered() + " 字节\n"
                + "自救次数：" + stallRecoveries + "\n"
                + "实时流：" + (isStreaming() ? "是" : "否")
                + deviceHealthLines();
    }

    /** 装置 ABCF / ABCE 状态帧中的设备健康信息（事件码、电量、I2C、热敷）。 */
    private String deviceHealthLines() {
        BleProtocol.AlertStatus a = alertStatus;
        BleProtocol.HeaterStatus h = heaterStatus;
        StringBuilder sb = new StringBuilder();
        if (a != null) {
            String battery = a.batteryPct == 255 ? "未知" : a.batteryPct + "%";
            sb.append("\n设备事件：").append(BleProtocol.eventLabel(a.eventCode))
                    .append("（码 ").append(a.eventCode).append("）\n")
                    .append("电量：").append(battery)
                    .append("；I2C 连续失败：").append(a.i2cFailures).append(" 次");
        } else {
            sb.append("\n设备事件：尚未收到 ABCF 状态帧（老固件或订阅未确认）");
        }
        if (h != null) {
            sb.append("\n热敷状态：").append(h.stateText())
                    .append(h.hasTemperature() ? String.format(java.util.Locale.CHINA, "（%.1f°C）", h.tempC) : "");
        }
        return sb.toString();
    }

    public String getSavedAddress() {
        return prefs.getString(PREF_LAST_ADDRESS, null);
    }

    public void saveAddress(String address) {
        if (address != null) prefs.edit().putString(PREF_LAST_ADDRESS, address).apply();
    }

    /**
     * 忘记已保存的装置：清掉地址，之后启动 / 回到页面都不会再自动连它。
     * 换了一台新板子、或者把旧板子送人时用得上。
     */
    public void forgetAddress() {
        prefs.edit().remove(PREF_LAST_ADDRESS).apply();
    }

    /** 页面销毁时调用：注销监听（不主动断开，方便切换 Tab 时保持连接）。 */
    public void release(Listener l) {
        removeListener(l);
    }

    /** 整个 App 退出时调用。 */
    public void destroy() {
        userInitiatedDisconnect = true;
        stopScanInternal();
        stopRssiPolling();
        closeGatt();
        listeners.clear();
    }
}
