package com.example.helloworld;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 调用本地转录服务的最小客户端（无第三方依赖，HttpURLConnection + org.json）。
 *
 * 契约见 server/README.md：
 *   GET  /api/v1/health                      -> {"ok":true,...}
 *   POST /api/v1/transcribe?language=zh      -> {"text":..., "segments":[...], ...}
 * 请求头：X-AudioAgent-Token
 */
public class AsrClient {
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10 * 60 * 1000;

    public static class Segment {
        public final double start;
        public final double end;
        public final String text;

        Segment(double start, double end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }

    public static class Result {
        public String text = "";
        public String language = "";
        public double duration = 0;
        public long elapsedMs = 0;
        public String model = "";
        public final List<Segment> segments = new ArrayList<>();

        public String toJson() {
            try {
                JSONObject root = new JSONObject();
                root.put("text", text);
                root.put("language", language);
                root.put("duration", duration);
                root.put("elapsed_ms", elapsedMs);
                root.put("model", model);
                JSONArray arr = new JSONArray();
                for (Segment s : segments) {
                    JSONObject o = new JSONObject();
                    o.put("start", s.start);
                    o.put("end", s.end);
                    o.put("text", s.text);
                    arr.put(o);
                }
                root.put("segments", arr);
                return root.toString(2);
            } catch (Exception e) {
                return "{\"text\":\"\"}";
            }
        }
    }

    /** 连通性测试；失败抛异常，成功返回服务端描述。 */
    public static String health(String baseUrl, String token) throws IOException {
        HttpURLConnection conn = open(baseUrl, token, "/api/v1/health", "GET");
        try {
            int code = conn.getResponseCode();
            String body = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code != 200) throw new IOException("HTTP " + code + ": " + body);
            JSONObject o = new JSONObject(body);
            return "ok · " + o.optString("engine") + " · " + o.optString("model");
        } catch (org.json.JSONException e) {
            throw new IOException("返回不是 JSON: " + e.getMessage());
        } finally {
            conn.disconnect();
        }
    }

    /** 上传 wav 并转录。阻塞调用，必须在后台线程执行。 */
    public static Result transcribe(File wav, String baseUrl, String token, String language)
            throws IOException {
        String lang = language == null || language.isEmpty() ? "zh" : language;
        String path = "/api/v1/transcribe?language=" + URLEncoder.encode(lang, "UTF-8");
        String boundary = "----AudioAgent" + UUID.randomUUID().toString().replace("-", "");
        byte[] headLang = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"language\"\r\n\r\n" + lang + "\r\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] headFile = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + wav.getName() + "\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        long total = headLang.length + headFile.length + wav.length() + tail.length;

        HttpURLConnection conn = open(baseUrl, token, path, "POST");
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        conn.setDoOutput(true);
        // 必须带 Content-Length：服务端按它读 body（chunked 不支持）
        conn.setFixedLengthStreamingMode(total);

        try (OutputStream out = conn.getOutputStream()) {
            out.write(headLang);
            out.write(headFile);
            try (FileInputStream in = new FileInputStream(wav)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            out.write(tail);
        }

        int code = conn.getResponseCode();
        String body = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        if (code != 200) throw new IOException("HTTP " + code + ": " + body);

        try {
            JSONObject o = new JSONObject(body);
            Result r = new Result();
            r.text = o.optString("text", "");
            r.language = o.optString("language", "");
            r.duration = o.optDouble("duration", 0);
            r.elapsedMs = o.optLong("elapsed_ms", 0);
            r.model = o.optString("model", "");
            JSONArray segs = o.optJSONArray("segments");
            if (segs != null) {
                for (int i = 0; i < segs.length(); i++) {
                    JSONObject s = segs.getJSONObject(i);
                    r.segments.add(new Segment(s.optDouble("start", 0), s.optDouble("end", 0),
                            s.optString("text", "")));
                }
            }
            return r;
        } catch (org.json.JSONException e) {
            throw new IOException("解析响应失败: " + e.getMessage());
        }
    }

    private static HttpURLConnection open(String baseUrl, String token, String path, String method)
            throws IOException {
        String base = baseUrl == null ? "" : baseUrl.trim();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            throw new IOException("服务地址需要以 http:// 开头：" + base);
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(base + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("X-AudioAgent-Token", token == null ? "" : token);
        return conn;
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
}
