package com.example.helloworld;

import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 点公式 → 本地 KaTeX 真排版（题库题面、对话气泡共用）。 */
public final class MathSheet {

    private MathSheet() {
    }

    public static void show(final android.app.Activity c, final String tex) {
        final UiSheet sheet = UiSheet.create(c);
        sheet.fullscreen();

        LinearLayout head = Ui.row(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.tv(c, "公式", 15, Ui.SYN_NUM),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = Ui.tv(c, "关闭", 12, Ui.MUTED);
        close.setPadding(Ui.dp(c, 10), Ui.dp(c, 6), 0, Ui.dp(c, 6));
        close.setOnClickListener(v -> sheet.dialog.dismiss());
        head.addView(close);
        sheet.body.addView(head, Ui.matchWrap());

        android.webkit.WebView wv = new android.webkit.WebView(c);
        wv.setBackgroundColor(0xFF0B0D10);
        wv.getSettings().setJavaScriptEnabled(true);
        wv.getSettings().setAllowFileAccess(true);
        wv.setWebViewClient(new android.webkit.WebViewClient() {
            @Override
            public void onPageFinished(android.webkit.WebView v, String url) {
                v.evaluateJavascript("render(" + org.json.JSONObject.quote(tex) + ")", null);
            }
        });
        wv.loadUrl("file:///android_asset/katex/index.html");
        // body 在 ScrollView 里，weight 拿不到高度，用固定高度
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 260));
        wlp.setMargins(0, Ui.dp(c, 8), 0, 0);
        sheet.body.addView(wv, wlp);

        TextView raw = Ui.tv(c, tex, 11, Ui.DIM);
        raw.setPadding(0, Ui.dp(c, 6), 0, 0);
        sheet.body.addView(raw, Ui.matchWrap());
        sheet.show();
    }
}
