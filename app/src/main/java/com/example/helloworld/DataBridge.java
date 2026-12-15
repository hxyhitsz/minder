package com.example.helloworld;

import android.content.Context;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

/**
 * 给自定义视图用的只读数据桥：window.__AudioAgent.call(method, argsJson) -> JSON 字符串。
 *
 * 只暴露语义化查询，不暴露 SQL；视图不能改数据（写入仍走 App 的录音/抽取流程）。
 */
public class DataBridge {
    /** 接口版本，视图 manifest 里可以声明兼容的版本。 */
    public static final int API_VERSION = 1;

    /** 由宿主 Activity 处理动作（比如在当前页面弹编辑框，不跳走）。 */
    public interface Host {
        boolean onAction(String action, String symbol);
    }

    private final Context app;
    private Host host;

    public DataBridge(Context c) {
        this.app = c.getApplicationContext();
    }

    public DataBridge setHost(Host h) {
        this.host = h;
        return this;
    }

    /** 视图发起的动作（目前只有打开某个主题的对话）。 */
    @JavascriptInterface
    public String act(String action, String argsJson) {
        try {
            String raw = argsJson == null ? "" : argsJson.trim();
            JSONObject args;
            try {
                args = new JSONObject(raw.isEmpty() ? "{}" : raw);
            } catch (Exception e) {
                // 允许直接传字符串参数（比如 symbol）
                args = new JSONObject();
                if (!raw.isEmpty()) args.put("symbol", raw);
            }
            if ("editHolding".equals(action) || "editVirtual".equals(action)) {
                if (host != null && host.onAction(action, args.optString("symbol", ""))) {
                    return ok(new JSONObject().put("ok", true));
                }
                android.content.Intent i = new android.content.Intent(app, HomeActivity.class)
                        .putExtra("editKind", action.equals("editHolding") ? "holding" : "virtual")
                        .putExtra("editSymbol", args.optString("symbol", ""))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
                app.startActivity(i);
                return ok(new JSONObject().put("ok", true));
            }
            if ("openInvestChat".equals(action)) {
                android.content.Intent i = new android.content.Intent(app, ChatActivity.class)
                        .putExtra(ChatActivity.EXTRA_TOPIC, "invest")
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                app.startActivity(i);
                return ok(new JSONObject().put("ok", true));
            }
            return err("unknown action: " + action);
        } catch (Exception e) {
            return err(e.toString());
        }
    }

    @JavascriptInterface
    public String call(String method, String argsJson) {
        try {
            String raw = argsJson == null ? "" : argsJson.trim();
            JSONObject args;
            try {
                args = new JSONObject(raw.isEmpty() ? "{}" : raw);
            } catch (Exception e) {
                // 允许直接传字符串参数（比如 symbol）
                args = new JSONObject();
                if (!raw.isEmpty()) args.put("symbol", raw);
            }
            Object data;
            switch (method == null ? "" : method) {
                case "meta":
                    return ok(new JSONObject()
                            .put("api", API_VERSION)
                            .put("app", "AudioAgent")
                            .put("today", today()));
                case "summary.today":
                    data = summaryToday();
                    break;
                case "ledger.range":
                    data = ledgerRange(args.optLong("from", 0), args.optLong("to", Long.MAX_VALUE),
                            args.optString("type", ""));
                    break;
                case "ledger.daily":
                    data = ledgerDaily(Math.max(1, Math.min(90, args.optInt("days", 7))));
                    break;
                case "notes.recent":
                    data = notesRecent(Math.max(1, Math.min(50, args.optInt("limit", 10))));
                    break;
                case "notes.search":
                    data = notesSearch(args.optString("q", ""));
                    break;
                case "todos.open":
                    data = todosOpen();
                    break;
                default:
                    return err("unknown method: " + method);
            }
            return ok(data);
        } catch (Exception e) {
            return err(e.toString());
        }
    }

    private JSONObject summaryToday() throws Exception {
        long[] range = todayRange();
        Map<String, Double> totals = AgentDb.get(app).totals(range[0], range[1]);
        double in = totals.getOrDefault("calorie_in", 0.0);
        double out = totals.getOrDefault("calorie_out", 0.0);
        JSONObject o = new JSONObject();
        o.put("date", today());
        o.put("in", Math.round(in));
        o.put("out", Math.round(out));
        o.put("net", Math.round(in - out));
        o.put("count", AgentDb.get(app).ledgerLines(range[0], range[1]).size());
        return o;
    }

    private JSONArray ledgerRange(long from, long to, String type) throws Exception {
        JSONArray arr = new JSONArray();
        for (JSONObject row : AgentDb.get(app).ledgerJson(from, to, type)) arr.put(row);
        return arr;
    }

    private JSONArray ledgerDaily(int days) throws Exception {
        JSONArray arr = new JSONArray();
        for (JSONObject row : AgentDb.get(app).dailyTotals(days)) arr.put(row);
        return arr;
    }

    private JSONArray notesRecent(int limit) throws Exception {
        JSONArray arr = new JSONArray();
        for (JSONObject row : AgentDb.get(app).recentNotesJson(limit)) arr.put(row);
        return arr;
    }

    private JSONArray notesSearch(String q) throws Exception {
        JSONArray arr = new JSONArray();
        for (String line : AgentDb.get(app).search(q, 20)) arr.put(line);
        return arr;
    }

    private JSONArray todosOpen() throws Exception {
        JSONArray arr = new JSONArray();
        for (String line : AgentDb.get(app).openTodos(50)) arr.put(line);
        return arr;
    }

    private static long[] todayRange() {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long from = cal.getTimeInMillis();
        return new long[]{from, from + 86_400_000L};
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
    }

    private static String ok(Object data) {
        try {
            return new JSONObject().put("ok", true).put("data", data).toString();
        } catch (Exception e) {
            return err(e.toString());
        }
    }

    private static String err(String message) {
        try {
            return new JSONObject().put("ok", false).put("error", message).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"internal\"}";
        }
    }
}
