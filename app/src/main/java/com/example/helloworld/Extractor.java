package com.example.helloworld;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 把一段转录文本抽成结构化数据（摘要 / 待办 / 账本事件），写进 SQLite。
 *
 * 关键：模型只做"语言 → 事件"的翻译，数值加总由 SQL 负责，避免模型心算出错。
 */
public class Extractor {

    public static boolean isConfigured(Context c) {
        return LlmConfig.configured(c);
    }

    public static class Out {
        public String summary = "";
        public String agentAssignee = "";
        public String agentInstruction = "";
        public String reply = "";
        public long problemId = 0;      // >0 = 这条语音出了一道题
    }

    /** 阻塞调用；返回摘要与给用户的答复。 */
    public static Out extract(Context c, String noteId, String text, long createdAt,
                              String wavPath, String engine) throws Exception {
        return extract(c, noteId, text, createdAt, wavPath, engine, "");
    }

    /**
     * @param extraContext 额外上下文（比如后续对话内容），只喂给模型，不写回 note.text
     */
    public static Out extract(Context c, String noteId, String text, long createdAt,
                              String wavPath, String engine, String extraContext) throws Exception {
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                .format(new Date(createdAt));
        String context = buildContext(c);
        String system = buildSystemPrompt(today, context);

        LlmClient.tagFeature = "extract";
        LlmClient.tagProject = "";
        String content = LlmClient.chatJson(
                LlmConfig.baseUrl(c), LlmConfig.apiKey(c), LlmConfig.model(c),
                system, "口述内容：\n" + text
                        + (extraContext == null || extraContext.trim().isEmpty() ? ""
                        : "\n\n后续补充：\n" + extraContext.trim()));

        JSONObject root = parseJson(content);
        Out out = new Out();
        out.summary = root.optString("summary", "").trim();
        out.reply = root.optString("reply", "").trim();
        org.json.JSONObject at = root.optJSONObject("agent_task");
        if (at != null) {
            out.agentAssignee = at.optString("assignee", "").trim();
            out.agentInstruction = at.optString("instruction", "").trim();
        }
        String summary = out.summary;

        // 出题：用户让「加一道题 / 考我 / 我要掌握 XX」时，题要直接进题库（大语言模型看板），
        // 不是只留一条待办。opening 是点进详情就能看到的开场：场景 + 第一问。
        long problemId = 0;
        JSONObject prob = root.optJSONObject("problem");
        if (prob != null) {
            String pTitle = prob.optString("title", "").trim();
            String statement = prob.optString("statement", "").trim();
            if (!pTitle.isEmpty() && !statement.isEmpty()) {
                problemId = AgentDb.get(c).addProblem(
                        prob.optString("track", "llm").trim(),
                        prob.optString("gid", "B1").trim(),
                        prob.optString("gname", "").trim(),
                        pTitle,
                        prob.optString("keypoint", "").trim(),
                        statement,
                        prob.optString("opening", "").trim());
            }
        }
        out.problemId = problemId;

        List<AgentDb.LedgerEvent> events = new ArrayList<>();
        JSONArray ledger = root.optJSONArray("ledger");
        if (ledger != null) {
            for (int i = 0; i < ledger.length(); i++) {
                JSONObject o = ledger.optJSONObject(i);
                if (o == null) continue;
                String type = o.optString("type", "");
                double value = o.optDouble("value", Double.NaN);
                if (type.isEmpty() || Double.isNaN(value)) continue;
                // 如果模型给出了食材明细，用本地食物库重算热量，减少估算误差
                JSONArray items = o.optJSONArray("items");
                if ("calorie_in".equals(type) && items != null) {
                    double sum = 0;
                    boolean allFound = true;
                    for (int k = 0; k < items.length(); k++) {
                        JSONObject it = items.optJSONObject(k);
                        if (it == null) continue;
                        double g = it.optDouble("gram", 0);
                        double kcal = FoodDb.kcal(it.optString("food", ""), g);
                        if (kcal < 0) {
                            allFound = false;
                            continue;
                        }
                        sum += kcal;
                    }
                    if (sum > 0) {
                        value = Math.round(sum);
                        // 有食材本库认不出时，加 10% 兜底；但不低于模型自己给的总热量，
                        // 否则「蟹肉+土豆+年糕」这种半覆盖会把一锅煲算成 400 kcal。
                        if (!allFound) value = Math.max(Math.round(sum * 1.1), Math.round(value));
                    }
                    // 三大营养素（按食物库累加）
                    double pp = 0, cc = 0, ff = 0;
                    for (int k = 0; k < items.length(); k++) {
                        JSONObject it = items.optJSONObject(k);
                        if (it == null) continue;
                        double[] mac = FoodDb.macros(it.optString("food", ""), it.optDouble("gram", 0));
                        if (mac == null) continue;
                        pp += mac[0];
                        cc += mac[1];
                        ff += mac[2];
                    }
                }
                AgentDb.LedgerEvent e = new AgentDb.LedgerEvent();
                e.type = type;
                e.value = value;
                if ("calorie_in".equals(type) && items != null) {
                    double p2 = 0, c2 = 0, f2 = 0;
                    for (int k = 0; k < items.length(); k++) {
                        JSONObject it = items.optJSONObject(k);
                        if (it == null) continue;
                        double[] mac = FoodDb.macros(it.optString("food", ""), it.optDouble("gram", 0));
                        if (mac == null) continue;
                        p2 += mac[0];
                        c2 += mac[1];
                        f2 += mac[2];
                    }
                    e.protein = p2;
                    e.carb = c2;
                    e.fat = f2;
                }
                // 没有 items 时，按 label 里的食材名 + 粗略份量兜底估算
                if ("calorie_in".equals(type) && e.protein + e.carb + e.fat <= 0) {
                    double[] mac = FoodDb.guessMacros(o.optString("label", ""), value);
                    if (mac != null) {
                        e.protein = mac[0];
                        e.carb = mac[1];
                        e.fat = mac[2];
                    }
                }
                e.unit = o.optString("unit", "");
                e.label = o.optString("label", "");
                e.meal = normalizeMeal(o.optString("meal", ""));
                e.estimated = o.optBoolean("estimated", false);
                e.ts = timestampOf(createdAt, o.optString("date", ""),
                        o.optString("at", ""), e.meal);
                events.add(e);
            }
        }

        List<AgentDb.Todo> todos = new ArrayList<>();
        JSONArray todoArr = root.optJSONArray("todos");
        if (todoArr != null) {
            for (int i = 0; i < todoArr.length(); i++) {
                JSONObject o = todoArr.optJSONObject(i);
                if (o == null) continue;
                String what = o.optString("text", "").trim();
                if (what.isEmpty()) continue;
                String due = o.optString("due", "");
                AgentDb.Todo todo = new AgentDb.Todo(what,
                        "null".equals(due) ? "" : due, o.optString("project", ""));
                org.json.JSONArray kids = o.optJSONArray("subtasks");
                if (kids != null) {
                    for (int k = 0; k < kids.length(); k++) {
                        Object kk = kids.opt(k);
                        String kt = kk instanceof String ? (String) kk
                                : (kk instanceof JSONObject ? ((JSONObject) kk).optString("text", "") : "");
                        kt = kt == null ? "" : kt.trim();
                        if (!kt.isEmpty()) todo.children.add(new AgentDb.Todo(kt, ""));
                    }
                }
                todos.add(todo);
            }
        }

        AgentDb db = AgentDb.get(c);
        if (ledger != null && ledger.length() > 0) {
            String raw = ledger.toString();
            EventLogger.get(c).log("LEDGER", noteId + " 原始 " + (raw.length() > 400
                    ? raw.substring(0, 400) + "…" : raw));
        }
        boolean firstTime = !db.isStructured(noteId);
        db.replaceLedger(noteId, events);
        db.replaceTodos(noteId, todos);
        db.upsertNote(noteId, createdAt, wavPath, text, summary, out.reply, engine, true);
        if (firstTime) db.indexNote(noteId, text);
        if (problemId > 0) db.linkNoteTodos(noteId, problemId);

        // 改名：用户说「这个看板/这道题的标题应该是 X」时，改已有记录，不是新建一条
        StringBuilder renamed = new StringBuilder();
        JSONArray updArr = root.optJSONArray("updates");
        if (updArr != null) {
            for (int i = 0; i < updArr.length(); i++) {
                JSONObject o = updArr.optJSONObject(i);
                if (o == null) continue;
                String match = o.optString("match", "").trim();
                String nv = o.optString("text", "").trim();
                if (match.isEmpty() || nv.isEmpty()) continue;
                boolean isProblem = "problem".equals(o.optString("kind", ""));
                String got = isProblem ? db.renameProblemLike(match, nv) : db.renameTodoLike(match, nv);
                if (got != null) {
                    if (renamed.length() > 0) renamed.append("、");
                    renamed.append("「").append(got).append("」");
                }
            }
        }
        if (renamed.length() > 0) {
            out.reply = (out.reply.isEmpty() ? "" : out.reply + "\n")
                    + "已把标题改成 " + renamed + "。";
        }

        int estimated = 0;
        for (AgentDb.LedgerEvent e : events) if (e.estimated) estimated++;
        EventLogger.get(c).log("AGENT", "结构化 " + noteId + "：账本 " + events.size()
                + " 条（估算 " + estimated + "），待办 " + todos.size() + " 条，题目="
                + (problemId > 0 ? "#" + problemId : "无") + "，摘要=" + summary
                + (out.reply.isEmpty() ? "" : "，答复=" + out.reply));
        return out;
    }

    /** 今日已记账数 + 最近摘要 + 未完成待办，给抽取做去重和全局判断。 */
    private static String buildContext(Context c) {
        AgentDb db = AgentDb.get(c);
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long from = cal.getTimeInMillis();
        long to = from + 86_400_000L;

        StringBuilder sb = new StringBuilder();
        java.util.Map<String, Double> totals = db.totals(from, to);
        if (!totals.isEmpty()) {
            sb.append("今天已记录：")
                    .append("摄入 ").append(Math.round(totals.getOrDefault("calorie_in", 0.0))).append(" kcal，")
                    .append("消耗 ").append(Math.round(totals.getOrDefault("calorie_out", 0.0))).append(" kcal，")
                    .append("净 ").append(Math.round(totals.getOrDefault("calorie_in", 0.0)
                            - totals.getOrDefault("calorie_out", 0.0))).append(" kcal。\n");
        }
        java.util.List<String> recent = db.recentSummaries(3);
        if (!recent.isEmpty()) {
            sb.append("最近几条笔记：\n");
            for (String s : recent) sb.append("- ").append(s).append('\n');
        }
        java.util.List<String> asks = db.recentAsks(2);
        if (!asks.isEmpty()) {
            sb.append("我最近问过用户的（他可能在这一条里回答）：\n");
            for (String s : asks) sb.append("- ").append(s).append('\n');
        }
        java.util.List<String> todos = db.openTodos(5);
        if (!todos.isEmpty()) {
            sb.append("未完成待办：\n");
            for (String t : todos) sb.append(t).append('\n');
        }
        return sb.toString().trim();
    }

    private static String buildSystemPrompt(String today, String context) {
        return "你是个人语音笔记的结构化抽取器，只输出 json 对象，不要输出任何其它文字。\n"
                + "输出字段：\n"
                + "{\n"
                + "  \"summary\": \"一句话摘要（中文，补上标点）\",\n"
                + "  \"todos\": [{\"text\": \"要做的事\", \"due\": \"YYYY-MM-DD 或 null\",\n"
                + "               \"project\": \"生活|工作|健康\",\n"
                + "               \"subtasks\": [\"子项1\", \"子项2\"]}],\n"
                + "  \"reply\": \"给用户的一句答复或建议；没有就空字符串\",\n"
                + "  \"ledger\": [{\"type\": \"calorie_in|calorie_out|exercise|weight|water\",\n"
                + "               \"value\": 数字, \"unit\": \"kcal|min|kg|ml\",\n"
                + "               \"label\": \"牛肉面 / 榴莲蛋糕(半斤)\",\n"
                + "               \"date\": \"YYYY-MM-DD 或 null（今天）\", \"at\": \"HH:mm 或 null\",\n"
                + "               \"meal\": \"早|中|晚|null\",\n"
                + "               \"estimated\": true 或 false,\n"
                + "               \"items\": [{\"food\": \"食材名\", \"gram\": 估重}]}],\n"
                + "  \"facts\": [{\"kind\": \"idea|decision|person|project\", \"text\": \"...\"}],\n"
                + "  \"agent_task\": {\"assignee\": \"mac|coder|\", \"instruction\": \"要交给它做的事\"},\n"
                + "  \"updates\": [{\"kind\": \"todo|problem\", \"match\": \"原任务/题目里的关键词\",\n"
                + "                \"text\": \"改成什么\"}],\n"
                + "  \"problem\": {\"track\": \"llm|leetcode\", \"gid\": \"B1|B4|A1…\", \"gname\": \"分组名\",\n"
                + "                \"title\": \"题干一句话\", \"keypoint\": \"考点\",\n"
                + "                \"statement\": \"设定/输入/输出/要求/追问（多行纯文本）\",\n"
                + "                \"opening\": \"开场白：一句场景 + 第一问（不给答案）\"} 或 null\n"
                + "}\n"
                + "规则：\n"
                + "1. 用户明确说出的数值要原样使用（estimated=false）。\n"
                + "1b. calorie_in 尽量拆成食材明细 items（如「手撕鸡+花卷」→ 鸡胸肉120 / 花卷80），\n"
                + "    热量按可食部生重估计；无法拆分时 items 留空，只给 value。\n"
                + "    要求：value 必须和 reply 里说的数字**一致**（reply 说 800–950，value 就得落在这个区间，\n"
                + "    取中值）；不能 reply 报 800 而 value 写 400。items 的克数要覆盖整份食物，\n"
                + "    别只列主食（「米饭+猪蹄+生菜」必须三项都写），漏掉的食材整份热量就没了。\n"
                + "1c. 是否记账，按这个优先级判断：\n"
                + "   a) 用户说自己**已经吃/喝了**某物 → 必须记一条 calorie_in；没给数值就按常识估算，\n"
                + "      estimated=true，并在 reply 里给出区间与依据。即使是问句（“吃了半斤蛋糕热量多少”）也要记。\n"
                + "   b) 用户说自己做了运动/走了/跑了 → 记 exercise 或 calorie_out（有数值用数值，没有就估算）。\n"
                + "   b2) 用户说自己喝了水/饮料（纯水、茶、黑咖啡）→ 记 water，unit=ml，value=毫升；\n"
                + "      含糖饮料仍记 calorie_in。\n"
                + "   c) 用户只是假设/求证（“如果吃…会怎样”）→ 不记账，只在 reply 回答。\n"
                + "   d) 份量拿不准时**倾向记账**（estimated=true），宁可多记一条也不要漏；但日期/餐次推不出来时\n"
                + "      要先问（见 2c），不要瞎落到今天。\n"
                + "2. 今天的日期是 " + today + "。相对时间按今天换算。\n"
                + "2a. **先判日期**：话里出现「昨天/昨晚/前天/大前天/上周X」这类词，必须算出对应的\n"
                + "    date=YYYY-MM-DD 填进 ledger，绝不能默认落到今天。「昨晚」=昨天，「今早/刚才」=今天。\n"
                + "2b. **再判钟点**：说了几点就填 at=HH:mm；只说「早上/中午/晚上」就只填 meal\n"
                + "    （用户说早/午/晚饭就按他说的填；否则按 at 推断 <10:00 早，10:00-15:00 中，>=15:00 晚）。\n"
                + "2c. **推不出来就问，不要猜**：日期或餐次真的判断不了（例如「吃了顿肉蟹煲」但没说哪天），\n"
                + "    这一条就不要输出 ledger，reply 写成一句明确的提问（例：「这顿肉蟹煲是哪天吃的？\n"
                + "    昨天晚饭吗？你答一句我就记到那天」）。用户下一条回答后再补记。\n"
                + "2d. 如果上下文里你上一条问过时间，而用户这条正是在回答，就用这次确认的 date/meal\n"
                + "    把那件事补记上（沿用上次的食材与份量），不要重复记已经记过的部分。\n"
                + "3. todos 只收**具体可执行的动作**（如「买米」「预约理发」）：\n"
                + "   3a. 禁止输出「新增一个清单」「整理生活类待办」这类描述动作本身的文字；\n"
                + "   3b. 用户说的是一类事（「帮我整理生活类待办，比如买米」）→ 直接把「买米」作为 todo，\n"
                + "       project 填「生活」；如果给了多个例子，输出多条 todo；\n"
                + "   3c. 有明确从属关系时用 subtasks 表达（父项 text 概括，子项写细节）；\n"
                + "   3d. 不要收想法、不要收寒暄。\n"
                + "3e. 用户说要**学/搞懂/掌握/实现某个技术点**，或直接说「加一道题」「出个题」「考考我」时，\n"
                + "    除了 todo，还要输出 problem 把它变成一道能练的题：\n"
                + "    - track 填 llm（除非是 LeetCode 式算法题）；gid/gname 归到最贴近的分组\n"
                + "      （注意力 → B1，位置编码 → B2，归一化 → B3，训练/损失 → B4，\n"
                + "       采样/解码 → B5，LoRA/低秩 → B6，扩散模型 → D1）；不确定就用 B1\n"
                + "    - statement 必须写成可回答的题面：设定（形状/符号/前提）→ 输入 → 输出 →\n"
                + "      要求 → 追问；形状、是否带 mask、是否训练/推理这类约束要写死，不要含糊\n"
                + "    - 题面和 opening 都按**手机排版**写：不要 LaTeX、不要 $、不要 _{}/^{} 下标，\n"
                + "      符号直接写 Wq、Wk、Wv、Wo、dmodel、dk、alpha_bar_t 这种平铺形式；\n"
                + "      形状写成 [B, L, dmodel] = [2, 4, 8]\n"
                + "    - opening 是给用户看的第一句：先用一句话把场景摆出来（比如给出张量形状和\n"
                + "      「要不要 mask」），再问一个他必须先想清楚才能往下写的问题；**不要给答案、\n"
                + "      不要给代码**，一句话追问就停\n"
                + "    - 没要求出题时 problem 一律输出 null，不要自作主张出题\n"
                + "3f. 用户要**改已有**待办/看板/题目的标题或文字（「这个看板标题应该是 X」「把 XX 改成 YY」）时，\n"
                + "    输出 updates，不要新建 todo、也不要回答「把代码发我」：\n"
                + "    - kind：改任务/看板用 todo，改题目用 problem；\n"
                + "    - match 用用户原话里那几个字（能被原记录包含的关键词），**不要**用新标题去匹配；\n"
                + "    - text 是改后的完整标题；一时定不下来就留空、在 reply 里问一句。\n"
                + "    - 用户说的词明显是听错/写错（word2vec 说成 Work to Vector）时，按他给的新标题改，\n"
                + "      但在 reply 里点一句正确名称。\n"
                + "4. 不确定的内容宁可不输出，也不要编造。\n"
                + "5. 如果有「已有上下文」，不要重复记账：同一件事在最近几条里已经记过，\n"
                + "   就不要再输出 ledger 条目，只在 reply 里说一句“已经记过了”。\n"
                + "6. agent_task：只有当用户**明确要求另一台设备/另一个 agent** 去做某件事时才填，\n"
                + "   例如「让 Mac…」「@mac…」「at Mac…」「叫 coder…」。assignee 用 mac 或 coder，\n"
                + "   instruction 写成给对方看的完整指令（不要带“让 Mac”这种前缀）。\n"
                + "   其它情况一律输出 {\"assignee\": \"\", \"instruction\": \"\"}。\n"
                + (context == null || context.isEmpty() ? ""
                    : "\n已有上下文（用于去重，不要原样复述）：\n" + context + "\n");
    }

    private static JSONObject parseJson(String content) throws Exception {
        String s = content == null ? "" : content.trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) throw new Exception("模型没有返回 JSON: " + shorten(s));
        return new JSONObject(s.substring(start, end + 1));
    }

    /** 归一化餐次：早/中/晚 → 早/中/晚，其它/空 → 空串。 */
    private static String normalizeMeal(String meal) {
        if (meal == null) return "";
        meal = meal.trim();
        if (meal.contains("早")) return "早";
        if (meal.contains("中") || meal.contains("午")) return "中";
        if (meal.contains("晚") || meal.contains("夜")) return "晚";
        return "";
    }

    /** 当天 00:00 的毫秒时间戳（本地时区）。 */
    private static long dayStartOf(long ts) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(ts);
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    /**
     * 把 "date"（yyyy-MM-dd，可空）和 "at"（HH:mm，可空）换算成时间戳。
     *
     * 三个要素的优先级：date 决定哪一天，at 决定几点；两者都没有时用 createdAt。
     * 只给 date 没给 at 时，用 meal 的常见时刻（早 8 / 中 12 / 晚 19）补，
     * 免得「昨天的晚饭」落成凌晨 0 点被算到前一天的日界线里。
     */
    private static long timestampOf(long createdAt, String date, String at, String meal) {
        boolean hasDate = date != null && !date.isEmpty() && !"null".equals(date);
        boolean hasAt = at != null && !at.isEmpty() && !"null".equals(at);
        long base;
        if (hasDate) {
            base = parseDay(date, createdAt);
        } else if (!hasAt) {
            return createdAt;
        } else {
            base = dayStartOf(createdAt);
        }
        long minute;
        if (hasAt) {
            try {
                String[] parts = at.split(":");
                minute = Long.parseLong(parts[0].trim()) * 60 + Long.parseLong(parts[1].trim());
            } catch (Exception e) {
                minute = -1;
            }
        } else {
            minute = hasDate ? defaultMinute(meal) : -1;
        }
        if (minute < 0) {
            // 只给了日期、也推不出钟点：保留原来的时刻，只换日子
            long ms = createdAt - dayStartOf(createdAt);
            return base + ms;
        }
        return base + minute * 60_000L;
    }

    /** 某个日期（yyyy-MM-dd 或 中文相对日）的 00:00；解析失败就退回 createdAt 那一天。 */
    private static long parseDay(String date, long createdAt) {
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US);
            f.setLenient(false);
            Date d = f.parse(date.trim());
            if (d == null) return dayStartOf(createdAt);
            long ts = dayStartOf(d.getTime());
            long today = dayStartOf(createdAt);
            if (ts > today) return today;                     // 未来日期一律收回到今天
            if (ts < today - 400L * 86_400_000L) return today; // 离谱的远古日期也不要
            return ts;
        } catch (Exception e) {
            return dayStartOf(createdAt);
        }
    }

    private static long defaultMinute(String meal) {
        if ("早".equals(meal)) return 8 * 60;
        if ("中".equals(meal)) return 12 * 60;
        if ("晚".equals(meal)) return 19 * 60;
        return 12 * 60;
    }

    private static String shorten(String s) {
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}
