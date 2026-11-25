package com.example.tendonai.widget;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.example.tendonai.R;

import java.util.Locale;

/**
 * 极简柱状图：只画真实数据，没有数据时显示一句占位文案。
 *
 * 之所以自己画而不是引图表库：需求只有「一组数值 + 一组标签」，
 * 自己画可以完全贴合米白/墨绿的视觉，也不增加依赖体积。
 */
public class TrendBarsView extends View {

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint emptyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private float[] values = new float[0];
    private String[] labels = new String[0];
    private String emptyText = "";
    private float maxValue = 1f;

    public TrendBarsView(Context context) {
        this(context, null);
    }

    public TrendBarsView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public TrendBarsView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        barPaint.setColor(ContextCompat.getColor(getContext(), R.color.primary));
        trackPaint.setColor(ContextCompat.getColor(getContext(), R.color.bar_track));
        textPaint.setColor(ContextCompat.getColor(getContext(), R.color.text_tertiary));
        textPaint.setTextSize(sp(10f));
        textPaint.setTextAlign(Paint.Align.CENTER);
        emptyPaint.setColor(ContextCompat.getColor(getContext(), R.color.text_tertiary));
        emptyPaint.setTextSize(sp(12f));
        emptyPaint.setTextAlign(Paint.Align.CENTER);
    }

    /**
     * @param values    柱子高度
     * @param labels    X 轴标签（可为 null）
     * @param emptyText 无数据时的提示
     * @param maxValue  纵轴上限（<=0 时自动取最大值）
     */
    public void setData(float[] values, String[] labels, String emptyText, float maxValue) {
        this.values = values != null ? values : new float[0];
        this.labels = labels != null ? labels : new String[0];
        this.emptyText = emptyText != null ? emptyText : "";

        float m = 0f;
        for (float v : this.values) {
            if (v > m) m = v;
        }
        this.maxValue = Math.max(maxValue, m <= 0f ? 1f : m);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        boolean any = false;
        for (float v : values) {
            if (v > 0f) {
                any = true;
                break;
            }
        }
        if (values.length == 0 || !any) {
            drawEmpty(canvas, w, h);
            return;
        }

        int n = values.length;
        float labelH = sp(16f);
        float chartTop = dp(16f);
        float chartBottom = h - labelH;
        float chartH = chartBottom - chartTop;
        if (chartH <= 0) return;

        float gap = n > 14 ? dp(2f) : dp(6f);
        float slotW = (w - gap * (n - 1)) / n;
        if (slotW <= 0) {
            slotW = w / (float) n;
            gap = 0f;
        }
        float radius = Math.min(dp(4f), slotW / 2f);

        int labelStep = n <= 12 ? 1 : (int) Math.ceil(n / 6f);

        for (int i = 0; i < n; i++) {
            float x = i * (slotW + gap);

            rect.set(x, chartTop, x + slotW, chartBottom);
            canvas.drawRoundRect(rect, radius, radius, trackPaint);

            float ratio = Math.min(1f, values[i] / maxValue);
            float barH = Math.max(dp(2f), chartH * ratio);
            rect.set(x, chartBottom - barH, x + slotW, chartBottom);
            canvas.drawRoundRect(rect, radius, radius, barPaint);

            if (n <= 8) {
                canvas.drawText(String.format(Locale.CHINA, "%.0f", values[i]),
                        x + slotW / 2f, chartBottom - barH - dp(4f), textPaint);
            }
            if (i < labels.length && i % labelStep == 0) {
                canvas.drawText(labels[i], x + slotW / 2f, chartBottom + dp(13f), textPaint);
            }
        }
    }

    private void drawEmpty(Canvas canvas, int w, int h) {
        if (emptyText.isEmpty()) return;
        canvas.drawText(emptyText, w / 2f, h / 2f + sp(4f), emptyPaint);
    }

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private float sp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v,
                getResources().getDisplayMetrics());
    }
}
