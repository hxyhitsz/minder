package com.example.helloworld;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 手机端的结构化存储：笔记 + 账本事件 + 待办，外加 FTS4 全文索引。
 *
 * 设计原则：LLM 只负责把口述变成"事件"，聚合（今天摄入了多少、消耗多少）交给 SQL，
 * 这样可审计、可纠正，也不会让模型心算出错。
 */
public class AgentDb extends SQLiteOpenHelper {
    private static final String DB_NAME = "agent.db";
    private static final int DB_VERSION = 17;

    private static AgentDb instance;
    private final Context ctx;

    public static synchronized AgentDb get(Context c) {
        if (instance == null) instance = new AgentDb(c.getApplicationContext());
        return instance;
    }

    private AgentDb(Context c) {
        super(c, DB_NAME, null, DB_VERSION);
        this.ctx = c.getApplicationContext();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE notes(" +
                "id TEXT PRIMARY KEY," +
                "created INTEGER," +
                "wav TEXT," +
                "text TEXT," +
                "summary TEXT," +
                "reply TEXT," +
                "engine TEXT," +
                "structured INTEGER DEFAULT 0," +
                "tags TEXT," +
                "comment TEXT," +
                "state TEXT DEFAULT 'inbox'," +
                "topic TEXT," +
                "source TEXT," +
                "bupdated INTEGER DEFAULT 0)");
        db.execSQL("CREATE TABLE ledger(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "note_id TEXT," +
                "ts INTEGER," +
                "type TEXT," +          // calorie_in / calorie_out / exercise / weight
                "value REAL," +
                "unit TEXT," +
                "label TEXT," +
                "meal TEXT," +          // 早 / 中 / 晚（空则按时间兜底）
                "estimated INTEGER DEFAULT 0," +
                "p REAL DEFAULT 0," +
                "c REAL DEFAULT 0," +
                "f REAL DEFAULT 0)");
        db.execSQL("CREATE TABLE todos(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "note_id TEXT," +
                "text TEXT," +
                "due TEXT," +
                "status TEXT DEFAULT 'open'," +
                "created INTEGER," +
                "project TEXT," +       // 清单：工作 / 生活 / 健康 …
                "parent_id INTEGER," +   // 子任务指向父任务
                "done_at INTEGER," +
                "uid TEXT," +             // 跨端稳定 ID
                "updated INTEGER," +      // 最后修改时间（冲突合并用）
                "deleted INTEGER DEFAULT 0," +
                "board INTEGER DEFAULT 0," +     // 1 = 已提升成主页看板
                "board_at INTEGER DEFAULT 0," +
                "problem_id INTEGER DEFAULT 0)");   // >0 = 这道待办挂着一道题
        db.execSQL("CREATE TABLE messages(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "note_id TEXT," +
                "role TEXT," +          // user / agent
                "text TEXT," +
                "created INTEGER)");
        db.execSQL("CREATE VIRTUAL TABLE notes_fts USING fts4(note_rowid, text)");
        db.execSQL("CREATE INDEX idx_ledger_ts ON ledger(ts)");
        db.execSQL("CREATE INDEX idx_todos_status ON todos(status)");
        createProblemTables(db);
        createTodoBoardTables(db);
    }

    /** To Do 看板收集的材料：链接 / 想法 / 文件（图片、视频素材）。 */
    private void createTodoBoardTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS todo_items(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "todo_id INTEGER," +
                "kind TEXT," +           // link / note / file
                "title TEXT," +
                "url TEXT," +
                "body TEXT," +
                "path TEXT," +           // 文件：content:// 或本地路径
                "mime TEXT," +
                "created INTEGER," +
                "deleted INTEGER DEFAULT 0)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_todo_items ON todo_items(todo_id, created)");
    }

    // ---------- To Do 看板 ----------

    public static class TodoItem {
        public long id;
        public long todoId;
        public String kind;    // link / note / file
        public String title;
        public String url;
        public String body;
        public String path;
        public String mime;
        public long created;
    }

    /** 某条 To Do 收集的材料，新的在前。 */
    public List<TodoItem> todoItems(long todoId) {
        List<TodoItem> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,todo_id,kind,title,url,body,path,mime,created FROM todo_items "
                        + "WHERE todo_id=? AND (deleted IS NULL OR deleted=0) ORDER BY created DESC",
                new String[]{String.valueOf(todoId)})) {
            while (c.moveToNext()) {
                TodoItem it = new TodoItem();
                it.id = c.getLong(0);
                it.todoId = c.getLong(1);
                it.kind = c.getString(2) == null ? "" : c.getString(2);
                it.title = c.getString(3) == null ? "" : c.getString(3);
                it.url = c.getString(4) == null ? "" : c.getString(4);
                it.body = c.getString(5) == null ? "" : c.getString(5);
                it.path = c.getString(6) == null ? "" : c.getString(6);
                it.mime = c.getString(7) == null ? "" : c.getString(7);
                it.created = c.isNull(8) ? 0 : c.getLong(8);
                out.add(it);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public long addTodoItem(long todoId, String kind, String title, String url,
                            String body, String path, String mime) {
        try {
            ContentValues v = new ContentValues();
            v.put("todo_id", todoId);
            v.put("kind", kind);
            v.put("title", title);
            v.put("url", url);
            v.put("body", body);
            v.put("path", path);
            v.put("mime", mime);
            v.put("created", System.currentTimeMillis());
            return getWritableDatabase().insert("todo_items", null, v);
        } catch (Exception ignored) {
        }
        return -1;
    }

    public void deleteTodoItem(long id) {
        try {
            ContentValues v = new ContentValues();
            v.put("deleted", 1);
            getWritableDatabase().update("todo_items", v, "_id=?", new String[]{String.valueOf(id)});
        } catch (Exception ignored) {
        }
    }

    /** 把一条 To Do 提升成看板（或撤下）。 */
    public void setTodoBoard(long id, boolean on) {
        try {
            ContentValues v = new ContentValues();
            v.put("board", on ? 1 : 0);
            v.put("board_at", on ? System.currentTimeMillis() : 0);
            getWritableDatabase().update("todos", v, "_id=?", new String[]{String.valueOf(id)});
        } catch (Exception ignored) {
        }
    }

    /** 默认要上板的子任务：父任务没结束的所有未完成子任务，按父任务截止时间排。 */
    public List<TodoRow> openSubtasks(int limit) {
        return todoRows("SELECT t._id,t.text,t.due,t.project,t.parent_id,t.done_at,t.status,t.board,t.problem_id "
                + "FROM todos t JOIN todos p ON t.parent_id=p._id "
                + "WHERE (t.deleted IS NULL OR t.deleted=0) AND t.status='open' "
                + "AND (p.deleted IS NULL OR p.deleted=0) AND p.status='open' "
                + "ORDER BY (p.due IS NULL), p.due, p._id, t._id LIMIT " + limit);
    }

    /** 已提升成看板（或独立新建的未完成主待办），最近创建的在前。 */
    public List<TodoRow> boardTodos(int limit) {
        return todoRows("SELECT _id,text,due,project,parent_id,done_at,status,board,problem_id FROM todos "
                + "WHERE (deleted IS NULL OR deleted=0) AND status='open' "
                + "AND (board=1 OR (parent_id IS NULL AND text NOT IN ('生活类待办','工作类待办','健康类待办','面试类待办'))) "
                + "ORDER BY board_at DESC, created DESC LIMIT " + limit);
    }

    /** 按 id 取一条待办（看板要显示它挂在哪个主任务下）。 */
    public TodoRow todoById(long id) {
        List<TodoRow> one = todoRows("SELECT _id,text,due,project,parent_id,done_at,status,board,problem_id FROM todos "
                + "WHERE _id=" + id);
        return one.isEmpty() ? null : one.get(0);
    }

    /** 文字里含 `key` 的未完成待办（题目完成后找要勾掉的子任务用）。 */
    public List<TodoRow> openTodosLike(String key) {
        if (key == null || key.trim().isEmpty()) return new ArrayList<>();
        String k = key.trim().replace("'", "''");
        return todoRows("SELECT _id,text,due,project,parent_id,done_at,status,board,problem_id FROM todos "
                + "WHERE (deleted IS NULL OR deleted=0) AND status='open' "
                + "AND text LIKE '%" + k + "%' LIMIT 20");
    }

    private void createProblemTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS problems(" +
                "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "track TEXT," +            // leetcode / llm
                "gid TEXT," +              // A1..A8 / B1..B8
                "gname TEXT," +            // 分组名
                "qno TEXT," +              // 组内序号
                "title TEXT," +            // 题目标题
                "number TEXT," +           // LeetCode 题号（LLM 为空）
                "difficulty TEXT," +       // E/M/H（LLM 为空）
                "keypoint TEXT," +         // 考点
                "statement TEXT," +        // 题面（纯文本）
                "opening TEXT," +          // 开场：场景 + 第一问（AI 出的题才有）
                "mastery INTEGER DEFAULT 0," +  // 0-5，-1=进行中
                "skills TEXT," +           // 子知识点 JSON：[{name,level}]
                "uid TEXT," +              // 稳定标识 gid/qno（跨端合并用）
                "deleted INTEGER DEFAULT 0," +  // 1 = Mac 端已删除
                "position INTEGER," +      // 全局排序
                "updated INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS problem_state(" +
                "track TEXT PRIMARY KEY," +
                "problem_id INTEGER," +
                "updated INTEGER)");
    }

    @Override
    public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        // 父任务早被删、子任务还挂着的，提到顶层，别让它凭空消失（同步前先修一遍）
        try {
            db.execSQL("UPDATE todos SET parent_id=NULL WHERE IFNULL(deleted,0)=0 AND parent_id>0 "
                    + "AND parent_id IN (SELECT _id FROM todos t2 WHERE IFNULL(t2.deleted,0)=1)");
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // 增量迁移，按版本号从小到大顺序执行，不再重建（重建会清空用户数据）
        if (oldVersion < 4) {
            db.execSQL("CREATE TABLE IF NOT EXISTS messages(" +
                    "_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "note_id TEXT," +
                    "role TEXT," +
                    "text TEXT," +
                    "created INTEGER)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_note ON messages(note_id, created)");
        }
        if (oldVersion < 5) {
            for (String col : new String[]{"project TEXT", "parent_id INTEGER", "done_at INTEGER"}) {
                try {
                    db.execSQL("ALTER TABLE todos ADD COLUMN " + col);
                } catch (Exception ignored) {
                }
            }
        }
        if (oldVersion < 6) {
            for (String col : new String[]{"uid TEXT", "updated INTEGER", "deleted INTEGER DEFAULT 0"}) {
                try {
                    db.execSQL("ALTER TABLE todos ADD COLUMN " + col);
                } catch (Exception ignored) {
                }
            }
            // 老数据补 uid
            try (Cursor c = db.rawQuery("SELECT _id FROM todos WHERE uid IS NULL", null)) {
                java.util.List<Long> ids = new java.util.ArrayList<>();
                while (c.moveToNext()) ids.add(c.getLong(0));
                long now = System.currentTimeMillis();
                for (Long id : ids) {
                    ContentValues v = new ContentValues();
                    v.put("uid", java.util.UUID.randomUUID().toString().substring(0, 12));
                    v.put("updated", now);
                    db.update("todos", v, "_id=?", new String[]{String.valueOf(id)});
                }
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 7) {
            for (String col : new String[]{"p REAL DEFAULT 0", "c REAL DEFAULT 0", "f REAL DEFAULT 0"}) {
                try {
                    db.execSQL("ALTER TABLE ledger ADD COLUMN " + col);
                } catch (Exception ignored) {
                }
            }
        }
        if (oldVersion < 8) {
            try {
                db.execSQL("ALTER TABLE notes ADD COLUMN tags TEXT");
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 9) {
            try {
                db.execSQL("ALTER TABLE notes ADD COLUMN comment TEXT");
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 10) {
            try {
                db.execSQL("ALTER TABLE notes ADD COLUMN state TEXT DEFAULT 'inbox'");
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 11) {
            createProblemTables(db);
        }
        if (oldVersion < 12) {
            try {
                db.execSQL("ALTER TABLE ledger ADD COLUMN meal TEXT");
            } catch (Exception ignored) {
            }
            // 按 label 里的餐次关键词给历史记录补 meal
            try (Cursor c = db.rawQuery(
                    "SELECT _id,label FROM ledger WHERE type='calorie_in' AND (meal IS NULL OR meal='')",
                    null)) {
                while (c.moveToNext()) {
                    String label = c.getString(1) == null ? "" : c.getString(1);
                    String meal = null;
                    if (label.contains("早")) meal = "早";
                    else if (label.contains("午")) meal = "中";
                    else if (label.contains("晚") || label.contains("夜")) meal = "晚";
                    if (meal != null) {
                        ContentValues v = new ContentValues();
                        v.put("meal", meal);
                        db.update("ledger", v, "_id=?", new String[]{String.valueOf(c.getLong(0))});
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 13) {
            try {
                db.execSQL("ALTER TABLE problems ADD COLUMN skills TEXT");
            } catch (Exception ignored) {
            }
            backfillSkills(db);
        }
        if (oldVersion < 14) {
            try {
                db.execSQL("ALTER TABLE problems ADD COLUMN uid TEXT");
            } catch (Exception ignored) {
            }
            try {
                db.execSQL("ALTER TABLE problems ADD COLUMN deleted INTEGER DEFAULT 0");
            } catch (Exception ignored) {
            }
            try {
                db.execSQL("UPDATE problems SET uid = gid || '/' || qno "
                        + "WHERE uid IS NULL OR uid = ''");
            } catch (Exception ignored) {
            }
        }
        if (oldVersion < 15) {
            for (String col : new String[]{"tags TEXT", "comment TEXT",
                    "state TEXT DEFAULT 'inbox'", "topic TEXT", "source TEXT",
                    "bupdated INTEGER DEFAULT 0"}) {
                try {
                    db.execSQL("ALTER TABLE notes ADD COLUMN " + col);
                } catch (Exception ignored) {
                }
            }
        }
        if (oldVersion < 16) {
            for (String col : new String[]{"board INTEGER DEFAULT 0", "board_at INTEGER DEFAULT 0"}) {
                try {
                    db.execSQL("ALTER TABLE todos ADD COLUMN " + col);
                } catch (Exception ignored) {
                }
            }
            createTodoBoardTables(db);
        }
        if (oldVersion < 17) {
            // 题目开场白 + 待办挂题目（点进详情就能开练）
            try {
                db.execSQL("ALTER TABLE problems ADD COLUMN opening TEXT");
            } catch (Exception ignored) {
            }
            try {
                db.execSQL("ALTER TABLE todos ADD COLUMN problem_id INTEGER DEFAULT 0");
            } catch (Exception ignored) {
            }
        }
    }

    public void upsertNote(String id, long created, String wav, String text,
                           String summary, String reply, String engine, boolean structured) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues v = new ContentValues();
        v.put("created", created);
        v.put("wav", wav);
        v.put("text", text);
        v.put("summary", summary);
        v.put("reply", reply);
        v.put("engine", engine);
        v.put("structured", structured ? 1 : 0);
        db.beginTransaction();
        try {
            int updated = db.update("notes", v, "id=?", new String[]{id});
            if (updated == 0) {
                v.put("id", id);
                db.insert("notes", null, v);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public boolean isStructured(String noteId) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT structured FROM notes WHERE id=?", new String[]{noteId})) {
            return c.moveToFirst() && c.getInt(0) == 1;
        }
    }

    /** 追加账本条目（对话里记的饮食/饮水），不清除已有记录。 */
    public void addLedgerEvents(String noteId, List<LedgerEvent> events) {
        if (events == null || events.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        for (LedgerEvent e : events) {
            ContentValues v = new ContentValues();
            v.put("note_id", noteId);
            v.put("ts", e.ts);
            v.put("type", e.type);
            v.put("value", e.value);
            v.put("unit", e.unit);
            v.put("label", e.label);
            v.put("meal", e.meal);
            v.put("estimated", e.estimated ? 1 : 0);
            v.put("p", e.protein);
            v.put("c", e.carb);
            v.put("f", e.fat);
            db.insert("ledger", null, v);
        }
    }

    /** 给收藏写一句评论/想法。 */
    public void setNoteComment(String noteId, String comment) {
        try {
            ContentValues v = new ContentValues();
            v.put("comment", comment);
            getWritableDatabase().update("notes", v, "id=?", new String[]{noteId});
        } catch (Exception ignored) {
        }
    }

    /** 改标签。 */
    public void setNoteTags(String noteId, String tags) {
        try {
            ContentValues v = new ContentValues();
            v.put("tags", tags);
            getWritableDatabase().update("notes", v, "id=?", new String[]{noteId});
        } catch (Exception ignored) {
        }
    }

    /** 往已有笔记正文末尾追加内容（手机端抓到的标题/简介）。 */
    public void appendNoteText(String noteId, String extra) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT text FROM notes WHERE id=?", new String[]{noteId})) {
            if (!c.moveToNext()) return;
            String old = c.getString(0) == null ? "" : c.getString(0);
            ContentValues v = new ContentValues();
            v.put("text", old + extra);
            getWritableDatabase().update("notes", v, "id=?", new String[]{noteId});
        } catch (Exception ignored) {
        }
    }

    /** 阅读状态：inbox / reading / done。 */
    public void setNoteState(String noteId, String state) {
        try {
            ContentValues v = new ContentValues();
            v.put("state", state);
            getWritableDatabase().update("notes", v, "id=?", new String[]{noteId});
        } catch (Exception ignored) {
        }
    }

    /** 收藏统计：总数、待读、已读、本周新增。 */
    public int[] linkStats() {
        int[] out = new int[4];
        long weekAgo = System.currentTimeMillis() - 7L * 86_400_000L;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT state, created FROM notes WHERE text LIKE '%http%'", null)) {
            while (c.moveToNext()) {
                String st = c.getString(0) == null ? "inbox" : c.getString(0);
                out[0]++;
                if ("done".equals(st)) out[2]++;
                else out[1]++;
                if (c.getLong(1) >= weekAgo) out[3]++;
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 收藏的链接（从抖音/小红书/公众号归档过来的笔记）。 */
    /** 收藏列表：手机上所有带链接的笔记，按 topic 分类。 */
    public List<org.json.JSONObject> savedLinks(int limit) throws Exception {
        List<org.json.JSONObject> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,created,summary,text,tags,comment,state,topic,source FROM notes "
                        + "WHERE text LIKE '%http%' ORDER BY created DESC LIMIT " + limit, null)) {
            while (c.moveToNext()) {
                String text = c.getString(3) == null ? "" : c.getString(3);
                String tags = c.getString(4) == null ? "" : c.getString(4);
                String topic = c.getString(7) == null ? "" : c.getString(7);
                out.add(new org.json.JSONObject()
                        .put("id", c.getString(0))
                        .put("created", c.getLong(1))
                        .put("summary", c.getString(2) == null ? "" : c.getString(2))
                        .put("text", text)
                        .put("tags", tags.isEmpty() ? topic : tags)
                        .put("comment", c.getString(5) == null ? "" : c.getString(5))
                        .put("state", c.getString(6) == null ? "inbox" : c.getString(6))
                        .put("topic", topic.isEmpty() ? "其他" : topic)
                        .put("source", c.getString(8) == null ? "phone" : c.getString(8))
                        .put("host", hostOf(text)));
            }
        }
        return out;
    }

    /** 域名 -> 展示用的形态标签。 */
    static String hostOf(String url) {
        String u = url == null ? "" : url.toLowerCase();
        if (u.contains("xhslink") || u.contains("xiaohongshu")) return "小红书";
        if (u.contains("douyin")) return "抖音";
        if (u.contains("mp.weixin")) return "公众号";
        if (u.contains("bilibili") || u.contains("b23.tv") || u.contains("youtube")
                || u.contains("youtu.be")) return "视频";
        if (u.contains("arxiv") || u.contains("openreview") || u.contains("aclanthology")
                || u.endsWith(".pdf")) return "论文";
        if (u.contains("github.com")) return "仓库";
        if (u.contains("zhihu") || u.contains("juejin") || u.contains("twitter")
                || u.contains("//x.com")) return "帖子";
        return "博客";
    }

    /** 合并 Mac 端收藏文档：先按 uid、再按 URL 认领已有笔记，避免重复。 */
    public synchronized int applyBookmarksDoc(org.json.JSONArray arr) {
        if (arr == null) return 0;
        int changed = 0;
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject b = arr.optJSONObject(i);
                    if (b == null) continue;
                    String uid = b.optString("uid");
                    String url = b.optString("url");
                    if (uid.isEmpty() || url.isEmpty()) continue;
                    if (b.optBoolean("deleted", false)) continue;   // 手机端不硬删
                    String title = b.optString("title");
                    String topic = b.optString("topic", "其他");
                    String why = b.optString("why");
                    String state = b.optString("state", "unread");
                    long created = b.optLong("created", 0);
                    long upd = b.optLong("updated", 0);

                    String localId = null;
                    long localB = 0;
                    try (Cursor c = db.rawQuery(
                            "SELECT id,IFNULL(bupdated,0) FROM notes "
                                    + "WHERE id=? OR text LIKE '%'||?||'%' ORDER BY created LIMIT 1",
                            new String[]{uid, url})) {
                        if (c.moveToNext()) {
                            localId = c.getString(0);
                            localB = c.getLong(1);
                        }
                    }
                    ContentValues v = new ContentValues();
                    v.put("topic", topic);
                    v.put("comment", why);
                    v.put("summary", title);
                    v.put("text", url);
                    if (localId == null) {
                        v.put("id", uid);
                        v.put("created", created > 0 ? created * 1000L : System.currentTimeMillis());
                        v.put("state", state);
                        v.put("tags", topic);
                        v.put("source", "mac");
                        v.put("bupdated", upd);
                        db.insertWithOnConflict("notes", null, v, SQLiteDatabase.CONFLICT_IGNORE);
                        changed++;
                    } else if (upd > localB) {
                        v.put("state", state);
                        v.put("tags", topic);
                        v.put("source", "mac");
                        v.put("bupdated", upd);
                        db.update("notes", v, "id=?", new String[]{localId});
                        changed++;
                    } else {
                        db.update("notes", v, "id=?", new String[]{localId});
                    }
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception ignored) {
        }
        return changed;
    }

    /** 手机端收藏快照，供 Mac 端合并。 */
    public String bookmarksSnapshot() {
        org.json.JSONArray arr = new org.json.JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,created,summary,text,IFNULL(topic,''),IFNULL(comment,''),"
                        + "IFNULL(state,'unread'),IFNULL(bupdated,0) FROM notes "
                        + "WHERE text LIKE '%http%' ORDER BY created DESC LIMIT 500", null)) {
            while (c.moveToNext()) {
                String uid = c.getString(0);
                long bupd = c.getLong(7);
                arr.put(new org.json.JSONObject()
                        .put("uid", uid)
                        .put("url", c.getString(3))
                        .put("title", c.getString(2) == null ? "" : c.getString(2))
                        .put("topic", c.getString(4))
                        .put("why", c.getString(5))
                        .put("state", c.getString(6))
                        .put("kind", hostOf(c.getString(3)))
                        .put("created", c.getLong(1) / 1000L)
                        .put("updated", bupd > 0 ? bupd : c.getLong(1) / 1000L)
                        .put("source", "phone"));
            }
        } catch (Exception ignored) {
        }
        return "{\"bookmarks\":" + arr.toString() + "}";
    }

    /** 给没有标签的链接笔记补标签。 */
    public int backfillLinkTags() {
        int n = 0;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,summary,text FROM notes WHERE text LIKE '%http%' "
                        + "AND (tags IS NULL OR tags='')", null)) {
            java.util.List<Object[]> rows = new java.util.ArrayList<>();
            while (c.moveToNext()) {
                rows.add(new Object[]{c.getString(0), c.getString(1), c.getString(2)});
            }
            for (Object[] r : rows) {
                String tag = LinkTag.of((r[1] == null ? "" : r[1]) + " " + (r[2] == null ? "" : r[2]));
                ContentValues v = new ContentValues();
                v.put("tags", tag);
                getWritableDatabase().update("notes", v, "id=?", new String[]{(String) r[0]});
                n++;
            }
        } catch (Exception ignored) {
        }
        return n;
    }

    /** 给历史 calorie_in 补齐三大营养素（按 label 反推）。返回补齐条数。 */
    public int backfillMacros() {
        int fixed = 0;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,label,value FROM ledger WHERE type='calorie_in' "
                        + "AND (p IS NULL OR (p=0 AND c=0 AND f=0))", null)) {
            java.util.List<Object[]> todo = new java.util.ArrayList<>();
            while (c.moveToNext()) {
                todo.add(new Object[]{c.getLong(0), c.getString(1), c.getDouble(2)});
            }
            for (Object[] row : todo) {
                double[] mac = FoodDb.guessMacros((String) row[1], (Double) row[2]);
                if (mac == null) continue;
                ContentValues v = new ContentValues();
                v.put("p", mac[0]);
                v.put("c", mac[1]);
                v.put("f", mac[2]);
                getWritableDatabase().update("ledger", v, "_id=?",
                        new String[]{String.valueOf(row[0])});
                fixed++;
            }
        } catch (Exception ignored) {
        }
        return fixed;
    }

    /** 清掉今天的饮水记录。 */
    public int clearTodayWater() {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        try {
            return getWritableDatabase().delete("ledger", "type='water' AND ts>=?",
                    new String[]{String.valueOf(cal.getTimeInMillis())});
        } catch (Exception e) {
            return 0;
        }
    }

    /** 今天喝水量（ml）。 */
    /** 一次饮食记录（详情页按条展示 / 逐条删除用）。 */
    public static class LedgerRow {
        public long id;
        public long ts;
        public String type;
        public double value;
        public String unit;
        public String label;
        public String meal;
        public boolean estimated;
        public double protein, carb, fat;
    }

    /** [from, to) 区间内的记账，新的在前。 */
    public List<LedgerRow> ledgerRows(long from, long to) {
        List<LedgerRow> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,ts,type,value,unit,label,meal,estimated,p,c,f FROM ledger "
                        + "WHERE ts>=? AND ts<? ORDER BY ts DESC",
                new String[]{String.valueOf(from), String.valueOf(to)})) {
            while (c.moveToNext()) {
                LedgerRow r = new LedgerRow();
                r.id = c.getLong(0);
                r.ts = c.getLong(1);
                r.type = c.getString(2) == null ? "" : c.getString(2);
                r.value = c.getDouble(3);
                r.unit = c.getString(4) == null ? "" : c.getString(4);
                r.label = c.getString(5) == null ? "" : c.getString(5);
                r.meal = c.getString(6) == null ? "" : c.getString(6);
                r.estimated = !c.isNull(7) && c.getInt(7) == 1;
                r.protein = c.getDouble(8);
                r.carb = c.getDouble(9);
                r.fat = c.getDouble(10);
                out.add(r);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 最近几条饮食记录（跨天，按时间倒序）：详情页「最近吃了什么」。 */
    public List<LedgerRow> recentFoods(int limit) {
        List<LedgerRow> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,ts,type,value,unit,label,meal,estimated,p,c,f FROM ledger "
                        + "WHERE type='calorie_in' ORDER BY ts DESC LIMIT " + Math.max(1, limit),
                null)) {
            while (c.moveToNext()) {
                LedgerRow r = new LedgerRow();
                r.id = c.getLong(0);
                r.ts = c.getLong(1);
                r.type = c.getString(2) == null ? "" : c.getString(2);
                r.value = c.getDouble(3);
                r.unit = c.getString(4) == null ? "" : c.getString(4);
                r.label = c.getString(5) == null ? "" : c.getString(5);
                r.meal = c.getString(6) == null ? "" : c.getString(6);
                r.estimated = !c.isNull(7) && c.getInt(7) == 1;
                out.add(r);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public void deleteLedger(long id) {
        try {
            getWritableDatabase().delete("ledger", "_id=?", new String[]{String.valueOf(id)});
        } catch (Exception ignored) {
        }
    }

    public double waterToday() {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT SUM(value) FROM ledger WHERE type='water' AND ts>=?",
                new String[]{String.valueOf(cal.getTimeInMillis())})) {
            if (c.moveToNext()) return c.getDouble(0);
        } catch (Exception ignored) {
        }
        return 0;
    }

    public void replaceLedger(String noteId, List<LedgerEvent> events) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("ledger", "note_id=?", new String[]{noteId});
            for (LedgerEvent e : events) {
                ContentValues v = new ContentValues();
                v.put("note_id", noteId);
                v.put("ts", e.ts);
                v.put("type", e.type);
                v.put("value", e.value);
                v.put("unit", e.unit);
                v.put("label", e.label);
                v.put("meal", e.meal);
                v.put("estimated", e.estimated ? 1 : 0);
                v.put("p", e.protein);
                v.put("c", e.carb);
                v.put("f", e.fat);
                db.insert("ledger", null, v);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private long parentFor(SQLiteDatabase db, String project) {
        String name = project.contains("生活") ? "生活类待办"
                : project.contains("工作") ? "工作类待办"
                : project.contains("健康") ? "健康类待办" : "";
        if (name.isEmpty()) return 0;
        try (Cursor c = db.rawQuery("SELECT _id FROM todos WHERE text=? AND parent_id IS NULL LIMIT 1",
                new String[]{name})) {
            if (c.moveToNext()) return c.getLong(0);
        } catch (Exception ignored) {
        }
        return 0;
    }

    public void replaceTodos(String noteId, List<Todo> todos) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("todos", "note_id=?", new String[]{noteId});
            for (Todo t : todos) {
                ContentValues v = new ContentValues();
                v.put("note_id", noteId);
                v.put("text", t.text);
                v.put("due", t.due);
                if (t.project != null && !t.project.isEmpty()) v.put("project", t.project);
                v.put("created", System.currentTimeMillis());
                v.put("uid", java.util.UUID.randomUUID().toString().substring(0, 12));
                v.put("updated", System.currentTimeMillis());
                long pid = 0;
                // 没有子项的普通任务：如果有同名分类的父任务，就挂进去
                if ((t.children == null || t.children.isEmpty())
                        && t.project != null && !t.project.isEmpty()) {
                    long parent = parentFor(db, t.project);
                    if (parent > 0) {
                        v.put("parent_id", parent);
                        db.insert("todos", null, v);
                        continue;
                    }
                }
                pid = db.insert("todos", null, v);
                for (Todo c : t.children) {
                    ContentValues cv = new ContentValues();
                    cv.put("note_id", noteId);
                    cv.put("text", c.text);
                    cv.put("due", c.due);
                    cv.put("parent_id", pid);
                    if (t.project != null && !t.project.isEmpty()) cv.put("project", t.project);
                    cv.put("created", System.currentTimeMillis());
                    cv.put("uid", java.util.UUID.randomUUID().toString().substring(0, 12));
                    cv.put("updated", System.currentTimeMillis());
                    db.insert("todos", null, cv);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** 确保「生活/工作/健康」三个父任务存在，返回 project → id。 */
    public java.util.Map<String, Long> ensureProjectParents() {
        java.util.Map<String, Long> map = new java.util.LinkedHashMap<>();
        String[][] defs = {{"生活", "生活类待办"}, {"工作", "工作类待办"},
                {"健康", "健康类待办"}, {"面试", "面试类待办"}};
        for (String[] d : defs) {
            long id = 0;
            try (Cursor c = getReadableDatabase().rawQuery(
                    "SELECT _id FROM todos WHERE text=? AND parent_id IS NULL LIMIT 1",
                    new String[]{d[1]})) {
                if (c.moveToNext()) id = c.getLong(0);
            } catch (Exception ignored) {
            }
            if (id == 0) {
                ContentValues v = new ContentValues();
                v.put("text", d[1]);
                v.put("project", d[0]);
                v.put("status", "open");
                v.put("created", System.currentTimeMillis());
                v.put("uid", java.util.UUID.randomUUID().toString().substring(0, 12));
                v.put("updated", System.currentTimeMillis());
                id = getWritableDatabase().insert("todos", null, v);
            }
            map.put(d[0], id);
        }
        return map;
    }

    /** 按 id 删除待办（连同子任务），返回删除条数。 */
    public int deleteTodoById(long id) {
        int n = 0;
        try {
            SQLiteDatabase db = getWritableDatabase();
            n += db.delete("todos", "parent_id=?", new String[]{String.valueOf(id)});
            n += db.delete("todos", "_id=?", new String[]{String.valueOf(id)});
        } catch (Exception ignored) {
        }
        return n;
    }

    /** 某天各类型合计，例如 {calorie_in=620, calorie_out=180}。 */
    public Map<String, Double> totals(long fromMs, long toMs) {
        Map<String, Double> out = new LinkedHashMap<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT type, SUM(value) FROM ledger WHERE ts>=? AND ts<? GROUP BY type ORDER BY type",
                new String[]{String.valueOf(fromMs), String.valueOf(toMs)})) {
            while (c.moveToNext()) out.put(c.getString(0), c.getDouble(1));
        }
        return out;
    }

    /** 某天的事件明细（新的在前）。 */
    public List<String> ledgerLines(long fromMs, long toMs) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT type, value, unit, label, estimated FROM ledger WHERE ts>=? AND ts<? ORDER BY ts DESC",
                new String[]{String.valueOf(fromMs), String.valueOf(toMs)})) {
            while (c.moveToNext()) {
                boolean est = c.getColumnCount() > 3 && c.getInt(3) == 1;
                out.add((est ? "*" : "") + formatType(c.getString(0)) + " " + trim(c.getDouble(1)) + " "
                        + c.getString(2) + (c.getString(4) == null ? "" : " · " + c.getString(4)));
            }
        }
        return out;
    }

    /** 最近 N 条有摘要的笔记，用于给抽取提供上下文。 */
    public List<String> recentSummaries(int limit) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT summary FROM notes WHERE summary IS NOT NULL AND summary<>'' " +
                        "ORDER BY created DESC LIMIT " + limit, null)) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    /**
     * 最近几条「我问过用户什么」：摘要 + 我的回复。
     * 用来判断用户这一句是不是在回答我上一条的提问（比如确认日期）。
     */
    public List<String> recentAsks(int limit) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT summary,reply FROM notes WHERE reply IS NOT NULL AND reply<>'' " +
                        "ORDER BY created DESC LIMIT " + limit, null)) {
            while (c.moveToNext()) {
                String s = c.getString(0) == null ? "" : c.getString(0).trim();
                String r = c.getString(1) == null ? "" : c.getString(1).trim();
                if (r.isEmpty()) continue;
                out.add((s.isEmpty() ? "（无摘要）" : s) + " ｜ 我问：" + clip(r, 120));
            }
        }
        return out;
    }

    private static String clip(String s, int n) {
        return s == null || s.length() <= n ? s : s.substring(0, n) + "…";
    }

    public static class TodoRow {
        public long id;
        public String text;
        public String due;
        public String project;
        public long parentId;
        public long doneAt;
        public String status;
        public boolean board;
        public long problemId;          // >0 = 挂着一道题（详情里开练）
    }    /** 所有主任务（不含子任务），未完成排前面。 */
    public List<TodoRow> mainTasks(int limit) {
        return todoRows("SELECT _id,text,due,project,parent_id,done_at,status,board,problem_id FROM todos "
                + "WHERE (deleted IS NULL OR deleted=0) AND parent_id IS NULL "
                + "ORDER BY (status='done'), due IS NULL, due LIMIT " + limit);
    }
    /** 某任务的所有子任务。 */
    public List<TodoRow> childrenOf(long parentId) {
        return todoRows("SELECT _id,text,due,project,parent_id,done_at,status,board,problem_id FROM todos "
                + "WHERE (deleted IS NULL OR deleted=0) AND parent_id=" + parentId + " ORDER BY _id");
    }
    public static class ProblemRow {
        public long id;
        public String track;
        public String gid;
        public String gname;
        public String qno;
        public String title;
        public String number;
        public String difficulty;
        public String keypoint;
        public String statement;
        public String opening;          // 场景 + 第一问
        public int mastery;
        public String skills;   // 子知识点 JSON：[{name,level}]
        public int position;
    }

    // ---------- 面试题库（LeetCode / LLM） ----------

    /** 每个分组的子知识点：{gid, 子知识点1, 子知识点2, ...}。 */
    private static final String[][] SKILL_DEFS = {
            {"A1", "题目定义", "算法思路", "边界条件", "复杂度"},
            {"A2", "题目定义", "键/映射设计", "边界条件", "复杂度"},
            {"A3", "指针操作", "边界/null", "空间 O(1)", "复杂度"},
            {"A4", "数据结构选择", "不变量", "边界条件", "复杂度"},
            {"A5", "循环不变式", "边界收缩", "重复元素", "复杂度"},
            {"A6", "递归/迭代", "返回值语义", "边界", "复杂度"},
            {"A7", "遍历策略", "环/visited", "边界", "复杂度"},
            {"A8", "状态定义", "转移方程", "初始化/边界", "复杂度"},
            {"B1", "方差/高斯分布", "内积与线性代数", "softmax 与温度", "梯度推导"},
            {"B2", "旋转/相对位置", "线性代数", "外推性", "实现细节"},
            {"B3", "LayerNorm 定义", "梯度流动", "训练稳定性", "实现"},
            {"B4", "损失函数", "优化器", "梯度/反向传播", "数值稳定性"},
            {"B5", "采样策略", "概率分布", "性能", "实现"},
            {"B6", "低秩分解", "线性代数", "参数量", "实现"},
            {"B7", "多模态对齐", "视觉编码器", "训练目标", "架构"},
            {"B8", "动作空间", "时序建模", "对齐", "架构"},
    };

    /** 按分组生成子知识点 JSON；已知弱项给初始掌握度（来自题库诊断）。 */
    private static String skillsFor(String gid, String qno) {
        String[] defs = null;
        for (String[] d : SKILL_DEFS) if (d[0].equals(gid)) { defs = d; break; }
        if (defs == null) return null;
        java.util.Map<String, Integer> known = new java.util.HashMap<>();
        if ("B1".equals(gid) && "01".equals(qno)) {
            known.put("方差/高斯分布", 3);
            known.put("内积与线性代数", 3);
            known.put("softmax 与温度", 2);
            known.put("梯度推导", 3);
        } else if ("A1".equals(gid) && "05".equals(qno)) {
            known.put("题目定义", 2);
            known.put("算法思路", 2);
            known.put("边界条件", 1);
        }
        org.json.JSONArray arr = new org.json.JSONArray();
        for (int i = 1; i < defs.length; i++) {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("name", defs[i]);
                Integer lv = known.get(defs[i]);
                o.put("level", lv == null ? 0 : lv);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        return arr.toString();
    }

    private static void backfillSkills(SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("SELECT _id,gid,qno FROM problems WHERE skills IS NULL", null)) {
            while (c.moveToNext()) {
                String json = skillsFor(c.getString(1), c.getString(2));
                if (json == null) continue;
                ContentValues v = new ContentValues();
                v.put("skills", json);
                db.update("problems", v, "_id=?", new String[]{String.valueOf(c.getLong(0))});
            }
        } catch (Exception ignored) {
        }
    }

    /** 覆盖某题的子知识点（苏格拉底对话后写回）。 */
    public void setProblemSkills(long id, String json) {
        if (json == null || json.isEmpty()) return;
        try {
            ContentValues v = new ContentValues();
            v.put("skills", json);
            v.put("updated", System.currentTimeMillis());
            getWritableDatabase().update("problems", v, "_id=?", new String[]{String.valueOf(id)});
        } catch (Exception ignored) {
        }
    }

    /** 从 assets/problems.json 一次性导入题库；已导入则跳过。 */
    public synchronized void seedProblems() {
        try {
            SQLiteDatabase db = getWritableDatabase();
            int n = 0;
            try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM problems", null)) {
                if (c.moveToNext()) n = c.getInt(0);
            }
            if (n > 0) return;
            String jsonText;
            try (java.io.InputStream is = ctx.getAssets().open("problems.json")) {
                jsonText = TaskHub.readUtf8(is);
            } catch (Exception e) {
                return;
            }
            org.json.JSONArray arr = new org.json.JSONObject(jsonText).optJSONArray("problems");
            if (arr == null) return;
            db.beginTransaction();
            try {
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    ContentValues v = new ContentValues();
                    v.put("track", o.optString("track"));
                    v.put("gid", o.optString("gid"));
                    v.put("gname", o.optString("gname"));
                    v.put("qno", o.optString("qno"));
                    v.put("title", o.optString("title"));
                    v.put("number", o.optString("number"));
                    v.put("difficulty", o.optString("difficulty"));
                    v.put("keypoint", o.optString("keypoint"));
                    v.put("statement", o.optString("statement"));
                    v.put("mastery", o.optInt("mastery", 0));
                    v.put("skills", skillsFor(o.optString("gid"), o.optString("qno")));
                    v.put("uid", o.optString("gid") + "/" + o.optString("qno"));
                    v.put("deleted", 0);
                    v.put("position", i);
                    v.put("updated", System.currentTimeMillis());
                    db.insert("problems", null, v);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            for (String t : new String[]{"leetcode", "llm"}) {
                ProblemRow cur = firstUnpassed(t);
                if (cur != null) setPointer(t, cur.id);
            }
        } catch (Exception ignored) {
        }
    }


    /** 题库同步用的浅存储指纹（记录已应用的服务端快照 ts）。 */
    private static final String BANK_PREF = "problem_bank_sync";

    /** 拉取到的题库文本 + 快照 ts：ts 没变就跳过。返回合并条数，0 = 无变化。 */
    public synchronized int syncBank(String text, long ts) {
        if (text == null || text.trim().isEmpty()) return 0;
        android.content.SharedPreferences sp = ctx.getSharedPreferences(
                BANK_PREF, android.content.Context.MODE_PRIVATE);
        if (ts > 0 && ts == sp.getLong("applied_ts", 0)) return 0;
        int n = mergeBank(text);
        if (n >= 0) sp.edit().putLong("applied_ts", ts).apply();
        else return 0;
        return n;
    }

    /** 按 uid 合并题库：新题插入，老题只更新题面（掌握度/子知识点等级以手机为准）。 */
    private int mergeBank(String text) {
        org.json.JSONArray arr;
        try {
            arr = new org.json.JSONObject(text).optJSONArray("problems");
        } catch (Exception e) {
            return -1;
        }
        if (arr == null) return -1;
        int changed = 0;
        try {
            SQLiteDatabase db = getWritableDatabase();
            int maxPos = 0;
            try (Cursor c = db.rawQuery("SELECT IFNULL(MAX(position),0) FROM problems", null)) {
                if (c.moveToNext()) maxPos = c.getInt(0);
            }
            db.beginTransaction();
            try {
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String gid = o.optString("gid");
                    String qno = o.optString("qno");
                    String uid = o.optString("uid");
                    if (uid.isEmpty()) uid = gid + "/" + qno;
                    if (gid.isEmpty() || "/".equals(uid)) continue;
                    String track = o.optString("track", gid.startsWith("A") ? "leetcode" : "llm");
                    boolean gone = o.optBoolean("deleted", false);

                    long id = -1;
                    String oldSkills = null;
                    int oldDeleted = 0;
                    try (Cursor c = db.rawQuery(
                            "SELECT _id,skills,IFNULL(deleted,0) FROM problems WHERE uid=?",
                            new String[]{uid})) {
                        if (c.moveToNext()) {
                            id = c.getLong(0);
                            oldSkills = c.getString(1);
                            oldDeleted = c.getInt(2);
                        }
                    }

                    if (id < 0) {                       // 新题
                        if (gone) continue;
                        ContentValues v = new ContentValues();
                        v.put("uid", uid);
                        v.put("track", track);
                        v.put("gid", gid);
                        v.put("gname", o.optString("gname", gid));
                        v.put("qno", qno);
                        v.put("title", o.optString("title"));
                        v.put("number", o.optString("number"));
                        v.put("difficulty", o.optString("difficulty"));
                        v.put("keypoint", o.optString("keypoint"));
                        v.put("statement", o.optString("statement"));
                        v.put("mastery", o.optInt("mastery", 0));
                        v.put("skills", mergeSkills(null, o.optJSONArray("skills"), gid, qno));
                        v.put("deleted", 0);
                        v.put("position", ++maxPos);
                        v.put("updated", System.currentTimeMillis());
                        long newId = db.insert("problems", null, v);
                        changed++;
                        if (newId > 0 && o.optBoolean("focus", false)) setPointer(track, newId);
                        continue;
                    }

                    if (gone) {                          // 已删除
                        if (oldDeleted == 0) {
                            ContentValues v = new ContentValues();
                            v.put("deleted", 1);
                            v.put("updated", System.currentTimeMillis());
                            db.update("problems", v, "_id=?", new String[]{String.valueOf(id)});
                            changed++;
                        }
                        continue;
                    }

                    ContentValues v = new ContentValues();  // 老题：只刷题面
                    v.put("title", o.optString("title"));
                    v.put("number", o.optString("number"));
                    v.put("difficulty", o.optString("difficulty"));
                    v.put("keypoint", o.optString("keypoint"));
                    v.put("statement", o.optString("statement"));
                    v.put("gname", o.optString("gname", gid));
                    v.put("deleted", 0);
                    String skills = mergeSkills(oldSkills, o.optJSONArray("skills"), gid, qno);
                    if (!skills.equals(oldSkills == null ? "" : oldSkills)) {
                        v.put("skills", skills);
                        changed++;
                    }
                    v.put("updated", System.currentTimeMillis());
                    db.update("problems", v, "_id=?", new String[]{String.valueOf(id)});
                    if (o.optBoolean("focus", false)) setPointer(track, id);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Exception ignored) {
            return changed;
        }
        return changed;
    }

    /** 子知识点合并：名字变了才换定义，同名一律保留手机端已学到的等级。 */
    private String mergeSkills(String oldJson, org.json.JSONArray incoming, String gid, String qno) {
        java.util.List<String> names = new java.util.ArrayList<>();
        java.util.Map<String, Integer> levels = new java.util.HashMap<>();
        if (incoming != null) {
            for (int i = 0; i < incoming.length(); i++) {
                org.json.JSONObject o = incoming.optJSONObject(i);
                String nm = o == null ? incoming.optString(i) : o.optString("name");
                if (nm == null || nm.isEmpty()) continue;
                names.add(nm);
                if (o != null) levels.put(nm, o.optInt("level", 0));
            }
        }
        if (names.isEmpty()) {
            String fallback = skillsFor(gid, qno);
            return fallback == null ? "" : fallback;
        }
        java.util.Map<String, Integer> old = new java.util.HashMap<>();
        if (oldJson != null && !oldJson.isEmpty()) {
            try {
                org.json.JSONArray a = new org.json.JSONArray(oldJson);
                for (int i = 0; i < a.length(); i++) {
                    org.json.JSONObject o = a.optJSONObject(i);
                    if (o != null) old.put(o.optString("name"), o.optInt("level", 0));
                }
            } catch (Exception ignored) {
            }
        }
        org.json.JSONArray out = new org.json.JSONArray();
        for (String nm : names) {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("name", nm);
                Integer lv = old.get(nm);
                o.put("level", lv != null ? lv : levels.getOrDefault(nm, 0));
                out.put(o);
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    private ProblemRow firstUnpassed(String track) {
        List<ProblemRow> all = problemsFor(track);
        for (ProblemRow p : all) if (p.mastery < 4) return p;
        return all.isEmpty() ? null : all.get(0);
    }

    private void setPointer(String track, long problemId) {
        try {
            ContentValues v = new ContentValues();
            v.put("track", track);
            v.put("problem_id", problemId);
            v.put("updated", System.currentTimeMillis());
            getWritableDatabase().insertWithOnConflict("problem_state", null, v,
                    SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Exception ignored) {
        }
    }

    public List<ProblemRow> problemsFor(String track) {
        seedProblems();
        List<ProblemRow> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,track,gid,gname,qno,title,number,difficulty,keypoint,statement,mastery,skills,position,opening "
                        + "FROM problems WHERE track=? AND (deleted IS NULL OR deleted=0) ORDER BY position", new String[]{track})) {
            while (c.moveToNext()) out.add(readProblem(c));
        } catch (Exception ignored) {
        }
        return out;
    }

    public ProblemRow problemById(long id) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,track,gid,gname,qno,title,number,difficulty,keypoint,statement,mastery,skills,position,opening "
                        + "FROM problems WHERE _id=?", new String[]{String.valueOf(id)})) {
            if (c.moveToNext()) return readProblem(c);
        } catch (Exception ignored) {
        }
        return null;
    }

    private ProblemRow readProblem(Cursor c) {
        ProblemRow p = new ProblemRow();
        p.id = c.getLong(0);
        p.track = c.getString(1);
        p.gid = c.getString(2);
        p.gname = c.getString(3);
        p.qno = c.getString(4);
        p.title = c.getString(5);
        p.number = c.getString(6);
        p.difficulty = c.getString(7);
        p.keypoint = c.getString(8);
        p.statement = c.getString(9);
        p.mastery = c.getInt(10);
        int si = c.getColumnIndex("skills");
        p.skills = si >= 0 && !c.isNull(si) ? c.getString(si) : null;
        p.position = c.getInt(11);
        int oi = c.getColumnIndex("opening");
        p.opening = oi >= 0 && !c.isNull(oi) ? c.getString(oi) : null;
        return p;
    }

    /** 当前在跟的题（指针）。 */
    public ProblemRow currentProblem(String track) {
        seedProblems();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT problem_id FROM problem_state WHERE track=?", new String[]{track})) {
            if (c.moveToNext()) {
                long id = c.getLong(0);
                ProblemRow p = problemById(id);
                if (p != null) return p;
            }
        } catch (Exception ignored) {
        }
        ProblemRow cur = firstUnpassed(track);
        if (cur != null) setPointer(track, cur.id);
        return cur;
    }

    /** 返回 {passed, total}。 */
    public int[] problemProgress(String track) {
        List<ProblemRow> all = problemsFor(track);
        int passed = 0;
        for (ProblemRow p : all) if (p.mastery >= 4) passed++;
        return new int[]{passed, all.size()};
    }

    public void setProblemMastery(long id, int mastery) {
        try {
            ContentValues v = new ContentValues();
            v.put("mastery", mastery);
            v.put("updated", System.currentTimeMillis());
            getWritableDatabase().update("problems", v, "_id=?", new String[]{String.valueOf(id)});
        } catch (Exception ignored) {
        }
    }

    /**
     * 语音里现出的一道题：直接进题库，排在最后、并成为当前题。
     * uid 用 local/ 前缀，跨端同步按 uid 合并时不会和 Mac 的题撞车。
     */
    public long addProblem(String track, String gid, String gname, String title,
                           String keypoint, String statement, String opening) {
        try {
            String t = track == null || track.isEmpty() ? "llm" : track;
            String g = gid == null || gid.isEmpty() ? "B1" : gid;
            String gn = gname == null || gname.isEmpty() ? "注意力机制" : gname;
            SQLiteDatabase db = getWritableDatabase();
            int maxPos = 0;
            try (Cursor c = db.rawQuery("SELECT IFNULL(MAX(position),0) FROM problems", null)) {
                if (c.moveToNext()) maxPos = c.getInt(0);
            }
            int qno = 1;
            try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM problems WHERE gid=?", new String[]{g})) {
                if (c.moveToNext()) qno = c.getInt(0) + 1;
            }
            ContentValues v = new ContentValues();
            v.put("uid", "local/" + java.util.UUID.randomUUID().toString().substring(0, 10));
            v.put("track", t);
            v.put("gid", g);
            v.put("gname", gn);
            v.put("qno", String.format(Locale.US, "%02d", qno));
            v.put("title", title == null ? "" : title);
            v.put("keypoint", keypoint == null ? "" : keypoint);
            v.put("statement", statement == null ? "" : statement);
            v.put("opening", opening == null ? "" : opening);
            v.put("mastery", 0);
            v.put("skills", skillsFor(g, ""));
            v.put("deleted", 0);
            v.put("position", maxPos + 1);
            v.put("updated", System.currentTimeMillis());
            long id = db.insert("problems", null, v);
            if (id > 0) setPointer(t, id);
            return id;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 把一条待办挂到题上：点进详情就能直接开练。 */
    public void setTodoProblem(long todoId, long problemId) {
        try {
            ContentValues v = new ContentValues();
            v.put("problem_id", problemId);
            v.put("updated", System.currentTimeMillis());
            getWritableDatabase().update("todos", v, "_id=?",
                    new String[]{String.valueOf(todoId)});
        } catch (Exception ignored) {
        }
    }

    /** 这条笔记的待办全部挂到这道题上（同一条语音出的题和待办是一回事）。 */
    public int linkNoteTodos(String noteId, long problemId) {
        if (noteId == null || problemId <= 0) return 0;
        try {
            ContentValues v = new ContentValues();
            v.put("problem_id", problemId);
            // 只挂这条笔记里的"任务"本身：父级是清单（工作类待办）或空，排除它自己的子任务
            return getWritableDatabase().update("todos", v,
                    "note_id=? AND (deleted IS NULL OR deleted=0) "
                            + "AND (parent_id IS NULL OR parent_id=0 OR parent_id NOT IN "
                            + "(SELECT _id FROM todos WHERE note_id=?))",
                    new String[]{noteId, noteId});
        } catch (Exception e) {
            return 0;
        }
    }

    /** 掌握：记 mastery，指针前进到下一道未过题；返回新题（无则 null）。 */
    public ProblemRow markProblemPassed(String track, long id, int mastery) {
        setProblemMastery(id, mastery);
        return advanceProblem(track, id);
    }

    /** 跳过：不改 mastery，指针前进。 */
    public ProblemRow skipProblem(String track, long id) {
        return advanceProblem(track, id);
    }

    /** 指针前进到 fromId 之后的下一道 mastery<4（循环）；找不到返回 null。 */
    public ProblemRow advanceProblem(String track, long fromId) {
        List<ProblemRow> all = problemsFor(track);
        if (all.isEmpty()) return null;
        int start = -1;
        for (int i = 0; i < all.size(); i++) if (all.get(i).id == fromId) { start = i; break; }
        if (start < 0) start = 0;
        for (int k = 1; k <= all.size(); k++) {
            ProblemRow p = all.get((start + k) % all.size());
            if (p.mastery < 4) {
                setPointer(track, p.id);
                return p;
            }
        }
        return null;
    }

    /** 面试进度快照（给 Mac 同步）。 */
    public org.json.JSONObject interviewProgressJson() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            for (String t : new String[]{"leetcode", "llm"}) {
                List<ProblemRow> all = problemsFor(t);
                ProblemRow cur = currentProblem(t);
                org.json.JSONObject tr = new org.json.JSONObject();
                int passed = 0;
                org.json.JSONArray arr = new org.json.JSONArray();
                for (ProblemRow p : all) {
                    if (p.mastery >= 4) passed++;
                    org.json.JSONObject q = new org.json.JSONObject();
                    q.put("gid", p.gid == null ? "" : p.gid);
                    q.put("title", p.title == null ? "" : p.title);
                    q.put("number", p.number == null ? "" : p.number);
                    q.put("mastery", p.mastery);
                    arr.put(q);
                }
                tr.put("passed", passed);
                tr.put("total", all.size());
                tr.put("current", cur == null ? "" : (cur.title == null ? "" : cur.title));
                tr.put("problems", arr);
                o.put(t, tr);
            }
            o.put("updated", System.currentTimeMillis());
        } catch (Exception ignored) {
        }
        return o;
    }

    public long addTodo(String text, String project, String due, long parentId, String status) {
        try {
            ContentValues v = new ContentValues();
            v.put("text", text);
            v.put("project", project);
            v.put("due", due);
            v.put("parent_id", parentId > 0 ? parentId : null);
            v.put("status", status == null ? "open" : status);
            long now = System.currentTimeMillis();
            v.put("created", now);
            v.put("updated", now);
            if (parentId <= 0 && "收件箱".equals(project)) {
                v.put("board", 1);
                v.put("board_at", now);
            }
            v.put("uid", java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12));
            return getWritableDatabase().insert("todos", null, v);
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 按关键词改待办的文字（语音说「标题改成 X」）。
     * 匹配到多条时只认唯一还没完成的那条；否则不动，避免改错。
     * 返回改后的标题，没改成返回 null。
     */
    public String renameTodoLike(String match, String text) {
        if (match == null || match.trim().isEmpty()) return null;
        if (text == null || text.trim().isEmpty()) return null;
        try {
            String k = match.trim().replace("'", "''");
            java.util.List<long[]> hits = new java.util.ArrayList<>();
            try (Cursor c = getReadableDatabase().rawQuery(
                    "SELECT _id, (status='open') FROM todos WHERE (deleted IS NULL OR deleted=0) "
                            + "AND text LIKE '%" + k + "%' LIMIT 20", null)) {
                while (c.moveToNext()) hits.add(new long[]{c.getLong(0), c.getInt(1)});
            }
            if (hits.size() > 1) {                       // 多条：优先只留未完成的
                java.util.List<long[]> open = new java.util.ArrayList<>();
                for (long[] h : hits) if (h[1] == 1) open.add(h);
                if (open.size() == 1) hits = open;
                else return null;
            }
            if (hits.isEmpty()) return null;
            long id = hits.get(0)[0];
            ContentValues v = new ContentValues();
            v.put("text", text.trim());
            v.put("updated", System.currentTimeMillis());
            getWritableDatabase().update("todos", v, "_id=?", new String[]{String.valueOf(id)});
            return text.trim();
        } catch (Exception e) {
            return null;
        }
    }

    /** 按关键词改题目标题；同样要求唯一命中。返回改后的标题。 */
    public String renameProblemLike(String match, String title) {
        if (match == null || match.trim().isEmpty()) return null;
        if (title == null || title.trim().isEmpty()) return null;
        try {
            String k = match.trim().replace("'", "''");
            java.util.List<Long> hits = new java.util.ArrayList<>();
            try (Cursor c = getReadableDatabase().rawQuery(
                    "SELECT _id FROM problems WHERE (deleted IS NULL OR deleted=0) "
                            + "AND title LIKE '%" + k + "%' LIMIT 20", null)) {
                while (c.moveToNext()) hits.add(c.getLong(0));
            }
            if (hits.size() != 1) return null;
            ContentValues v = new ContentValues();
            v.put("title", title.trim());
            v.put("updated", System.currentTimeMillis());
            getWritableDatabase().update("problems", v, "_id=?",
                    new String[]{String.valueOf(hits.get(0))});
            return title.trim();
        } catch (Exception e) {
            return null;
        }
    }

    public void setTodoStatus(long id, String status) {
        try {
            ContentValues v = new ContentValues();
            v.put("status", status);
            long now = System.currentTimeMillis();
            v.put("done_at", "done".equals(status) ? now : null);
            v.put("updated", now);
            getWritableDatabase().update("todos", v, "_id=?", new String[]{String.valueOf(id)});
        } catch (Exception ignored) {
        }
    }

    /** 主任务连同子任务一起改状态，保证结构完整。 */
    public void setTodoStatusDeep(long id, String status) {
        setTodoStatus(id, status);
        try {
            ContentValues v = new ContentValues();
            long now = System.currentTimeMillis();
            v.put("status", status);
            v.put("done_at", "done".equals(status) ? now : null);
            v.put("updated", now);
            getWritableDatabase().update("todos", v, "parent_id=?", new String[]{String.valueOf(id)});
        } catch (Exception ignored) {
        }
    }
    public void deleteTodo(long id) {
        try {
            long now = System.currentTimeMillis();
            ContentValues v = new ContentValues();
            v.put("deleted", 1);
            v.put("updated", now);
            getWritableDatabase().update("todos", v, "_id=? OR parent_id=?",
                    new String[]{String.valueOf(id), String.valueOf(id)});
        } catch (Exception ignored) {
        }
    }

    private List<TodoRow> todoRows(String sql) {
        List<TodoRow> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(sql, null)) {
            while (c.moveToNext()) {
                TodoRow r = new TodoRow();
                r.id = c.getLong(0);
                r.text = c.getString(1) == null ? "" : c.getString(1);
                r.due = c.getString(2) == null ? "" : c.getString(2);
                r.project = c.getString(3) == null ? "" : c.getString(3);
                r.parentId = c.isNull(4) ? 0 : c.getLong(4);
                r.doneAt = c.isNull(5) ? 0 : c.getLong(5);
                r.status = c.getString(6) == null ? "open" : c.getString(6);
                r.board = c.getColumnCount() > 7 && !c.isNull(7) && c.getInt(7) == 1;
                r.problemId = c.getColumnCount() > 8 && !c.isNull(8) ? c.getLong(8) : 0;
                out.add(r);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public List<String> openTodos(int limit) {
        List<String> out = new ArrayList<>();
        String sql = "SELECT text, due FROM todos WHERE status='open' AND (deleted IS NULL OR deleted=0) ORDER BY due IS NULL, due LIMIT " + limit;
        try (Cursor c = getReadableDatabase().rawQuery(sql, null)) {
            while (c.moveToNext()) {
                String due = c.getString(1);
                out.add("- " + c.getString(0) + (due == null || due.isEmpty() ? "" : "（" + due + "）"));
            }
        }
        return out;
    }

    /** 单条笔记的完整信息（详情弹窗用）。 */
    public org.json.JSONObject noteJson(String id) throws Exception {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,created,wav,text,summary,reply,engine FROM notes WHERE id=?",
                new String[]{id})) {
            if (!c.moveToNext()) return null;
            return new org.json.JSONObject()
                    .put("id", c.getString(0))
                    .put("created", c.getLong(1))
                    .put("wav", c.getString(2) == null ? "" : c.getString(2))
                    .put("text", c.getString(3) == null ? "" : c.getString(3))
                    .put("summary", c.getString(4) == null ? "" : c.getString(4))
                    .put("reply", c.getString(5) == null ? "" : c.getString(5))
                    .put("engine", c.getString(6) == null ? "" : c.getString(6));
        }
    }

    /** 记一条对话（继续对话的历史）。 */
    public void addMessage(String noteId, String role, String text) {
        if (noteId == null || text == null || text.trim().isEmpty()) return;
        try {
            ContentValues v = new ContentValues();
            v.put("note_id", noteId);
            v.put("role", role);
            v.put("text", text.trim());
            v.put("created", System.currentTimeMillis());
            getWritableDatabase().insert("messages", null, v);
        } catch (Exception ignored) {
        }
    }

    /** 某条笔记的对话历史，元素为 {role, text}。 */    /** 自 sinceTs 起有改动的 todo，打包成同步 ops（含删除标记）。 */
    public org.json.JSONArray dirtyOps(long sinceTs) {
        org.json.JSONArray arr = new org.json.JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT uid,text,status,project,due,parent_id,deleted,updated FROM todos "
                        + "WHERE updated IS NOT NULL AND updated>?", new String[]{String.valueOf(sinceTs)})) {
            while (c.moveToNext()) {
                String uid = c.getString(0);
                if (uid == null || uid.isEmpty()) continue;
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("uid", uid);
                o.put("text", c.getString(1) == null ? "" : c.getString(1));
                o.put("status", c.getString(2) == null ? "open" : c.getString(2));
                o.put("project", c.getString(3) == null ? "" : c.getString(3));
                o.put("due", c.getString(4) == null ? "" : c.getString(4));
                long pid = c.isNull(5) ? 0 : c.getLong(5);
                if (pid > 0) {
                    String pu = uidOf(pid);
                    if (!pu.isEmpty()) o.put("parent", pu);
                }
                o.put("deleted", !c.isNull(6) && c.getInt(6) == 1);
                o.put("updated", c.getLong(7));
                arr.put(o);
            }
        } catch (Exception ignored) {
        }
        return arr;
    }

    public String todoUid(long id) {
        return uidOf(id);
    }

    private String uidOf(long id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT uid FROM todos WHERE _id=?",
                new String[]{String.valueOf(id)})) {
            if (c.moveToNext()) return c.getString(0) == null ? "" : c.getString(0);
        } catch (Exception ignored) {
        }
        return "";
    }

    private boolean isDeleted(long id) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT IFNULL(deleted,0) FROM todos WHERE _id=?", new String[]{String.valueOf(id)})) {
            if (c.moveToNext()) return c.getInt(0) == 1;
        } catch (Exception ignored) {
        }
        return false;
    }


    /** 应用 Mac 合并后的全量文档（按 uid + updated 做 last-writer-wins）。 */
    public int applyRemoteDoc(org.json.JSONArray items) {
        int changed = 0;
        if (items == null) return 0;
        try {
            java.util.Map<String, Long> byUid = new java.util.HashMap<>();
            try (Cursor c = getReadableDatabase().rawQuery("SELECT uid,_id FROM todos WHERE uid IS NOT NULL", null)) {
                while (c.moveToNext()) byUid.put(c.getString(0), c.getLong(1));
            }
            for (int i = 0; i < items.length(); i++) {
                org.json.JSONObject o = items.optJSONObject(i);
                if (o == null) continue;
                String uid = o.optString("uid", "");
                if (uid.isEmpty()) continue;
                long updated = o.optLong("updated", 0);
                boolean deleted = o.optBoolean("deleted", false);
                Long localId = byUid.get(uid);
                long localUpdated = 0;
                if (localId != null) {
                    try (Cursor c = getReadableDatabase().rawQuery(
                            "SELECT updated FROM todos WHERE _id=?", new String[]{String.valueOf(localId)})) {
                        if (c.moveToNext()) localUpdated = c.isNull(0) ? 0 : c.getLong(0);
                    }
                }
                if (localId != null && localUpdated >= updated) continue;   // 本机更新，跳过
                ContentValues v = new ContentValues();
                v.put("text", o.optString("text", ""));
                v.put("status", o.optString("status", "open"));
                v.put("project", o.optString("project", ""));
                v.put("due", o.optString("due", ""));
                v.put("uid", uid);
                v.put("updated", updated);
                v.put("deleted", deleted ? 1 : 0);
                if (deleted) {
                    v.put("status", "done");
                }
                if (localId == null) {
                    v.put("created", System.currentTimeMillis());
                    getWritableDatabase().insert("todos", null, v);
                } else {
                    getWritableDatabase().update("todos", v, "_id=?", new String[]{String.valueOf(localId)});
                }
                changed++;
            }
            // 第二遍：把 parent uid 映射成 parent_id
            try (Cursor c = getReadableDatabase().rawQuery("SELECT uid,_id FROM todos WHERE uid IS NOT NULL", null)) {
                while (c.moveToNext()) byUid.put(c.getString(0), c.getLong(1));
            }
            for (int i = 0; i < items.length(); i++) {
                org.json.JSONObject o = items.optJSONObject(i);
                if (o == null) continue;
                String pu = o.optString("parent", "");
                if (pu.isEmpty()) continue;
                Long child = byUid.get(o.optString("uid", ""));
                Long parent = byUid.get(pu);
                if (child == null || parent == null) continue;
                // 父任务已经被删了就别再挂回去：否则子任务变成孤儿、在看板上直接消失
                if (isDeleted(parent)) {
                    ContentValues clear = new ContentValues();
                    clear.putNull("parent_id");
                    getWritableDatabase().update("todos", clear, "_id=? AND IFNULL(parent_id,0)=?",
                            new String[]{String.valueOf(child), String.valueOf(parent)});
                    continue;
                }
                ContentValues v = new ContentValues();
                v.put("parent_id", parent);
                getWritableDatabase().update("todos", v, "_id=?", new String[]{String.valueOf(child)});
            }
            // 第三遍：同步电脑/Orca 端准备好的材料（todo_items）
            for (int i = 0; i < items.length(); i++) {
                org.json.JSONObject o = items.optJSONObject(i);
                if (o == null) continue;
                org.json.JSONArray remoteItems = o.optJSONArray("items");
                if (remoteItems == null || remoteItems.length() == 0) continue;
                Long todoId = byUid.get(o.optString("uid", ""));
                if (todoId == null) continue;
                for (int j = 0; j < remoteItems.length(); j++) {
                    org.json.JSONObject it = remoteItems.optJSONObject(j);
                    if (it == null) continue;
                    String kind = it.optString("kind", "note");
                    String title = it.optString("title", "");
                    String url = it.optString("url", "");
                    String body = it.optString("body", "");
                    long created = it.optLong("created", 0);
                    if (upsertRemoteTodoItem(todoId, kind, title, url, body, created)) {
                        changed++;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return changed;
    }

    private boolean upsertRemoteTodoItem(long todoId, String kind, String title, String url,
                                         String body, long created) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            try (Cursor c = db.rawQuery(
                    "SELECT _id, IFNULL(body,'') FROM todo_items "
                            + "WHERE todo_id=? AND IFNULL(kind,'')=? AND IFNULL(title,'')=? "
                            + "AND IFNULL(url,'')=? AND IFNULL(deleted,0)=0 LIMIT 1",
                    new String[]{String.valueOf(todoId), kind, title, url})) {
                if (c.moveToNext()) {
                    long existingId = c.getLong(0);
                    String oldBody = c.getString(1);
                    if (!oldBody.equals(body)) {
                        ContentValues uv = new ContentValues();
                        uv.put("body", body);
                        db.update("todo_items", uv, "_id=?", new String[]{String.valueOf(existingId)});
                        return true;
                    }
                    return false;
                }
            }
            ContentValues v = new ContentValues();
            v.put("todo_id", todoId);
            v.put("kind", kind);
            v.put("title", title);
            v.put("url", url);
            v.put("body", body);
            v.put("path", "");
            v.put("mime", "");
            v.put("created", created > 0 ? created : System.currentTimeMillis());
            return db.insert("todo_items", null, v) > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 清掉连续重复的消息（历史遗留）。 */
    public int dedupeMessages(String noteId) {
        int removed = 0;
        try {
            java.util.List<Long> dup = new java.util.ArrayList<>();
            try (Cursor c = getReadableDatabase().rawQuery(
                    "SELECT _id, role, body FROM messages WHERE note_id=? ORDER BY _id",
                    new String[]{noteId})) {
                String lastRole = "", lastBody = "";
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    String role = c.getString(1), body = c.getString(2);
                    if (role.equals(lastRole) && body.equals(lastBody)) {
                        dup.add(id);
                    } else {
                        lastRole = role;
                        lastBody = body;
                    }
                }
            }
            for (Long id : dup) {
                getWritableDatabase().delete("messages", "_id=?", new String[]{String.valueOf(id)});
                removed++;
            }
        } catch (Exception ignored) {
        }
        return removed;
    }

    public java.util.List<String[]> messagesFor(String noteId) {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT role,text FROM messages WHERE note_id=? ORDER BY created, _id",
                new String[]{noteId})) {
            while (c.moveToNext()) out.add(new String[]{c.getString(0), c.getString(1)});
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 给一条已有笔记追加补充内容（用于"继续对话"）。 */
    public void appendToNote(String id, String add) {
        if (add == null || add.trim().isEmpty()) return;
        try {
            String old = null;
            try (Cursor c = getReadableDatabase().rawQuery(
                    "SELECT text FROM notes WHERE id=?", new String[]{id})) {
                if (c.moveToNext()) old = c.getString(0);
            }
            if (old == null) return;
            String merged = old.trim() + "\n" + add.trim();
            getWritableDatabase().execSQL("UPDATE notes SET text=? WHERE id=?",
                    new Object[]{merged, id});
            indexNote(id, merged);
        } catch (Exception ignored) {
        }
    }

    /** 某条笔记抽出的账本条目，形如 "摄入 800 kcal（估算）"。 */
    public java.util.List<String> ledgerLinesFor(String noteId) {
        java.util.List<String> out = new java.util.ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT type,value,unit,label,estimated FROM ledger WHERE note_id=? ORDER BY ts",
                new String[]{noteId})) {
            while (c.moveToNext()) {
                String type = c.getString(0);
                double v = c.getDouble(1);
                String unit = c.getString(2) == null ? "" : c.getString(2);
                String label = c.getString(3) == null ? "" : c.getString(3);
                boolean est = c.getInt(4) == 1;
                String name = "calorie_in".equals(type) ? "摄入"
                        : "calorie_out".equals(type) ? "消耗"
                        : "exercise".equals(type) ? "运动"
                        : "weight".equals(type) ? "体重" : type;
                out.add(name + " " + (v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v))
                        + " " + unit + (label.isEmpty() ? "" : " · " + label) + (est ? "（估算）" : ""));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public java.util.List<String> todosFor(String noteId) {
        java.util.List<String> out = new java.util.ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT text FROM todos WHERE note_id=? ORDER BY created", new String[]{noteId})) {
            while (c.moveToNext()) out.add(c.getString(0));
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 撤回：按 wav 文件名删掉这条笔记及其账本/待办/全文索引。 */
    public boolean deleteByWav(String wavName) {
        if (wavName == null || wavName.isEmpty()) return false;
        // wav 列存的是完整路径，调用方可能只给文件名：两种都匹配
        try (Cursor c = getWritableDatabase().rawQuery(
                "SELECT rowid,id FROM notes WHERE wav=? OR wav LIKE ?",
                new String[]{wavName, "%/" + wavName})) {
            if (!c.moveToNext()) return false;
            long rowid = c.getLong(0);
            String id = c.getString(1);
            android.database.sqlite.SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                db.execSQL("DELETE FROM ledger WHERE note_id=?", new Object[]{id});
                db.execSQL("DELETE FROM todos WHERE note_id=?", new Object[]{id});
                db.execSQL("DELETE FROM notes WHERE rowid=?", new Object[]{rowid});
                db.execSQL("DELETE FROM notes_fts WHERE note_rowid=?", new Object[]{rowid});
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 全文检索笔记（FTS4）。 */
    public List<String> search(String query, int limit) {
        List<String> out = new ArrayList<>();
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return out;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT n.id, n.text FROM notes n JOIN notes_fts f ON n.rowid=f.note_rowid " +
                        "WHERE notes_fts MATCH ? LIMIT " + limit, new String[]{q})) {
            while (c.moveToNext()) out.add(c.getString(0) + " · " + shorten(c.getString(1)));
        } catch (Exception e) {
            // 查询语法不合法时退回 LIKE
            try (Cursor c = getReadableDatabase().rawQuery(
                    "SELECT id, text FROM notes WHERE text LIKE ? LIMIT " + limit,
                    new String[]{"%" + q + "%"})) {
                while (c.moveToNext()) out.add(c.getString(0) + " · " + shorten(c.getString(1)));
            }
        }
        return out;
    }

    /** 用 notes 的 rowid 作为 FTS docid，保证能 join 回去。 */
    public void indexNote(String noteId, String text) {
        SQLiteDatabase db = getWritableDatabase();
        long rowid = -1;
        try (Cursor c = db.rawQuery("SELECT rowid FROM notes WHERE id=?", new String[]{noteId})) {
            if (c.moveToFirst()) rowid = c.getLong(0);
        }
        if (rowid < 0) return;
        db.execSQL("DELETE FROM notes_fts WHERE note_rowid=?", new Object[]{rowid});
        db.execSQL("INSERT INTO notes_fts(note_rowid, text) VALUES(?, ?)", new Object[]{rowid, text});
    }

    public void resetFts() {
        getWritableDatabase().execSQL("DELETE FROM notes_fts");
    }

    private static String shorten(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ');
        return t.length() <= 40 ? t : t.substring(0, 40) + "…";
    }

    private static String trim(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    private static String formatType(String type) {
        switch (type) {
            case "calorie_in": return "摄入";
            case "calorie_out": return "消耗";
            case "exercise": return "运动";
            case "weight": return "体重";
            default: return type;
        }
    }

    /** 给自定义视图用的明细（JSON）。 */
    public List<org.json.JSONObject> ledgerJson(long from, long to, String type) throws Exception {
        List<org.json.JSONObject> out = new ArrayList<>();
        String sql = "SELECT ts,type,value,unit,label,estimated FROM ledger WHERE ts>=? AND ts<?"
                + (type == null || type.isEmpty() ? "" : " AND type=?") + " ORDER BY ts";
        String[] args = type == null || type.isEmpty()
                ? new String[]{String.valueOf(from), String.valueOf(to)}
                : new String[]{String.valueOf(from), String.valueOf(to), type};
        try (Cursor c = getReadableDatabase().rawQuery(sql, args)) {
            while (c.moveToNext()) {
                out.add(new org.json.JSONObject()
                        .put("ts", c.getLong(0))
                        .put("type", c.getString(1))
                        .put("value", c.getDouble(2))
                        .put("unit", c.getString(3))
                        .put("label", c.getString(4))
                        .put("estimated", c.getInt(5) == 1));
            }
        }
        return out;
    }

    /** 最近 N 天按本地日期聚合的收支，用于趋势图。 */
    /** 库里出现过的记录类型统计，用于告诉生成器"现在有哪些数据可用"。 */
    public List<String> ledgerTypes() throws Exception {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT type,unit,COUNT(*) FROM ledger GROUP BY type,unit ORDER BY COUNT(*) DESC", null)) {
            while (c.moveToNext()) {
                out.add(c.getString(0) + " / " + (c.getString(1) == null ? "" : c.getString(1))
                        + " / " + c.getInt(2) + " 条");
            }
        }
        return out;
    }

    /** 数据规模概览，给生成器做上下文。 */
    public String dbSummary() {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT (SELECT COUNT(*) FROM notes),(SELECT COUNT(*) FROM ledger),"
                        + "(SELECT MIN(created) FROM notes),(SELECT MAX(created) FROM notes)", null)) {
            if (!c.moveToNext()) return "";
            java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault());
            long min = c.getLong(2), max = c.getLong(3);
            String span = min == 0 ? "无" : fmt.format(new java.util.Date(min)) + " ~ " + fmt.format(new java.util.Date(max));
            return "笔记 " + c.getInt(0) + " 条 / 明细 " + c.getInt(1) + " 条 / 时间跨度 " + span;
        } catch (Exception e) {
            return "";
        }
    }

    /** meal 列优先（早/中/晚），空则按小时兜底：<10 早，10-15 中，>=15 晚。 */
    private static int mealIndex(String meal, int hour) {
        if (meal != null) {
            if (meal.contains("早")) return 0;
            if (meal.contains("中") || meal.contains("午")) return 1;
            if (meal.contains("晚") || meal.contains("夜")) return 2;
        }
        return hour < 10 ? 0 : hour < 15 ? 1 : 2;
    }

    /** 最近 N 天，按早/中/晚统计摄入热量。 */
    public List<org.json.JSONObject> mealTotals(int days) throws Exception {
        return mealTotalsWindow(0, days);
    }

    /**
     * 以「往前 daysAgoEnd 天」为窗口末尾，取 days 天（0 = 截止到今天）。
     * 周视图左右翻动就靠它。
     */
    public List<org.json.JSONObject> mealTotalsWindow(int daysAgoEnd, int days) throws Exception {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long todayStart = cal.getTimeInMillis() - daysAgoEnd * 86_400_000L;
        long from = todayStart - (days - 1) * 86_400_000L;
        long to = todayStart + 86_400_000L;

        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd",
                java.util.Locale.getDefault());
        java.util.LinkedHashMap<String, double[]> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < days; i++) {
            map.put(fmt.format(new java.util.Date(from + i * 86_400_000L)),
                    new double[]{0, 0, 0, 0, 0});
        }
        java.util.Calendar c2 = java.util.Calendar.getInstance();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts,type,value,meal FROM ledger WHERE ts>=? AND ts<? ORDER BY ts",
                new String[]{String.valueOf(from), String.valueOf(to)})) {
            while (c.moveToNext()) {
                long ts = c.getLong(0);
                String type = c.getString(1);
                double v = c.getDouble(2);
                String meal = c.isNull(3) ? null : c.getString(3);
                String day = fmt.format(new java.util.Date(ts));
                double[] m = map.get(day);
                if (m == null) continue;
                c2.setTimeInMillis(ts);
                int hour = c2.get(java.util.Calendar.HOUR_OF_DAY);
                if ("calorie_in".equals(type)) {
                    int mi = mealIndex(meal, hour);
                    m[mi] += v;
                } else if ("calorie_out".equals(type) || "exercise".equals(type)) {
                    m[3] += v;                             // 消耗
                }
            }
        }
        List<org.json.JSONObject> out = new ArrayList<>();
        for (Map.Entry<String, double[]> e : map.entrySet()) {
            out.add(new org.json.JSONObject()
                    .put("date", e.getKey())
                    .put("b", Math.round(e.getValue()[0]))
                    .put("l", Math.round(e.getValue()[1]))
                    .put("d", Math.round(e.getValue()[2]))
                    .put("out", Math.round(e.getValue()[3])));
        }
        return out;
    }

    /** 今天按餐次的三大营养素：result[meal][nutrient]，meal=0早/1中/2晚，nutrient=0蛋白/1碳水/2脂肪。 */
    public double[][] macrosTodayByMeal() {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long from = cal.getTimeInMillis();
        double[][] out = new double[3][3];
        java.util.Calendar c2 = java.util.Calendar.getInstance();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts,p,c,f,meal FROM ledger WHERE type='calorie_in' AND ts>=?",
                new String[]{String.valueOf(from)})) {
            while (c.moveToNext()) {
                c2.setTimeInMillis(c.getLong(0));
                int hour = c2.get(java.util.Calendar.HOUR_OF_DAY);
                String meal = c.isNull(4) ? null : c.getString(4);
                int mi = mealIndex(meal, hour);
                out[mi][0] += c.getDouble(1);
                out[mi][1] += c.getDouble(2);
                out[mi][2] += c.getDouble(3);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 今天的三大营养素摄入 {蛋白, 碳水, 脂肪}（克）。 */
    public double[] macrosToday() {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long from = cal.getTimeInMillis();
        double[] out = new double[3];
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT SUM(p),SUM(c),SUM(f) FROM ledger WHERE type='calorie_in' AND ts>=?",
                new String[]{String.valueOf(from)})) {
            if (c.moveToNext()) {
                out[0] = c.getDouble(0);
                out[1] = c.getDouble(1);
                out[2] = c.getDouble(2);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public List<org.json.JSONObject> dailyTotals(int days) throws Exception {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long todayStart = cal.getTimeInMillis();
        long from = todayStart - (days - 1) * 86_400_000L;
        long to = todayStart + 86_400_000L;

        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd",
                java.util.Locale.getDefault());
        java.util.LinkedHashMap<String, double[]> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < days; i++) {
            map.put(fmt.format(new java.util.Date(from + i * 86_400_000L)), new double[]{0, 0});
        }
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts,type,value FROM ledger WHERE ts>=? AND ts<? ORDER BY ts",
                new String[]{String.valueOf(from), String.valueOf(to)})) {
            while (c.moveToNext()) {
                String day = fmt.format(new java.util.Date(c.getLong(0)));
                double[] v = map.get(day);
                if (v == null) continue;
                String type = c.getString(1);
                if ("calorie_in".equals(type)) v[0] += c.getDouble(2);
                else if ("calorie_out".equals(type)) v[1] += c.getDouble(2);
            }
        }
        List<org.json.JSONObject> out = new ArrayList<>();
        for (Map.Entry<String, double[]> e : map.entrySet()) {
            out.add(new org.json.JSONObject().put("date", e.getKey())
                    .put("in", Math.round(e.getValue()[0]))
                    .put("out", Math.round(e.getValue()[1])));
        }
        return out;
    }

    public List<org.json.JSONObject> recentNotesJson(int limit) throws Exception {
        List<org.json.JSONObject> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id,created,summary,text,reply,wav FROM notes ORDER BY created DESC LIMIT " + limit, null)) {
            while (c.moveToNext()) {
                out.add(new org.json.JSONObject()
                        .put("id", c.getString(0))
                        .put("created", c.getLong(1))
                        .put("summary", c.getString(2) == null ? "" : c.getString(2))
                        .put("text", c.getString(3) == null ? "" : c.getString(3))
                        .put("reply", c.getString(4) == null ? "" : c.getString(4))
                        .put("wav", c.getString(5) == null ? "" : c.getString(5)));
            }
        }
        return out;
    }

    public static class LedgerEvent {
        public long ts;
        public String type;
        public double value;
        public String unit;
        public String label;
        public String meal;                 // 早 / 中 / 晚 / 空
        public boolean estimated;
        public double protein, carb, fat;   // 克
    }

    public static class Todo {
        public String text;
        public String due;
        public String project = "";                 // 生活 / 工作 / 健康
        public List<Todo> children = new ArrayList<>();

        public Todo(String text, String due) {
            this.text = text;
            this.due = due;
        }

        public Todo(String text, String due, String project) {
            this.text = text;
            this.due = due;
            this.project = project;
        }
    }
}
