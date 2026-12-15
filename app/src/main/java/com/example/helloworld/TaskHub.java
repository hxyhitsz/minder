package com.example.helloworld;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 任务中转站客户端：把手机上的内容推到 VPS，家里的 Mac 定时拉取。
 * 服务器只做暂存，不执行任何东西。
 */
public class TaskHub {
    private static final String PREFS = "audio_agent_options";
    private static final String KEY_URL = "taskhub_url";
    private static final String KEY_TOKEN = "taskhub_token";
    private static final String KEY_AUTO = "taskhub_auto";

    public static void save(Context c, String url, String token) {
        get(c).edit().putString(KEY_URL, url == null ? "" : url.trim())
                .putString(KEY_TOKEN, token == null ? "" : token.trim()).apply();
    }

    public static String url(Context c) {
        String v = get(c).getString(KEY_URL, "");
        return v == null ? "" : v.trim();
    }

    public static String token(Context c) {
        String v = get(c).getString(KEY_TOKEN, "");
        return v == null ? "" : v.trim();
    }

    public static boolean auto(Context c) {
        return get(c).getBoolean(KEY_AUTO, true);
    }

    public static void setAuto(Context c, boolean on) {
        get(c).edit().putBoolean(KEY_AUTO, on).apply();
    }

    public static boolean configured(Context c) {
        return !url(c).isEmpty() && !token(c).isEmpty();
    }

    private static SharedPreferences get(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 完整读完字节流后再统一按 UTF-8 解码，避免多字节中文在缓冲区边界被截断乱码。 */
    static String readUtf8(InputStream is) throws IOException {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 上报一次 token 用量（失败静默）。 */
    public static void reportUsage(Context c, String source, String feature, String project,
                                   String model, int prompt, int completion, int total) {
        try {
            String base = url(c);
            if (base.isEmpty()) return;
            if (!base.startsWith("http")) base = "http://" + base;
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            JSONObject body = new JSONObject()
                    .put("source", source).put("feature", feature == null ? "" : feature)
                    .put("project", project == null ? "" : project)
                    .put("model", model == null ? "" : model)
                    .put("prompt", prompt).put("completion", completion).put("total", total);
            HttpURLConnection conn = (HttpURLConnection) new URL(base + "/usage").openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("X-Token", token(c));
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            conn.getResponseCode();
            conn.disconnect();
        } catch (Exception ignored) {
        }
    }

    /** 上传持仓。 */
    public static void pushHoldings(Context c, String json) throws Exception {
        String base = url(c);
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!base.startsWith("http")) base = "http://" + base;
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/holdings").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("X-Token", token(c));
        try (OutputStream os = conn.getOutputStream()) {
            os.write(new JSONObject().put("text", json).toString().getBytes(StandardCharsets.UTF_8));
        }
        conn.getResponseCode();
        conn.disconnect();
    }

    /** 虚拟买入。 */
    public static JSONObject fetchVirtual(Context c) throws Exception {
        return getJson(c, "/virtual");
    }

    /** 面试进度快照：推给中转站，Mac 端同步到知识库。 */
    public static void pushInterviewProgress(Context c, String json) throws Exception {
        postJson(c, "/interview/progress", json);
    }

    public static JSONObject fetchInterviewProgress(Context c) throws Exception {
        return getJson(c, "/interview/progress");
    }

    /** 收藏快照（Mac 端权威，手机拉取合并）。 */
    public static JSONObject fetchBookmarks(Context c) throws Exception {
        return getJson(c, "/bookmarks");
    }

    /** 手机端收藏快照，推给 VPS 供 Mac 合并。 */
    public static void pushBookmarksMine(Context c, String json) throws Exception {
        postJson(c, "/bookmarks/mine", json);
    }

    /** 题库快照（Mac 端权威题库，手机前台拉取合并）。 */
    public static JSONObject fetchProblems(Context c) throws Exception {
        return getJson(c, "/problems");
    }

    public static void pushVirtual(Context c, String json) throws Exception {
        postJson(c, "/virtual", json);
    }

    /** 读自选列表。 */
    public static JSONObject fetchWatchlist(Context c) throws Exception {
        return getJson(c, "/watchlist");
    }

    public static void pushWatchlist(Context c, String json) throws Exception {
        postJson(c, "/watchlist", json);
    }

    private static JSONObject getJson(Context c, String path) throws Exception {
        String base = url(c);
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!base.startsWith("http")) base = "http://" + base;
        HttpURLConnection conn = (HttpURLConnection) new URL(base + path).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("X-Token", token(c));
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code);
        return new JSONObject(resp);
    }

    private static void postJson(Context c, String path, String text) throws Exception {
        String base = url(c);
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!base.startsWith("http")) base = "http://" + base;
        HttpURLConnection conn = (HttpURLConnection) new URL(base + path).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("X-Token", token(c));
        try (OutputStream os = conn.getOutputStream()) {
            os.write(new JSONObject().put("text", text).toString().getBytes(StandardCharsets.UTF_8));
        }
        conn.getResponseCode();
        conn.disconnect();
    }

    /** 推送一条提醒。 */
    public static void pushAlert(Context c, String text) throws Exception {
        postJson(c, "/alerts", text);
    }

    /** 盯盘提醒。 */
    public static JSONObject fetchAlerts(Context c) throws Exception {
        return getJson(c, "/alerts");
    }

    public static void ackAlerts(Context c, long upto) throws Exception {
        String base = url(c);
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!base.startsWith("http")) base = "http://" + base;
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/alerts/ack").openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(6000);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("X-Token", token(c));
        try (OutputStream os = conn.getOutputStream()) {
            os.write(new JSONObject().put("upto", upto).toString().getBytes(StandardCharsets.UTF_8));
        }
        conn.getResponseCode();
        conn.disconnect();
    }

    /** 把「为什么存」和标签同步到中转站，Mac 端写进知识库笔记。 */
    public static void captureNote(Context c, String noteId, String why, String tags) throws Exception {
        org.json.JSONObject body = new org.json.JSONObject()
                .put("note_id", noteId == null ? "" : noteId)
                .put("why", why == null ? "" : why)
                .put("tags", tags == null ? "" : tags);
        postJson(c, "/capture_note", body.toString());
    }

    /** 就某条收藏提问（由 Mac 端回答）。 */
    public static int askAdd(Context c, String noteId, String question) throws Exception {
        org.json.JSONObject body = new org.json.JSONObject()
                .put("note_id", noteId == null ? "" : noteId)
                .put("question", question == null ? "" : question);
        postJson(c, "/ask_add", body.toString());
        return 0;
    }

    public static org.json.JSONArray askList(Context c, String noteId) throws Exception {
        return getJson(c, "/ask_get?note_id=" + android.net.Uri.encode(noteId)).optJSONArray("jobs");
    }

    /** 让 VPS 抓取原文。 */
    public static void addFetch(Context c, String url, String noteId) throws Exception {
        org.json.JSONObject body = new org.json.JSONObject()
                .put("url", url == null ? "" : url)
                .put("note_id", noteId == null ? "" : noteId);
        postJson(c, "/fetch_add", body.toString());
    }

    /** 一句话投资建议。 */
    public static JSONObject fetchAdvice(Context c) throws Exception {
        return getJson(c, "/advice");
    }

    public static void pushAdvice(Context c, String text) throws Exception {
        postJson(c, "/advice", text);
    }

    /** 读投资策略。 */
    public static JSONObject fetchStrategy(Context c) throws Exception {
        return getJson(c, "/strategy");
    }

    public static void pushStrategy(Context c, String text) throws Exception {
        postJson(c, "/strategy", text);
    }

    public static void pushReview(Context c, String text) throws Exception {
        postJson(c, "/review", text);
    }

    /** 读最新复盘。 */
    public static JSONObject fetchReview(Context c) throws Exception {
        return getJson(c, "/review");
    }

    /** 读技能包（投资顾问 skill）。 */
    public static JSONObject fetchSkill(Context c) throws Exception {
        return getJson(c, "/skill");
    }

    /** 让 VPS 立刻重抓一次行情（改完自选后调用）。 */
    public static void refreshMarket(Context c) throws Exception {
        String base = url(c);
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!base.startsWith("http")) base = "http://" + base;
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/market/refresh").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        conn.setRequestProperty("X-Token", token(c));
        try (OutputStream os = conn.getOutputStream()) {
            os.write("{}".getBytes(StandardCharsets.UTF_8));
        }
        conn.getResponseCode();
        conn.disconnect();
    }

    /** 读持仓。 */
    public static JSONObject fetchHoldings(Context c) throws Exception {
        String base = url(c);
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!base.startsWith("http")) base = "http://" + base;
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/holdings").openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("X-Token", token(c));
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code);
        return new JSONObject(resp);
    }

    /** 读行情快照（VPS 每 30 分钟更新）。 */
    public static JSONObject fetchMarket(Context c) throws Exception {
        String base = url(c);
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/market").openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("X-Token", token(c));
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code);
        return new JSONObject(resp);
    }

    /** 让服务器用成熟库解析链接，返回 {title,author,markdown,images,error}。 */
    public static JSONObject extractRemote(Context c, String url) throws Exception {
        String base = url(c);
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/extract").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(90000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("X-Token", token(c));
        try (OutputStream os = conn.getOutputStream()) {
            os.write(new JSONObject().put("url", url).toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code);
        return new JSONObject(resp);
    }

    /** 推变更 ops 给 Mac。 */
    public static void pushTodoOps(Context c, org.json.JSONArray ops) throws Exception {
        String base = url(c);
        if (base.isEmpty()) return;
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        JSONObject body = new JSONObject().put("ops", ops);
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/todos/ops").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("X-Token", token(c));
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        conn.getResponseCode();
        conn.disconnect();
    }

    /** 拉 Mac 合并后的 todo 文档。 */
    public static JSONObject fetchTodoDoc(Context c, String hash) throws Exception {
        String base = url(c);
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String q = (hash == null || hash.isEmpty()) ? "" : "?hash=" + hash;
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/todos/doc" + q).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("X-Token", token(c));
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code);
        return new JSONObject(resp);
    }

    /** 拉个人上下文包（Mac 定时上传）。返回 {ts, text}。 */
    public static JSONObject fetchBundle(Context c, String knownHash) throws Exception {
        String base = url(c);
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String q = (knownHash == null || knownHash.isEmpty()) ? "" : "?hash=" + knownHash;
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/context" + q).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("X-Token", token(c));
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code);
        return new JSONObject(resp);
    }

    /** 取用量汇总。 */
    public static JSONObject fetchUsage(Context c, int days) throws Exception {
        String base = url(c);
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/usage?days=" + days).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("X-Token", token(c));
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code);
        return new JSONObject(resp);
    }

    /** 取在线 agent 列表。 */
    public static org.json.JSONArray fetchAgents(Context c) throws Exception {
        String base = url(c);
        if (base.isEmpty()) throw new Exception("还没配置中转站地址");
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/agents").openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("X-Token", token(c));
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code);
        return new JSONObject(resp).optJSONArray("agents");
    }

    /** 取最近的 agent 任务（含状态与结果）。 */
    public static org.json.JSONArray fetchTasks(Context c) throws Exception {
        String base = url(c);
        if (base.isEmpty()) throw new Exception("还没配置中转站地址");
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/tasks?after=0").openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("X-Token", token(c));
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code);
        return new JSONObject(resp).optJSONArray("tasks");
    }

    /** 派一条任务给某个 agent（@mac 之类）；返回任务 id。 */
    public static int pushTask(Context c, String text, String assignee) throws Exception {
        return pushTask(c, text, assignee, null);
    }

    public static int pushTask(Context c, String text, String assignee, JSONObject meta) throws Exception {
        String base = url(c);
        if (base.isEmpty()) throw new Exception("还没配置中转站地址");
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        JSONObject body = new JSONObject()
                .put("text", text)
                .put("assignee", assignee)
                .put("source", "phone");
        if (meta != null) body.put("meta", meta);
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/tasks").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(15000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("X-Token", token(c));
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code + " " + resp);
        return new JSONObject(resp).optInt("id", -1);
    }

    /** 推一条内容；返回服务器给的 id，失败抛异常。 */
    public static int push(Context c, String text, String kind, JSONObject meta) throws Exception {
        String base = url(c);
        if (base.isEmpty()) throw new Exception("还没配置中转站地址");
        if (!base.startsWith("http")) base = "http://" + base;
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);

        JSONObject body = new JSONObject()
                .put("text", text)
                .put("kind", kind == null ? "note" : kind)
                .put("source", "phone");
        if (meta != null) body.put("meta", meta);

        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/push").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(15000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("X-Token", token(c));
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String resp;
        try (InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
            resp = readUtf8(is);
        } finally {
            conn.disconnect();
        }
        if (code != 200) throw new Exception("HTTP " + code + " " + resp);
        return new JSONObject(resp).optInt("id", -1);
    }
}
