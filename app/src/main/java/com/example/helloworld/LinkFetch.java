package com.example.helloworld;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 手机端抓取链接的标题与简介（用手机 IP，避开服务器风控）。 */
public class LinkFetch {

    private static final String UA = "Mozilla/5.0 (Linux; Android 14; 25019PNF3C) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    public interface Callback {
        void onDone(String title, String desc, String error);
    }

    public static void fetch(Context ctx, String url, Callback cb) {
        new Thread(() -> {
            String title = "";
            String desc = "";
            String err = null;
            try {
                String html = get(url);
                title = match(html, "<title[^>]*>(.*?)</title>");
                Matcher og = Pattern.compile(
                        "<meta[^>]+(?:property|name)=\"og:description\"[^>]+content=\"([^\"]*)\"")
                        .matcher(html);
                if (og.find()) {
                    desc = og.group(1);
                } else {
                    Matcher md = Pattern.compile(
                            "<meta[^>]+name=\"description\"[^>]+content=\"([^\"]*)\"").matcher(html);
                    if (md.find()) desc = md.group(1);
                }
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String t = title, d = desc, er = err;
            new Handler(Looper.getMainLooper()).post(() -> cb.onDone(t, d, er));
        }, "link-fetch").start();
    }

    private static String get(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("Referer", "https://www.bilibili.com/");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        try (InputStream is = conn.getInputStream()) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        }
    }

    private static String match(String html, String re) {
        Matcher m = Pattern.compile(re, Pattern.DOTALL).matcher(html);
        return m.find() ? m.group(1).replaceAll("\\s+", " ").trim() : "";
    }
}
