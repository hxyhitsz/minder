#!/usr/bin/env python3
"""把 interview-bank.html 的 56 题解析成结构化 JSON，供 App 内置题库 seed 使用。"""
import os, re, sys, json, html as htmlmod

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("INTERVIEW_BANK_HTML", "interview-bank.html")
DST = sys.argv[2] if len(sys.argv) > 2 else os.path.join(REPO_ROOT, "app", "src", "main", "assets", "problems.json")

def inline(text):
    text = re.sub(r'<b class="k">([^<]*)</b>', lambda m: m.group(1) + ": ", text)
    text = re.sub(r'<[^>]+>', '', text)
    text = htmlmod.unescape(text)
    text = re.sub(r'\s+', ' ', text).strip()
    return text

def stmt_to_text(s):
    out = []
    pat = re.compile(r'<pre>(.*?)</pre>|<p>(.*?)</p>', re.S)
    for m in pat.finditer(s):
        pre, p = m.group(1), m.group(2)
        if pre is not None:
            t = htmlmod.unescape(re.sub(r'<[^>]+>', '', pre)).strip()
            if t:
                out.append(t)
        else:
            t = inline(p)
            if t:
                out.append(t)
    return "\n".join(out)

raw = open(SRC, encoding="utf-8").read()

# 分组
groups = []
for gm in re.finditer(r'<details class="grp" id="grp-([AB]\d)"[^>]*>.*?<span class="gid">[AB]\d</span><span class="gname">(.*?)</span>', raw, re.S):
    gid = gm.group(1)
    gname = htmlmod.unescape(gm.group(2)).strip()
    # 该组的结束：下一个 <details class="grp" 或 Track B 的 section 头，用 "下一个 grp" 或文件尾
    groups.append((gid, gname, gm.end()))

# 计算每组的 body 区间
problems = []
for idx, (gid, gname, start) in enumerate(groups):
    end = groups[idx+1][2] if idx+1 < len(groups) else len(raw)
    body = raw[start:end]
    for qm in re.finditer(r'<div class="q" data-t="[^"]*" data-k="(.*?)">', body, re.S):
        keypoint = htmlmod.unescape(qm.group(1)).strip()
        qstart = qm.end()
        # 到下一个 <div class="q" 或 </details> 结束
        nxt = body.find('<div class="q"', qstart)
        qend = nxt if nxt >= 0 else len(body)
        q = body[qstart:qend]
        qno = re.search(r'<span class="qno">(\d+)</span>', q)
        title = re.search(r'<span class="qt">(.*?)</span>', q)
        diff = re.search(r'<span class="badge ([EMH])">', q)
        num = re.search(r'<span class="badge st">#(\d+)</span>', q)
        stmt = re.search(r'<div class="stmt">(.*?)</div>', q, re.S)
        sel_block = re.search(r'<select data-sel="[^"]*">(.*?)</select>', q, re.S)
        mastery = 0
        if sel_block:
            sm = re.search(r'<option value="([0-9\-]+)" selected>', sel_block.group(1))
            if sm:
                mastery = int(sm.group(1))
        problems.append({
            "track": "leetcode" if gid.startswith("A") else "llm",
            "gid": gid,
            "gname": gname,
            "qno": qno.group(1) if qno else "",
            "title": htmlmod.unescape(title.group(1)).strip() if title else "",
            "number": num.group(1) if num else "",
            "difficulty": diff.group(1) if diff else "",
            "keypoint": keypoint,
            "statement": stmt_to_text(stmt.group(1)) if stmt else "",
            "mastery": mastery,
        })

# 排序：按 track, gid, qno
problems.sort(key=lambda p: (p["track"], p["gid"], int(p["qno"]) if p["qno"].isdigit() else 0))

out = {"problems": problems}
json.dump(out, open(DST, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
print("parsed %d problems" % len(problems))
lc = [p for p in problems if p["track"]=="leetcode"]
llm = [p for p in problems if p["track"]=="llm"]
print("leetcode=%d llm=%d" % (len(lc), len(llm)))
# 预览第一条
print("--- first ---")
print(json.dumps(problems[0], ensure_ascii=False, indent=1))
print("--- first llm ---")
print(json.dumps(llm[0], ensure_ascii=False, indent=1))
