#!/usr/bin/env python3
"""任务中转站：笔记同步 + 多 Agent 派活。只用标准库。"""
import contextlib, hmac, json, os, sqlite3, subprocess, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

DB = os.environ.get("TASKHUB_DB", "/opt/taskhub/tasks.db")
TOKEN = os.environ.get("TASKHUB_TOKEN", "")
PORT = int(os.environ.get("TASKHUB_PORT", "8090"))
ONLINE_SECS = 120
MAX_BODY_BYTES = int(os.environ.get("TASKHUB_MAX_BODY", str(10 * 1024 * 1024)))


class BodyTooLargeError(Exception):
    pass


class BadBodyError(Exception):
    pass


_market_lock = threading.Lock()
_market_proc = None


def _trigger_market_refresh():
    """异步触发行情刷新并用守护线程回收子进程，避免僵尸进程堆积与重复并发。"""
    global _market_proc
    with _market_lock:
        if _market_proc is not None and _market_proc.poll() is None:
            return False
        proc = subprocess.Popen(["/opt/taskhub/market.py"], close_fds=True)
        _market_proc = proc

    def _reap(p):
        try:
            p.wait()
        except Exception:
            pass

    threading.Thread(target=_reap, args=(proc,), daemon=True).start()
    return True


@contextlib.contextmanager
def conn():
    """每次请求打开独立连接，退出时自动提交/回滚并关闭连接。"""
    c = sqlite3.connect(DB, timeout=10)
    c.row_factory = sqlite3.Row
    try:
        with c:
            yield c
    finally:
        c.close()


def init_db():
    """服务启动时一次性建表与增量迁移。"""
    db_dir = os.path.dirname(DB)
    if db_dir:
        os.makedirs(db_dir, exist_ok=True)
    with conn() as c:
        c.execute("""CREATE TABLE IF NOT EXISTS tasks(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            created TEXT NOT NULL,
            source TEXT,
            kind TEXT,
            text TEXT NOT NULL,
            meta TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS rules(
            id INTEGER PRIMARY KEY,
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS alerts(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER,
            text TEXT,
            seen INTEGER DEFAULT 0
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS capture_notes(
            note_id TEXT PRIMARY KEY,
            why TEXT,
            tags TEXT,
            updated INTEGER
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS ask_jobs(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            note_id TEXT,
            question TEXT,
            status TEXT DEFAULT 'pending',
            answer TEXT,
            created INTEGER,
            updated INTEGER
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS fetch_jobs(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            note_id TEXT,
            url TEXT,
            status TEXT DEFAULT 'pending',
            created INTEGER,
            updated INTEGER,
            result TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS advice(
            id INTEGER PRIMARY KEY,
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS strategy(
            id INTEGER PRIMARY KEY,
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS review(
            id INTEGER PRIMARY KEY,
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS skill(
            id INTEGER PRIMARY KEY,
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS virtual_pos(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS watchlist(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS holdings(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS market(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS interview_progress(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS bookmarks_bank(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS bookmarks_mine(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS problem_bank(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS todos_snapshot(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS todos_ops(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER,
            body TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS todos_doc(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS todos_inbox(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER,
            text TEXT,
            project TEXT,
            acked INTEGER DEFAULT 0
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS context_store(
            id INTEGER PRIMARY KEY CHECK (id = 1),
            ts INTEGER,
            text TEXT
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS usage(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER,
            source TEXT,
            feature TEXT,
            project TEXT,
            model TEXT,
            prompt INTEGER,
            completion INTEGER,
            total INTEGER
        )""")
        c.execute("""CREATE TABLE IF NOT EXISTS agents(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT UNIQUE,
            role TEXT,
            runtime TEXT,
            last_seen INTEGER
        )""")
        # 增量加列（老库也能用）
        cols = {r[1] for r in c.execute("PRAGMA table_info(tasks)")}
        for col, decl in [("session", "TEXT"), ("assignee", "TEXT"),
                          ("status", "TEXT DEFAULT 'queued'"),
                          ("result", "TEXT"), ("claimed_at", "TEXT"), ("agent", "TEXT")]:
            if col not in cols:
                c.execute("ALTER TABLE tasks ADD COLUMN %s %s" % (col, decl))


def now_iso():
    return time.strftime("%Y-%m-%dT%H:%M:%S%z")


class H(BaseHTTPRequestHandler):
    server_version = "TaskHub/0.2"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        print("%s %s" % (self.address_string(), fmt % args), flush=True)

    def _json(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _auth(self):
        got = self.headers.get("X-Token") or parse_qs(urlparse(self.path).query).get("token", [""])[0]
        if not TOKEN or not hmac.compare_digest(got, TOKEN):
            self._json(401, {"error": "bad token"})
            return False
        return True

    def _body(self):
        raw_len = self.headers.get("Content-Length")
        if raw_len is None or raw_len == "":
            n = 0
        else:
            try:
                n = int(raw_len)
            except ValueError:
                raise BadBodyError("invalid Content-Length")
        if n < 0:
            raise BadBodyError("negative Content-Length")
        if n > MAX_BODY_BYTES:
            raise BodyTooLargeError("body too large (max %d bytes)" % MAX_BODY_BYTES)
        raw = self.rfile.read(n) if n else b""
        if not raw:
            return {}
        try:
            data = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError, ValueError) as e:
            raise BadBodyError("bad json: %s" % e)
        if not isinstance(data, dict):
            raise BadBodyError("json body must be an object")
        return data

    # ---------- GET ----------
    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        if u.path == "/health":
            return self._json(200, {"ok": True, "ts": int(time.time())})
        if not self._auth():
            return

        if u.path == "/pull":          # 笔记同步（Mac 拉）
            after = int(q.get("after", ["0"])[0])
            limit = min(int(q.get("limit", ["50"])[0]), 200)
            with conn() as c:
                rows = c.execute(
                    "SELECT id,created,source,kind,text,meta FROM tasks "
                    "WHERE id>? AND (kind IS NULL OR kind<>'task') ORDER BY id LIMIT ?",
                    (after, limit)).fetchall()
                total, = c.execute("SELECT COUNT(*) FROM tasks").fetchone()
            items = [{"id": r["id"], "created": r["created"], "source": r["source"],
                      "kind": r["kind"], "text": r["text"],
                      "meta": json.loads(r["meta"]) if r["meta"] else None} for r in rows]
            return self._json(200, {"items": items,
                                    "cursor": items[-1]["id"] if items else after,
                                    "total": total})

        if u.path == "/agents":
            with conn() as c:
                rows = c.execute("SELECT * FROM agents ORDER BY id").fetchall()
            now = int(time.time())
            return self._json(200, {"agents": [
                {"id": r["id"], "name": r["name"], "role": r["role"],
                 "runtime": r["runtime"], "online": (now - (r["last_seen"] or 0)) < ONLINE_SECS}
                for r in rows]})

        if u.path == "/claim":         # Agent 领活
            agent = q.get("agent", [""])[0]
            if not agent:
                return self._json(400, {"error": "agent required"})
            with conn() as c:
                c.execute("UPDATE agents SET last_seen=? WHERE name=?",
                          (int(time.time()), agent))
                # 回收卡住的任务：claimed/running 超过 10 分钟没动静就重新排队
                c.execute("UPDATE tasks SET status='queued', agent=NULL WHERE status IN ('claimed','running') "
                          "AND claimed_at < ?",
                          (time.strftime("%Y-%m-%dT%H:%M:%S%z", time.localtime(time.time() - 600)),))
                row = c.execute(
                    "SELECT * FROM tasks WHERE status='queued' AND (assignee=? OR assignee='any') "
                    "ORDER BY id LIMIT 1", (agent,)).fetchone()
                if not row:
                    return self._json(200, {"task": None})
                c.execute("UPDATE tasks SET status='claimed', agent=?, claimed_at=? WHERE id=?",
                          (agent, now_iso(), row["id"]))
            return self._json(200, {"task": {"id": row["id"], "text": row["text"],
                                             "created": row["created"],
                                             "meta": json.loads(row["meta"]) if row["meta"] else None}})

        if u.path == "/rules":        # 读盯盘规则
            with conn() as c:
                row = c.execute("SELECT ts, text FROM rules WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/alerts":       # 读提醒
            with conn() as c:
                rows = c.execute("SELECT id, ts, text, seen FROM alerts "
                                 "ORDER BY id DESC LIMIT 20").fetchall()
            return self._json(200, {"alerts": [dict(r) for r in rows]})

        if u.path == "/capture_notes":
            with conn() as c:
                rows = c.execute("SELECT note_id,why,tags,updated FROM capture_notes").fetchall()
            return self._json(200, {"notes": {r["note_id"]: {"why": r["why"], "tags": r["tags"]}
                                              for r in rows}})

        if u.path == "/ask_pending":
            with conn() as c:
                row = c.execute("SELECT id,note_id,question FROM ask_jobs "
                                "WHERE status='pending' ORDER BY id LIMIT 1").fetchone()
                if not row:
                    return self._json(200, {"job": None})
                c.execute("UPDATE ask_jobs SET status='running', updated=? WHERE id=?",
                          (int(time.time()), row["id"]))
            return self._json(200, {"job": {"id": row["id"], "note_id": row["note_id"],
                                            "question": row["question"]}})

        if u.path == "/ask_get":
            nid = q.get("note_id", [""])[0]
            with conn() as c:
                rows = c.execute("SELECT id,note_id,question,status,answer,updated FROM ask_jobs "
                                 "WHERE note_id=? ORDER BY id DESC LIMIT 20", (nid,)).fetchall()
            return self._json(200, {"jobs": [dict(r) for r in rows]})

        if u.path == "/ask_recent":
            with conn() as c:
                rows = c.execute("SELECT id,note_id,question,status,answer,updated FROM ask_jobs "
                                 "ORDER BY id DESC LIMIT 30").fetchall()
            return self._json(200, {"jobs": [dict(r) for r in rows]})

        if u.path == "/fetch_pending":     # worker 取待抓取任务
            with conn() as c:
                row = c.execute("SELECT id,note_id,url FROM fetch_jobs "
                                "WHERE status='pending' ORDER BY id LIMIT 1").fetchone()
                if not row:
                    return self._json(200, {"job": None})
                c.execute("UPDATE fetch_jobs SET status='running', updated=? WHERE id=?",
                          (int(time.time()), row["id"]))
            return self._json(200, {"job": {"id": row["id"], "note_id": row["note_id"],
                                            "url": row["url"]}})

        if u.path == "/fetch_mac_pending":   # Mac 端取抖音任务
            with conn() as c:
                row = c.execute("SELECT id,note_id,url FROM fetch_jobs "
                                "WHERE status='mac' ORDER BY id LIMIT 1").fetchone()
                if not row:
                    return self._json(200, {"job": None})
                c.execute("UPDATE fetch_jobs SET status='mac_running', updated=? WHERE id=?",
                          (int(time.time()), row["id"]))
            return self._json(200, {"job": {"id": row["id"], "note_id": row["note_id"],
                                            "url": row["url"]}})

        if u.path == "/fetch_list":        # 手机看抓取状态
            with conn() as c:
                rows = c.execute("SELECT id,note_id,url,status,result,updated FROM fetch_jobs "
                                 "ORDER BY id DESC LIMIT 50").fetchall()
            return self._json(200, {"jobs": [dict(r) for r in rows]})

        if u.path == "/advice":       # 读一句话投资建议
            with conn() as c:
                row = c.execute("SELECT ts, text FROM advice WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/strategy":     # 读投资策略
            with conn() as c:
                row = c.execute("SELECT ts, text FROM strategy WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/review":       # 读最新复盘
            with conn() as c:
                row = c.execute("SELECT ts, text FROM review WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/skill":        # 读技能包（投资顾问 skill）
            with conn() as c:
                row = c.execute("SELECT ts, text FROM skill WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/virtual":      # 读虚拟买入
            with conn() as c:
                row = c.execute("SELECT ts, text FROM virtual_pos WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/watchlist":    # 读自选列表
            with conn() as c:
                row = c.execute("SELECT ts, text FROM watchlist WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/holdings":     # 手机读持仓
            with conn() as c:
                row = c.execute("SELECT ts, text FROM holdings WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/market":       # 手机读行情快照
            with conn() as c:
                row = c.execute("SELECT ts, text FROM market WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/interview/progress":   # Mac 读面试进度快照
            with conn() as c:
                row = c.execute("SELECT ts, text FROM interview_progress WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/bookmarks":    # 手机读收藏（Mac 维护的权威源）
            with conn() as c:
                row = c.execute("SELECT ts, text FROM bookmarks_bank WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/bookmarks/mine":   # Mac 读手机端收藏快照
            with conn() as c:
                row = c.execute("SELECT ts, text FROM bookmarks_mine WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/problems":     # 手机/Mac 读题库（Mac 维护的权威题库）
            with conn() as c:
                row = c.execute("SELECT ts, text FROM problem_bank WHERE id=1").fetchone()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else ""})

        if u.path == "/todos/ops":    # Mac 取手机推来的变更
            with conn() as c:
                rows = c.execute("SELECT id, body FROM todos_ops ORDER BY id").fetchall()
                if rows:
                    c.execute("DELETE FROM todos_ops")
            ops = []
            for r in rows:
                try:
                    ops.extend(json.loads(r["body"]))
                except Exception:
                    pass
            return self._json(200, {"ops": ops})

        if u.path == "/todos/doc":    # 手机拉合并后的文档
            import hashlib
            with conn() as c:
                row = c.execute("SELECT ts, text FROM todos_doc WHERE id=1").fetchone()
            text = row["text"] if row else ""
            digest = hashlib.md5(text.encode()).hexdigest() if text else ""
            want = q.get("hash", [""])[0]
            if want and want == digest:
                return self._json(200, {"hash": digest, "changed": False})
            return self._json(200, {"hash": digest, "changed": True, "text": text})

        if u.path == "/todos":        # Mac 读手机 todo 快照 + 待办收件箱
            with conn() as c:
                row = c.execute("SELECT ts, text FROM todos_snapshot WHERE id=1").fetchone()
                inbox = c.execute("SELECT id, text, project FROM todos_inbox WHERE acked=0 "
                                  "ORDER BY id").fetchall()
            return self._json(200, {"ts": row["ts"] if row else 0,
                                    "text": row["text"] if row else "",
                                    "inbox": [{"id": r["id"], "text": r["text"],
                                               "project": r["project"]} for r in inbox]})

        if u.path == "/todos/pending":   # 手机拉 Mac 新增的 todo
            with conn() as c:
                rows = c.execute("SELECT id, text, project FROM todos_inbox WHERE acked=0 "
                                 "ORDER BY id").fetchall()
                if rows:
                    c.execute("UPDATE todos_inbox SET acked=1 WHERE acked=0")
            return self._json(200, {"items": [{"id": r["id"], "text": r["text"],
                                               "project": r["project"]} for r in rows]})

        if u.path == "/context":      # 手机拉个人上下文包（带 hash 比对）
            import hashlib
            with conn() as c:
                row = c.execute("SELECT ts, text FROM context_store WHERE id=1").fetchone()
            text = row["text"] if row else ""
            digest = hashlib.md5(text.encode("utf-8")).hexdigest() if text else ""
            want = q.get("hash", [""])[0]
            if want and want == digest:
                return self._json(200, {"ts": row["ts"] if row else 0, "hash": digest, "changed": False})
            return self._json(200, {"ts": row["ts"] if row else 0, "hash": digest,
                                    "changed": True, "text": text})

        if u.path == "/usage":
            days = int(q.get("days", ["7"])[0])
            since = int(time.time()) - days * 86400
            with conn() as c:
                total, = c.execute("SELECT COALESCE(SUM(total),0) FROM usage WHERE ts>=?", (since,)).fetchone()
                by_source = c.execute(
                    "SELECT source, SUM(total) s FROM usage WHERE ts>=? GROUP BY source ORDER BY s DESC",
                    (since,)).fetchall()
                by_feature = c.execute(
                    "SELECT feature, SUM(total) s FROM usage WHERE ts>=? GROUP BY feature ORDER BY s DESC",
                    (since,)).fetchall()
                by_project = c.execute(
                    "SELECT project, SUM(total) s FROM usage WHERE ts>=? AND project<>'' "
                    "GROUP BY project ORDER BY s DESC LIMIT 10", (since,)).fetchall()
                today_start = int(time.time()) // 86400 * 86400
                today, = c.execute("SELECT COALESCE(SUM(total),0) FROM usage WHERE ts>=?",
                                   (today_start,)).fetchone()
            return self._json(200, {
                "days": days, "total": total, "today": today,
                "by_source": [{"name": r["source"], "tokens": r["s"]} for r in by_source],
                "by_feature": [{"name": r["feature"], "tokens": r["s"]} for r in by_feature],
                "by_project": [{"name": r["project"], "tokens": r["s"]} for r in by_project],
            })

        if u.path == "/tasks":         # 手机看进度
            after = int(q.get("after", ["0"])[0])
            with conn() as c:
                rows = c.execute(
                    "SELECT id,created,text,assignee,status,result,session FROM tasks "
                    "WHERE kind='task' AND id>? ORDER BY id LIMIT 50", (after,)).fetchall()
            return self._json(200, {"tasks": [dict(r) for r in rows]})

        return self._json(404, {"error": "not found"})

    # ---------- POST ----------
    def do_POST(self):
        u = urlparse(self.path)
        if not self._auth():
            return
        try:
            data = self._body()
        except BodyTooLargeError as e:
            self.close_connection = True
            return self._json(413, {"error": str(e)})
        except BadBodyError as e:
            return self._json(400, {"error": str(e)})

        if u.path == "/push":          # 笔记同步（手机推）
            text = (data.get("text") or "").strip()
            if not text:
                return self._json(400, {"error": "text required"})
            with conn() as c:
                cur = c.execute(
                    "INSERT INTO tasks(created,source,kind,text,meta,status) VALUES(?,?,?,?,?,'note')",
                    (now_iso(), data.get("source", "unknown"), data.get("kind", "note"), text,
                     json.dumps(data.get("meta"), ensure_ascii=False) if data.get("meta") else None))
            return self._json(200, {"ok": True, "id": cur.lastrowid})

        if u.path == "/tasks":         # 派活
            text = (data.get("text") or "").strip()
            if not text:
                return self._json(400, {"error": "text required"})
            assignee = (data.get("assignee") or "any").lstrip("@")
            with conn() as c:
                cur = c.execute(
                    "INSERT INTO tasks(created,source,kind,text,meta,assignee,status) "
                    "VALUES(?,?,?,?,?,?,'queued')",
                    (now_iso(), data.get("source", "phone"), "task", text,
                     json.dumps(data.get("meta"), ensure_ascii=False) if data.get("meta") else None,
                     assignee))
            return self._json(200, {"ok": True, "id": cur.lastrowid, "assignee": assignee})

        if u.path == "/rules":        # 更新盯盘规则
            with conn() as c:
                c.execute("INSERT INTO rules(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/alerts/ack":   # 标记已读
            with conn() as c:
                c.execute("UPDATE alerts SET seen=1 WHERE id<=?", (data.get("upto", 1 << 30),))
            return self._json(200, {"ok": True})

        if u.path == "/alerts":       # 脚本推送提醒
            with conn() as c:
                c.execute("INSERT INTO alerts(ts, text) VALUES(?,?)",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/capture_note":
            nid = (data.get("note_id") or "").strip()
            if not nid:
                return self._json(400, {"error": "note_id required"})
            with conn() as c:
                c.execute("INSERT INTO capture_notes(note_id,why,tags,updated) VALUES(?,?,?,?) "
                          "ON CONFLICT(note_id) DO UPDATE SET why=excluded.why, "
                          "tags=excluded.tags, updated=excluded.updated",
                          (nid, data.get("why", ""), data.get("tags", ""), int(time.time())))
            return self._json(200, {"ok": True})

        if u.path == "/ask_add":
            q = (data.get("question") or "").strip()
            nid = (data.get("note_id") or "").strip()
            if not q:
                return self._json(400, {"error": "question required"})
            with conn() as c:
                cur = c.execute("INSERT INTO ask_jobs(note_id,question,status,created,updated) "
                                "VALUES(?,?,'pending',?,?)",
                                (nid, q, int(time.time()), int(time.time())))
            return self._json(200, {"id": cur.lastrowid})

        if u.path == "/ask_done":
            with conn() as c:
                c.execute("UPDATE ask_jobs SET status='done', answer=?, updated=? WHERE id=?",
                          ((data.get("answer") or "")[:20000], int(time.time()), data.get("id")))
            return self._json(200, {"ok": True})

        if u.path == "/fetch_add":     # 手机：新链接要抓原文
            url = (data.get("url") or "").strip()
            if not url:
                return self._json(400, {"error": "url required"})
            with conn() as c:
                cur = c.execute("INSERT INTO fetch_jobs(note_id,url,status,created,updated) "
                                "VALUES(?,?,'pending',?,?)",
                                (data.get("note_id", ""), url, int(time.time()), int(time.time())))
            return self._json(200, {"id": cur.lastrowid})

        if u.path == "/fetch_done":    # worker：抓取完成
            with conn() as c:
                c.execute("UPDATE fetch_jobs SET status=?, result=?, updated=? WHERE id=?",
                          (data.get("status", "done"), json.dumps(data.get("result"),
                           ensure_ascii=False), int(time.time()), data.get("id")))
            return self._json(200, {"ok": True})

        if u.path == "/advice":       # 更新一句话投资建议
            with conn() as c:
                c.execute("INSERT INTO advice(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/strategy":     # 更新投资策略
            with conn() as c:
                c.execute("INSERT INTO strategy(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/review":       # 更新最新复盘
            with conn() as c:
                c.execute("INSERT INTO review(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/skill":        # 更新技能包
            with conn() as c:
                c.execute("INSERT INTO skill(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/market/refresh":   # 手机让 VPS 立刻重抓一次行情
            try:
                started = _trigger_market_refresh()
                return self._json(200, {"ok": True, "started": started})
            except Exception as e:
                return self._json(500, {"error": str(e)})

        if u.path == "/virtual":      # 手机更新虚拟买入
            with conn() as c:
                c.execute("INSERT INTO virtual_pos(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/watchlist":    # 手机更新自选
            with conn() as c:
                c.execute("INSERT INTO watchlist(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/holdings":     # 手机上传持仓
            with conn() as c:
                c.execute("INSERT INTO holdings(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/market":       # 行情脚本上传快照
            with conn() as c:
                c.execute("INSERT INTO market(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/extract":      # 用服务器上的库解析分享链接
            import subprocess
            url = data.get("url", "")
            if not url:
                return self._json(400, {"error": "missing url"})
            try:
                out = subprocess.run(["/opt/taskhub/extract.py", url],
                                     capture_output=True, timeout=90)
                txt = out.stdout.decode("utf-8", "ignore").strip()
                import json as _json
                try:
                    return self._json(200, _json.loads(txt))
                except Exception:
                    return self._json(200, {"url": url, "error": txt[:300]})
            except Exception as e:
                return self._json(500, {"error": str(e)})

        if u.path == "/interview/progress":   # 手机上传面试进度快照
            with conn() as c:
                c.execute("INSERT INTO interview_progress(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/bookmarks":    # Mac 发布收藏
            with conn() as c:
                c.execute("INSERT INTO bookmarks_bank(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/bookmarks/mine":   # 手机上传收藏快照
            with conn() as c:
                c.execute("INSERT INTO bookmarks_mine(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/problems":     # Mac 发布题库（跨 session 增删改查的出口）
            with conn() as c:
                c.execute("INSERT INTO problem_bank(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/todos/ops":     # 手机推变更
            body = json.dumps(data.get("ops", []), ensure_ascii=False)
            with conn() as c:
                c.execute("INSERT INTO todos_ops(ts, body) VALUES(?,?)", (int(time.time()), body))
            return self._json(200, {"ok": True})

        if u.path == "/todos/doc":     # Mac 发布合并结果
            with conn() as c:
                c.execute("INSERT INTO todos_doc(id, ts, text) VALUES(1,?,?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/todos":         # 手机上传 todo 快照
            with conn() as c:
                c.execute("INSERT INTO todos_snapshot(id, ts, text) VALUES(1, ?, ?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/todos/add":     # Mac 端新增 todo
            with conn() as c:
                cur = c.execute("INSERT INTO todos_inbox(ts, text, project) VALUES(?,?,?)",
                                (int(time.time()), data.get("text", ""), data.get("project", "")))
            return self._json(200, {"ok": True, "id": cur.lastrowid})

        if u.path == "/context":       # Mac 上传个人上下文包
            with conn() as c:
                c.execute("INSERT INTO context_store(id, ts, text) VALUES(1, ?, ?) "
                          "ON CONFLICT(id) DO UPDATE SET ts=excluded.ts, text=excluded.text",
                          (int(time.time()), data.get("text", "")))
            return self._json(200, {"ok": True})

        if u.path == "/usage/reset":   # 清掉某来源的用量（重建用）
            src = data.get("source", "")
            with conn() as c:
                c.execute("DELETE FROM usage WHERE source=?", (src,))
            return self._json(200, {"ok": True})

        if u.path == "/usage":         # 记录用量
            with conn() as c:
                c.execute("INSERT INTO usage(ts,source,feature,project,model,prompt,completion,total) "
                          "VALUES(?,?,?,?,?,?,?,?)",
                          (int(data.get("ts") or time.time()), data.get("source", ""), data.get("feature", ""),
                           data.get("project", ""), data.get("model", ""),
                           int(data.get("prompt", 0)), int(data.get("completion", 0)),
                           int(data.get("total", 0))))
            return self._json(200, {"ok": True})

        if u.path == "/agents":        # 注册/心跳
            name = (data.get("name") or "").strip()
            if not name:
                return self._json(400, {"error": "name required"})
            with conn() as c:
                c.execute("INSERT INTO agents(name,role,runtime,last_seen) VALUES(?,?,?,?) "
                          "ON CONFLICT(name) DO UPDATE SET role=excluded.role,"
                          "runtime=excluded.runtime,last_seen=excluded.last_seen",
                          (name, data.get("role", ""), data.get("runtime", ""), int(time.time())))
            return self._json(200, {"ok": True})

        if u.path == "/status":       # Agent 回报状态/结果（可带 DSH 会话 id）
            tid = data.get("id")
            st = data.get("status") or "done"
            with conn() as c:
                sess = data.get("session", "")
                if sess:
                    c.execute("UPDATE tasks SET status=?, result=?, session=? WHERE id=?",
                              (st, data.get("result", ""), sess, tid))
                else:
                    c.execute("UPDATE tasks SET status=?, result=? WHERE id=?",
                              (st, data.get("result", ""), tid))
            return self._json(200, {"ok": True})

        return self._json(404, {"error": "not found"})


if __name__ == "__main__":
    init_db()
    print("TaskHub listening on :%d, db=%s" % (PORT, DB), flush=True)
    ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()
