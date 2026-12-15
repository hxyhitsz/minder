package com.example.helloworld;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 分享进来的内容（公众号文章等）：抓正文 → LLM 归类 → 存成笔记并同步。
 */
public class ShareIngest {

    private static final Pattern URL_RE = Pattern.compile("https?://[^\\s\"'<>]+");
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36";

    public interface Callback {
        void onDone(String noteId, String summary, String error);
    }

    /** 从分享 Intent 里把可能有用的文本都挖出来（不同 App 放的位置不一样）。 */
    public static String extractText(android.content.Intent intent) {
        if (intent == null) return null;
        StringBuilder sb = new StringBuilder();
        String[] keys = {android.content.Intent.EXTRA_TEXT, android.content.Intent.EXTRA_SUBJECT,
                android.content.Intent.EXTRA_HTML_TEXT, "android.intent.extra.TITLE"};
        for (String k : keys) {
            try {
                CharSequence v = intent.getCharSequenceExtra(k);
                if (v != null && v.length() > 0) sb.append(v).append("\n");
            } catch (Exception ignored) {
            }
        }
        try {
            android.content.ClipData clip = intent.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    CharSequence t = clip.getItemAt(i).coerceToText(null);
                    if (t != null && t.length() > 0) sb.append(t).append("\n");
                }
            }
        } catch (Exception ignored) {
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 处理一条分享文本（可能是纯链接，也可能带说明）。 */
    public static void ingest(Context ctx, String shared, Callback cb) {
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                String url = null;
                Matcher m = URL_RE.matcher(shared == null ? "" : shared);
                if (m.find()) url = m.group();
                if (url == null) {
                    // 没有链接：当成一条普通笔记
                    String id = saveNote(app, "分享内容", shared, "来自分享", "");
                    done(cb, id, "来自分享", null);
                    return;
                }
                // 抖音的分享页是纯 JS 渲染，抓到的 HTML 里没有内容，直接用分享文案
                if (url.contains("douyin.com")) {
                    String[] fromShare = douyinFromText(shared, url);
                    String summary = classify(app, fromShare[0], fromShare[1], url);
                    String id = saveNote(app, fromShare[0], fromShare[1], summary, url);
                    done(cb, id, summary, null);
                    return;
                }
                // X / YouTube：VPS 上跑着 mihomo 代理，优先让 VPS 解析；失败再找 Mac
                if (url.contains("x.com/") || url.contains("twitter.com")
                        || url.contains("youtube.com") || url.contains("youtu.be")) {
                    try {
                        JSONObject r = TaskHub.extractRemote(app, url);
                        String md = r.optString("markdown", "");
                        if (md.length() > 40) {
                            String author = r.optString("author", "");
                            String body = "原文：" + url + "\n\n"
                                    + (author.isEmpty() ? "" : "作者：" + author + "\n\n") + md;
                            String summary = classify(app, r.optString("title", url), body, url);
                            String id = saveNote(app, r.optString("title", url), body, summary, url);
                            done(cb, id, summary, null);
                            return;
                        }
                    } catch (Exception ignored) {
                    }
                    String[] mac = macExtract(app, url);
                    if (mac != null) {
                        String summary = classify(app, mac[0], mac[1], url);
                        String id = saveNote(app, mac[0], mac[1], summary, url);
                        done(cb, id, summary, null);
                        return;
                    }
                }
                // 微信：手机用运营商 IP 抓（成功率最高）；其它平台：交给 VPS 的解析库
                if (!url.contains("mp.weixin.qq.com")) {
                    try {
                        JSONObject r = TaskHub.extractRemote(app, url);
                        String md = r.optString("markdown", "");
                        if (md.length() > 80) {
                            String author = r.optString("author", "");
                            String body = "原文：" + url + "\n\n"
                                    + (author.isEmpty() ? "" : "作者：" + author + "\n\n") + md;
                            String summary = classify(app, r.optString("title", url), body, url);
                            String id = saveNote(app, r.optString("title", url), body, summary, url);
                            done(cb, id, summary, null);
                            return;
                        }
                    } catch (Exception ignored) {
                    }
                }
                String html = fetch(url);
                String finalUrl = url;
                String title = null, body = null, author = null;
                if (url.contains("xhslink") || url.contains("xiaohongshu")) {
                    String[] x = parseXhs(html);
                    title = x[0];
                    body = x[1];
                    author = x[2];
                }
                if (body == null || body.trim().isEmpty()) {
                    title = pick(html, "<meta[^>]+property=\"og:title\"[^>]+content=\"([^\"]*)\"");
                    if (title == null) title = pick(html, "<h1[^>]*>(.*?)</h1>");
                    body = pick(html, "<div[^>]+id=\"js_content\"[^>]*>(.*?)</div>\\s*<script");
                    if (body == null) body = pick(html, "<article[^>]*>(.*?)</article>");
                    if (body == null) body = html;
                    body = strip(body);
                }
                if (author != null && !author.isEmpty()) {
                    body = "作者：" + author + "\n\n" + body;
                }
                StringBuilder imgs = new StringBuilder();
                if (url.contains("mp.weixin")) {
                    Matcher im = Pattern.compile("data-src=\"([^\"]+)\"")
                            .matcher(html);
                    int n = 0;
                    while (im.find() && n < 12) {
                        String src = im.group(1);
                        if (src.startsWith("http")) {
                            imgs.append("![](").append(src).append(")\n");
                            n++;
                        }
                    }
                } else if (url.contains("xhslink") || url.contains("xiaohongshu")) {
                    String[] x = parseXhs(html);
                    if (x.length > 3 && x[3] != null && !x[3].isEmpty()) {
                        for (String src : x[3].split("\\n")) {
                            if (!src.isEmpty()) imgs.append("![](").append(src).append(")\n");
                        }
                    }
                }
                body = "原文：" + finalUrl + "\n\n" + body
                        + (imgs.length() > 0 ? "\n\n![](图片)\n" + imgs.toString() : "");
                if (body.length() > 20000) body = body.substring(0, 20000);
                if (title == null || title.trim().isEmpty()) title = url;

                String summary = classify(app, title, body, url);
                String id = saveNote(app, title.trim(), body, summary, url);
                try {                       // 让 VPS 抓原文（公众号/网页），抖音由 Mac 抓
                    TaskHub.addFetch(app, url, id);
                } catch (Exception ignored) {
                }
                // 手机端也抓一份标题/简介：服务器被风控时仍有内容可读
                final String noteId = id;
                final String link = url;
                LinkFetch.fetch(app, url, (t, d, e) -> {
                    if (e != null || (t.isEmpty() && d.isEmpty())) return;
                    try {
                        AgentDb.get(app).appendNoteText(noteId,
                                "\n\n标题：" + t + "\n简介：" + d);
                    } catch (Exception ignored) {
                    }
                });
                done(cb, id, summary, null);
            } catch (Exception e) {
                done(cb, null, null, e.getMessage());
            }
        }, "share-ingest").start();
    }

    private static void done(Callback cb, String id, String summary, String err) {
        new Handler(Looper.getMainLooper()).post(() -> cb.onDone(id, summary, err));
    }

    private static String fetch(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(12000);
        conn.setReadTimeout(20000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("Accept", "text/html,application/xhtml+xml");
        int code = conn.getResponseCode();
        if (code >= 400) throw new Exception("HTTP " + code);
        StringBuilder sb = new StringBuilder();
        try (InputStream is = conn.getInputStream()) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            String charset = "UTF-8";
            String head = new String(bos.toByteArray(), 0, Math.min(2048, bos.size()), "ISO-8859-1");
            Matcher cm = Pattern.compile("charset=[\"']?([\\w-]+)").matcher(head);
            if (cm.find()) charset = cm.group(1);
            sb.append(new String(bos.toByteArray(), charset));
        } finally {
            conn.disconnect();
        }
        return sb.toString();
    }

    private static String pick(String html, String regex) {
        try {
            Matcher m = Pattern.compile(regex, Pattern.DOTALL | Pattern.CASE_INSENSITIVE).matcher(html);
            if (m.find()) return m.groupCount() >= 1 ? m.group(1) : m.group();
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String strip(String html) {
        String s = html.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ");
        s = s.replaceAll("(?i)<br\\s*/?>", "\n");
        s = s.replaceAll("(?i)</p>", "\n");
        s = s.replaceAll("<[^>]+>", " ");
        s = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'");
        s = s.replaceAll("[ \\t\\x0B\\f\\r]+", " ");
        s = s.replaceAll("\\n{3,}", "\n\n");
        return s.trim();
    }

    /** 让模型给标题/摘要/分类，顺便抽待办。 */
    private static String classify(Context ctx, String title, String body, String url) {
        try {
            String sys = "你帮用户归档一篇文章。只输出 json："
                    + "{\"title\":\"不超过25字的标题\",\"summary\":\"120字以内的摘要，说清是什么、讲了什么\","
                    + "\"tags\":[\"最多3个分类词\"],\"action\":\"读完后该做的一件事，没有就空字符串\"}";
            String user = "标题：" + title + "\n来源：" + url + "\n\n正文：\n" + body;
            LlmClient.tagFeature = "article";
            String out = LlmClient.chatJson(LlmConfig.baseUrl(ctx), LlmConfig.apiKey(ctx),
                    LlmConfig.model(ctx), sys, user);
            String t = out.trim();
            int a = t.indexOf('{'), b = t.lastIndexOf('}');
            if (a >= 0 && b > a) t = t.substring(a, b + 1);
            JSONObject o = new JSONObject(t);
            StringBuilder sb = new StringBuilder(o.optString("summary", ""));
            org.json.JSONArray tags = o.optJSONArray("tags");
            if (tags != null && tags.length() > 0) {
                sb.append("\n分类：");
                for (int i = 0; i < tags.length(); i++) {
                    if (i > 0) sb.append(" · ");
                    sb.append(tags.optString(i));
                }
            }
            String action = o.optString("action", "");
            if (!action.isEmpty()) sb.append("\n下一步：").append(action);
            return sb.toString();
        } catch (Exception e) {
            return "（自动归类失败：" + e.getMessage() + "）";
        }
    }

    /** 让 Mac 上的 extract.py 解析（失败返回 null）。 */
    private static String[] macExtract(Context app, String url) {
        try {
            if (!TaskHub.configured(app)) return null;
            int id = TaskHub.pushTask(app, url, "mac",
                    new JSONObject().put("action", "extract").put("url", url));
            long deadline = System.currentTimeMillis() + 60_000;
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(2000);
                org.json.JSONArray arr = TaskHub.fetchTasks(app);
                if (arr == null) continue;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject t = arr.optJSONObject(i);
                    if (t == null || t.optInt("id") != id) continue;
                    String st = t.optString("status");
                    if ("failed".equals(st)) return null;
                    if (!"done".equals(st)) continue;
                    JSONObject o = new JSONObject(t.optString("result", "{}"));
                    String md = o.optString("markdown", "");
                    if (md.isEmpty()) return null;
                    String author = o.optString("author", "");
                    String body = "原文：" + url + "\n\n"
                            + (author.isEmpty() ? "" : "作者：" + author + "\n\n") + md;
                    return new String[]{o.optString("title", url), body};
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 抖音分享文案里其实就带作者和描述，直接拿来用。 */
    private static String[] douyinFromText(String shared, String url) {
        String text = shared == null ? "" : shared;
        String author = null;
        Matcher am = Pattern.compile("【(.+?) 的作品】").matcher(text);
        if (am.find()) author = am.group(1).trim();
        text = text.replace(url, " ");
        text = text.replaceAll("\\d+(\\.\\d+)?\\s*复制打开抖音[，,]?\\s*看看", " ");
        text = text.replaceAll("复制打开抖音[，,]?\\s*看看", " ");
        text = text.replaceAll("[A-Za-z0-9]{2,}[:：]/\\S*", " ");
        text = text.replaceAll("\\d{1,2}/\\d{1,2}\\s*\\S*", " ");
        text = text.replaceAll("\\s*\\d{1,2}(:\\d{2})?\\s*(am|pm|AM|PM)?\\s*$", " ");
        text = text.replaceAll("\\s*[A-Za-z0-9]{1,3}[:：]\\S*\\s*$", " ");
        text = text.replaceAll("\\s+", " ").trim();
        text = text.replaceAll("^[\\s:：,，.。]+|[\\s:：,，]+$", "");
        if (text.startsWith("【") && text.contains("】")) {
            text = text.substring(text.indexOf("】") + 1).trim();
        }
        String title = text.length() > 30 ? text.substring(0, 30) : text;
        StringBuilder body = new StringBuilder();
        if (author != null) body.append("作者：").append(author).append("\n\n");
        body.append(text.isEmpty() ? "（抖音视频）" : text);
        body.append("\n\n原文：").append(url);
        return new String[]{title.isEmpty() ? "抖音视频" : title, body.toString()};
    }

    /** 小红书：从 window.__INITIAL_STATE__ 里取标题/正文/作者。 */
    private static String[] parseXhs(String html) {
        try {
            Matcher m = Pattern.compile("window\\.__INITIAL_STATE__\\s*=\\s*(\\{.+?\\})\\s*</script>",
                    Pattern.DOTALL).matcher(html);
            if (!m.find()) return new String[]{null, null, null};
            JSONObject o = new JSONObject(m.group(1).replace("undefined", "null"));
            JSONObject note = o.optJSONObject("note");
            JSONObject detail = note == null ? null : note.optJSONObject("noteDetailMap");
            String title = null, desc = null, author = null;
            if (detail != null) {
                java.util.Iterator<String> it = detail.keys();
                if (it.hasNext()) {
                    JSONObject item = detail.optJSONObject(it.next());
                    JSONObject n = item == null ? null : item.optJSONObject("note");
                    if (n != null) {
                        title = n.optString("title", null);
                        desc = n.optString("desc", null);
                        JSONObject u = n.optJSONObject("user");
                        if (u != null) author = u.optString("nickName", null);
                    }
                }
            }
            if (title == null) {
                // 兜底：直接从原始文本里抠
                String raw = m.group(1);
                title = grab(raw, "\"title\":\"(.*?)\"");
                desc = grab(raw, "\"desc\":\"(.*?)\"");
            }
            return new String[]{title, desc, author, imgsOf(m.group(1))};
        } catch (Exception e) {
            return new String[]{null, null, null, null};
        }
    }

    /** 小红书笔记的图片列表（最多 9 张）。 */
    private static String imgsOf(String raw) {
        StringBuilder sb = new StringBuilder();
        try {
            int i = raw.indexOf("\"imageList\":");
            if (i < 0) return "";
            String seg = raw.substring(i, Math.min(raw.length(), i + 40000));
            java.util.Set<String> seen = new java.util.HashSet<>();
            Matcher m = Pattern.compile("\"url\":\"(http[^\"]+)\"").matcher(seg);
            int n = 0;
            while (m.find() && n < 9) {
                String u = m.group(1).replace("\\u002F", "/");
                String key = u.split("!")[0];
                key = key.substring(key.lastIndexOf('/') + 1);
                if (!key.startsWith("1040g")) continue;           // 只要笔记原图
                if (!u.contains("!h5_") && !u.contains("!style_")) continue;
                if (!seen.add(key)) continue;                     // 同图只留一张
                sb.append(u).append("\n");
                n++;
            }
        } catch (Exception ignored) {
        }
        return sb.toString();
    }

    private static String grab(String src, String regex) {
        try {
            Matcher m = Pattern.compile(regex, Pattern.DOTALL).matcher(src);
            if (m.find()) return m.group(1);
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String saveNote(Context app, String title, String body, String summary, String url) {
        long now = System.currentTimeMillis();
        String id = "share_" + now;
        AgentDb db = AgentDb.get(app);
        db.upsertNote(id, now, "", title + "\n\n" + body, summary, "", "article", true);
        // 同步到中转站，Mac 侧会落进 KB/inbox
        EventLogger log = EventLogger.get(app);
        try {
            if (!TaskHub.auto(app)) {
                log.log("SHARE", "自动同步已关闭，跳过上传");
            } else if (!TaskHub.configured(app)) {
                log.log("SHARE", "中转站未配置，跳过上传");
            } else {
                int n = TaskHub.push(app, title + "\n\n" + body, "article",
                        new JSONObject().put("note_id", id).put("summary", summary)
                                .put("engine", "article").put("url", url == null ? "" : url));
                log.log("HUB", "文章已同步 #" + n + "：" + title);
            }
        } catch (Exception e) {
            log.log("HUB", "文章同步失败：" + e.getMessage());
        }
        return id;
    }
}
