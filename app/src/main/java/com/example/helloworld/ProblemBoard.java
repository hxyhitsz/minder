package com.example.helloworld;

import android.app.Activity;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 题目看板模板：一个模板，喂不同的 {@link AgentDb.ProblemRow} 就长出不同的看板。
 *
 * 题库里 60 道题不写 60 个布局，LeetCode 与 LLM 共用这一套公式；
 * 以后生活/工作类待办也照这个模子加。
 */
public final class ProblemBoard {

    /** 点整块看板 → 进入该题的苏格拉底对话；长按 → 标记已完成（移出看板栈）。 */
    public interface Tap {
        void onOpen(String track, long problemId);

        void onDone(String track, long problemId);
    }

    private ProblemBoard() {
    }

    public static View build(final Activity c, AgentDb.ProblemRow p, int[] prog, final Tap tap) {
        final int hue = Ui.trackHue(p.track);
        LinearLayout card = Ui.col(c);
        card.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setBackground(Ui.round(c, 20, Ui.CARD, Ui.STROKE));
        card.setPadding(Ui.dp(c, 16), Ui.dp(c, 14), Ui.dp(c, 16), Ui.dp(c, 12));
        card.setClickable(true);
        card.setOnClickListener(v -> tap.onOpen(p.track, p.id));
        card.setOnLongClickListener(v -> {
            tap.onDone(p.track, p.id);
            return true;
        });

        // 头：轨道 + 整轨进度
        LinearLayout head = Ui.row(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView tag = Ui.tv(c, "leetcode".equals(p.track) ? "LeetCode" : "大语言模型", 10.5f, hue);
        tag.setBackground(Ui.round(c, 999, Ui.alpha(hue, 0.14f)));
        tag.setPadding(Ui.dp(c, 8), Ui.dp(c, 2), Ui.dp(c, 8), Ui.dp(c, 2));
        head.addView(tag);
        TextView progTv = Ui.tv(c, "进度 " + prog[0] + "/" + prog[1], 11, Ui.SYN_NUM);
        progTv.setGravity(Gravity.END);
        head.addView(progTv, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(head, Ui.matchWrap());

        // 题号 + 标题 + 难度
        LinearLayout trow = Ui.row(c);
        trow.setGravity(Gravity.CENTER_VERTICAL);
        String titleLine = p.title == null ? "" : p.title;
        if (p.number != null && !p.number.isEmpty()) titleLine = "#" + p.number + " " + titleLine;
        TextView title = Ui.tv(c, titleLine, 15, Ui.TITLE);
        title.setTypeface(null, Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        trow.addView(title, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (p.difficulty != null && !p.difficulty.isEmpty()) {
            TextView diff = Ui.tv(c, diffLabel(p.difficulty), 10, diffColor(p.difficulty));
            diff.setBackground(Ui.round(c, 999, 0xFF1B2029));
            diff.setPadding(Ui.dp(c, 7), Ui.dp(c, 1), Ui.dp(c, 7), Ui.dp(c, 1));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.setMarginStart(Ui.dp(c, 8));
            trow.addView(diff, dlp);
        }
        trow.setPadding(0, Ui.dp(c, 10), 0, 0);
        card.addView(trow);

        // 考点：与全屏题面/聊天气泡同一套渲染（prettify + 公式点调 KaTeX）
        if (p.keypoint != null && !p.keypoint.isEmpty()) {
            TextView kp = Ui.tv(c, "", 11, 0xFF8A94A6);
            kp.setText(RichText.of(TexText.prettify(p.keypoint), 0xFF8A94A6,
                    tex -> MathSheet.show(c, tex)));
            kp.setPadding(0, Ui.dp(c, 4), 0, 0);
            card.addView(kp);
        }

        // 题面：比缩略卡多两行，点到公式直接看 KaTeX
        String stmt = p.statement == null ? "" : p.statement.trim();
        if (!stmt.isEmpty()) {
            StringBuilder body = new StringBuilder();
            String req = "";
            for (String ln : stmt.split("\n")) {
                String t = ln.trim();
                if (t.isEmpty()) continue;
                if (req.isEmpty() && t.startsWith("要求")) req = t;
                else body.append(body.length() == 0 ? "" : "\n").append(t);
            }
            if (body.length() > 0) {
                TextView sb = Ui.tv(c, "", 11, Ui.BODY);
                // 看板只做速览：不加 movementMethod（否则整块看板的点击会被 TextView 吃掉），
                // 但渲染走与全屏题面一致的 prettify + MathBitmap/JLaTeXMath 管道
                sb.setText(RichText.of(TexText.prettify(body.toString()), Ui.BODY,
                        tex -> MathSheet.show(c, tex)));
                sb.setMaxLines(2);
                sb.setEllipsize(TextUtils.TruncateAt.END);
                sb.setLineSpacing(Ui.dp(c, 2), 1.05f);
                sb.setBackground(Ui.round(c, 10, Ui.alpha(hue, 0.10f)));
                sb.setPadding(Ui.dp(c, 10), Ui.dp(c, 7), Ui.dp(c, 10), Ui.dp(c, 7));
                LinearLayout.LayoutParams slp = Ui.matchWrap();
                slp.setMargins(0, Ui.dp(c, 8), 0, 0);
                card.addView(sb, slp);
            }
            // 「要求：」后面没内容（正文分了好几行）时不要单独显示一个光秃秃的标题，看着像断了
            String reqBody = req.replaceFirst("^要求\\s*[:：]?", "").trim();
            if (!reqBody.isEmpty()) {
                int rc = Ui.alpha(Ui.SYN_NUM, 0.85f);
                TextView rv = Ui.tv(c, "", 10.5f, rc);
                rv.setText(RichText.of(TexText.prettify(req), rc,
                        tex -> MathSheet.show(c, tex)));
                rv.setSingleLine(true);
                rv.setEllipsize(TextUtils.TruncateAt.END);
                rv.setPadding(0, Ui.dp(c, 6), 0, 0);
                card.addView(rv);
            }
        }

        // 子知识点进度：几条平分卡片剩下的高度，题面短的时候不至于中间空一大块
        boolean hasSkills = false;
        if (p.skills != null && !p.skills.isEmpty()) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(p.skills);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String skillName = TexText.bare(o.optString("name", ""))
                            .replace("$", "").trim();
                    card.addView(skillLine(c, skillName, o.optInt("level", 0), hue),
                            new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                    hasSkills = true;
                }
            } catch (Exception ignored) {
            }
        }
        if (!hasSkills) {
            card.addView(new View(c), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            card.addView(masteryLine(c, p.mastery));
        }

        return card;
    }

    /** 一个子知识点：名称 + 弹性进度槽 + 等级。颜色按"部件角色"取，不按卡片取。 */
    private static View skillLine(Activity c, String name, int level, int hue) {
        LinearLayout r = Ui.row(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextView n = Ui.tv(c, name, 10.5f, Ui.BODY);
        n.setSingleLine(true);
        n.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(n, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.38f));

        LinearLayout bar = Ui.row(c);
        bar.setBackground(Ui.round(c, 2, Ui.TRACK_BG));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, Ui.dp(c, 5), 0.42f);
        blp.setMarginStart(Ui.dp(c, 8));
        blp.setMarginEnd(Ui.dp(c, 8));
        float share = level <= 0 ? 0.08f : Math.min(1f, level / 5f);
        int col = level >= 4 ? Ui.GREEN : level >= 2 ? Ui.AMBER : Ui.alpha(hue, 0.55f);
        bar.addView(piece(c, col), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, share));
        bar.addView(piece(c, 0), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, 1f - share)));
        r.addView(bar, blp);

        int numCol = level >= 4 ? Ui.GREEN : level >= 2 ? Ui.AMBER : Ui.alpha(Ui.SYN_NUM, 0.7f);
        r.addView(Ui.tv(c, level + "/5", 10, numCol),
                Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return r;
    }

    /** 没有子知识点时的兜底：单条掌握度。 */
    private static View masteryLine(Activity c, int mastery) {
        LinearLayout box = Ui.col(c);
        box.setPadding(0, Ui.dp(c, 8), 0, 0);
        int col = mastery >= 4 ? Ui.GREEN : mastery >= 2 ? Ui.AMBER : Ui.MUTED;
        box.addView(Ui.tv(c, "掌握 " + (mastery < 0 ? "未开始" : mastery + "/5"), 11, col));
        LinearLayout track = Ui.row(c);
        track.setBackground(Ui.round(c, 3, 0xFF232A35));
        LinearLayout.LayoutParams tlp = Ui.matchWrap();
        tlp.height = Ui.dp(c, 5);
        tlp.setMargins(0, Ui.dp(c, 3), 0, 0);
        float share = Math.max(0.05f, Math.min(1f, mastery / 5f));
        track.addView(piece(c, col), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, share));
        track.addView(piece(c, 0), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, 1f - share)));
        box.addView(track, tlp);
        return box;
    }

    private static View piece(Activity c, int color) {
        View v = new View(c);
        if (color != 0) v.setBackground(Ui.round(c, 2, color));
        return v;
    }

    private static String diffLabel(String d) {
        if ("E".equals(d)) return "简单";
        if ("M".equals(d)) return "中等";
        if ("H".equals(d)) return "困难";
        return d;
    }

    private static int diffColor(String d) {
        if ("E".equals(d)) return 0xFF63C08B;
        if ("M".equals(d)) return 0xFFFBBF24;
        if ("H".equals(d)) return 0xFFFF6B6B;
        return Ui.MUTED;
    }
}
