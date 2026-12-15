#!/opt/extract-venv/bin/python
"""拉自选股的行情（Yahoo Finance，走本机 mihomo 代理），写快照 + 上传中转站。"""
import json, os, subprocess, time, urllib.parse, urllib.request

HOME = os.environ.get("TASKHUB_HOME", "/opt/taskhub")
CONF = os.path.join(HOME, "watchlist.json")
OUT = os.path.join(HOME, "market.json")
PROXY = os.environ.get("MARKET_PROXY", "http://127.0.0.1:7890")
DEFAULT = [
    {"symbol": "GOOG", "name": "谷歌"},
    {"symbol": "^IXIC", "name": "纳斯达克"},
    {"symbol": "^GSPC", "name": "标普500"},
    {"symbol": "AAPL", "name": "苹果"},
    {"symbol": "NVDA", "name": "英伟达"},
    {"symbol": "TSLA", "name": "特斯拉"},
]


def conf():
    """复用 taskhub 服务的环境配置。"""
    c = {}
    try:
        out = subprocess.run(["systemctl", "show", "taskhub", "-p", "Environment"],
                             capture_output=True, timeout=10).stdout.decode()
        for kv in out.split("Environment=")[-1].split():
            if "=" in kv:
                k, v = kv.split("=", 1)
                c[k] = v
    except Exception:
        pass
    c.setdefault("TASKHUB_URL", "http://127.0.0.1:8090")
    return c


def quote(symbol):
    url = ("https://query1.finance.yahoo.com/v8/finance/chart/"
           + urllib.parse.quote(symbol) + "?range=1y&interval=1d")
    r = subprocess.run(["curl", "-sS", "-m", "20", "--proxy", PROXY,
                        "-A", "Mozilla/5.0", url], capture_output=True, timeout=30)
    try:
        d = json.loads(r.stdout.decode())
        meta = d["chart"]["result"][0]["meta"]
        price = meta.get("regularMarketPrice")
        stamps = d["chart"]["result"][0].get("timestamp") or []
        closes = (d["chart"]["result"][0].get("indicators", {})
                  .get("quote", [{}])[0].get("close") or [])
        clean = [c for c in closes if c is not None]
        # 用最近两个收盘算日涨跌（chartPreviousClose 是区间起点，不是昨收）
        prev = clean[-2] if len(clean) >= 2 else meta.get("chartPreviousClose")
        change = (price - prev) / prev * 100 if price and prev else 0
        hist = [round(c, 2) for c in clean][-260:]
        dates = [time.strftime("%Y-%m-%d", time.localtime(stamps[i])) for i, c in
                 enumerate(closes) if c is not None][-260:]
        return {"price": round(price, 2) if price else None,
                "prev": round(prev, 2) if prev else None,
                "change_pct": round(change, 2),
                "currency": meta.get("currency", ""),
                "time": meta.get("regularMarketTime", 0),
                "hist": hist, "dates": dates}
    except Exception as e:
        return {"error": str(e)}


FUND_ISIN = os.environ.get("MARKET_FUND_ISIN", "").strip()
FUND_NAME = os.environ.get("MARKET_FUND_NAME", "Fund").strip() or "Fund"
FUND_CURRENCY = os.environ.get("MARKET_FUND_CURRENCY", "HKD").strip() or "HKD"
FUND_HIST = os.path.join(HOME, "fund_hist.json")


def fund_quote():
    """场外基金净值（可选，设置 MARKET_FUND_ISIN 环境变量时启用）：FT tearsheet 页面里带 Price (<CURRENCY>)。"""
    if not FUND_ISIN:
        return None
    url = ("https://markets.ft.com/data/funds/tearsheet/summary?s="
           + FUND_ISIN + ":" + FUND_CURRENCY)
    r = subprocess.run(["curl", "-sS", "-m", "25", "--proxy", PROXY,
                        "-A", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
                              "AppleWebKit/537.36 Chrome/120 Safari/537.36", url],
                       capture_output=True, timeout=35)
    html = r.stdout.decode("utf-8", "ignore")
    import re
    cur_esc = re.escape(FUND_CURRENCY)
    m = re.search(r"Price \(" + cur_esc + r"\)\s*</span>\s*<span[^>]*>\s*([0-9.,]+)", html)
    if not m:
        m = re.search(r"Price \(" + cur_esc + r"\)[^0-9]{0,80}([0-9][0-9.,]*)", html)
    if not m:
        return None
    nav = float(m.group(1).replace(",", ""))
    # FT 的报价框里直接给了「Today's Change」：<span ...>0.36 / 1.52%</span>
    # 场外基金净值一天只更一次，用我们自己攒的日快照当 prev 经常拿到两天的同一个值，
    # 于是「今日涨跌」永远是 0.00%；这里优先用 FT 自己算好的当日涨跌。
    chg = None
    m2 = re.search(r"Today.s Change.*?([-+]?[0-9.,]+)\s*/\s*([-+]?[0-9.,]+)\s*%",
                   html, re.S | re.I)
    if m2:
        try:
            chg = float(m2.group(2).replace(",", ""))
        except ValueError:
            chg = None
    if chg is None:
        m2b = re.search(r"/\s*([-+]?[0-9.]+)%", html)
        if m2b:
            chg = float(m2b.group(1))
    # 累积每日净值，形成曲线
    hist = {}
    if os.path.exists(FUND_HIST):
        try:
            hist = json.load(open(FUND_HIST))
        except Exception:
            hist = {}
    hist[time.strftime("%Y-%m-%d")] = nav
    json.dump(hist, open(FUND_HIST, "w"), indent=1)
    pts = [hist[k] for k in sorted(hist)][-30:]
    if chg is not None and chg > -100:
        # 由当日涨跌反推前收，这样 App 自己用 (price-prev)/prev 算出来的也是同一个数
        prev = nav / (1 + chg / 100.0)
        change_pct = round(chg, 2)
    else:
        prev = pts[-2] if len(pts) >= 2 else nav
        change_pct = round((nav - prev) / prev * 100, 2) if prev else 0
    return {"symbol": FUND_ISIN, "name": FUND_NAME,
            "price": round(nav, 2), "prev": round(prev, 2),
            "change_pct": change_pct,
            "currency": FUND_CURRENCY, "time": int(time.time()), "hist": pts}


RULES_SENT = os.path.join(HOME, "rules_sent.json")


def check_rules(out, c):
    """按盯盘规则判断，命中就写一条 alert（同一条规则每天只提醒一次）。"""
    try:
        r = subprocess.run(["curl", "-sS", "-m", "10",
                            c["TASKHUB_URL"].rstrip("/") + "/rules",
                            "-H", "X-Token: " + c["TASKHUB_TOKEN"]],
                           capture_output=True, timeout=15)
        doc = json.loads(r.stdout.decode())
        if not doc.get("text"):
            return
        rules = json.loads(doc["text"]).get("rules", [])
    except Exception:
        return
    sent = {}
    if os.path.exists(RULES_SENT):
        try:
            sent = json.load(open(RULES_SENT))
        except Exception:
            sent = {}
    today = time.strftime("%Y-%m-%d")
    quotes = {i["symbol"]: i for i in out["items"]}

    fired = []
    for rule in rules:
        rid = rule.get("id") or rule.get("symbol", "") + str(rule.get("value"))
        if sent.get(rid) == today:
            continue
        sym = rule.get("symbol", "")
        q = quotes.get(sym)
        if not q or q.get("price") is None:
            continue
        price = q["price"]
        kind = rule.get("type", "")
        val = rule.get("value", 0)
        hit = False
        if kind == "price_below" and price <= val:
            hit = True
        elif kind == "price_above" and price >= val:
            hit = True
        elif kind == "pct_below" and q.get("change_pct", 0) <= val:
            hit = True
        elif kind == "pct_above" and q.get("change_pct", 0) >= val:
            hit = True
        if hit:
            msg = "%s：%s 现价 %.2f（%+.2f%%），规则「%s」%s" % (
                sym, q.get("name", ""), price, q.get("change_pct", 0),
                rule.get("note") or kind, rule.get("action", ""))
            fired.append((rid, msg))

    for rid, msg in fired:
        try:
            subprocess.run(["curl", "-sS", "-m", "10", "-X", "POST",
                            c["TASKHUB_URL"].rstrip("/") + "/alerts",
                            "-H", "X-Token: " + c["TASKHUB_TOKEN"],
                            "-H", "Content-Type: application/json",
                            "-d", json.dumps({"text": msg}, ensure_ascii=False)],
                           capture_output=True, timeout=15)
            sent[rid] = today
            print("提醒:", msg)
        except Exception as e:
            print("提醒失败:", e)
    if fired:
        json.dump(sent, open(RULES_SENT, "w"), indent=1)


def main():
    watch = DEFAULT
    # 优先用手机维护的自选（中转站），其次本地文件
    try:
        c = conf()
        r = subprocess.run(["curl", "-sS", "-m", "10", c["TASKHUB_URL"].rstrip("/") + "/watchlist",
                            "-H", "X-Token: " + c["TASKHUB_TOKEN"]],
                           capture_output=True, timeout=15)
        remote = json.loads(r.stdout.decode())
        if remote.get("text"):
            watch = json.loads(remote["text"])
    except Exception:
        pass
    if watch is DEFAULT and os.path.exists(CONF):
        try:
            watch = json.load(open(CONF))
        except Exception:
            pass
    out = {"updated": int(time.time()), "items": []}
    for w in watch:
        q = quote(w["symbol"])
        out["items"].append({"symbol": w["symbol"], "name": w.get("name", w["symbol"]), **q})
    # 持仓里的标的也要拉行情（即使没加进自选）
    try:
        c = conf()
        r = subprocess.run(["curl", "-sS", "-m", "10", c["TASKHUB_URL"].rstrip("/") + "/holdings",
                            "-H", "X-Token: " + c["TASKHUB_TOKEN"]],
                           capture_output=True, timeout=15)
        hd = json.loads(r.stdout.decode())
        if hd.get("text"):
            for h in json.loads(hd["text"]).get("items", []):
                sym = h.get("symbol", "")
                if not sym or sym.startswith("IE00"):
                    continue
                if not any(w["symbol"] == sym for w in out["items"]):
                    q = quote(sym)
                    out["items"].append({"symbol": sym, "name": h.get("name", sym), **q})
    except Exception:
        pass
    try:
        check_rules(out, conf())
    except Exception as e:
        print("规则检查失败:", e)
    f = fund_quote()
    if f:
        out["items"].append(f)
    json.dump(out, open(OUT, "w"), ensure_ascii=False, indent=1)
    print(json.dumps(out, ensure_ascii=False)[:300])
    try:
        c = conf()
        req = urllib.request.Request(c["TASKHUB_URL"].rstrip("/") + "/market",
                                     data=json.dumps({"text": json.dumps(out, ensure_ascii=False)},
                                                     ensure_ascii=False).encode(),
                                     headers={"X-Token": c["TASKHUB_TOKEN"],
                                              "Content-Type": "application/json"},
                                     method="POST")
        urllib.request.urlopen(req, timeout=15).read()
        print("已上传中转站")
    except Exception as e:
        print("上传失败:", e)


if __name__ == "__main__":
    main()
