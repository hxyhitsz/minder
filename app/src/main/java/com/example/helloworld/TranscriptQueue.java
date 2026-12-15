package com.example.helloworld;

import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 转录队列：录音保存后自动入队，单个后台线程按顺序转写，失败退避重试。
 * 待处理的文件会落盘（pending.json），进程重启后继续。
 *
 * 状态通过广播 ACTION_ASR_STATUS 通知 UI，同时写进 EventLogger（[ASR] tag）。
 */
public class TranscriptQueue {
    public static final String ACTION_ASR_STATUS = "com.example.helloworld.ASR_STATUS";
    public static final String EXTRA_FILE = "file";
    public static final String EXTRA_STATUS = "status";     // queued / running / done / failed
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_TEXT = "text";
    public static final String EXTRA_REPLY = "reply";
    /** true = 这段录音来自某个对话（任务/追问页），页面自己接，首页不该切过去。 */
    public static final String EXTRA_CHAT = "chat_capture";

    private static final int MAX_ATTEMPTS = 3;
    private static final long[] RETRY_DELAY_MS = {5_000, 15_000, 30_000};

    private static TranscriptQueue instance;

    public static synchronized TranscriptQueue get(Context c) {
        if (instance == null) instance = new TranscriptQueue(c.getApplicationContext());
        return instance;
    }

    private final Context app;
    private final ArrayDeque<File> queue = new ArrayDeque<>();
    private final Set<String> known = new HashSet<>();
    private Thread worker;
    private final Object lock = new Object();

    private TranscriptQueue(Context app) {
        this.app = app;
        restorePending();
    }

    /** 还有几条没处理完。 */
    public int pendingCount() {
        synchronized (lock) {
            return known.size();
        }
    }

    /** 入队（已转录过且 force=false 时跳过）。 */
    public void enqueue(File wav) {
        enqueue(wav, false);
    }

    public void enqueue(File wav, boolean force) {
        if (wav == null || !wav.exists()) return;
        if (!force && TranscriptStore.txtFor(wav).exists()
                && TranscriptStore.txtFor(wav).length() > 0) {
            EventLogger.get(app).log("ASR", "已有转录，跳过: " + wav.getName());
            return;
        }
        synchronized (lock) {
            if (!known.add(wav.getAbsolutePath())) return;   // 已在队列/在处理
            queue.add(wav);
            savePending();
            event(wav, "queued", "等待转录（队列 " + queue.size() + "）", null);
            startWorkerLocked();
        }
    }

    private void startWorkerLocked() {
        if (worker != null && worker.isAlive()) return;
        worker = new Thread(this::runLoop, "AudioAgent-asr");
        worker.start();
    }

    private void runLoop() {
        while (true) {
            File wav;
            synchronized (lock) {
                wav = queue.poll();
                if (wav == null) {
                    worker = null;
                    return;
                }
            }
            try {
                process(wav);
            } catch (Throwable t) {
                EventLogger.get(app).log("ASR", "处理异常 " + wav.getName() + ": " + t);
                event(wav, "failed", "处理异常：" + t.getMessage(), null);
            }
            synchronized (lock) {
                known.remove(wav.getAbsolutePath());
                savePending();
            }
        }
    }

    private void process(File wav) {
        EventLogger log = EventLogger.get(app);
        String lang = AsrConfig.language(app);

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            event(wav, "running", "正在转录（第 " + attempt + " 次）", null);
            try {
                AsrClient.Result r = runOnce(wav, lang, log);
                TranscriptStore.save(wav, r);
                // 对话里录的音：这一条只进那个对话，不新建动态
                String captureKey = app.getSharedPreferences("audio_agent_options", Context.MODE_PRIVATE)
                        .getString("chat_capture_key", "");
                // 先把转录文本推出去，界面可以立刻显示（此时还没做结构化）
                event(wav, "transcribed", r.text, null, null, !captureKey.isEmpty());
                /* 顺手推到板子屏幕上（没连板子就静默忽略） */
                try {
                    AudioService.pushTextToBoard(r.text);
                } catch (Throwable ignored) {
                }

                // 如果这段录音来自某个对话（任务面板/追问页），只进对话，不当动态
                String chatKey = captureKey;
                if (!chatKey.isEmpty()) {
                    app.getSharedPreferences("audio_agent_options", Context.MODE_PRIVATE)
                            .edit().remove("chat_capture_key").apply();
                    AgentDb.get(app).addMessage(chatKey, "user", r.text);
                    log.log("ASR", "对话录音 → " + chatKey + "：" + r.text.length() + " 字");
                    app.sendBroadcast(new android.content.Intent("com.example.helloworld.CHAT_TRANSCRIPT")
                            .setPackage(app.getPackageName())
                            .putExtra("key", chatKey)
                            .putExtra("text", r.text));
                    event(wav, "done", r.text, null, null, true);
                    return;
                }
                log.log("ASR", "转录完成 " + wav.getName() + "：" + r.text.length() + " 字，"
                        + r.elapsedMs + "ms（音频 " + (int) r.duration + "s，" + r.model + "）");

                String extra = "";
                String reply = "";
                if (Extractor.isConfigured(app)) {
                    try {
                        Extractor.Out out = Extractor.extract(app, baseName(wav), r.text, wav.lastModified(),
                                wav.getAbsolutePath(), r.model);
                        extra = " · 已结构化";
                        reply = out.reply;
                        // 用户明确让某个 agent 去做 → 自动派活（相当于手机侧的工具调用）
                        if (!out.agentAssignee.isEmpty() && !out.agentInstruction.isEmpty()
                                && TaskHub.configured(app)) {
                            try {
                                int aid = TaskHub.pushTask(app, out.agentInstruction, out.agentAssignee);
                                log.log("AGENT", "自动派活给 " + out.agentAssignee + " #" + aid
                                        + "：" + out.agentInstruction);
                                extra += " · 已派给 " + out.agentAssignee;
                            } catch (Exception ae) {
                                log.log("AGENT", "自动派活失败：" + ae.getMessage());
                            }
                        }
                        // 自动同步到中转站（Mac 端 60 秒内会拉走）
                        if (TaskHub.auto(app) && TaskHub.configured(app)) {
                            try {
                                org.json.JSONObject meta = new org.json.JSONObject()
                                        .put("note_id", baseName(wav))
                                        .put("summary", out.summary)
                                        .put("engine", r.model);
                                int hid = TaskHub.push(app, r.text, "voice-note", meta);
                                log.log("HUB", "自动同步到中转站 #" + hid);
                                // 待办单独推一条，Mac 端可以据此触发动作
                                for (String td : AgentDb.get(app).todosFor(baseName(wav))) {
                                    try {
                                        int tid = TaskHub.push(app, td, "todo",
                                                new org.json.JSONObject()
                                                        .put("note_id", baseName(wav))
                                                        .put("from_summary", out.summary));
                                        log.log("HUB", "待办已同步 #" + tid + "：" + td);
                                    } catch (Exception te) {
                                        log.log("HUB", "待办同步失败：" + te.getMessage());
                                    }
                                }
                            } catch (Exception he) {
                                log.log("HUB", "自动同步失败：" + he.getMessage());
                            }
                        }
                    } catch (Exception e) {
                        log.log("AGENT", "结构化失败 " + wav.getName() + ": " + e.getMessage());
                        extra = " · 结构化失败";
                    }
                }
                event(wav, "done", "转录完成（" + r.text.length() + " 字 · " + r.model + extra + "）",
                        r.text, reply, false);
                return;
            } catch (Exception e) {
                log.log("ASR", "转录失败 " + wav.getName() + " 第" + attempt + "次: " + e.getMessage());
                if (attempt == MAX_ATTEMPTS) {
                    event(wav, "failed", "转录失败：" + e.getMessage(), null);
                    return;
                }
                sleep(RETRY_DELAY_MS[Math.min(attempt - 1, RETRY_DELAY_MS.length - 1)]);
            }
        }
    }

    /** 引擎优先级：DeepSeek 云端 ASR → 自建局域网服务。端侧识别已移除。 */
    private AsrClient.Result runOnce(File wav, String lang, EventLogger log) throws Exception {
        if (DeepSeekAsr.isConfigured(app)) {
            try {
                return DeepSeekAsr.transcribe(app, wav);
            } catch (Throwable t) {
                log.log("ASR", "DeepSeek ASR 失败: " + t);
                if (!AsrConfig.configured(app)) throw t;
            }
        }
        if (!AsrConfig.configured(app)) {
            throw new java.io.IOException("未配置 DeepSeek key，也没有可用的转录服务");
        }
        return AsrClient.transcribe(wav, AsrConfig.baseUrl(app), AsrConfig.token(app), lang);
    }

    private static String baseName(File wav) {
        String n = wav.getName();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void event(File wav, String status, String message, String text) {
        event(wav, status, message, text, null);
    }

    private void event(File wav, String status, String message, String text, String reply) {
        event(wav, status, message, text, reply, false);
    }

    private void event(File wav, String status, String message, String text, String reply,
                       boolean chatCapture) {
        Intent i = new Intent(ACTION_ASR_STATUS).setPackage(app.getPackageName());
        i.putExtra(EXTRA_FILE, wav.getName());
        i.putExtra(EXTRA_STATUS, status);
        i.putExtra(EXTRA_MESSAGE, message);
        i.putExtra(EXTRA_CHAT, chatCapture);
        if (text != null) i.putExtra(EXTRA_TEXT, text);
        if (reply != null && !reply.isEmpty()) i.putExtra(EXTRA_REPLY, reply);
        app.sendBroadcast(i);
    }

    // ---- 待处理队列落盘，进程重启后可恢复 ----

    private File pendingFile() {
        return new File(app.getFilesDir(), "asr_pending.json");
    }

    private void savePending() {
        JSONArray arr = new JSONArray();
        for (File f : queue) arr.put(f.getAbsolutePath());
        try (FileOutputStream out = new FileOutputStream(pendingFile())) {
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            EventLogger.get(app).log("ASR", "保存待处理队列失败: " + e.getMessage());
        }
    }

    private void restorePending() {
        File f = pendingFile();
        if (!f.exists()) return;
        try {
            JSONArray arr = new JSONArray(readFile(f));
            List<File> restored = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                File wav = new File(arr.getString(i));
                if (wav.exists()) restored.add(wav);
            }
            if (restored.isEmpty()) return;
            synchronized (lock) {
                for (File wav : restored) {
                    if (known.add(wav.getAbsolutePath())) queue.add(wav);
                }
                startWorkerLocked();
            }
            EventLogger.get(app).log("ASR", "恢复未完成的转录任务 " + restored.size() + " 个");
        } catch (Exception e) {
            EventLogger.get(app).log("ASR", "恢复待处理队列失败: " + e.getMessage());
        }
    }

    private static String readFile(File f) throws Exception {
        // minSdk 24：用流读，不用 java.nio.file.Files
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
