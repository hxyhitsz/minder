package com.example.helloworld;

import android.content.Context;
import android.content.SharedPreferences;

/** 转录服务地址 / token / 语言 / 是否自动转录。 */
public class AsrConfig {
    private static final String PREFS = "asr_config";
    private static final String KEY_URL = "baseUrl";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_LANG = "language";
    private static final String KEY_AUTO = "autoTranscribe";

    /** adb 配置用的 extra key（方便脚本化调试，不影响 UI）。 */
    public static final String EXTRA_URL = "asrUrl";
    public static final String EXTRA_TOKEN = "asrToken";
    public static final String EXTRA_LANG = "asrLang";
    public static final String EXTRA_AUTO = "asrAuto";

    public static final String DEFAULT_URL = "";
    public static final String DEFAULT_LANG = "zh";

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String baseUrl(Context c) {
        String v = prefs(c).getString(KEY_URL, DEFAULT_URL);
        return v == null ? DEFAULT_URL : v.trim();
    }

    public static String token(Context c) {
        String v = prefs(c).getString(KEY_TOKEN, "");
        return v == null ? "" : v.trim();
    }

    public static String language(Context c) {
        String v = prefs(c).getString(KEY_LANG, DEFAULT_LANG);
        return v == null || v.trim().isEmpty() ? DEFAULT_LANG : v.trim();
    }

    public static boolean auto(Context c) {
        return prefs(c).getBoolean(KEY_AUTO, true);
    }

    public static void save(Context c, String url, String token, String lang, boolean auto) {
        prefs(c).edit()
                .putString(KEY_URL, url == null ? "" : url.trim())
                .putString(KEY_TOKEN, token == null ? "" : token.trim())
                .putString(KEY_LANG, lang == null || lang.trim().isEmpty() ? DEFAULT_LANG : lang.trim())
                .putBoolean(KEY_AUTO, auto)
                .apply();
    }

    public static boolean configured(Context c) {
        return !baseUrl(c).isEmpty() && !token(c).isEmpty();
    }
}
