package com.example.helloworld;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 极简 OpenAI 兼容客户端（DeepSeek 默认），只要 chat/completions。
 * 无第三方依赖：HttpURLConnection + org.json。
 *
 * 两种模式：
 * - chat()       一次性返回，用于抽取这类"要一个 JSON 结果"的调用；
 * - chatStream() 边下边回，用于生成整页 HTML —— 能让用户看到模型正在吐什么。
 */
public class LlmClient {
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 120_000;

    /** 流式增量回调；在调用线程（后台线程）上执行，不要直接碰 UI。 */
    public interface DeltaSink {
        /**
         * @param delta    本次新增的文本
         * @param reasoning true = 模型的思考过程（reasoning_content），false = 正文
         */
        void onDelta(String delta, boolean reasoning);
    }

    /** 返回 assistant 的 content 文本（JSON mode，默认限制）。 */
    public static String chatJson(String baseUrl, String apiKey, String model,
                                  String system, String user) throws IOException {
        return chat(baseUrl, apiKey, model, system, user, 0, READ_TIMEOUT_MS, true);
    }

    /**
     * 一次性返回 assistant 的 content 文本。
     *
     * @param maxTokens     0 = 不传 max_tokens（服务端默认）
     * @param readTimeoutMs 读超时；生成整页 HTML 时需要更久
     * @param jsonMode      true 时要求 response_format=json_object；生成 HTML 用 false（省 token、不怕转义）
     */
    /** 当前调用的标签（谁在用），由调用方在发起前设置，用于用量统计。 */
    public static volatile String tagFeature = "";
    public static volatile String tagProject = "";
    private static volatile android.content.Context app;

    public static void init(android.content.Context c) {
        app = c.getApplicationContext();
    }

    /** 从响应里读 usage 并异步上报中转站。 */
    private static void reportUsage(String model, String resp) {
        try {
            if (app == null) return;
            org.json.JSONObject root = new org.json.JSONObject(resp);
            org.json.JSONObject u = root.optJSONObject("usage");
            if (u == null) return;
            final int pt = u.optInt("prompt_tokens", 0);
            final int ct = u.optInt("completion_tokens", 0);
            final int tt = u.optInt("total_tokens", 0);
            if (tt <= 0) return;
            final String f = tagFeature, pr = tagProject;
            new Thread(() -> TaskHub.reportUsage(app, "phone", f, pr, model, pt, ct, tt)).start();
        } catch (Exception ignored) {
        }
    }

    public static String chat(String baseUrl, String apiKey, String model,
                              String system, String user,
                              int maxTokens, int readTimeoutMs, boolean jsonMode) throws IOException {
        HttpURLConnection conn = openChat(baseUrl, apiKey, model, system, user,
                maxTokens, readTimeoutMs, jsonMode, false, true);
        int code = conn.getResponseCode();
        String resp = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        if (code != 200) throw new IOException("HTTP " + code + ": " + shorten(resp, 300));

        try {
            JSONObject root = new JSONObject(resp);
            JSONArray choices = root.optJSONArray("choices");
            if (choices == null || choices.length() == 0) throw new IOException("响应无 choices");
            JSONObject message = choices.getJSONObject(0).optJSONObject("message");
            if (message == null) throw new IOException("响应无 message");
            reportUsage(model, resp);
            return message.optString("content", "");
        } catch (org.json.JSONException e) {
            throw new IOException("解析响应失败: " + e.getMessage());
        }
    }

    /**
     * 流式返回 assistant 的 content；每个增量同步交给 sink。
     * 返回完整拼接后的 content（用于落库/校验）。
     */
    public static String chatStream(String baseUrl, String apiKey, String model,
                                    String system, String user,
                                    int maxTokens, int readTimeoutMs,
                                    boolean jsonMode, boolean think, DeltaSink sink) throws IOException {
        HttpURLConnection conn = openChat(baseUrl, apiKey, model, system, user,
                maxTokens, readTimeoutMs, jsonMode, true, think);
        int code = conn.getResponseCode();
        if (code != 200) {
            String resp = readAll(conn.getErrorStream());
            conn.disconnect();
            throw new IOException("HTTP " + code + ": " + shorten(resp, 300));
        }

        StringBuilder acc = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) continue;      // 空行、:keep-alive 之类直接跳过
                String data = line.substring(5).trim();
                if (data.isEmpty()) continue;
                if ("[DONE]".equals(data)) break;

                JSONObject obj;
                try {
                    obj = new JSONObject(data);
                } catch (Exception e) {
                    continue;                                  // 半包/脏行：跳过而不是整段失败
                }
                if (obj.has("error")) {
                    throw new IOException("接口返回错误: " + obj.optString("error"));
                }
                JSONArray choices = obj.optJSONArray("choices");
                if (choices == null || choices.length() == 0) continue;
                JSONObject choice = choices.optJSONObject(0);
                if (choice == null) continue;
                JSONObject delta = choice.optJSONObject("delta");
                if (delta == null) continue;

                // 注意：字段存在但值是 null 时，optString 会返回字符串 "null"，必须自己判空
                String reasoning = str(delta, "reasoning_content");
                if (!reasoning.isEmpty() && sink != null) sink.onDelta(reasoning, true);
                String content = str(delta, "content");
                if (!content.isEmpty()) {
                    acc.append(content);
                    if (sink != null) sink.onDelta(content, false);
                }
                JSONObject usage = obj.optJSONObject("usage");
                if (usage != null) {
                    JSONObject det = usage.optJSONObject("completion_tokens_details");
                    int rt = det == null ? 0 : det.optInt("reasoning_tokens", 0);
                    android.util.Log.i("LlmClient", "usage prompt=" + usage.optInt("prompt_tokens")
                            + " completion=" + usage.optInt("completion_tokens")
                            + " reasoning=" + rt);
                }
            }
        } finally {
            conn.disconnect();
        }
        if (acc.length() == 0) {
            throw new IOException(think
                    ? "模型把 token 预算都花在思考上、没写出正文（可以关掉「先思考再写」再试）"
                    : "模型没有返回内容（可能被中断）");
        }
        return acc.toString();
    }

    /** 轻量连通性测试：让模型回一个词。 */
    public static String ping(String baseUrl, String apiKey, String model) throws IOException {
        String out = chatJson(baseUrl, apiKey, model,
                "你是连通性测试助手。只输出 json：{\"ok\":true}",
                "ping，只输出 json");
        return out.trim();
    }

    /** 把本地图片 Uri 等比缩放到最大边 1280px 并编码为 data:image/jpeg;base64,...。 */
    public static String encodeImageDataUrl(android.content.Context ctx, android.net.Uri uri) throws IOException {
        if (ctx == null || uri == null) throw new IOException("图片为空");
        android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
            if (is == null) throw new IOException("无法打开图片");
            android.graphics.BitmapFactory.decodeStream(is, null, bounds);
        }
        int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
        int sample = 1;
        while (maxDim / sample > 1280) sample *= 2;
        android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
        opts.inSampleSize = sample;
        android.graphics.Bitmap bm;
        try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
            bm = android.graphics.BitmapFactory.decodeStream(is, null, opts);
        }
        if (bm == null) throw new IOException("图片解码失败");
        int w = bm.getWidth(), h = bm.getHeight();
        if (Math.max(w, h) > 1280) {
            float scale = 1280f / Math.max(w, h);
            android.graphics.Bitmap scaled = android.graphics.Bitmap.createScaledBitmap(
                    bm, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
            if (scaled != bm) bm.recycle();
            bm = scaled;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, bos);
        bm.recycle();
        String b64 = android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
        return "data:image/jpeg;base64," + b64;
    }

    /** 多模态 Vision 对话（OpenAI 兼容格式：text + image_url）。 */
    public static String chatVision(String baseUrl, String apiKey, String model,
                                    String system, String text, String imageDataUrl) throws IOException {
        String base = baseUrl == null ? "" : baseUrl.trim();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.isEmpty()) throw new IOException("base URL 为空");

        JSONObject body = new JSONObject();
        try {
            body.put("model", model);
            body.put("temperature", 0.2);
            JSONArray messages = new JSONArray();
            if (system != null && !system.isEmpty()) {
                messages.put(new JSONObject().put("role", "system").put("content", system));
            }
            JSONArray content = new JSONArray();
            content.put(new JSONObject().put("type", "text").put("text", text == null ? "" : text));
            content.put(new JSONObject().put("type", "image_url")
                    .put("image_url", new JSONObject().put("url", imageDataUrl)));
            messages.put(new JSONObject().put("role", "user").put("content", content));
            body.put("messages", messages);
        } catch (Exception e) {
            throw new IOException("构造 Vision 请求失败: " + e.getMessage());
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/chat/completions").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Authorization", "Bearer " + (apiKey == null ? "" : apiKey));
        try (OutputStream out = conn.getOutputStream()) {
            out.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String resp = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        if (code != 200) throw new IOException("HTTP " + code + ": " + shorten(resp, 300));
        try {
            JSONObject root = new JSONObject(resp);
            JSONArray choices = root.optJSONArray("choices");
            if (choices == null || choices.length() == 0) throw new IOException("响应无 choices");
            JSONObject message = choices.getJSONObject(0).optJSONObject("message");
            if (message == null) throw new IOException("响应无 message");
            reportUsage(model, resp);
            return message.optString("content", "");
        } catch (org.json.JSONException e) {
            throw new IOException("解析响应失败: " + e.getMessage());
        }
    }

    // ---------------- 内部 ----------------

    private static HttpURLConnection openChat(String baseUrl, String apiKey, String model,
                                              String system, String user, int maxTokens,
                                              int readTimeoutMs, boolean jsonMode,
                                              boolean stream, boolean think) throws IOException {
        String base = baseUrl == null ? "" : baseUrl.trim();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.isEmpty()) throw new IOException("base URL 为空");

        JSONObject body = new JSONObject();
        try {
            body.put("model", model);
            body.put("temperature", 0);
            body.put("stream", stream);
            // DeepSeek / OpenAI 都支持 JSON mode；prompt 里必须出现 "json" 字样
            if (jsonMode) body.put("response_format", new JSONObject().put("type", "json_object"));
            if (maxTokens > 0) body.put("max_tokens", maxTokens);
            // deepseek-flash 默认会先"思考"（reasoning_content），思考 token 也占 max_tokens。
            // 关掉可以明显更快更省，长输出时也不容易把预算全烧在思考上。
            if (!think) body.put("thinking", new JSONObject().put("type", "disabled"));
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", system));
            messages.put(new JSONObject().put("role", "user").put("content", user));
            body.put("messages", messages);
        } catch (Exception e) {
            throw new IOException("构造请求失败: " + e.getMessage());
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/chat/completions").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(readTimeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if (stream) conn.setRequestProperty("Accept", "text/event-stream");
        conn.setRequestProperty("Authorization", "Bearer " + (apiKey == null ? "" : apiKey));

        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }
        return conn;
    }

    private static String str(JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        return String.valueOf(v);
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream is = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
