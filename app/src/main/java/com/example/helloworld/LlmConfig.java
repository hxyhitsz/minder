package com.example.helloworld;

import android.content.Context;
import android.content.SharedPreferences;

/** DeepSeek（或任意 OpenAI 兼容）接口配置：API key / 模型 / base URL。 */
public class LlmConfig {
    private static final String PREFS = "llm_config";
    private static final String KEY_KEY = "apiKey";
    private static final String KEY_MODEL = "model";
    private static final String KEY_BASE = "baseUrl";

    public static final String DEFAULT_MODEL = "deepseek-flash";
    public static final String DEFAULT_BASE = "https://api.deepseek.com";

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String apiKey(Context c) {
        String v = prefs(c).getString(KEY_KEY, "");
        return v == null ? "" : v.trim();
    }

    public static String model(Context c) {
        String v = prefs(c).getString(KEY_MODEL, DEFAULT_MODEL);
        return v == null || v.trim().isEmpty() ? DEFAULT_MODEL : v.trim();
    }

    public static String baseUrl(Context c) {
        String v = prefs(c).getString(KEY_BASE, DEFAULT_BASE);
        return v == null || v.trim().isEmpty() ? DEFAULT_BASE : v.trim();
    }

    public static boolean configured(Context c) {
        return !apiKey(c).isEmpty();
    }

    public static void save(Context c, String key, String model, String base) {
        prefs(c).edit()
                .putString(KEY_KEY, key == null ? "" : key.trim())
                .putString(KEY_MODEL, model == null || model.trim().isEmpty() ? DEFAULT_MODEL : model.trim())
                .putString(KEY_BASE, base == null || base.trim().isEmpty() ? DEFAULT_BASE : base.trim())
                .apply();
    }
}
