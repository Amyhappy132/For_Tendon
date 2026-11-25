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
 * 理疗设置页（原「指令发送」）。
 *
 * <p>这一页不是"发一条振动测试指令"，而是把一次理疗的参数下发给装置：
 *
 * <ul>
 *   <li><b>热敷温度</b>：关闭 / 38 / 40 / 42 / 45°C，对应 0xBC 帧的 bit0/bit1 + 目标温度；</li>
 *   <li><b>单次脉冲时长</b>：100 / 300 / 500 / 1000ms，每次振动脉冲的长度；</li>
 *   <li><b>理疗时长</b>：单次 / 5 / 10 / 15 分钟。选"单次"只振一下（提醒），
 *       选了分钟数则装置在整段会话里每 3 秒振一次，到点自动停。</li>
 * </ul>
 *
 * <p>页面顶部的"装置反馈"来自加热状态特征 ABCE（1Hz），显示的是装置实测温度和
 * 加热状态。老固件没有这个特征时显示"尚未上报"，不会假装有数据。
 */
public class CommandFragment extends Fragment implements MetricsStore.Observer {

    private static final int MAX_LOG_LINES = 6;

    /** 热敷档位：0 = 关闭，其余为目标温度。 */
    private static final int[] HEAT_OPTIONS = {0, 38, 40, 42, 45};
    private static final int   HEAT_DEFAULT = 2;          // 40°C

    private static final int[] PULSE_OPTIONS = {100, 300, 500, 1000};
    private static final int   PULSE_DEFAULT = 1;         // 300ms

    /** 理疗时长（秒）：0 = 只振一下。 */
    private static final int[] SESSION_OPTIONS = {0, 300, 600, 900};
    private static final int   SESSION_DEFAULT = 2;       // 10 分钟

    /** 会话期间两次脉冲的间隔。 */
    private static final int SESSION_INTERVAL_S = 3;
    /** 超过这个时间没收到状态帧，就认为装置没在上报（1Hz 正常不会超）。 */
    private static final long STATUS_STALE_MS = 3500L;

    private int heatIndex = HEAT_DEFAULT;
    private int pulseIndex = PULSE_DEFAULT;
    private int sessionIndex = SESSION_DEFAULT;

    private MetricsStore store;

    private View dotCmd;
    private TextView tvCmdState;
    private TextView tvCmdRssi;
    private TextView tvCmdOfflineHint;

    private TextView tvDevState;
    private TextView tvDevTemp;
    private TextView tvDevTarget;
    private TextView tvDevWarn;

    private TextView tvCmdLog;
    private TextView tvFrameHex;

    private final TextView[] heatChips = new TextView[HEAT_OPTIONS.length];
    private final TextView[] pulseChips = new TextView[PULSE_OPTIONS.length];
    private final TextView[] sessionChips = new TextView[SESSION_OPTIONS.length];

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

        tvDevState = view.findViewById(R.id.tvDevState);
        tvDevTemp = view.findViewById(R.id.tvDevTemp);
        tvDevTarget = view.findViewById(R.id.tvDevTarget);
        tvDevWarn = view.findViewById(R.id.tvDevWarn);

        tvCmdLog = view.findViewById(R.id.tvCmdLog);
        tvFrameHex = view.findViewById(R.id.tvFrameHex);

        heatChips[0] = view.findViewById(R.id.chipHeatOff);
        heatChips[1] = view.findViewById(R.id.chip38);
        heatChips[2] = view.findViewById(R.id.chip40);
        heatChips[3] = view.findViewById(R.id.chip42);
        heatChips[4] = view.findViewById(R.id.chip45);

        pulseChips[0] = view.findViewById(R.id.chipPulse100);
        pulseChips[1] = view.findViewById(R.id.chipPulse300);
        pulseChips[2] = view.findViewById(R.id.chipPulse500);
        pulseChips[3] = view.findViewById(R.id.chipPulse1000);

        sessionChips[0] = view.findViewById(R.id.chipSessOnce);
        sessionChips[1] = view.findViewById(R.id.chipSess5);
        sessionChips[2] = view.findViewById(R.id.chipSess10);
        sessionChips[3] = view.findViewById(R.id.chipSess15);

        for (int i = 0; i < heatChips.length; i++) {
            final int idx = i;
            heatChips[i].setOnClickListener(v -> selectHeat(idx));
        }
        for (int i = 0; i < pulseChips.length; i++) {
            final int idx = i;
            pulseChips[i].setOnClickListener(v -> selectPulse(idx));
        }
        for (int i = 0; i < sessionChips.length; i++) {
            final int idx = i;
            sessionChips[i].setOnClickListener(v -> selectSession(idx));
        }

        view.findViewById(R.id.btnStart).setOnClickListener(v -> startTherapy());
        view.findViewById(R.id.btnStop).setOnClickListener(v -> stopTherapy());
        view.findViewById(R.id.btnCalib).setOnClickListener(v -> sendCalibrate());

        selectHeat(HEAT_DEFAULT);
        selectPulse(PULSE_DEFAULT);
        selectSession(SESSION_DEFAULT);
        updateStatus();
    }

    @Override
    public void onStart() {
        super.onStart();
        store = MetricsStore.get(requireContext());
        store.addObserver(this);
        renderHeater(store.heaterStatus());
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

    @Override
    public void onHeater(BleProtocol.HeaterStatus status) {
        if (!isAdded() || getView() == null) return;
        renderHeater(status);
    }

    // ============================================================
    // 下发
    // ============================================================

    private void startTherapy() {
        if (!isReady()) {
            appendLog(getString(R.string.cmd_log_need_conn));
            toast(R.string.cmd_offline_hint);
            return;
        }

        final int targetC = HEAT_OPTIONS[heatIndex];
        final int pulseMs = PULSE_OPTIONS[pulseIndex];
        final int sessionSec = SESSION_OPTIONS[sessionIndex];

        int flags = (targetC > 0) ? BleProtocol.TH_HEAT_ON : BleProtocol.TH_HEAT_OFF;
        if (sessionSec > 0) flags |= BleProtocol.TH_SESSION;

        byte[] frame = BleProtocol.therapyFrame(flags, targetC, pulseMs, sessionSec,
                sessionSec > 0 ? SESSION_INTERVAL_S : 0);
        showFrame(frame);

        boolean sent = BleManager.get(requireContext())
                .sendTherapy(flags, targetC, pulseMs, sessionSec,
                        sessionSec > 0 ? SESSION_INTERVAL_S : 0);
        if (!sent) {
            appendLog(getString(R.string.cmd_log_no_channel));
            toast(R.string.cmd_offline_hint);
            return;
        }

        appendLog(targetC > 0
                ? getString(R.string.cmd_log_sent_start, targetC, pulseMs)
                : getString(R.string.cmd_log_sent_start_off, pulseMs));
        if (sessionSec > 0) {
            appendLog(getString(R.string.cmd_log_session_fmt, sessionSec / 60));
        }

        // 「单次」= 只振一下。理疗设置帧已经带上了脉冲长度，这里再补一条 0xBB 脉冲。
        // 两条 WRITE 不能同一时刻发（Android 一个 GATT 操作没完成时第二个会被直接丢掉），
        // 所以隔 250ms 再发。
        if (sessionSec == 0) {
            appendLog(getString(R.string.cmd_log_single_pulse, pulseMs));
            BleManager.get(requireContext()).vibrate(pulseMs);
        }

        BleProtocol.HeaterStatus st = currentStatus();
        if (st != null && st.state == BleProtocol.STATE_NO_NTC) {
            appendLog(getString(R.string.cmd_log_no_ntc));
            toast(R.string.cmd_dev_no_ntc);
        }
    }

    private void stopTherapy() {
        if (!isReady()) {
            appendLog(getString(R.string.cmd_log_need_conn));
            toast(R.string.cmd_offline_hint);
            return;
        }
        int flags = BleProtocol.TH_STOP | BleProtocol.TH_HEAT_OFF;
        BleManager.get(requireContext()).sendTherapy(flags, 0, 0, 0, 0);
        showFrame(BleProtocol.therapyFrame(flags, 0, 0, 0, 0));
        appendLog(getString(R.string.cmd_log_sent_stop));
    }

    private void sendCalibrate() {
        if (!isReady()) {
            appendLog(getString(R.string.cmd_log_need_conn));
            toast(R.string.cmd_offline_hint);
            return;
        }
        BleManager.get(requireContext()).calibrate();
        appendLog(getString(R.string.cmd_log_sent_calib));
    }

    // ============================================================
    // 选择
    // ============================================================

    private void selectHeat(int index) {
        if (index < 0 || index >= HEAT_OPTIONS.length) return;
        heatIndex = index;
        for (int i = 0; i < heatChips.length; i++) styleChip(heatChips[i], i == index);
    }

    private void selectPulse(int index) {
        if (index < 0 || index >= PULSE_OPTIONS.length) return;
        pulseIndex = index;
        for (int i = 0; i < pulseChips.length; i++) styleChip(pulseChips[i], i == index);
    }

    private void selectSession(int index) {
        if (index < 0 || index >= SESSION_OPTIONS.length) return;
        sessionIndex = index;
        for (int i = 0; i < sessionChips.length; i++) styleChip(sessionChips[i], i == index);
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

    // ============================================================
    // 装置反馈
    // ============================================================

    private BleProtocol.HeaterStatus currentStatus() {
        BleProtocol.HeaterStatus st = store != null ? store.heaterStatus() : null;
        if (st == null) return null;
        if (System.currentTimeMillis() - st.receivedAtMs > STATUS_STALE_MS) return null;
        return st;
    }

    private void renderHeater(BleProtocol.HeaterStatus st) {
        if (tvDevTemp == null) return;

        if (st == null || System.currentTimeMillis() - st.receivedAtMs > STATUS_STALE_MS) {
            tvDevState.setText(R.string.cmd_device_no_report);
            tvDevState.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_tertiary));
            tvDevTemp.setText(R.string.common_na);
            tvDevTarget.setText("");
            tvDevWarn.setVisibility(View.GONE);
            return;
        }

        tvDevState.setText(st.stateText());
        tvDevState.setTextColor(ContextCompat.getColor(requireContext(),
                st.heatAvailable() ? R.color.accent_green : R.color.pain));

        tvDevTemp.setText(st.hasTemperature()
                ? getString(R.string.cmd_temp_fmt, st.tempC)
                : getString(R.string.common_na));

        tvDevTarget.setText(st.hasTemperature()
                ? getString(R.string.cmd_target_fmt, st.targetC, st.duty * 100f)
                : getString(R.string.cmd_target_only_fmt, st.targetC));

        String warn = warningFor(st);
        if (warn == null) {
            tvDevWarn.setVisibility(View.GONE);
        } else {
            tvDevWarn.setText(warn);
            tvDevWarn.setVisibility(View.VISIBLE);
        }
    }

    /** 把装置状态翻译成"该怎么办"，而不是丢一个枚举值给用户。 */
    private String warningFor(BleProtocol.HeaterStatus st) {
        switch (st.state) {
            case BleProtocol.STATE_NO_NTC:
                return getString(R.string.cmd_dev_no_ntc);
            case BleProtocol.STATE_SENSOR_FAULT:
                return getString(R.string.cmd_dev_sensor_fault);
            case BleProtocol.STATE_OVERTEMP:
                return getString(R.string.cmd_dev_overtemp);
            case BleProtocol.STATE_INEFFECTIVE:
                return getString(R.string.cmd_dev_ineffective);
            case BleProtocol.STATE_WATCHDOG:
                return getString(R.string.cmd_dev_watchdog);
            default:
                return null;
        }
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

        // 连接状态变化时同步刷一次装置卡（断开后不应继续显示旧温度）
        renderHeater(ready ? store.heaterStatus() : null);
    }

    private boolean isReady() {
        return store != null && store.isReady();
    }

    // ============================================================
    // 日志
    // ============================================================

    private void showFrame(byte[] frame) {
        if (tvFrameHex == null) return;
        tvFrameHex.setText(hex(frame));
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

    private void toast(int resId) {
        if (!isAdded()) return;
        Toast.makeText(requireContext(), resId, Toast.LENGTH_SHORT).show();
    }

    /** BC 01 28 ... 形式的十六进制串。 */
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
