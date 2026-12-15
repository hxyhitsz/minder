package com.example.helloworld;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.text.Layout;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.ReplacementSpan;

/**
 * 不用 WebView 的公式排版：把 \frac 画成上下两行加横线，把 \sqrt 画成根号加顶线。
 *
 * 为什么不用 KaTeX 截图：Chromium 的绘制不走 View.draw()，离屏画出来是空白（实测 ink=1）。
 * 所以分式/根号这两个"二维结构"原生化，其余符号依旧是 Unicode + 上下标 span。
 */
public class MathSpan extends ReplacementSpan {

    public static final int FRAC = 0;
    public static final int SQRT = 1;

    private final int mode;
    private final CharSequence a;
    private final CharSequence b;
    private final float scale;      // 相对正文的字号

    private MathSpan(int mode, CharSequence a, CharSequence b, float scale) {
        this.mode = mode;
        this.a = a;
        this.b = b;
        this.scale = scale;
    }

    public static MathSpan frac(CharSequence num, CharSequence den, float scale) {
        return new MathSpan(FRAC, num, den, scale);
    }

    public static MathSpan sqrt(CharSequence body, float scale) {
        return new MathSpan(SQRT, body, null, scale);
    }

    private TextPaint childPaint(Paint base) {
        TextPaint p = new TextPaint(base);
        p.setTextSize(base.getTextSize() * scale);
        p.setColor(base.getColor());
        return p;
    }

    private static StaticLayout layout(CharSequence cs, TextPaint p, int width) {
        return StaticLayout.Builder.obtain(cs, 0, cs.length(), p, Math.max(1, width))
                .setIncludePad(false)
                .build();
    }

    private float lineH(CharSequence cs, TextPaint p) {
        StaticLayout l = layout(cs, p, (int) Math.ceil(Layout.getDesiredWidth(cs, p)) + 2);
        return l.getHeight();
    }

    private float widthOf(CharSequence cs, TextPaint p) {
        return Layout.getDesiredWidth(cs, p);
    }

    @Override
    public int getSize(Paint paint, CharSequence text, int start, int end,
                       Paint.FontMetricsInt fm) {
        TextPaint p = childPaint(paint);
        if (mode == FRAC) {
            float w = Math.max(widthOf(a, p), widthOf(b, p)) + dip(paint, 6);
            float h = lineH(a, p) + lineH(b, p) + dip(paint, 7);
            if (fm != null) {
                fm.ascent = (int) -Math.max(h * 0.72f, paint.getTextSize());
                fm.descent = (int) Math.max(h * 0.28f, paint.getTextSize() * 0.35f);
            }
            return (int) Math.ceil(w);
        }
        float w = widthOf(a, p) + dip(paint, 16);
        float h = lineH(a, p) + dip(paint, 6);
        if (fm != null) {
            fm.ascent = (int) -Math.max(h * 0.78f, paint.getTextSize());
            fm.descent = (int) Math.max(h * 0.22f, paint.getTextSize() * 0.3f);
        }
        return (int) Math.ceil(w);
    }

    @Override
    public void draw(Canvas canvas, CharSequence text, int start, int end, float x,
                     int top, int y, int bottom, Paint paint) {
        TextPaint p = childPaint(paint);
        if (mode == FRAC) {
            float wn = widthOf(a, p), wd = widthOf(b, p);
            float w = Math.max(wn, wd) + dip(paint, 6);
            float hn = lineH(a, p), hd = lineH(b, p);
            float gap = dip(paint, 3);
            float h = hn + hd + gap * 2;
            float blockTop = y - h * 0.72f;
            float barY = blockTop + hn + gap;

            canvas.save();
            canvas.translate(x + (w - wn) / 2f, blockTop);
            layout(a, p, (int) Math.ceil(wn) + 2).draw(canvas);
            canvas.restore();

            paint.setStrokeWidth(Math.max(1f, dip(paint, 1)));
            canvas.drawLine(x + dip(paint, 2), barY, x + w - dip(paint, 2), barY, paint);

            canvas.save();
            canvas.translate(x + (w - wd) / 2f, barY + gap);
            layout(b, p, (int) Math.ceil(wd) + 2).draw(canvas);
            canvas.restore();
        } else {
            float wb = widthOf(a, p);
            float hb = lineH(a, p);
            float h = hb + dip(paint, 5);
            float blockTop = y - h * 0.78f;
            float hook = dip(paint, 5);

            // 根号：先画一段斜线，再画顶部横线
            Path path = new Path();
            float sx = x + dip(paint, 1);
            path.moveTo(sx, blockTop + h * 0.62f);
            path.lineTo(sx + hook * 0.55f, blockTop + h * 0.52f);
            path.lineTo(sx + hook * 1.15f, blockTop + h - dip(paint, 1));
            path.lineTo(sx + hook * 2.1f, blockTop + dip(paint, 1));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, dip(paint, 1.2f)));
            canvas.drawPath(path, paint);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawLine(sx + hook * 2.1f, blockTop + dip(paint, 1),
                    x + wb + dip(paint, 14), blockTop + dip(paint, 1), paint);

            canvas.save();
            canvas.translate(x + dip(paint, 14), blockTop + dip(paint, 3));
            layout(a, p, (int) Math.ceil(wb) + 2).draw(canvas);
            canvas.restore();
        }
    }

    private static float dip(Paint paint, float v) {
        return v * (paint.getTextSize() / 15f);
    }
}
