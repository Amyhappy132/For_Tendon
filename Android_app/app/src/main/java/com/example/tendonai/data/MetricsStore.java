package com.example.tendonai.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.example.tendonai.ble.BleManager;
import com.example.tendonai.ble.BleProtocol;
import com.example.tendonai.motion.WristMotionEngine;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 全局指标仓库：把 BLE 收到的每一帧 jointDeg 累加成可展示的统计值，
 * 并按天持久化，供「首页 / 数据」两个页面共享。
 *
 * 数据链路：
 *   ESP32-C3 → NOTIFY 64 字节帧（v2，带 roll/pitch；兼容 56 字节 v1）
 *            → BleProtocol.parse() → BleManager.onFrame
 *            → MetricsStore.onFrame() 累加 → Observer → 界面
 *
 * 累加维度：
 *   - 全天：帧数 / 角度和 / 峰谷 / 屈曲与过载时长 / 5 段角度分布
 *   - 每小时：角度和 / 帧数 / 屈曲时长 / 采样时长（给「日」趋势用）
 *
 * 约定：
 *   - 只统计有效帧，解析失败 / CRC 错的帧在 BleManager 就被丢掉了；
 *   - 帧间隔 < 200ms 才计入时长，避免断连空档把采样时长算虚；
 *   - 所有回调都在主线程。
 */
public final class MetricsStore implements BleManager.Listener {

    public interface Observer {
        void onMetrics(Metrics metrics);

        /** 加热模块状态（1Hz）。老固件没有 ABCE 特征，不会回调。 */
        default void onHeater(com.example.tendonai.ble.BleProtocol.HeaterStatus status) { }

        /** 姿势提醒状态（1Hz）。老固件没有 ABCF 特征，不会回调。 */
        default void onAlert(com.example.tendonai.ble.BleProtocol.AlertStatus status) { }
    }

    private static final String PREF = "tendonai_metrics";
    private static final String PREFIX = "day:";
    private static final long NOTIFY_INTERVAL_MS = 200L;
    /** 有页面在看着时，每秒主动推一次快照：数据停了界面也能自己变成「中断」。 */
    private static final long HEARTBEAT_MS = 1000L;
    /**
     * 每 500 帧（50Hz 下约 10 秒）落一次盘，另外 Activity.onStop() 还会再 flush 一次。
     * 原来写的是 100 帧（2 秒）：SharedPreferences 每次都要重写整个 XML，
     * 一小时 1800 次写，属于没必要的闪存磨损。代价是极端情况下（进程被系统
     * 直接杀掉、没走 onStop）最多丢 10 秒统计，可以接受。
     */
    private static final int PERSIST_EVERY_FRAMES = 500;
    private static final long MAX_FRAME_GAP_MS = 200L;
    private static final int HOURS = 24;

    private static volatile MetricsStore sInstance;

    public static MetricsStore get(Context context) {
        if (sInstance == null) {
            synchronized (MetricsStore.class) {
                if (sInstance == null) {
                    sInstance = new MetricsStore(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    private final Context app;
    private final SharedPreferences prefs;
    private final Handler main;
    private final CopyOnWriteArrayList<Observer> observers = new CopyOnWriteArrayList<>();
    private final SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA);
    private final Calendar cal = Calendar.getInstance();

    private boolean attached;
    private boolean notifyPosted;
    private boolean dirty;
    private String dayKey;
    private volatile BleProtocol.HeaterStatus heater;
    private volatile BleProtocol.AlertStatus alert;

    // ---- 当天累加器 ----
    private int frames;
    private double sumDeg;
    private float maxDeg;
    private float minDeg;
    private float currentDeg;
    private long activeMs;
    private long flexMs;
    private long highMs;
    private long reasonableMs;      // 姿态判为「合理」的累计时长
    private double sumRoll;         // 侧偏累加（带符号，均值用）
    private double sumPitch;        // 俯仰累加
    private float currentRoll;
    private float currentPitch;
    private boolean seenPosture;    // 是否收到过带 roll/pitch 的 v2 帧
    private int postureFrames;      // 带姿态角度的帧数（算均值用）
    private final int[] hist = new int[5];
    private final MotionFeatures features = new MotionFeatures();
    private long lastFrameAt;

    // ---- 每小时累加器 ----
    private final double[] hourSum = new double[HOURS];
    private final int[] hourFrames = new int[HOURS];
    private final long[] hourFlex = new long[HOURS];
    private final long[] hourActive = new long[HOURS];

    private MetricsStore(Context appContext) {
        this.app = appContext;
        this.prefs = appContext.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        this.main = new Handler(Looper.getMainLooper());
        this.dayKey = keyFor(System.currentTimeMillis());
        loadDay(dayKey);
    }

    // ============================================================
    // 生命周期
    // ============================================================

    public void attach() {
        if (attached) return;
        attached = true;
        BleManager.get(app).addListener(this);
        scheduleNotify();
    }

    public void flush() {
        persist();
    }

    public void addObserver(Observer o) {
        if (o == null || observers.contains(o)) return;
        observers.add(o);
        final Metrics m = snapshot();
        main.post(() -> o.onMetrics(m));
        startHeartbeat();
    }

    public void removeObserver(Observer o) {
        observers.remove(o);
        // 没有页面在看了就别每秒唤醒主线程
        if (observers.isEmpty()) main.removeCallbacks(heartbeat);
    }

    /**
     * 每秒推一次快照。
     *
     * 为什么需要：只有收到帧（或状态变化）时才 notify 的话，一旦 ESP32 那边
     * I2C 掉线不再发包，界面就再也不会刷新 —— 最后一次的角度会永远停在屏幕上，
     * 看起来像"实时数据"。有心跳，HomeFragment 才能把「连接正常但数据中断」
     * 显示出来。
     */
    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            if (observers.isEmpty()) return;
            Metrics m = snapshot();
            for (Observer o : observers) o.onMetrics(m);
            main.postDelayed(this, HEARTBEAT_MS);
        }
    };

    private void startHeartbeat() {
        main.removeCallbacks(heartbeat);
        main.postDelayed(heartbeat, HEARTBEAT_MS);
    }

    // ============================================================
    // BleManager.Listener
    // ============================================================

    @Override
    public void onStateChanged(BleManager.State state, String message) {
        // 姿势提醒参数是固件里的运行时值，装置重启就丢。每次连上都重发一次，
        // 这样"App 里显示已开启"和"装置真的在提醒"才不会脱节。
        //
        // 必须等 1 秒再发：READY 是在 DATA 的 CCCD 回调里发出的，此刻 GATT 还在
        // 串行订阅 ABCE/ABCF（各隔 250ms），马上写 0xBD 会被"上一个操作未完成"
        // 直接丢掉 —— 而且 writeCharacteristic 返回 false 不会抛异常，属于静默失败。
        if (state == BleManager.State.READY) {
            main.removeCallbacks(syncAlertTask);
            main.postDelayed(syncAlertTask, 1000L);
        } else {
            // 只要不是 READY（含重连中途的 CONNECTING / CONNECTED / 重建连接），
            // 就当作"这条连接结束了"：下次 READY 必须重新下发。
            // 以前只认 DISCONNECTED/IDLE，内部重建连接时不经过这两个状态，
            // 于是 synced 永远停在 true —— 装置重启后参数再也同步不回去。
            main.removeCallbacks(syncAlertTask);
            PostureAlertPrefs.invalidate();
            // 传感器断连：腕关节运动学标记离线（保留标定，恢复连接后自动继续）
            WristMotionEngine.get(app).onSensorDisconnected();
        }
        scheduleNotify();
    }

    private final Runnable syncAlertTask = new Runnable() {
        @Override
        public void run() {
            if (BleManager.get(app).isReady()) {
                PostureAlertPrefs.syncIfNeeded(app);
            }
        }
    };

    /** 加热状态：缓存一份给后进来的页面，同时推给正在看的页面。 */
    @Override
    public void onHeaterStatus(BleProtocol.HeaterStatus status) {
        heater = status;
        main.post(() -> {
            if (observers.isEmpty()) return;
            for (Observer o : observers) o.onHeater(status);
        });
    }

    /** 最近一次加热状态；未收到过（或刚断开）返回 null。 */
    public BleProtocol.HeaterStatus heaterStatus() {
        return heater;
    }

    /** 姿势提醒状态：同样缓存 + 转发。 */
    @Override
    public void onAlertStatus(BleProtocol.AlertStatus status) {
        alert = status;
        PostureAlertPrefs.verify(app, status);
        if (status != null && status.eventCode != BleProtocol.EVENT_NONE) {
            DeviceReporter.get(app).reportDeviceEvent(status);
        }
        main.post(() -> {
            if (observers.isEmpty()) return;
            for (Observer o : observers) o.onAlert(status);
        });
    }

    /** 最近一次姿势提醒状态；未收到过返回 null。 */
    public BleProtocol.AlertStatus alertStatus() {
        return alert;
    }

    @Override
    public void onFrame(BleProtocol.ImuFrame frame) {
        if (frame == null) return;

        // 腕关节运动学算法包：每帧 q0/q1 送入跟踪器（异常在内部捕获，不改动原统计）
        WristMotionEngine.get(app).onImuFrame(frame);

        rolloverIfNeeded();

        float deg = Math.abs(frame.jointDeg);
        currentDeg = deg;
        frames++;
        sumDeg += deg;

        if (frames == 1) {
            maxDeg = deg;
            minDeg = deg;
        } else {
            if (deg > maxDeg) maxDeg = deg;
            if (deg < minDeg) minDeg = deg;
        }
        hist[Metrics.bucketOf(deg)]++;

        long now = SystemClock.elapsedRealtime();
        long dt = 0L;
        if (lastFrameAt != 0L) {
            long gap = now - lastFrameAt;
            if (gap > 0 && gap < MAX_FRAME_GAP_MS) dt = gap;
        }
        lastFrameAt = now;

        // v2 帧才带 roll/pitch；v1 帧（hasPosture=false）不参与姿态评估，
        // 否则会把 0° 当成"完美姿态"混进合理率里。
        if (frame.hasPosture) {
            seenPosture = true;
            postureFrames++;
            currentRoll = frame.roll;
            currentPitch = frame.pitch;
            sumRoll += frame.roll;
            sumPitch += frame.pitch;
        }

        if (dt > 0) {
            boolean flex = deg > Metrics.FLEX_THRESHOLD;
            boolean high = deg > Metrics.HIGH_THRESHOLD;
            activeMs += dt;
            if (flex) flexMs += dt;
            if (high) highMs += dt;

            if (frame.hasPosture
                    && Metrics.postureLevel(deg, frame.roll, frame.pitch) == Metrics.POSTURE_OK) {
                reasonableMs += dt;
            }

            int h = hourOfDay();
            hourSum[h] += deg;
            hourFrames[h]++;
            hourActive[h] += dt;
            if (flex) hourFlex[h] += dt;
        }

        // 从同一帧补算动作衍生特征（角速度/周期/yaw/微颤/复合暴露/数据质量）
        features.onFrame(frame, dt);

        dirty = true;
        if (frames % PERSIST_EVERY_FRAMES == 0) persist();
        scheduleNotify();
    }

    @Override
    public void onSignal(int rssiDbm, int fps) {
        // 信号强度由「手环连接」页展示，这里不需要
    }

    @Override
    public void onError(String message) {
        // 非致命错误不影响统计
    }

    // ============================================================
    // 对外读数
    // ============================================================

    public Metrics getToday() {
        return snapshot();
    }

    public BleManager.State bleState() {
        return BleManager.get(app).getState();
    }

    public boolean isReady() {
        return BleManager.get(app).isReady();
    }

    /** 连接正常且 2 秒内还有新帧；false 表示「连着但没数据」。 */
    public boolean isStreaming() {
        return BleManager.get(app).isStreaming();
    }

    public int currentRssi() {
        return BleManager.get(app).getCurrentRssi();
    }

    /** 最近 days 天的日汇总（含今天，从旧到新）。 */
    public List<DailyRecord> history(int days) {
        List<DailyRecord> out = new ArrayList<>();
        String today = keyFor(System.currentTimeMillis());

        Calendar base = Calendar.getInstance();
        base.set(Calendar.HOUR_OF_DAY, 0);
        base.set(Calendar.MINUTE, 0);
        base.set(Calendar.SECOND, 0);
        base.set(Calendar.MILLISECOND, 0);

        for (int i = days - 1; i >= 0; i--) {
            Calendar d = (Calendar) base.clone();
            d.add(Calendar.DAY_OF_YEAR, -i);
            String key = keyFor(d.getTimeInMillis());
            if (key.equals(today)) {
                Metrics m = snapshot();
                out.add(new DailyRecord(key, m.hasData, m.avgDeg, m.rom,
                        m.loadScore, m.flexMillis, m.activeMillis, m.reasonableMillis));
            } else {
                out.add(decode(key));
            }
        }
        return out;
    }

    /**
     * 今天 0~23 点的每小时负荷指数（0~100）。
     * 没有采样的时间段返回 0，图表里就是空柱。
     */
    public float[] hourlyLoad() {
        float[] out = new float[HOURS];
        for (int h = 0; h < HOURS; h++) {
            out[h] = hourScore(h);
        }
        return out;
    }

    /** 今天 0~23 点的每小时平均角。 */
    public float[] hourlyAvgDeg() {
        float[] out = new float[HOURS];
        for (int h = 0; h < HOURS; h++) {
            out[h] = hourFrames[h] > 0 ? (float) (hourSum[h] / hourFrames[h]) : 0f;
        }
        return out;
    }

    public void resetToday() {
        resetAcc();
        prefs.edit().remove(PREFIX + dayKey).apply();
        scheduleNotify();
    }

    // ============================================================
    // 内部：快照 / 通知
    // ============================================================

    private Metrics snapshot() {
        // 跨天必须在这里判一次：以前只在「收到帧」时判，App overnight 挂在后台
        // （或第二天开机先看首页）时，昨天的累加器会被当成"今天"显示出来。
        rolloverIfNeeded();
        if (frames <= 0) return Metrics.empty();
        float avg = (float) (sumDeg / frames);
        int fps = BleManager.get(app).getCurrentFps();
        float avgRoll = postureFrames > 0 ? (float) (sumRoll / postureFrames) : 0f;
        float avgPitch = postureFrames > 0 ? (float) (sumPitch / postureFrames) : 0f;
        return Metrics.createWithFeatures(frames, currentDeg, avg, maxDeg, minDeg,
                activeMs, flexMs, highMs, reasonableMs, fps, hist.clone(),
                currentRoll, currentPitch, avgRoll, avgPitch, seenPosture,
                features.snapshot());
    }

    private float hourScore(int h) {
        long active = hourActive[h];
        if (active <= 0 || hourFrames[h] <= 0) return 0f;
        float avg = (float) (hourSum[h] / hourFrames[h]);
        float exposure = Math.min(1f, hourFlex[h] / (float) active);
        float amplitude = Math.min(1f, avg / 60f);
        return Math.min(100f, 100f * (0.65f * exposure + 0.35f * amplitude));
    }

    private void scheduleNotify() {
        if (notifyPosted) return;
        notifyPosted = true;
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                notifyPosted = false;
                Metrics m = snapshot();
                for (Observer o : observers) {
                    o.onMetrics(m);
                }
            }
        }, NOTIFY_INTERVAL_MS);
    }

    // ============================================================
    // 内部：跨天 / 持久化
    // ============================================================

    private int hourOfDay() {
        cal.setTimeInMillis(System.currentTimeMillis());
        int h = cal.get(Calendar.HOUR_OF_DAY);
        return (h >= 0 && h < HOURS) ? h : 0;
    }

    private void rolloverIfNeeded() {
        String k = keyFor(System.currentTimeMillis());
        if (k.equals(dayKey)) return;
        persist();
        dayKey = k;
        resetAcc();
        loadDay(k);
    }

    private void resetAcc() {
        frames = 0;
        sumDeg = 0;
        maxDeg = 0f;
        minDeg = 0f;
        currentDeg = 0f;
        activeMs = 0L;
        flexMs = 0L;
        highMs = 0L;
        reasonableMs = 0L;
        sumRoll = 0d;
        sumPitch = 0d;
        currentRoll = 0f;
        currentPitch = 0f;
        seenPosture = false;
        postureFrames = 0;
        Arrays.fill(hist, 0);
        Arrays.fill(hourSum, 0d);
        Arrays.fill(hourFrames, 0);
        Arrays.fill(hourFlex, 0L);
        Arrays.fill(hourActive, 0L);
        features.reset();
        lastFrameAt = 0L;
        dirty = false;
    }

    private void loadDay(String key) {
        String s = prefs.getString(PREFIX + key, null);
        if (s == null) return;
        String[] p = s.split(";");
        if (p.length < 8) return;
        try {
            int f = Integer.parseInt(p[0]);
            double sum = Double.parseDouble(p[1]);
            float mx = Float.parseFloat(p[2]);
            float mn = Float.parseFloat(p[3]);
            long flex = Long.parseLong(p[4]);
            long active = Long.parseLong(p[5]);
            long high = Long.parseLong(p[6]);

            int[] h = new int[5];
            String[] hs = p[7].split(",");
            for (int i = 0; i < 5 && i < hs.length; i++) h[i] = Integer.parseInt(hs[i]);

            frames = f;
            sumDeg = sum;
            maxDeg = mx;
            minDeg = mn;
            flexMs = flex;
            activeMs = active;
            highMs = high;
            System.arraycopy(h, 0, hist, 0, 5);
            currentDeg = 0f;
            lastFrameAt = 0L;

            if (p.length >= 9) loadHourly(p[8]);
            if (p.length >= 10) loadPosture(p[9]);

            dirty = false;
        } catch (NumberFormatException ignored) {
            // 数据损坏按空的一天处理
        }
    }

    private void loadHourly(String encoded) {
        String[] groups = encoded.split("\\|");
        for (int i = 0; i < HOURS && i < groups.length; i++) {
            String[] f = groups[i].split(",");
            if (f.length < 4) continue;
            try {
                hourSum[i] = Double.parseDouble(f[0]);
                hourFrames[i] = Integer.parseInt(f[1]);
                hourFlex[i] = Long.parseLong(f[2]);
                hourActive[i] = Long.parseLong(f[3]);
            } catch (NumberFormatException ignored) {
                // 跳过这一小时
            }
        }
    }

    /**
     * 第 10 段：rollSum,pitchSum,reasonableMs,postureFrames
     * 老数据没有这一段（只有 9 段），按「无姿态数据」处理，不报错。
     */
    private void loadPosture(String encoded) {
        String[] f = encoded.split(",");
        if (f.length < 4) return;
        try {
            sumRoll = Double.parseDouble(f[0]);
            sumPitch = Double.parseDouble(f[1]);
            reasonableMs = Long.parseLong(f[2]);
            postureFrames = Integer.parseInt(f[3]);
            seenPosture = postureFrames > 0;
        } catch (NumberFormatException ignored) {
            // 损坏就当作没有姿态数据
        }
    }

    private void persist() {
        if (dayKey == null || !dirty) return;

        StringBuilder hb = new StringBuilder();
        for (int i = 0; i < HOURS; i++) {
            if (i > 0) hb.append('|');
            hb.append(num(hourSum[i])).append(',')
                    .append(hourFrames[i]).append(',')
                    .append(hourFlex[i]).append(',')
                    .append(hourActive[i]);
        }

        String v = frames + ";" + num(sumDeg) + ";" + num(maxDeg) + ";" + num(minDeg) + ";"
                + flexMs + ";" + activeMs + ";" + highMs + ";"
                + hist[0] + "," + hist[1] + "," + hist[2] + "," + hist[3] + "," + hist[4] + ";"
                + hb + ";"
                + num(sumRoll) + "," + num(sumPitch) + "," + reasonableMs + "," + postureFrames;
        prefs.edit().putString(PREFIX + dayKey, v).apply();
        dirty = false;
    }

    private static String num(double d) {
        return String.format(Locale.US, "%.4f", d);
    }

    private String keyFor(long millis) {
        return dayFmt.format(new Date(millis));
    }

    private DailyRecord decode(String key) {
        String s = prefs.getString(PREFIX + key, null);
        if (s == null) return DailyRecord.empty(key);
        String[] p = s.split(";");
        if (p.length < 8) return DailyRecord.empty(key);
        try {
            int f = Integer.parseInt(p[0]);
            double sum = Double.parseDouble(p[1]);
            float mx = Float.parseFloat(p[2]);
            float mn = Float.parseFloat(p[3]);
            long flex = Long.parseLong(p[4]);
            long active = Long.parseLong(p[5]);

            boolean has = f > 0 && active > 0;
            float avg = f > 0 ? (float) (sum / f) : 0f;
            float rom = has ? Math.max(0f, mx - mn) : 0f;
            float exposure = active > 0 ? Math.min(1f, flex / (float) active) : 0f;
            float amplitude = Math.min(1f, avg / 60f);
            float score = has ? Math.min(100f, 100f * (0.65f * exposure + 0.35f * amplitude)) : 0f;

            long reasonable = 0L;
            if (p.length >= 10) {
                String[] q = p[9].split(",");
                if (q.length >= 3) {
                    try { reasonable = Long.parseLong(q[2]); }
                    catch (NumberFormatException ignored) { reasonable = 0L; }
                }
            }
            return new DailyRecord(key, has, avg, rom, score, flex, active, reasonable);
        } catch (NumberFormatException e) {
            return DailyRecord.empty(key);
        }
    }
}
