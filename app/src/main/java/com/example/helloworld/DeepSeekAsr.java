package com.example.helloworld;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * DeepSeek 云端 ASR（https://api.deepseek.com/v1/tools/asr），用同一个 API key。
 *
 * 这是目前唯一的主引擎；超过接口限制（约 120 秒 / 8 MB）会自动切片再拼接。
 * 价格约 ¥0.39/小时（限时 5 折），只上传音频，不经过任何自建服务器。
 */
public class DeepSeekAsr {
    private static final String TAG = "DeepSeekAsr";
    private static final int SAMPLE_RATE = 16000;
    private static final int BYTES_PER_SEC = SAMPLE_RATE * 2;
    /** 接口限制 120s/8MB，留余量按 90 秒切。 */
    private static final int CHUNK_SECONDS = 90;
    private static final long MAX_BYTES = 7L * 1024 * 1024;

    public static boolean isConfigured(Context c) {
        return LlmConfig.configured(c);
    }

    public static AsrClient.Result transcribe(Context c, File wav) throws Exception {
        long started = System.currentTimeMillis();
        short[] samples = readSamples(wav);
        if (samples.length == 0) throw new IOException("录音为空");

        int chunkSamples = CHUNK_SECONDS * SAMPLE_RATE;
        int chunks = (samples.length + chunkSamples - 1) / chunkSamples;
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < chunks; i++) {
            int from = i * chunkSamples;
            int len = Math.min(chunkSamples, samples.length - from);
            File part = File.createTempFile("asr_", ".wav", c.getCacheDir());
            try {
                writeWav(part, samples, from, len);
                String text = post(part, LlmConfig.apiKey(c), LlmConfig.baseUrl(c));
                if (!text.isEmpty()) {
                    if (all.length() > 0) all.append(' ');
                    all.append(text);
                }
            } finally {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
        }

        AsrClient.Result out = new AsrClient.Result();
        out.text = all.toString().trim();
        out.language = "";
        out.duration = samples.length / (double) SAMPLE_RATE;
        out.elapsedMs = System.currentTimeMillis() - started;
        out.model = "deepseek-asr(云端)";
        if (!out.text.isEmpty()) {
            out.segments.add(new AsrClient.Segment(0, out.duration, out.text));
        }
        return out;
    }

    private static String post(File wav, String apiKey, String baseUrl) throws IOException {
        String base = baseUrl == null ? "" : baseUrl.trim();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String boundary = "----AudioAgent" + UUID.randomUUID().toString().replace("-", "");
        byte[] head = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + wav.getName() + "\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        long total = head.length + wav.length() + tail.length;

        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/v1/tools/asr").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(180_000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        conn.setRequestProperty("Authorization", "Bearer " + (apiKey == null ? "" : apiKey));
        conn.setFixedLengthStreamingMode(total);

        try (OutputStream out = conn.getOutputStream()) {
            out.write(head);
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
        if (code != 200) throw new IOException("DeepSeek ASR HTTP " + code + ": " + shorten(body));
        try {
            JSONObject o = new JSONObject(body);
            return o.optString("text", "").trim();
        } catch (Exception e) {
            throw new IOException("解析 ASR 响应失败: " + shorten(body));
        }
    }

    private static short[] readSamples(File wav) throws IOException {
        byte[] all;
        try (FileInputStream in = new FileInputStream(wav)) {
            long len = wav.length();
            if (len <= 44 || len > MAX_BYTES * 4) throw new IOException("WAV 大小异常: " + len);
            all = new byte[(int) len];
            int off = 0;
            while (off < all.length) {
                int n = in.read(all, off, all.length - off);
                if (n < 0) break;
                off += n;
            }
        }
        int dataOffset = -1;
        int dataLen = 0;
        for (int i = 12; i + 8 <= all.length; ) {
            String id = new String(all, i, 4, "US-ASCII");
            int size = ByteBuffer.wrap(all, i + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if ("data".equals(id)) {
                dataOffset = i + 8;
                dataLen = Math.min(size, all.length - dataOffset);
                break;
            }
            i += 8 + size + (size & 1);
        }
        if (dataOffset < 0) {
            dataOffset = 44;
            dataLen = all.length - 44;
        }
        short[] out = new short[dataLen / 2];
        ByteBuffer.wrap(all, dataOffset, dataLen).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out);
        return out;
    }

    private static void writeWav(File file, short[] samples, int from, int len) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            int dataBytes = len * 2;
            ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes(StandardCharsets.US_ASCII));
            h.putInt(36 + dataBytes);
            h.put("WAVE".getBytes(StandardCharsets.US_ASCII));
            h.put("fmt ".getBytes(StandardCharsets.US_ASCII));
            h.putInt(16);
            h.putShort((short) 1);
            h.putShort((short) 1);
            h.putInt(SAMPLE_RATE);
            h.putInt(BYTES_PER_SEC);
            h.putShort((short) 2);
            h.putShort((short) 16);
            h.put("data".getBytes(StandardCharsets.US_ASCII));
            h.putInt(dataBytes);
            out.write(h.array());
            ByteBuffer pcm = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN);
            int i = 0;
            while (i < len) {
                pcm.clear();
                int n = Math.min(len - i, 4096);
                for (int k = 0; k < n; k++) pcm.putShort(samples[from + i + k]);
                out.write(pcm.array(), 0, n * 2);
                i += n;
            }
        }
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

    private static String shorten(String s) {
        if (s == null) return "";
        return s.length() <= 300 ? s : s.substring(0, 300) + "…";
    }
}
