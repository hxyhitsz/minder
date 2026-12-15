#!/usr/bin/env python3
"""Mac / Orca 端 To Do 协同 Worker：认领手机端派来的 `prepare_todo` 任务。

典型场景（例如「看某篇 LLM 论文」）：
1. 从中转站 `/claim?agent=minder` 认领任务；
2. 自动识别任务中的 arXiv 链接/ID 或网页 URL，下载论文 PDF / 抓取正文到 `MINDER_KB_DIR`；
3. 若配置了 `LLM_API_KEY`，自动生成结构化导读与拆解子任务；
4. 将导读笔记（`note`）、原文链接（`link`）和子任务写回 `/todos/doc`，手机 `TodoBoard` 同步后即可直接查看。

用法：
  export TASKHUB_URL=https://your-relay.example.com
  export TASKHUB_TOKEN=your-token
  export LLM_API_KEY=sk-...          # 可选，不配则仅下载并生成基础元信息笔记
  python3 tools/todo_worker.py --once
"""
import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET

UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/124.0 Safari/537.36"
ARXIV_RE = re.compile(r"(?:arxiv\.org/(?:abs|pdf)/|arxiv:\s*)(\d{4}\.\d{4,5}(?:v\d+)?)", re.I)
URL_RE = re.compile(r"https?://[^\s<>\"')]+", re.I)


def env(name, default=""):
    return (os.environ.get(name) or default).strip()


class RelayClient:
    def __init__(self, base_url, token):
        self.base = base_url.rstrip("/")
        self.token = token
        # 默认直连中转站，避免 macOS 系统代理接管后返回 502
        self._opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def request(self, path, payload=None, timeout=20):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
        headers = {"X-Token": self.token}
        if data is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"
        req = urllib.request.Request(self.base + path, data=data, headers=headers,
                                     method="POST" if data is not None else "GET")
        with self._opener.open(req, timeout=timeout) as r:
            return json.loads(r.read().decode("utf-8"))


def fetch_bytes(url, timeout=30):
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def fetch_arxiv(arxiv_id, out_dir):
    """下载 arXiv 元数据与 PDF 到本地目录。"""
    clean_id = re.sub(r"v\d+$", "", arxiv_id)
    api_url = "https://export.arxiv.org/api/query?id_list=" + urllib.parse.quote(clean_id)
    xml_bytes = fetch_bytes(api_url, timeout=20)
    root = ET.fromstring(xml_bytes)
    ns = {"a": "http://www.w3.org/2005/Atom"}
    entry = root.find("a:entry", ns)
    title = ""
    abstract = ""
    if entry is not None:
        t_el = entry.find("a:title", ns)
        s_el = entry.find("a:summary", ns)
        title = re.sub(r"\s+", " ", (t_el.text or "")).strip() if t_el is not None else ""
        abstract = re.sub(r"\s+", " ", (s_el.text or "")).strip() if s_el is not None else ""

    pdf_url = f"https://arxiv.org/pdf/{clean_id}.pdf"
    abs_url = f"https://arxiv.org/abs/{clean_id}"
    pdf_path = os.path.join(out_dir, f"{clean_id}.pdf")
    try:
        pdf_data = fetch_bytes(pdf_url, timeout=60)
        if pdf_data.startswith(b"%PDF"):
            with open(pdf_path, "wb") as f:
                f.write(pdf_data)
        else:
            pdf_path = ""
    except Exception:
        pdf_path = ""

    return {
        "kind": "arxiv",
        "arxiv_id": clean_id,
        "title": title or f"arXiv:{clean_id}",
        "abstract": abstract,
        "abs_url": abs_url,
        "pdf_url": pdf_url,
        "pdf_path": pdf_path,
    }


def fetch_webpage(url):
    html = fetch_bytes(url, timeout=20).decode("utf-8", "ignore")
    m = re.search(r"(?is)<title[^>]*>(.*?)</title>", html)
    title = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", m.group(1))).strip() if m else url
    cleaned = re.sub(r"(?is)<(script|style).*?</\1>", " ", html)
    text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", cleaned)).strip()
    return {"kind": "web", "title": title, "url": url, "excerpt": text[:4000]}


def llm_summarize(task_text, material, api_key, base_url, model):
    prompt = (
        "你是用户的私人学习管家（Minder）。用户建了一条待办，需要你把资料浓缩成手机看板上可直接精读的导读（用户不会在手机上通读整篇 PDF）。\n"
        f"待办内容：{task_text}\n"
        f"已抓取材料：{json.dumps(material, ensure_ascii=False)}\n\n"
        "请直接输出 Markdown（可用 $...$ 或 $$...$$ 写 LaTeX 公式），严格包含以下四部分：\n"
        "### 0. 一分钟白话看懂（零公式直觉版）\n（用通俗类比说清：以前的做法卡在哪？作者怎么灵机一动绕过去的？最后带来了什么效果？让读者不看公式也能秒懂）\n\n"
        "### 1. 核心抽象与作者 Insight\n（旧范式局限、作者的本质洞见、关键设计取舍）\n\n"
        "### 2. 关键公式与结构要点\n（写出核心公式并逐符号解释，概括关键架构/实验结论）\n\n"
        "### 3. 精读追问\n（3个直击本质的思考题）\n\n"
        "最后另起一行输出 `---SUBTASKS---`，下面每行一条简短可执行的子任务（共 3 条，不要编号，子任务尽量用纯文字，少用复杂 LaTeX）。"
    )
    body = json.dumps({
        "model": model,
        "messages": [{"role": "user", "content": prompt}],
        "temperature": 0.3,
    }, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        base_url.rstrip("/") + "/v1/chat/completions",
        data=body,
        headers={
            "Authorization": "Bearer " + api_key,
            "Content-Type": "application/json",
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=60) as r:
        resp = json.loads(r.read().decode("utf-8"))
    content = resp["choices"][0]["message"]["content"].strip()
    if "---SUBTASKS---" in content:
        summary_part, sub_part = content.split("---SUBTASKS---", 1)
        subtasks = [re.sub(r"^[-*\d.)、\s]+", "", ln).strip()
                    for ln in sub_part.splitlines() if ln.strip()]
    else:
        summary_part, subtasks = content, []
    return {"summary": summary_part.strip(), "subtasks": subtasks[:5]}


def merge_into_todos_doc(client, todo_uid, todo_text, new_items, subtasks):
    doc_resp = client.request("/todos/doc")
    raw_text = doc_resp.get("text") or "[]"
    try:
        items = json.loads(raw_text)
        if not isinstance(items, list):
            items = []
    except Exception:
        items = []

    now_ms = int(time.time() * 1000)
    target = None
    for it in items:
        if it.get("uid") == todo_uid:
            target = it
            break
    if target is None and todo_uid:
        target = {
            "uid": todo_uid,
            "text": todo_text,
            "status": "open",
            "project": "",
            "due": "",
            "deleted": False,
            "updated": now_ms,
        }
        items.append(target)

    if target is not None:
        existing = target.get("items") or []
        by_key = {(it.get("kind", ""), it.get("title", ""), it.get("url", "")): it for it in existing}
        for ni in new_items:
            by_key[(ni.get("kind", ""), ni.get("title", ""), ni.get("url", ""))] = ni
        target["items"] = list(by_key.values())
        target["updated"] = now_ms

    for sub in subtasks:
        sub = (sub or "").strip()
        if not sub:
            continue
        items.append({
            "uid": uuid.uuid4().hex[:12],
            "text": sub,
            "status": "open",
            "project": (target or {}).get("project", ""),
            "due": "",
            "parent": todo_uid,
            "deleted": False,
            "updated": now_ms,
        })

    client.request("/todos/doc", {"text": json.dumps(items, ensure_ascii=False)})


def handle_task(client, task, kb_dir, api_key, base_url, model):
    meta = task.get("meta") or {}
    todo_uid = meta.get("todo_uid") or f"task-{task['id']}"
    text = task.get("text") or ""
    links = list(meta.get("links") or [])
    for u in URL_RE.findall(text):
        if u not in links:
            links.append(u)

    task_dir = os.path.join(kb_dir, "todos", re.sub(r"[^\w.-]", "_", todo_uid))
    os.makedirs(task_dir, exist_ok=True)

    material = {"topic": text, "links": links}
    arxiv_match = ARXIV_RE.search(text + " " + " ".join(links))
    new_items = []
    now_ms = int(time.time() * 1000)

    if arxiv_match:
        info = fetch_arxiv(arxiv_match.group(1), task_dir)
        material = info
        new_items.append({
            "kind": "link",
            "title": info["title"],
            "url": info["abs_url"],
            "body": "",
            "created": now_ms,
        })
    elif links:
        try:
            material = fetch_webpage(links[0])
        except Exception as e:
            material = {"kind": "web", "url": links[0], "error": str(e)}

    subtasks = []
    if api_key:
        try:
            ai = llm_summarize(text, material, api_key, base_url, model)
            summary_body = ai.get("summary") or ""
            subtasks = ai.get("subtasks") or []
        except Exception as e:
            summary_body = f"自动总结失败：{e}\n\n材料：{json.dumps(material, ensure_ascii=False)[:800]}"
    else:
        if material.get("kind") == "arxiv":
            summary_body = (
                f"《{material['title']}》\n"
                f"PDF 已下载：{material.get('pdf_path') or '下载失败'}\n\n"
                f"摘要：{material.get('abstract', '')[:500]}"
            )
            subtasks = ["精读论文摘要与方法图", "梳理核心公式与实验结论"]
        else:
            summary_body = f"已收集材料：{material.get('title') or text}"

    summary_path = os.path.join(task_dir, "summary.md")
    with open(summary_path, "w", encoding="utf-8") as f:
        f.write(f"# {text}\n\n{summary_body}\n")

    new_items.append({
        "kind": "note",
        "title": "电脑端导读",
        "url": "",
        "body": summary_body,
        "created": now_ms,
    })

    merge_into_todos_doc(client, todo_uid, text, new_items, subtasks)
    client.request("/status", {
        "id": task["id"],
        "status": "done",
        "result": f"已整理并同步到待办看板（{summary_path}）",
    })
    return summary_path


def main():
    ap = argparse.ArgumentParser(description="Minder Mac/Orca To Do worker")
    ap.add_argument("--once", action="store_true", help="只检查并处理一条任务后退出")
    ap.add_argument("--interval", type=int, default=15, help="轮询间隔秒数（默认 15）")
    args = ap.parse_args()

    url = env("TASKHUB_URL")
    token = env("TASKHUB_TOKEN")
    if not url or not token:
        print("ERROR: 请先设置 TASKHUB_URL 和 TASKHUB_TOKEN 环境变量", file=sys.stderr)
        sys.exit(1)

    agent_name = env("MINDER_AGENT", "minder")
    kb_dir = os.path.expanduser(env("MINDER_KB_DIR", "~/MinderKB"))
    api_key = env("LLM_API_KEY") or env("DEEPSEEK_API_KEY")
    base_url = env("LLM_BASE_URL", "https://api.deepseek.com")
    model = env("LLM_MODEL", "deepseek-chat")

    client = RelayClient(url, token)
    while True:
        try:
            client.request("/agents", {
                "name": agent_name,
                "role": "Personal Study & Todo Butler",
                "runtime": "mac-worker",
            })
            claimed = client.request("/claim?agent=" + urllib.parse.quote(agent_name))
            task = claimed.get("task")
            if task:
                print(f"[minder] claimed #{task['id']}: {task.get('text')}", flush=True)
                out = handle_task(client, task, kb_dir, api_key, base_url, model)
                print(f"[minder] done #{task['id']} -> {out}", flush=True)
            elif args.once:
                print("[minder] no queued tasks", flush=True)
                break
        except Exception as e:
            print(f"[minder] error: {e}", file=sys.stderr, flush=True)
            if args.once:
                sys.exit(1)
        if args.once:
            break
        time.sleep(args.interval)


if __name__ == "__main__":
    main()
