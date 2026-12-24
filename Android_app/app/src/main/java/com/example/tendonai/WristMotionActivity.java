package com.example.tendonai;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.example.tendonai.motion.WristMotionEngine;

import org.json.JSONObject;

import java.util.Locale;

/**
 * 腕关节运动学页面（双 MPU6050 算法包）：
 * 显示掌屈/背伸/桡偏/尺偏（需完成功能轴向标定）、ROM/速度/稳定性/完成率、
 * 数据质量与校准状态；支持中立位与轴向标定操作。
 */
public class WristMotionActivity extends AppCompatActivity {

    private WristMotionEngine engine;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView tvStatus, tvHint, tvSource, tvQuality, tvLoad;
    private TextView tvFlex, tvExt, tvRad, tvUln;
    private TextView tvRomFlex, tvRomRad, tvSpeed, tvStability, tvCompletion;
    private TextView tvMsg;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            render();
            handler.postDelayed(this, 250L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_wrist_motion);
        engine = WristMotionEngine.get(this);

        tvStatus = findViewById(R.id.tvWmStatus);
        tvHint = findViewById(R.id.tvWmHint);
        tvSource = findViewById(R.id.tvWmSource);
        tvQuality = findViewById(R.id.tvWmQuality);
        tvLoad = findViewById(R.id.tvWmLoad);
        tvFlex = findViewById(R.id.tvWmFlex);
        tvExt = findViewById(R.id.tvWmExt);
        tvRad = findViewById(R.id.tvWmRad);
        tvUln = findViewById(R.id.tvWmUln);
        tvRomFlex = findViewById(R.id.tvWmRomFlex);
        tvRomRad = findViewById(R.id.tvWmRomRad);
        tvSpeed = findViewById(R.id.tvWmSpeed);
        tvStability = findViewById(R.id.tvWmStability);
        tvCompletion = findViewById(R.id.tvWmCompletion);
        tvMsg = findViewById(R.id.tvWmMsg);

        bindAction(R.id.btnWmNeutral, "neutral");
        bindAction(R.id.btnWmFlex, "flex");
        bindAction(R.id.btnWmRadial, "radial");
        bindAction(R.id.btnWmClear, "clear");
    }

    private void bindAction(int viewId, final String action) {
        Button b = findViewById(viewId);
        b.setOnClickListener(v -> {
            WristMotionEngine.Result r = engine.calibrate(action);
            tvMsg.setText((r.ok ? "✓ " : "⚠ ") + r.msg);
            Toast.makeText(this, r.msg, Toast.LENGTH_SHORT).show();
            render();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(pollTask);
        handler.post(pollTask);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(pollTask);
        super.onPause();
    }

    private static String deg(JSONObject o, String key) {
        if (o == null || o.isNull(key)) return "--";
        double v = o.optDouble(key, Double.NaN);
        if (Double.isNaN(v)) return "--";
        return String.format(Locale.US, "%.1f°", v);
    }

    private static String num(JSONObject o, String key, String unit, String fmt) {
        if (o == null || o.isNull(key)) return "--";
        double v = o.optDouble(key, Double.NaN);
        if (Double.isNaN(v)) return "--";
        return String.format(Locale.US, fmt, v) + unit;
    }

    private void render() {
        JSONObject w = engine.snapshot();
        if (w == null) return;

        boolean online = w.optBoolean("sensor_online", false);
        tvStatus.setText(w.optString("sensor_text", "--"));
        tvStatus.setTextColor(ContextCompat.getColor(this,
                online ? R.color.primary : R.color.text_secondary));

        JSONObject calib = w.optJSONObject("calibration");
        if (calib != null) {
            boolean ready = calib.optBoolean("ready", false);
            tvHint.setText(calib.optString("hint", "") + (ready ? " · 校准已就绪" : ""));
        }
        tvSource.setText("姿态来源：" + w.optString("source_text", "--"));

        JSONObject q = w.optJSONObject("quality");
        if (q != null) {
            String fps = q.isNull("fps") ? "--" : String.format(Locale.US, "%.1f", q.optDouble("fps"));
            String stale = q.isNull("stale_ms") ? "--" : String.format(Locale.US, "%.0f", q.optDouble("stale_ms"));
            String s = String.format(Locale.US, "数据质量：帧 %d · 丢帧 %d · 帧率 %s Hz · 数据延迟 %s ms",
                    q.optInt("frames_total"), q.optInt("dropped_frames"), fps, stale);
            String err = q.optString("error", "");
            if (!err.isEmpty()) s += "\n最近异常：" + err;
            tvQuality.setText(s);
        }

        JSONObject angles = w.optJSONObject("angles");
        tvFlex.setText(deg(angles, "palmar_flexion_deg"));
        tvExt.setText(deg(angles, "dorsiflexion_deg"));
        tvRad.setText(deg(angles, "radial_deviation_deg"));
        tvUln.setText(deg(angles, "ulnar_deviation_deg"));

        JSONObject metrics = w.optJSONObject("metrics");
        JSONObject mf = metrics == null ? null : metrics.optJSONObject("flex");
        JSONObject mr = metrics == null ? null : metrics.optJSONObject("radial");
        tvRomFlex.setText(deg(mf, "rom_deg"));
        tvRomRad.setText(deg(mr, "rom_deg"));
        tvSpeed.setText(num(mf, "mean_abs_angular_velocity_deg_s", " °/s", "%.1f"));
        tvStability.setText(num(mf, "angular_velocity_std_dev", " °/s", "%.1f"));
        if (mf != null && !mf.isNull("completion_ratio")) {
            int pct = (int) Math.round(mf.optDouble("completion_ratio", 0.0) * 100.0);
            String target = metrics.isNull("target_flex_rom_deg") ? "--"
                    : String.format(Locale.US, "%.0f", metrics.optDouble("target_flex_rom_deg"));
            tvCompletion.setText(pct + "%（目标 " + target + "°）");
        } else {
            tvCompletion.setText("--");
        }

        renderLoad();
    }

    /** 原始双 IMU 扩展帧下的负荷率、90% 蒙特卡洛区间与「不可判定」提示。 */
    private void renderLoad() {
        JSONObject l = engine.loadSnapshot();
        if (l == null || !l.optBoolean("available", false)) {
            tvLoad.setVisibility(android.view.View.GONE);
            return;
        }
        tvLoad.setVisibility(android.view.View.VISIBLE);
        if (!l.optBoolean("determinable", false)) {
            tvLoad.setTextColor(ContextCompat.getColor(this, R.color.pain));
            tvLoad.setText("⚠ 不可判定：" + l.optString("reason", "数据不可信")
                    + "\nχ²=" + String.format(Locale.US, "%.2f", l.optDouble("chi2", 0.0))
                    + " · σ/L=" + String.format(Locale.US, "%.0f%%", l.optDouble("rel_uncertainty", 0.0) * 100));
            return;
        }
        tvLoad.setTextColor(ContextCompat.getColor(this, R.color.primary));
        tvLoad.setText(String.format(Locale.US,
                "腕负荷 L(t)=%.3f（90%% 区间 %.3f~%.3f） · 姿态增益 P(θ)=%.2f\n"
                        + "累积剂量 D=%.3f（%.3f~%.3f） · χ²=%.2f · σ/L=%.0f%% · 蒙卡 %d 次",
                l.optDouble("load_rate", 0), l.optDouble("load_low90", 0), l.optDouble("load_high90", 0),
                l.optDouble("posture_gain", 1),
                l.optDouble("dose", 0), l.optDouble("dose_low90", 0), l.optDouble("dose_high90", 0),
                l.optDouble("chi2", 0), l.optDouble("rel_uncertainty", 0) * 100,
                l.optInt("mc_samples", 0)));
    }
}
