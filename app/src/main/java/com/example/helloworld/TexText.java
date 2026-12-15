package com.example.helloworld;

/**
 * 把 LaTeX 映射成屏幕上能读的东西。
 *
 * 只做「命令 → Unicode 符号」，上下标的 {} 和 _ ^ 一律留着，交给 RichText 用
 * SubscriptSpan/SuperscriptSpan 真排版 —— 因为很多下标（θ、T、1:T）根本没有
 * Unicode 下标字符，硬转只会剩下一个裸下划线。
 */
public class TexText {

    /** 纯文本公式美化：只把残留的上下标记号变成 Unicode（RichText 之外的地方兜底用）。 */
    public static String prettify(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.indexOf('_') < 0 && s.indexOf('^') < 0) return s;
        return supSub(s);
    }

    /** 兼容旧调用：命令映射 + 分式/根号降级成文本 + 上下标转 Unicode + 去花括号。 */
    public static String toUnicode(String tex) {
        String s = symbols(tex);
        s = frac(s);
        s = sqrt(s);
        s = s.replace("\\frac", "").replace("\\sqrt", "√");
        s = supSub(s);
        s = s.replace("{", "").replace("}", "");
        return s.trim();
    }

    /** 裸公式：行里没有 $ 时，把反斜杠命令就地转成符号（上下标留给 span）。 */
    public static String bare(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.indexOf('\\') < 0) return s;      // 没有反斜杠就别动它（避免误伤普通文字）
        String out = symbols(s);
        out = frac(out);
        out = sqrt(out);
        return out.replace("\\frac", "").replace("\\sqrt", "√");
    }

    /** 命令 → Unicode 符号；保留 _ ^ 与其 {} 分组，供 RichText 上 span。 */
    public static String symbols(String tex) {
        if (tex == null || tex.isEmpty()) return "";
        String s = tex;

        // 独立公式块里的换行与对齐
        s = s.replace("\\\\", "\n");
        s = s.replaceAll("\\\\begin\\{[a-zA-Z*]+\\}", "");
        s = s.replaceAll("\\\\end\\{[a-zA-Z*]+\\}", "");
        s = s.replace("&", "");
        s = s.replace("\\qquad", "    ").replace("\\quad", "  ");
        s = s.replace("\\left", "").replace("\\right", "");
        s = s.replace("\\big", "").replace("\\Big", "").replace("\\bigg", "").replace("\\Bigg", "");
        s = s.replace("\\!", "").replace("\\,", " ").replace("\\;", " ")
                .replace("\\:", " ").replace("\\ ", " ");

        // 省略号：模型写 \dots/\cdots 时以前会原样漏出来
        s = s.replace("\\dots", "…").replace("\\cdots", "…")
                .replace("\\ldots", "…").replace("\\dotsc", "…");

        // 模型偶尔漏反斜杠（sqrt{…} / frac{…}），补回去再解析
        s = s.replaceAll("(?<![\\\\a-zA-Z])sqrt\\s*\\{", "\\\\sqrt{");
        s = s.replaceAll("(?<![\\\\a-zA-Z])frac\\s*\\{", "\\\\frac{");


        // 修饰命令（\mathbb{E}、\mathcal{N}、\operatorname{KL}）：只留内容
        s = s.replaceAll("\\\\(mathbb|mathcal|mathrm|mathbf|mathsf|mathtt|text|operatorname)"
                + "\\s*\\{([^{}]*)\\}", "$2");

        // 函数名：留名字，别整段扔掉
        s = s.replace("\\argmin", "argmin").replace("\\argmax", "argmax")
                .replace("\\log", "log").replace("\\ln", "ln").replace("\\exp", "exp")
                .replace("\\max", "max").replace("\\min", "min").replace("\\det", "det")
                .replace("\\sin", "sin").replace("\\cos", "cos").replace("\\tan", "tan");

        // 希腊字母
        s = s.replace("\\alpha", "α").replace("\\beta", "β").replace("\\gamma", "γ");
        s = s.replace("\\delta", "δ").replace("\\epsilon", "ε").replace("\\varepsilon", "ε");
        s = s.replace("\\zeta", "ζ").replace("\\eta", "η").replace("\\theta", "θ");
        s = s.replace("\\lambda", "λ").replace("\\mu", "μ").replace("\\nu", "ν");
        s = s.replace("\\xi", "ξ").replace("\\pi", "π").replace("\\rho", "ρ");
        s = s.replace("\\sigma", "σ").replace("\\tau", "τ").replace("\\phi", "φ");
        s = s.replace("\\varphi", "φ").replace("\\chi", "χ").replace("\\psi", "ψ");
        s = s.replace("\\omega", "ω");
        s = s.replace("\\Gamma", "Γ").replace("\\Delta", "Δ").replace("\\Theta", "Θ");
        s = s.replace("\\Lambda", "Λ").replace("\\Sigma", "Σ").replace("\\Phi", "Φ");
        s = s.replace("\\Psi", "Ψ").replace("\\Omega", "Ω");

        // 运算符与关系
        s = s.replace("\\cdot", "·").replace("\\times", "×").replace("\\div", "÷")
                .replace("\\odot", "⊙").replace("\\otimes", "⊗").replace("\\oplus", "⊕");
        s = s.replace("\\leq", "≤").replace("\\le", "≤")
                .replace("\\geq", "≥").replace("\\ge", "≥")
                .replace("\\neq", "≠").replace("\\approx", "≈").replace("\\equiv", "≡")
                .replace("\\propto", "∝").replace("\\sim", "~");
        s = s.replace("\\sum", "∑").replace("\\prod", "∏").replace("\\int", "∫")
                .replace("\\infty", "∞").replace("\\partial", "∂").replace("\\nabla", "∇");
        s = s.replace("\\in", "∈").replace("\\notin", "∉")
                .replace("\\subset", "⊂").replace("\\cup", "∪").replace("\\cap", "∩");
        s = s.replace("\\mid", "|").replace("\\vert", "|").replace("\\|", "‖")
                .replace("\\langle", "⟨").replace("\\rangle", "⟩")
                .replace("\\lfloor", "⌊").replace("\\rfloor", "⌋")
                .replace("\\lceil", "⌈").replace("\\rceil", "⌉");
        s = s.replace("\\to", "→").replace("\\rightarrow", "→").replace("\\Rightarrow", "⇒")
                .replace("\\mapsto", "↦");

        // 修饰符：\bar x / \hat x / \tilde x
        s = s.replace("\\bar", "\u0001").replace("\\tilde", "\u0002");
        s = s.replace("\\hat", "̂").replace("\\vec", "⃗");
        s = java.util.regex.Pattern.compile("\u0001\\s*\\{?([^{}])\\}?")
                .matcher(s).replaceAll("$1\u0304");
        s = java.util.regex.Pattern.compile("\u0002\\s*\\{?([^{}])\\}?")
                .matcher(s).replaceAll("$1\u0303");

        // 兜底：剩下没见过的 \cmd{...} 只留内容；\cmd 直接去掉反斜杠
        s = s.replaceAll("\\\\(?!frac|sqrt)[a-zA-Z]+\\*?\\s*\\{([^{}]*)\\}", "$1");
        s = s.replaceAll("\\\\(?!frac|sqrt)[a-zA-Z]+\\*?", "");
        return s;
    }

    /** \frac{a}{b} -> (a)/(b)，支持嵌套。 */
    private static String frac(String s) {
        while (true) {
            int at = s.indexOf("\\frac");
            if (at < 0) return s;
            int i = at + 5;
            String[] a = brace(s, i);
            if (a == null) return s;
            String[] b = brace(s, Integer.parseInt(a[1]));
            if (b == null) return s;
            s = s.substring(0, at) + "(" + a[0] + ")/(" + b[0] + ")"
                    + s.substring(Integer.parseInt(b[1]));
        }
    }

    /** \sqrt{a} -> √(a)；单个字符写成 √a。 */
    private static String sqrt(String s) {
        while (true) {
            int at = s.indexOf("\\sqrt");
            if (at < 0) return s;
            int i = at + 5;
            String[] a = brace(s, i);
            if (a == null) {
                s = s.substring(0, at) + "√" + s.substring(at + 5);
                continue;
            }
            String body = a[0];
            String shown = body.length() <= 1 ? "√" + body : "√(" + body + ")";
            s = s.substring(0, at) + shown + s.substring(Integer.parseInt(a[1]));
        }
    }

    /** 从 idx 读一个 {…} 或单个字符，返回 {内容, 结束后下标}。 */
    private static String[] brace(String s, int idx) {
        int i = idx;
        while (i < s.length() && s.charAt(i) == ' ') i++;
        if (i >= s.length()) return null;
        if (s.charAt(i) != '{') {
            return new String[]{String.valueOf(s.charAt(i)), String.valueOf(i + 1)};
        }
        int depth = 0;
        StringBuilder sb = new StringBuilder();
        for (int j = i; j < s.length(); j++) {
            char c = s.charAt(j);
            if (c == '{') {
                depth++;
                if (depth == 1) continue;
            } else if (c == '}') {
                depth--;
                if (depth == 0) return new String[]{sb.toString(), String.valueOf(j + 1)};
            }
            sb.append(c);
        }
        return null;
    }

    // 上下标映射：FROM 与 TO 逐位对齐（以前两张表手抄错位，k→ₗ、o→ₚ，d_model 会变成 dₒodel）
    private static final String SUPSRC = "0123456789+-=()abcdefghijklmnoprstuvwxyz";
    private static final String SUP = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ᵃᵇᶜᵈᵉᶠᵍʰⁱʲᵏˡᵐⁿᵒᵖʳˢᵗᵘᵛʷˣʸᶻ";
    private static final String SUBSRC = "0123456789+-=()aehijklmnoprstuvx";
    private static final String SUB = "₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑₕᵢⱼₖₗₘₙₒₚᵣₛₜᵤᵥₓ";

    private static String supSub(String s) {
        s = convert(s, '^', SUP, SUPSRC);
        s = convert(s, '_', SUB, SUBSRC);
        return s;
    }

    private static String convert(String s, char mark, String table, String src) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != mark) {
                out.append(c);
                continue;
            }
            String[] g = brace(s, i + 1);
            if (g == null) {
                out.append(c);
                continue;
            }
            // 只有 `_{…}` 或后面不再跟着字母/数字/下划线时才当公式：
            // d_model / attn_mask 这类标识符原样留着，不要拆成下标
            int nx = i + 1;
            while (nx < s.length() && s.charAt(nx) == ' ') nx++;
            boolean braced = nx < s.length() && s.charAt(nx) == '{';
            int after = Integer.parseInt(g[1]);
            if (!braced && after < s.length()) {
                char nc = s.charAt(after);
                if (Character.isLetterOrDigit(nc) || nc == '_') {
                    out.append(c).append(g[0]);
                    i = after - 1;
                    continue;
                }
            }
            boolean ok = true;
            StringBuilder mapped = new StringBuilder();
            for (char t : g[0].toCharArray()) {
                int k = src.indexOf(t);
                if (k < 0 || k >= table.length()) {
                    ok = false;
                    break;
                }
                mapped.append(table.charAt(k));
            }
            if (ok) out.append(mapped);
            else out.append(c).append(g[0]);
            i = Integer.parseInt(g[1]) - 1;
        }
        return out.toString();
    }
}
