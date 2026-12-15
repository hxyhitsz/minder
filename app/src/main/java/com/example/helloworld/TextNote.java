package com.example.helloworld;

import android.content.Context;

/**
 * 首页输入框打出来的文字：当作一条笔记处理（结构化 + 同步），
 * 不生成看板。看板只在用户显式点「＋ 新建看板」时才做。
 */
public class TextNote {

    public interface Callback {
        void onDone(String noteId, Extractor.Out out, String error);
    }

    /** 后台线程调用：写库 → 结构化 → 同步中转站 → 回调。 */
    public static void save(Context c, String text, Callback cb) {
        final String body = text == null ? "" : text.trim();
        if (body.isEmpty()) return;
        final EventLogger log = EventLogger.get(c);
        final String id = "text_" + System.currentTimeMillis();
        final long now = System.currentTimeMillis();
        Extractor.Out out = null;
        String err = null;
        try {
            AgentDb db = AgentDb.get(c);
            db.upsertNote(id, now, "", body, "", "", "text", false);
            db.indexNote(id, body);
            if (Extractor.isConfigured(c)) {
                try {
                    out = Extractor.extract(c, id, body, now, "", "text");
                } catch (Exception e) {
                    err = e.getMessage();
                    log.log("TEXT", "结构化失败：" + err);
                }
            }
            if (TaskHub.auto(c) && TaskHub.configured(c)) {
                try {
                    int hid = TaskHub.push(c, body, "note",
                            new org.json.JSONObject());
                    log.log("TEXT", "已同步到中转站 #" + hid);
                } catch (Exception ignored) {
                }
            }
            log.log("TEXT", "文字笔记已保存：" + body.substring(0, Math.min(30, body.length())));
        } catch (Exception e) {
            err = e.getMessage();
            log.log("TEXT", "保存失败：" + err);
        }
        final Extractor.Out fOut = out;
        final String fErr = err;
        if (cb != null) cb.onDone(id, fOut, fErr);
    }
}
