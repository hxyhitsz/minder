package com.example.helloworld;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * 设计系统（v2「管家」风格）：色板、间距、圆角、常用小部件。
 *
 * 所有页面都从这里取色和建控件，保证 App 自己的界面和生成的看板是同一个产品。
 */
public final class Ui {

    // ---- 色板 ----
    public static final int BG = 0xFF0B0D10;
    public static final int CARD = 0xFF151920;
    public static final int CARD2 = 0xFF13161C;
    public static final int STROKE = 0xFF212734;
    public static final int TEXT = 0xFFE8EAED;
    public static final int MUTED = 0xFF7B8290;
    public static final int DIM = 0xFF5B6371;
    public static final int FAINT = 0xFF464C56;
    public static final int ACCENT = 0xFF4F8CFF;
    public static final int GREEN = 0xFF34D399;
    public static final int AMBER = 0xFFFBBF24;
    public static final int PURPLE = 0xFFA48CFF;
    public static final int DANGER = 0xFFFF6B6B;
    // ---- 语义色：按"卡片部件的角色"上色，而不是按卡片上色 ----
    // 参照 GitHub Primer 的两层做法：底层色阶 + 功能 token（fg.default / fg.muted / fg.accent）
    public static final int TITLE = 0xFFF3F6FA;   // 标题：最亮
    public static final int BODY = 0xFFC6CFDB;    // 正文 / 列表项
    public static final int SYN_NUM = 0xFF7FD4E8; // 数字、进度：像一个行内 code token
    public static final int SYN_KEY = 0xFFA48CFF; // 键、标签：像 front-matter
    public static final int SYN_STR = 0xFF8FD9A8; // 字符串、状态
    public static final int TRACK_BG = 0xFF1D2330; // 未填充的进度槽

    /** 同色按 alpha 淡化，用来做"还没开始"的底色。 */
    public static int alpha(int color, float a) {
        return (color & 0x00FFFFFF) | (((int) (Math.max(0f, Math.min(1f, a)) * 255)) << 24);
    }

    /** 每条轨道的色相：LeetCode 冷蓝，LLM 紫，其余待办蓝。 */
    public static int trackHue(String track) {
        if ("llm".equals(track)) return PURPLE;
        if ("leetcode".equals(track)) return ACCENT;
        return ACCENT;
    }


    // ---- 详情页「克制暗黑」一层：深炭黑底 + 亮白数字 + 一个主强调 + 一个语义色 ----
    public static final int SHELL = 0xFF0D0F14;        // 页面底：深炭黑，不用死黑
    public static final int PANEL = 0xFF161922;        // 卡片/图表面板
    public static final int PANEL_STROKE = 0xFF232836;  // 卡片描边
    public static final int F1 = 0xFFF5F7FA;           // 核心数字
    public static final int F2 = 0xFFE2E6EE;           // 正文
    public static final int F3 = 0xFF8A93A6;           // 次要：单位、坐标轴
    public static final int F4 = 0xFF5C6475;           // 弱提示
    public static final int MINT = 0xFF34D399;         // 主强调：进度 / 选中
    public static final int CORAL = 0xFFFB7185;        // 语义：热量超标
    public static final int CHIP = 0xFF1E293B;         // 徽章 / 内嵌小块
    public static final int ICE = 0xFF38BDF8;          // 冰蓝：折线 / 进度尾段

    /** 同色 15% 的底：徽章、内嵌小块用它，有颜色但不刺。 */
    public static GradientDrawable tint(Context c, int color, float radiusDp) {
        return round(c, radiusDp, alpha(color, 0.15f));
    }

    /** 等宽数字：tabular-nums，数值滚动时不左右跳。 */
    public static TextView num(Context c, String text, float sp, int color, boolean bold) {
        TextView t = tv(c, text, sp, color);
        t.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif",
                Typeface.NORMAL));
        t.setFontFeatureSettings("tnum");
        return t;
    }

    /** 详情页的一张卡片容器（圆角 + 描边 + 内边距）。 */
    public static LinearLayout panel(Context c) {
        LinearLayout l = col(c);
        l.setBackground(round(c, 16, PANEL, PANEL_STROKE));
        int p = dp(c, 14);
        l.setPadding(p, p, p, p);
        return l;
    }

    public static final int BLUE_BG = 0xFF16202E;
    public static final int PURPLE_BG = 0xFF201D2E;
    public static final int AMBER_BG = 0xFF202619;

    private Ui() {
    }

    // ---- 尺寸 ----
    public static int dp(Context c, float v) {
        return Math.round(c.getResources().getDisplayMetrics().density * v);
    }

    public static GradientDrawable round(Context c, float radiusDp, int fill) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    public static GradientDrawable round(Context c, float radiusDp, int fill, int stroke) {
        GradientDrawable d = round(c, radiusDp, fill);
        d.setStroke(Math.max(1, dp(c, 1)), stroke);
        return d;
    }

    public static GradientDrawable circle(Context c, int fill) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fill);
        return d;
    }

    /** 带圆点的状态点（小圆）。 */
    public static View dot(Context c, int color, int sizeDp) {
        View v = new View(c);
        v.setBackground(circle(c, color));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp));
        v.setLayoutParams(p);
        return v;
    }

    // ---- 文本 ----
    /** 全局字号系数：整体放大但按比例，小字不至于变笨拙。 */
    private static final float TEXT_SCALE = 1.14f;

    public static TextView tv(Context c, String text, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(sp * TEXT_SCALE);
        t.setLetterSpacing(0.01f);
        t.setTextColor(color);
        return t;
    }

    public static TextView mono(Context c, String text, float sp, int color) {
        TextView t = tv(c, text, sp, color);
        t.setTypeface(Typeface.MONOSPACE);
        return t;
    }

    /** 「思考中 / 转录中」气泡：转圈 + 灰字，等结果回来再换成真内容。 */
    public static LiveStatus thinking(Context c, String label) {
        return new LiveStatus(c, label);
    }

    /** 统一的等待态，文案可以后面改。 */
    public static LiveStatus live(Context c, String label) {
        return new LiveStatus(c, label);
    }

    public static TextView section(Context c, String title) {
        TextView t = tv(c, title, 12, MUTED);
        t.setLetterSpacing(0.06f);
        return t;
    }

    public static TextView link(Context c, String text) {
        TextView t = tv(c, text, 11, DIM);
        return t;
    }

    /** 顶部 tab 胶囊。 */
    public static TextView tab(Context c, String text, boolean on) {
        TextView t = tv(c, text, 13, on ? 0xFFFFFFFF : MUTED);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 10), dp(c, 7), dp(c, 10), dp(c, 7));
        t.setBackground(on ? round(c, 999, 0xFF1D222B) : null);
        t.setClickable(true);
        return t;
    }

    // ---- 容器 ----
    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    public static LinearLayout col(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    public static LinearLayout.LayoutParams lp(int w, int h, float weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    public static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** 给 LinearLayout 子项加外边距。 */
    public static <T extends View> T margins(T v, int l, int t, int r, int b) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) lp;
            m.setMargins(l, t, r, b);
            v.setLayoutParams(m);
        }
        return v;
    }

    // ---- 时间 ----
    private static final SimpleDateFormat HM = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private static final SimpleDateFormat MD = new SimpleDateFormat("MM-dd", Locale.getDefault());

    /** 22:21 / 昨天 22:21 / 12-01 */
    public static String when(long ts) {
        long now = System.currentTimeMillis();
        Calendar a = Calendar.getInstance();
        Calendar b = Calendar.getInstance();
        a.setTimeInMillis(ts);
        b.setTimeInMillis(now);
        boolean sameDay = a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
        if (sameDay) return HM.format(new Date(ts));
        b.add(Calendar.DAY_OF_YEAR, -1);
        boolean yesterday = a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
        if (yesterday) return "昨天 " + HM.format(new Date(ts));
        return MD.format(new Date(ts));
    }

    private static final java.text.SimpleDateFormat FULL =
            new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA);

    /** 日期 + 时分：对话记录用，别再只给日期。 */
    public static String whenFull(long ts) {
        if (ts <= 0) return "";
        Calendar a = Calendar.getInstance();
        Calendar b = Calendar.getInstance();
        a.setTimeInMillis(ts);
        b.setTimeInMillis(System.currentTimeMillis());
        if (a.get(Calendar.YEAR) != b.get(Calendar.YEAR)) {
            return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
                    .format(new Date(ts));
        }
        return FULL.format(new Date(ts));
    }

    /** 早上好 / 中午好 / 下午好 / 晚上好 */
    public static String greeting() {
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        if (h < 6) return "夜深了";
        if (h < 11) return "早上好";
        if (h < 13) return "中午好";
        if (h < 18) return "下午好";
        return "晚上好";
    }

    public static String bytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        return String.format(Locale.US, "%.1f MB", n / 1024.0 / 1024.0);
    }
}
