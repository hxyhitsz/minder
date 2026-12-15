package com.example.helloworld;

import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.TextPaint;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 长消息折叠：超过 {@code maxLines} 行默认收起，下面挂一个「展开全文 / 收起」。
 *
 * 不用 TextView 的 maxLines —— 实测它只压缩了高度，排版还是全文，最后一行会被
 * 从中间切掉、也不出省略号。这里改成按真实排版把正文截到第 N 行，补一个「…」。
 */
public final class Fold {

    private static final String ELLIPSIS = "\u2026";

    private Fold() {
    }

    public static void attach(final TextView tv, final CharSequence full,
                              final int maxLines, final ViewGroup host, int chipColor) {
        tv.setText(full);
        final android.content.Context c = tv.getContext();

        final TextView chip = Ui.tv(c, "展开全文", 11, chipColor);
        chip.setPadding(0, Ui.dp(c, 4), 0, 0);
        chip.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        host.addView(chip, lp);

        final boolean[] foldable = {false};
        final boolean[] expanded = {false};
        tv.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            boolean measured = false;

            @Override
            public boolean onPreDraw() {
                if (measured) return true;
                Layout lay = tv.getLayout();
                if (lay == null) return true;
                ViewTreeObserver vt = tv.getViewTreeObserver();
                if (!vt.isAlive()) return true;
                measured = true;
                vt.removeOnPreDrawListener(this);
                if (lay.getLineCount() <= maxLines) return true;
                foldable[0] = true;
                chip.setVisibility(View.VISIBLE);
                collapse(tv, full, lay, maxLines);
                return false;      // 这一帧别画：避免先闪一下全文
            }
        });

        View.OnClickListener toggle = v -> {
            if (!foldable[0]) return;
            if (expanded[0]) {
                Layout lay = tv.getLayout();       // 此刻显示的正是全文
                expanded[0] = false;
                chip.setText("展开全文");
                collapse(tv, full, lay, maxLines);
            } else {
                expanded[0] = true;
                tv.setText(full);
                chip.setText("收起");
            }
        };
        chip.setOnClickListener(toggle);
        tv.setOnClickListener(toggle);
    }

    /** 把正文截到第 maxLines 行，末尾补「…」。 */
    private static void collapse(TextView tv, CharSequence full, Layout lay, int maxLines) {
        if (lay == null || lay.getLineCount() <= maxLines) return;
        int line = maxLines - 1;
        int lineStart = lay.getLineStart(line);
        int end = lay.getLineEnd(line);
        while (end > lineStart && Character.isWhitespace(full.charAt(end - 1))) end--;

        // 让「…」挤进最后一行：本行剩余宽度不够就从行尾往回删几个字
        TextPaint p = tv.getPaint();
        float need = p.measureText(ELLIPSIS) - (lay.getWidth() - lay.getLineWidth(line));
        while (need > 0 && end > lineStart + 1) {
            end--;
            need -= p.measureText(String.valueOf(full.charAt(end)));
        }
        if (end <= lineStart) end = lay.getLineEnd(line);

        SpannableStringBuilder sb = new SpannableStringBuilder(full.subSequence(0, end));
        sb.append(ELLIPSIS);
        tv.setText(sb);
    }
}
