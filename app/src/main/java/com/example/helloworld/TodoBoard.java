package com.example.helloworld;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * To Do 看板模板：一条具体待办（比如「拍一条抖音视频」）收集材料的地方。
 *
 * 跟 {@link ProblemBoard} 同一个套路：一个模板，喂不同的 TodoRow 就长成不同的看板。
 * 材料分三类：链接、想法、文件（图片/视频素材），都存在 todo_items 表里。
 */
public final class TodoBoard {

    public interface Tap {
        void onOpenDetail(AgentDb.TodoRow row);

        void onDone(AgentDb.TodoRow row);

        void onAddLink(long todoId);

        void onAddNote(long todoId);

        void onAddFile(long todoId);

        void onOpenItem(AgentDb.TodoItem item);

        void onDeleteItem(AgentDb.TodoItem item);

        void onPrepareRemote(AgentDb.TodoRow row);
    }

    private TodoBoard() {
    }

    public static View build(Activity c, AgentDb.TodoRow r, String parentLabel,
                             List<AgentDb.TodoItem> items,
                             int done, int total, final Tap tap) {
        return build(c, r, parentLabel, items, done, total, false, tap);
    }

    public static View build(Activity c, AgentDb.TodoRow r, String parentLabel,
                             List<AgentDb.TodoItem> items,
                             int done, int total, boolean preparing, final Tap tap) {
        LinearLayout card = Ui.col(c);
        card.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setBackground(Ui.round(c, 20, Ui.CARD, Ui.STROKE));
        card.setPadding(Ui.dp(c, 16), Ui.dp(c, 14), Ui.dp(c, 16), Ui.dp(c, 12));
        card.setClickable(true);
        card.setOnClickListener(v -> tap.onOpenDetail(r));
        card.setOnLongClickListener(v -> {
            tap.onDone(r);
            return true;
        });

        // 头：这是哪条 To Do / 截止
        LinearLayout head = Ui.row(c);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView tag = Ui.tv(c, "To Do", 10.5f, Ui.SYN_STR);
        tag.setBackground(Ui.round(c, 999, Ui.alpha(Ui.SYN_STR, 0.14f)));
        tag.setPadding(Ui.dp(c, 8), Ui.dp(c, 2), Ui.dp(c, 8), Ui.dp(c, 2));
        head.addView(tag);
        String right = r.due.isEmpty() ? "" : "截止 " + r.due;
        TextView due = Ui.tv(c, right, 11, Ui.SYN_NUM);
        due.setGravity(Gravity.END);
        head.addView(due, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(head, Ui.matchWrap());

        if (!parentLabel.isEmpty()) {
            TextView up = Ui.tv(c, parentLabel + " \u203A", 10.5f, Ui.DIM);
            up.setPadding(0, Ui.dp(c, 8), 0, 0);
            card.addView(up);
        }

        TextView title = Ui.tv(c, r.text, 15, Ui.TITLE);
        title.setTypeface(null, Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(0, Ui.dp(c, 10), 0, 0);
        card.addView(title);

        // 子任务进度
        if (total > 0) {
            LinearLayout prow = Ui.row(c);
            prow.setGravity(Gravity.CENTER_VERTICAL);
            prow.setPadding(0, Ui.dp(c, 7), 0, 0);
            prow.addView(Ui.tv(c, done + "/" + total + " 子任务", 10.5f, Ui.DIM),
                    Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout bar = Ui.row(c);
            bar.setBackground(Ui.round(c, 2, Ui.TRACK_BG));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    Ui.dp(c, 70), Ui.dp(c, 4));
            float share = Math.max(0.03f, Math.min(1f, done / (float) total));
            View fill = new View(c);
            fill.setBackground(Ui.round(c, 2, Ui.ACCENT));
            bar.addView(fill, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, share));
            bar.addView(new View(c), new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, 1f - share)));
            prow.addView(bar, blp);
            card.addView(prow, Ui.matchWrap());
        }

        // 材料
        int links = 0, notes = 0, files = 0;
        for (AgentDb.TodoItem it : items) {
            if ("link".equals(it.kind)) links++;
            else if ("note".equals(it.kind)) notes++;
            else files++;
        }
        LinearLayout mhead = Ui.row(c);
        mhead.setGravity(Gravity.CENTER_VERTICAL);
        mhead.setPadding(0, Ui.dp(c, 12), 0, 0);
        mhead.addView(Ui.tv(c, "材料 " + items.size(), 11, Ui.BODY),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        StringBuilder counts = new StringBuilder();
        if (links > 0) counts.append("链接 ").append(links);
        if (notes > 0) counts.append(counts.length() > 0 ? " · " : "").append("想法 ").append(notes);
        if (files > 0) counts.append(counts.length() > 0 ? " · " : "").append("素材 ").append(files);
        if (counts.length() > 0) mhead.addView(Ui.tv(c, counts.toString(), 10, Ui.DIM));
        card.addView(mhead, Ui.matchWrap());

        LinearLayout list = Ui.col(c);
        card.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        int shown = 0;
        for (AgentDb.TodoItem it : items) {
            if (shown >= 3) break;
            list.addView(itemRow(c, it, tap));
            shown++;
        }
        if (items.isEmpty()) {
            TextView empty = Ui.tv(c, "还没有材料 · 下面加一条", 11, Ui.DIM);
            empty.setPadding(0, Ui.dp(c, 10), 0, 0);
            list.addView(empty);
        }
        if (items.size() > shown) {
            TextView more = Ui.tv(c, "还有 " + (items.size() - shown) + " 条 · 点开详情看全部",
                    10, Ui.DIM);
            more.setPadding(0, Ui.dp(c, 8), 0, 0);
            list.addView(more);
        }

        // 添加材料 & 电脑端准备状态（统一暗色轻描边按钮，视觉克制）
        AgentDb.TodoItem preparedNote = null;
        for (AgentDb.TodoItem it : items) {
            if ("note".equals(it.kind) && "电脑端导读".equals(it.title)) {
                preparedNote = it;
                break;
            }
        }
        LinearLayout chips = Ui.row(c);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        chips.setPadding(0, Ui.dp(c, 10), 0, 0);
        chips.addView(chip(c, "＋ 链接", 0xFFD5DAE2, 0, v -> tap.onAddLink(r.id)));
        chips.addView(chip(c, "＋ 想法", 0xFFD5DAE2, 0, v -> tap.onAddNote(r.id)));
        chips.addView(chip(c, "＋ 文件", 0xFFD5DAE2, 0, v -> tap.onAddFile(r.id)));
        if (preparedNote != null) {
            final AgentDb.TodoItem pn = preparedNote;
            chips.addView(chip(c, "✓ 导读", Ui.SYN_STR, Ui.SYN_STR, v -> tap.onOpenItem(pn)));
        } else if (preparing) {
            chips.addView(chip(c, "准备中", Ui.AMBER, Ui.AMBER, v -> Notify.show(c, "正在准备中，请稍候")));
        } else {
            chips.addView(chip(c, "✦ 准备", Ui.ACCENT, Ui.ACCENT, v -> tap.onPrepareRemote(r)));
        }
        card.addView(chips, Ui.matchWrap());
        return card;
    }

    /** 一条材料：类型标 + 内容 + 缩略图（文件）。 */
    private static View itemRow(final Activity c, final AgentDb.TodoItem it, final Tap tap) {
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(c, 8), 0, 0);
        row.setClickable(true);
        row.setOnClickListener(v -> tap.onOpenItem(it));
        row.setOnLongClickListener(v -> {
            tap.onDeleteItem(it);
            return true;
        });

        if ("file".equals(it.kind)) {
            row.addView(thumb(c, it), new LinearLayout.LayoutParams(Ui.dp(c, 34), Ui.dp(c, 34)));
            View gap = new View(c);
            row.addView(gap, new LinearLayout.LayoutParams(Ui.dp(c, 9), 1));
        }

        LinearLayout texts = Ui.col(c);
        String head, sub;
        if ("note".equals(it.kind)) {
            head = it.body;
            sub = "想法 · " + shortDate(it.created);
        } else if ("link".equals(it.kind)) {
            head = it.title == null || it.title.isEmpty() ? hostOf(it.url) : it.title;
            sub = hostOf(it.url);
        } else {
            head = it.title == null || it.title.isEmpty() ? "素材" : it.title;
            sub = it.mime == null || it.mime.isEmpty() ? "文件" : it.mime;
        }
        if (head == null || head.isEmpty()) head = "（空）";
        TextView t = Ui.tv(c, "", 11.5f, Ui.BODY);
        boolean isGuide = "note".equals(it.kind) && "电脑端导读".equals(it.title);
        if (isGuide) {
            String preview = head.replaceAll("(?m)^#{1,4}\\s*", "").replace("\n\n", "\n").trim();
            t.setText(RichText.of(TexText.prettify(preview), Ui.BODY));
            t.setMaxLines(4);
        } else {
            t.setText(RichText.of(TexText.prettify(head), Ui.BODY));
            t.setSingleLine(true);
        }
        t.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(t);
        TextView s = Ui.tv(c, sub, 10, Ui.DIM);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);
        s.setPadding(0, Ui.dp(c, 1), 0, 0);
        texts.addView(s);
        row.addView(texts, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /** 图片给缩略图，视频/其它给一个类型色块。 */
    private static View thumb(Activity c, AgentDb.TodoItem it) {
        String mime = it.mime == null ? "" : it.mime;
        if (mime.startsWith("image/") && it.path != null && !it.path.isEmpty()) {
            try (java.io.InputStream in = c.getContentResolver().openInputStream(Uri.parse(it.path))) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 8;
                Bitmap bm = BitmapFactory.decodeStream(in, null, o);
                if (bm != null) {
                    ImageView iv = new ImageView(c);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    iv.setImageBitmap(bm);
                    iv.setBackground(Ui.round(c, 8, 0xFF1B2029));
                    return iv;
                }
            } catch (Exception ignored) {
            }
        }
        TextView tile = Ui.tv(c, mime.startsWith("video/") ? "▶" : "▣", 13,
                mime.startsWith("video/") ? Ui.AMBER : Ui.DIM);
        tile.setGravity(Gravity.CENTER);
        tile.setBackground(Ui.round(c, 8, 0xFF1B2029));
        return tile;
    }

    private static TextView chip(Activity c, String text, int color, int accentBorder, View.OnClickListener l) {
        TextView t = Ui.tv(c, text, 11, color);
        int stroke = accentBorder != 0 ? Ui.alpha(accentBorder, 0.35f) : 0xFF262D3B;
        int fill = accentBorder != 0 ? Ui.alpha(accentBorder, 0.10f) : 0xFF151920;
        t.setBackground(Ui.round(c, 10, fill, stroke));
        t.setPadding(Ui.dp(c, 9), Ui.dp(c, 5), Ui.dp(c, 9), Ui.dp(c, 5));
        t.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(Ui.dp(c, 6));
        t.setLayoutParams(lp);
        return t;
    }

    private static String shortDate(long ms) {
        if (ms <= 0) return "";
        return new java.text.SimpleDateFormat("MM-dd", java.util.Locale.CHINA)
                .format(new java.util.Date(ms));
    }

    private static String hostOf(String url) {
        try {
            String h = Uri.parse(url).getHost();
            return h == null ? url : h;
        } catch (Exception e) {
            return url;
        }
    }
}
