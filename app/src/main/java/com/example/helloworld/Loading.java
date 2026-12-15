package com.example.helloworld;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** 转圈加载指示：不依赖系统 ProgressBar，颜色跟卡片同一套 token。 */
public class Loading extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final float stroke;
    private float angle;
    private ValueAnimator anim;

    public Loading(Context c, int color) {
        super(c);
        stroke = Ui.dp(c, 1.6f);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(stroke);
        paint.setColor(color);
    }

    /** 换颜色（同一个转圈用在转录/整理/批改时配色不同）。 */
    public void setColor(int color) {
        paint.setColor(color);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float inset = stroke;
        oval.set(inset, inset, w - inset, h - inset);
        canvas.save();
        canvas.rotate(angle, w / 2f, h / 2f);
        paint.setAlpha(48);
        canvas.drawArc(oval, 0, 360, false, paint);
        paint.setAlpha(255);
        canvas.drawArc(oval, 0, 96, false, paint);
        canvas.restore();
    }

    private void startAnim() {
        if (anim != null || getVisibility() != VISIBLE) return;
        anim = ValueAnimator.ofFloat(0f, 360f);
        anim.setDuration(900);
        anim.setRepeatCount(ValueAnimator.INFINITE);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(a -> {
            angle = (float) a.getAnimatedValue();
            invalidate();
        });
        anim.start();
    }

    private void stopAnim() {
        if (anim == null) return;
        anim.cancel();
        anim = null;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startAnim();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnim();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (visibility == VISIBLE) startAnim();
        else stopAnim();
    }
}
