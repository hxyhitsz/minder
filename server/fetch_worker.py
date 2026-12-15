#!/usr/bin/env python3
"""VPS 端抓取 worker：从中转站取 fetch 任务，抓原文落到本地 /opt/taskhub/fetch/<note_id>/。

支持：
  - 公众号 (mp.weixin.qq.com)：requests 抓 HTML，正则提正文 → article.html / text.md
  - 抖音 (v.douyin.com / www.douyin.com)：yt-dlp 取元数据 + 视频/音频 → info.json / video.mp4 / audio.wav
  - 小红书：只存链接和标题（抓不到正文）
"""
import json
import os
import re
import subprocess
import sys
import time
import http.cookiejar
import urllib.request

class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """只取 302 的 Location，不真的跳到目标页（目标页会 412）。"""
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


COOKIES = http.cookiejar.CookieJar()
OPENER = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(COOKIES))

BASE = "http://127.0.0.1:8090"
TOKEN = os.environ.get("TASKHUB_TOKEN", "").strip()
OUT = "/opt/taskhub/fetch"
UA = ("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")


def api(path, payload=None):
    if not TOKEN:
        raise RuntimeError("缺少环境变量 TASKHUB_TOKEN")
    req = urllib.request.Request(BASE + path,
                                 data=json.dumps(payload).encode() if payload else None,
                                 headers={"X-Token": TOKEN, "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode())


def get(url, timeout=30):
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def strip_html(html):
    html = re.sub(r"(?is)<script.*?</script>", "", html)
    html = re.sub(r"(?is)<style.*?</style>", "", html)
    m = re.search(r'(?is)<h1[^>]*>(.*?)</h1>', html)
    title = re.sub(r"<[^>]+>", "", m.group(1)).strip() if m else ""
    body = re.search(r'(?is)<div class="rich_media_content[^"]*"[^>]*>(.*?)</div>\s*<script', html)
    if not body:
        body = re.search(r"(?is)<body[^>]*>(.*?)</body>", html)
    text = re.sub(r"<[^>]+>", "\n", body.group(1) if body else html)
    text = re.sub(r"&nbsp;", " ", text)
    text = re.sub(r"&amp;", "&", text)
    text = re.sub(r"&lt;", "<", text)
    text = re.sub(r"&gt;", ">", text)
    lines = [l.strip() for l in text.splitlines()]
    return title, "\n".join([l for l in lines if l])


def fetch_wechat(url, d):
    html = get(url).decode("utf-8", "ignore")
    title, text = strip_html(html)
    open(os.path.join(d, "article.html"), "w", encoding="utf-8").write(html)
    open(os.path.join(d, "text.md"), "w", encoding="utf-8").write(
        "# " + (title or "公众号文章") + "\n\n" + text)
    return {"platform": "wechat", "title": title, "chars": len(text)}


def fetch_douyin(url, d):
    out = os.path.join(d, "video.%(ext)s")
    cmd = ["yt-dlp", "-o", out, "--write-info-json", "--no-playlist",
           "-f", "mp4/best", "--no-warnings", url]
    subprocess.run(cmd, check=False, timeout=600, capture_output=True)
    info = {}
    for f in os.listdir(d):
        if f.endswith(".info.json"):
            info = json.load(open(os.path.join(d, f), encoding="utf-8"))
            os.rename(os.path.join(d, f), os.path.join(d, "info.json"))
    if not info:
        return {"platform": "douyin", "error": "yt-dlp 拿不到元数据", "title": ""}
    title = (info.get("title") or info.get("description") or "")[:200]
    open(os.path.join(d, "text.md"), "w", encoding="utf-8").write(
        "# " + title + "\n\n" + (info.get("description") or ""))
    return {"platform": "douyin", "title": title,
            "duration": info.get("duration"), "video": True}


def fetch_bilibili(url, d):
    """B 站：走公开 API 拿标题/简介/字幕（不用登录，不用 yt-dlp）。"""
    hdr0 = {"User-Agent": UA, "Referer": "https://www.bilibili.com/",
            "Accept": "text/html,application/xhtml+xml,*/*",
            "Accept-Language": "zh-CN,zh;q=0.9"}
    # 先拿 cookie（buvid3），再展开短链
    try:
        OPENER.open(urllib.request.Request("https://www.bilibili.com/", headers=hdr0), timeout=20)
    except Exception:
        pass
    if "b23.tv" in url:
        try:
            nr = urllib.request.build_opener(_NoRedirect)
            try:
                nr.open(urllib.request.Request(url, headers=hdr0), timeout=20)
            except urllib.error.HTTPError as he:
                loc = he.headers.get("Location", "")
                if loc:
                    url = loc
            if "b23.tv" in url:
                return {"platform": "bilibili", "error": "短链没能展开"}
        except Exception as e:
            return {"platform": "bilibili", "error": "短链展开失败：%s" % e}
    m = re.search(r"(BV[0-9A-Za-z]{10})", url)
    if not m:
        return {"platform": "bilibili", "error": "URL 里没有 BV 号"}
    bvid = m.group(1)
    hdr = {"User-Agent": UA, "Referer": "https://www.bilibili.com/",
           "Origin": "https://www.bilibili.com", "Accept": "application/json, text/plain, */*",
           "Accept-Language": "zh-CN,zh;q=0.9"}
    # 先访问首页拿 buvid3 等 cookie，否则 API 返回 412
    try:
        OPENER.open(urllib.request.Request("https://www.bilibili.com/", headers=hdr), timeout=20)
    except Exception:
        pass
    view = json.loads(OPENER.open(
        urllib.request.Request("https://api.bilibili.com/x/web-interface/view?bvid=" + bvid,
                               headers=hdr), timeout=20).read().decode())
    if view.get("code") != 0:
        return {"platform": "bilibili", "error": view.get("message", "view api 失败")}
    data = view["data"]
    title = data.get("title", "")
    desc = data.get("desc", "")
    aid, cid = data.get("aid"), data.get("cid")
    owner = (data.get("owner") or {}).get("name", "")
    duration = data.get("duration", 0)
    parts = ["# " + title, "", "UP 主：" + owner, "时长：%d 秒" % duration,
             "链接：" + url, "", "## 简介", desc]
    # 字幕
    try:
        player = json.loads(OPENER.open(urllib.request.Request(
            "https://api.bilibili.com/x/player/v2?aid=%s&cid=%s" % (aid, cid),
            headers=hdr), timeout=20).read().decode())
        subs = (((player.get("data") or {}).get("subtitle") or {}).get("subtitles") or [])
        if subs:
            su = subs[0]
            sub_url = su.get("subtitle_url", "")
            if sub_url.startswith("//"):
                sub_url = "https:" + sub_url
            sub = json.loads(OPENER.open(
                urllib.request.Request(sub_url, headers=hdr), timeout=30).read().decode())
            lines = []
            for item in sub.get("body", []):
                lines.append("[%.1f] %s" % (item.get("from", 0), item.get("content", "")))
            open(os.path.join(d, "transcript.txt"), "w", encoding="utf-8").write("\n".join(lines))
            parts += ["", "## 字幕（B站自带）", "\n".join(lines)]
            su_lang = su.get("lan_doc", "")
        else:
            su_lang = "无字幕"
    except Exception as e:
        su_lang = "字幕获取失败: %s" % e
    # 封面
    try:
        pic = data.get("pic", "")
        if pic:
            open(os.path.join(d, "cover.jpg"), "wb").write(get(pic, 30))
    except Exception:
        pass
    open(os.path.join(d, "text.md"), "w", encoding="utf-8").write("\n".join(parts))
    return {"platform": "bilibili", "title": title, "chars": len("\n".join(parts)),
            "subtitle": su_lang, "duration": duration}


def fetch_xhs(url, d):
    open(os.path.join(d, "link.md"), "w", encoding="utf-8").write(
        "# 小红书链接\n\n" + url + "\n\n（需要登录态，正文未抓取）")
    return {"platform": "xhs", "title": "小红书链接（未抓正文）"}


def handle(job):
    url = job["url"]
    note_id = job.get("note_id") or ("job%d" % job["id"])
    d = os.path.join(OUT, re.sub(r"[^\w.-]", "_", note_id))
    os.makedirs(d, exist_ok=True)
    if "mp.weixin.qq.com" in url:
        res = fetch_wechat(url, d)
    elif "douyin" in url:
        # VPS 上 yt-dlp 拉不到二进制，交给 Mac 抓
        open(os.path.join(d, "link.md"), "w", encoding="utf-8").write(
            "# 抖音链接\n\n" + url + "\n\n（等 Mac 端抓视频）")
        return {"platform": "douyin", "delegate": "mac", "url": url, "dir": d}
    elif "bilibili.com" in url or "b23.tv" in url:
        res = fetch_bilibili(url, d)
    elif "xiaohongshu" in url or "xhslink" in url:
        res = fetch_xhs(url, d)
    else:
        try:
            html = get(url).decode("utf-8", "ignore")
            title, text = strip_html(html)
            open(os.path.join(d, "text.md"), "w", encoding="utf-8").write(
                "# " + (title or url) + "\n\n" + text)
            res = {"platform": "web", "title": title, "chars": len(text)}
        except Exception as e:
            res = {"platform": "web", "error": str(e)}
    res["dir"] = d
    res["url"] = url
    return res


def main():
    if not TOKEN:
        print("ERROR: 缺少环境变量 TASKHUB_TOKEN，请设置后再运行", file=sys.stderr)
        sys.exit(1)
    os.makedirs(OUT, exist_ok=True)
    while True:
        try:
            data = api("/fetch_pending")
            job = data.get("job")
            if not job:
                time.sleep(20)
                continue
            print("fetch", job["id"], job["url"], flush=True)
            try:
                res = handle(job)
                status = "error" if res.get("error") else "done"
            except Exception as e:
                res, status = {"error": str(e)}, "error"
            api("/fetch_done", {"id": job["id"], "status": status, "result": res})
            print(" ->", status, res, flush=True)
        except Exception as e:
            print("loop error", e, flush=True)
            time.sleep(30)


if __name__ == "__main__":
    main()
