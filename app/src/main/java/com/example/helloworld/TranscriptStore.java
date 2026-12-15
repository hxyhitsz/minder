package com.example.helloworld;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 录音目录的读写约定：每段录音旁边放同名 .txt（纯文本）和 .json（带时间戳分段）。 */
public class TranscriptStore {

    /** 新录音写到 App 内部存储：不会被系统清理工具扫到。 */
    public static File recordingsDir(Context c) {
        File dir = new File(c.getFilesDir(), "recordings");
        if (!dir.exists() && !dir.mkdirs()) {
            EventLogger.get(c).log("ASR", "创建内部录音目录失败: " + dir);
        }
        return dir;
    }

    /** 早期录音所在的外部目录（只读兼容）。 */
    public static File legacyDir(Context c) {
        File ext = c.getExternalFilesDir(null);
        return ext == null ? null : new File(ext, "recordings");
    }

    /** 按文件名找录音：先内部，再兼容旧的外部目录。 */
    public static File find(Context c, String name) {
        if (name == null || name.isEmpty()) return null;
        File f = new File(recordingsDir(c), name);
        if (f.exists()) return f;
        File legacy = legacyDir(c);
        if (legacy != null) {
            File l = new File(legacy, name);
            if (l.exists()) return l;
        }
        return f;   // 不存在也返回内部路径，调用方判断 exists 给提示
    }

    public static File txtFor(File wav) {
        return new File(wav.getParentFile(), baseName(wav) + ".txt");
    }

    public static File jsonFor(File wav) {
        return new File(wav.getParentFile(), baseName(wav) + ".json");
    }

    private static String baseName(File wav) {
        String n = wav.getName();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    public static void save(File wav, AsrClient.Result r) throws IOException {
        try (FileOutputStream out = new FileOutputStream(txtFor(wav))) {
            out.write((r.text + "\n").getBytes(StandardCharsets.UTF_8));
        }
        try (FileOutputStream out = new FileOutputStream(jsonFor(wav))) {
            out.write(r.toJson().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 删除录音及其转录文件。 */
    public static void delete(File wav) {
        try {
            if (wav != null && wav.exists()) wav.delete();
            File t = txtFor(wav);
            if (t.exists()) t.delete();
            File j = jsonFor(wav);
            if (j.exists()) j.delete();
        } catch (Exception ignored) {
        }
    }

    public static String readText(File wav) {
        File txt = txtFor(wav);
        if (!txt.exists()) return "";
        // 注意：minSdk 24，不能用 java.nio.file.Files（API 26+）
        try (java.io.FileInputStream in = new java.io.FileInputStream(txt)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8").trim();
        } catch (Exception e) {
            return "";
        }
    }

    public static class Recording {
        public final File wav;
        public final long size;
        public final long modified;

        Recording(File wav) {
            this.wav = wav;
            this.size = wav.length();
            this.modified = wav.lastModified();
        }

        public boolean hasTranscript() {
            File txt = txtFor(wav);
            return txt.exists() && txt.length() > 0;
        }

        public String transcript() {
            return readText(wav);
        }

        /** 录音时长（16 kHz / 16 bit / mono = 32000 字节/秒，去掉 44 字节头）。 */
        public int durationSec() {
            return (int) Math.max(0, (size - 44) / 32000);
        }

        public String label() {
            String status = hasTranscript() ? "已转录" : "未转录";
            return wav.getName() + "  ·  " + durationSec() + " 秒  ·  " + status;
        }
    }

    /** 最近的录音在前。 */
    public static List<Recording> list(Context c) {
        List<Recording> both = new ArrayList<>();
        for (File dir : new File[]{recordingsDir(c), legacyDir(c)}) {
            if (dir == null || !dir.isDirectory()) continue;
            for (Recording r : scan(dir)) {
                boolean dup = false;
                for (Recording e : both) {
                    if (e.wav.getName().equals(r.wav.getName())) { dup = true; break; }
                }
                if (!dup) both.add(r);
            }
        }
        Collections.sort(both, (a, b) -> Long.compare(b.modified, a.modified));
        return both;
    }

    private static List<Recording> scan(File dir) {
        File[] files = dir.listFiles((d, name) -> name.endsWith(".wav"));
        List<Recording> out = new ArrayList<>();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.length() > 44) out.add(new Recording(f));
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(b.modified, a.modified));
        return out;
    }
}
