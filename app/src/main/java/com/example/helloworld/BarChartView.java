package com.example.helloworld;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * 每日热量双柱：
 *  左柱 = 摄入（早/中/晚堆叠）
 *  右柱 = 消耗（基础代谢 + 运动，堆叠）
 * 虚线 = 基础代谢参考位，柱高对比即可看出当天缺口/盈余。
 */
public class BarChartView extends View {

    private final int[] mealColors = {0xFFF0B429, 0xFF5FD08A, 0xFF7B8CFF};
    private final int baseColor = 0xFF8A5A64;   // 基础代谢
    private final int exColor = 0xFFE5677A;     // 运动

    private String[] labels = new String[0];
    private double[][] meals = new double[3][0];
    private double[] base = new double[0];
    private double[] exercise = new double[0];
    private double refBase;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint refLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint refText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public BarChartView(Context c) {
        super(c);
        grid.setColor(0xFF232A35);
        grid.setStrokeWidth(dp(1));
        text.setColor(0xFF6B7280);
        text.setTextSize(dp(9));
        text.setTextAlign(Paint.Align.RIGHT);
        refLine.setStyle(Paint.Style.STROKE);
        refLine.setStrokeWidth(dp(1));
        refLine.setColor(0xFF4A5464);
        refLine.setPathEffect(new android.graphics.DashPathEffect(new float[]{dp(3), dp(3)}, 0));
        refText.setColor(0xFF8A93A2);
        refText.setTextSize(dp(8.5f));
        refText.setTextAlign(Paint.Align.RIGHT);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setData(String[] labels, double[][] meals, double[] base, double[] exercise) {
        this.labels = labels == null ? new String[0] : labels;
        this.meals = meals == null ? new double[3][0] : meals;
        this.base = base == null ? new double[0] : base;
        this.exercise = exercise == null ? new double[0] : exercise;
        this.refBase = 0;
        for (double b : this.base) refBase = Math.max(refBase, b);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int n = labels.length;
        if (n == 0) return;
        float w = getWidth(), h = getHeight();
        float padL = dp(28), padR = dp(6), padT = dp(10), padB = dp(18);
        float plotW = w - padL - padR, plotH = h - padT - padB;
        float zeroY = padT + plotH;

        double hi = 1;
        for (int i = 0; i < n; i++) {
            hi = Math.max(hi, meal(i, 0) + meal(i, 1) + meal(i, 2));
            hi = Math.max(hi, baseAt(i) + exAt(i));
        }
        hi *= 1.08;

        // 基础代谢参考虚线
        if (refBase > 0) {
            float ry = zeroY - (float) (plotH * refBase / hi);
            canvas.drawLine(padL, ry, w - padR, ry, refLine);
            canvas.drawText(String.format(java.util.Locale.CHINA, "%,.0f", refBase),
                    padL - dp(4), ry + dp(3), refText);
        }
        canvas.drawText("0", padL - dp(4), zeroY, text);
        canvas.drawText(String.format(java.util.Locale.CHINA, "%,.0f", hi),
                padL - dp(4), padT + dp(8), text);

        float slot = plotW / n;
        float barW = Math.min(dp(13), slot * 0.26f);
        float gap = dp(3);

        for (int i = 0; i < n; i++) {
            float cx = padL + slot * i + slot / 2f;

            // 左柱：摄入（早/中/晚，底→顶堆叠）
            float lLeft = cx - gap / 2 - barW, lRight = cx - gap / 2;
            float y = zeroY;
            for (int m = 0; m < 3; m++) {
                double v = meal(i, m);
                if (v <= 0) continue;
                float segH = (float) (plotH * v / hi);
                fill.setColor(mealColors[m]);
                rect.set(lLeft, y - segH, lRight, y);
                canvas.drawRoundRect(rect, dp(2), dp(2), fill);
                y -= segH;
            }

            // 右柱：消耗（基础代谢 + 运动，底→顶堆叠）
            float rLeft = cx + gap / 2, rRight = cx + gap / 2 + barW;
            y = zeroY;
            double b = baseAt(i);
            if (b > 0) {
                float segH = (float) (plotH * b / hi);
                fill.setColor(baseColor);
                rect.set(rLeft, y - segH, rRight, y);
                canvas.drawRoundRect(rect, dp(2), dp(2), fill);
                y -= segH;
            }
            double e = exAt(i);
            if (e > 0) {
                float segH = (float) (plotH * e / hi);
                fill.setColor(exColor);
                rect.set(rLeft, y - segH, rRight, y);
                canvas.drawRoundRect(rect, dp(2), dp(2), fill);
            }

            text.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(labels[i], cx, h - dp(3), text);
            text.setTextAlign(Paint.Align.RIGHT);
        }
    }

    private double meal(int day, int m) {
        if (m >= meals.length || day >= meals[m].length) return 0;
        return meals[m][day];
    }

    private double baseAt(int day) {
        return day < base.length ? base[day] : 0;
    }

    private double exAt(int day) {
        return day < exercise.length ? exercise[day] : 0;
    }
}
