package com.example.helloworld;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * 「管家」对话页：一句话 → 实时看到思考过程 → 生成一张看板卡片 → 可以继续说改。
 *
 * 生成成功立刻落盘（views/gen-xxxx），卡片上的「打开看板」进详情，「再改一版」把
 * 这一版 HTML 作为上下文继续改。
 */
public class ChatActivity extends Activity {
    @Override
    public void finish() {
        super.finish();
        // 主题对话（投资）是从看板侧向进入的，退出往右收；其它页面上/下滑
        if (topic != null) {
            overridePendingTransition(R.anim.none, R.anim.right_out);
        } else {
            overridePendingTransition(R.anim.none, R.anim.up_out);
        }
    }

    /** 从某条记录进入：继续对话 / 补充内容 */
    public static final String EXTRA_NOTE_ID = "note_id";
    /** 主题对话（目前只有 invest）：历史存在 messages 的 topic_<name> 下 */
    public static final String EXTRA_TOPIC = "topic";
    /** 针对某条收藏的对话（链接 id）。 */
    public static final String EXTRA_LINK_ID = "link_id";
    /** 从某条任务进入：和 Agent 一起拆解/推进这个任务 */
    public static final String EXTRA_TASK_ID = "task_id";
    public static final String EXTRA_REQUEST = "request";
    public static final String EXTRA_PREV_ID = "prev_id";
    public static final String EXTRA_AUTOSAVE = "autosave";   // 兼容旧调试入口
    public static final String EXTRA_NOTHINK = "nothink";

    private static final int THINK_LINES = 7;

    private ScrollView scroll;
    private LinearLayout thread;
    private LinearLayout composer;
    private EditText input;
    private TextView sendBtn;
    private TextView thinkBox;          // 生成中的实时输出
    private TextView thinkFull;         // 展开后的完整思考（隐藏）

    private String noteId;
    private String topic;
    private String linkId = "";
    /** 当前引用的一条消息（长按气泡设置） */
    private String quoteText;
    private LinearLayout quoteBar;
    private TextView quoteLabel;
    private long taskId;
    private boolean inboxMode;
    private String taskText = "";
    private String taskStructure = "";
    private String noteText = "";
    private String noteSummary = "";
    private String lastHtml;
    private String lastTitle;
    private String lastId;
    private boolean busy;
    private boolean think = true;

    private final StringBuilder stream = new StringBuilder();
    private long lastFlush;
    private long startedAt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = Ui.col(this);
        root.setBackgroundColor(Ui.BG);
        root.setPadding(Ui.dp(this, 18), 0, Ui.dp(this, 18), 0);
        root.addView(buildTopBar());

        scroll = new ScrollView(this);
        thread = Ui.col(this);
        thread.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 16));
        scroll.addView(thread);
        root.addView(scroll, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        composer = buildComposer();
        root.addView(composer);

        setContentView(root);
        SystemBars.apply(this, root, false);

        registerChatTranscript();
        Intent in = getIntent();
        if (in != null && in.getLongExtra(EXTRA_TASK_ID, 0) > 0) {
            taskId = in.getLongExtra(EXTRA_TASK_ID, 0);
            inboxMode = true;
            AgentDb db = AgentDb.get(this);
            java.util.List<AgentDb.TodoRow> all = db.mainTasks(200);
            AgentDb.TodoRow me = null;
            for (AgentDb.TodoRow r : all) if (r.id == taskId) me = r;
            if (me != null) {
                taskText = me.text;
                StringBuilder sb = new StringBuilder();
                java.util.List<AgentDb.TodoRow> kids = db.childrenOf(taskId);
                for (AgentDb.TodoRow k : kids) {
                    sb.append("- [").append("done".equals(k.status) ? "x" : " ").append("] ")
                            .append(k.text).append("\n");
                }
                taskStructure = sb.toString();
            }
            input.setHint("长按与苏格拉底进行对话");
            final AgentDb.TodoRow task = me;
            if (task != null) {
                LinearLayout headerSlot = new LinearLayout(this);
                headerSlot.setOrientation(LinearLayout.VERTICAL);
                headerSlot.addView(taskHeader(task));
                // 插到滚动区之前，固定在顶部
                root.addView(headerSlot, root.indexOfChild(scroll));
            }
            loadTaskHistory();
        }

        if (in != null && in.getStringExtra(EXTRA_LINK_ID) != null) {
            linkId = in.getStringExtra(EXTRA_LINK_ID);
            input.setHint("跟 Agent 聊聊这条资料…");
            loadLinkHistory();
        }

        if (in != null && in.getStringExtra(EXTRA_TOPIC) != null) {
            topic = in.getStringExtra(EXTRA_TOPIC);
            input.setHint("长按进行对话");
            TextView tip = Ui.tv(this, "invest".equals(topic)
                            ? "投资对话：可以聊持仓、行情、要不要调仓" : "主题对话",
                    10.5f, Ui.DIM);
            thread.addView(tip);
            for (String[] m : AgentDb.get(this).messagesFor("topic_" + topic)) {
                if ("user".equals(m[0])) addUserBubble(m[1]);
                else addAgentBubble(m[1]);
            }
        }

        if (in != null && in.getStringExtra(EXTRA_NOTE_ID) != null) {
            noteId = in.getStringExtra(EXTRA_NOTE_ID);
            String noteReply = "";
            try {
                org.json.JSONObject n = AgentDb.get(this).noteJson(noteId);
                if (n != null) {
                    noteText = n.optString("text", "");
                    noteSummary = n.optString("summary", "");
                    noteReply = n.optString("reply", "");
                }
            } catch (Exception ignored) {
            }
            input.setHint("长按进行对话");

            // 原话（折叠在一条浅色卡片里，方便对照）
            LinearLayout wrap = Ui.col(this);
            wrap.setPadding(0, Ui.dp(this, 8), 0, 0);
            wrap.addView(Ui.tv(this, "你的原话", 10, Ui.DIM));
            TextView ctx = Ui.tv(this, "", 12.5f, 0xFFBFC7D2);
            ctx.setText(RichText.of(noteText, 0xFFBFC7D2));
            ctx.setLineSpacing(Ui.dp(this, 2), 1.4f);
            ctx.setPadding(Ui.dp(this, 13), Ui.dp(this, 11), Ui.dp(this, 13), Ui.dp(this, 11));
            ctx.setBackground(Ui.round(this, 14, 0xFF141821));
            LinearLayout.LayoutParams cp = Ui.matchWrap();
            cp.setMargins(0, Ui.dp(this, 6), 0, 0);
            wrap.addView(ctx, cp);
            thread.addView(wrap);

            // Agent 整理
            if (!noteSummary.isEmpty()) {
                LinearLayout sw = Ui.col(this);
                sw.setPadding(0, Ui.dp(this, 10), 0, 0);
                sw.addView(Ui.tv(this, "Agent 整理", 10, Ui.DIM));
                TextView sum = Ui.tv(this, "", 12.5f, 0xFFD5DAE2);
                sum.setText(RichText.of(noteSummary, 0xFFD5DAE2));
                sum.setLineSpacing(Ui.dp(this, 2), 1.4f);
                LinearLayout.LayoutParams slp = Ui.matchWrap();
                slp.setMargins(0, Ui.dp(this, 4), 0, 0);
                sw.addView(sum, slp);
                thread.addView(sw);
            }

            // 之前那条「答复」，作为对话里的第一条助手消息
            if (!noteReply.isEmpty()) {
                addAgentBubble(noteReply);
            }

            // 恢复追问历史
            for (String[] m : AgentDb.get(this).messagesFor(noteId)) {
                if ("user".equals(m[0])) addUserBubble(m[1]);
                else addAgentBubble(m[1]);
            }
        }
        if (in != null) {
            think = !in.getBooleanExtra(EXTRA_NOTHINK, false);
            String prevId = in.getStringExtra(EXTRA_PREV_ID);
            if (prevId != null && !prevId.isEmpty()) {
                try {
                    lastHtml = ViewStore.readHtml(this, prevId);
                    lastTitle = ViewStore.label(this, prevId);
                    lastId = prevId;
                    addAgentHeader();
                    addResultCard(lastTitle, lastHtml.length(), true);
                    hint("告诉我想怎么改这张看板，比如「柱子换成绿色」");
                } catch (Exception e) {
                    addError("读不到这张看板：" + e.getMessage());
                }
            }
            String req = in.getStringExtra(EXTRA_REQUEST);
            if (req != null && !req.trim().isEmpty()) {
                input.setText(req.trim());
                input.setSelection(input.getText().length());
                scroll.post(this::send);
            }
        }
    }

    private View buildTopBar() {
        LinearLayout bar = Ui.row(this);
        bar.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 8));
        TextView back = Ui.tv(this, "‹", 20, Ui.MUTED);
        back.setPadding(Ui.dp(this, 2), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
        back.setOnClickListener(v -> finish());
        bar.addView(back);

        TextView title = Ui.tv(this, getIntent() != null
                && getIntent().hasExtra(EXTRA_NOTE_ID) ? "继续对话"
                : (getIntent() != null && getIntent().getLongExtra(EXTRA_TASK_ID, 0) > 0) ? "任务对话"
                : "新看板", 13, 0xFFB8BFCA);
        title.setGravity(Gravity.CENTER);
        bar.addView(title, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView more = Ui.tv(this, "⋯", 16, Ui.MUTED);
        more.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 2), Ui.dp(this, 4));
        more.setOnClickListener(v -> showMenu());
        bar.addView(more);
        return bar;
    }

    /** 设置引用：显示在输入栏上方，随下一条消息一起发出。 */
    private void setQuote(String text) {
        if (text == null || text.trim().isEmpty()) return;
        quoteText = text.trim();
        if (quoteBar != null) {
            String shortText = quoteText.replace("\n", " ");
            if (shortText.length() > 40) shortText = shortText.substring(0, 40) + "…";
            quoteLabel.setText("引用：" + shortText);
            quoteBar.setVisibility(View.VISIBLE);
        }

    }

    private void clearQuote() {
        quoteText = null;
        if (quoteBar != null) quoteBar.setVisibility(View.GONE);
    }

    /** 把引用拼进请求（模型能看到「针对哪句话」）。 */
    private String withQuote(String req) {
        if (quoteText == null) return req;
        String q = quoteText.length() > 300 ? quoteText.substring(0, 300) : quoteText;
        return "（针对我之前说的这段话：\"" + q + "\"）\n" + req;
    }

    private LinearLayout buildComposer() {
        Composer c = new Composer(this, "长按进行对话", new Composer.Host() {
            @Override
            public void onSubmit(String text) {
                input.setText(text);
                send();
            }

            @Override
            public void onSubmitImage(String text, android.net.Uri imageUri) {
                Notify.show(ChatActivity.this, "正在识别图片…");
                new Thread(() -> {
                    try {
                        String dataUrl = LlmClient.encodeImageDataUrl(ChatActivity.this, imageUri);
                        String ocr = LlmClient.chatVision(
                                LlmConfig.baseUrl(ChatActivity.this),
                                LlmConfig.apiKey(ChatActivity.this),
                                LlmConfig.model(ChatActivity.this),
                                "请识别图片中的文字或要点。",
                                text == null || text.isEmpty() ? "请识别图片内容" : text, dataUrl);
                        String combined = (text == null || text.isEmpty() ? "" : text + "\n") + "[图片识别]\n" + ocr;
                        runOnUiThread(() -> {
                            input.setText(combined);
                            send();
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> Notify.show(ChatActivity.this, "图片识别失败：" + e.getMessage()));
                    }
                }, "chat-img").start();
            }

            @Override
            public void onRecordStart() {
                String key = chatKey();
                if (key != null) {
                    getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                            .edit().putString("chat_capture_key", key).apply();
                }
                startServiceSafely(new Intent(ChatActivity.this, AudioService.class)
                        .setAction(AudioService.ACTION_START_RECORDING));
            }

            @Override
            public void onRecordStop(boolean ok) {
                if (!ok) {
                    getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                            .edit().remove("chat_capture_key").apply();
                }
                startServiceSafely(new Intent(ChatActivity.this, AudioService.class)
                        .setAction(ok ? AudioService.ACTION_STOP_RECORDING : AudioService.ACTION_DISCARD));
            }
        });
        input = c.input;
        sendBtn = c.sendBtn;

        LinearLayout wrap = Ui.col(this);
        quoteBar = Ui.row(this);
        quoteBar.setGravity(Gravity.CENTER_VERTICAL);
        quoteBar.setBackground(Ui.round(this, 10, 0xFF1B2432, 0xFF2A313D));
        quoteBar.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6));
        quoteBar.setVisibility(View.GONE);
        quoteLabel = Ui.tv(this, "", 11, 0xFF9FC0F5);
        quoteLabel.setMaxLines(1);
        quoteLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        quoteBar.addView(quoteLabel, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView closeQuote = Ui.tv(this, "×", 14, Ui.DIM);
        closeQuote.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 6), 0);
        closeQuote.setOnClickListener(v -> clearQuote());
        quoteBar.addView(closeQuote);
        LinearLayout.LayoutParams qlp = Ui.matchWrap();
        qlp.setMargins(0, 0, 0, Ui.dp(this, 6));
        wrap.addView(quoteBar, qlp);
        wrap.addView(c.bar);
        return wrap;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Composer.handleActivityResult(requestCode, resultCode, data);
    }

    /** 当前对话在 messages 表里的 key（笔记用 noteId，任务用 task_<id>）。 */
    private String chatKey() {
        if (noteId != null) return noteId;
        if (taskId > 0) return "task_" + taskId;
        if (topic != null) return "topic_" + topic;
        return null;
    }

    private android.content.BroadcastReceiver chatRx;
    private final Runnable pendingAsk = () -> {};

    /** 录完音：转录结果回到本对话，而不是新建一条动态。 */
    private void registerChatTranscript() {
        chatRx = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context c, Intent i) {
                if (i == null) return;
                String key = i.getStringExtra("key");
                String text = i.getStringExtra("text");
                if (key == null || text == null || !key.equals(chatKey())) return;
                String t = text.trim();
                if (t.isEmpty()) return;
                addUserBubble(t);
                String withQ = withQuote(t);
                clearQuote();
                if (noteId != null) doFollowup(withQ);
                else if (taskId > 0) doTaskChat(withQ);
                else if (topic != null) {
                    AgentDb.get(ChatActivity.this).addMessage("topic_" + topic, "user", withQ);
                    doTopicChat(withQ);
                }
            }
        };
        android.content.IntentFilter f =
                new android.content.IntentFilter("com.example.helloworld.CHAT_TRANSCRIPT");
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(chatRx, f, android.content.Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(chatRx, f);
        }
    }

    private void startServiceSafely(Intent i) {
        try {
            startService(i);
        } catch (Exception e) {
            try {
                startForegroundService(i);
            } catch (Exception ignored) {
            }
        }
    }

    // ---------------- 会话 ----------------

    private void send() {
        String req = input.getText().toString().trim();
        if (req.isEmpty() || busy) return;
        input.setText("");
        hideKeyboard();
        addUserBubble(req);
        String forModel = withQuote(req);   // 只给模型看引用，历史里存原文
        clearQuote();
        if (noteId != null) {
            AgentDb.get(this).addMessage(noteId, "user", req);
            doFollowup(forModel);
        } else if (taskId > 0) {
            AgentDb.get(this).addMessage("task_" + taskId, "user", req);
            doTaskChat(forModel);
        } else if (topic != null) {
            AgentDb.get(this).addMessage("topic_" + topic, "user", req);
            doTopicChat(forModel);
        }
        else startGeneration(req);
    }

    /** 继续对话：把这条记录作为上下文，让模型回复，并把补充要点写回记录。 */
    private void doFollowup(String req) {
        busy = true;
        sendBtn.setAlpha(0.45f);
        addAgentHeader();
        LiveStatus think = Ui.live(this, "思考中…");
        thread.addView(think);
        scrollDown();

        new Thread(() -> {
            LlmClient.tagFeature = "followup";
            String sys = "你是用户的私人助理。用户在补充或追问一条已有的语音记录。"
                    + "请输出 json：{\"reply\":\"给用户的简短回复\","
                    + "\"append\":\"要追加进记录的一句话要点，没有就空字符串\","
                    + "\"todos\":[\"当用户明确要做某件事、或让你记待办时才填，否则空数组；每条≤20字，动词开头\"],"
                    + "\"actions\":[看板动作，没有就空数组],"
                    + "\"ledger\":[{\"type\":\"calorie_in|water\",\"value\":数字,"
                    + "\"unit\":\"kcal|ml\",\"label\":\"食物或水\",\"at\":\"HH:mm 或 null\","
                    + "\"items\":[{\"food\":\"食材\",\"gram\":克}],\"estimated\":true}]}。"
                    + "用户说吃了/喝了什么就填 ledger；喝水用 type=water、unit=ml、value=毫升。"
                    + "actions 可选：watch_add{symbol,name}、watch_remove{symbol}、"
                    + "holding_set{symbol,name,shares,cost,currency}、holding_remove{symbol}、"
                    + "virtual_set{symbol,name,shares,cost,currency}、virtual_remove{symbol}。"
                    + "append 只在用户确实提供了新事实、要长期保存时才填写，且不超过 40 字。"
                    + "注意：用户说「记个 todo / 设个待办 / 提醒我」时，必须把这件事放进 todos，并在 reply 里确认已加入待办。";
            String user = "原记录：\n" + noteText
                    + "\n\n已有整理：\n" + noteSummary
                    + "\n\n用户现在说：\n" + req;
            String out = null, err = null;
            try {
                out = LlmClient.chatJson(LlmConfig.baseUrl(this), LlmConfig.apiKey(this),
                        LlmConfig.model(this), sys, user);
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String replyText = out;
            final String errorText = err;
            runOnUiThread(() -> {
                busy = false;
                sendBtn.setAlpha(1f);
                thread.removeView(think);
                if (errorText != null) {
                    addError("失败：" + errorText);
                    return;
                }
                String reply = "", append = "";
                org.json.JSONArray todoArr = null;
                try {
                    String t = replyText == null ? "" : replyText.trim();
                    int a = t.indexOf('{'), b = t.lastIndexOf('}');
                    if (a >= 0 && b > a) t = t.substring(a, b + 1);
                    org.json.JSONObject o = new org.json.JSONObject(t);
                    reply = o.optString("reply", "");
                    append = o.optString("append", "");
                    todoArr = o.optJSONArray("todos");
                } catch (Exception e) {
                    reply = replyText == null ? "" : replyText;
                }
                // 对话里明确要记的待办，真的写进手机待办
                if (todoArr != null && todoArr.length() > 0) {
                    int added = 0;
                    for (int i = 0; i < todoArr.length(); i++) {
                        String t = todoArr.optString(i, "").trim();
                        if (t.isEmpty()) continue;
                        AgentDb.get(this).addTodo(t, "收件箱", "", 0, "open");
                        added++;
                    }
                    if (added > 0) {
                        Notify.show(this, "已加入待办 " + added + " 条");
                        new Thread(() -> {
                            try {
                                TaskHub.pushTodoOps(this, AgentDb.get(this).dirtyOps(0));
                            } catch (Exception ignored) {
                            }
                        }).start();
                    }
                }
                if (!reply.isEmpty()) {
                    addAgentBubble(reply);
                    AgentDb.get(this).addMessage(noteId, "agent", reply);
                }
                if (!append.isEmpty()) {
                    AgentDb.get(this).appendToNote(noteId, append);
                    hint("已补充到这条记录：" + append);
                    noteText = noteText + "\n" + append;
                }
            });
        }, "followup").start();
    }

    /** 助手的一段普通文字回复。 */
    /** 任务区的头部：标题/清单/同步状态/子任务/加子任务，和弹窗一致。 */
    private View taskHeader(final AgentDb.TodoRow task) {
        final AgentDb db = AgentDb.get(this);
        final LinearLayout box = Ui.col(this);
        box.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 10));
        if (task == null) {
            box.addView(Ui.tv(this, "任务不存在", 13, Ui.DIM));
            return box;
        }

        TextView title = Ui.tv(this, task.text, 17, Ui.TEXT);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        box.addView(title);

        StringBuilder meta = new StringBuilder();
        if (!task.project.isEmpty()) meta.append(task.project);
        if (!task.due.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append("截止 ").append(task.due);
        }
        TextView metaTv = Ui.tv(this, meta.length() == 0 ? "无清单 · 无日期" : meta.toString(), 11, Ui.DIM);
        metaTv.setPadding(0, Ui.dp(this, 6), 0, 0);
        box.addView(metaTv);

        String bundle = getSharedPreferences("audio_agent_options", MODE_PRIVATE).getString("ctx_bundle", "");
        TextView sync = Ui.tv(this, bundle.isEmpty() ? "Personal Agent：未同步" : "Personal Agent：已同步",
                10.5f, bundle.isEmpty() ? Ui.FAINT : Ui.GREEN);
        sync.setPadding(0, Ui.dp(this, 6), 0, 0);
        box.addView(sync);

        final LinearLayout kidsBox = Ui.col(this);
        box.addView(kidsBox);

        final Runnable[] render = new Runnable[1];
        render[0] = () -> {
            kidsBox.removeAllViews();
            java.util.List<AgentDb.TodoRow> list = db.childrenOf(task.id);
            int done = 0;
            for (AgentDb.TodoRow k : list) if ("done".equals(k.status)) done++;
            TextView label = Ui.tv(this, "子任务  " + done + "/" + list.size(), 11, Ui.DIM);
            label.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 2));
            kidsBox.addView(label);
            for (final AgentDb.TodoRow k : list) {
                LinearLayout kr = Ui.row(this);
                kr.setGravity(Gravity.CENTER_VERTICAL);
                kr.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7));
                TextView kb = Ui.tv(this, "done".equals(k.status) ? "☑" : "☐", 15,
                        "done".equals(k.status) ? Ui.GREEN : Ui.MUTED);
                kb.setPadding(0, 0, Ui.dp(this, 10), 0);
                kb.setOnClickListener(v -> {
                    db.setTodoStatus(k.id, "done".equals(k.status) ? "open" : "done");
                    render[0].run();
                });
                kr.addView(kb);
                TextView kt = Ui.tv(this, k.text, 13,
                        "done".equals(k.status) ? Ui.FAINT : 0xFFD5DAE2);
                if ("done".equals(k.status)) {
                    kt.setPaintFlags(kt.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
                }
                kr.addView(kt, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                kidsBox.addView(kr);
            }
            kidsBox.addView(addSubRow(task, db, render[0]));
        };
        render[0].run();
        return box;
    }

    /** 与弹窗同款的「＋ 添加子任务」，就地输入。 */
    private View addSubRow(final AgentDb.TodoRow parent, final AgentDb db, final Runnable onChanged) {
        final LinearLayout holder = Ui.col(this);
        final TextView add = Ui.tv(this, "＋ 添加子任务", 12, 0xFF9FC0F5);
        add.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 4));
        holder.addView(add);
        add.setOnClickListener(v -> {
            holder.removeAllViews();
            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(Ui.round(this, 10, 0xFF141821, Ui.STROKE));
            row.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 6), 0);
            final EditText in = new EditText(this);
            in.setHint("这一步要做什么？");
            in.setHintTextColor(Ui.DIM);
            in.setTextColor(Ui.TEXT);
            in.setTextSize(13);
            in.setSingleLine(true);
            in.setBackground(null);
            in.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
            row.addView(in, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView ok = Ui.tv(this, "添加", 12, 0xFF0B0D10);
            ok.setGravity(Gravity.CENTER);
            ok.setBackground(Ui.round(this, 9, Ui.ACCENT));
            ok.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
            row.addView(ok);
            holder.addView(row);
            in.requestFocus();
            in.postDelayed(() -> {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(in, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }, 80);
            Runnable apply = () -> {
                String t = in.getText().toString().trim();
                if (!t.isEmpty()) {
                    db.addTodo(t, parent.project, "", parent.id, "open");
                    db.setTodoStatus(parent.id, "open");
                }
                onChanged.run();
            };
            ok.setOnClickListener(v2 -> apply.run());
            in.setOnEditorActionListener((v2, a, e) -> {
                apply.run();
                return true;
            });
        });
        return holder;
    }

    /** 把面板里聊过的内容带进这个页面。 */
    /** 打开收藏对话：显示资料卡片 + 已有对话；没有对话就让 Agent 先开口。 */
    private void loadLinkHistory() {
        loadLinkMeta();
        java.util.List<String[]> msgs = AgentDb.get(this).messagesFor("link_" + linkId);
        if (msgs.isEmpty()) {
            askAgentOpen();
        } else {
            for (String[] m : msgs) addBubble("user".equals(m[0]), m[1]);
            scrollDown();
        }
    }

    private void loadLinkMeta() {
        try {
            for (org.json.JSONObject o : AgentDb.get(this).savedLinks(200)) {
                if (!linkId.equals(o.optString("id"))) continue;
                linkMeta = o;
                break;
            }
        } catch (Exception ignored) {
        }
        if (linkMeta == null) return;
        LinearLayout card = Ui.col(this);
        card.setBackground(Ui.round(this, 16, 0xFF151A22, 0xFF232A35));
        card.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        LinearLayout top = Ui.row(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView badge = Ui.tv(this, linkMeta.optString("host", "链"), 9.5f, 0xFF0B0D10);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(Ui.round(this, 8, 0xFF4FC3F7));
        LinearLayout.LayoutParams blp = Ui.lp(Ui.dp(this, 40), Ui.dp(this, 18));
        blp.setMarginEnd(Ui.dp(this, 8));
        top.addView(badge, blp);
        top.addView(Ui.tv(this, linkMeta.optString("tags", ""), 10, Ui.DIM),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView open = Ui.tv(this, "看原文", 10.5f, 0xFF9FC0F5);
        open.setOnClickListener(v -> openLink());
        top.addView(open);
        card.addView(top);
        TextView title = Ui.tv(this, linkMeta.optString("summary", ""), 12.5f, 0xFFDFE3EA);
        title.setPadding(0, Ui.dp(this, 6), 0, 0);
        card.addView(title);
        thread.addView(card, threadLp());
    }

    private LinearLayout.LayoutParams threadLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, Ui.dp(this, 4), 0, Ui.dp(this, 10));
        return lp;
    }

    private void openLink() {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("https?://\\S+")
                    .matcher(linkMeta.optString("text", ""));
            if (!m.find()) return;
            startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(m.group())));
        } catch (Exception ignored) {
        }
    }

    /** 让 Agent 先说一句：这条讲了什么、为什么值得看。 */
    private void askAgentOpen() {
        runOnUiThread(() -> addAgentBubble("正在读这条资料…"));
        new Thread(() -> {
            try {
                String q = "用两句话告诉我这条资料讲了什么，再问我一个能帮我提炼它的问题。";
                String reply = askMac(linkId, q);
                runOnUiThread(() -> {
                    addAgentBubble(reply);
                    AgentDb.get(this).addMessage("link_" + linkId, "agent", reply);
                });
            } catch (Exception e) {
                runOnUiThread(() -> addAgentBubble(
                        "读不到原文（可能还没抓取）。想说点什么？我可以先记下来。"));
            }
        }, "link-open").start();
    }

    private String askMac(String noteId, String question) throws Exception {
        TaskHub.askAdd(this, noteId, question);
        for (int i = 0; i < 60; i++) {
            Thread.sleep(2000);
            org.json.JSONArray jobs = TaskHub.askList(this, noteId);
            if (jobs == null || jobs.length() == 0) continue;
            org.json.JSONObject top = jobs.getJSONObject(0);
            if ("done".equals(top.optString("status"))) {
                return top.optString("answer", "（没有答案）");
            }
        }
        return "Mac 暂时没回，稍后再试。";
    }

    private org.json.JSONObject linkMeta;

    private void loadTaskHistory() {
        java.util.List<String[]> msgs = AgentDb.get(this).messagesFor("task_" + taskId);
        for (String[] m : msgs) {
            addBubble("user".equals(m[0]), m[1]);
        }
        scrollDown();
    }

    private void addBubble(boolean me, String text) {
        TextView t = Ui.tv(this, "", 13, me ? 0xFFEAF0F8 : 0xFFD5DAE2);
        t.setLineSpacing(Ui.dp(this, 2), 1.35f);
        t.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11));
        t.setBackground(Ui.round(this, 14, me ? 0xFF24344C : 0xFF141821));
        LinearLayout holder = Ui.col(this);
        holder.setGravity(me ? Gravity.END : Gravity.START);
        holder.addView(t);
        Fold.attach(t, RichText.of(text, me ? 0xFFEAF0F8 : 0xFFD5DAE2, this::openMath),
                6, holder, 0xFF9FC0F5);
        t.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        t.setHighlightColor(0x00000000);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.setMargins(me ? Ui.dp(this, 40) : 0, Ui.dp(this, 6), me ? 0 : Ui.dp(this, 40), 0);
        t.setOnLongClickListener(v -> {
            setQuote(text);
            return true;
        });
        thread.addView(holder, lp);
    }

    /** 点气泡里的公式 → KaTeX 真排版。 */
    private void openMath(String tex) {
        MathSheet.show(this, tex);
    }

    /** 主题对话（目前只有投资）：带行情和持仓上下文。 */
    private void doTopicChat(String req) {
        busy = true;
        sendBtn.setAlpha(0.45f);
        addAgentHeader();
        LiveStatus think = Ui.live(this, "思考中…");
        thread.addView(think);
        scrollDown();

        new Thread(() -> {
            LlmClient.tagFeature = "invest";
            String ctx = "";
            try {
                org.json.JSONObject m = TaskHub.fetchMarket(this);
                org.json.JSONObject h = TaskHub.fetchHoldings(this);
                org.json.JSONObject w = TaskHub.fetchWatchlist(this);
                String ht = h.optString("text", "");
                ctx = "行情：" + m.optString("text", "")
                        + "\n持仓：" + ht
                        + "\n自选：" + w.optString("text", "");
                // 预计算组合指标，避免模型自己算错
                try {
                    org.json.JSONObject mk = new org.json.JSONObject(m.optString("text", "{}"));
                    org.json.JSONObject hd = new org.json.JSONObject(ht.isEmpty() ? "{}" : ht);
                    Portfolio pf = Portfolio.compute(mk, hd);
                    if (pf.total > 0) {
                        StringBuilder sb = new StringBuilder("\n【已算好的组合指标】\n");
                        sb.append(String.format(java.util.Locale.CHINA,
                                "总市值 %.0f，投入 %.0f，累计盈亏 %+.0f (%+.1f%%)，今日 %+.0f (%+.2f%%)",
                                pf.total, pf.cost, pf.pnl,
                                pf.cost > 0 ? pf.pnl / pf.cost * 100 : 0,
                                pf.todayPnl, pf.todayPct));
                        for (Portfolio.Series sr : pf.series) {
                            if (sr.current <= 0) continue;
                            sb.append(String.format(java.util.Locale.CHINA,
                                    "\n- %s：市值 %.0f（占比 %.0f%%），投入 %.0f，累计 %+.1f%%",
                                    sr.name, sr.current, sr.current / pf.total * 100,
                                    sr.invested,
                                    sr.invested > 0 ? (sr.current - sr.invested) / sr.invested * 100 : 0));
                        }
                        ctx += sb.toString();
                    }
                } catch (Exception ignored) {
                }
            } catch (Exception ignored) {
            }
            String skill = "";
            try {
                skill = TaskHub.fetchSkill(this).optString("text", "");
            } catch (Exception ignored) {
            }
            String sys = "你是用户的私人投资顾问，只做二级市场（美股/港股/纳指相关）。"
                    + "你可以直接修改用户的看板：加/删自选、改持仓、加/删虚拟持仓。"
                    + "输出 json：{\"reply\":\"回答\",\"actions\":[动作数组，没有就空数组]}。"
                    + "动作类型（type）："
                    + "watch_add{symbol,name} 加自选；watch_remove{symbol} 删自选；"
                    + "holding_set{symbol,name,shares,cost,currency} 新增或改持仓；holding_remove{symbol}；"
                    + "virtual_set{symbol,name,shares,cost,currency} 假设买入；virtual_remove{symbol}；"
                    + "review_write{text} 重写看板上的「最近复盘」（极简：一行结论+三条数据+一句触发）；"
                    + "strategy_set{text} 重写看板上的「投资策略」（加仓/减仓条件）；"
                    + "tag_set{note_id,tags} 给收藏改标签（自媒体/APP/AI Agent/个人知识）；"
                    + "advice_set{text} 写一句话投资建议（≤30 字，会显示在看板卡片上）。"
                    + "currency 用 USD 或 HKD（港股/基金用 HKD）。"
                    + "只有当用户明确要求增删改时才输出 actions，其它情况给空数组。"
                    + "风格：先说结论，再给 2-3 条依据，最后给一句可执行建议和触发条件。"
                    + "严格要求：不编造数据；数据里没有的就说不知道；不承诺收益；不报具体买卖点位。"
                    + "输出 json：{\"reply\":\"你的回答（中文，200 字内，可用 markdown）\"}";
            String user = (skill.isEmpty() ? "" : skill + "\n\n----\n\n")
                    + "我的投资上下文：\n" + ctx + "\n\n用户问：\n" + req;
            String out = null, err = null;
            try {
                out = LlmClient.chatJson(LlmConfig.baseUrl(this), LlmConfig.apiKey(this),
                        LlmConfig.model(this), sys, user);
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String raw = out, e2 = err;
            runOnUiThread(() -> {
                busy = false;
                sendBtn.setAlpha(1f);
                thread.removeView(think);
                if (e2 != null) {
                    addError("失败：" + e2);
                    return;
                }
                String reply = raw == null ? "" : raw.trim();
                try {
                    int a = reply.indexOf('{'), b = reply.lastIndexOf('}');
                    if (a >= 0 && b > a) reply = reply.substring(a, b + 1);
                    reply = new org.json.JSONObject(reply).optString("reply", reply);
                } catch (Exception ignored) {
                }
                if (!reply.isEmpty()) {
                    AgentDb.get(this).addMessage("topic_" + topic, "agent", reply);
                    addAgentBubble(reply);
                }
                applyActions(raw);
            });
        }, "topic-chat").start();
    }

    /** 对话里记的饮食/饮水，追加到账本。 */
    private void applyLedger(String raw) {
        if (raw == null) return;
        org.json.JSONArray arr;
        try {
            String t = raw.trim();
            int a = t.indexOf('{'), b = t.lastIndexOf('}');
            if (a >= 0 && b > a) t = t.substring(a, b + 1);
            arr = new org.json.JSONObject(t).optJSONArray("ledger");
        } catch (Exception e) {
            return;
        }
        if (arr == null || arr.length() == 0) return;
        java.util.List<AgentDb.LedgerEvent> events = new java.util.ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String type = o.optString("type", "");
            double value = o.optDouble("value", Double.NaN);
            if (type.isEmpty() || Double.isNaN(value)) continue;
            AgentDb.LedgerEvent e = new AgentDb.LedgerEvent();
            e.type = type;
            e.value = value;
            e.unit = o.optString("unit", "");
            e.label = o.optString("label", "");
            e.estimated = o.optBoolean("estimated", true);
            e.ts = now;
            org.json.JSONArray items = o.optJSONArray("items");
            if (items != null) {
                for (int k = 0; k < items.length(); k++) {
                    org.json.JSONObject it = items.optJSONObject(k);
                    if (it == null) continue;
                    double[] mac = FoodDb.macros(it.optString("food", ""), it.optDouble("gram", 0));
                    if (mac == null) continue;
                    e.protein += mac[0];
                    e.carb += mac[1];
                    e.fat += mac[2];
                }
            }
            if ("calorie_in".equals(type) && e.protein + e.carb + e.fat <= 0) {
                double[] mac = FoodDb.guessMacros(e.label, value);
                if (mac != null) {
                    e.protein = mac[0];
                    e.carb = mac[1];
                    e.fat = mac[2];
                }
            }
            events.add(e);
        }
        if (events.isEmpty()) return;
        String key = chatKey();
        if (key == null) key = "chat";
        AgentDb.get(this).addLedgerEvents(key, events);
    }

    /** 执行 Agent 返回的看板修改动作。 */
    private void applyActions(String raw) {
        if (raw == null) return;
        org.json.JSONArray acts;
        try {
            String t = raw.trim();
            int a = t.indexOf('{'), b = t.lastIndexOf('}');
            if (a >= 0 && b > a) t = t.substring(a, b + 1);
            acts = new org.json.JSONObject(t).optJSONArray("actions");
        } catch (Exception e) {
            return;
        }
        if (acts == null || acts.length() == 0) return;
        new Thread(() -> {
            int done = 0;
            for (int i = 0; i < acts.length(); i++) {
                org.json.JSONObject act = acts.optJSONObject(i);
                if (act == null) continue;
                try {
                    if (applyOne(act)) done++;
                } catch (Exception ignored) {
                }
            }
            try {
                // 先让 VPS 重抓行情（否则 html 里还是旧的自选），等它写完再刷新视图
                TaskHub.refreshMarket(this);
                Thread.sleep(9000);
                MarketView.refresh(this);
            } catch (Exception ignored) {
            }
            final int n = done;
            runOnUiThread(() -> {
                if (n > 0) {
                    Notify.show(this, "已更新看板 " + n + " 项");
                }
            });
        }, "board-actions").start();
    }

    private boolean applyOne(org.json.JSONObject act) throws Exception {
        String type = act.optString("type", "");
        String sym = act.optString("symbol", "").toUpperCase();

        // 复盘 / 策略这类纯文本动作，不需要 symbol
        if ("review_write".equals(type)) {
            TaskHub.pushReview(this, act.optString("text", ""));
            return true;
        }
        if ("tag_set".equals(type)) {
            AgentDb.get(this).setNoteTags(act.optString("note_id", ""), act.optString("tags", ""));
            return true;
        }
        if ("advice_set".equals(type)) {
            TaskHub.pushAdvice(this, act.optString("text", ""));
            return true;
        }
        if ("strategy_set".equals(type)) {
            TaskHub.pushStrategy(this, act.optString("text", ""));
            return true;
        }
        if (sym.isEmpty()) return false;

        if (type.startsWith("watch_")) {
            org.json.JSONArray arr = loadArray(TaskHub.fetchWatchlist(this));
            if ("watch_add".equals(type)) {
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o != null && sym.equalsIgnoreCase(o.optString("symbol"))) return false;
                }
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("symbol", sym);
                o.put("name", act.optString("name", sym));
                arr.put(o);
            } else {
                org.json.JSONArray keep = new org.json.JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o != null && !sym.equalsIgnoreCase(o.optString("symbol"))) keep.put(o);
                }
                arr = keep;
            }
            TaskHub.pushWatchlist(this, arr.toString());
            return true;
        }

        if (type.startsWith("holding_")) {
            org.json.JSONObject doc = new org.json.JSONObject(TaskHub.fetchHoldings(this).optString("text", "{}"));
            org.json.JSONArray arr = doc.optJSONArray("items");
            if (arr == null) arr = new org.json.JSONArray();
            org.json.JSONArray out = new org.json.JSONArray();
            boolean existed = false;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (sym.equalsIgnoreCase(o.optString("symbol"))) {
                    existed = true;
                    if ("holding_remove".equals(type)) continue;
                    o.put("shares", act.optString("shares", o.optString("shares")));
                    o.put("cost", act.optString("cost", o.optString("cost")));
                    if (act.has("currency")) o.put("currency", act.optString("currency"));
                }
                out.put(o);
            }
            if ("holding_set".equals(type) && !existed) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("symbol", sym);
                o.put("name", act.optString("name", sym));
                o.put("shares", act.optString("shares", "0"));
                o.put("cost", act.optString("cost", "0"));
                o.put("currency", act.optString("currency", "USD"));
                out.put(o);
            }
            doc.put("items", out);
            TaskHub.pushHoldings(this, doc.toString());
            return true;
        }

        if (type.startsWith("virtual_")) {
            org.json.JSONObject doc = new org.json.JSONObject(TaskHub.fetchVirtual(this).optString("text", "{}"));
            org.json.JSONArray arr = doc.optJSONArray("items");
            if (arr == null) arr = new org.json.JSONArray();
            org.json.JSONArray out = new org.json.JSONArray();
            boolean existed = false;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (sym.equalsIgnoreCase(o.optString("symbol"))) {
                    existed = true;
                    if ("virtual_remove".equals(type)) continue;
                    o.put("shares", act.optString("shares", o.optString("shares")));
                    o.put("cost", act.optString("cost", o.optString("cost")));
                }
                out.put(o);
            }
            if ("virtual_set".equals(type) && !existed) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("symbol", sym);
                o.put("name", act.optString("name", sym));
                o.put("shares", act.optString("shares", "0"));
                o.put("cost", act.optString("cost", "0"));
                o.put("currency", act.optString("currency", "USD"));
                out.put(o);
            }
            doc.put("items", out);
            TaskHub.pushVirtual(this, doc.toString());
            return true;
        }
        return false;
    }

    private org.json.JSONArray loadArray(org.json.JSONObject r) throws Exception {
        String text = r.optString("text", "");
        return text.isEmpty() ? new org.json.JSONArray() : new org.json.JSONArray(text);
    }

    /** 和 Agent 一起推进任务：苏格拉底式提问 + 需要时给出子任务拆分。 */
    private void doTaskChat(String req) {
        busy = true;
        sendBtn.setAlpha(0.45f);
        addAgentHeader();
        LiveStatus think = Ui.live(this, "思考中…");
        thread.addView(think);
        scrollDown();

        new Thread(() -> {
            LlmClient.tagFeature = "socratic";
            LlmClient.tagProject = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                    .getString("ctxmeta_" + taskId, "").replace("匹配 ", "").trim();
            String sys = "你是用户的私人教练，用苏格拉底式提问帮他推进任务。"
                    + "规则：一次只问一个最关键的问题；先复述你理解的现状和进度；不要长篇大论；不要替他做决定。"
                    + "输出 json：{"
                    + "\"reply\":\"给用户的话（1-3 句，通常是复述进度 + 一个提问）\","
                    + "\"progress\":\"一句话概括当前进度\","
                    + "\"subtasks\":[\"当用户明确要你拆解时才给，3-6 条，动词开头，每条≤20字；否则空数组\"],"
                    + "\"actions\":[看板动作，没有就空数组],"
                    + "\"ledger\":[{\"type\":\"calorie_in|water\",\"value\":数字,"
                    + "\"unit\":\"kcal|ml\",\"label\":\"食物或水\",\"items\":[{\"food\":\"食材\",\"gram\":克}]}]"
                    + "}。"
                    + "actions 可选类型：watch_add{symbol,name}、watch_remove{symbol}、"
                    + "holding_set{symbol,name,shares,cost,currency}、holding_remove{symbol}、"
                    + "virtual_set{symbol,name,shares,cost,currency}、virtual_remove{symbol}。"
                    + "用户要求加/删自选、改持仓、加假设仓位时用它，其它情况空数组。";
            String brief = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                    .getString("ctx_" + taskId, "");
            String user = "任务：" + taskText
                    + "\n\n已有子任务：\n" + (taskStructure.isEmpty() ? "（无）" : taskStructure)
                    + (brief.isEmpty() ? "" : "\n\nMac 侧上下文简报（来自项目文档与历史会话）：\n" + brief)
                    + "\n\n用户说：\n" + req;
            String out = null, err = null;
            try {
                out = LlmClient.chatJson(LlmConfig.baseUrl(this), LlmConfig.apiKey(this),
                        LlmConfig.model(this), sys, user);
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String raw = out, e2 = err;
            runOnUiThread(() -> {
                busy = false;
                sendBtn.setAlpha(1f);
                thread.removeView(think);
                if (e2 != null) {
                    addError("失败：" + e2);
                    return;
                }
                String reply = "", progress = "";
                org.json.JSONArray subs = null;
                try {
                    String t = raw == null ? "" : raw.trim();
                    int a = t.indexOf('{'), b = t.lastIndexOf('}');
                    if (a >= 0 && b > a) t = t.substring(a, b + 1);
                    org.json.JSONObject o = new org.json.JSONObject(t);
                    reply = o.optString("reply", "");
                    progress = o.optString("progress", "");
                    subs = o.optJSONArray("subtasks");
                } catch (Exception ex) {
                    reply = raw == null ? "" : raw;
                }
                if (!progress.isEmpty()) hint("进度：" + progress);
                applyActions(raw);
                applyLedger(raw);
                if (!reply.isEmpty()) {
                    AgentDb.get(this).addMessage("task_" + taskId, "agent", reply);
                    addAgentBubble(reply);
                }
                if (subs != null && subs.length() > 0) {
                    final java.util.List<String> list = new java.util.ArrayList<>();
                    for (int i = 0; i < subs.length(); i++) {
                        String s2 = subs.optString(i, "").trim();
                        if (!s2.isEmpty()) list.add(s2);
                    }
                    if (!list.isEmpty()) {
                        TextView apply = Ui.tv(this, "＋ 添加这 " + list.size() + " 个子任务", 12, 0xFF0B0D10);
                        apply.setGravity(android.view.Gravity.CENTER);
                        apply.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
                        apply.setBackground(Ui.round(this, 12, 0xFF9FC0F5));
                        apply.setOnClickListener(v -> {
                            for (String s2 : list) AgentDb.get(this).addTodo(s2, "", "", taskId, "open");
                            adjustTaskStatus();
                            hint("已添加 " + list.size() + " 个子任务");
                            apply.setVisibility(View.GONE);
                        });
                        LinearLayout wrap = Ui.col(this);
                        LinearLayout.LayoutParams lp = Ui.matchWrap();
                        lp.setMargins(0, Ui.dp(this, 8), 0, 0);
                        wrap.addView(apply, lp);
                        thread.addView(wrap);
                        scrollDown();
                    }
                }
            });
        }, "task-chat").start();
    }

    /** 任务有子任务后，父任务回到"待办"。 */
    private void adjustTaskStatus() {
        AgentDb db = AgentDb.get(this);
        java.util.List<AgentDb.TodoRow> kids = db.childrenOf(taskId);
        boolean allDone = !kids.isEmpty();
        for (AgentDb.TodoRow k : kids) if (!"done".equals(k.status)) allDone = false;
        db.setTodoStatus(taskId, allDone ? "done" : "open");
    }

    private void addAgentBubble(String text) {
        TextView t = Ui.tv(this, "", 12.5f, 0xFFDCE3EE);
        t.setLineSpacing(Ui.dp(this, 2), 1.4f);
        t.setPadding(Ui.dp(this, 13), Ui.dp(this, 11), Ui.dp(this, 13), Ui.dp(this, 11));
        t.setBackground(Ui.round(this, 14, Ui.CARD, 0xFF20262F));
        LinearLayout wrap = Ui.row(this);
        wrap.setPadding(0, Ui.dp(this, 8), 0, 0);
        LinearLayout box = Ui.col(this);
        box.addView(t, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Fold.attach(t, RichText.of(text, 0xFFDCE3EE, this::openMath),
                6, box, 0xFF9FC0F5);
        t.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        t.setHighlightColor(0x00000000);
        wrap.addView(box, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        t.setOnLongClickListener(v -> {
            setQuote(text);
            return true;
        });
        thread.addView(wrap);
        scrollDown();
    }

    private void startGeneration(String req) {
        busy = true;
        sendBtn.setAlpha(0.45f);
        addAgentHeader();
        thinkBox = startThinkBox();
        startedAt = SystemClock.uptimeMillis();
        stream.setLength(0);

        final String prev = lastHtml;
        final boolean thinkNow = think;
        new Thread(() -> {
            ViewGenerator.Progress progress = new ViewGenerator.Progress() {
                @Override
                public void onAttempt(int attempt, int total) {
                    if (attempt > 1) {
                        appendThink("\n\n———— 第 " + attempt + "/" + total + " 次尝试（上一版被截断，要求更精简）————\n");
                    }
                }

                @Override
                public void onDelta(String text, boolean reasoning) {
                    appendThink(text);
                }
            };
            try {
                ViewGenerator.Result r = ViewGenerator.generate(
                        ChatActivity.this, req, prev, thinkNow, progress);
                runOnUiThread(() -> onGenerated(r));
            } catch (Exception e) {
                runOnUiThread(() -> onFailed(e.getMessage()));
            }
        }, "view-gen").start();
    }

    private void appendThink(String text) {
        synchronized (stream) {
            stream.append(text);
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastFlush < 100) return;
        lastFlush = now;
        runOnUiThread(this::flushThink);
    }

    private void flushThink() {
        if (thinkBox == null || isFinishing()) return;
        String s;
        synchronized (stream) {
            s = stream.toString();
        }
        String tail = s.length() > 900 ? s.substring(s.length() - 900) : s;
        thinkBox.setText("◇ 思考中 · " + s.length() + " 字符\n" + tail);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private void onGenerated(ViewGenerator.Result r) {
        busy = false;
        sendBtn.setAlpha(1f);
        long sec = Math.max(1, (SystemClock.uptimeMillis() - startedAt) / 1000);
        collapseThink(sec);

        try {
            String id = ViewStore.newId(this, "gen");
            ViewStore.writeView(this, id, r.title, r.html);
            lastId = id;
        } catch (Exception e) {
            addError("保存失败：" + e.getMessage());
        }
        lastHtml = r.html;
        lastTitle = r.title;
        addResultCard(r.title, r.html.length(), false);
        if (r.warning != null) addError("⚠︎ " + r.warning);
        hint("不满意就继续说，比如「柱子换成绿色，加一条目标线」");
    }

    private void onFailed(String msg) {
        busy = false;
        sendBtn.setAlpha(1f);
        collapseThink(0);
        addError("生成失败：" + (msg == null ? "未知错误" : msg)
                + (lastHtml == null ? "" : "\n再说一次就会基于上一版改。"));
        hint("可以直接重说一次");
    }

    // ---------------- 消息块 ----------------

    private void addUserBubble(String text) {
        LinearLayout wrap = Ui.row(this);
        wrap.setGravity(Gravity.END);
        wrap.setPadding(0, Ui.dp(this, 10), 0, 0);
        TextView b = Ui.tv(this, text, 13, 0xFFDFE7F2);
        b.setBackground(Ui.round(this, 16, 0xFF1C2839, 0xFF26364E));
        b.setPadding(Ui.dp(this, 13), Ui.dp(this, 11), Ui.dp(this, 13), Ui.dp(this, 11));
        b.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.84));
        b.setOnLongClickListener(v -> {
            setQuote(text);
            return true;
        });
        wrap.addView(b);
        thread.addView(wrap);
        scrollDown();
    }

    private void addAgentHeader() {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 8));
        TextView av = Ui.tv(this, "✦", 9, Ui.PURPLE);
        av.setGravity(Gravity.CENTER);
        av.setBackground(Ui.round(this, 7, Ui.PURPLE_BG));
        row.addView(av, Ui.lp(Ui.dp(this, 20), Ui.dp(this, 20)));
        TextView name = Ui.tv(this, "管家", 11, Ui.MUTED);
        name.setPadding(Ui.dp(this, 8), 0, 0, 0);
        row.addView(name);
        LinearLayout sp = Ui.row(this);
        row.addView(sp, Ui.lp(0, 1, 1f));
        row.addView(Ui.tv(this, Ui.when(System.currentTimeMillis()), 10, Ui.FAINT));
        thread.addView(row);
    }

    private TextView startThinkBox() {
        TextView t = Ui.mono(this, "◇ 准备中…", 10, Ui.MUTED);
        t.setBackground(Ui.round(this, 11, Ui.CARD2, 0xFF1C222C));
        t.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9));
        t.setMaxLines(THINK_LINES);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        thread.addView(t, Ui.matchWrap());
        scrollDown();
        return t;
    }

    private void collapseThink(long sec) {
        if (thinkBox == null) return;
        String s;
        synchronized (stream) {
            s = stream.toString();
        }
        final String full = s;
        String head = "▸ THINKING · " + (s.length() / 1000.0 > 1
                ? String.format("%.1fk", s.length() / 1000.0) : s.length() + "") + " 字符"
                + (sec > 0 ? " · " + sec + " s" : "");
        thinkBox.setText(head);
        thinkBox.setMaxLines(1);
        thinkBox.setOnClickListener(v -> {
            boolean expanded = thinkBox.getMaxLines() > 1;
            if (expanded) {
                thinkBox.setMaxLines(THINK_LINES);
                thinkBox.setEllipsize(android.text.TextUtils.TruncateAt.END);
                thinkBox.setText(full.length() > 900
                        ? "…\n" + full.substring(full.length() - 900) : full);
            } else {
                thinkBox.setMaxLines(1);
                thinkBox.setText(head);
            }
        });
    }

    private void addResultCard(String title, int chars, boolean existing) {
        LinearLayout card = Ui.col(this);
        card.setBackground(Ui.round(this, 16, Ui.CARD, 0xFF20262F));
        card.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));

        LinearLayout head = Ui.row(this);
        TextView t = Ui.tv(this, title, 13, Ui.TEXT);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        head.addView(t, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(Ui.tv(this, String.format("%.1f KB · %s", chars / 1024.0,
                existing ? "已存在" : "已保存"), 10, Ui.DIM));
        card.addView(head);

        View rule = new View(this);
        rule.setBackground(Ui.round(this, 2, Ui.ACCENT));
        LinearLayout.LayoutParams rp = Ui.lp(Ui.dp(this, 26), Ui.dp(this, 3));
        rp.setMargins(0, Ui.dp(this, 10), 0, Ui.dp(this, 12));
        card.addView(rule, rp);

        LinearLayout row = Ui.row(this);
        TextView open = Ui.tv(this, "打开看板", 12, 0xFF0E1014);
        open.setGravity(Gravity.CENTER);
        open.setBackground(Ui.round(this, 10, 0xFFF2F3F5));
        open.setOnClickListener(v -> {
            if (lastId != null) {
                startActivity(new Intent(this, ViewHostActivity.class)
                        .putExtra(ViewHostActivity.EXTRA_VIEW, lastId));
            }
        });
        row.addView(open, Ui.lp(0, Ui.dp(this, 36), 1f));

        TextView again = Ui.tv(this, "再改一版", 12, 0xFF9AA3B2);
        again.setGravity(Gravity.CENTER);
        again.setBackground(Ui.round(this, 10, Ui.CARD2, 0xFF2A313D));
        again.setOnClickListener(v -> {
            hint("继续说，比如「柱子换成绿色」");
            input.requestFocus();
            showKeyboard();
        });
        LinearLayout.LayoutParams ap = Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36));
        ap.setMarginStart(Ui.dp(this, 8));
        again.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0);
        row.addView(again, ap);
        card.addView(row);

        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.setMargins(0, Ui.dp(this, 10), 0, 0);
        thread.addView(card, lp);
        scrollDown();
    }

    private void addError(String msg) {
        TextView t = Ui.tv(this, msg, 11.5f, Ui.DANGER);
        t.setPadding(0, Ui.dp(this, 10), 0, 0);
        t.setLineSpacing(0, 1.3f);
        thread.addView(t);
        scrollDown();
    }

    private void hint(String text) {
        TextView t = Ui.tv(this, text, 10.5f, Ui.FAINT);
        t.setPadding(0, Ui.dp(this, 10), 0, 0);
        thread.addView(t);
        scrollDown();
    }

    private void scrollDown() {
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private void showMenu() {
        String[] items = {"先思考再写：当前" + (think ? "开" : "关"), "清空对话", "关闭"};
        new android.app.AlertDialog.Builder(this)
                .setTitle("选项")
                .setItems(items, (d, w) -> {
                    if (w == 0) {
                        think = !think;
                        Notify.show(this, think ? "已开启思考" : "已关闭思考（更快）");
                    } else if (w == 1) {
                        thread.removeAllViews();
                        lastHtml = null;
                        lastTitle = null;
                        lastId = null;
                    }
                })
                .setNegativeButton(null, null)
                .show();
    }

    private void hideKeyboard() {
        try {
            InputMethodManager im = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (im != null) im.hideSoftInputFromWindow(input.getWindowToken(), 0);
        } catch (Exception ignored) {
        }
    }

    private void showKeyboard() {
        try {
            InputMethodManager im = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (im != null) im.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        } catch (Exception ignored) {
        }
    }
}
