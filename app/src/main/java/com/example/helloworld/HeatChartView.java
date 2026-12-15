package com.example.helloworld;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;

/**
 * 热量趋势：一条摄入折线 + 面积填充，两条参考虚线（目标 / 基础代谢）。
 *
 * 跟缩略图那块「双柱堆叠」刻意不同：这里看的是走势和缺口，点某一天可以把当天
 * 早/中/晚/运动 的数值拉出来（{@link #setOnPick}）。
 */
public class HeatChartView extends View {

    /** 折线：冰蓝，跟薄荷绿的进度条分工——一个说「趋势」，一个说「还剩多少」。 */
    public static final int C_LINE = 0xFF38BDF8;
    /** 目标线 / 基础代谢线：两条都是虚线，靠亮度和虚线节奏区分。 */
    public static final int C_TARGET = 0xFF7A8494;
    public static final int C_BASE = 0xFF4A5361;

    private final int lineColor = C_LINE;
    private final int targetColor = C_TARGET;
    private final int baseColor = C_BASE;

    private String[] labels = new String[0];
    private double[] intake = new double[0];
    private double[] base = new double[0];
    private double[] out = new double[0];
    private double[][] meals = new double[3][0];   // 早/中/晚，点选后用
    private double target;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ref = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint refText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private android.graphics.DashPathEffect targetDash;
    private android.graphics.DashPathEffect baseDash;
    private final Paint marker = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path area = new Path();
    private final Path line = new Path();

    private java.util.function.IntConsumer pick;
    private float centerF;          // 视图中心落在第几天（浮点，供平移动画）
    private int selected = -1;
    private android.animation.ValueAnimator panAnim;
    private static final float HALF_WIN = 3f;   // 中心两侧各 3 个槽位，共 7 格

    private float downX, downY;
    private boolean dragging;    // 已越过轻点位移阈值（不是点按）

    public HeatChartView(Context c) {
        super(c);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(dp(2));
        stroke.setColor(lineColor);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setStrokeCap(Paint.Cap.ROUND);

        dot.setColor(lineColor);
        dotRing.setStyle(Paint.Style.STROKE);
        dotRing.setStrokeWidth(dp(2));
        dotRing.setColor(0xFFF5F7FA);

        grid.setColor(0xFF1B2230);
        grid.setStrokeWidth(dp(1));

        text.setColor(0xFF5C6475);
        text.setTextSize(dp(9));

        ref.setStyle(Paint.Style.STROKE);
        ref.setStrokeWidth(dp(1));
        ref.setPathEffect(new android.graphics.DashPathEffect(new float[]{dp(3), dp(3)}, 0));
        targetDash = new android.graphics.DashPathEffect(new float[]{dp(5), dp(4)}, 0);
        baseDash = new android.graphics.DashPathEffect(new float[]{dp(2), dp(4)}, 0);

        refText.setTextSize(dp(8.5f));
        refText.setTextAlign(Paint.Align.RIGHT);

        marker.setStrokeWidth(dp(1));
        marker.setColor(0xFF2A3240);
        marker.setPathEffect(new android.graphics.DashPathEffect(new float[]{dp(2), dp(3)}, 0));
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setData(String[] labels, double[][] meals, double[] base, double[] out, double target) {
        this.labels = labels == null ? new String[0] : labels;
        this.meals = meals == null ? new double[3][0] : meals;
        this.base = base == null ? new double[0] : base;
        this.out = out == null ? new double[0] : out;
        this.target = target;
        int n = this.labels.length;
        this.intake = new double[n];
        for (int i = 0; i < n; i++) {
            intake[i] = meal(i, 0) + meal(i, 1) + meal(i, 2);
        }
        if (n > 0) {
            if (selected < 0 || selected >= n) selected = n - 1;
            centerF = clampCenter(centerF < 0 || centerF >= n ? n - 1 : centerF, n);
        }
        invalidate();
    }

    /** 中心槽位夹取：最新日停在右数第二格、最早日停在左数第二格，边缘不留空槽。 */
    private float clampCenter(float c, int n) {
        if (n <= HALF_WIN * 2) return Math.max(0, Math.min(n - 1, c));
        return Math.max(HALF_WIN - 1, Math.min(n - HALF_WIN, c));
    }

    public void setOnPick(java.util.function.IntConsumer c) {
        this.pick = c;
    }

    public int selected() {
        return selected;
    }

    /** 外部指定选中哪天（恢复选中日），直接平移不做动画。 */
    public void select(int i) {
        if (i < 0 || i >= labels.length) return;
        selected = i;
        centerF = clampCenter(i, labels.length);
        invalidate();
    }

    /** 点选后平滑平移到以该点为中心（边缘日自动停在次末槽位）。 */
    public void centerAt(int target) {
        int n = labels.length;
        if (n == 0) return;
        target = (int) clampCenter(Math.max(0, Math.min(n - 1, target)), n);
        if (panAnim != null) panAnim.cancel();
        float from = centerF;
        panAnim = android.animation.ValueAnimator.ofFloat(from, target);
        panAnim.setDuration(220);
        panAnim.setInterpolator(new android.view.animation.DecelerateInterpolator(1.4f));
        panAnim.addUpdateListener(a -> {
            centerF = (float) a.getAnimatedValue();
            invalidate();
        });
        panAnim.start();
    }

    private double meal(int i, int k) {
        return k < meals.length && i < meals[k].length ? meals[k][i] : 0;
    }

    private double baseAt(int i) {
        return i < base.length ? base[i] : 0;
    }

    private double outAt(int i) {
        return i < out.length ? out[i] : 0;
    }

    private float padL() {
        return dp(30);
    }

    private float plotTop() {
        return dp(12);
    }

    private float plotBottom() {
        return getHeight() - dp(20);
    }

    private double hi() {
        double h = 1;
        for (int i = 0; i < labels.length; i++) {
            h = Math.max(h, intake[i]);
            h = Math.max(h, baseAt(i));
        }
        h = Math.max(h, target);
        return h * 1.1;
    }

    /** 第 i 天在视图里的 x：中心槽位居中，两侧按 6 格均分；窗口外的点不画。 */
    private float xAt(int i) {
        float plotW = getWidth() - padL() - dp(10);
        return padL() + plotW * (i - (centerF - HALF_WIN)) / (HALF_WIN * 2);
    }

    private boolean visible(int i) {
        return i >= centerF - HALF_WIN - 0.5f && i <= centerF + HALF_WIN + 0.5f;
    }

    private float yAt(double v) {
        double h = hi();
        float plotH = plotBottom() - plotTop();
        return (float) (plotBottom() - plotH * Math.max(0, v) / h);
    }

    private void buildPaths() {
        area.reset();
        line.reset();
        int n = labels.length;
        if (n == 0) return;
        boolean started = false;
        for (int i = 0; i < n; i++) {
            if (!visible(i)) continue;
            float x = xAt(i), y = yAt(intake[i]);
            if (!started) {
                line.moveTo(x, y);
                area.moveTo(x, plotBottom());
                area.lineTo(x, y);
                started = true;
            } else {
                line.lineTo(x, y);
                area.lineTo(x, y);
            }
        }
        if (started) area.lineTo(xAt(clampEnd()), plotBottom());
        area.close();
        fill.setShader(new LinearGradient(0, plotTop(), 0, plotBottom(),
                Ui.alpha(lineColor, 0.20f), Ui.alpha(lineColor, 0.01f), Shader.TileMode.CLAMP));
    }

    private int clampEnd() {
        int n = labels.length;
        int hi = Math.min(n - 1, (int) Math.ceil(centerF + HALF_WIN));
        int lo = Math.max(0, (int) Math.floor(centerF - HALF_WIN));
        return hi >= lo ? hi : lo;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int n = labels.length;
        if (n == 0 || getWidth() <= 0 || getHeight() <= 0) return;
        // 路径依赖控件尺寸，每次绘制重建（7 个点，开销可忽略）
        buildPaths();
        float padL = padL(), plotBottom = plotBottom(), plotH = plotBottom - plotTop();
        double hi = hi();

        // Y 轴刻度：0 / 半高 / 满高，左侧标数值，半高画一条浅网格线
        text.setTextAlign(Paint.Align.RIGHT);
        canvas.drawLine(padL, plotBottom, getWidth() - dp(10), plotBottom, grid);
        text.setColor(0xFF5C6475);
        canvas.drawText("0", padL - dp(4), plotBottom + dp(3), text);
        float midY = yAt(hi / 2);
        grid.setAlpha(90);
        canvas.drawLine(padL, midY, getWidth() - dp(10), midY, grid);
        grid.setAlpha(255);
        canvas.drawText(String.format(java.util.Locale.CHINA, "%,.0f", hi / 2),
                padL - dp(4), midY + dp(3), text);
        canvas.drawText(String.format(java.util.Locale.CHINA, "%,.0f", hi),
                padL - dp(4), plotTop() + dp(8), text);

        // 参考线：目标 / 基础代谢（数值走外部图例，画在图上容易压住折线的数字）
        if (target > 0) {
            ref.setColor(targetColor);
            ref.setPathEffect(targetDash);
            canvas.drawLine(padL, yAt(target), getWidth() - dp(10), yAt(target), ref);
        }
        if (baseAt(0) > 0) {
            ref.setColor(baseColor);
            ref.setPathEffect(baseDash);
            canvas.drawLine(padL, yAt(baseAt(0)), getWidth() - dp(10), yAt(baseAt(0)), ref);
        }
        ref.setPathEffect(targetDash);

        canvas.drawPath(area, fill);
        canvas.drawPath(line, stroke);

        for (int i = 0; i < n; i++) {
            if (!visible(i)) continue;
            float x = xAt(i), y = yAt(intake[i]);
            if (i == selected) {
                canvas.drawLine(x, plotTop(), x, plotBottom, marker);
                canvas.drawCircle(x, y, dp(5), dotRing);
                canvas.drawCircle(x, y, dp(3.4f), dot);
            } else {
                canvas.drawCircle(x, y, dp(2.4f), dot);
            }
            text.setColor(i == selected ? 0xFFE2E6EE : 0xFF5C6475);
            text.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(labels[i], x, plotBottom + dp(14), text);
        }
        // 选中那天的数值，直接标在点上方
        if (selected >= 0 && selected < n && visible(selected)) {
            String v = Math.round(intake[selected]) + "";
            text.setColor(C_LINE);
            text.setTextAlign(Paint.Align.CENTER);
            float y = Math.max(plotTop() + dp(9), yAt(intake[selected]) - dp(10));
            canvas.drawText(v, xAt(selected), y, text);
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        }
        return super.dispatchTouchEvent(e);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        int n = labels.length;
        if (action == MotionEvent.ACTION_DOWN) {
            downX = e.getX();
            downY = e.getY();
            dragging = false;
            return true;
        }
        // 拖动只用于判定「不是点按」，不做翻周：点哪根线哪根居中
        if (action == MotionEvent.ACTION_MOVE) {
            float dx = e.getX() - downX, dy = e.getY() - downY;
            if (!dragging && Math.hypot(dx, dy) > dp(12)) dragging = true;
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            boolean wasDrag = dragging;
            dragging = false;
            if (!wasDrag && n > 0) {
                float x = e.getX(), y = e.getY();
                if (x >= padL() && x <= getWidth() - dp(10)
                        && y >= plotTop() && y <= plotBottom() + dp(6)) {
                    float plotW = getWidth() - padL() - dp(10);
                    // 当前视图槽位反推日期下标：中心位居中
                    int idx = Math.round(centerF - HALF_WIN + (x - padL()) / (plotW / (HALF_WIN * 2)));
                    idx = Math.max(0, Math.min(n - 1, idx));
                    if (idx != selected) {
                        selected = idx;
                        invalidate();
                        if (pick != null) pick.accept(idx);
                    }
                    centerAt(idx);   // 平滑平移到以该点为中心
                }
            }
            return true;
        }
        return super.onTouchEvent(e);
    }
}
