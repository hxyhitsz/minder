package com.example.helloworld;

import org.json.JSONArray;
import org.json.JSONObject;

/** 把行情 + 持仓合成组合视角：总资产、今日盈亏、近一月组合曲线（全部折算成 HKD）。 */
public class Portfolio {

    public double total;          // 总资产 HKD
    public double todayPnl;       // 今日盈亏 HKD
    public double todayPct;       // 今日涨跌 %
    public double cost;           // 成本 HKD
    public double pnl;            // 累计盈亏 HKD
    public double hkdToCny = 0.85;   // 港元 → 人民币
    public double totalCny, costCny, pnlCny, todayPnlCny;
    public double[] curve;        // 组合市值曲线（近一年日线）
    public String[] dates;        // 与 curve 对齐的日期
    /** 虚拟买入（假设买入）对应的第二组数据 */
    public double[] virtualCurve;
    public double virtualInvested;   // 投入（HKD）
    public double virtualValue;      // 当前市值（HKD）
    public String virtualLabel = "";

    /** 一条持仓曲线（真实或虚拟）。 */
    public static class Series {
        public String symbol = "";
        public String name = "";
        public boolean virtual;
        public double[] values;      // 与 p.dates 对齐的市值（HKD）
        public double invested;      // 投入（HKD）
        public double current;       // 当前市值（HKD）
        public double todayPct;      // 今日涨跌 %（这一只自己的）
        public String color = "#9FC0F5";
    }

    public java.util.List<Series> series = new java.util.ArrayList<>();
    java.util.List<Object[]> pendingSeries = new java.util.ArrayList<>();
    java.util.List<Object[]> flatSeries = new java.util.ArrayList<>();
    public String currency = "HKD";

    public static Portfolio compute(JSONObject market, JSONObject holdings) {
        Portfolio p = new Portfolio();
        if (market == null || holdings == null) return p;
        JSONArray items = market.optJSONArray("items");
        JSONArray holds = holdings.optJSONArray("items");
        if (items == null || holds == null) return p;

        // HKD=X 是「1 美元兑多少港元」
        double usdToHkd = 7.8, usdToCny = 7.1;
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o == null) continue;
            if ("HKD=X".equals(o.optString("symbol"))) {
                double v = o.optDouble("price", 0);
                if (v > 1) usdToHkd = v;
            } else if ("CNY=X".equals(o.optString("symbol"))) {
                double v = o.optDouble("price", 0);
                if (v > 1) usdToCny = v;
            }
        }
        p.hkdToCny = usdToHkd > 0 ? usdToCny / usdToHkd : 0.85;

        // 按日期对齐各标的的历史，合成组合净值曲线
        java.util.TreeMap<String, Double> sum = new java.util.TreeMap<>();
        java.util.TreeMap<String, java.util.Map<String, Double>> per = new java.util.TreeMap<>();
        java.util.List<String> masterDates = null;
        double staticTotal = 0;

        for (int i = 0; i < holds.length(); i++) {
            JSONObject h = holds.optJSONObject(i);
            if (h == null) continue;
            String sym = h.optString("symbol", "");
            double shares = parse(h.optString("shares", "0"));
            double rate = "USD".equals(h.optString("currency", "")) ? usdToHkd : 1.0;
            JSONObject q = find(items, sym);
            if (q != null && q.optDouble("price", 0) > 0) {
                double price = q.optDouble("price", 0);
                // 行情里没有前收（基金净值偶尔缺）时 todayPct 记为 NaN，界面就别硬塞 0.00%
                boolean hasPrev = q.has("prev") && !q.isNull("prev");
                double prev = q.optDouble("prev", price);
                double cost = parse(h.optString("cost", "0"));
                p.total += shares * price * rate;
                p.todayPnl += shares * (price - prev) * rate;
                p.pnl += shares * (price - cost) * rate;
                p.cost += shares * cost * rate;

                JSONArray hist = q.optJSONArray("hist");
                JSONArray dates = q.optJSONArray("dates");
                if (hist != null && dates != null && hist.length() > 1
                        && dates.length() == hist.length()) {
                    // 记录该持仓自己的曲线（单位 HKD）
                    Series sr = new Series();
                    sr.symbol = sym;
                    sr.name = h.optString("name", sym);
                    sr.invested = shares * cost * rate;
                    sr.current = shares * price * rate;
                    sr.todayPct = hasPrev && prev > 0 ? (price - prev) / prev * 100 : Double.NaN;
                    sr.virtual = false;
                    p.pendingSeries.add(new Object[]{sr, hist, dates, shares * rate});
                    java.util.Map<String, Double> m = new java.util.HashMap<>();
                    for (int k = 0; k < hist.length(); k++) {
                        m.put(dates.optString(k, ""), hist.optDouble(k, 0) * shares * rate);
                    }
                    per.put(sym, m);
                    if (masterDates == null || dates.length() > masterDates.size()) {
                        java.util.List<String> ds = new java.util.ArrayList<>();
                        for (int k = 0; k < dates.length(); k++) ds.add(dates.optString(k, ""));
                        masterDates = ds;
                    }
                } else {
                    staticTotal += shares * price * rate;
                    Series sr = new Series();
                    sr.symbol = sym;
                    sr.name = h.optString("name", sym);
                    sr.virtual = false;
                    sr.invested = shares * cost * rate;
                    sr.current = shares * price * rate;
                    sr.todayPct = hasPrev && prev > 0 ? (price - prev) / prev * 100 : Double.NaN;
                    p.flatSeries.add(new Object[]{sr, shares * price * rate});
                }
            } else {
                double mv = parse(h.optString("market_value", "0")) * rate;
                p.total += mv;
                p.todayPnl += parse(h.optString("today_pnl", "0")) * rate;
                p.pnl += parse(h.optString("pnl", "0")) * rate;
                staticTotal += mv;
            }
        }

        if (masterDates != null && !per.isEmpty()) {
            double[] curve = new double[masterDates.size()];
            for (int k = 0; k < masterDates.size(); k++) {
                double v = staticTotal;
                String d = masterDates.get(k);
                for (java.util.Map<String, Double> m : per.values()) {
                    Double x = m.get(d);
                    if (x != null) v += x;
                }
                curve[k] = v;
            }
            // 缺失日期导致的坑用前值填平
            for (int k = 1; k < curve.length; k++) {
                if (curve[k] <= staticTotal && curve[k - 1] > staticTotal) curve[k] = curve[k - 1];
            }
            p.curve = curve;
            p.dates = masterDates.toArray(new String[0]);
            String[] PALETTE = {"#5FD08A", "#E5B567", "#9FC0F5", "#C792EA", "#F08AA0"};
            int ci = 0;
            for (Object[] o : p.pendingSeries) {
                Series sr = (Series) o[0];
                JSONArray hist = (JSONArray) o[1];
                JSONArray ds = (JSONArray) o[2];
                double factor = (Double) o[3];
                java.util.Map<String, Double> m = new java.util.HashMap<>();
                for (int k = 0; k < hist.length(); k++) {
                    m.put(ds.optString(k, ""), hist.optDouble(k, 0) * factor);
                }
                double[] vals = new double[p.dates.length];
                double carry = 0;
                for (int k = 0; k < p.dates.length; k++) {
                    Double v = m.get(p.dates[k]);
                    if (v != null) carry = v;
                    vals[k] = carry;
                }
                sr.values = vals;
                sr.color = PALETTE[ci++ % PALETTE.length];
                p.series.add(sr);
            }
            p.pendingSeries.clear();
            for (Object[] o : p.flatSeries) {
                Series sr = (Series) o[0];
                double val = (Double) o[1];
                sr.values = new double[p.dates.length];
                for (int k = 0; k < sr.values.length; k++) sr.values[k] = val;
                sr.color = PALETTE[ci++ % PALETTE.length];
                p.series.add(sr);
            }
            p.flatSeries.clear();
        }
        p.totalCny = p.total * p.hkdToCny;
        p.costCny = p.cost * p.hkdToCny;
        p.pnlCny = p.pnl * p.hkdToCny;
        p.todayPnlCny = p.todayPnl * p.hkdToCny;
        if (p.total > 0) p.todayPct = p.todayPnl / (p.total - p.todayPnl) * 100;
        return p;
    }

    /** 叠加一个虚拟买入：按投入金额/成本价折算份额，用历史价画出假设曲线。 */
    public void applyVirtual(JSONObject market, JSONObject virtualPos) {
        if (market == null || virtualPos == null) return;
        JSONArray items = market.optJSONArray("items");
        JSONArray list = virtualPos.optJSONArray("items");
        if (items == null || list == null || list.length() == 0) return;

        double usdToHkd = 7.8;
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o != null && "HKD=X".equals(o.optString("symbol"))) {
                double v = o.optDouble("price", 0);
                if (v > 1) usdToHkd = v;
            }
        }

        double[] sum = null;
        double invested = 0, value = 0;
        StringBuilder label = new StringBuilder();
        for (int i = 0; i < list.length(); i++) {
            JSONObject v = list.optJSONObject(i);
            if (v == null) continue;
            String sym = v.optString("symbol", "");
            JSONObject q = find(items, sym);
            if (q == null) continue;
            double cost = parse(v.optString("cost", "0"));
            double sharesV = parse(v.optString("shares", "0"));
            double amount = sharesV * cost;   // 投入（原币）= 份额 × 成本
            if (cost <= 0 || amount <= 0) continue;
            boolean usd = "USD".equals(v.optString("currency", "USD"));
            double rate = usd ? usdToHkd : 1.0;
            double shares = sharesV;

            invested += amount * rate;
            value += shares * q.optDouble("price", 0) * rate;

            JSONArray hist = q.optJSONArray("hist");
            JSONArray dates = q.optJSONArray("dates");
            if (hist != null && dates != null && hist.length() > 1
                    && dates.length() == hist.length() && this.dates != null) {
                java.util.Map<String, Double> m = new java.util.HashMap<>();
                for (int k = 0; k < hist.length(); k++) {
                    m.put(dates.optString(k, ""), hist.optDouble(k, 0) * shares * rate);
                }
                if (sum == null) sum = new double[this.dates.length];
                double carry = m.containsKey(this.dates[0]) ? m.get(this.dates[0]) : 0;
                for (int k = 0; k < this.dates.length; k++) {
                    Double v2 = m.get(this.dates[k]);
                    if (v2 != null) carry = v2;
                    sum[k] += carry;
                }
            }
            if (label.length() > 0) label.append(" + ");
            label.append(sym);

            // 虚拟持仓也作为一条曲线（虚线）
            JSONArray vh = q.optJSONArray("hist");
            JSONArray vd = q.optJSONArray("dates");
            if (vh != null && vd != null && this.dates != null && vh.length() == vd.length()) {
                java.util.Map<String, Double> m = new java.util.HashMap<>();
                for (int k = 0; k < vh.length(); k++) {
                    m.put(vd.optString(k, ""), vh.optDouble(k, 0) * shares * rate);
                }
                Series sr = new Series();
                sr.symbol = sym;
                sr.name = v.optString("name", sym);
                sr.virtual = true;
                sr.invested = amount * rate;
                sr.current = shares * q.optDouble("price", 0) * rate;
                sr.values = new double[this.dates.length];
                double carry = 0;
                for (int k = 0; k < this.dates.length; k++) {
                    Double x = m.get(this.dates[k]);
                    if (x != null) carry = x;
                    sr.values[k] = carry;
                }
                this.series.add(sr);
            }
        }
        this.virtualCurve = sum;
        this.virtualInvested = invested;
        this.virtualValue = value;
        this.virtualLabel = label.toString();
    }



    private static JSONObject find(JSONArray items, String sym) {
        if (sym == null || sym.isEmpty()) return null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject o = items.optJSONObject(i);
            if (o != null && sym.equalsIgnoreCase(o.optString("symbol"))) return o;
        }
        return null;
    }

    private static double parse(String s) {
        try {
            return Double.parseDouble(s.replace(",", "").replace("+", "").trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
