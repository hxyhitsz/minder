package com.example.helloworld;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.util.LruCache;

/**
 * 用 JLaTeXMath（纯 Java，离线）把一条公式排成位图。
 * 缓存按「公式 + 字号 + 颜色」做 key，一条对话里重复的公式只排一次。
 */
public final class MathBitmap {

    public static final class Img {
        public Bitmap bm;
        public int baseline;   // 从位图顶部到基线
    }

    private static final LruCache<String, Img> CACHE = new LruCache<>(96);

    private MathBitmap() {
    }

    /** 能不能解析（决定要不要退回文本渲染）。 */
    public static boolean canParse(String tex) {
        if (tex == null || tex.trim().isEmpty()) return false;
        if (tryParse(tex)) return true;
        return tryParse(normalize(tex));
    }

    /** JLaTeXMath 不认识但模型常写的命令，归一化后再试一次。 */
    private static String normalize(String tex) {
        return tex
                .replace("\\top", "^{\\mathrm{T}}")      // 转置：^\top → ^{T}
                .replace("\\perp", "\\bot")
                .replace("\\triangleq", "\\equiv")
                .replace("\\argmax", "\\max")
                .replace("\\argmin", "\\min");
    }

    private static boolean tryParse(String tex) {
        try {
            new org.scilab.forge.jlatexmath.TeXFormula(tex);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 渲染成位图；失败返回 null。 */
    public static Img get(String tex, int sizePx, int color) {
        if (tex == null || tex.trim().isEmpty() || sizePx <= 0) return null;
        Img hit = tryGet(tex, sizePx, color);
        if (hit == null) hit = tryGet(normalize(tex), sizePx, color);
        return hit;
    }

    private static Img tryGet(String tex, int sizePx, int color) {
        String key = tex + "|" + sizePx + "|" + color;
        Img hit = CACHE.get(key);
        if (hit != null) return hit;
        try {
            int pad = Math.max(1, Math.round(sizePx * 0.06f));
            ru.noties.jlatexmath.JLatexMathDrawable d =
                    ru.noties.jlatexmath.JLatexMathDrawable.builder(tex)
                            .textSize(sizePx)
                            .color(color)
                            .padding(pad)
                            .build();
            int w = Math.max(1, d.getIntrinsicWidth());
            int h = Math.max(1, d.getIntrinsicHeight());
            Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bm);
            d.setBounds(0, 0, w, h);
            d.draw(canvas);
            org.scilab.forge.jlatexmath.TeXIcon icon = d.icon();
            Img img = new Img();
            img.bm = bm;
            int base = pad + (icon.getIconHeight() - icon.getIconDepth());
            img.baseline = Math.min(h, Math.max(1, base));
            CACHE.put(key, img);
            return img;
        } catch (Throwable e) {
            return null;
        }
    }
}
