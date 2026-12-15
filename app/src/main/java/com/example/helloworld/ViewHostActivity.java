package com.example.helloworld;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;

/**
 * 看板详情：顶部一条原生工具栏（返回 / 标题 / ⋯）+ 下面用系统 WebView 渲染 HTML。
 *
 * 视图放在 Android/data/<pkg>/files/views/<id>/index.html，通过 file:// 加载；
 * 图表库等公共资源用 file:///android_asset/lib/*。
 * 数据通过 window.__AudioAgent.call(method, argsJson) 只读获取。
 */
public class ViewHostActivity extends Activity {
    private static final String TAG = "ViewHost";
    public static final String EXTRA_VIEW = "view";
    public static final String VIEW_DEMO = "demo";
    private static final int REQ_EXPORT = 404;

    private WebView webView;
    private String viewId;
    private String pendingHtml;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        viewId = getIntent() == null ? VIEW_DEMO : getIntent().getStringExtra(EXTRA_VIEW);
        if (viewId == null || viewId.isEmpty()) viewId = VIEW_DEMO;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.addView(buildBar());

        webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // 视图只读本地数据：关掉文件跨域与网络，避免生成物乱跑
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setBlockNetworkLoads(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        webView.setBackgroundColor(Ui.BG);

        webView.addJavascriptInterface(new DataBridge(this).setHost(this::onBridgeAction), "__AudioAgent");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                // 不允许跳出本地视图
                return !(url.startsWith("file://") || url.startsWith("about:"));
            }
        });

        root.addView(webView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        SystemBars.apply(this, root, false);

        String url = urlFor(viewId);
        Log.d(TAG, "loading " + url);
        webView.loadUrl(url);
    }

    /** 看板里点持仓行：就地弹编辑面板（两个输入框），不跳回主页。 */
    private boolean onBridgeAction(String action, String symbol) {
        boolean virtual = "editVirtual".equals(action);
        if (symbol == null || symbol.isEmpty()) return false;
        new Thread(() -> {
            try {
                org.json.JSONObject r = virtual ? TaskHub.fetchVirtual(this) : TaskHub.fetchHoldings(this);
                org.json.JSONObject doc = new org.json.JSONObject(r.optString("text", "{}"));
                org.json.JSONArray arr = doc.optJSONArray("items");
                org.json.JSONObject found = null;
                for (int i = 0; arr != null && i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o != null && symbol.equalsIgnoreCase(o.optString("symbol"))) found = o;
                }
                if (found == null) return;
                final org.json.JSONObject target = found;
                runOnUiThread(() -> showEditSheet(symbol, target, doc, virtual));
            } catch (Exception ignored) {
            }
        }, "bridge-edit").start();
        return true;
    }

    private void showEditSheet(String symbol, org.json.JSONObject target, org.json.JSONObject doc,
                               boolean virtual) {
        final UiSheet sheet = UiSheet.create(this);
        android.widget.TextView title = Ui.tv(this,
                (virtual ? "虚拟持仓 · " : "持仓 · ") + symbol, 16, Ui.TEXT);
        sheet.body.addView(title);

        sheet.body.addView(Ui.tv(this, "份额", 11, Ui.DIM));
        final android.widget.EditText shares = sheetInput(target.optString("shares", ""), "例如 4.4846");
        sheet.body.addView(shares, Ui.matchWrap());

        sheet.body.addView(Ui.tv(this, "成本价", 11, Ui.DIM));
        final android.widget.EditText cost = sheetInput(target.optString("cost", ""), "例如 706.4");
        sheet.body.addView(cost, Ui.matchWrap());

        android.widget.TextView save = chip("保存", 0xFF24344C, 0xFFD6E4FF);
        save.setOnClickListener(v -> {
            try {
                target.put("shares", shares.getText().toString().trim());
                target.put("cost", cost.getText().toString().trim());
                push(doc.toString(), virtual);
            } catch (Exception ignored) {
            }
            sheet.dialog.dismiss();
        });
        sheet.actions.addView(save, chipLp(true));

        {
            android.widget.TextView del = chip("删除", 0xFF3A2530, 0xFFF08AA0);
            del.setOnClickListener(v -> {
                try {
                    org.json.JSONArray keep = new org.json.JSONArray();
                    for (int i = 0; i < doc.optJSONArray("items").length(); i++) {
                        org.json.JSONObject o = doc.optJSONArray("items").optJSONObject(i);
                        if (o != null && !symbol.equalsIgnoreCase(o.optString("symbol"))) keep.put(o);
                    }
                    push(new org.json.JSONObject().put("items", keep).toString(), virtual);
                } catch (Exception ignored) {
                }
                sheet.dialog.dismiss();
            });
            sheet.actions.addView(del, chipLp(false));
        }
        sheet.show();
    }

    private android.widget.TextView chip(String text, int bg, int fg) {
        android.widget.TextView t = Ui.tv(this, text, 13, fg);
        t.setGravity(android.view.Gravity.CENTER);
        t.setBackground(Ui.round(this, 12, bg, 0xFF2A313D));
        return t;
    }

    private android.widget.EditText sheetInput(String value, String hint) {
        android.widget.EditText e = new android.widget.EditText(this);
        e.setText(value);
        e.setHint(hint);
        e.setTextSize(15);
        e.setSingleLine(true);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        e.setTextColor(Ui.TEXT);
        e.setHintTextColor(Ui.DIM);
        int pad = Ui.dp(this, 8);
        e.setPadding(0, pad, 0, pad);
        return e;
    }

    private LinearLayout.LayoutParams chipLp(boolean first) {
        LinearLayout.LayoutParams lp = Ui.lp(0, Ui.dp(this, 44), 1f);
        if (!first) lp.setMarginStart(Ui.dp(this, 8));
        return lp;
    }

    private void push(String json, boolean virtual) {
        new Thread(() -> {
            try {
                if (virtual) TaskHub.pushVirtual(this, json);
                else TaskHub.pushHoldings(this, json);
                MarketView.refresh(this);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || webView == null) return;
                    Notify.show(this, "已保存");
                    try {
                        webView.reload();
                    } catch (Exception ignored) {
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        Notify.show(this, "失败：" + e.getMessage());
                    }
                });
            }
        }).start();
    }

    private LinearLayout buildBar() {
        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));

        TextView back = Ui.tv(this, "‹", 20, Ui.MUTED);
        back.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 12), Ui.dp(this, 4));
        back.setOnClickListener(v -> finish());
        bar.addView(back);

        TextView title = Ui.tv(this, VIEW_DEMO.equals(viewId) ? "今日概览" : ViewStore.label(this, viewId),
                13, 0xFFB8BFCA);
        title.setGravity(Gravity.CENTER);
        bar.addView(title, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView more = Ui.tv(this, "⋯", 16, Ui.MUTED);
        more.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        more.setOnClickListener(v -> showMenu());
        bar.addView(more);
        return bar;
    }

    private void showMenu() {
        final UiSheet sheet = UiSheet.create(this);
        sheet.body.addView(Ui.tv(this,
                VIEW_DEMO.equals(viewId) ? "今日概览（示例）" : ViewStore.label(this, viewId),
                16, Ui.TEXT));
        String[] items = {"刷新", "导出 HTML", "再改一版", "删除"};
        for (int k = 0; k < items.length; k++) {
            final int which = k;
            TextView row = Ui.tv(this, items[k], 14,
                    which == 3 ? 0xFFF08AA0 : 0xFFD5DAE2);
            row.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 14));
            row.setOnClickListener(v -> {
                sheet.dialog.dismiss();
                onMenuItem(which);
            });
            sheet.body.addView(row);
        }
        sheet.show();
    }

    private void onMenuItem(int which) {
        switch (which) {
            case 0:
                if (webView != null) webView.reload();
                break;
            case 1:
                exportHtml();
                break;
            case 2:
                if (VIEW_DEMO.equals(viewId)) {
                    Notify.show(this, "示例看板不能修改");
                } else {
                    Notify.show(this, "重新生成需要在对话里说一句");
                }
                break;
            case 3:
                deleteView();
                break;
        }
    }



    private void exportHtml() {
        try {
            pendingHtml = VIEW_DEMO.equals(viewId)
                    ? null : ViewStore.readHtml(this, viewId);
            if (pendingHtml == null) {
                Notify.show(this, "示例看板在 APK 里，不能导出");
                return;
            }
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("text/html");
            i.putExtra(Intent.EXTRA_TITLE, ViewStore.label(this, viewId) + ".html");
            startActivityForResult(i, REQ_EXPORT);
        } catch (Exception e) {
            Notify.show(this, "导出失败：" + e.getMessage());
        }
    }

    private void deleteView() {
        if (VIEW_DEMO.equals(viewId)) {
            Notify.show(this, "示例看板不能删除");
            return;
        }
        android.app.Dialog d = new android.app.Dialog(this);
        LinearLayout root = Ui.col(this);
        root.setBackground(Ui.round(this, 20, Ui.CARD));
        root.setPadding(Ui.dp(this, 20), Ui.dp(this, 18), Ui.dp(this, 20), Ui.dp(this, 14));
        TextView t = Ui.tv(this, "删除「" + ViewStore.label(this, viewId) + "」？", 15, Ui.TEXT);
        root.addView(t);
        TextView m = Ui.tv(this, "只删掉这个视图目录，记录数据不受影响。", 12.5f, 0xFF9AA3B2);
        m.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 16));
        root.addView(m);
        LinearLayout actions = Ui.row(this);
        TextView cancel = chip("取消", Ui.CARD2, 0xFF9AA3B2);
        cancel.setOnClickListener(v -> d.dismiss());
        actions.addView(cancel, chipLp(true));
        TextView ok = chip("删除", 0xFF2A1A1A, Ui.DANGER);
        ok.setOnClickListener(v -> {
            d.dismiss();
            ViewStore.delete(this, viewId);
            finish();
        });
        actions.addView(ok, chipLp(false));
        root.addView(actions);
        d.setContentView(root);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            w.setLayout(Ui.dp(this, 300), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(android.view.Gravity.CENTER);
        }
        d.show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_EXPORT && resultCode == RESULT_OK
                && data != null && data.getData() != null && pendingHtml != null) {
            Uri uri = data.getData();
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new Exception("打不开目标文件");
                out.write(pendingHtml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                Notify.show(this, "已导出");
            } catch (Exception e) {
                Notify.show(this, "导出失败：" + e.getMessage());
            } finally {
                pendingHtml = null;
            }
        }
    }

    private String urlFor(String id) {
        if (VIEW_DEMO.equals(id)) return "file:///android_asset/views/demo/index.html";
        java.io.File f = new java.io.File(ViewStore.viewDir(this, id), "index.html");
        return "file://" + f.getAbsolutePath();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.loadUrl("about:blank");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
