package com.example.helloworld;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 把一句自然语言需求变成一张能跑的自定义视图（单文件 HTML）。
 *
 * 关键点：
 * 1. prompt 里写清"运行环境 + 只读数据接口 + 硬性约束"，模型才不会去 fetch、不会引 CDN；
 * 2. 直接要 HTML 源码（不用 JSON 包装），省 token、避免转义炸掉、被截断也能救回来；
 * 3. 第一次被截断或不合格时自动重试一次，并要求更精简。
 */
public class ViewGenerator {
    private static final String TAG = "ViewGenerator";

    public static class Result {
        public String title;
        public String html;
        /** 非致命提示（例如检测到 fetch，网络被禁会失败）。 */
        public String warning;
    }

    // 思考 token 也算在这里：deepseek-flash 生成整页 HTML 时思考常有 2-4k tokens
    private static final int MAX_TOKENS = 16000;
    private static final int READ_TIMEOUT_MS = 240_000;
    private static final int MAX_HTML = 400_000;
    private static final int MAX_PREV = 120_000;
    private static final int ATTEMPTS = 2;

    /** 生成过程中的实时回调（在后台线程上执行）。 */
    public interface Progress {
        /** 第 attempt 次尝试开始（从 1 开始）。 */
        void onAttempt(int attempt, int total);

        /** 模型又吐出一段；reasoning=true 是思考过程。 */
        void onDelta(String text, boolean reasoning);
    }

    public static Result generate(Context c, String request, String previousHtml) throws Exception {
        return generate(c, request, previousHtml, true, null);
    }

    public static Result generate(Context c, String request, String previousHtml,
                                  Progress progress) throws Exception {
        return generate(c, request, previousHtml, true, progress);
    }

    /**
     * @param think 先思考再输出（质量更好但更慢更贵）；关掉会明显快
     */
    public static Result generate(Context c, String request, String previousHtml,
                                  boolean think, Progress progress) throws Exception {
        if (!LlmConfig.configured(c)) throw new IOException("还没填 DeepSeek API key");

        IOException last = null;
        String lastError = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            if (progress != null) progress.onAttempt(attempt + 1, ATTEMPTS);
            LlmClient.DeltaSink sink = progress == null ? null : progress::onDelta;
            String raw = LlmClient.chatStream(LlmConfig.baseUrl(c), LlmConfig.apiKey(c),
                    LlmConfig.model(c), system(), user(c, request, previousHtml, attempt, lastError),
                    MAX_TOKENS, READ_TIMEOUT_MS, false, think, sink);
            Log.i(TAG, "attempt=" + attempt + " raw=" + (raw == null ? 0 : raw.length()) + " chars");
            try {
                Result r = parse(raw);
                validate(r);
                Log.i(TAG, "ok title=" + r.title + " html=" + r.html.length() + " chars");
                return r;
            } catch (IOException e) {
                Log.w(TAG, "attempt " + attempt + " failed: " + e.getMessage());
                last = e;
                lastError = e.getMessage();
            }
        }
        throw last == null ? new IOException("生成失败") : last;
    }

    // ---------------- prompt ----------------

    private static String system() {
        return "你是 AudioAgent 安卓 App 内的看板生成器。用户用一句中文描述想看的页面，"
                + "你输出一个能直接运行的单文件 HTML。\n"
                + "\n"
                + "## 运行环境\n"
                + "- 安卓 WebView（系统 Chromium），手机竖屏，可视宽度约 360-430 CSS px\n"
                + "- 通过 file:// 加载本地文件，JavaScript 可用\n"
                + "- 禁止联网：不能加载任何 http/https 资源；CSS/JS 全部内联；图形用内联 SVG 或 CSS 画\n"
                + "- 唯一可用的外部库（可选）：<script src=\"file:///android_asset/lib/chart.umd.min.js\"></script>\n"
                + "  （Chart.js 4 的 UMD 构建，全局变量 Chart）\n"
                + "- 界面语言中文；默认深色主题：背景 #0f1115，卡片 #171a21，描边 #232833，"
                + "正文 #e8eaed，次要文字 #8b93a1，强调色 #4f8cff / #34d399 / #fbbf24\n"
                + "\n"
                + "## 数据接口（只读）\n"
                + "window.__AudioAgent.call(method, argsJson) 同步返回 JSON 字符串：\n"
                + "  {ok:true,data:...} 或 {ok:false,error:\"...\"}\n"
                + "调用必须包 try/catch，ok=false 时把 error 显示出来，不要白屏。\n"
                + "\n"
                + "| method | args | data |\n"
                + "|---|---|---|\n"
                + "| meta | {} | {api,app,today}，today 形如 \"2026-12-03\" |\n"
                + "| summary.today | {} | {date,in,out,net,count}，kcal 已取整 |\n"
                + "| ledger.range | {from,to,type?} | [{ts,type,value,unit,label,estimated}]，ts 是毫秒；"
                + "type 如 calorie_in / calorie_out / exercise / weight，不传则全部 |\n"
                + "| ledger.daily | {days} | [{date,in,out}]，days 取 1-90 |\n"
                + "| notes.recent | {limit} | [{id,created,summary,text}] |\n"
                + "| notes.search | {q} | [\"匹配片段\", ...] |\n"
                + "| todos.open | {} | [\"- 事项（明天）\", ...] |\n"
                + "\n"
                + "注意：ledger.daily 的 in/out 只统计热量；其它类型（蛋白质、体重、运动时长等）"
                + "要用 ledger.range 拿明细后自己按天聚合。\n"
                + "\n"
                + "## 硬性要求\n"
                + "1. 完整文档：<!DOCTYPE html> 开头，</html> 结尾，含 <meta charset=\"utf-8\"> 和 "
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,viewport-fit=cover\">\n"
                + "2. 单文件，样式与脚本内联，不要 <link rel=stylesheet href=http...>\n"
                + "3. 数据库里的文本插入 DOM 前必须转义（textContent 或替换 < > &），不要拼 HTML 字符串\n"
                + "4. 空数据要显示占位文案（如「今天还没有记录」），绝不能出现 NaN / undefined / 空图表\n"
                + "5. 数字带单位并合理取整；日期按本地时区\n"
                + "6. 不用 alert/confirm/prompt，不用 window.open，不改 location\n"
                + "7. 触控友好：可点区域 >= 44px；正文 14-15px，标题 19-20px，大数字 24-30px\n"
                + "8. 页面底部留 40px 内边距，避免被手势条遮挡\n"
                + "9. 简洁可读，中文注释控制在必要范围\n"
                + "10. 变量名/函数名/元素 id 都不要用 top、parent、self、name、status、length、origin、\n"
                + "    location、frames、opener、window、document —— 这些和浏览器全局对象同名，会运行时报错\n"
                + "\n"
                + "## 参考骨架（可以照这个结构写，不必逐字相同）\n"
                + "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">\n"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,viewport-fit=cover\">\n"
                + "<title>标题</title><style>body{margin:0;background:#0f1115;color:#e8eaed;padding:16px 14px 40px;\n"
                + "font:15px/1.45 system-ui,\"PingFang SC\",sans-serif}.card{background:#171a21;border:1px solid #232833;\n"
                + "border-radius:14px;padding:16px;margin-top:14px}</style></head><body>\n"
                + "<div class=\"card\"><div id=\"sum\">—</div></div>\n"
                + "<script>(function(){\n"
                + "  function api(method, args){try{var r=window.__AudioAgent.call(method,JSON.stringify(args||{}));\n"
                + "    var j=JSON.parse(r);return j&&j.ok?j.data:null}catch(e){return null}}\n"
                + "  var el=document.getElementById('sum');\n"
                + "  var s=api('summary.today');\n"
                + "  el.textContent = s ? ('净 '+s.net+' kcal') : '数据不可用';\n"
                + "})();</script></body></html>\n"
                + "\n"
                + "## 输出格式\n"
                + "直接输出 HTML 源码本身：从 <!DOCTYPE html> 开始，到 </html> 结束。\n"
                + "- 不要 markdown 代码块标记（不要 ```），不要任何解释文字\n"
                + "- 控制在 250 行以内，确保能完整输出（更长会被截断成废稿）\n"
                + "- <title> 写简短中文标题（6 字以内）";
    }

    private static String user(Context c, String request, String previousHtml,
                               int attempt, String lastError) {
        StringBuilder sb = new StringBuilder();
        if (previousHtml != null && !previousHtml.trim().isEmpty()) {
            sb.append("这是现在运行的版本，请按下面的修改需求调整，其它部分尽量保持不变。\n\n");
            sb.append("<current>\n").append(clip(previousHtml, MAX_PREV)).append("\n</current>\n\n");
            sb.append("修改需求：").append(request == null ? "" : request.trim()).append("\n\n");
        } else {
            sb.append("需求：").append(request == null ? "" : request.trim()).append("\n\n");
        }
        sb.append("今天：").append(new SimpleDateFormat("yyyy-MM-dd EEEE", Locale.CHINA)
                .format(new Date())).append('\n');
        sb.append(snapshot(c));
        if (attempt > 0 && lastError != null) {
            sb.append("\n上一次的产出不合格：「").append(clip(lastError, 160)).append("」。\n");
            sb.append("这次的修正要求：\n");
            sb.append("- 必须输出完整文档，以 </html> 结尾；不必要的东西删掉，控制在 180 行以内\n");
            sb.append("- 不要引入任何 http(s) 外部资源\n");
            sb.append("- 不要用 top / parent / self / name / status / length / origin / location / window / document\n");
            sb.append("  这些和浏览器全局对象同名的名字做变量名或 DOM id —— 会直接报错\n");
        }
        return sb.toString();
    }

    /** 把当前数据规模塞进 prompt，让模型知道有哪些数据、够不够画图。 */
    private static String snapshot(Context c) {
        StringBuilder sb = new StringBuilder();
        try {
            AgentDb db = AgentDb.get(c);
            String summary = db.dbSummary();
            if (summary != null && !summary.isEmpty()) sb.append("数据现状：").append(summary).append('\n');

            List<String> types = db.ledgerTypes();
            sb.append("已有记录类型：");
            if (types.isEmpty()) sb.append("（暂无明细，页面要做空状态兜底）");
            else {
                sb.append('\n');
                for (int i = 0; i < Math.min(types.size(), 12); i++) {
                    sb.append("  - ").append(types.get(i)).append('\n');
                }
            }

            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
            cal.set(java.util.Calendar.MINUTE, 0);
            cal.set(java.util.Calendar.SECOND, 0);
            cal.set(java.util.Calendar.MILLISECOND, 0);
            long from = cal.getTimeInMillis();
            java.util.Map<String, Double> totals = db.totals(from, from + 86_400_000L);
            sb.append("今天汇总：摄入 ").append(Math.round(totals.getOrDefault("calorie_in", 0.0)))
                    .append(" kcal，消耗 ").append(Math.round(totals.getOrDefault("calorie_out", 0.0)))
                    .append(" kcal\n");

            sb.append("最近 7 天（in/out，kcal）：");
            for (org.json.JSONObject o : db.dailyTotals(7)) {
                sb.append(o.optString("date").substring(5)).append("=")
                        .append(o.optInt("in")).append('/').append(o.optInt("out")).append(' ');
            }
            sb.append('\n');

            List<org.json.JSONObject> notes = db.recentNotesJson(4);
            sb.append("最近 ").append(notes.size()).append(" 条笔记：\n");
            for (org.json.JSONObject n : notes) {
                String s = n.optString("summary", "");
                if (s.isEmpty()) s = n.optString("text", "");
                sb.append("  - ").append(clip(s.replace('\n', ' '), 80)).append('\n');
            }
        } catch (Exception e) {
            sb.append("（数据快照读取失败：").append(e.getMessage()).append("）\n");
        }
        return sb.toString();
    }

    // ---------------- 解析与校验 ----------------

    private static Result parse(String raw) throws IOException {
        if (raw == null || raw.trim().isEmpty()) throw new IOException("模型返回空内容");

        Result r = new Result();
        // 少数情况下模型仍会包一层 JSON，兼容一下
        JSONObject obj = tryJson(raw.trim());
        if (obj != null && obj.has("html")) {
            r.title = clean(obj.optString("title", ""));
            r.html = obj.optString("html", "");
        } else {
            String html = extractHtml(raw);
            if (html == null) {
                throw new IOException("返回里没找到完整 HTML（共 "
                        + raw.length() + " 字符）");
            }
            r.html = html;
        }

        r.html = stripFences(r.html.trim());
        if (!looksLikeHtml(r.html)) throw new IOException("返回的内容不是 HTML 页面");
        if (r.title == null || r.title.isEmpty()) r.title = titleTag(r.html);
        if (r.title == null || r.title.isEmpty()) r.title = "自定义视图";
        return r;
    }

    private static void validate(Result r) throws IOException {
        if (!looksLikeHtml(r.html)) throw new IOException("返回的内容不是完整 HTML 页面");
        if (!r.html.toLowerCase(Locale.ROOT).contains("</html>")) {
            throw new IOException("返回被截断了（缺少 </html>，共 " + r.html.length() + " 字符）");
        }
        if (r.html.length() > MAX_HTML) throw new IOException("页面太大（" + r.html.length() + " 字符）");
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)(src|href)\\s*=\\s*[\"'](https?://[^\"']+)")
                .matcher(r.html);
        if (m.find()) {
            throw new IOException("页面引用了外部资源 " + clip(m.group(2), 80) + "，联网被禁用会白屏");
        }
        java.util.regex.Matcher reserved = java.util.regex.Pattern.compile(
                "(?m)\\b(?:var|let|const|function)\\s+(top|parent|self|name|status|length|origin|"
                        + "location|frames|opener|window|document)\\b").matcher(r.html);
        if (reserved.find()) {
            throw new IOException("生成的代码用了保留字 " + reserved.group(1)
                    + " 当变量名（会和浏览器全局对象冲突）");
        }
        if (java.util.regex.Pattern.compile("(?i)\\bfetch\\s*\\(|XMLHttpRequest").matcher(r.html).find()) {
            r.warning = "页面里有 fetch/XHR，网络已禁用，相关部分可能空白";
        }
    }

    /** 从任意文本里抠出完整 HTML 文档。 */
    private static String extractHtml(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        int start = lower.indexOf("<!doctype");
        if (start < 0) start = lower.indexOf("<html");
        if (start < 0) return null;
        int end = lower.lastIndexOf("</html>");
        if (end < 0) {
            // 被截断：返回能拿到的部分，交给 validate 报"截断"
            return unwrap(text.substring(start));
        }
        return unwrap(text.substring(start, end + 7));
    }

    /** JSON mode 留下的 \n \" 转义，抠出来时还原。 */
    private static String unwrap(String s) {
        if (s.contains("\\n") || s.contains("\\\"")) {
            return s.replace("\\n", "\n").replace("\\\"", "\"").replace("\\/", "/");
        }
        return s;
    }

    private static boolean looksLikeHtml(String s) {
        String t = s.toLowerCase(Locale.ROOT);
        return t.contains("<html") || t.contains("<!doctype");
    }

    private static JSONObject tryJson(String s) {
        try {
            return new JSONObject(s);
        } catch (Exception e) {
            int a = s.indexOf('{');
            int b = s.lastIndexOf('}');
            if (a >= 0 && b > a) {
                try {
                    return new JSONObject(s.substring(a, b + 1));
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    }

    private static String stripFences(String s) {
        String t = s.trim();
        if (!t.startsWith("```")) return t;
        int nl = t.indexOf('\n');
        if (nl < 0) return t;
        t = t.substring(nl + 1);
        int end = t.lastIndexOf("```");
        if (end >= 0) t = t.substring(0, end);
        return t.trim();
    }

    private static String titleTag(String html) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?is)<title>(.*?)</title>").matcher(html);
        return m.find() ? clean(m.group(1)) : "";
    }

    private static String clean(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s+", " ").trim();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
