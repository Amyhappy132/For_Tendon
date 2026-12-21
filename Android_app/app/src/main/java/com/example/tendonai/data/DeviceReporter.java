package com.example.tendonai.data;

import android.content.Context;

import com.example.tendonai.ble.BleProtocol;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 把穿戴设备的实时检测数据写入与 PC 端共用的数据库（管理端主机 wristguard.db）。
 *
 * 数据链路：
 *   ESP32-C3 → BLE → MetricsStore（本地统计）
 *                    └→ DeviceReporter（1Hz 抽样）→ LanClient → 主机 /api/records:batch
 *
 * 与 PC 端保持口径一致：
 *   - 采样频率 1Hz（PC 端同样 1Hz 抽样），单位 ts 为「秒」的浮点
 *   - risk 阈值沿用 smart_wrist_monitor.py：>30° HIGH，>15° MEDIUM，其余 LOW
 *   - hand 取 Left/Right，source 固定 "ble"（表示数据来自腕带而不是摄像头）
 *
 * 可靠性设计：
 *   - 每条样本在采样时生成 uuid 作为主键，服务端 INSERT OR IGNORE，
 *     断网重传、重复上传都不会产生重复行（幂等）。
 *   - 上传失败不丢数据：进本地 outbox（SharedPreferences 持久化），
 *     指数退避重试；App 被杀掉再启动也能接着传。
 *   - 所有网络动作都在单线程池里串行执行，不阻塞主线程，也避免并发写乱序。
 */
public final class DeviceReporter {

    private static final String TAG = "DeviceReporter";

    private static final String PREF = "tendonai_reporter";
    private static final String KEY_OUTBOX = "outbox";
    private static final String KEY_SESSION = "session_id";
    private static final String KEY_CLIENT = "client_id";
    private static final String KEY_SIDE = "wrist_side";

    /** 1Hz 抽样。 */
    private static final long SAMPLE_MS = 1000L;
    /** 攒够 10 条（10 秒）就发一次，避免 1Hz 一条一个请求。 */
    private static final int FLUSH_THRESHOLD = 10;
    /** 单次请求最多带多少条，防止 body 过大被服务端截断（服务端上限 1000）。 */
    private static final int BATCH_MAX = 200;
    /** 离线上限，超出丢弃最旧的，防止 SharedPreferences 无限膨胀。 */
    private static final int OUTBOX_MAX = 3000;
    /** 失败退避：2s→4s→8s→...→60s。 */
    private static final long RETRY_MIN_MS = 2000L;
    private static final long RETRY_MAX_MS = 60000L;

    private static volatile DeviceReporter sInstance;

    public static DeviceReporter get(Context context) {
        if (sInstance == null) {
            synchronized (DeviceReporter.class) {
                if (sInstance == null) {
                    sInstance = new DeviceReporter(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    private final Context app;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private final List<JSONObject> outbox = new ArrayList<>();
    private final AtomicBoolean flushing = new AtomicBoolean(false);
    private volatile boolean running;
    private volatile long retryDelay = RETRY_MIN_MS;
    private long lastSampleAt;
    /** 每 10 个 1Hz 样本（10 秒）上报一次动作衍生特征。 */
    private int sampleCounter;

    private DeviceReporter(Context appContext) {
        this.app = appContext;
        this.prefs = appContext.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        loadOutbox();
    }

    // ============================================================
    // 生命周期
    // ============================================================

    /** 登录成功且已配置主机后调用；重复调用无副作用。 */
    public void start() {
        if (running) return;
        if (!BackendConfig.loggedIn(app)) {
            Log.i(TAG, "未登录或未配置主机，暂不上报");
            return;
        }
        running = true;
        main.post(sampleTask);
        ensureSessionAsync();
    }

    public void stop() {
        running = false;
        main.removeCallbacks(sampleTask);
        main.removeCallbacks(retryTask);
        flushAsync();
    }

    public boolean isRunning() {
        return running;
    }

    /** 手腕侧别，写入 records.hand。 */
    public String side() {
        return prefs.getString(KEY_SIDE, "Right");
    }

    public void setSide(String side) {
        String v = "Left".equalsIgnoreCase(side) ? "Left" : "Right";
        prefs.edit().putString(KEY_SIDE, v).apply();
    }

    /** 当前业务会话 id（未建立时为空）。 */
    public String sessionId() {
        return prefs.getString(KEY_SESSION, "");
    }

    /** 本地待上传条数，界面上可以显示「待同步 N 条」。 */
    public int pending() {
        synchronized (outbox) {
            return outbox.size();
        }
    }

    // ============================================================
    // 抽样
    // ============================================================

    private final Runnable sampleTask = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            sampleOnce();
            main.postDelayed(this, SAMPLE_MS);
        }
    };

    private void sampleOnce() {
        Metrics m = MetricsStore.get(app).getToday();
        if (m == null || !m.hasData) return;

        long nowMs = System.currentTimeMillis();
        // 数据中断时 hasData 仍为 true，但 currentDeg 会停在最后一帧；
        // 用 3 秒窗口判断「真的还有数据」，避免把陈旧值当实时值一直写库。
        long gap = nowMs - lastSampleAt;
        if (lastSampleAt != 0L && gap > 3000L && !MetricsStore.get(app).isStreaming()) return;
        lastSampleAt = nowMs;

        JSONObject o = new JSONObject();
        try {
            o.put("id", java.util.UUID.randomUUID().toString().replace("-", ""));
            o.put("ts", nowMs / 1000.0);
            o.put("hand", side());
            o.put("angle", round1(m.currentDeg));
            o.put("risk", riskOf(m.currentDeg));
            o.put("source", "ble");
        } catch (JSONException e) {
            return;
        }

        synchronized (outbox) {
            outbox.add(o);
            if (outbox.size() > OUTBOX_MAX) {
                outbox.subList(0, outbox.size() - OUTBOX_MAX).clear();
            }
        }
        if (pending() >= FLUSH_THRESHOLD) flushAsync();
        if (++sampleCounter % 10 == 0) io.execute(() -> reportFeatureOnce(m));
    }

    /** 上报 MotionFeatures 的累计动作特征（静态负荷、动态冲击、复合暴露、数据质量）。 */
    private void reportFeatureOnce(Metrics m) {
        if (!BackendConfig.loggedIn(app)) return;
        try {
            JSONObject f = new JSONObject();
            f.put("session_id", sessionId());
            f.put("peakAngVel", round1(m.peakAngVel));
            f.put("peakAngAcc", round1(m.peakAngAcc));
            f.put("avgYaw", round1(m.avgYaw));
            f.put("tremorEnergy", round2(m.tremorEnergy));
            f.put("cycles", m.cycles);
            f.put("deviationComboMs", m.deviationComboMs);
            f.put("maxStaticMs", m.maxStaticMs);
            f.put("restMs", m.restMs);
            f.put("dataQuality", m.dataQuality);
            f.put("side", side());
            LanClient.Resp r = LanClient.pushMotionFeature(app, f);
            if (r.code == 401) {
                BackendConfig.clearToken(app);
                running = false;
                main.removeCallbacks(sampleTask);
            }
        } catch (Exception ignored) {
            // 特征上报失败不影响 1Hz 主记录
        }
    }

    /** 将固件 ABCF 状态帧携带的事件码上报后端（干预闭环与设备运维）。 */
    public void reportDeviceEvent(BleProtocol.AlertStatus status) {
        if (status == null || status.eventCode == BleProtocol.EVENT_NONE) return;
        if (!BackendConfig.loggedIn(app)) return;
        io.execute(() -> {
            try {
                JSONObject e = new JSONObject();
                e.put("session_id", sessionId());
                e.put("eventCode", status.eventCode);
                e.put("batteryPct", status.batteryPct);
                e.put("i2cFailures", status.i2cFailures);
                e.put("jointDeg", round1(status.jointDeg));
                LanClient.Resp r = LanClient.pushDeviceEvent(app, e);
                if (r.code == 401) {
                    BackendConfig.clearToken(app);
                    running = false;
                    main.removeCallbacks(sampleTask);
                }
            } catch (Exception ignored) {
                // 事件上报失败不影响实时提醒
            }
        });
    }

    private static double round2(float v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round1(float v) {
        return Math.round(v * 10.0) / 10.0;
    }

    /**
     * 与 PC 端 smart_wrist_monitor.py 完全一致的判定：
     *   angle > 30 → HIGH，angle > 15 → MEDIUM，其余 LOW。
     */
    static String riskOf(float angle) {
        if (angle > 30f) return "HIGH";
        if (angle > 15f) return "MEDIUM";
        return "LOW";
    }

    // ============================================================
    // 会话
    // ============================================================

    private void ensureSessionAsync() {
        io.execute(() -> {
            String sid = sessionId();
            if (!sid.isEmpty()) {
                // 已有会话：探一次 /api/patients/me，顺手确认令牌还有效并刷新 patient_id
                try {
                    LanClient.Resp me = LanClient.me(app);
                    if (me.ok()) {
                        String pid = me.patient().optString("id", "");
                        if (!pid.isEmpty()) BackendConfig.savePatient(app, pid);
                        return;
                    }
                    if (me.code == 401) BackendConfig.clearToken(app);
                } catch (IOException e) {
                    Log.w(TAG, "会话校验失败：" + e.getMessage());
                }
                return;
            }
            createSession();
        });
    }

    private void createSession() {
        String clientId = prefs.getString(KEY_CLIENT, "");
        if (clientId.isEmpty()) {
            clientId = java.util.UUID.randomUUID().toString().replace("-", "");
            prefs.edit().putString(KEY_CLIENT, clientId).apply();
        }
        String startedAt = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.CHINA)
                .format(new java.util.Date());
        try {
            LanClient.Resp r = LanClient.ensureSession(app, clientId, startedAt);
            if (r.ok()) {
                String sid = r.str("session_id");
                if (!sid.isEmpty()) prefs.edit().putString(KEY_SESSION, sid).apply();
                String pid = r.str("patient_id");
                if (!pid.isEmpty()) BackendConfig.savePatient(app, pid);
                flushAsync();
            } else if (r.code == 401) {
                BackendConfig.clearToken(app);
            }
        } catch (IOException e) {
            Log.w(TAG, "建立会话失败：" + e.getMessage());
            scheduleRetry();
        }
    }

    // ============================================================
    // 上传
    // ============================================================

    /** 触发一次异步上传；已有请求在飞时直接返回，避免堆积。 */
    public void flushAsync() {
        if (!flushing.compareAndSet(false, true)) return;
        io.execute(() -> {
            try {
                doFlush();
            } finally {
                flushing.set(false);
            }
        });
    }

    private void doFlush() {
        if (!BackendConfig.loggedIn(app)) return;
        if (pending() == 0) return;

        List<JSONObject> batch = new ArrayList<>();
        synchronized (outbox) {
            int n = Math.min(outbox.size(), BATCH_MAX);
            batch.addAll(outbox.subList(0, n));
        }
        if (batch.isEmpty()) return;

        String sid = sessionId();
        try {
            LanClient.Resp r = LanClient.pushRecords(app, sid, batch);
            if (r.ok()) {
                synchronized (outbox) {
                    outbox.subList(0, Math.min(batch.size(), outbox.size())).clear();
                }
                saveOutbox();
                retryDelay = RETRY_MIN_MS;
                // 还有积压就继续发，直到清空
                if (pending() > 0) flushAsync();
                return;
            }
            if (r.code == 401) {
                BackendConfig.clearToken(app);
                running = false;
                main.removeCallbacks(sampleTask);
                return;
            }
            Log.w(TAG, "上报失败：" + r.msg());
        } catch (IOException e) {
            Log.w(TAG, "上报异常：" + e.getMessage());
        }
        saveOutbox();
        scheduleRetry();
    }

    private final Runnable retryTask = new Runnable() {
        @Override
        public void run() {
            if (BackendConfig.loggedIn(app) && pending() > 0) flushAsync();
        }
    };

    private void scheduleRetry() {
        if (pending() == 0) return;
        main.removeCallbacks(retryTask);
        main.postDelayed(retryTask, retryDelay);
        retryDelay = Math.min(RETRY_MAX_MS, retryDelay * 2);
    }

    /** 作为告警上报入口：PC 端由主程序写，安卓端在姿势提醒触发时调用。 */
    public void reportAlert(final String tierLabel, final String message) {
        if (!BackendConfig.loggedIn(app)) return;
        final long ts = System.currentTimeMillis();
        final String cid = "and-" + java.util.UUID.randomUUID().toString().replace("-", "");
        io.execute(() -> {
            try {
                LanClient.pushAlert(app, sessionId(), tierLabel, message, ts, cid);
            } catch (IOException e) {
                Log.w(TAG, "告警上报失败：" + e.getMessage());
            }
        });
    }

    // ============================================================
    // outbox 持久化
    // ============================================================

    private void loadOutbox() {
        String raw = prefs.getString(KEY_OUTBOX, "");
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(raw);
            synchronized (outbox) {
                outbox.clear();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) outbox.add(o);
                }
            }
        } catch (JSONException ignored) {
            // 损坏就当空
        }
    }

    private void saveOutbox() {
        JSONArray arr = new JSONArray();
        synchronized (outbox) {
            for (JSONObject o : outbox) arr.put(o);
        }
        prefs.edit().putString(KEY_OUTBOX, arr.toString()).apply();
    }
}
