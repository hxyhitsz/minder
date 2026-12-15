package com.example.helloworld;

import android.graphics.Color;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.TextPaint;
import android.text.style.ClickableSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.View;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轻量富文本：把模型输出的 Markdown 片段渲染成耐看的样式。
 * 只处理常用的几种语法，不引入第三方渲染库。
 */
public class RichText {

    private static final int ACCENT = 0xFF9FC0F5;
    private static final int CODE_BG = 0xFF1A2130;
    private static final int CODE_FG = 0xFFE0B0A0;
    private static final int QUOTE_FG = 0xFF9AA3B2;

    private static final Pattern INLINE_CODE = Pattern.compile("`([^`]+)`");
    private static final Pattern BOLD = Pattern.compile("\\*\\*([^*]+)\\*\\*");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)]\\(([^)]+)\\)");

    /** 公式点击回调：把原始 LaTeX 交给 KaTeX 排版。 */
    public interface MathTap {
        void onTap(String tex);
    }

    private static final Pattern MATH = Pattern.compile("\\$([^$\\n]+)\\$");
    private static final String[] LABELS = {"输入", "输出", "示例", "要求", "追问", "提示", "注意"};

    public static CharSequence of(String src, int baseColor) {
        return of(src, baseColor, null);
    }

    /** 纯文本公式（题库题面那种）：裸 LaTeX 命令就地转符号，上下标由 span 排。 */
    public static CharSequence plain(String src, int baseColor) {
        return of(src, baseColor, null);
    }

    /** 渲染一段可能带 Markdown 的文本；带公式时点了会回调。 */
    public static CharSequence of(String src, int baseColor, MathTap tap) {
        return of(src, baseColor, tap, false);
    }

    /** 题面专用渲染：除了 $...$，还会把裸露的 ^{...} / _{...} / ^x / _x 排成真上下标。 */
    public static CharSequence statement(String src, int baseColor, MathTap tap) {
        return of(TexText.bare(src), baseColor, tap, true);
    }

    private static CharSequence of(String src, int baseColor, MathTap tap, boolean bareSupSub) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        if (src == null) return out;
        // 模型偶尔用 \( \) / \[ \] 写公式，统一成 $ / $$ 再解析
        src = src.replace("\\[", "$$").replace("\\]", "$$")
                .replace("\\(", "$").replace("\\)", "$");
        // $$…$$ 是独立公式块（可跨行、可带 aligned），先按它切段：
        // 偶数段走 Markdown + 行内 $…$，奇数段整体当公式
        String[] parts = src.split("\\$\\$", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i % 2 == 1) {
                String tex = parts[i].trim();
                if (tex.isEmpty()) continue;
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                int s = out.length();
                boolean img = MathBitmap.canParse(tex);
                out.append(img ? "\uFFFC" : TexText.symbols(tex));
                int e = out.length();
                if (img) {
                    out.setSpan(new LatexSpan(tex, baseColor), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                out.append('\n');
                out.setSpan(new ForegroundColorSpan(Ui.SYN_NUM), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new android.text.style.AlignmentSpan.Standard(
                        android.text.Layout.Alignment.ALIGN_CENTER), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (tap != null) {
                    final String raw = tex;
                    out.setSpan(new ClickableSpan() {
                        @Override public void onClick(View w) { tap.onTap(raw); }
                        @Override public void updateDrawState(TextPaint ds) {
                            ds.setColor(Ui.SYN_NUM);
                            ds.setUnderlineText(false);
                        }
                    }, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            } else {
                SpannableStringBuilder seg = renderMarkdown(parts[i], baseColor, tap);
                out.append(bareSupSub ? applyBareSupSub(seg) : seg);
            }
        }
        return out;
    }

    /** 把裸露的 ^{...}/_{...}/^x/_x 转为 Android SuperscriptSpan/SubscriptSpan，避免显示原始 ASCII ^/_。 */
    private static CharSequence applyBareSupSub(SpannableStringBuilder src) {
        String s = src.toString();
        if (s.indexOf('^') < 0 && s.indexOf('_') < 0) return src;
        SpannableStringBuilder out = new SpannableStringBuilder();
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            if ((c == '^' || c == '_') && i + 1 < src.length()) {
                boolean sup = (c == '^');
                int start = i + 1;
                if (start < src.length() && src.charAt(start) == ' ') start++;
                if (start < src.length() && src.charAt(start) == '{') {
                    int depth = 0, end = -1;
                    for (int j = start; j < src.length(); j++) {
                        char ch = src.charAt(j);
                        if (ch == '{') depth++;
                        else if (ch == '}' && --depth == 0) { end = j; break; }
                    }
                    if (end > start) {
                        int os = out.length();
                        out.append(src, start + 1, end);
                        int oe = out.length();
                        out.setSpan(sup ? new android.text.style.SuperscriptSpan()
                                        : new android.text.style.SubscriptSpan(),
                                os, oe, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        out.setSpan(new RelativeSizeSpan(0.75f),
                                os, oe, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        i = end;
                        continue;
                    }
                } else if (start < src.length()) {
                    // 单个或短标识符（如 s_i, z_ij, R^n），排除 d_model 这类多字符英文单词
                    int end = start;
                    while (end < src.length() && (Character.isLetterOrDigit(src.charAt(end))
                            || src.charAt(end) == '\'' || src.charAt(end) == 'ᵀ')) {
                        end++;
                    }
                    if (end > start && (end - start) <= 3) {
                        int os = out.length();
                        out.append(src, start, end);
                        int oe = out.length();
                        out.setSpan(sup ? new android.text.style.SuperscriptSpan()
                                        : new android.text.style.SubscriptSpan(),
                                os, oe, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        out.setSpan(new RelativeSizeSpan(0.75f),
                                os, oe, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        i = end - 1;
                        continue;
                    }
                }
            }
            out.append(src, i, i + 1);
        }
        return out;
    }

    /** 单段 Markdown（不含 $$ 块）：行级样式 + 行内 $…$、`…`、**…**、[x](y)。 */
    private static SpannableStringBuilder renderMarkdown(String src, int baseColor, MathTap tap) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        String[] lines = src.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            int start = out.length();

            if (!trimmed.startsWith("```")) {
                // 代码块之外：把没加 $ 的裸公式（q(x_t|x_{t-1})、\sigma^2、\frac{a}{b}）转成 Unicode
                line = TexText.symbols(line);
                trimmed = line.trim();
            }

            if (trimmed.startsWith("```")) {
                // 代码块：原样收进来，等闭合
                StringBuilder code = new StringBuilder();
                i++;
                while (i < lines.length && !lines[i].trim().startsWith("```")) {
                    code.append(lines[i]).append("\n");
                    i++;
                }
                out.append(code.toString().trim());
                out.setSpan(new TypefaceSpan("monospace"), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(CODE_BG), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(CODE_FG), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (trimmed.startsWith("#")) {
                String text = trimmed.replaceAll("^#+\\s*", "");
                out.append(text);
                out.setSpan(new StyleSpan(Typeface.BOLD), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(1.1f), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(baseColor), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (trimmed.startsWith("> ")) {
                out.append("▎").append(trimmed.substring(2));
                out.setSpan(new ForegroundColorSpan(QUOTE_FG), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                out.append("·  ").append(trimmed.substring(2));
            } else {
                String lab = labelOf(trimmed);
                out.append(line);
                if (lab != null) {
                    int bold = line.indexOf(lab);
                    out.setSpan(new ForegroundColorSpan(Ui.SYN_STR), start + Math.max(0, bold),
                            start + Math.max(0, bold) + lab.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    out.setSpan(new StyleSpan(Typeface.BOLD), start + Math.max(0, bold),
                            start + Math.max(0, bold) + lab.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            if (i < lines.length - 1) out.append("\n");
        }

        applyMath(out, baseColor, tap);
        applyStructures(out, baseColor);
        applyInline(out, INLINE_CODE, true);
        applyInline(out, BOLD, false);
        applyLink(out);
        applyScripts(out);
        return out;
    }

    /** 行首是不是「输入:」这类标签，返回标签（含冒号）。 */
    private static String labelOf(String line) {
        for (String k : LABELS) {
            if (line.startsWith(k + ":") || line.startsWith(k + "：")) {
                return line.substring(0, k.length() + 1);
            }
        }
        return null;
    }

    /** $…$ 直接排成图片（JLaTeXMath），排不出来就退回 Unicode 预览。 */
    private static void applyMath(SpannableStringBuilder sb, int baseColor, final MathTap tap) {
        String text = sb.toString();
        Matcher m = MATH.matcher(text);
        int offset = 0;
        while (m.find()) {
            final String tex = m.group(1);
            int s = m.start() - offset;
            int e = m.end() - offset;
            if (s < 0 || e > sb.length()) continue;
            if (MathBitmap.canParse(tex)) {
                sb.replace(s, e, "\uFFFC");
                sb.setSpan(new LatexSpan(tex, baseColor), s, s + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (tap != null) {
                    sb.setSpan(new ClickableSpan() {
                        @Override public void onClick(View w) { tap.onTap(tex); }
                        @Override public void updateDrawState(TextPaint ds) { ds.setUnderlineText(false); }
                    }, s, s + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                offset += (e - s) - 1;
                continue;
            }
            String pretty = TexText.symbols(tex);
            sb.replace(s, e, pretty);
            int end = s + pretty.length();
            offset += (e - s) - pretty.length();
            sb.setSpan(new ForegroundColorSpan(Ui.SYN_NUM), s, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (tap != null) {
                sb.setSpan(new ClickableSpan() {
                    @Override public void onClick(View w) { tap.onTap(tex); }
                    @Override public void updateDrawState(TextPaint ds) {
                        ds.setColor(Ui.SYN_NUM);
                        ds.setUnderlineText(false);
                    }
                }, s, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
    }

    /** 裸的 \frac{a}{b} / \sqrt{x}（没有 $ 包着）：先试 JLaTeXMath，失败再用原生 MathSpan。 */
    private static void applyStructures(SpannableStringBuilder sb, int baseColor) {
        int i = 0;
        while (i < sb.length()) {
            int f = indexOf(sb, "\\frac", i);
            int r = indexOf(sb, "\\sqrt", i);
            int at;
            if (f < 0) at = r;
            else if (r < 0) at = f;
            else at = Math.min(f, r);
            if (at < 0) return;
            boolean isFrac = at == f;
            String[] first = brace(sb, at + 5);
            if (first == null) {
                i = at + 5;
                continue;
            }
            int end = Integer.parseInt(first[1]);
            if (isFrac) {
                String[] second = brace(sb, end);
                if (second == null) {
                    i = at + 5;
                    continue;
                }
                end = Integer.parseInt(second[1]);
            }
            String whole = sb.subSequence(at, end).toString();
            if (MathBitmap.canParse(whole)) {
                sb.replace(at, end, "\uFFFC");
                sb.setSpan(new LatexSpan(whole, baseColor), at, at + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = at + 1;
                continue;
            }
            CharSequence one = of(first[0], baseColor);
            if (isFrac) {
                String[] second = brace(sb, Integer.parseInt(first[1]));
                if (second == null) {
                    i = at + 5;
                    continue;
                }
                CharSequence two = of(second[0], baseColor);
                sb.replace(at, end, "\uFFFC");
                sb.setSpan(MathSpan.frac(one, two, 0.84f), at, at + 1,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                sb.replace(at, end, "\uFFFC");
                sb.setSpan(MathSpan.sqrt(one, 0.9f), at, at + 1,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            i = at + 1;
        }
    }

    private static int indexOf(CharSequence cs, String needle, int from) {
        int n = needle.length();
        for (int i = Math.max(0, from); i + n <= cs.length(); i++) {
            boolean ok = true;
            for (int k = 0; k < n; k++) {
                if (cs.charAt(i + k) != needle.charAt(k)) { ok = false; break; }
            }
            if (ok) return i;
        }
        return -1;
    }

    /** 从 idx 读一个 {…}（支持嵌套）或单个字符。 */
    private static String[] brace(CharSequence cs, int idx) {
        int i = idx;
        while (i < cs.length() && cs.charAt(i) == ' ') i++;
        if (i >= cs.length()) return null;
        if (cs.charAt(i) != '{') {
            return new String[]{String.valueOf(cs.charAt(i)), String.valueOf(i + 1)};
        }
        int depth = 0;
        StringBuilder body = new StringBuilder();
        for (int j = i; j < cs.length(); j++) {
            char ch = cs.charAt(j);
            if (ch == '{') {
                depth++;
                if (depth == 1) continue;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) return new String[]{body.toString(), String.valueOf(j + 1)};
            }
            body.append(ch);
        }
        return null;
    }

    /** 上下标：x_{t-1}、h[i]^2 用 SubscriptSpan/SuperscriptSpan 真排。 */
    private static void applyScripts(SpannableStringBuilder sb) {
        script(sb, '^', true);
        script(sb, '_', false);
    }

    private static void script(SpannableStringBuilder sb, char mark, boolean sup) {
        final String txt = sb.toString();
        java.util.List<int[]> hits = new java.util.ArrayList<>();
        for (int i = 0; i < txt.length(); i++) {
            if (txt.charAt(i) != mark) continue;
            int j = i + 1;
            if (j >= txt.length()) continue;
            if (txt.charAt(j) == '{') {
                int depth = 0;
                int k = j;
                for (; k < txt.length(); k++) {
                    char ch = txt.charAt(k);
                    if (ch == '{') depth++;
                    else if (ch == '}') {
                        depth--;
                        if (depth == 0) break;
                    }
                }
                if (k >= txt.length()) continue;
                hits.add(new int[]{i, j, k});
            } else if (txt.charAt(j) != ' ') {
                // d_model / attn_mask 这类标识符：单个字符后面还跟着字母数字，
                // 说明不是下标而是名字的一部分，别拆（否则显示成 d_odel）
                int after = j + 1;
                if (after < txt.length()) {
                    char nc = txt.charAt(after);
                    if (Character.isLetterOrDigit(nc) || nc == '_') continue;
                }
                hits.add(new int[]{i, -1, j});
            }
        }
        for (int h = hits.size() - 1; h >= 0; h--) {
            int[] hit = hits.get(h);
            int markPos = hit[0];
            int contentStart, contentEnd;
            if (hit[1] >= 0) {
                sb.delete(hit[2], hit[2] + 1);
                sb.delete(hit[1], hit[1] + 1);
                sb.delete(markPos, markPos + 1);
                contentStart = markPos;
                contentEnd = hit[2] - 2;
            } else {
                sb.delete(markPos, markPos + 1);
                contentStart = markPos;
                contentEnd = markPos + 1;
            }
            if (contentEnd <= contentStart || contentEnd > sb.length()) continue;
            sb.setSpan(new RelativeSizeSpan(0.74f), contentStart, contentEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (sup) {
                sb.setSpan(new android.text.style.SuperscriptSpan(), contentStart, contentEnd,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                sb.setSpan(new android.text.style.SubscriptSpan(), contentStart, contentEnd,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
    }

    private static void applyInline(SpannableStringBuilder sb, Pattern p, boolean code) {
        String text = sb.toString();
        Matcher m = p.matcher(text);
        int offset = 0;
        while (m.find()) {
            int s = m.start() - offset, e = m.end() - offset;
            if (s < 0 || e > sb.length()) continue;
            int mark = code ? 1 : 2;
            if (e - s <= mark * 2) continue;
            sb.delete(e - mark, e);              // 去掉结尾标记
            sb.delete(s, s + mark);              // 去掉开头标记
            int end = e - mark * 2;
            if (code) {
                sb.setSpan(new TypefaceSpan("monospace"), s, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new BackgroundColorSpan(CODE_BG), s, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ForegroundColorSpan(CODE_FG), s, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                sb.setSpan(new StyleSpan(Typeface.BOLD), s, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ForegroundColorSpan(0xFFFFFFFF), s, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            offset += mark * 2;
        }
    }

    /** [文字](链接) → 只显示文字，上强调色。 */
    private static void applyLink(SpannableStringBuilder sb) {
        String text = sb.toString();
        Matcher m = LINK.matcher(text);
        while (m.find()) {
            int s = m.start(), e = m.end();
            if (e > sb.length()) break;
            String label = m.group(1);
            sb.replace(s, e, label);
            sb.setSpan(new ForegroundColorSpan(ACCENT), s, s + label.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            break;      // 简单起见一次处理一个，重新进入由调用方多次渲染
        }
    }
}
