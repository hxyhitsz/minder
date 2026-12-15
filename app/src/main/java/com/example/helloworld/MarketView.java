package com.example.helloworld;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 把行情数据渲染成「股价看板」视图（和 今日概览 / 本周热量 同一套 view 机制）。
 * 写进 views/market/index.html，首页卡片区与看板页都会自动出现。
 */
public class MarketView {

    public static final String VIEW_ID = "market";

    /** 用最新行情刷新视图；返回是否有更新。 */
    public static boolean refresh(Context c) {
        try {
            JSONObject r = TaskHub.fetchMarket(c);
            String text = r.optString("text", "");
            if (text.isEmpty()) return false;
            JSONObject data = new JSONObject(text);
            JSONObject hold = new JSONObject();
            try {
                String ht = TaskHub.fetchHoldings(c).optString("text", "");
                if (!ht.isEmpty()) hold = new JSONObject(ht);
            } catch (Exception ignored) {
            }
            JSONObject virt = new JSONObject();
            try {
                String vt = TaskHub.fetchVirtual(c).optString("text", "");
                if (!vt.isEmpty()) virt = new JSONObject(vt);
            } catch (Exception ignored) {
            }
            JSONObject watch = new JSONObject();
            try {
                String wt = TaskHub.fetchWatchlist(c).optString("text", "");
                if (!wt.isEmpty()) watch = new JSONObject().put("items", new JSONArray(wt));
            } catch (Exception ignored) {
            }
            String review = "";
            try {
                review = TaskHub.fetchReview(c).optString("text", "");
            } catch (Exception ignored) {
            }
            String strategy = "";
            try {
                strategy = TaskHub.fetchStrategy(c).optString("text", "");
            } catch (Exception ignored) {
            }
            String advice = "";
            try {
                advice = TaskHub.fetchAdvice(c).optString("text", "");
            } catch (Exception ignored) {
            }
            String alerts = "";
            try {
                org.json.JSONArray arr = TaskHub.fetchAlerts(c).optJSONArray("alerts");
                StringBuilder sb = new StringBuilder();
                for (int i = 0; arr != null && i < arr.length() && i < 5; i++) {
                    org.json.JSONObject a = arr.optJSONObject(i);
                    if (a == null || a.optInt("seen", 0) == 1) continue;
                    sb.append("<div class=\"al\">").append(esc(a.optString("text"))).append("</div>");
                }
                alerts = sb.toString();
            } catch (Exception ignored) {
            }
            String html = render(data, hold, virt, watch, review, strategy, alerts, advice);
            if (html == null) return false;
            File dir = ViewStore.viewDir(c, VIEW_ID);
            if (!dir.exists() && !dir.mkdirs()) return false;
            String old = "";
            File idx = new File(dir, "index.html");
            if (idx.exists()) old = new String(java.nio.file.Files.readAllBytes(idx.toPath()),
                    StandardCharsets.UTF_8);
            if (!html.equals(old)) {
                try (FileOutputStream out = new FileOutputStream(idx)) {
                    out.write(html.getBytes(StandardCharsets.UTF_8));
                }
                try (FileOutputStream out = new FileOutputStream(new File(dir, "view.json"))) {
                    out.write(("{\"title\":\"股价看板\",\"gen\":\"market\"}")
                            .getBytes(StandardCharsets.UTF_8));
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String render(JSONObject data, JSONObject holdings, JSONObject virtualPos,
                                 JSONObject watchlist, String review, String strategy,
                                 String alerts, String advice) {
        JSONArray items = data.optJSONArray("items");
        if (items == null || items.length() == 0) return null;

        // 头部：拿第一个指数（或第一个标的）画面积图
        JSONObject main = null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o == null) continue;
            if (main == null) main = o;
            if (o.optString("symbol").contains("IXIC")) {
                main = o;
                break;
            }
        }
        double[] hist = new double[0];
        if (main != null) {
            JSONArray h = main.optJSONArray("hist");
            if (h != null) {
                hist = new double[h.length()];
                for (int i = 0; i < h.length(); i++) hist[i] = h.optDouble(i, 0);
            }
        }

        java.util.Set<String> heldSyms = new java.util.HashSet<>();
        JSONArray held = holdings.optJSONArray("items");
        for (int i = 0; held != null && i < held.length(); i++) {
            JSONObject h = held.optJSONObject(i);
            if (h != null) heldSyms.add(h.optString("symbol", "").toUpperCase());
        }

        Portfolio pf = Portfolio.compute(data, holdings);
        pf.applyVirtual(data, virtualPos);

        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o == null) continue;
            String sym = o.optString("symbol", "");
            if ("HKD=X".equals(sym)) continue;
            if (!heldSyms.isEmpty() && !heldSyms.contains(sym.toUpperCase())) continue;
            JSONObject h = findHolding(holdings, sym);
            String cost = h == null ? "" : h.optString("cost", "");
            double price = o.optDouble("price", 0);
            double costV = parseD(cost);
            double totalPct = costV > 0 ? (price - costV) / costV * 100 : 0;
            double pnlHkd = costV > 0 ? (price - costV) * sharesOf(h) * rateOf(h, items) : 0;
            String pctText = costV > 0
                    ? String.format(java.util.Locale.CHINA,
                            "%+,.0f<span class=\"p2\">%+.1f%%</span>", pnlHkd, totalPct)
                    : "—";
            String color = colorOf(pf, sym);
            double sharesV = sharesOf(h);
            double rate = rateOf(h, items);
            double invested = sharesV * costV * rate;
            rows.append("<tr class=\"clk\" onclick=\"__AudioAgent.act('editHolding','")
                    .append(esc(sym)).append("')\"><td class=\"dot\"><i style=\"background:")
                    .append(color).append("\"></i></td>")
                    .append("<td class=\"n\">").append(esc(o.optString("name")))
                    .append(o.optString("symbol").length() > 8 ? ""
                            : "<span class=\"s\">" + esc(o.optString("symbol")) + "</span>")
                    .append("</td><td class=\"v dim cost\">")
                    .append(costV > 0 ? cur(h) + String.format(java.util.Locale.CHINA, "%.1f", costV) : "—")
                    .append("</td><td class=\"v\">")
                    .append(cur(h) + String.format(java.util.Locale.CHINA, "%.1f", price))
                    .append(todayTag(o))
                    .append("</td><td class=\"v ")
                    .append(totalPct >= 0 ? "up" : "down").append("\">")
                    .append(pctText)
                    .append("</td><td class=\"v\">")
                    .append(invested > 0 ? String.format(java.util.Locale.CHINA,
                            "%,.0f<span class=\"p2\">%.0f%%</span>", invested,
                            pf.cost > 0 ? invested / pf.cost * 100 : 0) : "—")
                    .append("</td></tr>");
        }

        // 组合视角：总资产 + 今日盈亏 + 组合曲线
        double total = pf.total > 0 ? pf.total : (main == null ? 0 : main.optDouble("price", 0));
        double chg = pf.total > 0 ? pf.todayPct : (main == null ? 0 : main.optDouble("change_pct", 0));
        String headLabel = pf.total > 0 ? "我的投资组合"
                : (main == null ? "" : main.optString("name"));
        String headValue = pf.total > 0
                ? String.format(java.util.Locale.CHINA, "%,.0f HKD / %,.0f CNY",
                        pf.total, pf.totalCny)
                : String.format(java.util.Locale.CHINA, "%,.2f", total);
        double[] curve = pf.curve != null && pf.curve.length > 1 ? pf.curve : hist;
        String[] curveDates = pf.dates != null && pf.dates.length > 1 ? pf.dates
                : (main == null || main.optJSONArray("dates") == null ? null
                : toArray(main.optJSONArray("dates")));
        String chgLine = pf.total > 0
                ? String.format(java.util.Locale.CHINA, "今日 %+,.0f (%+.2f%%)", pf.todayPnl, chg)
                : String.format(java.util.Locale.CHINA, "%+.2f%% 今日", chg);
        long ts = data.optLong("updated", 0);
        String when = ts > 0 ? Ui.when(ts * 1000) : "";

        return "<!doctype html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<style>"
                + "body{margin:0;background:#0E1116;color:#D5DAE2;"
                + "font-family:-apple-system,'PingFang SC',sans-serif;padding:22px 16px 26px}"
                + ".t{font-size:12px;color:#7B8290}"
                + ".big{font-size:32px;font-weight:600;letter-spacing:-.5px;margin:4px 0 2px}"
                + ".chg{font-size:13px;margin-bottom:4px}"
                + ".tv-up{color:#5FD08A!important}"
                + ".tv-down{color:#E5677A!important}"
                + ".adv{font-size:13px;color:#CFE0FF;background:#141C28;border:1px solid #223047;"
                + "border-radius:12px;padding:11px 12px;line-height:1.6}"
                + ".alertbox{background:#241A1C;border:1px solid #3C2A2E;border-radius:12px;padding:10px 12px}"
                + ".al{font-size:12.5px;color:#F0B7C0;line-height:1.6}"
                + ".stamp{font-size:10.5px;color:#5B6472;margin:2px 0 4px}"
                + ".stats{display:grid;grid-template-columns:1fr 1fr;gap:10px;margin:8px 0 10px}"
                + ".cell{background:#141922;border:1px solid #1E2530;border-radius:14px;"
                + "padding:11px 12px}"
                + ".cell .lb{font-size:11px;color:#7B8494;margin-bottom:4px}"
                + ".cell .v1{font-size:22px;font-weight:650;color:#E9EDF3;"
                + "font-variant-numeric:tabular-nums;letter-spacing:-.3px}"
                + ".cell .v2{font-size:11px;color:#8891A0;margin-top:3px}"
                + ".cell .v1.up{color:#5FD08A}"
                + ".cell .v1.down{color:#E5677A}"
                + ".up{color:#5FD08A}.down{color:#E5677A}"
                + ".chartwrap{position:relative;margin:6px -16px 4px;padding-left:52px}"
                + ".chart{overflow-x:auto;overflow-y:hidden;-webkit-overflow-scrolling:touch}"
                + ".chart svg{display:block}"
                + ".yaxis{position:absolute;left:0;top:0;width:52px;height:200px;z-index:2;"
                + "background:linear-gradient(90deg,#0E1116 72%,rgba(14,17,22,0))}"
                + ".xrange{position:absolute;left:56px;bottom:-2px;font-size:10px;color:#6B7280}"
                + ".lg{margin:10px 0 2px}"
                + ".lgi{display:flex;align-items:center;padding:5px 0;font-size:12px}"
                + ".sw{width:10px;height:3px;border-radius:2px;margin-right:8px;display:inline-block}"
                + ".ln{flex:1;color:#C9CFD9}"
                + ".lv{color:#D5DAE2;font-variant-numeric:tabular-nums}"
                + ".vt{font-size:9px;color:#C792EA;border:1px solid #3A2F4A;border-radius:4px;"
                + "padding:0 4px;margin-left:6px}"
                + ".rv{font-size:12.5px;color:#C9CFD9;line-height:1.65;"
                + "background:#12161E;border:1px solid #1E2530;border-radius:12px;padding:12px}"
                + ".rh{font-size:12px;color:#9FC0F5;margin:8px 0 2px;font-weight:600}"
                + ".ri{padding-left:2px}"
                + ".rp{margin:2px 0}"
                + ".vbox{margin:16px 0 2px;padding:12px;border:1px solid #24304A;border-radius:12px;"
                + "background:#121826}"
                + ".vl{font-size:11px;color:#9FC0F5;margin-bottom:6px}"
                + ".vv{font-size:13px;color:#D5DAE2}"
                + "table{width:100%;border-collapse:collapse}"
                + "td{padding:12px 3px;border-bottom:1px solid #1A1F28;font-size:14px;"
                + "vertical-align:middle;text-align:center}"
                + "table.grid{table-layout:fixed;width:100%}"
                + "table.grid td.n{text-align:center;font-size:13px;padding:0 2px}"
                + ".p2{display:block;font-size:10px;opacity:.85;margin-top:1px}"
                + ".cost{font-size:12px}"
                + ".n{font-weight:500}.s{display:block;font-size:10px;color:#6B7280;margin-top:2px}"
                + ".v{text-align:right;font-variant-numeric:tabular-nums}"
                + ".dim{color:#7B8290}"
                + ".cost{font-size:12px}"
                + ".hdr td{font-size:11px;color:#6B7280;padding-bottom:4px;border-bottom:none}"
                + ".clk{cursor:pointer}"
                + ".dot{width:18px;padding-right:6px!important;border-bottom:none!important}"
                + ".dot i{display:block;width:10px;height:10px;border-radius:3px}"
                + ".dot i.vd{opacity:.5}"
                + "td.v{padding-left:6px}"
                + ".cost{font-size:12px}"
                + ".sec{font-size:12px;color:#7B8290;margin:18px 0 2px}"
                + ".btn{display:block;margin:18px 0 6px;padding:13px;text-align:center;"
                + "background:#1B2432;border:1px solid #2A313D;border-radius:12px;"
                + "color:#9FC0F5;font-size:14px}"
                + "</style></head><body>"
                + "<div class=\"t\">" + esc(headLabel) + "</div>"
                + (pf.cost > 0 ? statGrid(pf) : "")
                + "<div class=\"stamp\">" + esc(when) + "</div>"
                + multiChart(pf)
                + "<script>var el=document.getElementById('chartwrap');if(el)el.scrollLeft=el.scrollWidth;</script>"
                + (alerts.isEmpty() ? "" : "<div class=\"sec\">⚠ 盯盘提醒</div>"
                + "<div class=\"alertbox\">" + alerts + "</div>")
                + "<div class=\"sec\">我的持仓</div>"
                + "<table class=\"grid\"><colgroup><col style=\"width:14px\"><col><col style=\"width:58px\">"
                + "<col style=\"width:58px\"><col style=\"width:72px\"><col style=\"width:58px\"></colgroup>"
                + "<tr class=\"hdr\"><td></td><td>持仓</td><td class=\"v\">成本</td>"
                + "<td class=\"v\">现价</td><td class=\"v\">累计</td>"
                + "<td class=\"v\">投入</td></tr>" + rows + "</table>"
                + fundRows(holdings, items)
                + virtualRows(virtualPos, data, pf)
                + (advice.trim().isEmpty() ? "" : "<div class=\"sec\">投资建议</div>"
                + "<div class=\"adv\">" + esc(advice) + "</div>")
                + reviewBlock(review)
                + strategyBlock(strategy)
                + "<div class=\"sec\">行情</div>"
                + "<table>" + marketRows(items, heldSyms, watchlist) + "</table>"
                + "<div class=\"btn\" onclick=\"__AudioAgent.act('openInvestChat','{}')\">"
                + "跟 Agent 聊投资</div>"
                + "</body></html>";
    }

    /** 现价下面那行小字：这一只自己的今日涨跌幅（没有前收就不显示）。 */
    private static String todayTag(JSONObject q) {
        if (q == null || !q.has("prev") || q.isNull("prev")) return "";
        double price = q.optDouble("price", 0);
        double prev = q.optDouble("prev", price);
        if (prev <= 0) return "";
        double pct = (price - prev) / prev * 100;
        String cls = Math.abs(pct) < 0.005 ? "dim" : (pct > 0 ? "up" : "down");
        return "<span class=\"p2 " + cls + "\">"
                + String.format(java.util.Locale.CHINA, "%+.2f%%", pct) + "</span>";
    }

    /** 按代码找持仓条目。 */
    private static JSONObject findHolding(JSONObject holdings, String sym) {
        JSONArray items = holdings.optJSONArray("items");
        if (items == null) return null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject h = items.optJSONObject(i);
            if (h != null && sym.equalsIgnoreCase(h.optString("symbol"))) return h;
        }
        return null;
    }

    private static double parseD(String s) {
        try {
            return Double.parseDouble(s.replace(",", "").replace("+", "").trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String cur(JSONObject h) {
        return h != null && "HKD".equals(h.optString("currency", "")) ? "" : "$";
    }

    private static double sharesOf(JSONObject h) {
        if (h == null) return 0;
        try {
            return Double.parseDouble(h.optString("shares", "0").replace(",", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private static double rateOf(JSONObject h, JSONArray items) {
        return h != null && "USD".equals(h.optString("currency", "")) ? usdToHkd(items) : 1.0;
    }

    private static double usdToHkd(JSONArray items) {
        if (items == null) return 7.8;
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o != null && "HKD=X".equals(o.optString("symbol"))) {
                double v = o.optDouble("price", 0);
                if (v > 1) return v;
            }
        }
        return 7.8;
    }

    /** 顶部四宫格：现值 / 投入 / 今日 / 累计，主数字 + 人民币副行。 */
    private static String statGrid(Portfolio pf) {
        StringBuilder sb = new StringBuilder("<div class=\"stats\">");
        sb.append(stat("现值", fmt0(pf.total), fmt0(pf.totalCny), ""));
        sb.append(stat("投入", fmt0(pf.cost), fmt0(pf.costCny), ""));
        sb.append(stat("今日", String.format(java.util.Locale.CHINA, "%+,.0f", pf.todayPnl),
                String.format(java.util.Locale.CHINA, "%+,.0f", pf.todayPnlCny),
                pf.todayPnl >= 0 ? "up" : "down"));
        sb.append(stat("累计", String.format(java.util.Locale.CHINA, "%+,.0f", pf.pnl),
                String.format(java.util.Locale.CHINA, "%+,.0f", pf.pnlCny),
                pf.pnl >= 0 ? "up" : "down"));
        return sb.append("</div>").toString();
    }

    private static String stat(String label, String hkd, String cny, String tone) {
        return "<div class=\"cell\"><div class=\"lb\">" + label + "</div>"
                + "<div class=\"v1 " + tone + "\">" + hkd + "</div>"
                + "<div class=\"v2\">" + cny + " CNY</div></div>";
    }

    private static String fmt0(double v) {
        return String.format(java.util.Locale.CHINA, "%+,.0f", v).replace("+", "");
    }

    /** 投资策略：加仓/减仓条件。 */
    private static String strategyBlock(String md) {
        if (md == null || md.trim().isEmpty()) return "";
        StringBuilder html = new StringBuilder();
        for (String line : md.trim().split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("#")) {
                html.append("<div class=\"rh\">").append(esc(plain(t.replaceAll("^#+\\s*", ""))))
                        .append("</div>");
            } else if (t.startsWith("- ") || t.startsWith("* ") || t.startsWith("· ")) {
                html.append("<div class=\"ri\">· ").append(esc(plain(t.substring(2)))).append("</div>");
            } else {
                html.append("<div class=\"rp\">").append(esc(plain(t))).append("</div>");
            }
        }
        return "<div class=\"sec\">投资策略</div><div class=\"rv\">" + html + "</div>";
    }

    /** 去掉 markdown 的强调符号，保留正文。 */
    private static String plain(String s) {
        return s.replace("**", "").replace("__", "").replace("`", "");
    }

    /** 最近一次每日复盘（只展示前几段）。 */
    private static String reviewBlock(String md) {
        if (md == null || md.trim().isEmpty()) return "";
        String body = md.trim();
        String[] all = body.split("\n");
        StringBuilder keep = new StringBuilder();
        int lines = 0;
        for (String l : all) {
            if (l.trim().isEmpty()) continue;
            if (lines++ >= 12) break;
            keep.append(l).append("\n");
        }
        body = keep.toString();
        StringBuilder html = new StringBuilder();
        for (String line : body.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("# ")) continue;   // 标题已在 sec 里
            if (t.startsWith("##") || t.startsWith("###")) {
                html.append("<div class=\"rh\">").append(esc(t.replaceAll("^#+\\s*", "")))
                        .append("</div>");
            } else if (t.startsWith("- ") || t.startsWith("* ") || t.startsWith("· ")) {
                html.append("<div class=\"ri\">· ").append(esc(plain(t.substring(2)))).append("</div>");
            } else {
                html.append("<div class=\"rp\">").append(esc(plain(t))).append("</div>");
            }
        }
        return "<div class=\"sec\">最近复盘</div><div class=\"rv\">" + html + "</div>";
    }

    private static String colorOf(Portfolio pf, String sym) {
        if (pf == null || pf.series == null) return "#6B7280";
        for (Portfolio.Series sr : pf.series) {
            if (sym.equalsIgnoreCase(sr.symbol)) return sr.color;
        }
        return "#3A4350";
    }

    /** 虚拟持仓：和真实持仓同样的三列。 */
    private static String virtualRows(JSONObject virtualPos, JSONObject market, Portfolio pf) {
        JSONArray items = virtualPos.optJSONArray("items");
        if (items == null || items.length() == 0) return "";
        JSONArray quotes = market.optJSONArray("items");
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            JSONObject v = items.optJSONObject(i);
            if (v == null) continue;
            String sym = v.optString("symbol", "");
            double cost = parseD(v.optString("cost", "0"));
            JSONObject q = null;
            for (int k = 0; quotes != null && k < quotes.length(); k++) {
                JSONObject o = quotes.optJSONObject(k);
                if (o != null && sym.equalsIgnoreCase(o.optString("symbol"))) q = o;
            }
            double price = q == null ? 0 : q.optDouble("price", 0);
            double sharesV = 0;
            try {
                sharesV = Double.parseDouble(v.optString("shares", "0"));
            } catch (Exception ignored) {
            }
            boolean usd = "USD".equals(v.optString("currency", "USD"));
            double pct = cost > 0 && price > 0 ? (price - cost) / cost * 100 : 0;
            double pnlHkd = (price - cost) * sharesV * (usd ? usdToHkd(market.optJSONArray("items")) : 1.0);
            double investedHkd = sharesV * cost * (usd ? usdToHkd(market.optJSONArray("items")) : 1.0);
            rows.append("<tr class=\"clk\" onclick=\"__AudioAgent.act('editVirtual','")
                    .append(esc(sym)).append("')\"><td class=\"dot\"><i class=\"vd\" style=\"background:")
                    .append(colorOf(pf, sym)).append("\"></i></td>")
                    .append("<td class=\"n\">").append(esc(v.optString("name", sym)))
                    .append(sym.length() > 8 ? ""
                            : "<span class=\"s\">" + esc(sym) + "</span>")
                    .append("</td><td class=\"v dim cost\">")
                    .append(cost > 0 ? (usd ? "$" : "")
                            + String.format(java.util.Locale.CHINA, "%.1f", cost) : "—")
                    .append("</td><td class=\"v\">")
                    .append(price > 0 ? (usd ? "$" : "")
                            + String.format(java.util.Locale.CHINA, "%.1f", price) : "—")
                    .append("</td><td class=\"v ").append(pct >= 0 ? "up" : "down").append("\">")
                    .append(price > 0 && cost > 0
                            ? String.format(java.util.Locale.CHINA,
                            "%+,.0f<span class=\"p2\">%+.1f%%</span>", pnlHkd, pct) : "—")
                    .append("</td><td class=\"v dim\">")
                    .append(investedHkd > 0
                            ? String.format(java.util.Locale.CHINA, "%,.0f<span class=\"p2\">假设</span>",
                            investedHkd) : "—")
                    .append("</td></tr>");
        }
        if (rows.length() == 0) return "";
        return "<div class=\"sec\">虚拟持仓</div>"
                + "<table class=\"grid\"><colgroup><col style=\"width:14px\"><col><col style=\"width:58px\">"
                + "<col style=\"width:58px\"><col style=\"width:72px\"><col style=\"width:58px\"></colgroup>"
                + "<tr class=\"hdr\"><td></td><td>标的</td><td class=\"v\">成本</td>"
                + "<td class=\"v\">现价</td><td class=\"v\">累计</td>"
                + "<td class=\"v\">投入</td></tr>"
                + rows + "</table>";
    }

    /** 场外基金/没有实时报价的持仓：用上传快照里的市值和盈亏。 */
    private static String fundRows(JSONObject holdings, JSONArray marketItems) {
        JSONArray items = holdings.optJSONArray("items");
        if (items == null || items.length() == 0) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            JSONObject h = items.optJSONObject(i);
            if (h == null) continue;
            String sym = h.optString("symbol", "");
            boolean hasQuote = false;
            for (int k = 0; k < marketItems.length(); k++) {
                JSONObject q = marketItems.optJSONObject(k);
                if (q != null && sym.equalsIgnoreCase(q.optString("symbol"))) hasQuote = true;
            }
            if (hasQuote) continue;
            if (!h.optString("market_value", "").isEmpty()) {
                double pct = h.optDouble("pnl_pct", 0);
                out.append("<div class=\"sec\">基金</div><table><tr><td class=\"n\">")
                        .append(esc(h.optString("name")))
                        .append("<span class=\"s\">").append(esc(h.optString("symbol")))
                        .append("</span></td><td class=\"v\">")
                        .append(esc(h.optString("market_value")))
                        .append("</td><td class=\"v ").append(pct >= 0 ? "up" : "down")
                        .append("\">").append(String.format(java.util.Locale.CHINA, "%+.2f%%", pct))
                        .append("</td></tr></table>");
            }
        }
        return out.toString();
    }

    /** 非持仓的观察标的。 */
    private static String marketRows(JSONArray items, java.util.Set<String> held, JSONObject watchlist) {
        java.util.Set<String> wanted = new java.util.HashSet<>();
        JSONArray wl = watchlist == null ? null : watchlist.optJSONArray("items");
        for (int i = 0; wl != null && i < wl.length(); i++) {
            JSONObject w = wl.optJSONObject(i);
            if (w != null) wanted.add(w.optString("symbol", "").toUpperCase());
        }
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o == null) continue;
            String sym = o.optString("symbol", "");
            if ("HKD=X".equals(sym)) continue;
            if (held.contains(sym.toUpperCase())) continue;
            if (!wanted.isEmpty() && !wanted.contains(sym.toUpperCase())) continue;
            double chg = o.optDouble("change_pct", 0);
            rows.append("<tr><td class=\"n\">").append(esc(o.optString("name")))
                    .append("<span class=\"s\">").append(esc(sym))
                    .append("</span></td><td class=\"v\">").append(esc(o.optString("price")))
                    .append("</td><td class=\"v ").append(chg >= 0 ? "up" : "down")
                    .append("\">").append(String.format(java.util.Locale.CHINA, "%+.2f%%", chg))
                    .append("</td></tr>");
        }
        return rows.toString();
    }

    /** 渐变面积图：横向可滑，Y 轴固定在左侧，底部显示区间。 */
    private static String virtualLegend(Portfolio pf) {
        if (pf.virtualInvested <= 0) return "";
        double chg = pf.virtualValue - pf.virtualInvested;
        double pct = pf.virtualInvested > 0 ? chg / pf.virtualInvested * 100 : 0;
        return "<div class=\"vbox\">"
                + "<div class=\"vl\">假设买入 " + esc(pf.virtualLabel) + "（虚线）</div>"
                + "<div class=\"vv\">投入 HK$ " + String.format(java.util.Locale.CHINA, "%,.0f", pf.virtualInvested)
                + " → 现值 HK$ " + String.format(java.util.Locale.CHINA, "%,.0f", pf.virtualValue)
                + " <span class=\"" + (chg >= 0 ? "up" : "down") + "\">"
                + String.format(java.util.Locale.CHINA, "%+,.0f (%+.1f%%)", chg, pct)
                + "</span></div></div>";
    }

    /**
     * 分段采样：一个月以前按月（每月最后一个交易日），最近一个月按天。
     * 这样越靠近今天点越密、波动越明显，远处更平滑。
     */
    static Object[] sample(double[] v, String[] d) {
        if (v == null || d == null || v.length < 2) return new Object[]{v, d};
        int n = Math.min(v.length, d.length);
        long newest = dayOf(d[n - 1]);
        long cutoff = newest - 30L * 24 * 3600 * 1000;
        java.util.List<Double> vals = new java.util.ArrayList<>();
        java.util.List<String> dates = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            String cur = d[i];
            boolean recent = dayOf(cur) >= cutoff;
            boolean monthEnd = true;
            if (i < n - 1) {
                String next = d[i + 1];
                if (cur.length() >= 7 && next.length() >= 7 && cur.substring(0, 7).equals(next.substring(0, 7))) {
                    monthEnd = false;   // 同月后面还有数据，不是月末
                }
            }
            if (recent || monthEnd) {
                vals.add(v[i]);
                dates.add(cur);
            }
        }
        double[] ov = new double[vals.size()];
        for (int i = 0; i < ov.length; i++) ov[i] = vals.get(i);
        return new Object[]{ov, dates.toArray(new String[0])};
    }

    private static long dayOf(String d) {
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US);
            return f.parse(d).getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 多线图：分段采样 + 真实时间轴。 */
    private static String multiChart(Portfolio pf) {
        if (pf.series == null || pf.series.isEmpty() || pf.dates == null) return "";
        int h = 200, padT = 10, padB = 26, padR = 16;
        double pxPerDay = 15, pxPerOldMonth = 30;

        Object[] master = sample(pf.curve, pf.dates);
        String[] dates = (String[]) master[1];
        int n = dates.length;

        // 按日期映射 x：近一月按天，更早按月
        long newest = dayOf(dates[n - 1]);
        long cutoff = newest - 30L * 24 * 3600 * 1000;
        long oldest = dayOf(dates[0]);
        long oldSpan = Math.max(1, cutoff - oldest);
        int oldMonths = Math.max(1, (int) Math.round(oldSpan / (30.0 * 24 * 3600 * 1000)));
        double widthOld = oldMonths * pxPerOldMonth;
        double widthRecent = 30 * pxPerDay;
        int w = Math.max(520, (int) (widthOld + widthRecent) + 24);
        double x0 = 8, x1 = w - padR;

        java.util.List<double[]> lines = new java.util.ArrayList<>();
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        java.util.List<String[]> lineDates = new java.util.ArrayList<>();
        for (Portfolio.Series sr : pf.series) {
            if (sr.values == null) continue;
            Object[] sp = sample(sr.values, pf.dates);
            double[] v = (double[]) sp[0];
            // 转成相对成本的百分比，所有线共用 0% 基准
            double base = sr.invested > 0 ? sr.invested : 0;
            if (base > 0) {
                double[] pct = new double[v.length];
                for (int i = 0; i < v.length; i++) {
                    pct[i] = v[i] > 0 ? (v[i] - base) / base * 100 : 0;
                }
                v = pct;
            }
            lines.add(v);
            lineDates.add((String[]) sp[1]);
            for (double x : v) {
                if (Double.isNaN(x)) continue;
                lo = Math.min(lo, x);
                hi = Math.max(hi, x);
            }
        }
        if (lines.isEmpty()) return "";
        // Y 轴固定 ±40%
        lo = -40;
        hi = 40;
        double rng = hi - lo;

        StringBuilder grid = new StringBuilder();
        StringBuilder yLabs = new StringBuilder();
        double[] ticks = {40, 20, 0, -20, -40};
        for (double tv : ticks) {
            double yy = padT + (h - padT - padB) * (1 - (tv - lo) / rng);
            boolean zero = tv == 0;
            grid.append("<line x1=\"0\" y1=\"").append(fmt(yy)).append("\" x2=\"").append(w)
                    .append("\" y2=\"").append(fmt(yy)).append("\" stroke=\"")
                    .append(zero ? "#4A5464" : "#1A1F28").append("\"/>");
            yLabs.append("<text x=\"4\" y=\"").append(fmt(yy + 4))
                    .append("\" fill=\"").append(zero ? "#C6CCD6" : "#9AA3B2")
                    .append("\" font-size=\"10\">")
                    .append(String.format(java.util.Locale.CHINA, "%+.0f%%", tv))
                    .append("</text>");
        }

        StringBuilder paths = new StringBuilder();
        int idx = 0;
        for (Portfolio.Series sr : pf.series) {
            double[] v = lines.get(idx);
            String[] sd = lineDates.get(idx);
            idx++;
            StringBuilder d = new StringBuilder();
            for (int i = 0; i < v.length; i++) {
                String dt = i < sd.length ? sd[i] : null;
                if (dt == null) break;
                double xx = xFor(dt, x0, x1, oldest, cutoff, newest, widthOld, widthRecent);
                double yy = padT + (h - padT - padB) * (1 - (v[i] - lo) / rng);
                d.append(i == 0 ? "M " : " L ").append(fmt(xx)).append(" ").append(fmt(yy));
            }
            String dash = sr.virtual ? " stroke-dasharray=\"7 5\"" : "";
            paths.append("<path d=\"").append(d).append("\" fill=\"none\" stroke=\"").append(sr.color)
                    .append("\" stroke-width=\"").append(sr.virtual ? "1.8" : "2.2").append("\"")
                    .append(dash).append(" stroke-linejoin=\"round\"/>");
        }

        // X 轴：旧月份每 2 个月标一次，最近一月每 10 天标一次
        StringBuilder xLabs = new StringBuilder();
        int monthCount = 0;
        for (int i = 0; i < n; i++) {
            String d = dates[i];
            if (d == null || d.length() < 10) continue;
            boolean recent = dayOf(d) >= cutoff;
            boolean monthStart = i == 0 || !d.substring(5, 7).equals(dates[i - 1].substring(5, 7));
            if (monthStart && !recent) monthCount++;
            boolean monthTick = monthStart && !recent && (monthCount % 2 == 1);
            boolean dayTick = recent && (i % 7 == 0);
            if (!monthTick && !dayTick) continue;
            double xx = xFor(d, x0, x1, oldest, cutoff, newest, widthOld, widthRecent);
            xLabs.append("<text x=\"").append(fmt(xx)).append("\" y=\"").append(h - 7)
                    .append("\" fill=\"#6B7280\" font-size=\"9\" text-anchor=\"middle\">")
                    .append(esc(recent ? d.substring(5) : d.substring(2, 7))).append("</text>");
        }

        return "<div class=\"chartwrap\">"
                + "<div class=\"yaxis\"><svg width=\"52\" height=\"" + h + "\">"
                + yLabs + "</svg></div>"
                + "<div class=\"chart\" id=\"chartwrap\">"
                + "<svg viewBox=\"0 0 " + w + " " + h + "\" width=\"" + w + "\" height=\"" + h
                + "\" style=\"overflow:hidden\">"
                + grid + paths + xLabs + "</svg></div></div>";
    }

    /** 日期 → x 坐标（近一月按天、之前按月压缩）。 */
    private static double xFor(String date, double x0, double x1, long oldest, long cutoff,
                               long newest, double widthOld, double widthRecent) {
        long t = dayOf(date);
        if (t <= 0) return x0;
        double spanOld = Math.max(1, cutoff - oldest);
        double spanNew = Math.max(1, newest - cutoff);
        if (t <= cutoff) {
            return x0 + (t - oldest) / spanOld * widthOld;
        }
        return x0 + widthOld + (t - cutoff) / spanNew * widthRecent;
    }

    /** 历史曲线图例：每只持仓一行。 */
    private static String seriesLegend(Portfolio pf) {
        if (pf.series == null || pf.series.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("<div class=\"lg\">");
        for (Portfolio.Series sr : pf.series) {
            double chg = sr.current - sr.invested;
            double pct = sr.invested > 0 ? chg / sr.invested * 100 : 0;
            sb.append("<div class=\"lgi\"><span class=\"sw\" style=\"background:").append(sr.color)
                    .append("\"></span><span class=\"ln\">").append(esc(sr.name))
                    .append(sr.virtual ? "<span class=\"vt\">假设</span>" : "")
                    .append("</span><span class=\"lv\">")
                    .append(String.format(java.util.Locale.CHINA, "%,.0f", sr.current))
                    .append(" <span class=\"").append(chg >= 0 ? "up" : "down").append("\">")
                    .append(String.format(java.util.Locale.CHINA, "%+.1f%%", pct))
                    .append("</span></span></div>");
        }
        return sb.append("</div>").toString();
    }

    /** 把 (值, 日期) 一起聚合成周线，返回 {double[], String[]}。 */
    private static Object[] weeklyPair(double[] v, String[] d) {
        return weekly(v, d);
    }

    private static String areaChart(Object[] pair, String color, boolean money, Object[] extraPair) {
        double[] cs = (double[]) pair[0];
        String[] dates = (String[]) pair[1];
        double[] extra = extraPair == null ? null : (double[]) extraPair[0];
        int perPoint = 22, padL = 8, padR = 16, padT = 10, padB = 26, h = 200;
        if (cs == null || cs.length < 2) {
            return "<div class=\"chart\"><svg height=\"" + h + "\" width=\"100%\"></svg></div>";
        }
        int w = Math.max(520, cs.length * perPoint + padL + padR);
        double lo = cs[0], hi = cs[0];
        for (double c : cs) {
            lo = Math.min(lo, c);
            hi = Math.max(hi, c);
        }
        if (extra != null) {
            for (double c : extra) {
                if (c <= 0) continue;
                lo = Math.min(lo, c);
                hi = Math.max(hi, c);
            }
        }
        if (hi == lo) hi = lo + 1;
        double rng = hi - lo;

        StringBuilder grid = new StringBuilder();
        StringBuilder yAxis = new StringBuilder();
        for (int k = 0; k <= 2; k++) {
            double v = hi - rng * k / 2.0;   // +40 / 0 / -40
            double y = padT + (h - padT - padB) * k / 2.0;
            grid.append("<line x1=\"0\" y1=\"").append(fmt(y))
                    .append("\" x2=\"").append(w).append("\" y2=\"").append(fmt(y))
                    .append("\" stroke=\"#1A1F28\" stroke-width=\"1\"/>");
            String lab = v >= 10000
                    ? String.format(java.util.Locale.CHINA, "%.1fk", v / 1000)
                    : String.format(java.util.Locale.CHINA, "%.1f", v);
            yAxis.append("<text x=\"4\" y=\"").append(fmt(y + 4))
                    .append("\" fill=\"#9AA3B2\" font-size=\"10\">").append(lab).append("</text>");
        }

        StringBuilder path = new StringBuilder();
        StringBuilder area = new StringBuilder();
        double x0 = padL, x1 = w - padR;
        for (int i = 0; i < cs.length; i++) {
            double x = x0 + i * (x1 - x0) / (cs.length - 1);
            double y = padT + (h - padT - padB) * (1 - (cs[i] - lo) / rng);
            path.append(i == 0 ? "M " : " L ").append(fmt(x)).append(" ").append(fmt(y));
        }
        area.append(path).append(" L ").append(fmt(x1)).append(" ").append(h - padB)
                .append(" L ").append(fmt(x0)).append(" ").append(h - padB).append(" Z");

        String id = "g" + Math.abs((color + cs.length).hashCode());
        StringBuilder xLabels = new StringBuilder();
        if (dates != null && dates.length > 1) {
            for (int i = 0; i < dates.length; i++) {
                String d = dates[i];
                if (d == null || d.length() < 10) continue;
                boolean first = i == 0;
                boolean monthStart = !first && !d.substring(5, 7).equals(dates[i - 1].substring(5, 7));
                if (!first && !monthStart) continue;
                double x = x0 + i * (x1 - x0) / (cs.length - 1);
                xLabels.append("<text x=\"").append(fmt(x)).append("\" y=\"").append(h - 7)
                        .append("\" fill=\"#6B7280\" font-size=\"10\" text-anchor=\"middle\">")
                        .append(esc(d.substring(5))).append("</text>");
            }
        }
        return "<div class=\"chartwrap\">"
                + "<div class=\"yaxis\"><svg width=\"52\" height=\"" + h + "\">"
                + yAxis + "</svg></div>"
                + "<div class=\"chart\" id=\"chartwrap\">"
                + "<svg viewBox=\"0 0 " + w + " " + h + "\" width=\"" + w + "\" height=\"" + h
                + "\" style=\"overflow:hidden\">"
                + "<defs><linearGradient id=\"" + id + "\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"1\">"
                + "<stop offset=\"0%\" stop-color=\"" + color + "\" stop-opacity=\".38\"/>"
                + "<stop offset=\"100%\" stop-color=\"" + color + "\" stop-opacity=\"0\"/>"
                + "</linearGradient></defs>"
                + grid
                + "<path d=\"" + area + "\" fill=\"url(#" + id + ")\"/>"
                + "<path d=\"" + path + "\" fill=\"none\" stroke=\"" + color
                + "\" stroke-width=\"2\" stroke-linejoin=\"round\"/>"
                + dashed(extra, lo, hi, rng, x0, x1, h, padT, padB)
                + xLabels
                + "</svg></div></div>";
    }

    /** 第二条虚线（假设买入的市值曲线），和 Y 轴共用刻度。 */
    private static String dashed(double[] ys, double lo, double hi, double rng,
                                 double x0, double x1, int h, int padT, int padB) {
        if (ys == null || ys.length < 2) return "";
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < ys.length; i++) {
            if (ys[i] <= 0) {
                d.append(i == 0 ? "M " : " L ").append(fmt(x0 + i * (x1 - x0) / (ys.length - 1)))
                        .append(" ").append(h - padB);
                continue;
            }
            double x = x0 + i * (x1 - x0) / (ys.length - 1);
            double y = padT + (h - padT - padB) * (1 - (ys[i] - lo) / rng);
            d.append(i == 0 ? "M " : " L ").append(fmt(x)).append(" ").append(fmt(y));
        }
        return "<path d=\"" + d + "\" fill=\"none\" stroke=\"#9FC0F5\" stroke-width=\"1.8\" "
                + "stroke-dasharray=\"6 5\" stroke-linejoin=\"round\"/>";
    }

    /** 把日线聚合成周线（每 ISO 周取最后一个收盘）。 */
    public static Object[] weekly(double[] v, String[] d) {
        if (v == null || d == null || v.length < 2) {
            return new Object[]{v, d};
        }
        java.util.List<Double> vals = new java.util.ArrayList<>();
        java.util.List<String> dates = new java.util.ArrayList<>();
        int n = Math.min(v.length, d.length);
        String lastWeek = null;
        java.util.Calendar cal = java.util.Calendar.getInstance();
        for (int i = 0; i < n; i++) {
            String date = d[i] == null ? "" : d[i];
            String week = date;
            try {
                cal.setTime(new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(date));
                week = cal.get(java.util.Calendar.YEAR) + "-W" + cal.get(java.util.Calendar.WEEK_OF_YEAR);
            } catch (Exception ignored) {
            }
            if (week.equals(lastWeek)) {
                vals.set(vals.size() - 1, v[i]);
                dates.set(dates.size() - 1, date);
            } else {
                vals.add(v[i]);
                dates.add(date);
                lastWeek = week;
            }
        }
        double[] ov = new double[vals.size()];
        for (int i = 0; i < ov.length; i++) ov[i] = vals.get(i);
        return new Object[]{ov, dates.toArray(new String[0])};
    }

    private static String[] toArray(JSONArray a) {
        String[] out = new String[a.length()];
        for (int i = 0; i < a.length(); i++) out[i] = a.optString(i, "");
        return out;
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.US, "%.1f", v);
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
