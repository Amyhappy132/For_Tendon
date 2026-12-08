package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;

import com.example.tendonai.ble.BleManager;

/**
 * 姿势提醒设置（久弯震动）。
 *
 * <p>为什么设置存在手机里、每次连上都重发一遍：
 * 固件里的阈值/持续时间是<b>运行时</b>参数，装置掉电就回到默认值。如果只在
 * 用户点按钮时下发，装置重新上电后提醒会悄悄变成默认参数，而界面还显示
 * "已开启 40° / 5 秒" —— 用户以为在保护，其实没有。
 *
 * <p>同步时机：
 * <ul>
 *   <li>每次连接进入 READY 后自动同步一次（见 {@code MetricsStore.onStateChanged}）；</li>
 *   <li>用户在「理疗」页改设置时立即下发（{@link #pushNow}）；</li>
 *   <li>断开时 {@link #invalidate()}，下次连上再同步。</li>
 * </ul>
 */
public final class PostureAlertPrefs {

    private static final String PREF = "tendonai_alert";
    private static final String K_ENABLED   = "enabled";
    private static final String K_THRESHOLD = "threshold_deg";
    private static final String K_HOLD      = "hold_sec";
    private static final String K_PULSE     = "pulse_ms";

    /** 界面可选的持续时间（秒）。 */
    public static final int[] HOLDS = {3, 5, 8, 10};
    /** 界面可选的屈伸角阈值（°）。 */
    public static final int[] THRESHOLDS = {20, 30, 40, 45};

    public static final int DEFAULT_HOLD      = 5;
    public static final int DEFAULT_THRESHOLD = 40;
    public static final int DEFAULT_PULSE_MS  = 600;

    /** 本次连接是否已经同步过。断开时清掉。 */
    private static boolean synced;
    /** 是否已经因为「装置状态与本机不一致」补发过一次。 */
    private static boolean retried;

    private PostureAlertPrefs() { }

    private static SharedPreferences p(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static boolean enabled(Context c) {
        return p(c).getBoolean(K_ENABLED, true);
    }

    public static int threshold(Context c) {
        return p(c).getInt(K_THRESHOLD, DEFAULT_THRESHOLD);
    }

    public static int holdSec(Context c) {
        return p(c).getInt(K_HOLD, DEFAULT_HOLD);
    }

    public static int pulseMs(Context c) {
        return p(c).getInt(K_PULSE, DEFAULT_PULSE_MS);
    }

    /** 只写本地，不下发（给界面在未连接时保存用）。 */
    public static void save(Context c, boolean enabled, int threshold, int holdSec, int pulseMs) {
        p(c).edit()
                .putBoolean(K_ENABLED, enabled)
                .putInt(K_THRESHOLD, threshold)
                .putInt(K_HOLD, holdSec)
                .putInt(K_PULSE, pulseMs)
                .apply();
    }

    /**
     * 连接进入 READY 后调用一次：把本地设置下发到装置。
     * 已经同步过（或还没连上）就什么都不做。
     */
    public static void syncIfNeeded(Context c) {
        if (synced) return;
        BleManager ble = BleManager.get(c);
        if (!ble.isReady()) return;
        if (ble.sendAlert(enabled(c), threshold(c), holdSec(c), pulseMs(c))) {
            synced = true;
        }
    }
    /** 用户改设置后立即下发。返回 false 表示没连上，等下次连接自动同步。 */
    public static boolean pushNow(Context c) {
        BleManager ble = BleManager.get(c);
        if (!ble.isReady()) return false;
        boolean ok = ble.sendAlert(enabled(c), threshold(c), holdSec(c), pulseMs(c));
        if (ok) synced = true;
        return ok;
    }

    /** 断开时调用：下一次连上要重新下发（装置可能已经重启过）。 */
    public static void invalidate() {
        synced = false;
        retried = false;
    }

    /**
     * 拿装置上报的状态核对一次：如果 App 显示"已开启"、装置却说"已关闭"，
     * 说明刚才那次下发没送到（GATT 忙 / 时钟不巧），补发一次。
     * 只补一次，避免和固件形成 1Hz 的互相纠正。
     */
    public static void verify(Context c, com.example.tendonai.ble.BleProtocol.AlertStatus st) {
        if (st == null || retried) return;
        if (enabled(c) == st.enabled) return;

        BleManager ble = BleManager.get(c);
        if (!ble.isReady()) return;

        retried = true;
        ble.sendAlert(enabled(c), threshold(c), holdSec(c), pulseMs(c));
    }
}
