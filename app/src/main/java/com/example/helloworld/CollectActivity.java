package com.example.helloworld;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 站内采集：用 WebView 登录自己的账号，滚动收藏页，抓作品链接。
 * 不调 API，只读渲染后的 DOM，所以不用处理签名。
 */
public class CollectActivity extends Activity {

    public static final String EXTRA_START_URL = "start_url";

    private WebView web;
    private TextView status;
    private TextView actionBtn;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<String[]> found = new ArrayList<>();   // {url, title}
    private int scrollRounds;
    private boolean collecting;
    private int ingestIndex;

    private static final String DESKTOP_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private static final String MOBILE_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36";

    private static final String JS_CLEAN = "(function(){"
            + " var css = 'div[class*=\"open-app\"],div[class*=\"app-download\"],div[class*=\"openApp\"],"
            + "div[id*=\"app-download\"],div[class*=\"download-bar\"],div[class*=\"app-guide\"],"
            + "div[class*=\"open-app-guide\"],div[class*=\"mask-guide\"]{display:none!important}'"
            + " var st = document.createElement('style'); st.textContent = css; document.head.appendChild(st);"
            + " document.querySelectorAll('div,span,a').forEach(function(el){"
            + "   var t=(el.textContent||'').trim();"
            + "   if(t==='打开APP'||t==='打开app'||t==='立即打开'||t==='去App打开'){ el.style.display='none'; }"
            + " });"
            + " return 'clean';"
            + "})()";

    private static final String JS_INIT = "(function(){"
            + " window.__kb = window.__kb || [];"
            + " window.__kbSeen = window.__kbSeen || {};"
            + " window.__kbCollect = function(){"
            + "   var links = document.querySelectorAll('a[href*=\"/explore/\"],a[href*=\"/discovery/item/\"]');"
            + "   for (var i=0;i<links.length;i++){"
            + "     var a = links[i]; var href = a.href.split('?')[0];"
            + "     if(!href || window.__kbSeen[href]) continue;"
            + "     var card = a.closest('section') || a.parentElement;"
            + "     var t = card ? card.querySelector('.title') : null;"
            + "     var title = t ? t.textContent.trim() : (a.textContent||'').trim().slice(0,40);"
            + "     window.__kbSeen[href] = 1;"
            + "     window.__kb.push({url: href, title: title});"
            + "   }"
            + "   return window.__kb.length;"
            + " };"
            + " window.__kbDump = function(){ return JSON.stringify(window.__kb); };"
            + " return 'ok';"
            + "})()";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = Ui.col(this);
        root.setBackgroundColor(Ui.BG);
        root.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), 0);

        LinearLayout bar = Ui.row(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 10));
        TextView back = Ui.tv(this, "‹", 22, Ui.TEXT);
        back.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 12), 0);
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        bar.addView(Ui.tv(this, "采集收藏（登录后操作）", 15, Ui.TEXT),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView uaSwitch = Ui.tv(this, "桌面版", 11, 0xFF9FC0F5);
        uaSwitch.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        uaSwitch.setBackground(Ui.round(this, 9, 0xFF1B2432, 0xFF2A313D));
        uaSwitch.setOnClickListener(v -> {
            boolean desktop = "桌面版".equals(uaSwitch.getText().toString());
            web.getSettings().setUserAgentString(desktop ? MOBILE_UA : DESKTOP_UA);
            uaSwitch.setText(desktop ? "桌面版" : "手机版");
            web.reload();
        });
        bar.addView(uaSwitch);
        root.addView(bar);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUserAgentString(MOBILE_UA);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return blockCustomScheme(url);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, android.webkit.WebResourceRequest r) {
                return blockCustomScheme(r.getUrl().toString());
            }
        });
        web.addJavascriptInterface(new Bridge(), "KbBridge");
        String start = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_START_URL);
        web.loadUrl(start == null || start.isEmpty()
                ? "https://www.xiaohongshu.com/explore" : start);
        root.addView(web, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bottom = Ui.col(this);
        status = Ui.tv(this, "先登录（用短信验证码），再进「我的 → 收藏」，然后点下面的按钮", 11, Ui.DIM);
        status.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 6));
        bottom.addView(status);

        actionBtn = Ui.tv(this, "开始采集这一页", 14, 0xFF0B0D10);
        actionBtn.setGravity(Gravity.CENTER);
        actionBtn.setBackground(Ui.round(this, 14, Ui.ACCENT));
        actionBtn.setPadding(0, Ui.dp(this, 13), 0, Ui.dp(this, 13));
        actionBtn.setOnClickListener(v -> {
            if (collecting) {
                collecting = false;
                actionBtn.setText("开始采集这一页");
                status.setText("已停止");
                return;
            }
            found.clear();
            scrollRounds = 0;
            collecting = true;
            actionBtn.setText("停止");
            status.setText("正在滚动采集…");
            web.evaluateJavascript(JS_CLEAN, null);
            web.evaluateJavascript(JS_INIT, null);
            ui.postDelayed(collectStep, 600);
        });
        bottom.addView(actionBtn);
        root.addView(bottom);

        setContentView(root);
        SystemBars.apply(this, root, false);
    }

    /** 非 http(s) 的跳转（小红书唤端、抖音唤端）一律拦掉，留在网页里。 */
    private boolean blockCustomScheme(String url) {
        try {
            android.net.Uri u = android.net.Uri.parse(url);
            String scheme = u.getScheme();
            if (scheme != null && (scheme.equals("http") || scheme.equals("https"))) {
                return false;
            }
            // 有些唤端链接会把真实地址放在参数里，能拿到就跳过去
            String inner = u.getQueryParameter("open_url");
            if (inner != null && inner.startsWith("/")) {
                String base = web.getUrl();
                if (base != null && base.startsWith("http")) {
                    android.net.Uri b = android.net.Uri.parse(base);
                    web.loadUrl(b.getScheme() + "://" + b.getHost() + inner);
                    return true;
                }
            }
            runOnUiThread(() -> status.setText("已拦截唤端链接：" + scheme + "://"));
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    private final Runnable collectStep = new Runnable() {
        @Override
        public void run() {
            if (!collecting) return;
            String js = "window.__kbCollect; window.__kbCollect();"
                    + " window.scrollTo(0, document.body.scrollHeight); window.__kb.length";
            web.evaluateJavascript(js, value -> {
                try {
                    int n = Integer.parseInt(value.replaceAll("[^0-9]", "").isEmpty()
                            ? "0" : value.replaceAll("[^0-9]", ""));
                    status.setText("已发现 " + n + " 条，滚动中…（" + scrollRounds + "）");
                } catch (Exception ignored) {
                }
            });
            scrollRounds++;
            if (scrollRounds > 40) {
                finishCollect();
                return;
            }
            ui.postDelayed(this, 900);
        }
    };

    private void finishCollect() {
        collecting = false;
        actionBtn.setText("重新采集");
        web.evaluateJavascript("window.__kbDump ? window.__kbDump() : '[]'", value -> {
            try {
                String json = value;
                if (json != null && json.startsWith("\"")) {
                    json = json.substring(1, json.length() - 1).replace("\\\"", "\"")
                            .replace("\\\\", "\\");
                }
                JSONArray arr = new JSONArray(json == null ? "[]" : json);
                found.clear();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    found.add(new String[]{o.optString("url"), o.optString("title")});
                }
            } catch (Exception e) {
                status.setText("解析失败：" + e.getMessage());
                return;
            }
            status.setText("共 " + found.size() + " 条，开始归档…");
            ingestIndex = 0;
            ingestNext();
        });
    }

    /** 逐条送进现有的抓取管线，避免一次性打爆。 */
    private void ingestNext() {
        if (ingestIndex >= found.size()) {
            status.setText("完成：" + found.size() + " 条已提交归档");
            Notify.show(this, "采集完成");
            return;
        }
        String[] item = found.get(ingestIndex);
        status.setText("归档 " + (ingestIndex + 1) + "/" + found.size() + "：" + item[1]);
        ShareIngest.ingest(this, item[0], (noteId, summary, err) -> {
            ingestIndex++;
            ui.postDelayed(this::ingestNext, 1200);
        });
    }

    /** JS 桥（目前只用于将来扩展）。 */
    private class Bridge {
        @JavascriptInterface
        public void onItems(String json) {
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        if (web != null) {
            web.destroy();
            web = null;
        }
    }
}
