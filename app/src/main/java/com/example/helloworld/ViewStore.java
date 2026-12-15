package com.example.helloworld;

import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** 自定义视图的安装/枚举/删除；视图就是 views/<id>/index.html。 */
public class ViewStore {
    public static final String DEMO_ID = "demo";

    public static File viewsDir(Context c) {
        File dir = new File(c.getExternalFilesDir(null), "views");
        if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        return dir;
    }

    public static File viewDir(Context c, String id) {
        return new File(viewsDir(c), id);
    }

    public static List<String> list(Context c) {
        List<String> out = new ArrayList<>();
        File[] dirs = viewsDir(c).listFiles(File::isDirectory);
        if (dirs != null) {
            for (File d : dirs) {
                // 以点开头的是临时/预览目录，不当作视图
                if (d.getName().startsWith(".")) continue;
                if (new File(d, "index.html").exists()) out.add(d.getName());
            }
        }
        out.sort(String::compareTo);
        return out;
    }

    /** 视图标题：读 view.json 里的 title，没有就退回 id。 */
    public static String label(Context c, String id) {
        File meta = new File(viewDir(c, id), "view.json");
        if (meta.exists()) {
            try {
                org.json.JSONObject o = new org.json.JSONObject(
                        new String(readFile(meta), java.nio.charset.StandardCharsets.UTF_8));
                String t = o.optString("title", "").trim();
                if (!t.isEmpty()) return t;
            } catch (Exception ignored) {
            }
        }
        return id;
    }

    /** 视图创建时间（毫秒）；没有元信息就退回 index.html 的修改时间。 */
    public static long created(Context c, String id) {
        File meta = new File(viewDir(c, id), "view.json");
        try {
            org.json.JSONObject o = new org.json.JSONObject(
                    new String(readFile(meta), java.nio.charset.StandardCharsets.UTF_8));
            long v = o.optLong("created", 0);
            if (v > 0) return v;
        } catch (Exception ignored) {
        }
        return new File(viewDir(c, id), "index.html").lastModified();
    }

    /** 视图 HTML 的字节数。 */
    public static long size(Context c, String id) {
        return new File(viewDir(c, id), "index.html").length();
    }

    public static void rename(Context c, String id, String title) throws IOException {
        File meta = new File(viewDir(c, id), "view.json");
        org.json.JSONObject o;
        try {
            o = new org.json.JSONObject(new String(readFile(meta),
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            o = new org.json.JSONObject();
        }
        try {
            if (o.optLong("created", 0) == 0) o.put("created", created(c, id));
            if (o.optInt("api", 0) == 0) o.put("api", DataBridge.API_VERSION);
            o.put("title", title == null ? id : title);
        } catch (org.json.JSONException ignored) {
        }
        String text;
        try {
            text = o.toString(2);
        } catch (org.json.JSONException e) {
            text = o.toString();
        }
        writeText(meta, text);
    }

    public static String readHtml(Context c, String id) throws IOException {
        return new String(readFile(new File(viewDir(c, id), "index.html")),
                java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 生成新 id：日期 + 序号，保证不覆盖已有视图。 */
    public static String newId(Context c, String prefix) {
        String base = (prefix == null || prefix.trim().isEmpty() ? "view" : prefix.trim())
                .replaceAll("[^A-Za-z0-9_-]", "");
        if (base.isEmpty()) base = "view";
        String stamp = new java.text.SimpleDateFormat("MMdd-HHmm", java.util.Locale.US)
                .format(new java.util.Date());
        String id = base + "-" + stamp;
        int n = 2;
        while (viewDir(c, id).exists()) id = base + "-" + stamp + "-" + (n++);
        return id;
    }

    /** 写入/覆盖一个视图：index.html + view.json（标题等元信息）。 */
    public static void writeView(Context c, String id, String title, String html) throws IOException {
        File dir = viewDir(c, id);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建目录: " + dir);
        writeText(new File(dir, "index.html"), html);
        try {
            String meta = new org.json.JSONObject()
                    .put("title", title == null ? id : title)
                    .put("created", System.currentTimeMillis())
                    .put("api", DataBridge.API_VERSION)
                    .toString(2);
            writeText(new File(dir, "view.json"), meta);
        } catch (org.json.JSONException ignored) {
        }
    }
    private static void writeText(File f, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    public static void installDemo(Context c) throws IOException {
        File target = viewDir(c, DEMO_ID);
        deleteRecursively(target);
        copyAssetDir(c, "views/demo", target);
    }

    public static void delete(Context c, String id) {
        deleteRecursively(viewDir(c, id));
    }

    /** 从系统文件选择器导入一个 HTML 作为独立视图。 */
    public static String importHtml(Context c, Uri uri) throws IOException {
        String id = "imported-" + System.currentTimeMillis();
        File dir = viewDir(c, id);
        if (!dir.mkdirs()) throw new IOException("无法创建目录: " + dir);
        try (InputStream in = c.getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(new File(dir, "index.html"))) {
            if (in == null) throw new IOException("读不到文件");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return id;
    }

    // ---- 资源与文件 ----

    public static void copyAssetDir(Context c, String assetPath, File target) throws IOException {
        String[] children = c.getAssets().list(assetPath);
        if (children == null || children.length == 0) {
            try (InputStream in = c.getAssets().open(assetPath);
                 FileOutputStream out = new FileOutputStream(target)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return;
        }
        if (!target.exists() && !target.mkdirs()) throw new IOException("无法创建 " + target);
        for (String child : children) {
            copyAssetDir(c, assetPath + "/" + child, new File(target, child));
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursively(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    public static byte[] readAll(InputStream in) throws IOException {
        try (InputStream is = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    public static byte[] readFile(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    public static String mimeOf(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".js")) return "application/javascript";
        if (n.endsWith(".css")) return "text/css";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }
}
