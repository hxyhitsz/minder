package com.example.helloworld;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.style.ReplacementSpan;

/**
 * 把一条公式画成图片塞进文字流里（基线对齐）。
 * 第一次量尺寸时才真正排版，字号/颜色直接从 TextView 的 Paint 上取。
 */
public class LatexSpan extends ReplacementSpan {

    private final String tex;
    private final int color;
    private MathBitmap.Img img;
    private boolean failed;

    /**
     * @param color 公式颜色。必须显式给：TextView 在量尺寸阶段拿到的 Paint 颜色可能是默认黑，
     *              按那个颜色出图并缓存，公式就会一直是黑的。
     */
    public LatexSpan(String tex, int color) {
        this.tex = tex;
        this.color = (color >>> 24) == 0 ? 0xFFE8EAED : color;
    }

    private MathBitmap.Img resolve(Paint paint) {
        if (img == null && !failed) {
            img = MathBitmap.get(tex, Math.round(paint.getTextSize() * 0.98f), color);
            if (img == null) failed = true;
        }
        return img;
    }

    @Override
    public int getSize(Paint paint, CharSequence text, int start, int end,
                       Paint.FontMetricsInt fm) {
        MathBitmap.Img im = resolve(paint);
        if (im == null) {
            return (int) Math.ceil(paint.measureText(tex));
        }
        if (fm != null) {
            fm.ascent = -im.baseline;
            fm.descent = Math.max(1, im.bm.getHeight() - im.baseline);
            fm.top = Math.min(fm.top, fm.ascent);
            fm.bottom = Math.max(fm.bottom, fm.descent);
        }
        return im.bm.getWidth();
    }

    @Override
    public void draw(Canvas canvas, CharSequence text, int start, int end, float x,
                     int top, int y, int bottom, Paint paint) {
        MathBitmap.Img im = resolve(paint);
        if (im == null) {
            canvas.drawText(tex, 0, tex.length(), x, y, paint);
            return;
        }
        canvas.drawBitmap(im.bm, x, y - im.baseline, null);
    }
}
