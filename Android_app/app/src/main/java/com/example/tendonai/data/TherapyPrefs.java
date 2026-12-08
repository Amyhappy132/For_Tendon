package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 理疗参数的本地记忆：热敷档位 / 单次震动时长 / 震动间隔 / 理疗时长。
 *
 * <p>为什么只存不用自动重发：这四个参数是「点开始理疗」那一刻一次性写进装置的
 * （0xBC 帧里 pulse / session / interval 三个字段齐全），装置会一直用这套参数，
 * 不存在「装置悄悄回到默认值」的问题。所以这里只解决「App 重启后 UI 别再跳回默认档」
 * 这一件事 —— 用户上次调成 5 秒间隔 / 500ms，下次打开还应该是这个。
 *
 * <p>真正需要连上就补发的只有姿势提醒那种「装置自己按参数做判断」的功能，
 * 那部分在 {@link PostureAlertPrefs} 里。
 */
public final class TherapyPrefs {

    private static final String PREF = "tendonai_therapy";

    private static final String K_TARGET_C = "target_c";
    private static final String K_PULSE_MS = "pulse_ms";
    private static final String K_SESSION  = "session_sec";
    private static final String K_GAP      = "gap_sec";

    /** 出厂默认：40°C / 每次 300ms / 每 3 秒一次 / 10 分钟。 */
    public static final int DEFAULT_TARGET_C = 40;
    public static final int DEFAULT_PULSE_MS = 300;
    public static final int DEFAULT_SESSION  = 600;
    public static final int DEFAULT_GAP_SEC  = 3;

    private TherapyPrefs() { }

    private static SharedPreferences p(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 目标温度，0 表示不加热。 */
    public static int targetC(Context c) {
        return p(c).getInt(K_TARGET_C, DEFAULT_TARGET_C);
    }

    public static int pulseMs(Context c) {
        return p(c).getInt(K_PULSE_MS, DEFAULT_PULSE_MS);
    }

    /** 理疗时长（秒），0 表示「单次」。 */
    public static int sessionSec(Context c) {
        return p(c).getInt(K_SESSION, DEFAULT_SESSION);
    }

    /** 两次脉冲之间停多久（秒）。 */
    public static int gapSec(Context c) {
        return p(c).getInt(K_GAP, DEFAULT_GAP_SEC);
    }

    public static void save(Context c, int targetC, int pulseMs, int sessionSec, int gapSec) {
        p(c).edit()
                .putInt(K_TARGET_C, targetC)
                .putInt(K_PULSE_MS, pulseMs)
                .putInt(K_SESSION, sessionSec)
                .putInt(K_GAP, gapSec)
                .apply();
    }
}
