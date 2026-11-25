package com.example.tendonai.fragment;

import android.os.Bundle;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.example.tendonai.R;
import com.example.tendonai.ble.BleManager;
import com.example.tendonai.ble.BleProtocol;
import com.example.tendonai.data.Metrics;
import com.example.tendonai.data.MetricsStore;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 指令发送页：把下行指令真正写进 BLE 特征。
 *
 *   校准  → DATA 特征写 1 字节 0x01（固件把当前姿态记为关节零位）
 *   振动  → INS 特征写 12 字节 0xBB 帧（bit1 = 0x02，后跟毫秒时长）
 *
 * 页面同时把实际要发送的字节按十六进制显示出来，方便和固件日志对照。
 */
public class CommandFragment extends Fragment implements MetricsStore.Observer {

    private static final int MAX_LOG_LINES = 8;

    private static final int[] MS_OPTIONS = {100, 300, 500, 1000};
    private static final int DEFAULT_INDEX = 1;   // 300ms

    private int selectedMs = MS_OPTIONS[DEFAULT_INDEX];
    private MetricsStore store;

    private View dotCmd;
    private TextView tvCmdState;
    private TextView tvCmdRssi;
    private TextView tvCmdOfflineHint;
    private TextView tvFrameHex;
    private TextView tvCmdLog;
    private TextView btnCalib;
    private TextView btnVibrate;

    private final TextView[] chips = new TextView[MS_OPTIONS.length];
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);

    public CommandFragment() {
        super(R.layout.fragment_command);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        dotCmd = view.findViewById(R.id.dotCmd);
        tvCmdState = view.findViewById(R.id.tvCmdState);
        tvCmdRssi = view.findViewById(R.id.tvCmdRssi);
        tvCmdOfflineHint = view.findViewById(R.id.tvCmdOfflineHint);
        tvFrameHex = view.findViewById(R.id.tvFrameHex);
        tvCmdLog = view.findViewById(R.id.tvCmdLog);
        btnCalib = view.findViewById(R.id.btnCalib);
        btnVibrate = view.findViewById(R.id.btnVibrate);

        chips[0] = view.findViewById(R.id.chip100);
        chips[1] = view.findViewById(R.id.chip300);
        chips[2] = view.findViewById(R.id.chip500);
        chips[3] = view.findViewById(R.id.chip1000);

        for (int i = 0; i < chips.length; i++) {
            final int index = i;
            chips[i].setOnClickListener(v -> selectDuration(index));
        }

        btnCalib.setOnClickListener(v -> sendCalibrate());
        btnVibrate.setOnClickListener(v -> sendVibrate());

        selectDuration(DEFAULT_INDEX);
        updateStatus();
    }

    @Override
    public void onStart() {
        super.onStart();
        store = MetricsStore.get(requireContext());
        store.addObserver(this);
    }

    @Override
    public void onStop() {
        super.onStop();
        if (store != null) store.removeObserver(this);
    }

    @Override
    public void onMetrics(@NonNull Metrics m) {
        // 心跳可能在 detach 之后才投递到主线程：updateStatus() 里要取资源文案，
        // 不先判断会抛 IllegalStateException（切 Tab / 退到后台时偶发闪退）。
        if (!isAdded() || getView() == null) return;
        updateStatus();
    }

    // ============================================================
    // 指令
    // ============================================================

    private void sendCalibrate() {
        if (!isReady()) {
            appendLog(getString(R.string.cmd_log_need_conn));
            Toast.makeText(requireContext(), R.string.cmd_offline_hint, Toast.LENGTH_SHORT).show();
            return;
        }
        BleManager.get(requireContext()).calibrate();

        byte[] payload = BleProtocol.calibrationCommand();
        appendLog(getString(R.string.cmd_log_sent_calib) + "  " + hex(payload));
    }

    private void sendVibrate() {
        if (!isReady()) {
            appendLog(getString(R.string.cmd_log_need_conn));
            Toast.makeText(requireContext(), R.string.cmd_offline_hint, Toast.LENGTH_SHORT).show();
            return;
        }
        BleManager.get(requireContext()).vibrate(selectedMs);

        byte[] payload = BleProtocol.vibrationCommand(selectedMs);
        appendLog(getString(R.string.cmd_log_sent_vib, selectedMs) + "  " + hex(payload));
    }

    // ============================================================
    // 界面
    // ============================================================

    private void selectDuration(int index) {
        if (index < 0 || index >= MS_OPTIONS.length) return;
        selectedMs = MS_OPTIONS[index];
        for (int i = 0; i < chips.length; i++) {
            styleChip(chips[i], i == index);
        }
        refreshFramePreview();
    }

    private void styleChip(TextView v, boolean selected) {
        if (v == null) return;
        v.setBackgroundResource(selected
                ? R.drawable.bg_pill_primary_light
                : R.drawable.bg_pill_gray);
        v.setTextColor(ContextCompat.getColor(requireContext(),
                selected ? R.color.primary : R.color.text_secondary));
        v.setTypeface(null, selected
                ? android.graphics.Typeface.BOLD
                : android.graphics.Typeface.NORMAL);
    }

    private void refreshFramePreview() {
        if (tvFrameHex == null) return;
        tvFrameHex.setText(hex(BleProtocol.vibrationCommand(selectedMs)));
    }

    private void updateStatus() {
        if (dotCmd == null) return;
        boolean ready = isReady();
        dotCmd.setBackgroundResource(ready ? R.drawable.bg_dot_green : R.drawable.bg_dot_gray);
        tvCmdState.setText(ready ? R.string.cmd_status_online : R.string.cmd_status_offline);
        tvCmdOfflineHint.setVisibility(ready ? View.GONE : View.VISIBLE);

        int rssi = store != null ? store.currentRssi() : Integer.MIN_VALUE;
        tvCmdRssi.setText(rssi == Integer.MIN_VALUE
                ? getString(R.string.common_na)
                : getString(R.string.homev2_rssi_fmt, rssi));
    }

    private boolean isReady() {
        return store != null && store.isReady();
    }

    private void appendLog(String text) {
        if (tvCmdLog == null) return;
        logLines.push(timeFmt.format(new Date()) + "  " + text);
        while (logLines.size() > MAX_LOG_LINES) {
            logLines.removeLast();
        }
        StringBuilder sb = new StringBuilder();
        for (String line : logLines) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        tvCmdLog.setText(sb);
    }

    /** AA 02 ... 形式的十六进制串。 */
    private static String hex(byte[] data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder(data.length * 3);
        for (int i = 0; i < data.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.US, "%02X", data[i] & 0xFF));
        }
        return sb.toString();
    }
}
