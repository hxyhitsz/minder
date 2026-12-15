package com.example.helloworld;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 盯盘判断：不做硬阈值，交给模型读「策略文本 + 当前行情/持仓」决定要不要提醒。
 * 参考 IdiotProof（自然语言策略 + 监控）、daily_stock_analysis（LLM 分析 + 推送）。
 */
public class StrategyCheck {

    private static final String PREF = "audio_agent_options";
    private static final long MIN_INTERVAL = 60 * 60 * 1000L;   // 每小时一次

    /** 返回本次新产生的提醒文本列表。 */
    public static java.util.List<String> runAll(Context c) {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            out = runInternal(c);
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 兼容老调用：返回条数。 */
    public static int run(Context c) {
        return runAll(c).size();
    }

    private static java.util.List<String> runInternal(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        long last = sp.getLong("strategy_check_ts", 0);
        java.util.List<String> result = new java.util.ArrayList<>();
        if (System.currentTimeMillis() - last < MIN_INTERVAL) return result;
        try {
            String strategy = TaskHub.fetchStrategy(c).optString("text", "");
            if (strategy.trim().isEmpty()) return result;
            String market = TaskHub.fetchMarket(c).optString("text", "");
            String hold = TaskHub.fetchHoldings(c).optString("text", "");
            if (market.isEmpty()) return result;
            sp.edit().putLong("strategy_check_ts", System.currentTimeMillis()).apply();

            String sys = "你是用户的盯盘助手。根据用户的投资策略和当前数据，判断此刻是否有值得提醒他的事。\n"
                    + "规则：\n"
                    + "1. 只有出现策略里明确提到的买/卖/风险信号才提醒，宁缺毋滥；\n"
                    + "2. 用策略里的语言和条件，不要自己发明阈值；\n"
                    + "3. 每条提醒一句话，不超过 40 字，说清「发生了什么 + 建议看一眼」；\n"
                    + "4. 没有值得提醒的就返回空数组。\n"
                    + "输出 json：{\"alerts\":[{\"text\":\"...\",\"level\":\"info|warn|action\"}]}";
            String user = "我的投资策略：\n" + strategy
                    + "\n\n当前行情与持仓：\n" + market + "\n" + hold;

            String out = LlmClient.chatJson(LlmConfig.baseUrl(c), LlmConfig.apiKey(c),
                    LlmConfig.model(c), sys, user);
            JSONArray alerts = null;
            try {
                String t = out == null ? "" : out.trim();
                int a = t.indexOf('{'), b = t.lastIndexOf('}');
                if (a >= 0 && b > a) t = t.substring(a, b + 1);
                alerts = new JSONObject(t).optJSONArray("alerts");
            } catch (Exception e) {
                return result;
            }
            if (alerts == null) return result;

            String seen = sp.getString("strategy_seen", "");
            int added = 0;
            for (int i = 0; i < alerts.length(); i++) {
                JSONObject o = alerts.optJSONObject(i);
                if (o == null) continue;
                String text = o.optString("text", "").trim();
                if (text.isEmpty()) continue;
                String key = hash(text);
                if (seen.contains(key)) continue;
                seen = seen + key + ",";
                try {
                    TaskHub.pushAlert(c, text);
                    result.add(text);
                    added++;
                } catch (Exception ignored) {
                }
            }
            if (seen.length() > 4000) seen = seen.substring(seen.length() - 4000);
            sp.edit().putString("strategy_seen", seen).apply();
            return result;
        } catch (Exception e) {
            return result;
        }
    }

    private static String hash(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 5; i++) sb.append(String.format(Locale.US, "%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }
}
