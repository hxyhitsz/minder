package com.example.helloworld;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;

/**
 * Appends timestamped diagnostic events to a log file the user can inspect in the
 * app or pull with adb. Covers headset button keycodes (which differ by brand),
 * Bluetooth connect/disconnect, SCO state, and recording lifecycle.
 */
public class EventLogger {
    private static final String TAG = "AudioAgentLog";
    private static final String LOG_DIR = "logs";
    private static final String LOG_FILE = "events.log";
    private static final int KEEP_LINES = 6000;
    /** 每写这么多行才检查一次是否需要截断，避免每行日志都整文件读一遍。 */
    private static final int TRIM_EVERY = 200;
    /** 文件小于这个字节数时一定不会超过 KEEP_LINES，直接跳过检查。 */
    private static final long TRIM_MIN_BYTES = 96 * 1024;

    private static EventLogger instance;
    private final File file;
    private final SimpleDateFormat ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault());
    private final Object lock = new Object();
    private int writesSinceTrim = 0;

    public static synchronized EventLogger get(Context c) {
        if (instance == null) instance = new EventLogger(c.getApplicationContext());
        return instance;
    }

    private EventLogger(Context c) {
        File dir = new File(c.getExternalFilesDir(null), LOG_DIR);
        if (!dir.exists()) dir.mkdirs();
        file = new File(dir, LOG_FILE);
    }

    public File getFile() {
        return file;
    }

    public void log(String tag, String msg) {
        String line = ts.format(new Date()) + " [" + tag + "] " + msg;
        Log.d(TAG, line);
        synchronized (lock) {
            try (BufferedWriter bw = new BufferedWriter(new FileWriter(file, true))) {
                bw.write(line);
                bw.newLine();
            } catch (IOException e) {
                Log.w(TAG, "write log failed", e);
            }
            if (++writesSinceTrim >= TRIM_EVERY) {
                writesSinceTrim = 0;
                trim();
            }
        }
    }

    /** Returns the last n lines, oldest first. */
    public String tail(int n) {
        synchronized (lock) {
            LinkedList<String> lines = new LinkedList<>();
            try (BufferedReader br = new BufferedReader(new FileReader(file))) {
                String line;
                while ((line = br.readLine()) != null) {
                    lines.add(line);
                    if (lines.size() > n) lines.removeFirst();
                }
            } catch (IOException ignored) {
            }
            StringBuilder sb = new StringBuilder();
            for (String l : lines) sb.append(l).append('\n');
            return sb.toString();
        }
    }

    public void clear() {
        synchronized (lock) {
            try (BufferedWriter bw = new BufferedWriter(new FileWriter(file, false))) {
                bw.write("");
            } catch (IOException ignored) {
            }
        }
    }

    private void trim() {
        if (file.length() < TRIM_MIN_BYTES) return;
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            List<String> lines = new ArrayList<>();
            String line;
            while ((line = br.readLine()) != null) lines.add(line);
            if (lines.size() <= KEEP_LINES) return;
            List<String> keep = lines.subList(lines.size() - KEEP_LINES, lines.size());
            try (BufferedWriter bw = new BufferedWriter(new FileWriter(file, false))) {
                for (String l : keep) {
                    bw.write(l);
                    bw.newLine();
                }
            }
        } catch (IOException ignored) {
        }
    }
}
