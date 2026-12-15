package com.example.helloworld;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 管家首页（v2 设计）：今天 / 看板 / 录音 / 待办 四个 tab + 常驻输入条。
 *
 * 设计要点：
 * - 首页不摆健康指标，只报"今天发生了什么"（几段录音、几张新看板、几条待办）；
 * - 看板是横向缩略卡，点开进详情（ViewHostActivity）；
 * - 录音和生成产出混在同一条动态流里，按时间倒序；
 * - 底部一条输入框：打字或说话都从这里进（文字 → ChatActivity 生成看板）。
 */
public class HomeActivity extends Activity {
    private static final int TAB_TODAY = 0, TAB_TODOS = 1, TAB_AGENT = 2, TAB_VIEWS = 3, TAB_REC = 4;
    private static final int REQ_PERMISSIONS = 101;
    private static final int REQ_EXPORT = 303;

    private final TextView[] tabViews = new TextView[5];
    private int todosFilter = 0;   // 0=进行中 1=已完成 2=全部
    private LinearLayout content;
    private LinearLayout composer;
    private Composer homeComposer;
    private View feedSectionView;
    private boolean showAllFeed;
    private Runnable taskRefresh = () -> {};
    private boolean superShowAll;
    private LinearLayout agentPanel;
    private static final int REQ_TODO_FILE = 5001;
    private long pendingTodoId;
    private int pendingDynPage = -1;
    private int debugDynPage = -1;   // 调试：每次重建看板栈都强制停在这一块
    private LinearLayout rootView;
    private SwipeFrame swipeFrame;
    private LinearLayout todayCol;      // 今天页的纵向容器
    private ScrollView todayScroll;
    private View todoSectionView;       // 待办区块（可就地替换）
    private BoardStack dynStack;         // 上半屏：动态 To Do 看板栈
    private BoardStack railStack;        // 下半屏：静态看板栈
    private View dynamicStackView;       // 上半屏那块视图（标记完成后就地换掉）
    private LinearLayout todoRowsHost;   // 总账卡里的六行（任务增删后重填）
    /** 看板栈里每条轨道的第一块板在哪：track -> {起始下标, 板数}。 */
    private final java.util.Map<String, int[]> railBoards = new java.util.HashMap<>();
    private static String mktNow, mktToday, mktPct;
    private static double lastWaterMl;       // 上次显示的水量，避免先闪 0
    private static String mktCache;          // 行情 JSON 缓存
    private static long mktCacheAt;          // 缓存时间
    private static java.util.List<String[]> mktRows;
    private int insetTop = 0, insetBottom = 0;
    private EditText composerInput;
    private TextView sendBtn;
    private LinearLayout recOverlay;
    private TextView recTimer, recHint;
    private final java.util.List<View> recBars = new java.util.ArrayList<>();
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private long recStartMs;
    private Runnable recTicker;
    private TextView header;
    private TextView subHeader;

    // ---- Agent 页 ----
    private ScrollView agentScroll;      // 整页
    private LinearLayout agentList;      // 历史气泡（旧在上、新在下）
    private LinearLayout agentLiveBox;   // 尾部等待态
    private LiveStatus agentLive;
    /** 0 空闲 / 1 正在转录 / 2 正在整理 */
    private int agentLiveKind = 0;
    /** 已经转录出来、但还没结构化的原文（先当用户气泡显示）。 */
    private String agentLiveText = "";
    private int tab = TAB_TODAY;
    private boolean listening = false;
    private boolean recording = false;
    private String exportViewId = null;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioService.ACTION_STATUS.equals(intent.getAction())) {
                listening = intent.getBooleanExtra("listening", false);
                recording = intent.getBooleanExtra("recording", false);
                updateMic();
            } else if (TranscriptQueue.ACTION_ASR_STATUS.equals(intent.getAction())) {
                // 对话里录的音由那个对话页自己接，首页不抢
                if (intent.getBooleanExtra(TranscriptQueue.EXTRA_CHAT, false)) return;
                String status = intent.getStringExtra(TranscriptQueue.EXTRA_STATUS);
                String text = intent.getStringExtra(TranscriptQueue.EXTRA_TEXT);
                if ("queued".equals(status) || "running".equals(status)) {
                    startAgentLive(1, "");
                } else if ("transcribed".equals(status)) {
                    startAgentLive(2, text == null ? "" : text);
                } else if ("done".equals(status)) {
                    endAgentLive();
                    if (tab == TAB_AGENT) renderAgentPage();
                } else if ("failed".equals(status)) {
                    String msg = intent.getStringExtra(TranscriptQueue.EXTRA_MESSAGE);
                    final String file = intent.getStringExtra(TranscriptQueue.EXTRA_FILE);
                    endAgentLive();
                    if (tab == TAB_AGENT) renderAgentPage();
                    Notify.show(HomeActivity.this, "转录失败：" + (msg == null ? "未知原因" : msg));
                    showRetryChip(file);
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Ui.BG);
        LlmClient.init(this);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            try {
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        this::handleBack);
            } catch (Exception ignored) {
            }
        }
        refreshBundle();
        handleShareIntent(getIntent());
        syncTodos();
        new Thread(() -> AgentDb.get(this).ensureProjectParents(), "proj-parents").start();
        syncProblemsBank();
        new Thread(() -> {
            AgentDb.get(this).seedProblems();
            pushInterviewNow();
        }, "proj-seed").start();
        new Thread(() -> {
            try {
                AgentDb.get(this).backfillLinkTags();
                int n = AgentDb.get(this).backfillMacros();
                if (n > 0) EventLogger.get(this).log("DIET", "补齐营养素 " + n + " 条");
            } catch (Exception ignored) {
            }
        }, "macro-backfill").start();
        try {
            ViewStore.delete(this, ViewHostActivity.VIEW_DEMO);   // 主页就是今日概览，示例不再需要
        } catch (Exception ignored) {
        }
        new Thread(() -> {
            if (MarketView.refresh(this)) runOnUiThread(() -> {
                if (tab == TAB_TODAY || tab == TAB_VIEWS) switchTab(tab);
            });
        }, "market-view").start();

        LinearLayout root = Ui.col(this);
        rootView = root;
        root.setBackgroundColor(Ui.BG);
        root.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), 0);

        root.addView(buildTabs());
        content = Ui.col(this);
        root.addView(content, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        agentPanel = Ui.col(this);
        agentPanel.setVisibility(View.GONE);
        agentPanel.setBackground(Ui.round(this, 16, 0xFF171B22, 0xFF2A313D));
        agentPanel.setPadding(Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6));
        LinearLayout.LayoutParams alp = Ui.matchWrap();
        alp.setMargins(0, 0, 0, Ui.dp(this, 6));
        root.addView(agentPanel, alp);

        composer = buildComposer();
        root.addView(composer);

        // 左右滑动切换 tab：包一层容器，在 dispatchTouchEvent 里判断水平滑动
        SwipeFrame swipe = new SwipeFrame(this);
        swipeFrame = swipe;
        swipe.listener = new SwipeFrame.Listener() {
            @Override
            public void onDrag(float dx) {
                content.setTranslationX(dx * 0.35f);          // 跟手位移
                content.setAlpha(1f - Math.min(0.35f, Math.abs(dx) / content.getWidth()));
            }

            @Override
            public boolean onRelease(float dx) {
                float w = Math.max(1, content.getWidth());
                boolean go = Math.abs(dx) > w * 0.22f;
                int dir = dx < 0 ? 1 : -1;
                int next = tab + dir;
                if (go && next >= TAB_TODAY && next <= TAB_REC) {
                    switchTab(next);
                    // 新页面从边缘滑入并淡入
                    content.setTranslationX(-dir * w * 0.25f);
                    content.setAlpha(0.4f);
                    content.animate().translationX(0).alpha(1f).setDuration(220)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                    return true;
                }
                content.animate().translationX(0).alpha(1f).setDuration(160)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
                return false;
            }

            @Override
            public void onCancel() {
                content.animate().translationX(0).alpha(1f).setDuration(160).start();
            }
        };
        swipe.addView(root, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(swipe);
        // 左右 1/3 交给 App 的切页手势，屏蔽系统边缘返回手势（API 29+）
        swipe.post(() -> {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                try {
                    int w = swipe.getWidth(), h = swipe.getHeight();
                    java.util.List<android.graphics.Rect> rects = new java.util.ArrayList<>();
                    rects.add(new android.graphics.Rect(0, 0, w / 3, h));
                    rects.add(new android.graphics.Rect(w * 2 / 3, 0, w, h));
                    swipe.setSystemGestureExclusionRects(rects);
                } catch (Exception ignored) {
                }
            }
        });
        buildClipBar();
        // 点输入框以外的地方：收键盘、去焦点（等同于按返回键）
        swipe.anyTouch = (v, e) -> {
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN
                    && composerInput != null && composerInput.hasFocus()) {
                int[] loc = new int[2];
                composerInput.getLocationOnScreen(loc);
                float x = e.getRawX(), y = e.getRawY();
                boolean inside = x >= loc[0] && x <= loc[0] + composerInput.getWidth()
                        && y >= loc[1] && y <= loc[1] + composerInput.getHeight();
                if (!inside) {
                    composerInput.clearFocus();
                    try {
                        android.view.inputmethod.InputMethodManager imm =
                                (android.view.inputmethod.InputMethodManager)
                                        getSystemService(INPUT_METHOD_SERVICE);
                        if (imm != null) {
                            imm.hideSoftInputFromWindow(composerInput.getWindowToken(), 0);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            return false;
        };
        SystemBars.apply(this, root, false, (top, bottom) -> {
            if (top > insetTop) insetTop = top;   // 只增不减，避免瞬时 0 把顶部顶到状态栏下
            insetBottom = bottom;
            applyRootPadding();
        });

        switchTab(TAB_TODAY);
        requestNeededPermissions();
        handleDebugIntent(getIntent());
    }

    /** 处理系统分享进来的内容（公众号文章等）。 */
    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return;
        String text = ShareIngest.extractText(intent);
        EventLogger.get(this).log("SHARE", "收到分享 intent，文本长度="
                + (text == null ? 0 : text.length())
                + " mime=" + intent.getType());
        if (text == null || text.trim().isEmpty()) {
            Notify.show(this, "分享里没找到链接或文字");
            return;
        }
        Notify.show(this, "收到分享，正在抓取并归类…");
        ShareIngest.ingest(this, text, (noteId, summary, err) -> {
            if (err != null) {
                Notify.show(this, "处理失败：" + err);
                return;
            }
            Notify.show(this, "已归档");
            switchTab(TAB_TODAY);
            if (noteId != null) showNoteDetail(noteId);
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && Intent.ACTION_SEND.equals(intent.getAction())) {
            handleShareIntent(intent);
            return;
        }
        handleDebugIntent(intent);
    }

    private void handleDebugIntent(Intent intent) {
        if (intent == null) return;
                if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) return;
        if (intent.hasExtra("heat")) {          // 调试：--es heat 1 直接开今日热量详情
            openHeatSheet();
            return;
        }
        if (intent.hasExtra("back")) {          // 调试：--es back 1 走一遍返回逻辑
            handleBack();
            return;
        }
        String view = intent.getStringExtra("view");
        if (view != null && !view.isEmpty()) {
            openView(view);
            return;
        }
        String toastText = intent.getStringExtra("toast");
        if (toastText != null && !toastText.isEmpty()) {
            Notify.show(this, toastText, Notify.WARN);
            return;
        }

        String editKind = intent.getStringExtra("editKind");
        if (editKind != null) {
            String sym = intent.getStringExtra("editSymbol");
            if ("virtual".equals(editKind)) editVirtual(sym);
            else editHolding(sym);
            return;
        }

        String delView = intent.getStringExtra("delview");
        if (delView != null && !delView.isEmpty()) {
            try {
                ViewStore.delete(this, delView);
                Notify.show(this, "已删除 " + delView, Notify.OK);
                switchTab(TAB_TODAY);
            } catch (Exception e) {
                Notify.show(this, "删除失败：" + e.getMessage(), Notify.WARN);
            }
            return;
        }

        String topicSay = intent.getStringExtra("topicsay");
        if (topicSay != null && !topicSay.isEmpty()) {
            startActivity(new Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_TOPIC, "invest")
                    .putExtra(ChatActivity.EXTRA_REQUEST, topicSay));
            return;
        }

        String notechat = intent.getStringExtra("notechat");
        if (notechat != null && !notechat.isEmpty()) {
            startActivity(new Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_NOTE_ID, notechat));
            return;
        }

        String detail = intent.getStringExtra("detail");
        if (detail != null && !detail.isEmpty()) {
            final String target;
            try {
                java.util.List<org.json.JSONObject> notes = AgentDb.get(this).recentNotesJson(1);
                target = notes.isEmpty() ? null : notes.get(0).optString("id", "");
            } catch (Exception e) {
                return;
            }
            if (target != null) {
                setTurnScreenOn(true);
                setShowWhenLocked(true);
                findViewById(android.R.id.content).post(() -> showNoteDetail(target));
            }
            return;
        }

        if (intent.hasExtra("delconfirm")) {
            final String target;
            try {
                java.util.List<org.json.JSONObject> notes = AgentDb.get(this).recentNotesJson(1);
                target = notes.isEmpty() ? null : notes.get(0).optString("id", "");
            } catch (Exception e) {
                return;
            }
            if (target != null) {
                setTurnScreenOn(true);
                setShowWhenLocked(true);
                findViewById(android.R.id.content).post(() ->
                        confirm("删除这条记录？", "录音文件和转录都会删除，账本条目也会一起移除。",
                                "删除", () -> deleteNote(target)));
            }
            return;
        }

        int dynPage = intent.getIntExtra("dynpage", -1);
        if (dynPage >= 0) {
            debugDynPage = dynPage;
            pendingDynPage = dynPage;
            if (dynStack != null) {
                final BoardStack ds = dynStack;
                final int dp = dynPage;
                ds.view().post(() -> ds.showNow(dp));
            }
            return;
        }

        int railPage = intent.getIntExtra("railpage", -1);
        if (railPage >= 0 && railStack != null) {
            final BoardStack rs = railStack;
            final int rp = railPage;
            rs.view().post(() -> rs.showNow(rp));
            return;
        }

        if (intent.hasExtra("latex")) {
            debugLatex();
            return;
        }

        String mathTex = intent.getStringExtra("math");
        if (mathTex != null && !mathTex.isEmpty()) {
            openMathSheet(mathTex);
            return;
        }

        String ps = intent.getStringExtra("problemsheet");
        if (ps != null && !ps.isEmpty()) {
            openProblemSheet(ps);
            return;
        }

        // 调试：--ei agentlive 1/2 [--es livetext "..."] 直接看转录/整理的转圈
        int live = intent.getIntExtra("agentlive", -1);
        if (live >= 0) {
            if (live == 0) {
                endAgentLive();
                switchTab(TAB_AGENT);
            } else {
                String lt = intent.getStringExtra("livetext");
                startAgentLive(live, lt == null ? "" : lt);
            }
            return;
        }

        int dbgTab = intent.getIntExtra("tab", -1);
        if (dbgTab >= 0) {
            switchTab(Math.min(dbgTab, TAB_REC));
            EventLogger.get(this).log("INSET", "切到 tab " + dbgTab + "，insetTop=" + insetTop
                    + " padding=" + rootView.getPaddingTop());
            return;
        }

        long taskDetailId = intent.getLongExtra("taskdetail", 0);
        if (taskDetailId > 0) {
            for (AgentDb.TodoRow r : AgentDb.get(this).mainTasks(200)) {
                if (r.id == taskDetailId) {
                    taskDetail(r);
                    break;
                }
            }
            return;
        }

        long taskChat = intent.getLongExtra("taskchat", 0);
        if (taskChat > 0) {
            Intent ci = new Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_TASK_ID, taskChat);
            String say = intent.getStringExtra("say");
            if (say != null) ci.putExtra(ChatActivity.EXTRA_REQUEST, say);
            startActivity(ci);
            return;
        }

        if (intent.hasExtra("fixtask")) {
            AgentDb db = AgentDb.get(this);
            // 清掉重复的示例任务，只保留带子任务的那条，并把整棵树恢复成"待办"
            try {
                db.getWritableDatabase().execSQL("DELETE FROM todos WHERE _id=4");
            } catch (Exception ignored) {
            }
            long pid = 10;
            db.setTodoStatusDeep(pid, "open");
            switchTab(TAB_TODAY);
            return;
        }

        if (intent.hasExtra("demotask")) {
            AgentDb db = AgentDb.get(this);
            long pid = db.addTodo("准备面试相关材料", "工作", "2026-12-09", 0, "open");
            long k1 = db.addTodo("整理项目经历", "工作", "", pid, "done");
            db.addTodo("复习系统设计", "工作", "", pid, "open");
            db.addTodo("准备自我介绍", "工作", "", pid, "open");
            collapsedTasks.remove(pid);
            switchTab(TAB_TODAY);
            return;
        }

        String textNote = intent.getStringExtra("text");
        if (textNote != null && !textNote.isEmpty()) {
            new Thread(() -> TextNote.save(this, textNote, (id, out, err) ->
                    runOnUiThread(() -> switchTab(TAB_TODAY))), "text-note").start();
            return;
        }

        if (intent.hasExtra("agentpanel") && composerInput != null) {
            composerInput.setText("@");
            composerInput.setSelection(1);
            return;
        }

        String tabArg = intent.getStringExtra("tab");
        if (tabArg != null) {
            try {
                switchTab(Integer.parseInt(tabArg.trim()));
                return;
            } catch (Exception ignored) {
            }
        }

        String cardPage = intent.getStringExtra("cardpage");
        if (cardPage != null) {
            try {
                getSharedPreferences("ui", MODE_PRIVATE).edit()
                        .putInt("rail_page", Integer.parseInt(cardPage.trim())).apply();
                Notify.show(this, "看板切到第 " + cardPage + " 页", Notify.OK);
                switchTab(TAB_TODAY);
                return;
            } catch (Exception ignored) {
            }
        }

        if (intent.getBooleanExtra("linkdetail", false)) {
            switchTab(TAB_VIEWS);
            new android.os.Handler(getMainLooper()).postDelayed(() -> {
                new Thread(() -> {
                    try {
                        java.util.List<org.json.JSONObject> ls = AgentDb.get(this).savedLinks(1);
                        EventLogger.get(this).log("LINK", "调试：找到 " + ls.size() + " 条");
                        if (ls.isEmpty()) return;
                        final org.json.JSONObject o = ls.get(0);
                        runOnUiThread(() -> {
                            try {
                                linkDetail(o);
                            } catch (Throwable t) {
                                EventLogger.get(this).log("LINK", "调试打开失败: " + t);
                            }
                        });
                    } catch (Exception e) {
                        EventLogger.get(this).log("LINK", "调试查询失败: " + e);
                    }
                }, "dbg-detail").start();
            }, 1200);
            return;
        }

        if (intent.getBooleanExtra("clearwater", false)) {
            int n = AgentDb.get(this).clearTodayWater();
            Notify.show(this, "已清空今天的饮水 " + n + " 条", Notify.OK);
            switchTab(TAB_TODAY);
            return;
        }

        String sayMeal = intent.getStringExtra("saymeal");
        if (sayMeal != null && !sayMeal.isEmpty()) {
            new Thread(() -> TextNote.save(this, sayMeal, (id, out, err) -> runOnUiThread(() -> {
                Notify.show(this, err == null ? "已记录" : "失败：" + err,
                        err == null ? Notify.OK : Notify.WARN);
                switchTab(TAB_TODAY);
            })), "debug-meal").start();
            return;
        }

        String delTodo = intent.getStringExtra("deltodo");
        if (delTodo != null && !delTodo.isEmpty()) {
            String[] ids = delTodo.split(",");
            int n = 0;
            for (String id : ids) {
                try {
                    n += AgentDb.get(this).deleteTodoById(Long.parseLong(id.trim()));
                } catch (Exception ignored) {
                }
            }
            Notify.show(this, "已删除 " + n + " 条", Notify.OK);
            switchTab(TAB_TODAY);
            return;
        }

        String addtodo = intent.getStringExtra("addtodo");
        if (addtodo != null && !addtodo.isEmpty()) {
            AgentDb.get(this).addTodo(addtodo, "收件箱", "", 0, "open");
            syncTodosUp();
            switchTab(TAB_TODAY);
            return;
        }

        String pushtodo = intent.getStringExtra("pushtodo");
        if (pushtodo != null && !pushtodo.isEmpty()) {
            new Thread(() -> {
                try {
                    int id = TaskHub.push(this, pushtodo, "todo", null);
                    runOnUiThread(() -> Notify.show(this, "待办已推送 #" + id));
                } catch (Exception e) {
                    runOnUiThread(() -> Notify.show(this, "推送失败：" + e.getMessage()));
                }
            }).start();
            return;
        }

        if (intent.hasExtra("push")) {
            try {
                java.util.List<org.json.JSONObject> notes = AgentDb.get(this).recentNotesJson(1);
                if (!notes.isEmpty()) {
                    org.json.JSONObject n = notes.get(0);
                    final String t = n.optString("text", "");
                    new Thread(() -> {
                        try {
                            int id = TaskHub.push(this, t, "voice-note",
                                    new org.json.JSONObject().put("note_id", n.optString("id", "")));
                            runOnUiThread(() -> Notify.show(this, "已发到中转站 #" + id));
                        } catch (Exception e) {
                            runOnUiThread(() -> Notify.show(this, "发送失败：" + e.getMessage()));
                        }
                    }).start();
                }
            } catch (Exception ignored) {
            }
            return;
        }

        String followup = intent.getStringExtra("followup");
        if (followup != null && !followup.isEmpty()) {
            final String target;
            try {
                java.util.List<org.json.JSONObject> notes = AgentDb.get(this).recentNotesJson(1);
                target = notes.isEmpty() ? null : notes.get(0).optString("id", "");
            } catch (Exception e) {
                return;
            }
            if (target != null) {
                setTurnScreenOn(true);
                setShowWhenLocked(true);
                String say = intent.getStringExtra("say");
                startActivity(new Intent(this, ChatActivity.class)
                        .putExtra(ChatActivity.EXTRA_NOTE_ID, target)
                        .putExtra(ChatActivity.EXTRA_REQUEST, say == null ? "" : say));
            }
            return;
        }

        String gen = intent.getStringExtra("gen");
        if (gen != null && !gen.isEmpty()) {
            setTurnScreenOn(true);
            setShowWhenLocked(true);
            startActivity(new Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_REQUEST, gen)
                    .putExtra(ChatActivity.EXTRA_AUTOSAVE, intent.hasExtra("autosave"))
                    .putExtra(ChatActivity.EXTRA_NOTHINK, intent.hasExtra("nothink")));
        }
    }

    // ---------------- 顶栏 / tab / 输入条 ----------------

    private View buildTabs() {
        // 顶部 tab 行右侧再加一个「剪贴板」入口（写在 return 前会乱，这里用挂载方式）
        View tabsRow = buildTabsInner();
        return tabsRow;
    }

    private View buildTabsInner() {
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 10));
        String[] names = {"今天", "待办", "Agent", "收藏", "录音"};
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            TextView t = Ui.tab(this, names[i], i == tab);
            t.setOnClickListener(v -> switchTab(idx));
            LinearLayout.LayoutParams p = Ui.lp(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.setMarginEnd(Ui.dp(this, 4));
            row.addView(t, p);
            tabViews[i] = t;
        }
        row.addView(new View(this), Ui.lp(0, 1, 1f));
        TextView gear = Ui.tv(this, "⚙", 17, Ui.MUTED);
        gear.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 6), Ui.dp(this, 6));
        gear.setOnClickListener(v -> startActivity(new Intent(this, MainActivity.class)));
        row.addView(gear);
        return row;
    }

    private LinearLayout buildComposer() {
        Composer c = new Composer(this, "长按进行对话，或 @Agent 派个活", new Composer.Host() {
            @Override
            public void onSubmit(String text) {
                submitComposer(text);
            }

            @Override
            public void onSubmitImage(String text, Uri imageUri) {
                submitImageComposer(text, imageUri);
            }

            @Override
            public void onRecordStart() {
                startServiceSafely(new Intent(HomeActivity.this, AudioService.class)
                        .setAction(AudioService.ACTION_START_RECORDING));
            }

            @Override
            public void onRecordStop(boolean send) {
                startServiceSafely(new Intent(HomeActivity.this, AudioService.class)
                        .setAction(send ? AudioService.ACTION_STOP_RECORDING : AudioService.ACTION_DISCARD));
                if (send) startAgentLive(1, "");   // 一松手就切到 Agent 并转圈
            }
        });
        homeComposer = c;
        composerInput = c.input;
        sendBtn = c.sendBtn;

        // 输入 @ 就地展开 agent 列表
        c.input.addTextChangedListener(new android.text.TextWatcher() {
            boolean picking = false;

            @Override public void beforeTextChanged(CharSequence s, int a, int b, int d) {}
            @Override public void afterTextChanged(android.text.Editable s) {}

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int d) {
                if (!s.toString().startsWith("@")) hideAgentPanel();
                if (!s.toString().equals("@") || picking) return;
                picking = true;
                showAgentPanel(c.input, () -> picking = false);
            }
        });
        return c.bar;
    }

    /** 首页提交：@agent 派活；带链接的走文章抓取；否则记成文字笔记。 */
    private void submitComposer(String text) {
        if (text.isEmpty()) return;
        // 待办页：直接新建一条待办并自动上看板
        if (tab == TAB_TODOS && !text.startsWith("@")) {
            AgentDb.get(this).addTodo(text.trim(), "收件箱", "", 0, "open");
            syncTodosUp();
            Notify.show(this, "已添加待办");
            switchTab(TAB_TODOS);
            return;
        }
        // 收藏页：链接 -> 归档；纯文字 -> 就地筛选
        if (tab == TAB_VIEWS && !text.startsWith("@")) {
            if (text.matches("(?s).*https?://\\S+.*")) {
                Notify.show(this, "收到链接，正在抓取…");
                ShareIngest.ingest(this, text, (noteId, summary, err) -> {
                    Notify.show(this, err != null ? "抓取失败：" + err : "已收藏");
                    if (err == null) {
                        lastBookmarkSync = 0;
                        switchTab(TAB_VIEWS);
                    }
                });
            } else {
                linkQuery = text.trim();
                switchTab(TAB_VIEWS);
            }
            return;
        }
        if (!text.startsWith("@") && text.matches("(?s).*https?://\\S+.*")) {
            Notify.show(this, "收到链接，正在抓取并归类…");
            ShareIngest.ingest(this, text, (noteId, summary, err) -> {
                if (err != null) {
                    Notify.show(this, "抓取失败：" + err);
                    return;
                }
                Notify.show(this, "已归档");
                switchTab(TAB_TODAY);
                if (noteId != null) showNoteDetail(noteId);
            });
            return;
        }
        if (text.startsWith("@")) {
            int sp = text.indexOf(' ');
            final String agent = (sp > 1 ? text.substring(1, sp) : text.substring(1)).trim();
            final String body = sp > 1 ? text.substring(sp + 1).trim() : "";
            if (body.isEmpty()) {
                Notify.show(this, "格式：@mac 帮我做…");
                return;
            }
            if (!TaskHub.configured(this)) {
                Notify.show(this, "先在设置里填中转站地址");
                return;
            }
            Notify.show(this, "已派给 " + agent + "…");
            new Thread(() -> {
                try {
                    int id = TaskHub.pushTask(this, body, agent);
                    runOnUiThread(() -> Notify.show(this, "已派给 " + agent + " #" + id));
                } catch (Exception e) {
                    runOnUiThread(() -> Notify.show(this, "派活失败：" + e.getMessage()));
                }
            }).start();
            return;
        }
        Notify.show(this, "记下了");
        switchTab(TAB_AGENT);      // 一说就进对话页
        new Thread(() -> TextNote.save(this, text, (id, out, err) ->
                runOnUiThread(() -> {
                    if (err != null) Notify.show(this, "整理失败：" + err);
                    if (tab == TAB_AGENT) switchTab(TAB_AGENT);
                })), "text-note").start();
    }

    /** 主对话发送图片：压缩编码后调用 Vision 模型做 OCR/整理并存入笔记。 */
    private void submitImageComposer(final String text, final Uri imageUri) {
        if (imageUri == null) return;
        Notify.show(this, "正在识别图片…");
        switchTab(TAB_AGENT);
        new Thread(() -> {
            String noteId = "img_" + System.currentTimeMillis();
            long now = System.currentTimeMillis();
            String userText = (text == null || text.trim().isEmpty()) ? "[图片]" : "[图片] " + text.trim();
            String savedPath = "";
            try {
                java.io.File dir = new java.io.File(getFilesDir(), "images");
                if (!dir.exists()) dir.mkdirs();
                java.io.File outF = new java.io.File(dir, noteId + ".jpg");
                try (java.io.InputStream is = getContentResolver().openInputStream(imageUri);
                     java.io.FileOutputStream os = new java.io.FileOutputStream(outF)) {
                    if (is != null) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                        savedPath = outF.getAbsolutePath();
                    }
                }
            } catch (Exception ignored) {
            }

            String reply;
            String summary = (text == null || text.trim().isEmpty()) ? "图片记录" : text.trim();
            try {
                String dataUrl = LlmClient.encodeImageDataUrl(this, imageUri);
                LlmClient.tagFeature = "vision";
                String prompt = (text == null || text.trim().isEmpty())
                        ? "请准确识别图片中的全部文字（OCR）并总结核心内容；如果是资料或题目，请提取关键要点。"
                        : text.trim();
                reply = LlmClient.chatVision(
                        LlmConfig.baseUrl(this), LlmConfig.apiKey(this), LlmConfig.model(this),
                        "你是私人管家 Minder 的多模态助手，请简洁准确地识别图片并回答用户。",
                        prompt, dataUrl);
                if (summary.equals("图片记录") && reply != null && !reply.isEmpty()) {
                    summary = reply.replace('\n', ' ').trim();
                    if (summary.length() > 32) summary = summary.substring(0, 32) + "…";
                }
            } catch (Exception e) {
                reply = "图片已保存，但视觉识别失败（" + e.getMessage()
                        + "；如需图片 OCR 请在设置中选用支持视觉的模型）。";
            }
            AgentDb db = AgentDb.get(this);
            db.upsertNote(noteId, now, savedPath, userText, summary, reply, "image", true);
            db.indexNote(noteId, userText + "\n" + reply);
            runOnUiThread(() -> {
                if (tab == TAB_AGENT) switchTab(TAB_AGENT);
                Notify.show(this, "图片处理完成");
            });
        }, "img-vision").start();
    }

    // ---------------- tab 切换 ----------------

    private void switchTab(int t) {
        final int savedScroll;
        if (t == tab && t == TAB_TODAY && todayScroll != null) {
            savedScroll = todayScroll.getScrollY();
        } else {
            savedScroll = 0;
        }
        tab = t;
        String[] names = {"今天", "待办", "Agent", "收藏", "录音"};
        for (int i = 0; i < tabViews.length; i++) {
            Tab(tabViews[i], names[i], i == t);
        }
        composer.setVisibility(t == TAB_TODAY || t == TAB_TODOS || t == TAB_AGENT || t == TAB_VIEWS
                ? View.VISIBLE : View.GONE);
        if (homeComposer != null) {
            homeComposer.setHint(t == TAB_VIEWS
                    ? "粘贴链接收藏，或输入关键词筛选"
                    : t == TAB_TODOS ? "输入一条新 To Do，直接上看板"
                    : t == TAB_AGENT ? "跟 Super Agent 说一句"
                    : "长按进行对话，或 @Agent 派个活");
        }
        content.removeAllViews();
        View page;
        switch (t) {
            case TAB_TODOS:
                page = buildTodosPage();
                break;
            case TAB_AGENT:
                page = buildAgentPage();
                break;
            case TAB_VIEWS:
                page = buildViews();
                maybeOfferClipboard();
                break;
            case TAB_REC:
                page = buildRecordings();
                break;
            default:
                page = buildToday();
                break;
        }
        // 必须是 MATCH_PARENT：ScrollView 需要确定的高度才能滚动
        applyRootPadding();
        content.addView(page, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (savedScroll > 0 && todayScroll != null) {
            todayScroll.post(() -> todayScroll.scrollTo(0, savedScroll));
        }
        updateSub();
        autoStartServiceIfNeeded();
    }

    private void Tab(TextView v, String name, boolean on) {
        v.setTextColor(on ? 0xFFFFFFFF : Ui.MUTED);
        v.setBackground(on ? Ui.round(this, 999, 0xFF1D222B) : null);
    }

    /** 统一设置根布局内边距：状态栏/手势条安全区始终保留。 */
    private void applyRootPadding() {
        if (rootView == null) return;
        int top = insetTop;
        if (top <= 0) {
            android.view.WindowInsets wi = rootView.getRootWindowInsets();
            if (wi != null) top = wi.getInsets(android.view.WindowInsets.Type.systemBars()).top;
        }
        if (top <= 0) top = statusBarHeight();
        int side = Ui.dp(this, 20);
        rootView.setPadding(side, top, side, insetBottom);
    }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        int h = id > 0 ? getResources().getDimensionPixelSize(id) : 0;
        return h > 0 ? h : Ui.dp(this, 28);
    }

    private void updateSub() {
        int notes = 0, views = 0, todos = 0;
        try {
            notes = AgentDb.get(this).recentNotesJson(200).size();
            todos = AgentDb.get(this).openTodos(99).size();
        } catch (Exception ignored) {
        }
        views = countViews();
        if (subHeader == null) return;
        if (tab == TAB_TODAY) {
            subHeader.setText("今天 " + todayNotes() + " 段录音 · 今天 " + todayViews()
                    + " 张新看板 · " + todos + " 条待办");
        } else if (tab == TAB_VIEWS) {
            subHeader.setText(views + " 张看板 · 点击打开，⋯ 可以重命名 / 导出 / 删除");
        } else if (tab == TAB_REC) {
            subHeader.setText(notes + " 条录音记录 · 点击查看转录");
        } else {
            subHeader.setText(todos + " 条待办");
        }
    }

    // ---------------- 今天 ----------------

    /** 今天页：两块看板正好铺满一屏（任务在上，股价/热量在下），不需要滚动。 */
    private View buildToday() {
        todayScroll = null;
        LinearLayout v = Ui.col(this);
        v.setPadding(0, 0, 0, Ui.dp(this, 2));

        todayCol = v;
        LinearLayout.LayoutParams top = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        top.setMargins(0, 0, 0, Ui.dp(this, 4));
        v.addView(buildDynamicBoardStack(), top);
        v.addView(buildRail(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return v;
    }

    /**
     * 上半屏：动态看板栈（要「解决」的东西）。
     * 第 0 块是任务总账，之后是每道题各自一块板，喂同一个 {@link ProblemBoard} 模板。
     * 上下两半用同一个 BoardStack（3D 堆叠 + 指示器 + 位置记忆）。
     */
    /**
     * 上半屏：动态看板栈（要「解决」的东西）。
     * 每道题一块板，LeetCode 3 块 + LLM 3 块，长按一块板即标记已完成、移出栈。
     */
    private View buildDynamicBoardStack() {
        final BoardStack stack = new BoardStack(this, "dyn_page");
        dynStack = stack;
        stack.setOnCardSwipe(card -> {
            onBoardSwiped(stack, card.getTag());
            return false;   // 由 rebuild 重新装板，不在这里按索引删
        });
        fillDynamicBoards(stack);
        dynamicStackView = stack.view();
        return dynamicStackView;
    }

    /** 把上半屏的板子装满：LeetCode 1 块 + LLM 3 块 + 待办看板，总数不超过 12 块。 */
    private void fillDynamicBoards(BoardStack stack) {
        railBoards.clear();
        addTrackBoards(stack, "leetcode", 1);
        addTrackBoards(stack, "llm", 3);
        addTodoBoards(stack, 12);
        stack.finish();
        if (debugDynPage >= 0) stack.showNow(debugDynPage);
        if (pendingDynPage >= 0) {
            final BoardStack st = stack;
            final int dp = pendingDynPage;
            pendingDynPage = -1;
            stack.view().post(() -> st.showNow(dp));
        }
    }

    /** 右滑一块板：题=标记已读（今天不再出现），待办=直接完成。都能撤销。 */
    private void onBoardSwiped(BoardStack stack, Object tag) {
        if (tag instanceof AgentDb.ProblemRow) {
            final AgentDb.ProblemRow p = (AgentDb.ProblemRow) tag;
            final String key = "p:" + p.track + "/" + p.gid;
            setDismissed(key, true);
            rebuildDynamicStack();
            stack.deck().showUndo("已读 · " + p.number, () -> {
                setDismissed(key, false);
                rebuildDynamicStack();
            });
            Notify.show(this, "已读 · " + p.number);
            return;
        }
        if (tag instanceof AgentDb.TodoRow) {
            final AgentDb.TodoRow r = (AgentDb.TodoRow) tag;
            final String key = "t:" + r.id;
            setDismissed(key, true);
            AgentDb.get(this).setTodoStatusDeep(r.id, "done");
            syncTodosUp();
            reloadTodoCard();
            rebuildDynamicStack();
            stack.deck().showUndo("已完成 · " + r.text, () -> {
                setDismissed(key, false);
                AgentDb.get(this).setTodoStatusDeep(r.id, "open");
                syncTodosUp();
                reloadTodoCard();
                rebuildDynamicStack();
            });
        }
    }

    /** 今天已经被滑走的板子（按天重置）。 */
    private java.util.Set<String> dismissedToday() {
        String raw = getSharedPreferences("ui", MODE_PRIVATE)
                .getString("dismiss_" + todayKey(), "");
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (raw != null && !raw.isEmpty()) {
            for (String s : raw.split(",")) if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private void setDismissed(String key, boolean gone) {
        java.util.Set<String> set = dismissedToday();
        if (gone) set.add(key); else set.remove(key);
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        String day = todayKey();
        android.content.SharedPreferences.Editor e = getSharedPreferences("ui", MODE_PRIVATE).edit();
        e.putString("dismiss_" + day, sb.toString());
        e.remove("dismiss_" + dayBefore(day));   // 只留今天这一份
        e.apply();
    }

    private static String todayKey() {
        return new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                .format(new java.util.Date());
    }

    private static String dayBefore(String day) {
        try {
            java.util.Date d = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).parse(day);
            return new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                    .format(new java.util.Date(d.getTime() - 86400000L));
        } catch (Throwable t) {
            return day;
        }
    }

    /** 一条轨道上的 n 道题，各成一块板，按顺序接在看板栈后面。 */
    private void addTrackBoards(BoardStack stack, String track, int n) {
        int[] prog = AgentDb.get(this).problemProgress(track);
        final int[] at = {stack.count(), 0};
        railBoards.put(track, at);
        java.util.Set<String> gone = dismissedToday();
        for (AgentDb.ProblemRow p : boardProblems(track, n)) {
            if (gone.contains("p:" + p.track + "/" + p.gid)) continue;
            stack.addBoard(ProblemBoard.build(this, p, prog, boardTap),
                    p, true);
            at[1]++;
        }
    }

    /** 把已提升/新建的 To Do 与开放子任务接上看板栈，总数不超过 max 块。 */
    private void addTodoBoards(BoardStack stack, int max) {
        AgentDb db = AgentDb.get(this);
        java.util.Set<String> gone = dismissedToday();
        java.util.List<AgentDb.TodoRow> rows = new java.util.ArrayList<>();
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (AgentDb.TodoRow r : db.boardTodos(max)) {
            if (seen.add(r.id)) rows.add(r);
        }
        for (AgentDb.TodoRow r : db.openSubtasks(max)) {
            if (seen.add(r.id)) rows.add(r);
        }
        for (AgentDb.TodoRow r : rows) {
            if (stack.count() >= max) break;
            if (gone.contains("t:" + r.id)) continue;
            java.util.List<AgentDb.TodoItem> items = db.todoItems(r.id);
            boolean hasPrepared = false;
            for (AgentDb.TodoItem it : items) {
                if ("note".equals(it.kind) && "电脑端导读".equals(it.title)) {
                    hasPrepared = true;
                    break;
                }
            }
            if (hasPrepared) setTodoPreparing(r.id, false);
            java.util.List<AgentDb.TodoRow> kids = db.childrenOf(r.id);
            int done = 0;
            for (AgentDb.TodoRow k : kids) if ("done".equals(k.status)) done++;
            String parentLabel = "";
            if (r.parentId > 0) {
                AgentDb.TodoRow p = db.todoById(r.parentId);
                if (p != null) parentLabel = p.text;
            }
            stack.addBoard(TodoBoard.build(this, r, parentLabel, items, done, kids.size(),
                    isTodoPreparing(r.id), todoBoardTap), r, true);
        }
    }

    private boolean isTodoPreparing(long todoId) {
        java.util.Set<String> s = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .getStringSet("preparing_todos", null);
        return s != null && s.contains(String.valueOf(todoId));
    }

    private void setTodoPreparing(long todoId, boolean on) {
        android.content.SharedPreferences sp = getSharedPreferences("audio_agent_options", MODE_PRIVATE);
        java.util.Set<String> cur = sp.getStringSet("preparing_todos", null);
        java.util.Set<String> next = cur == null ? new java.util.HashSet<>() : new java.util.HashSet<>(cur);
        String key = String.valueOf(todoId);
        if (on ? next.add(key) : next.remove(key)) {
            sp.edit().putStringSet("preparing_todos", next).apply();
        }
    }

    private final TodoBoard.Tap todoBoardTap = new TodoBoard.Tap() {
        @Override
        public void onOpenDetail(AgentDb.TodoRow row) {
            taskDetail(row);
        }

        @Override
        public void onDone(final AgentDb.TodoRow row) {
            confirmAction("标记为已完成？", row.text + "\n\n会从看板移出，并在任务里勾掉。",
                    "标记完成", Ui.SYN_STR, () -> {
                        AgentDb.get(HomeActivity.this).setTodoStatusDeep(row.id, "done");
                        syncTodosUp();
                        reloadTodoCard();
                        rebuildDynamicStack();
                        Notify.show(HomeActivity.this, "已完成 · 已移出看板");
                    });
        }

        @Override
        public void onAddLink(long todoId) {
            inputDialog("添加链接", "粘贴链接或文章地址", text -> {
                String url = text.trim();
                if (url.isEmpty()) return;
                AgentDb.get(HomeActivity.this).addTodoItem(todoId, "link", "", url, "", "", "");
                rebuildDynamicStack();
                Notify.show(HomeActivity.this, "已收集链接");
            });
        }

        @Override
        public void onAddNote(long todoId) {
            inputDialog("添加想法", "一句话也行", text -> {
                String body = text.trim();
                if (body.isEmpty()) return;
                AgentDb.get(HomeActivity.this).addTodoItem(todoId, "note", "想法", "", body, "", "");
                rebuildDynamicStack();
            });
        }

        @Override
        public void onAddFile(long todoId) {
            pickTodoFile(todoId);
        }

        @Override
        public void onOpenItem(AgentDb.TodoItem item) {
            openTodoItem(item);
        }

        @Override
        public void onDeleteItem(final AgentDb.TodoItem item) {
            confirm("删除材料？", item.title == null || item.title.isEmpty() ? item.url : item.title,
                    "删除", () -> {
                        AgentDb.get(HomeActivity.this).deleteTodoItem(item.id);
                        rebuildDynamicStack();
                    });
        }

        @Override
        public void onPrepareRemote(final AgentDb.TodoRow row) {
            if (!TaskHub.configured(HomeActivity.this)) {
                Notify.show(HomeActivity.this, "先在设置里配置中转站地址和 Token");
                return;
            }
            setTodoPreparing(row.id, true);
            rebuildDynamicStack();
            Notify.show(HomeActivity.this, "已派给电脑端准备材料…");
            new Thread(() -> {
                try {
                    AgentDb db = AgentDb.get(HomeActivity.this);
                    String uid = db.todoUid(row.id);
                    org.json.JSONArray links = new org.json.JSONArray();
                    for (AgentDb.TodoItem it : db.todoItems(row.id)) {
                        if ("link".equals(it.kind) && it.url != null && !it.url.isEmpty()) {
                            links.put(it.url);
                        }
                    }
                    org.json.JSONObject meta = new org.json.JSONObject()
                            .put("action", "prepare_todo")
                            .put("todo_id", row.id)
                            .put("todo_uid", uid == null ? "" : uid)
                            .put("project", row.project == null ? "" : row.project)
                            .put("due", row.due == null ? "" : row.due)
                            .put("links", links);
                    int taskId = TaskHub.pushTask(HomeActivity.this, row.text, "minder", meta);
                    runOnUiThread(() -> Notify.show(HomeActivity.this,
                            "已派给电脑端 #" + taskId + "，整理完会自动同步到看板"));
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        setTodoPreparing(row.id, false);
                        rebuildDynamicStack();
                        Notify.show(HomeActivity.this, "派活失败：" + e.getMessage());
                    });
                }
            }, "todo-prepare").start();
        }
    };

    /** 选图片/视频素材：拿到 content:// 后只存引用，不复制文件。 */
    private void pickTodoFile(long todoId) {
        pendingTodoId = todoId;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*", "audio/*", "application/pdf"});
        try {
            startActivityForResult(i, REQ_TODO_FILE);
        } catch (Exception e) {
            Notify.show(this, "打不开文件选择器");
        }
    }

    /** 统一详情页工具栏轻描边按钮（可选前置状态小圆点）。 */
    private LinearLayout detailToolBtn(String label, int dotColor, View.OnClickListener l) {
        LinearLayout btn = Ui.row(this);
        btn.setGravity(Gravity.CENTER_VERTICAL);
        btn.setBackground(Ui.round(this, 10, 0xFF151920, 0xFF262D3B));
        btn.setPadding(Ui.dp(this, 11), Ui.dp(this, 6), Ui.dp(this, 11), Ui.dp(this, 6));
        if (dotColor != 0) {
            View dot = new View(this);
            dot.setBackground(Ui.circle(this, dotColor));
            LinearLayout.LayoutParams dlp = Ui.lp(Ui.dp(this, 6), Ui.dp(this, 6));
            dlp.setMarginEnd(Ui.dp(this, 6));
            btn.addView(dot, dlp);
        }
        TextView tv = Ui.tv(this, label, 11.5f, 0xFFD5DAE2);
        tv.setSingleLine(true);
        btn.addView(tv);
        btn.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(Ui.dp(this, 8));
        btn.setLayoutParams(lp);
        return btn;
    }

    private View detailDivider() {
        View v = new View(this);
        v.setBackgroundColor(0xFF1F242E);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1));
        lp.setMargins(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));
        v.setLayoutParams(lp);
        return v;
    }

    /** 统一聊天气泡（LeetCode / LLM / To Do 三类详情页共用）。 */
    private LinearLayout chatBubbleRow(boolean me, String text) {
        int fg = me ? 0xFFEAF0F8 : 0xFFD5E4D9;
        TextView t = Ui.tv(this, "", 12.5f, fg);
        t.setText(RichText.of(TexText.prettify(text == null ? "" : text), fg, this::openMathSheet));
        t.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        t.setHighlightColor(0x00000000);
        t.setLineSpacing(Ui.dp(this, 2), 1.3f);
        t.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9));
        t.setBackground(Ui.round(this, 14, me ? 0xFF22304A : 0xFF1C2826,
                me ? 0xFF33487A : 0xFF2A3A38));
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.setMargins(me ? Ui.dp(this, 40) : 0, Ui.dp(this, 5),
                me ? 0 : Ui.dp(this, 40), 0);
        LinearLayout row = Ui.row(this);
        row.setGravity(me ? Gravity.END : Gravity.START);
        row.addView(t, lp);
        return row;
    }

    /** 「待办」Tab：集中查看所有 To Do，支持按状态筛选、勾选、以及一键「恢复看板 / 撤下看板」。 */
    private View buildTodosPage() {
        final AgentDb db = AgentDb.get(this);
        LinearLayout root = Ui.col(this);

        // 顶部筛选胶囊
        LinearLayout bar = Ui.row(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 10));
        String[] filters = {"进行中", "已完成", "全部"};
        for (int i = 0; i < filters.length; i++) {
            final int fi = i;
            boolean on = todosFilter == i;
            TextView pill = Ui.tv(this, filters[i], 11.5f, on ? Ui.TEXT : Ui.DIM);
            pill.setBackground(Ui.round(this, 999, on ? 0xFF1D222B : 0xFF13161C,
                    on ? 0xFF303845 : 0xFF1F242E));
            pill.setPadding(Ui.dp(this, 12), Ui.dp(this, 5), Ui.dp(this, 12), Ui.dp(this, 5));
            pill.setOnClickListener(v -> {
                todosFilter = fi;
                switchTab(TAB_TODOS);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(Ui.dp(this, 8));
            bar.addView(pill, lp);
        }
        root.addView(bar, Ui.matchWrap());

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout list = Ui.col(this);
        sv.addView(list, Ui.matchWrap());
        root.addView(sv, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        java.util.Set<String> headers = new java.util.HashSet<>(java.util.Arrays.asList(
                "生活类待办", "工作类待办", "健康类待办", "面试类待办"));
        java.util.Set<String> gone = dismissedToday();
        java.util.List<AgentDb.TodoRow> rows = new java.util.ArrayList<>();
        for (AgentDb.TodoRow r : db.mainTasks(200)) {
            if (headers.contains(r.text)) {
                // 分类头下的子任务也一并展示
                for (AgentDb.TodoRow k : db.childrenOf(r.id)) rows.add(k);
            } else {
                rows.add(r);
            }
        }

        int shown = 0;
        for (final AgentDb.TodoRow r : rows) {
            final boolean isDone = "done".equals(r.status);
            if (todosFilter == 0 && isDone) continue;
            if (todosFilter == 1 && !isDone) continue;
            shown++;

            LinearLayout card = Ui.row(this);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(Ui.round(this, 14, Ui.CARD, Ui.STROKE));
            card.setPadding(Ui.dp(this, 12), Ui.dp(this, 11), Ui.dp(this, 12), Ui.dp(this, 11));
            LinearLayout.LayoutParams clp = Ui.matchWrap();
            clp.setMargins(0, 0, 0, Ui.dp(this, 8));

            TextView box = Ui.tv(this, isDone ? "☑" : "☐", 17, isDone ? Ui.GREEN : Ui.MUTED);
            box.setPadding(0, 0, Ui.dp(this, 10), 0);
            box.setOnClickListener(v -> {
                db.setTodoStatusDeep(r.id, isDone ? "open" : "done");
                syncTodosUp();
                switchTab(TAB_TODOS);
            });
            card.addView(box);

            LinearLayout mid = Ui.col(this);
            int fg = isDone ? Ui.FAINT : 0xFFE6EAF0;
            TextView title = Ui.tv(this, "", 13.5f, fg);
            title.setText(RichText.of(TexText.prettify(r.text == null ? "" : r.text), fg, this::openMathSheet));
            title.setMaxLines(2);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            if (isDone) title.setPaintFlags(title.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
            mid.addView(title);

            java.util.List<AgentDb.TodoRow> kids = db.childrenOf(r.id);
            boolean hasGuide = false;
            for (AgentDb.TodoItem it : db.todoItems(r.id)) {
                if ("note".equals(it.kind) && "电脑端导读".equals(it.title)) {
                    hasGuide = true;
                    break;
                }
            }
            StringBuilder meta = new StringBuilder();
            if (!kids.isEmpty()) {
                int kd = 0;
                for (AgentDb.TodoRow k : kids) if ("done".equals(k.status)) kd++;
                meta.append(kd).append("/").append(kids.size()).append(" 子任务");
            }
            if (!r.due.isEmpty()) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append(r.due.length() >= 10 ? r.due.substring(5) : r.due);
            }
            if (hasGuide) {
                if (meta.length() > 0) meta.append(" · ");
                meta.append("有导读");
            }
            if (meta.length() > 0) {
                TextView mTv = Ui.tv(this, meta.toString(), 10.5f, hasGuide ? Ui.SYN_STR : Ui.DIM);
                mTv.setPadding(0, Ui.dp(this, 3), 0, 0);
                mid.addView(mTv);
            }
            card.addView(mid, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            // 恢复/撤下看板按钮
            final boolean onBoard = !isDone && !gone.contains("t:" + r.id) && (r.board || r.parentId > 0);
            TextView boardBtn = Ui.tv(this, onBoard ? "已在看板" : "恢复看板", 11,
                    onBoard ? Ui.DIM : Ui.ACCENT);
            boardBtn.setBackground(Ui.round(this, 10,
                    onBoard ? 0xFF151920 : Ui.alpha(Ui.ACCENT, 0.12f),
                    onBoard ? 0xFF262D3B : Ui.alpha(Ui.ACCENT, 0.35f)));
            boardBtn.setPadding(Ui.dp(this, 9), Ui.dp(this, 5), Ui.dp(this, 9), Ui.dp(this, 5));
            boardBtn.setOnClickListener(v -> {
                if (onBoard) {
                    db.setTodoBoard(r.id, false);
                    setDismissed("t:" + r.id, true);
                    Notify.show(this, "已从看板移出");
                } else {
                    if (isDone) db.setTodoStatus(r.id, "open");
                    db.setTodoBoard(r.id, true);
                    setDismissed("t:" + r.id, false);
                    Notify.show(this, "已恢复到首页看板");
                }
                syncTodosUp();
                switchTab(TAB_TODOS);
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginStart(Ui.dp(this, 8));
            card.addView(boardBtn, blp);

            card.setOnClickListener(v -> taskDetail(r));
            card.setOnLongClickListener(v -> {
                confirm("删除待办？", r.text, "删除", () -> {
                    db.deleteTodo(r.id);
                    syncTodosUp();
                    switchTab(TAB_TODOS);
                });
                return true;
            });
            list.addView(card, clp);
        }
        if (shown == 0) {
            list.addView(emptyState("这里还没有待办", "在底部输入框写一句，就会直接加入并上看板"));
        }
        return root;
    }

    /** 题面半屏底部抽屉（与子任务抽屉同款：下拉或点遮罩即可关闭，快速对照题面与对话）。 */
    private void openStatementSheet(String title, String statement) {
        final UiSheet drawer = UiSheet.create(this);
        drawer.header.setVisibility(View.VISIBLE);
        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView tvTitle = Ui.tv(this, title == null || title.isEmpty() ? "题面" : title, 15, Ui.TEXT);
        tvTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(tvTitle, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView closeTv = Ui.tv(this, "完成", 12, Ui.ACCENT);
        closeTv.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        closeTv.setOnClickListener(v -> drawer.dialog.dismiss());
        head.addView(closeTv);
        drawer.header.addView(head, Ui.matchWrap());
        drawer.header.addView(detailDivider());

        TextView tv = Ui.tv(this, "", 13.5f, 0xFFD5DAE2);
        tv.setLineSpacing(Ui.dp(this, 3), 1.45f);
        tv.setPadding(Ui.dp(this, 2), Ui.dp(this, 4), Ui.dp(this, 2), Ui.dp(this, 16));
        tv.setTextIsSelectable(true);
        tv.setText(RichText.statement(statement == null ? "" : statement,
                0xFFD5DAE2, this::openMathSheet));
        tv.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        tv.setHighlightColor(0x00000000);
        drawer.body.addView(tv, Ui.matchWrap());
        drawer.show();
    }

    /** 子任务半屏底部抽屉：勾选、新增、长按删除，绝不挤压主对话。 */
    private void openSubtasksDrawer(final AgentDb.TodoRow r, final Runnable onChanged) {
        final AgentDb db = AgentDb.get(this);
        final UiSheet drawer = UiSheet.create(this);
        drawer.header.setVisibility(View.VISIBLE);

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        final TextView titleTv = Ui.tv(this, "子任务", 15, Ui.TEXT);
        titleTv.setTypeface(null, android.graphics.Typeface.BOLD);
        head.addView(titleTv, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView closeTv = Ui.tv(this, "完成", 12, Ui.ACCENT);
        closeTv.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        closeTv.setOnClickListener(v -> drawer.dialog.dismiss());
        head.addView(closeTv);
        drawer.header.addView(head, Ui.matchWrap());
        drawer.header.addView(detailDivider());

        final Runnable[] render = new Runnable[1];
        render[0] = () -> {
            drawer.body.removeAllViews();
            java.util.List<AgentDb.TodoRow> list = db.childrenOf(r.id);
            int doneN = 0;
            for (AgentDb.TodoRow k : list) if ("done".equals(k.status)) doneN++;
            titleTv.setText("子任务  " + doneN + "/" + list.size());

            for (final AgentDb.TodoRow k : list) {
                LinearLayout kr = Ui.row(this);
                kr.setGravity(Gravity.CENTER_VERTICAL);
                kr.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
                boolean isDone = "done".equals(k.status);
                TextView kb = Ui.tv(this, isDone ? "☑" : "☐", 16, isDone ? Ui.GREEN : Ui.MUTED);
                kb.setPadding(0, 0, Ui.dp(this, 10), 0);
                kb.setOnClickListener(v -> {
                    db.setTodoStatus(k.id, isDone ? "open" : "done");
                    syncTodosUp();
                    render[0].run();
                });
                kr.addView(kb);
                int fg = isDone ? Ui.FAINT : 0xFFD5DAE2;
                TextView kt = Ui.tv(this, "", 13, fg);
                kt.setText(RichText.of(TexText.prettify(k.text == null ? "" : k.text), fg, this::openMathSheet));
                kt.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
                kt.setHighlightColor(0x00000000);
                if (isDone) kt.setPaintFlags(kt.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
                kr.addView(kt, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                kr.setOnLongClickListener(v -> {
                    confirm("删除子任务？", k.text, "删除", () -> {
                        db.deleteTodo(k.id);
                        syncTodosUp();
                        render[0].run();
                    });
                    return true;
                });
                drawer.body.addView(kr, Ui.matchWrap());
            }
            drawer.body.addView(addSubtaskRow(r, db, () -> {
                syncTodosUp();
                render[0].run();
            }));
        };
        render[0].run();
        drawer.dialog.setOnDismissListener(d -> {
            if (onChanged != null) onChanged.run();
        });
        drawer.show();
    }

    /** 原文导读 2/3 底部抽屉（支持上拉满屏，分色卡片 + 独立公式框，保留滚动记忆点）。 */
    private void openTodoNoteSheet(final AgentDb.TodoItem item) {
        final UiSheet drawer = UiSheet.create(this);
        drawer.header.setVisibility(View.VISIBLE);

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        String title = (item.title == null || item.title.isEmpty() || "电脑端导读".equals(item.title))
                ? "原文导读" : item.title;
        TextView tvTitle = Ui.tv(this, title, 15, Ui.TEXT);
        tvTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(tvTitle, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final boolean[] full = {false};
        final TextView expandTv = Ui.tv(this, "满屏", 11.5f, Ui.DIM);
        expandTv.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4));
        expandTv.setOnClickListener(v -> {
            full[0] = !full[0];
            drawer.expandToFullscreen(full[0]);
            expandTv.setText(full[0] ? "收起" : "满屏");
        });
        head.addView(expandTv);

        TextView closeTv = Ui.tv(this, "完成", 12, Ui.ACCENT);
        closeTv.setPadding(Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        closeTv.setOnClickListener(v -> drawer.dialog.dismiss());
        head.addView(closeTv);
        drawer.header.addView(head, Ui.matchWrap());
        drawer.header.addView(detailDivider());

        // 按 ### 章节拆分成彩色卡片；$$...$$ 公式独立成可横滑公式块，彻底解决错行
        String raw = item.body == null ? "" : item.body.trim();
        String[] sections = raw.split("(?m)(?=^#{1,3}\\s+)");
        int[] palette = {Ui.SYN_STR, Ui.ACCENT, Ui.SYN_NUM, 0xFFB39DFF};
        int secIdx = 0;
        for (String sec : sections) {
            String trimmed = sec.trim();
            if (trimmed.isEmpty()) continue;
            int hue = palette[secIdx % palette.length];
            String secHeading = "";
            String secBody = trimmed;
            if (trimmed.startsWith("#")) {
                int nl = trimmed.indexOf('\n');
                secHeading = (nl > 0 ? trimmed.substring(0, nl) : trimmed)
                        .replaceAll("^#{1,4}\\s*", "").trim();
                secBody = nl > 0 ? trimmed.substring(nl + 1).trim() : "";
            }
            if (trimmed.startsWith("#")) secIdx++;

            LinearLayout card = Ui.col(this);
            card.setBackground(Ui.round(this, 14, 0xFF13161C, 0xFF212734));
            card.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
            LinearLayout.LayoutParams clp = Ui.matchWrap();
            clp.setMargins(0, Ui.dp(this, 4), 0, Ui.dp(this, 8));

            if (!secHeading.isEmpty()) {
                LinearLayout hrow = Ui.row(this);
                hrow.setGravity(Gravity.CENTER_VERTICAL);
                View dot = new View(this);
                dot.setBackground(Ui.circle(this, hue));
                LinearLayout.LayoutParams dlp = Ui.lp(Ui.dp(this, 7), Ui.dp(this, 7));
                dlp.setMarginEnd(Ui.dp(this, 8));
                hrow.addView(dot, dlp);
                TextView htv = Ui.tv(this, secHeading, 13.5f, hue);
                htv.setTypeface(null, android.graphics.Typeface.BOLD);
                hrow.addView(htv);
                hrow.setPadding(0, 0, 0, Ui.dp(this, 8));
                card.addView(hrow, Ui.matchWrap());
            }

            // 切分独立公式块 $$...$$ 与正文
            String normalized = secBody.replace("\\[", "$$").replace("\\]", "$$")
                    .replace("\\(", "$").replace("\\)", "$");
            String[] blocks = normalized.split("\\$\\$", -1);
            for (int bi = 0; bi < blocks.length; bi++) {
                String part = blocks[bi].trim();
                if (part.isEmpty()) continue;
                if (bi % 2 == 1) {
                    // 独立公式块：深底框 + 可横向滚动，绝不折行错位
                    android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(this);
                    hsv.setHorizontalScrollBarEnabled(false);
                    hsv.setBackground(Ui.round(this, 10, 0xFF0B0D10, Ui.alpha(hue, 0.25f)));
                    hsv.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
                    TextView ftv = Ui.tv(this, "", 13.5f, 0xFFE8EAED);
                    ftv.setText(RichText.of("$" + part + "$", 0xFFE8EAED, this::openMathSheet));
                    ftv.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
                    ftv.setHighlightColor(0x00000000);
                    hsv.addView(ftv);
                    LinearLayout.LayoutParams flp = Ui.matchWrap();
                    flp.setMargins(0, Ui.dp(this, 4), 0, Ui.dp(this, 6));
                    card.addView(hsv, flp);
                } else {
                    TextView ptv = Ui.tv(this, "", 13f, 0xFFD5DAE2);
                    ptv.setLineSpacing(Ui.dp(this, 3), 1.45f);
                    ptv.setTextIsSelectable(true);
                    ptv.setText(RichText.of(part, 0xFFD5DAE2, this::openMathSheet));
                    ptv.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
                    ptv.setHighlightColor(0x00000000);
                    LinearLayout.LayoutParams plp = Ui.matchWrap();
                    plp.setMargins(0, Ui.dp(this, 2), 0, Ui.dp(this, 4));
                    card.addView(ptv, plp);
                }
            }
            drawer.body.addView(card, clp);
        }

        final String scrollKey = "guide_scroll_" + item.todoId;
        int savedY = getSharedPreferences("audio_agent_options", MODE_PRIVATE).getInt(scrollKey, 0);
        drawer.dialog.setOnDismissListener(d -> getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .edit().putInt(scrollKey, drawer.getScrollY()).apply());
        drawer.show();
        if (savedY > 0) drawer.scrollToY(savedY);
    }

    private void openTodoItem(AgentDb.TodoItem item) {
        if ("note".equals(item.kind)) {
            openTodoNoteSheet(item);
            return;
        }
        String target = "link".equals(item.kind) ? item.url : item.path;
        if (target == null || target.isEmpty()) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            if ("link".equals(item.kind)) i.setData(Uri.parse(target));
            else i.setDataAndType(Uri.parse(target), item.mime == null || item.mime.isEmpty()
                    ? "*/*" : item.mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) {
            Notify.show(this, "打不开：" + e.getMessage());
        }
    }

    private final ProblemBoard.Tap boardTap = new ProblemBoard.Tap() {
        @Override
        public void onOpen(String track, long pid) {
            openProblemSheet(track, pid);
        }

        @Override
        public void onDone(final String track, final long pid) {
            // 长按太容易误触，先确认
            AgentDb.ProblemRow p = AgentDb.get(HomeActivity.this).problemById(pid);
            String name = p == null ? "这道题" : shortTitle(p);
            confirmAction("标记为已完成？", name + "\n\n会记 4/5 掌握，并把写了这道题的子任务勾掉。",
                    "认为已完成", Ui.SYN_STR, () -> completeProblem(track, pid));
        }
    };

    /** 长按看板：标记已完成（掌握记 4/5），指针前进，这块板从栈里消失。 */
    private void completeProblem(String track, long problemId) {
        try {
            AgentDb.get(this).markProblemPassed(track, problemId, 4);
            pushInterviewNow();
        } catch (Exception ignored) {
        }
        syncProblemToTasks(track, problemId);
        Notify.show(this, "已完成 · 已移出看板");
        rebuildDynamicStack();
        reloadTodoCard();
    }

    /**
     * 题目完成 → 联动下屏任务：把写了这道题的子任务（#15 / 标题）勾掉。
     * 这是约定式的匹配，不做配置；匹配不到就静默。
     */
    private void syncProblemToTasks(String track, long problemId) {
        try {
            AgentDb db = AgentDb.get(this);
            AgentDb.ProblemRow p = db.problemById(problemId);
            if (p == null) return;
            java.util.LinkedHashSet<Long> hit = new java.util.LinkedHashSet<>();
            if (p.number != null && !p.number.isEmpty()) {
                for (AgentDb.TodoRow r : db.openTodosLike("#" + p.number)) hit.add(r.id);
            }
            String title = p.title == null ? "" : p.title.trim();
            if (title.length() >= 4) {
                for (AgentDb.TodoRow r : db.openTodosLike(title)) hit.add(r.id);
            }
            int n = 0;
            for (Long id : hit) {
                db.setTodoStatusDeep(id, "done");
                n++;
            }
            if (n > 0) {
                syncTodosUp();
                Notify.show(this, "已联动勾掉 " + n + " 条子任务");
            }
        } catch (Exception ignored) {
        }
    }

    /** 只有上半屏重画：就地清空再装，不新建视图，避免旧栈和新栈叠在一起。 */
    private void rebuildDynamicStack() {
        if (dynStack == null) {
            switchTab(TAB_TODAY);
            return;
        }
        dynStack.clear();
        fillDynamicBoards(dynStack);
    }

    /** 只重建动态区，保持滚动位置。 */
    private void refreshFeed() {
        try {
            if (todayCol == null || feedSectionView == null) return;
            int idx = todayCol.indexOfChild(feedSectionView);
            View fresh = buildFeed();
            todayCol.removeView(feedSectionView);
            todayCol.addView(fresh, idx);
            feedSectionView = fresh;
        } catch (Throwable ignored) {
        }
    }

    /** 只重建待办区块，避免整页重建导致看板卡片闪一下。 */
    private void refreshTodoSection() {
        try {
            if (todayCol == null || todoSectionView == null) {
                switchTab(TAB_TODAY);
                return;
            }
            int idx = todayCol.indexOfChild(todoSectionView);
            View fresh = buildTodoSection();
            todayCol.removeView(todoSectionView);
            todayCol.addView(fresh, idx);
            todoSectionView = fresh;
            updateSub();
        } catch (Exception e) {
            switchTab(TAB_TODAY);
        }
    }

    /** 录音状态反馈：录音中把发送钮变红并显示 ■，空闲时恢复 ↑。 */
    private void updateMic() {
        if (sendBtn == null) return;
        if (recording) {
            sendBtn.setText("■");
            sendBtn.setTextColor(0xFFFFFFFF);
            sendBtn.setBackground(Ui.circle(this, 0xFFE5484D));
        } else {
            boolean has = composerInput != null && composerInput.getText().toString().trim().length() > 0;
            sendBtn.setText("↑");
            sendBtn.setTextColor(has ? 0xFF0B0D10 : 0xFF7B8290);
            sendBtn.setBackground(Ui.circle(this, has ? Ui.ACCENT : 0xFF2A313D));
        }
    }

    private LinearLayout sectionHeader(String left, String right) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 20), 0, Ui.dp(this, 10));
        TextView l = Ui.section(this, left);
        row.addView(l, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (right != null) row.addView(Ui.link(this, right));
        return row;
    }

    private static final int CARD_H = 352;
    private static final int MEAL_EARLY = 0xFFD9A05B;   // 早：暖橙（降饱和）
    private static final int MEAL_MID = 0xFF6FB58C;     // 中：灰绿
    private static final int MEAL_LATE = 0xFF8896C4;    // 晚：灰蓝

    /** 某条轨道上「正在跟」的 n 道题：从当前指针开始，跳过已掌握的。 */
    private java.util.List<AgentDb.ProblemRow> boardProblems(String track, int n) {
        AgentDb db = AgentDb.get(this);
        java.util.List<AgentDb.ProblemRow> all = db.problemsFor(track);
        java.util.List<AgentDb.ProblemRow> out = new java.util.ArrayList<>();
        if (all.isEmpty() || n <= 0) return out;
        AgentDb.ProblemRow cur = db.currentProblem(track);
        int start = 0;
        for (int i = 0; i < all.size(); i++) {
            if (cur != null && all.get(i).id == cur.id) { start = i; break; }
        }
        for (int k = 0; k < all.size() && out.size() < n; k++) {
            AgentDb.ProblemRow p = all.get((start + k) % all.size());
            if (p.mastery >= 4) continue;
            out.add(p);
        }
        return out;
    }

    private View buildRail() {
        final BoardStack stack = new BoardStack(this, "rail_page");
        railStack = stack;
        stack.setOnTabSwipe(dir -> {
            int next = tab + dir;
            if (next >= TAB_TODAY && next <= TAB_REC) {
                switchTab(next);
                content.setTranslationX(dir * content.getWidth() * 0.15f);
                content.animate().translationX(0).alpha(1f).setDuration(200)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
            }
        });

        List<String> ids = ViewStore.list(this);
        ids.remove(ViewHostActivity.VIEW_DEMO);
        ids.sort((a, b) -> {
            boolean ma = MarketView.VIEW_ID.equals(a), mb = MarketView.VIEW_ID.equals(b);
            if (ma != mb) return ma ? -1 : 1;
            return Long.compare(ViewStore.created(this, b), ViewStore.created(this, a));
        });
        for (String id : ids) {
            if (MarketView.VIEW_ID.equals(id)) stack.addBoard(buildBigMarketCard());
            else if (ViewStore.label(this, id).contains("热量")) stack.addBoard(buildBigCalorieCard(id));
            else stack.addBoard(buildViewCard(id));
        }
        stack.finish();
        return stack.view();
    }

    /** 大号看板卡：接近页宽，一屏看懂组合（不含建议）。 */
    private View buildBigMarketCard() {
        LinearLayout card = Ui.col(this);
        card.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setBackground(Ui.round(this, 20, Ui.CARD, Ui.STROKE));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));
        card.setClickable(true);
        card.setOnClickListener(v -> openView(MarketView.VIEW_ID));

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.tv(this, "股价看板", 13.5f, 0xFFDFE3EA),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView pct = Ui.tv(this, "", 13, Ui.DIM);   // 只保留组合的累计涨跌幅
        head.addView(pct);
        card.addView(head);

        // 2×2 指标
        LinearLayout grid = Ui.col(this);
        LinearLayout row1 = Ui.row(this);
        final TextView vNow = statCell(row1, "现值");
        final TextView vToday = statCell(row1, "今日");
        // 先用上次的数据填充，重新渲染时不会空白
        if (mktNow != null) {
            vNow.setText(mktNow);
            vToday.setText(mktToday);
            pct.setText(mktPct);
        }
        grid.addView(row1);
        LinearLayout.LayoutParams glp = Ui.matchWrap();
        glp.setMargins(0, Ui.dp(this, 10), 0, 0);
        card.addView(grid, glp);

        // 持仓前三
        final LinearLayout rows = Ui.col(this);
        LinearLayout.LayoutParams rlp = Ui.matchWrap();
        rlp.setMargins(0, Ui.dp(this, 6), 0, 0);
        card.addView(rows, rlp);

        new Thread(() -> {
            try {
                String text;
                long nowMs = System.currentTimeMillis();
                if (mktCache != null && nowMs - mktCacheAt < 10 * 60 * 1000L) {
                    text = mktCache;              // 10 分钟内直接用缓存
                } else {
                    text = TaskHub.fetchMarket(this).optString("text", "");
                    if (!text.isEmpty()) {
                        mktCache = text;
                        mktCacheAt = nowMs;
                    }
                }
                if (text.isEmpty()) return;
                org.json.JSONObject data = new org.json.JSONObject(text);
                org.json.JSONObject holdData = new org.json.JSONObject(
                        TaskHub.fetchHoldings(this).optString("text", "{}"));
                final Portfolio pf = Portfolio.compute(data, holdData);
                if (pf.total <= 0) return;

                Object[] wk = MarketView.weekly(pf.curve, pf.dates);
                double[] wv = (double[]) wk[0];
                String[] wd = (String[]) wk[1];
                int from = Math.max(0, wv.length - 26);
                final float[] pts = new float[Math.max(0, wv.length - from)];
                for (int k = from; k < wv.length; k++) {
                    pts[k - from] = pf.cost > 0 ? (float) ((wv[k] - pf.cost) / pf.cost * 100) : 0;
                }
                final String d0 = wd.length > from ? shortDate(wd[from]) : "";
                final String d1 = wd.length > 0 ? shortDate(wd[wd.length - 1]) : "";

                runOnUiThread(() -> {
                    vNow.setText(String.format(java.util.Locale.CHINA, "%,.0f", pf.totalCny) + " CNY");
                    vToday.setText(String.format(java.util.Locale.CHINA, "%+,.0f", pf.todayPnlCny) + " CNY");
                    vToday.setTextColor(pf.todayPnl >= 0 ? 0xFF5FD08A : 0xFFE5677A);
                    if (pf.cost > 0) {
                        double total = pf.pnl / pf.cost * 100;
                        pct.setText(String.format(java.util.Locale.CHINA, "累计 %+.1f%%", total));
                        pct.setTextColor(total >= 0 ? 0xFF5FD08A : 0xFFE5677A);
                    }
                    mktNow = (String) vNow.getText();
                    mktToday = (String) vToday.getText();
                    mktPct = (String) pct.getText();
                    // 前三持仓
                    rows.removeAllViews();
                    int shown = 0;
                    for (Portfolio.Series sr : pf.series) {
                        if (shown >= 3 || sr.current <= 0) continue;
                        shown++;
                        LinearLayout r = Ui.row(this);
                        r.setGravity(Gravity.CENTER_VERTICAL);
                        r.setPadding(0, Ui.dp(this, 5), 0, Ui.dp(this, 5));
                        View dot = new View(this);
                        dot.setBackground(Ui.round(this, 3, android.graphics.Color.parseColor(sr.color)));
                        LinearLayout.LayoutParams dlp =
                                new LinearLayout.LayoutParams(Ui.dp(this, 9), Ui.dp(this, 9));
                        dlp.setMarginEnd(Ui.dp(this, 8));
                        r.addView(dot, dlp);
                        TextView nm = Ui.tv(this, shortName(sr.name), 12, 0xFFD5DAE2);
                        nm.setSingleLine(true);
                        nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
                        r.addView(nm, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        double p2 = sr.invested > 0 ? (sr.current - sr.invested) / sr.invested * 100 : 0;
                        // 三列定宽右对齐：市值 / 今日 % / 累计 %
                        TextView mv = Ui.tv(this, String.format(java.util.Locale.CHINA, "%,.0f",
                                sr.current), 12, 0xFFD5DAE2);
                        mv.setGravity(Gravity.END);
                        r.addView(mv, numLp(72));
                        String dayTxt;
                        int dayColor;
                        if (Double.isNaN(sr.todayPct)) {
                            dayTxt = "—";
                            dayColor = Ui.FAINT;
                        } else {
                            dayTxt = String.format(java.util.Locale.CHINA, "%+.2f%%", sr.todayPct);
                            dayColor = Math.abs(sr.todayPct) < 0.005 ? 0xFF8B93A1
                                    : (sr.todayPct > 0 ? 0xFF5FD08A : 0xFFE5677A);
                        }
                        TextView day = Ui.tv(this, dayTxt, 11, dayColor);
                        day.setGravity(Gravity.END);
                        r.addView(day, numLp(50));
                        TextView pc = Ui.tv(this, String.format(java.util.Locale.CHINA, "%+.1f%%", p2),
                                11, p2 >= 0 ? 0xFF5FD08A : 0xFFE5677A);
                        pc.setGravity(Gravity.END);
                        r.addView(pc, numLp(48));
                        rows.addView(r);
                    }
                    LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
                    card.addView(new View(this), sp);
                    TextView foot = Ui.tv(this, "", 11.5f, 0xFF9FC0F5);
                    foot.setGravity(Gravity.START);
                    foot.setPadding(0, Ui.dp(this, 10), 0, 0);
                    card.addView(foot);
                    new Thread(() -> {
                        try {
                            String a = TaskHub.fetchAdvice(this).optString("text", "").trim();
                            runOnUiThread(() -> {
                                if (a.isEmpty()) {
                                    foot.setVisibility(View.GONE);
                                } else {
                                    foot.setText(new java.text.SimpleDateFormat("MM-dd HH:mm",
                                            java.util.Locale.getDefault())
                                            .format(new java.util.Date()) + " 建议：" + a);
                                }
                            });
                        } catch (Exception ignored) {
                        }
                    }, "card-advice").start();
                });
            } catch (Exception ignored) {
            }
        }, "big-market").start();
        return card;
    }

    /** 股价行里数字列的定宽布局（右对齐，三列才对得齐）。 */
    private LinearLayout.LayoutParams numLp(int widthDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                Ui.dp(this, widthDp), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(Ui.dp(this, 6));
        return lp;
    }

    /** 卡片里用的短名称。 */
    private static String shortName(String name) {
        if (name == null) return "";
        if (name.contains("新世代") || name.contains("智能连接")) return "新时代连接基金";
        if (name.contains("纳指") || name.contains("QQQ")) return "纳指100 ETF";
        return name;
    }

    /** 任务看板：左右滑切换分类（生活/工作/健康/面试），每页显示该分类的子任务与进度。 */
    /** 任务整体看板：只报账（每条轨道多少已掌握），具体题目各自成板放在下面的看板栈里。 */
    private View buildBigTodoCard() {
        LinearLayout card = Ui.col(this);
        card.setBackground(Ui.round(this, 20, Ui.CARD, Ui.STROKE));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 10));
        card.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setClickable(true);   // 吃掉空白区点击，防止穿透到下层卡片
        card.setOnClickListener(cz -> {});

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.tv(this, "任务", 13.5f, 0xFFDFE3EA),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView plus = Ui.tv(this, "＋", 15, Ui.ACCENT);
        plus.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 4), 0);
        plus.setOnClickListener(v -> quickAddTask());
        head.addView(plus);
        card.addView(head);

        final LinearLayout rows = Ui.col(this);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        rlp.setMargins(0, Ui.dp(this, 2), 0, 0);
        card.addView(rows, rlp);

        todoRowsHost = rows;
        fillTodoRows(rows);

        return card;
    }

    /** 总账卡：直接摆任务详情里那些东西（未完成的主任务），点一行进详情。 */
    private void fillTodoRows(final LinearLayout rows) {
        new Thread(() -> {
            AgentDb db = AgentDb.get(this);
            final java.util.List<AgentDb.TodoRow> active = new java.util.ArrayList<>();
            final java.util.List<int[]> progress = new java.util.ArrayList<>();
            int doneCount = 0;
            try {
                for (AgentDb.TodoRow r : db.mainTasks(200)) {
                    if ("done".equals(r.status)) {
                        doneCount++;
                        continue;
                    }
                    java.util.List<AgentDb.TodoRow> kids = db.childrenOf(r.id);
                    int d = 0;
                    for (AgentDb.TodoRow k : kids) if ("done".equals(k.status)) d++;
                    active.add(r);
                    progress.add(new int[]{d, kids.size()});
                }
            } catch (Exception ignored) {
            }
            final int doneN = doneCount;
            runOnUiThread(() -> {
                if (rows.getParent() == null) return;      // 卡片已经换掉了
                rows.removeAllViews();
                if (active.isEmpty()) {
                    rows.addView(Ui.tv(this, "没有待办 · 点右上角 ＋ 加一条", 12, Ui.DIM));
                    return;
                }
                int show = Math.min(active.size(), 4);
                for (int i = 0; i < show; i++) {
                    rows.addView(todoMiniRow(active.get(i), progress.get(i)[0], progress.get(i)[1]));
                }
                // 剩下的收进这一行，整块空白都是它的点击区
                String more = "全部 " + active.size() + " 条"
                        + (doneN > 0 ? " · 已完成 " + doneN : "");
                LinearLayout tail = Ui.row(this);
                tail.setGravity(Gravity.CENTER_VERTICAL);
                tail.setClickable(true);
                tail.setOnClickListener(v -> openTaskSheet());
                tail.addView(Ui.tv(this, more, 11, Ui.DIM),
                        Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                tail.addView(Ui.tv(this, "›", 13, Ui.FAINT));
                rows.addView(tail, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            });
        }, "task-board").start();
    }

    /** 总账卡的预览行：勾选框 + 标题 + 子任务进度，点进去就是任务详情，跟详情是同一份数据。 */
    private View todoMiniRow(final AgentDb.TodoRow r, int done, int total) {
        final AgentDb db = AgentDb.get(this);
        final boolean isDone = "done".equals(r.status);
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7));
        row.setClickable(true);

        TextView box = Ui.tv(this, isDone ? "☑" : "☐", 15, isDone ? Ui.GREEN : Ui.MUTED);
        box.setPadding(0, 0, Ui.dp(this, 9), 0);
        box.setOnClickListener(v -> {
            db.setTodoStatusDeep(r.id, isDone ? "open" : "done");
            syncTodosUp();
            reloadTodoCard();
        });
        row.addView(box);

        LinearLayout texts = Ui.col(this);
        TextView t = Ui.tv(this, r.text, 12.5f, isDone ? Ui.FAINT : 0xFFD5DAE2);
        t.setMaxLines(1);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(t);

        StringBuilder meta = new StringBuilder();
        if (total > 0) meta.append(done).append("/").append(total).append(" 子任务");
        if (!r.due.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(r.due.length() > 5 ? r.due.substring(5) : r.due);
        }
        if (meta.length() > 0) {
            TextView m = Ui.tv(this, meta.toString(), 10, Ui.DIM);
            m.setPadding(0, Ui.dp(this, 1), 0, 0);
            texts.addView(m);
        }
        row.addView(texts, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (total > 0 && done > 0) {
            LinearLayout bar = Ui.row(this);
            bar.setBackground(Ui.round(this, 2, Ui.TRACK_BG));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 44), Ui.dp(this, 4));
            blp.setMarginStart(Ui.dp(this, 10));
            float share = Math.max(0.04f, Math.min(1f, done / (float) total));
            View fill = new View(this);
            fill.setBackground(Ui.round(this, 2, Ui.alpha(Ui.ACCENT, 0.75f)));
            bar.addView(fill, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, share));
            bar.addView(new View(this), new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, 1f - share)));
            row.addView(bar, blp);
        }
        TextView chev = Ui.tv(this, "\u203A", 13, Ui.FAINT);
        chev.setPadding(Ui.dp(this, 8), 0, 0, 0);
        row.addView(chev);

        // 点主任务 → 直接进这条任务的对话（不再先弹半屏再上滑）
        row.setOnClickListener(v -> {
            Intent ci = new Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_TASK_ID, r.id);
            startActivity(ci);
        });
        return row;
    }

    /** 任务在详情里被删/勾选之后，把总账卡重算一遍，缩略图和详情不再各说各话。 */
    private void reloadTodoCard() {
        if (todoRowsHost != null) fillTodoRows(todoRowsHost);
    }

    /** LeetCode / LLM 的「当前题卡」：当前在跟的题 + 掌握进度 + 入口。 */
    private View problemCardView(String track, AgentDb.ProblemRow cur, int[] prog) {
        LinearLayout box = Ui.col(this);
        box.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (cur == null) {
            box.addView(Ui.tv(this, "题库加载中…", 12, Ui.DIM));
            return box;
        }
        String label = "leetcode".equals(track) ? "LeetCode" : "大语言模型";

        // 头部：轨道名 + 掌握进度
        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        int hue = Ui.trackHue(track);
        TextView tag = Ui.tv(this, label, 10.5f, hue);
        tag.setBackground(Ui.round(this, 999, Ui.alpha(hue, 0.14f)));
        tag.setPadding(Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 8), Ui.dp(this, 2));
        head.addView(tag);
        TextView progTv = Ui.tv(this, "进度 " + prog[0] + "/" + prog[1], 11, Ui.SYN_NUM);
        progTv.setGravity(Gravity.END);
        head.addView(progTv, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(head, Ui.matchWrap());

        // 题目标题 + 难度徽标
        LinearLayout trow = Ui.row(this);
        trow.setGravity(Gravity.CENTER_VERTICAL);
        String titleLine = cur.title == null ? "" : cur.title;
        if (cur.number != null && !cur.number.isEmpty()) titleLine = "#" + cur.number + " " + titleLine;
        TextView title = Ui.tv(this, titleLine, 15, Ui.TITLE);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        trow.addView(title, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (cur.difficulty != null && !cur.difficulty.isEmpty()) {
            TextView diff = Ui.tv(this, diffLabel(cur.difficulty), 10, diffColor(cur.difficulty));
            diff.setBackground(Ui.round(this, 999, 0xFF1B2029));
            diff.setPadding(Ui.dp(this, 7), Ui.dp(this, 1), Ui.dp(this, 7), Ui.dp(this, 1));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.setMarginStart(Ui.dp(this, 8));
            trow.addView(diff, dlp);
        }
        trow.setPadding(0, Ui.dp(this, 10), 0, 0);
        box.addView(trow);

        // 考点
        if (cur.keypoint != null && !cur.keypoint.isEmpty()) {
            TextView kp = Ui.tv(this, "", 11, 0xFF8A94A6);
            kp.setText(RichText.plain(cur.keypoint, 0xFF8A94A6));
            kp.setPadding(0, Ui.dp(this, 4), 0, 0);
            box.addView(kp);
        }

        // 题面：整段截断，读得出在问什么，但不占满卡片
        String stmt = cur.statement == null ? "" : cur.statement.trim();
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
                TextView sb = Ui.tv(this, "", 11, Ui.BODY);
                sb.setText(RichText.plain(body.toString(), Ui.BODY));
                sb.setMaxLines(2);
                sb.setEllipsize(android.text.TextUtils.TruncateAt.END);
                sb.setLineSpacing(Ui.dp(this, 2), 1f);
                sb.setBackground(Ui.round(this, 10, Ui.alpha(hue, 0.10f)));
                sb.setPadding(Ui.dp(this, 10), Ui.dp(this, 7), Ui.dp(this, 10), Ui.dp(this, 7));
                LinearLayout.LayoutParams slp = Ui.matchWrap();
                slp.setMargins(0, Ui.dp(this, 8), 0, 0);
                box.addView(sb, slp);
            }
            if (!req.isEmpty()) {
                TextView rv = Ui.tv(this, "", 10.5f, Ui.alpha(Ui.SYN_NUM, 0.85f));
                rv.setText(RichText.plain(req, Ui.alpha(Ui.SYN_NUM, 0.85f)));
                rv.setSingleLine(true);
                rv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                rv.setPadding(0, Ui.dp(this, 6), 0, 0);
                box.addView(rv);
            }
        }

        // 把子知识点推到卡片底部
        box.addView(new View(this), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 子知识点进度条（苏格拉底 skill 的多个子技能）
        boolean hasSkills = false;
        if (cur.skills != null && !cur.skills.isEmpty()) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(cur.skills);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    box.addView(skillLine(o.optString("name", ""), o.optInt("level", 0), hue));
                    hasSkills = true;
                }
            } catch (Exception ignored) {
            }
        }
        if (!hasSkills) {
            // 旧数据兜底：单一掌握度条
            LinearLayout mrow = Ui.row(this);
            mrow.setGravity(Gravity.CENTER_VERTICAL);
            mrow.setPadding(0, Ui.dp(this, 8), 0, 0);
            mrow.addView(Ui.tv(this, "掌握 " + masteryLabel(cur.mastery), 11, masteryColor(cur.mastery)),
                    Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            box.addView(mrow);
            LinearLayout trackBg = Ui.row(this);
            trackBg.setBackground(Ui.round(this, 3, 0xFF232A35));
            LinearLayout.LayoutParams tlp = Ui.matchWrap();
            tlp.height = Ui.dp(this, 5);
            tlp.setMargins(0, Ui.dp(this, 3), 0, 0);
            float share = Math.max(0f, Math.min(1f, (cur.mastery < 0 ? 0.05f : cur.mastery / 5f)));
            trackBg.addView(new View(this), new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, share)));
            trackBg.addView(new View(this), new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, 1f - share)));
            box.addView(trackBg, tlp);
        }

        return box;
    }

    /** 一个子知识点：名称 + 进度槽 + 等级。颜色按"部件角色"取，不按卡片取。 */
    private View skillLine(String name, int level, int hue) {
        LinearLayout r = Ui.row(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, Ui.dp(this, 5), 0, 0);
        TextView n = Ui.tv(this, name, 10.5f, Ui.BODY);
        n.setSingleLine(true);
        n.setEllipsize(android.text.TextUtils.TruncateAt.END);
        r.addView(n, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout bar = Ui.row(this);
        bar.setBackground(Ui.round(this, 2, Ui.TRACK_BG));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(Ui.dp(this, 64), Ui.dp(this, 5));
        blp.setMarginEnd(Ui.dp(this, 6));
        // 没开始的条也画一小段本轨道的颜色，卡片不至于整片死灰
        float share = level <= 0 ? 0.08f : Math.min(1f, level / 5f);
        int col = level >= 4 ? Ui.GREEN : level >= 2 ? Ui.AMBER : Ui.alpha(hue, 0.55f);
        View fill = new View(this);
        fill.setBackground(Ui.round(this, 2, col));
        bar.addView(fill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, share));
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, 1f - share)));
        r.addView(bar, blp);

        int numCol = level >= 4 ? Ui.GREEN : level >= 2 ? Ui.AMBER : Ui.alpha(Ui.SYN_NUM, 0.7f);
        r.addView(Ui.tv(this, level + "/5", 10, numCol));
        return r;
    }

    private int diffColor(String d) {
        if ("E".equals(d)) return 0xFF63C08B;
        if ("M".equals(d)) return 0xFFFBBF24;
        if ("H".equals(d)) return 0xFFFF6B6B;
        return Ui.MUTED;
    }

    /** 待办分类的缩略卡：进度 + 下一步，点按进全屏任务管理。 */
    private View todoCardView(String name, boolean empty, int done, int total, String next) {
        LinearLayout box = Ui.col(this);
        box.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (empty) {
            box.addView(Ui.tv(this, "暂无「" + name + "」任务", 12, Ui.DIM));
            return box;
        }
        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView tag = Ui.tv(this, name, 10.5f, Ui.SYN_KEY);
        tag.setBackground(Ui.round(this, 999, Ui.alpha(Ui.SYN_KEY, 0.14f)));
        tag.setPadding(Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 8), Ui.dp(this, 2));
        head.addView(tag);
        TextView progTv = Ui.tv(this, done + "/" + total + " 完成", 11, Ui.SYN_NUM);
        progTv.setGravity(Gravity.END);
        head.addView(progTv, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(head, Ui.matchWrap());

        LinearLayout trackBg = Ui.row(this);
        trackBg.setBackground(Ui.round(this, 3, Ui.TRACK_BG));
        LinearLayout.LayoutParams tlp = Ui.matchWrap();
        tlp.height = Ui.dp(this, 5);
        tlp.setMargins(0, Ui.dp(this, 6), 0, 0);
        float share = total > 0 ? Math.max(0f, Math.min(1f, (float) done / total)) : 0f;
        View doneFill = new View(this);
        doneFill.setBackground(Ui.round(this, 3, share <= 0f ? Ui.alpha(Ui.ACCENT, 0.5f) : Ui.ACCENT));
        trackBg.addView(doneFill, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(share <= 0f ? 0.08f : 0.001f, share)));
        trackBg.addView(new View(this), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, 1f - Math.max(0.08f, share))));
        box.addView(trackBg, tlp);

        String nextLine = next.isEmpty() ? "✓ 全部完成" : "下一步：" + next;
        TextView nextTv = Ui.tv(this, nextLine, 13, next.isEmpty() ? Ui.GREEN : Ui.TITLE);
        nextTv.setSingleLine(true);
        nextTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nextTv.setPadding(0, Ui.dp(this, 8), 0, 0);
        box.addView(nextTv);

        box.addView(new View(this), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        TextView hint = Ui.tv(this, "点按查看全部任务", 11, Ui.FAINT);
        hint.setPadding(0, Ui.dp(this, 8), 0, 0);
        box.addView(hint);
        return box;
    }

    private String diffLabel(String d) {
        if ("E".equals(d)) return "简单";
        if ("M".equals(d)) return "中等";
        if ("H".equals(d)) return "困难";
        return "";
    }

    private String masteryLabel(int m) {
        if (m < 0) return "进行中";
        return m + "/5";
    }

    private int masteryColor(int m) {
        if (m >= 4) return Ui.GREEN;
        if (m >= 2 || m < 0) return Ui.AMBER;
        return Ui.MUTED;
    }

    /** 调试：用 JLaTeXMath 把几条典型公式排成位图，存到外部目录对比质量。 */
    private void debugLatex() {
        final String[] texes = {
                "x_t=\\sqrt{\\bar\\alpha_t}x_0+\\sqrt{1-\\bar\\alpha_t}\\,\\epsilon",
                "\\frac{1-\\bar\\alpha_t}{2\\sigma_t^2}",
                "\\sum_{t=1}^{T} \\log p_\\theta(x_t|x_{t-1})",
                "L_T=\\mathbb{E}_q\\left[\\log\\frac{p_\\theta(x_T)}{q(x_T|x_0)}\\right]",
                "\\begin{cases} a_t=1-\\beta_t \\\\ \\bar\\alpha_t=\\prod_{s=1}^{t}a_s \\end{cases}",
                "\\begin{pmatrix} a & b \\\\ c & d \\end{pmatrix}"
        };
        float ts = 13 * getResources().getDisplayMetrics().scaledDensity;
        java.io.File dir = getExternalFilesDir("latex");
        if (dir != null && !dir.exists()) dir.mkdirs();
        for (int i = 0; i < texes.length; i++) {
            try {
                ru.noties.jlatexmath.JLatexMathDrawable d =
                        ru.noties.jlatexmath.JLatexMathDrawable.builder(texes[i])
                                .textSize(ts).color(0xFFE8EAED).padding(6).build();
                int w = Math.max(1, d.getIntrinsicWidth());
                int h = Math.max(1, d.getIntrinsicHeight());
                android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(
                        w, h, android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas c = new android.graphics.Canvas(bm);
                c.drawColor(0xFF0E1116);
                d.setBounds(0, 0, w, h);
                d.draw(c);
                android.util.Log.i("Latex", "[" + i + "] " + w + "x" + h);
                if (dir != null) {
                    java.io.FileOutputStream out = new java.io.FileOutputStream(
                            new java.io.File(dir, "t" + i + ".png"));
                    bm.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
                    out.close();
                }
            } catch (Throwable e) {
                android.util.Log.e("Latex", "fail " + i + ": " + e, e);
            }
        }
        Notify.show(this, "已生成 latex/t*.png");
    }

    /** 点公式 → 本地 KaTeX 真排版。 */
    private void openMathSheet(final String tex) {
        MathSheet.show(this, tex);
    }

    private void openProblemSheet(final String track) {
        openProblemSheet(track, -1);
    }

    /** 当前题（或指定题）的全屏对话：题面折叠 + 苏格拉底对话 + 掌握即自动前进。 */
    private void openProblemSheet(final String track, long wantId) {
        final AgentDb db = AgentDb.get(this);
        final AgentDb.ProblemRow[] cur = {wantId > 0
                ? db.problemById(wantId) : db.currentProblem(track)};
        if (cur[0] == null) {
            Notify.show(this, "题库未加载，稍后再试");
            return;
        }
        final String label = "leetcode".equals(track) ? "LeetCode" : "大语言模型";

        final UiSheet sheet = UiSheet.create(this);
        sheet.header.setVisibility(View.VISIBLE);
        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.tv(this, "‹", 22, Ui.ACCENT);
        back.setPadding(0, 0, Ui.dp(this, 10), 0);
        back.setOnClickListener(v -> sheet.dialog.dismiss());
        head.addView(back);
        LinearLayout titleBox = Ui.col(this);
        final TextView[] titleView = {Ui.tv(this, label, 17, Ui.TEXT)};
        titleView[0].setTypeface(null, android.graphics.Typeface.BOLD);
        titleBox.addView(titleView[0]);
        final TextView[] subView = {Ui.tv(this, shortTitle(cur[0]), 12, Ui.DIM)};
        titleBox.addView(subView[0]);
        head.addView(titleBox, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 统一工具栏：题面以独立暗色阅读页打开，主对话区 100% 独占 sheet.body
        sheet.header.addView(head, Ui.matchWrap());
        LinearLayout toolBar = Ui.row(this);
        toolBar.setGravity(Gravity.CENTER_VERTICAL);
        toolBar.setPadding(0, Ui.dp(this, 10), 0, 0);
        toolBar.addView(detailToolBtn("查看题面", Ui.ACCENT,
                v -> openStatementSheet(shortTitle(cur[0]), cur[0].statement)));
        sheet.header.addView(toolBar, Ui.matchWrap());
        sheet.header.addView(detailDivider());

        // 对话区（100% 独占 sheet.body，不再与题面抢空间）
        final LinearLayout list = Ui.col(this);
        LinearLayout.LayoutParams llp = Ui.matchWrap();
        llp.setMargins(0, Ui.dp(this, 2), 0, Ui.dp(this, 8));
        sheet.body.addView(list, llp);

        final String[] chatKey = {"problem_" + cur[0].id};
        // 等待态：录音后等转录、或等 Agent 回复时，先摆一个转圈，结果回来自动换成文字
        final boolean[] busy = {false};
        final String[] busyLabel = {"思考中"};
        final java.util.function.BiConsumer<String, Boolean>[] askRef = new java.util.function.BiConsumer[1];
        // 已点过的选项：只记高亮，不清空整批
        final java.util.Set<String> selectedOpt = new java.util.HashSet<>();

        final Runnable renderMsgs = () -> {
            list.removeAllViews();
            java.util.List<String[]> all = AgentDb.get(this).messagesFor(chatKey[0]);
            final String key = chatKey[0];
            // 历史批次：按存档锚点插回当初出现的位置（暗色，不可点）
            java.util.List<java.util.Map<String, Object>> hist = loadOptionHistory(key);
            int hi = 0;
            // 旧格式批次没有锚点：按存档顺序对应到各自那条 user 回答前（最后一条是当前轮，跳过）
            int[] legacyMap = legacyAnchors(hist, all);
            for (int i = 0; i < all.size(); i++) {
                while (hi < hist.size() && anchorOf(hist.get(hi), legacyMap, hi) == i) {
                    @SuppressWarnings("unchecked")
                    java.util.List<String> batch = (java.util.List<String>) hist.get(hi).get("opts");
                    for (String o : batch)
                        list.addView(socraticOptionRow(o, false, true, null));
                    hi++;
                }
                String[] m = all.get(i);
                list.addView(chatBubbleRow("user".equals(m[0]), m[1]));
            }
            if (busy[0]) {
                LinearLayout wait = Ui.row(this);
                wait.setGravity(Gravity.START);
                LinearLayout b = Ui.thinking(this, busyLabel[0]);
                LinearLayout.LayoutParams wlp = Ui.matchWrap();
                wlp.setMargins(0, Ui.dp(this, 4), Ui.dp(this, 40), 0);
                wait.addView(b, wlp);
                list.addView(wait);
            }
            // 旧格式/无锚点批次兜底放末尾
            for (; hi < hist.size(); hi++) {
                @SuppressWarnings("unchecked")
                java.util.List<String> batch = (java.util.List<String>) hist.get(hi).get("opts");
                for (String o : batch)
                    list.addView(socraticOptionRow(o, false, true, null));
            }
            // 当前批次常驻渲染：等回复转圈也不把整批刷掉
            for (final String opt : loadSocraticOptions(key)) {
                list.addView(socraticOptionRow(opt, selectedOpt.contains(opt), false, v -> {
                    selectedOpt.add(opt);
                    if (askRef[0] != null) askRef[0].accept(opt, false);
                }));
            }
            sheet.scrollToBottom();
        };

        // 切到某道题（含初次打开）：更新标题/对话键，空历史时补一句开场
        final Runnable loadProblem = () -> {
            subView[0].setText(shortTitle(cur[0]));
            chatKey[0] = "problem_" + cur[0].id;
            AgentDb.get(this).dedupeMessages(chatKey[0]);
            if (AgentDb.get(this).messagesFor(chatKey[0]).isEmpty()) {
                String opening = cur[0].opening == null ? "" : cur[0].opening.trim();
                AgentDb.get(this).addMessage(chatKey[0], opening.isEmpty() ? "sys" : "agent",
                        opening.isEmpty()
                                ? "开始：" + shortTitle(cur[0]) + " · " + masteryLabel(cur[0].mastery)
                                : opening);
            }
            renderMsgs.run();
        };
        loadProblem.run();

        final java.util.function.BiConsumer<String, Boolean> askSocratic = (text, saved) -> {
            final AgentDb.ProblemRow turnProb = cur[0];
            final String turnKey = chatKey[0];
            final long problemId = turnProb.id;
            // 选项不再作答即清空：点过的选项只变色，整批保留在界面上
            if (!saved) AgentDb.get(this).addMessage(turnKey, "user", text);
            busy[0] = true;
            busyLabel[0] = "思考中";
            renderMsgs.run();
            new Thread(() -> {
                try {
                    LlmClient.tagFeature = "socratic";
                    LlmClient.tagProject = label;
                    String out = LlmClient.chatJson(LlmConfig.baseUrl(HomeActivity.this),
                            LlmConfig.apiKey(HomeActivity.this), LlmConfig.model(HomeActivity.this),
                            socraticSystem(), socraticUser(turnProb, turnKey));
                    org.json.JSONObject res = parseSocratic(out);
                    String reply = res.optString("reply", "（没收到回复）");
                    int mastery = res.optInt("mastery", turnProb.mastery);
                    boolean passed = res.optBoolean("passed", false);
                    boolean skip = res.optBoolean("skip", false);
                    org.json.JSONArray skillsArr = res.optJSONArray("skills");
                    if (skillsArr != null && skillsArr.length() > 0) {
                        db.setProblemSkills(problemId, skillsArr.toString());   // 子知识点写回题库
                    }
                    AgentDb.get(this).addMessage(turnKey, "agent", reply);
                    boolean judgedPass = passed || mastery >= 4;
                    saveSocraticOptions(turnKey, (judgedPass || skip)
                            ? null : res.optJSONArray("options"));
                    AgentDb.ProblemRow next = null;
                    if (skip) {
                        next = db.skipProblem(track, problemId);
                        AgentDb.get(this).addMessage(turnKey, "sys",
                                "已跳过" + (next != null ? " → 下一题：" + next.title : "，暂无下一题"));
                        pushInterviewNow();
                    } else if (passed || mastery >= 4) {
                        int finalM = Math.max(mastery, 4);
                        boolean firstPass = turnProb.mastery < 4;
                        db.setProblemMastery(problemId, finalM);
                        if (firstPass) {
                            syncProblemToTasks(track, problemId);
                            next = db.advanceProblem(track, problemId);
                            // 不自动跳题：先让用户看完最后一条回复，再自己决定
                            AgentDb.get(this).addMessage(turnKey, "sys",
                                    "✅ 已掌握（" + finalM + "/5）· 长按卡片可标记「认为已完成」"
                                            + (next != null ? "；下一题是「" + next.title + "」" : ""));
                            pushInterviewNow();
                        }
                    }
                    final AgentDb.ProblemRow pn = next;
                    runOnUiThread(() -> {
                        busy[0] = false;
                        // 只有用户主动「跳过」才换题；掌握时留在原地看最后一条回复
                        if (skip && pn != null) {
                            cur[0] = pn;
                            loadProblem.run();
                        } else {
                            renderMsgs.run();
                            rebuildDynamicStack();
                            reloadTodoCard();
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        busy[0] = false;
                        AgentDb.get(this).addMessage(turnKey, "sys",
                                "（请求失败：" + e.getMessage() + "，再点一次选项或打字重发）");
                        renderMsgs.run();
                        Notify.show(this, "评估失败：" + e.getMessage());
                    });
                }
            }, "socratic-eval").start();
        };
        askRef[0] = askSocratic;

        // 录音转录 → 进对话（不是动态）
        final android.content.BroadcastReceiver chatRx = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context c, Intent i) {
                if (i == null || !chatKey[0].equals(i.getStringExtra("key"))) return;
                String t = i.getStringExtra("text");
                busy[0] = false;
                if (t != null && !t.trim().isEmpty()) askSocratic.accept(t.trim(), true);
            }
        };
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(chatRx, new android.content.IntentFilter("com.example.helloworld.CHAT_TRANSCRIPT"),
                    android.content.Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(chatRx, new android.content.IntentFilter("com.example.helloworld.CHAT_TRANSCRIPT"));
        }
        sheet.dialog.setOnDismissListener(d -> {
            try {
                unregisterReceiver(chatRx);
            } catch (Exception ignored) {
            }
            reloadTodoCard();
            rebuildDynamicStack();
        });

        Composer c = new Composer(this, "长按说话，或打字回答", new Composer.Host() {
            @Override
            public void onSubmit(String text) {
                askSocratic.accept(text, false);
            }

            @Override
            public void onSubmitImage(String text, Uri imageUri) {
                Notify.show(HomeActivity.this, "正在识别图片…");
                new Thread(() -> {
                    try {
                        String dataUrl = LlmClient.encodeImageDataUrl(HomeActivity.this, imageUri);
                        String ocr = LlmClient.chatVision(
                                LlmConfig.baseUrl(HomeActivity.this),
                                LlmConfig.apiKey(HomeActivity.this),
                                LlmConfig.model(HomeActivity.this),
                                "请提取图片中的文字、公式或解题步骤，用简洁文本输出。",
                                text == null || text.isEmpty() ? "请识别图片内容" : text, dataUrl);
                        String combined = (text == null || text.isEmpty() ? "" : text + "\n") + "[图片识别]\n" + ocr;
                        runOnUiThread(() -> askSocratic.accept(combined, false));
                    } catch (Exception e) {
                        runOnUiThread(() -> Notify.show(HomeActivity.this, "图片识别失败：" + e.getMessage()));
                    }
                }, "socratic-img").start();
            }

            @Override
            public void onRecordStart() {
                getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                        .edit().putString("chat_capture_key", chatKey[0]).apply();
                startServiceSafely(new Intent(HomeActivity.this, AudioService.class)
                        .setAction(AudioService.ACTION_START_RECORDING));
            }

            @Override
            public void onRecordStop(boolean send) {
                if (!send) {
                    getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                            .edit().remove("chat_capture_key").apply();
                } else {
                    busy[0] = true;
                    busyLabel[0] = "转录中";
                    renderMsgs.run();
                }
                startServiceSafely(new Intent(HomeActivity.this, AudioService.class)
                        .setAction(send ? AudioService.ACTION_STOP_RECORDING : AudioService.ACTION_DISCARD));
            }
        });
        c.setOverlayHost(sheet.dialog.getWindow() == null ? null
                : sheet.dialog.getWindow().getDecorView().findViewById(android.R.id.content));
        sheet.actions.addView(c.bar);
        sheet.setTypingGuard(c::isTyping, c::blur);
        sheet.fullscreen();
        sheet.show();
    }

    private String shortTitle(AgentDb.ProblemRow p) {
        String t = p.title == null ? "" : p.title;
        if (p.number != null && !p.number.isEmpty()) t = "#" + p.number + " " + t;
        if (t.length() > 24) t = t.substring(0, 24) + "…";
        return t;
    }

    private String socraticSystem() {
        return "你是我的面试陪练，用苏格拉底式提问帮我真正掌握眼前这道题。"
                + "先定义再推导：任何符号、输入输出、前提，都先让我说清楚，再让我推导。\n"
                + "规则：\n"
                + "1. 一次只问一个最关键的问题，问完立刻停，不要给提示或答案。\n"
                + "1b. 公式一律用 $...$ 包裹（LaTeX，如 $\\frac{a}{b}$、$x_t=\\sqrt{\\bar\\alpha_t}x_0$，"
                + "不要用 $$ 或代码块包公式）；代码和伪代码用 ``` 围栏。这两条决定手机上能不能排版。\n"
                + "2. 严格给掌握度打分（0-5）：0=没概念 1=听过 2=能看懂 3=需要帮助才能做 4=能独立做对 5=能给别人讲清并处理边界。\n"
                + "3. 只有我连续 2 次以上独立答对（至少一次无提示复述）才升一级；答错不直接给答案，用更窄的问题逼出矛盾。\n"
                + "4. 达到 4/5 即判定掌握，此时给一句简短总结。\n"
                + "5. 我说「跳过」「换一题」「下一题」时，不要继续追问，skip 置 true。\n"
                + "6. 把这题拆成 3-5 个相关子知识点（比如线性代数、高斯分布、softmax、梯度），逐个给 0-5 掌握度；\n"
                + "   只给这题真正用到的，不要凑数；没有把握的给 0。\n"
                + "7. 每一问都给 2-4 个选项让我挑，用「选」代替「打」：选项是我下一步该走的判断或做法，"
                + "短句、每条不超过 18 字，一个方向正确、其余是这个题最容易踩的误区；"
                + "不要标注哪个对、不要用 A/B/C 前缀、不要把正确答案写在 reply 里。\n"
                + "8. 我选了之后再判对错：选错就用更窄的一问继续逼，选对就再给下一批选项，直到掌握。\n"
                + "只输出一个 json 对象，不要多余文字：{\"reply\":\"你对我说的话（1-3 句中文）\","
                + "\"options\":[\"下一步选项1\",\"下一步选项2\"],"
                + "\"mastery\":0到5的整数,\"passed\":true或false,\"skip\":true或false,"
                + "\"skills\":[{\"name\":\"子知识点名\",\"level\":0到5的整数}]}\n"
                + "options 给 2-4 条；确实不适合选择题（比如要我自己复述完整推导）时给空数组。";
    }

    private String socraticUser(AgentDb.ProblemRow cur, String chatKey) {
        java.util.List<String[]> msgs = AgentDb.get(this).messagesFor(chatKey);
        int start = Math.max(0, msgs.size() - 20);
        StringBuilder hist = new StringBuilder();
        for (int i = start; i < msgs.size(); i++) {
            String[] m = msgs.get(i);
            hist.append("user".equals(m[0]) ? "我：" : "你：").append(m[1]).append("\n");
        }
        String title = cur.title == null ? "" : cur.title;
        if (cur.number != null && !cur.number.isEmpty()) title = "#" + cur.number + " " + title;
        return "题目：" + title
                + "\n考点：" + (cur.keypoint == null ? "" : cur.keypoint)
                + "\n\n题面：\n" + (cur.statement == null ? "" : cur.statement)
                + "\n\n对话历史（含我刚刚说的话）：\n" + hist;
    }

    private static String socOptKey(String chatKey) {
        return "soc_opt_" + chatKey;
    }

    private void saveSocraticOptions(String chatKey, org.json.JSONArray opts) {
        archiveOptionBatch(chatKey);   // 上一批压入历史日志，旧批次不再丢
        if (opts == null || opts.length() == 0) {
            getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                    .edit().remove(socOptKey(chatKey)).apply();
            return;
        }
        getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .edit().putString(socOptKey(chatKey), opts.toString()).apply();
    }

    /** 把当前批次存档到历史日志（只增，最多 30 批），并记下它该插回的消息位置（最后一条 user 消息前）。 */
    private void archiveOptionBatch(String chatKey) {
        String cur = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .getString(socOptKey(chatKey), "");
        if (cur == null || cur.isEmpty()) return;
        try {
            java.util.List<String[]> msgs = AgentDb.get(this).messagesFor(chatKey);
            int anchor = msgs.size();   // 兜底：没有 user 消息就放末尾
            for (int k = msgs.size() - 1; k >= 0; k--) {
                if ("user".equals(msgs.get(k)[0])) { anchor = k; break; }
            }
            org.json.JSONArray hist = new org.json.JSONArray(
                    getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                            .getString("soc_hist_" + chatKey, "[]"));
            org.json.JSONObject entry = new org.json.JSONObject();
            entry.put("anchor", anchor);
            entry.put("opts", new org.json.JSONArray(cur));
            hist.put(entry);
            while (hist.length() > 30) hist.remove(0);
            getSharedPreferences("audio_agent_options", MODE_PRIVATE).edit()
                    .putString("soc_hist_" + chatKey, hist.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 历史批次（暗色展示，不可点）。每项含 anchor（插回位置，-1/越界表示放末尾）与 opts。 */
    @SuppressWarnings("unchecked")
    private java.util.List<java.util.Map<String, Object>> loadOptionHistory(String chatKey) {
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        String raw = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .getString("soc_hist_" + chatKey, "[]");
        try {
            org.json.JSONArray hist = new org.json.JSONArray(raw);
            for (int i = 0; i < hist.length(); i++) {
                org.json.JSONObject entry = hist.optJSONObject(i);
                org.json.JSONArray batch;
                int anchor;
                if (entry != null) {
                    anchor = entry.optInt("anchor", -1);
                    batch = entry.optJSONArray("opts");
                } else {
                    anchor = -1;
                    batch = hist.optJSONArray(i);
                }
                if (batch == null) continue;
                java.util.List<String> l = new java.util.ArrayList<>();
                for (int j = 0; j < batch.length(); j++) l.add(batch.optString(j, ""));
                java.util.Map<String, Object> e = new java.util.HashMap<>();
                e.put("anchor", anchor);
                e.put("opts", l);
                out.add(e);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private java.util.List<String> loadSocraticOptions(String chatKey) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String raw = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .getString(socOptKey(chatKey), "");
        if (raw == null || raw.isEmpty()) return out;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                String t = arr.optString(i, "").trim();
                if (!t.isEmpty()) out.add(t);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void clearSocraticOptions(String chatKey) {
        getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .edit().remove(socOptKey(chatKey)).apply();
    }

    /** 给每个历史条目算渲染锚点：有 anchor 用 anchor（越界兜底末尾）；旧格式按选项内容匹配到对应 user 回答前。 */
    private static int[] legacyAnchors(java.util.List<java.util.Map<String, Object>> hist,
                                      java.util.List<String[]> all) {
        int[] out = new int[hist.size()];
        int cursor = 0;   // 从这条消息往后找配对
        for (int h = 0; h < hist.size(); h++) {
            int a = (Integer) hist.get(h).get("anchor");
            if (a >= 0) {
                out[h] = a < all.size() ? a : all.size();
                continue;
            }
            @SuppressWarnings("unchecked")
            java.util.List<String> batch =
                    (java.util.List<String>) hist.get(h).get("opts");
            int found = -1;
            for (int k = cursor; k < all.size(); k++) {
                if (!"user".equals(all.get(k)[0])) continue;
                if (batchMatches(batch, all.get(k)[1])) { found = k; break; }
            }
            out[h] = found >= 0 ? found : all.size();
            if (found >= 0) cursor = found + 1;
        }
        return out;
    }

    /** 用户回答和本批某个选项归一化后互相包含，就算配对上了。 */
    private static boolean batchMatches(java.util.List<String> batch, String userText) {
        String u = normOpt(userText);
        if (u.isEmpty()) return false;
        for (String o : batch) {
            String oo = normOpt(o);
            if (!oo.isEmpty() && (u.contains(oo) || oo.contains(u))) return true;
        }
        return false;
    }

    private static String normOpt(String s) {
        if (s == null) return "";
        return TexText.toUnicode(s.replace("$", "")).replaceAll("\\s+", "").toLowerCase();
    }

    private static int anchorOf(java.util.Map<String, Object> entry, int[] legacyMap, int hi) {
        return legacyMap[hi];
    }

    /** 锚点归一化：-1（旧格式）或越界 → 用兜底位置。 */
    private static int normalizeAnchor(int anchor, int fallback) {
        return anchor < 0 ? fallback : anchor;
    }

    /** 选项行：竖排的窄按钮。selected=已选中点亮；dim=历史批次暗色不可点；click 为空则不可点。 */
    private View socraticOptionRow(final String text, boolean selected, boolean dim, View.OnClickListener click) {
        final int fg = dim ? 0xFF5A6472 : selected ? 0xFF7FA3E0 : 0xFFD5E4D9;
        TextView chip = Ui.tv(this, "", 12, fg);
        // 整条只有公式（$…$）时，位图渲染容易变空白，直接走 Unicode 兜底保证可读
        String trimmed = text == null ? "" : text.trim();
        boolean pureMath = trimmed.startsWith("$") && trimmed.endsWith("$")
                && trimmed.indexOf('$', 1) == trimmed.length() - 1;
        if (pureMath) {
            chip.setText(TexText.toUnicode(trimmed.replace("$", "")));
        } else {
            // 选项文本走 RichText 直接渲染（不过 prettify：它会把 $…$ 里的 ^ 当普通上标拆坏）
            chip.setText(RichText.of(text, fg, this::openMathSheet));
        }
        chip.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        chip.setBackground(dim
                ? Ui.round(this, 12, 0xFF12161D, 0xFF1E242E)
                : selected
                        ? Ui.round(this, 12, 0xFF1C2E42, 0xFF4F8CFF)
                        : Ui.round(this, 12, 0xFF16202E, 0xFF2A3A55));
        if (click != null) chip.setOnClickListener(v -> {
            // 即时点亮选中态；不清空、不重绘，整批选项保留
            chip.setTextColor(0xFF7FA3E0);
            chip.setBackground(Ui.round(this, 12, 0xFF1C2E42, 0xFF4F8CFF));
            click.onClick(v);
        });
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.START);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.setMargins(0, Ui.dp(this, 5), Ui.dp(this, 40), 0);
        row.addView(chip, lp);
        return row;
    }

    private org.json.JSONObject parseSocratic(String out) {
        org.json.JSONObject res = new org.json.JSONObject();
        if (out == null) return res;
        try {
            res = new org.json.JSONObject(out.trim());
        } catch (Exception e) {
            try {
                int a = out.indexOf('{');
                int b = out.lastIndexOf('}');
                if (a >= 0 && b > a) res = new org.json.JSONObject(out.substring(a, b + 1));
            } catch (Exception ignored) {
            }
        }
        return res;
    }

    private void pushInterviewNow() {
        if (!TaskHub.configured(this)) return;
        new Thread(() -> {
            try {
                TaskHub.pushInterviewProgress(this, AgentDb.get(this).interviewProgressJson().toString());
            } catch (Exception ignored) {
            }
        }, "interview-push").start();
    }

    /** 完整任务管理（全屏面板）。 */
    private void openTaskSheet() {
        final UiSheet sheet = UiSheet.create(this);
        sheet.body.addView(Ui.tv(this, "任务", 15, Ui.TEXT));
        final LinearLayout list = Ui.col(this);
        sheet.body.addView(list, Ui.matchWrap());

        final int[] weekShift = {0};   // 0 = 最近 7 天，1 = 再往前 7 天…

        final Runnable[] render = new Runnable[1];
        render[0] = () -> {
            list.removeAllViews();
            java.util.List<AgentDb.TodoRow> mains = AgentDb.get(this).mainTasks(200);
            java.util.List<AgentDb.TodoRow> active = new java.util.ArrayList<>();
            java.util.List<AgentDb.TodoRow> done = new java.util.ArrayList<>();
            for (AgentDb.TodoRow r : mains) {
                if ("done".equals(r.status)) done.add(r); else active.add(r);
            }
            for (AgentDb.TodoRow r : active) list.addView(taskTree(r, 0));
            if (!done.isEmpty()) {
                boolean show = doneExpanded;
                TextView dh = Ui.tv(this, (show ? "▾ " : "▸ ") + "已完成 " + done.size(), 11, Ui.DIM);
                dh.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
                dh.setOnClickListener(v -> {
                    doneExpanded = !show;
                    render[0].run();
                });
                list.addView(dh);
                if (show) for (AgentDb.TodoRow r : done) list.addView(taskTree(r, 0));
            }
        };
        // 面板里的每次改动都顺手重算总账卡，不用等关掉面板
        taskRefresh = () -> {
            render[0].run();
            reloadTodoCard();
        };
        taskRefresh.run();
        sheet.fullscreen();
        sheet.dialog.setOnDismissListener(d -> reloadTodoCard());
        sheet.show();
    }



    /** Super Agent 看板：显示最近一轮对话，点开看完整历史。 */
    /** Super Agent 整页：最近对话流。 */
    /** Agent 页：按时间正序（旧在上、新在下），底部贴一条活的「转录中 / 整理中」气泡。 */
    private View buildAgentPage() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        agentScroll = sv;

        LinearLayout v = Ui.col(this);
        v.setPadding(0, 0, 0, Ui.dp(this, 16));

        agentList = Ui.col(this);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.setMargins(0, Ui.dp(this, 6), 0, 0);
        v.addView(agentList, llp);

        agentLiveBox = Ui.col(this);
        v.addView(agentLiveBox, Ui.matchWrap());

        sv.addView(v);
        renderAgentPage();
        return sv;
    }

    /** 从库里重排整页；尾部再接上当前的等待态。 */
    private void renderAgentPage() {
        if (agentList == null) return;
        new Thread(() -> {
            java.util.List<org.json.JSONObject> notes = new java.util.ArrayList<>();
            try {
                notes = AgentDb.get(this).recentNotesJson(60);
            } catch (Exception ignored) {
            }
            final java.util.List<org.json.JSONObject> ns = notes;
            runOnUiThread(() -> {
                if (agentList == null) return;
                agentList.removeAllViews();
                String demo0 = getIntent() == null ? null : getIntent().getStringExtra("demo");
                if (demo0 != null) agentList.addView(conversationRow(demoFeed()));
                // recentNotesJson 是新→旧，倒着遍历才是「从上往下读」
                for (int i = ns.size() - 1; i >= 0; i--) {
                    org.json.JSONObject n = ns.get(i);
                    Feed f = new Feed();
                    f.kind = 0;
                    f.ts = n.optLong("created");
                    f.body = n.optString("text", "");
                    f.reply = n.optString("reply", "");
                    f.wav = n.optString("wav", "");
                    f.title = n.optString("summary", "");
                    agentList.addView(conversationRow(f));
                }
                if (ns.isEmpty() && demo0 == null) {
                    agentList.addView(Ui.tv(this, "在下面的输入框说一句，或长按录音", 12, Ui.DIM));
                }
                renderAgentLive();
                scrollAgentBottom();
            });
        }, "agent-page").start();
    }

    /** 尾部等待态：录音一停就出现转圈，转录完变成「你刚说的那句 + 整理中」。 */
    private void renderAgentLive() {
        if (agentLiveBox == null) return;
        agentLiveBox.removeAllViews();
        agentLive = null;
        agentLiveBox.setVisibility(agentLiveKind == 0 ? View.GONE : View.VISIBLE);
        if (agentLiveKind == 0) return;

        if (agentLiveText != null && !agentLiveText.trim().isEmpty()) {
            Feed f = new Feed();
            f.kind = 0;
            f.ts = System.currentTimeMillis();
            f.body = agentLiveText;
            f.reply = "";
            f.title = "";
            agentLiveBox.addView(conversationRow(f));
        }
        agentLive = Ui.live(this, agentLiveKind == 1 ? "正在转录…" : "正在整理…");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, Ui.dp(this, 4), 0, 0);
        agentLiveBox.addView(agentLive, lp);
        scrollAgentBottom();
    }

    private void scrollAgentBottom() {
        if (agentScroll == null) return;
        agentScroll.post(() -> agentScroll.fullScroll(View.FOCUS_DOWN));
        agentScroll.postDelayed(() -> {
            if (agentScroll != null) agentScroll.fullScroll(View.FOCUS_DOWN);
        }, 120);
    }

    /** 结束等待态（成功或失败都走这里）。 */
    private void endAgentLive() {
        agentLiveKind = 0;
        agentLiveText = "";
        ui.removeCallbacks(agentLiveWatchdog);
    }

    /** 进/更新 Agent 页的等待态：切 tab、挂转圈、起看门狗。 */
    private void startAgentLive(int kind, String text) {
        agentLiveKind = kind;
        agentLiveText = text;
        if (tab != TAB_AGENT) switchTab(TAB_AGENT);
        else renderAgentLive();
        ui.removeCallbacks(agentLiveWatchdog);
        ui.postDelayed(agentLiveWatchdog, 90_000);
    }

    private final Runnable agentLiveWatchdog = () -> {
        if (agentLiveKind == 0) return;
        endAgentLive();
        if (tab == TAB_AGENT) renderAgentPage();
        Notify.show(this, "没等到转录结果，去「录音」页看看");
    };

    /** 调试用：-e demo 1 插长消息（验折叠），-e demo math 插公式 + 代码（验渲染）。 */
    private Feed demoFeed() {
        String mode = getIntent() == null ? "" : getIntent().getStringExtra("demo");
        Feed f = new Feed();
        f.kind = 0;
        f.ts = System.currentTimeMillis();
        if ("math".equals(mode)) {
            f.body = "验证公式和代码";
            f.reply = "## 正态分布的密度\n\n"
                    + "$$\n"
                    + "f(x) = \\frac{1}{\\sqrt{2\\pi\\sigma^2}}\\,"
                    + "e^{-\\frac{(x-\\mu)^2}{2\\sigma^2}}\n"
                    + "$$\n"
                    + "行内写法 $\\alpha + \\beta = \\gamma$ 也应该变。\n"
                    + "```python\n"
                    + "import sys\n"
                    + "print(sys.argv[1])\n"
                    + "```";
            return f;
        }
        f.body = "验证一下这条很长的消息";
        StringBuilder sb = new StringBuilder();
        sb.append("## 长消息折叠测试\n");
        sb.append("这是一段会超过六行的正文，用来确认默认收起到六行。\n");
        for (int i = 1; i <= 10; i++) {
            sb.append("第 ").append(i).append(" 行：折叠之后这一行应该看不见。\n");
        }
        sb.append("\n$$\n\\int_0^\\infty e^{-x^2}\\,dx = \\frac{\\sqrt{\\pi}}{2}\n$$\n");
        sb.append("公式上方这段应该被截断，展开后能看到公式。");
        f.reply = sb.toString();
        return f;
    }

    private View buildSuperAgentCard() {
        LinearLayout card = Ui.col(this);
        card.setBackground(Ui.round(this, 20, Ui.CARD, Ui.STROKE));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.tv(this, "Super Agent", 13.5f, 0xFFDFE3EA),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(head);

        final LinearLayout body = Ui.col(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        blp.setMargins(0, Ui.dp(this, 8), 0, 0);
        card.addView(body, blp);

        new Thread(() -> {
            java.util.List<org.json.JSONObject> notes = new java.util.ArrayList<>();
            try {
                notes = AgentDb.get(this).recentNotesJson(3);
            } catch (Exception ignored) {
            }
            final java.util.List<org.json.JSONObject> fnotes = notes;
            runOnUiThread(() -> {
                body.removeAllViews();
                if (fnotes.isEmpty()) {
                    body.addView(Ui.tv(this, "在下面说一句，或长按录音", 11.5f, Ui.DIM));
                }
                for (int i = fnotes.size() - 1; i >= 0; i--) {
                    org.json.JSONObject n = fnotes.get(i);
                    Feed f = new Feed();
                    f.kind = 0;
                    f.ts = n.optLong("created");
                    f.body = n.optString("text", "");
                    f.reply = n.optString("reply", "");
                    f.wav = n.optString("wav", "");
                    f.title = n.optString("summary", "");
                    body.addView(conversationRow(f));
                }
            });
        }, "sa-card").start();

        card.setOnClickListener(v -> openSuperAgentFull());
        return card;
    }

    /** 打开完整对话（整页）。 */
    private void openSuperAgentFull() {
        final UiSheet sheet = UiSheet.create(this);

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.tv(this, "‹", 22, Ui.ACCENT);
        back.setPadding(0, 0, Ui.dp(this, 10), 0);
        back.setOnClickListener(v -> sheet.dialog.dismiss());
        head.addView(back);
        TextView title = Ui.tv(this, "Super Agent", 17, Ui.TEXT);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        head.addView(title, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sheet.body.addView(head, Ui.matchWrap());

        final LinearLayout list = Ui.col(this);
        sheet.body.addView(list, Ui.matchWrap());

        final Runnable[] render = new Runnable[1];
        render[0] = () -> new Thread(() -> {
            int limit = superShowAll ? 500 : 30;
            java.util.List<org.json.JSONObject> notes = new java.util.ArrayList<>();
            try {
                notes = AgentDb.get(this).recentNotesJson(limit);
            } catch (Exception ignored) {
            }
            final java.util.List<org.json.JSONObject> ns = notes;
            final boolean more = !superShowAll && ns.size() >= limit;
            runOnUiThread(() -> {
                list.removeAllViews();
                if (more) {
                    TextView lm = Ui.tv(this, "▲ 加载更早的对话", 11, Ui.ACCENT);
                    lm.setGravity(Gravity.CENTER);
                    lm.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 8));
                    lm.setOnClickListener(v -> {
                        superShowAll = true;
                        render[0].run();
                    });
                    list.addView(lm);
                }
                for (int i = ns.size() - 1; i >= 0; i--) {
                    org.json.JSONObject n = ns.get(i);
                    Feed f = new Feed();
                    f.kind = 0;
                    f.ts = n.optLong("created");
                    f.body = n.optString("text", "");
                    f.reply = n.optString("reply", "");
                    f.wav = n.optString("wav", "");
                    f.title = n.optString("summary", "");
                    list.addView(conversationRow(f));
                }
                sheet.scrollToBottom();
            });
        }, "sa-full").start();
        render[0].run();

        Composer c = new Composer(this, "跟 Super Agent 说一句", new Composer.Host() {
            @Override public void onSubmit(String text) {
                submitComposer(text);
                new android.os.Handler(getMainLooper()).postDelayed(render[0], 1200);
            }
            @Override public void onSubmitImage(String text, Uri imageUri) {
                submitImageComposer(text, imageUri);
                new android.os.Handler(getMainLooper()).postDelayed(render[0], 2000);
            }
            @Override public void onRecordStart() {
                startServiceSafely(new Intent(HomeActivity.this, AudioService.class)
                        .setAction(AudioService.ACTION_START_RECORDING));
            }
            @Override public void onRecordStop(boolean send) {
                startServiceSafely(new Intent(HomeActivity.this, AudioService.class)
                        .setAction(send ? AudioService.ACTION_STOP_RECORDING : AudioService.ACTION_DISCARD));
                new android.os.Handler(getMainLooper()).postDelayed(render[0], 3000);
            }
        });
        c.setOverlayHost(sheet.dialog.getWindow() == null ? null
                : sheet.dialog.getWindow().getDecorView().findViewById(android.R.id.content));
        sheet.actions.addView(c.bar);

        sheet.fullscreen();
        sheet.show();
    }





    /** 大号热量卡：本周合计 + 每日柱状 + 最近几条记录。 */
    private View buildBigCalorieCard(final String id) {
        LinearLayout card = Ui.col(this);
        card.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setBackground(Ui.round(this, 20, Ui.CARD, Ui.STROKE));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));
        card.setClickable(true);
        card.setOnClickListener(v -> openHeatSheet());

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.tv(this, "本周热量", 13.5f, 0xFFDFE3EA),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView waterView = Ui.tv(this, String.format(java.util.Locale.CHINA,
                "💧 %.1fL", lastWaterMl / 1000.0), 11, 0xFF4FC3F7);
        waterView.setSingleLine(true);
        waterView.setPadding(Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 6), Ui.dp(this, 2));
        waterView.setBackground(Ui.round(this, 999, 0xFF14222E));
        waterView.setOnClickListener(v -> {
            long tapAt = android.os.SystemClock.elapsedRealtime();
            if (tapAt - lastWaterTapMs < 1500) return;   // 防止一次点击触发多次
            lastWaterTapMs = tapAt;
            AgentDb.LedgerEvent e = new AgentDb.LedgerEvent();
            e.type = "water";
            e.value = 250;
            e.unit = "ml";
            e.label = "喝水";
            e.estimated = false;
            e.ts = System.currentTimeMillis();
            java.util.List<AgentDb.LedgerEvent> one = new java.util.ArrayList<>();
            one.add(e);
            try {
                AgentDb.get(this).addLedgerEvents("quick_water", one);
                double now = AgentDb.get(this).waterToday();
                lastWaterMl = now;
                waterView.setText(String.format(java.util.Locale.CHINA, "💧 %.1fL", now / 1000.0));
                Notify.show(this, "已记 250ml", Notify.OK);
            } catch (Throwable t) {
                Notify.show(this, "记录失败：" + t.getMessage(), Notify.WARN);
            }
        });
        head.addView(waterView);
        card.addView(head);



        // 折线图
        final BarChartView chart = new BarChartView(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        clp.setMargins(0, Ui.dp(this, 8), 0, 0);
        card.addView(chart, clp);

        // 图例
        LinearLayout legend = Ui.row(this);
        legend.setGravity(Gravity.CENTER_VERTICAL);
        String[] names = {"早", "中", "晚", "基础", "运动"};
        int[] cols = {MEAL_EARLY, MEAL_MID, MEAL_LATE, 0xFF8A5A64, 0xFFE5677A};
        for (int i = 0; i < names.length; i++) {
            View dot = new View(this);
            dot.setBackground(Ui.round(this, 3, cols[i]));
            LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(Ui.dp(this, 8), Ui.dp(this, 8));
            dl.setMarginStart(i == 0 ? 0 : Ui.dp(this, 9));
            dl.setMarginEnd(Ui.dp(this, 5));
            legend.addView(dot, dl);
            legend.addView(Ui.tv(this, names[i], 10.5f, Ui.DIM));
        }
        card.addView(legend, Ui.matchWrap());

        // 三大营养素进度
        final LinearLayout macroBox = Ui.col(this);
        LinearLayout.LayoutParams mlp = Ui.matchWrap();
        mlp.setMargins(0, Ui.dp(this, 10), 0, 0);
        card.addView(macroBox, mlp);

        new Thread(() -> {
            try {
                final java.util.List<org.json.JSONObject> meals = AgentDb.get(this).mealTotals(7);
                final String[] labels = new String[meals.size()];
                final double[][] series = new double[3][meals.size()];
                final double[] baseArr = new double[meals.size()];
                final double[] exArr = new double[meals.size()];
                double total = 0;
                for (int i = 0; i < meals.size(); i++) {
                    org.json.JSONObject m = meals.get(i);
                    labels[i] = m.optString("date", "").substring(8);
                    series[0][i] = m.optDouble("b", 0);
                    series[1][i] = m.optDouble("l", 0);
                    series[2][i] = m.optDouble("d", 0);
                    baseArr[i] = Body.bmr();
                    exArr[i] = m.optDouble("out", 0);
                    total += series[0][i] + series[1][i] + series[2][i];
                }
                final double t = total;
                runOnUiThread(() -> {
                    chart.setData(labels, series, baseArr, exArr);
                    macroBox.removeAllViews();
                    double[][] byMeal = AgentDb.get(this).macrosTodayByMeal();
                    double water = AgentDb.get(this).waterToday();
                    lastWaterMl = water;
                    waterView.setText(String.format(java.util.Locale.CHINA, "💧 %.1fL", water / 1000.0));

                    LinearLayout r1 = Ui.row(this);
                    r1.addView(metricCell("蛋白",
                                    new double[]{byMeal[0][0], byMeal[1][0], byMeal[2][0]},
                                    Body.proteinG(), false),
                            cellLp(true));
                    r1.addView(metricCell("碳水",
                                    new double[]{byMeal[0][1], byMeal[1][1], byMeal[2][1]},
                                    Body.carbG(), false),
                            cellLp(false));
                    macroBox.addView(r1);

                    LinearLayout r2 = Ui.row(this);
                    LinearLayout.LayoutParams r2lp = Ui.matchWrap();
                    r2lp.setMargins(0, Ui.dp(this, 8), 0, 0);
                    r2.addView(metricCell("脂肪",
                                    new double[]{byMeal[0][2], byMeal[1][2], byMeal[2][2]},
                                    Body.fatG(), false),
                            cellLp(true));
                    double todayB = 0, todayL = 0, todayD = 0;
                    for (org.json.JSONObject m : meals) {
                        if (m.optString("date", "").equals(todayDateKey())) {
                            todayB = m.optDouble("b", 0);
                            todayL = m.optDouble("l", 0);
                            todayD = m.optDouble("d", 0);
                        }
                    }
                    r2.addView(metricCell("热量", new double[]{todayB, todayL, todayD},
                            Body.targetKcal(), false), cellLp(false));
                    macroBox.addView(r2, r2lp);
                });
            } catch (Exception ignored) {
            }
        }, "big-calorie").start();
        return card;
    }

    /**
     * 热量详情：今日摄入 → 食物明细（一天一张卡，上下翻）→ 本周趋势 → 专家建议。
     *
     * 这一页的配色规则：深炭黑底，主数字亮白等宽；全页只有两个彩色
     * —— 薄荷绿（进度 / 选中 / 可点）× 柔珊瑚（超标）。餐次不再分别上色，
     * 统一成低饱和徽章，让「今天还剩多少」成为唯一重点。
     */
    private void openHeatSheet() {
        final AgentDb db = AgentDb.get(this);
        final UiSheet sheet = UiSheet.create(this);
        sheet.fullscreen(Ui.SHELL);

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.tv(this, "\u2039", 22, Ui.ACCENT);
        back.setPadding(0, 0, Ui.dp(this, 10), 0);
        back.setOnClickListener(v -> sheet.dialog.dismiss());
        head.addView(back);
        head.addView(Ui.tv(this, "热量统计", 16, Ui.F1),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sheet.body.addView(head, Ui.matchWrap());

        final Runnable[] render = new Runnable[1];

        final LinearLayout heroBox = Ui.col(this);
        LinearLayout.LayoutParams hlp = Ui.matchWrap();
        hlp.setMargins(0, Ui.dp(this, 14), 0, 0);
        sheet.body.addView(heroBox, hlp);

        final LinearLayout trendBox = Ui.col(this);
        LinearLayout.LayoutParams tlp = Ui.matchWrap();
        tlp.setMargins(0, Ui.dp(this, 12), 0, 0);
        sheet.body.addView(trendBox, tlp);

        // 食物明细放在本周趋势之下，只展示选中那天的记录
        final LinearLayout foodBox = Ui.col(this);
        LinearLayout.LayoutParams flp = Ui.matchWrap();
        flp.setMargins(0, Ui.dp(this, 12), 0, 0);
        sheet.body.addView(foodBox, flp);

        final LinearLayout adviceBox = Ui.col(this);
        LinearLayout.LayoutParams alp = Ui.matchWrap();
        alp.setMargins(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        sheet.body.addView(adviceBox, alp);

        final String[] focusDay = {todayDateKey()};   // 趋势点选中的那天，食物明细跟它走
        final HeatChartView[] chartHolder = {null};

        render[0] = () -> {
            long start = dayStartMs(0);
            long end = start + 86_400_000L;
            java.util.List<AgentDb.LedgerRow> rows = db.ledgerRows(start, end);

            double[] meal = new double[3];
            double out = 0, in = 0;
            for (AgentDb.LedgerRow r : rows) {
                if ("calorie_in".equals(r.type)) {
                    in += r.value;
                    meal[mealSlot(r.meal, r.ts)] += r.value;
                } else if ("calorie_out".equals(r.type) || "exercise".equals(r.type)) {
                    out += r.value;
                }
            }
            final double inKcal = in, outKcal = out;
            final double target = Body.targetKcal();
            final double left = target - in + out;
            final boolean over = left < 0;

            // ---- 概览卡：今天吃了多少 / 还剩多少 / 三餐 ----
            heroBox.removeAllViews();
            LinearLayout hero = Ui.panel(this);
            heroBox.addView(hero);

            LinearLayout cap = Ui.row(this);
            cap.setGravity(Gravity.CENTER_VERTICAL);
            cap.addView(Ui.tv(this, "今日摄入", 11, Ui.F3),
                    Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            cap.addView(Ui.tv(this, "目标 " + Math.round(target), 10.5f, Ui.F4));
            hero.addView(cap);

            LinearLayout big = Ui.row(this);
            big.setGravity(Gravity.BOTTOM);
            LinearLayout.LayoutParams blp = Ui.matchWrap();
            blp.setMargins(0, Ui.dp(this, 2), 0, 0);
            big.addView(Ui.num(this, String.valueOf(Math.round(in)), 36, Ui.CORAL, true));
            TextView unit = Ui.tv(this, " kcal", 11.5f, Ui.F3);
            unit.setPadding(0, 0, 0, Ui.dp(this, 7));
            big.addView(unit);
            LinearLayout rest = Ui.row(this);
            rest.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
            rest.setPadding(0, 0, 0, Ui.dp(this, 9));
            rest.addView(Ui.tv(this, over ? "超出 " : "剩余 ", 10.5f, Ui.F3));
            rest.addView(Ui.num(this, String.valueOf(Math.round(Math.abs(left))), 17,
                    over ? Ui.CORAL : Ui.MINT, true));
            big.addView(rest, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            hero.addView(big, blp);

            LinearLayout track = Ui.row(this);
            track.setBackground(Ui.round(this, 4, Ui.CHIP));
            LinearLayout.LayoutParams trlp = Ui.matchWrap();
            trlp.height = Ui.dp(this, 6);
            trlp.setMargins(0, Ui.dp(this, 6), 0, Ui.dp(this, 12));
            double pct = target > 0 ? Math.min(1.0, in / target) : 0;
            if (pct > 0.001) {
                View fill = new View(this);
                android.graphics.drawable.GradientDrawable bar =
                        new android.graphics.drawable.GradientDrawable(
                                android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                                over ? new int[]{Ui.CORAL, Ui.AMBER}
                                        : new int[]{Ui.MINT, Ui.ICE});
                bar.setCornerRadius(Ui.dp(this, 4));
                fill.setBackground(bar);
                track.addView(fill, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, (float) pct));
            }
            hero.addView(track, trlp);

            LinearLayout chips = Ui.row(this);
            String[] mn = {"早", "中", "晚"};
            for (int k = 0; k < 3; k++) {
                final int mc = k == 0 ? MEAL_EARLY : k == 1 ? MEAL_MID : MEAL_LATE;
                LinearLayout chip = Ui.row(this);
                chip.setGravity(Gravity.CENTER_VERTICAL);
                chip.setBackground(Ui.tint(this, mc, 10));
                chip.setPadding(Ui.dp(this, 10), Ui.dp(this, 7), Ui.dp(this, 10), Ui.dp(this, 7));
                chip.addView(Ui.tv(this, mn[k], 10, Ui.alpha(mc, 0.85f)),
                        Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                chip.addView(Ui.num(this, String.valueOf(Math.round(meal[k])), 12.5f, mc, false));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                clp.setMarginStart(k == 0 ? 0 : Ui.dp(this, 8));
                chips.addView(chip, clp);
            }
            hero.addView(chips);

            if (out > 0) {
                LinearLayout ex = Ui.row(this);
                ex.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams elp = Ui.matchWrap();
                elp.setMargins(0, Ui.dp(this, 9), 0, 0);
                ex.addView(Ui.tv(this, "运动消耗", 10.5f, Ui.F3),
                        Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                ex.addView(Ui.num(this, String.valueOf(Math.round(out)), 11, Ui.AMBER, false));
                ex.addView(Ui.tv(this, " kcal", 9.5f, Ui.F4));
                hero.addView(ex, elp);
            }

            renderWeek(trendBox, focusDay, foodBox, render, chartHolder);
            renderHeatAdvice(adviceBox, inKcal, outKcal, meal, rows);
        };
        render[0].run();
        sheet.show();
    }

    /** 一条饮食记录：餐次徽章 + 菜名 + 时间·估算 + 右对齐热量（数字跟餐次同色）。 */
    private View foodRow(final AgentDb.LedgerRow r, java.text.SimpleDateFormat hm,
                         final Runnable[] render) {
        final int slot = r.meal.isEmpty() ? mealSlot("", r.ts) : mealSlot(r.meal, r.ts);
        final int mc = slot == 0 ? MEAL_EARLY : slot == 1 ? MEAL_MID : MEAL_LATE;
        final String label = r.label.isEmpty() ? "未命名" : r.label;

        LinearLayout line = Ui.row(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7));

        LinearLayout left = Ui.col(this);
        LinearLayout top = Ui.row(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView badge = Ui.tv(this, new String[]{"早", "中", "晚"}[slot], 9.5f, mc);
        badge.setGravity(Gravity.CENTER);
        badge.setSingleLine(true);
        badge.setBackground(Ui.tint(this, mc, 5));
        top.addView(badge, Ui.lp(Ui.dp(this, 20), ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView nm = Ui.tv(this, label, 12.5f, Ui.F2);
        nm.setSingleLine(true);
        nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nlp.setMarginStart(Ui.dp(this, 8));
        top.addView(nm, nlp);
        left.addView(top);

        TextView sub = Ui.tv(this, hm.format(new java.util.Date(r.ts))
                + (r.estimated ? " · 估算" : ""), 9.5f, Ui.F4);
        LinearLayout.LayoutParams slp = Ui.matchWrap();
        slp.setMarginStart(Ui.dp(this, 28));
        slp.topMargin = Ui.dp(this, 3);
        left.addView(sub, slp);
        line.addView(left, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout val = Ui.row(this);
        val.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        val.addView(Ui.num(this, String.valueOf(Math.round(r.value)), 14, mc, false));
        val.addView(Ui.tv(this, " kcal", 9, Ui.F4));
        line.addView(val);

        line.setOnLongClickListener(v -> {
            confirm("删掉这条？", label + " · " + Math.round(r.value) + " kcal", "删除", () -> {
                AgentDb.get(this).deleteLedger(r.id);
                switchTab(TAB_TODAY);
                Notify.show(this, "已删除");
                render[0].run();
            });
            return true;
        });
        return line;
    }

    /**
     * 周走势：7 天折线，可左右拖翻到更早的周。
     * 每次重建整块（数据量小），保证读出条和图表用同一份数据。
     */
    private void renderWeek(final LinearLayout box, final String[] focusDay,
                            final LinearLayout foodBox, final Runnable[] render,
                            final HeatChartView[] chartHolder) {
        final AgentDb db = AgentDb.get(this);
        box.removeAllViews();
        final java.util.List<org.json.JSONObject> week;
        try {
            week = db.mealTotalsWindow(0, 30);
        } catch (Exception e) {
            return;
        }
        int n = week.size();
        if (n == 0) return;
        final String[] labels = new String[n];
        final String[] fullDates = new String[n];
        final double[][] series = new double[3][n];
        final double[] baseArr = new double[n];
        final double[] exArr = new double[n];
        double tot = 0, out = 0;
        for (int i = 0; i < n; i++) {
            org.json.JSONObject m = week.get(i);
            String day = m.optString("date", "");
            fullDates[i] = day;
            labels[i] = day.length() >= 10 ? day.substring(5).replace('-', '/') : day;
            series[0][i] = m.optDouble("b", 0);
            series[1][i] = m.optDouble("l", 0);
            series[2][i] = m.optDouble("d", 0);
            baseArr[i] = Body.bmr();
            exArr[i] = m.optDouble("out", 0);
            tot += series[0][i] + series[1][i] + series[2][i];
            out += exArr[i];
        }

        LinearLayout panel = Ui.panel(this);
        box.addView(panel);

        LinearLayout sumRow = Ui.row(this);
        sumRow.setGravity(Gravity.CENTER_VERTICAL);
        sumRow.addView(Ui.tv(this, "本周趋势", 11, Ui.F3),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sumRow.addView(Ui.tv(this, "近 " + n + " 天日均 ", 10.5f, Ui.F4));
        sumRow.addView(Ui.num(this, String.valueOf(Math.round(tot / n)), 11.5f, Ui.CORAL, false));
        sumRow.addView(Ui.tv(this, "  ·  消耗 ", 10.5f, Ui.F4));
        sumRow.addView(Ui.num(this, String.valueOf(Math.round(out / n)), 11.5f, Ui.AMBER, false));
        panel.addView(sumRow);

        // 复用同一个 chart 实例：render 重建面板时不换控件，选中与平移状态不丢
        HeatChartView chartRaw = chartHolder[0];
        if (chartRaw == null) {
            chartRaw = new HeatChartView(this);
            chartHolder[0] = chartRaw;
        } else if (chartRaw.getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) chartRaw.getParent()).removeView(chartRaw);
        }
        final HeatChartView chart = chartRaw;
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 176));
        clp.setMargins(0, Ui.dp(this, 8), 0, 0);
        panel.addView(chart, clp);

        LinearLayout legend = Ui.row(this);
        legend.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams glp = Ui.matchWrap();
        glp.setMargins(0, Ui.dp(this, 4), 0, 0);
        String[] refNames = {"目标 " + Math.round(Body.targetKcal()),
                "基础 " + Math.round(Body.bmr())};
        int[] refColors = {HeatChartView.C_TARGET, HeatChartView.C_BASE};
        for (int k = 0; k < refNames.length; k++) {
            View dash = new View(this);
            dash.setBackground(Ui.round(this, 2, refColors[k]));
            LinearLayout.LayoutParams rlp2 = new LinearLayout.LayoutParams(
                    Ui.dp(this, 12), Ui.dp(this, 2));
            rlp2.setMarginStart(k == 0 ? 0 : Ui.dp(this, 12));
            rlp2.setMarginEnd(Ui.dp(this, 5));
            legend.addView(dash, rlp2);
            legend.addView(Ui.tv(this, refNames[k], 10, Ui.F4));
        }
        panel.addView(legend, glp);

        final LinearLayout readout = Ui.col(this);
        LinearLayout.LayoutParams rlp = Ui.matchWrap();
        rlp.setMargins(0, Ui.dp(this, 8), 0, 0);
        panel.addView(readout, rlp);

        final Runnable fill = () -> {
            int i = chart.selected();
            readout.removeAllViews();
            if (i < 0 || i >= n) return;
            String d = fullDates[i];
            focusDay[0] = d;
            LinearLayout chip = Ui.col(this);
            chip.setBackground(Ui.round(this, 10, Ui.CHIP));
            chip.setPadding(Ui.dp(this, 11), Ui.dp(this, 8), Ui.dp(this, 11), Ui.dp(this, 8));

            LinearLayout l1 = Ui.row(this);
            l1.setGravity(Gravity.CENTER_VERTICAL);
            l1.addView(Ui.num(this, d.length() >= 10 ? d.substring(5) : d, 11, Ui.MINT, false),
                    Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            l1.addView(Ui.tv(this, "合计 ", 10.5f, Ui.F3));
            l1.addView(Ui.num(this, String.valueOf(Math.round(series[0][i] + series[1][i]
                    + series[2][i])), 13, Ui.CORAL, true));
            chip.addView(l1);

            LinearLayout l2 = Ui.row(this);
            l2.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams l2lp = Ui.matchWrap();
            l2lp.setMargins(0, Ui.dp(this, 3), 0, 0);
            String[] rn = {"早", "中", "晚", "运动"};
            int[] rc = {MEAL_EARLY, MEAL_MID, MEAL_LATE, Ui.AMBER};
            for (int k = 0; k < 4; k++) {
                if (k > 0) l2.addView(Ui.tv(this, "  ·  ", 9.5f, Ui.F4));
                double v = k < 3 ? series[k][i] : exArr[i];
                l2.addView(Ui.tv(this, rn[k] + " ", 10, Ui.alpha(rc[k], 0.85f)));
                l2.addView(Ui.num(this, String.valueOf(Math.round(v)), 10.5f, rc[k], false));
            }
            chip.addView(l2, l2lp);
            readout.addView(chip);

            // 食物明细跟选中那天走
            renderFoodForDay(foodBox, d, render);
        };

        chart.setData(labels, series, baseArr, exArr, Body.targetKcal());
        // 保留上一次选中的日子；没有就落最后一天（今天）
        int start = n - 1;
        for (int i = 0; i < n; i++) {
            if (fullDates[i].equals(focusDay[0])) { start = i; break; }
        }
        chart.select(start);
        chart.setOnPick(i -> fill.run());
        fill.run();
    }

    /**
     * 食物明细：只渲染趋势点选中的那一天（{@code dayKey}=yyyy-MM-dd）。
     * 头部显示日期与当天合计，下面逐条列出当天 calorie_in 记录；没有就给空态。
     */
    private void renderFoodForDay(final LinearLayout box, String dayKey, final Runnable[] render) {
        box.removeAllViews();
        final AgentDb db = AgentDb.get(this);
        final java.text.SimpleDateFormat hmFmt = new java.text.SimpleDateFormat(
                "HH:mm", java.util.Locale.getDefault());

        LinearLayout panel = Ui.panel(this);
        box.addView(panel);

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.tv(this, "食物明细", 11, Ui.F3),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        String label = dayKey != null && dayKey.length() >= 10 ? dayKey.substring(5) : dayKey;
        head.addView(Ui.tv(this, label == null ? "" : label, 10, Ui.F4));
        panel.addView(head);

        // 当天区间
        long dayStart;
        try {
            java.util.Calendar c = java.util.Calendar.getInstance();
            java.util.Date d = new java.text.SimpleDateFormat("yyyy-MM-dd",
                    java.util.Locale.getDefault()).parse(dayKey);
            c.setTime(d);
            c.set(java.util.Calendar.HOUR_OF_DAY, 0);
            c.set(java.util.Calendar.MINUTE, 0);
            c.set(java.util.Calendar.SECOND, 0);
            c.set(java.util.Calendar.MILLISECOND, 0);
            dayStart = c.getTimeInMillis();
        } catch (Exception e) {
            dayStart = dayStartMs(0);
        }
        java.util.List<AgentDb.LedgerRow> rows = db.ledgerRows(dayStart, dayStart + 86_400_000L);

        java.util.List<AgentDb.LedgerRow> foods = new java.util.ArrayList<>();
        double dayTotal = 0;
        for (AgentDb.LedgerRow r : rows) {
            if ("calorie_in".equals(r.type)) {
                foods.add(r);
                dayTotal += r.value;
            }
        }

        LinearLayout sum = Ui.row(this);
        sum.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams slp = Ui.matchWrap();
        slp.setMargins(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
        sum.addView(Ui.tv(this, "当天合计 ", 10.5f, Ui.F3),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sum.addView(Ui.num(this, String.valueOf(Math.round(dayTotal)), 12.5f, Ui.CORAL, true));
        sum.addView(Ui.tv(this, " kcal", 9.5f, Ui.F4));
        panel.addView(sum, slp);

        if (foods.isEmpty()) {
            TextView empty = Ui.tv(this, "这一天没有饮食记录", 12, Ui.F4);
            empty.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 2));
            panel.addView(empty);
            return;
        }
        for (AgentDb.LedgerRow r : foods) {
            panel.addView(foodRow(r, hmFmt, render));
        }
    }

    /**
     * 专家建议：把今天的分餐/宏量、近 7 天走势、刚吃的东西拼成简报喂给模型，
     * 按天缓存（同样的数据不重复要，失败给重试）。
     */
    private void renderHeatAdvice(final LinearLayout box, double inKcal, double outKcal,
                                  double[] meal, java.util.List<AgentDb.LedgerRow> rows) {
        box.removeAllViews();
        final java.util.List<AgentDb.LedgerRow> rowsRef = rows;

        LinearLayout panel = Ui.panel(this);
        box.addView(panel);

        LinearLayout title = Ui.row(this);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.addView(Ui.tv(this, "专家建议", 11, Ui.F3),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView refresh = Ui.tv(this, "刷新", 10.5f, Ui.MINT);
        title.addView(refresh);
        panel.addView(title);

        final LinearLayout content = Ui.col(this);
        LinearLayout.LayoutParams clp = Ui.matchWrap();
        clp.setMargins(0, Ui.dp(this, 8), 0, 0);
        panel.addView(content, clp);

        final StringBuilder brief = new StringBuilder();
        brief.append("现在 ").append(new java.text.SimpleDateFormat("MM-dd HH:mm",
                java.util.Locale.getDefault()).format(new java.util.Date())).append("。\n");
        brief.append(String.format(java.util.Locale.CHINA,
                "今日摄入 %d kcal（目标 %d，运动消耗 %d）；早%d/中%d/晚%d。\n",
                Math.round(inKcal), Math.round(Body.targetKcal()), Math.round(outKcal),
                Math.round(meal[0]), Math.round(meal[1]), Math.round(meal[2])));
        double[][] m3 = AgentDb.get(this).macrosTodayByMeal();
        double p = m3[0][0] + m3[1][0] + m3[2][0];
        double c = m3[0][1] + m3[1][1] + m3[2][1];
        double f = m3[0][2] + m3[1][2] + m3[2][2];
        brief.append(String.format(java.util.Locale.CHINA,
                "蛋白 %.0f/%.0fg，碳水 %.0f/%.0fg，脂肪 %.0f/%.0fg。\n",
                p, Body.proteinG(), c, Body.carbG(), f, Body.fatG()));
        StringBuilder eaten = new StringBuilder();
        for (AgentDb.LedgerRow r : rowsRef) {
            if (!"calorie_in".equals(r.type)) continue;
            if (eaten.length() > 0) eaten.append("、");
            eaten.append(r.label).append(" ").append(Math.round(r.value)).append("kcal");
        }
        if (eaten.length() > 0) brief.append("今天吃过：").append(eaten).append("。\n");
        try {
            StringBuilder wk = new StringBuilder();
            for (org.json.JSONObject m : AgentDb.get(this).mealTotals(7)) {
                double d = m.optDouble("b", 0) + m.optDouble("l", 0) + m.optDouble("d", 0);
                if (wk.length() > 0) wk.append("，");
                wk.append(shortDate(m.optString("date", ""))).append(" ").append(Math.round(d));
            }
            brief.append("近 7 天摄入：").append(wk).append(" kcal。\n");
        } catch (Exception ignored) {
        }

        final String key = "heat_advice_v2_" + todayDateKey();
        final String stamp = String.format(java.util.Locale.CHINA,
                "%.0f|%.0f|%.0f|%.0f|%.0f|%d",
                inKcal, p, c, f, Body.targetKcal(), rowsRef.size());
        final android.content.SharedPreferences sp =
                getSharedPreferences("audio_agent_options", MODE_PRIVATE);
        final boolean[] busy = {false};
        final Runnable[] retryRef = new Runnable[1];

        final Runnable load = () -> {
            String cached = sp.getString(key, "");
            String cachedStamp = sp.getString(key + "_stamp", "");
            long cachedAt = sp.getLong(key + "_at", 0);
            if (!cached.isEmpty() && cachedStamp.equals(stamp)
                    && System.currentTimeMillis() - cachedAt < 6 * 3600_000L) {
                showAdviceLines(content, cached, null, null);
                return;
            }
            if (busy[0]) return;
            busy[0] = true;
            content.removeAllViews();
            content.addView(Ui.thinking(this, "正在看这几天的数据"));
            final String briefText = brief.toString();
            new Thread(() -> {
                String out = null, err = null;
                try {
                    LlmClient.tagFeature = "advice";
                    LlmClient.tagProject = "健康";
                    String sys = "你是用户的营养教练，说话像熟人，直接给可执行的建议。只输出正文，不要标题。\n"
                            + "规则：\n"
                            + "1. 输出 3-4 条，每条一句话、不超过 30 字，用「· 」开头，换行分隔。\n"
                            + "2. 第 1 条给「接下来这一顿吃什么」：结合今天已经吃进去的（蛋白够不够、脂肪有没有超）、\n"
                            + "   现在几点、目标还剩多少，给出具体食物和大致份量，不要「多吃蔬菜」这种空话。\n"
                            + "3. 其余每条指出一个具体问题：某天摄入明显偏高/偏低、脂肪超标、蛋白不足、某一餐比例不对；\n"
                            + "   用数字说话（比如「今天脂肪 48g，已经超目标 34g 的 1.4 倍」）。\n"
                            + "4. 不要输出 markdown 表格、不要加粗、不要分点编号。\n"
                            + "5. 数据不足（比如今天还没吃）就直说，并给一条最该先做的事。";
                    out = LlmClient.chat(LlmConfig.baseUrl(HomeActivity.this),
                            LlmConfig.apiKey(HomeActivity.this), LlmConfig.model(HomeActivity.this),
                            sys, briefText, 500, 45000, false);
                } catch (Exception e) {
                    err = e.getClass().getSimpleName() + ": " + e.getMessage();
                    EventLogger.get(HomeActivity.this).log("ADVICE", "生成失败 " + err);
                }
                final String o = out, e2 = err;
                runOnUiThread(() -> {
                    busy[0] = false;
                    if (o != null && !o.trim().isEmpty()) {
                        sp.edit().putString(key, o.trim())
                                .putString(key + "_stamp", stamp)
                                .putLong(key + "_at", System.currentTimeMillis()).apply();
                        showAdviceLines(content, o, null, retryRef[0]);
                    } else {
                        EventLogger.get(HomeActivity.this).log("ADVICE",
                                "空回复 err=" + e2);
                        showAdviceLines(content, "", e2 == null ? "模型返回空内容" : e2,
                                retryRef[0]);
                    }
                });
            }, "heat-advice").start();
        };

        retryRef[0] = () -> {
            sp.edit().remove(key).apply();
            load.run();
        };
        refresh.setOnClickListener(v -> retryRef[0].run());
        load.run();
    }

    /** 建议正文：按「· 」切行，一行一个圆点，超长自动折行；失败给一键重试。 */
    private void showAdviceLines(LinearLayout box, String text, String err, Runnable retry) {
        box.removeAllViews();
        if (text == null || text.trim().isEmpty()) {
            LinearLayout fail = Ui.row(this);
            fail.setGravity(Gravity.CENTER_VERTICAL);
            fail.setBackground(Ui.round(this, 12, Ui.CHIP));
            fail.setPadding(Ui.dp(this, 12), Ui.dp(this, 11),
                    Ui.dp(this, 10), Ui.dp(this, 11));
            LinearLayout msg = Ui.col(this);
            msg.addView(Ui.tv(this, "建议没生成出来", 12, Ui.F2));
            TextView why = Ui.tv(this, err == null ? "未知原因" : err, 9.5f, Ui.F4);
            why.setSingleLine(true);
            why.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams wlp = Ui.matchWrap();
            wlp.setMargins(0, Ui.dp(this, 2), 0, 0);
            msg.addView(why, wlp);
            fail.addView(msg, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView again = Ui.tv(this, "重新生成", 10.5f, Ui.AMBER);
            again.setBackground(Ui.round(this, 999, 0xFF232836));
            again.setPadding(Ui.dp(this, 12), Ui.dp(this, 6),
                    Ui.dp(this, 12), Ui.dp(this, 6));
            again.setOnClickListener(v -> {
                if (retry != null) retry.run();
            });
            fail.addView(again);
            box.addView(fail);
            return;
        }
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("-") || line.startsWith("·")) {
                line = line.substring(1).trim();
            }
            LinearLayout row = Ui.row(this);
            row.setGravity(Gravity.TOP);
            View dot = new View(this);
            dot.setBackground(Ui.circle(this, Ui.MINT));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 4), Ui.dp(this, 4));
            dlp.setMarginEnd(Ui.dp(this, 7));
            dlp.topMargin = Ui.dp(this, 7);
            row.addView(dot, dlp);
            TextView t = Ui.tv(this, line, 12, Ui.F2);
            t.setLineSpacing(Ui.dp(this, 3), 1.28f);
            row.addView(t, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams lp = Ui.matchWrap();
            lp.setMargins(0, Ui.dp(this, 5), 0, 0);
            box.addView(row, lp);
        }
    }

    private int mealSlot(String meal, long ts) {
        if ("早".equals(meal)) return 0;
        if ("中".equals(meal)) return 1;
        if ("晚".equals(meal)) return 2;
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        int h = c.get(java.util.Calendar.HOUR_OF_DAY);
        return h < 10 ? 0 : h < 15 ? 1 : 2;
    }

    private long dayStartMs(int backDays) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.add(java.util.Calendar.DAY_OF_YEAR, -backDays);
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private String todayDateKey() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
                .format(new java.util.Date());
    }

    private LinearLayout.LayoutParams cellLp(boolean first) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (first) lp.setMarginEnd(Ui.dp(this, 10));
        return lp;
    }

    /** 2×2 网格里的一个指标：名称 + 已摄入/目标 + 分段进度条。 */
    private View metricCell(String name, double[] byMeal, double target, boolean water) {
        double got = byMeal[0] + byMeal[1] + byMeal[2];
        boolean over = !water && got > target + 0.5;
        LinearLayout wrap = Ui.col(this);

        LinearLayout top = Ui.row(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(Ui.tv(this, name, 10.5f, 0xFF9AA3B2),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(Ui.tv(this, String.format(java.util.Locale.CHINA,
                        water ? "%.0f/%.0f" : "%.0f/%.0f", got, target), 10, over ? 0xFFE5677A : 0xFFD5DAE2));
        wrap.addView(top);

        LinearLayout track = Ui.row(this);
        track.setBackground(Ui.round(this, 3, over ? 0xFF3A2026 : 0xFF232A35));
        LinearLayout.LayoutParams tlp = Ui.matchWrap();
        tlp.height = Ui.dp(this, 6);
        tlp.setMargins(0, Ui.dp(this, 3), 0, 0);
        if (target > 0) {
            double left = Math.min(1.0, got / target);
            if (water) {
                View seg = new View(this);
                seg.setBackground(Ui.round(this, 3, 0xFF4FC3F7));
                track.addView(seg, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, (float) Math.max(0.001, left)));
            } else {
                int[] colors = {MEAL_EARLY, MEAL_MID, MEAL_LATE};
                double sum = got > 0 ? got : 1;
                for (int m = 0; m < 3; m++) {
                    double share = byMeal[m] / sum * left;
                    if (share <= 0) continue;
                    View seg = new View(this);
                    seg.setBackground(Ui.round(this, 2, colors[m]));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.MATCH_PARENT);
                    lp.weight = (float) share;
                    lp.setMarginEnd(Ui.dp(this, 1));
                    track.addView(seg, lp);
                }
            }
            track.addView(new View(this), new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, (float) Math.max(0.001, 1 - left)));
        }
        wrap.addView(track, tlp);
        return wrap;
    }

    /** 营养素进度条：按早/中/晚分段上色，超过目标时整条变红并标注超出量。 */
    private void macroRow(LinearLayout parent, String name, double[] byMeal, double target) {
        double got = byMeal[0] + byMeal[1] + byMeal[2];
        boolean over = got > target + 0.5;
        LinearLayout wrap = Ui.col(this);

        LinearLayout top = Ui.row(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(Ui.tv(this, name, 11, 0xFF9AA3B2),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        String label = String.format(java.util.Locale.CHINA, "%.0f / %.0f g", got, target);
        if (over) {
            label += String.format(java.util.Locale.CHINA, "  超 %.0f g", got - target);
        }
        top.addView(Ui.tv(this, label, 10.5f, over ? 0xFFE5677A : 0xFFD5DAE2));
        wrap.addView(top);

        LinearLayout track = Ui.row(this);
        track.setBackground(Ui.round(this, 3, over ? 0xFF3A2026 : 0xFF232A35));
        LinearLayout.LayoutParams tlp = Ui.matchWrap();
        tlp.height = Ui.dp(this, 7);
        tlp.setMargins(0, Ui.dp(this, 3), 0, Ui.dp(this, 7));
        if (target > 0) {
            int[] colors = {MEAL_EARLY, MEAL_MID, MEAL_LATE};
            double left = Math.min(1.0, got / target);   // 进度条总占用
            double sum = got > 0 ? got : 1;
            for (int m = 0; m < 3; m++) {
                double share = byMeal[m] / sum * left;
                if (share <= 0) continue;
                View seg = new View(this);
                seg.setBackground(Ui.round(this, 2, colors[m]));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT);
                lp.weight = (float) share;
                lp.setMarginEnd(Ui.dp(this, 1));
                track.addView(seg, lp);
            }
            View rest = new View(this);
            track.addView(rest, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, (float) Math.max(0.001, 1 - left)));
        }
        wrap.addView(track, tlp);
        parent.addView(wrap);
    }



    /** 大卡里的一个指标块（左标题、右数值）。 */
    private TextView statCell(LinearLayout row, String label) {
        LinearLayout box = Ui.col(this);
        box.setBackground(Ui.round(this, 14, 0xFF141922, 0xFF1E2530));
        box.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        box.addView(Ui.tv(this, label, 10.5f, 0xFF7B8494));
        TextView v = Ui.tv(this, "—", 17, Ui.TEXT);
        v.setTypeface(null, android.graphics.Typeface.BOLD);
        v.setPadding(0, Ui.dp(this, 3), 0, 0);
        box.addView(v);
        LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginEnd(Ui.dp(this, 8));
        row.addView(box, lp);
        return v;
    }

    private View buildViewCard(String id) {
        LinearLayout card = Ui.col(this);
        card.setBackground(Ui.round(this, 20, Ui.CARD, Ui.STROKE));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));
        card.setClickable(true);
        card.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = Ui.tv(this, viewTitle(id), 13.5f, 0xFFDFE3EA);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(t, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(Ui.tv(this, "点开查看", 11, Ui.ACCENT));
        card.addView(head);

        TextView meta = Ui.tv(this, metaLine(id), 11, Ui.DIM);
        meta.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(meta);

        LinearLayout box = Ui.col(this);
        box.setGravity(Gravity.CENTER);
        box.addView(Ui.tv(this, "这个看板是生成的页面", 12.5f, 0xFF8A93A2));
        box.addView(Ui.tv(this, "点卡片打开完整内容", 11, Ui.DIM));
        card.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        card.setOnClickListener(v -> openView(id));
        return card;
    }





    /** 示例看板在 APK 里没有 view.json，单独给个中文名。 */
    private String viewTitle(String id) {
        if (ViewHostActivity.VIEW_DEMO.equals(id)) return "今日概览（示例）";
        return ViewStore.label(this, id);
    }

    private String metaLine(String id) {
        String title = ViewStore.label(this, id);
        long ts = ViewStore.created(this, id);
        String when = ts > 0 ? Ui.when(ts) : "内置示例";
        return when + " · " + Ui.bytes(ViewStore.size(this, id));
    }

    // ---------------- 动态流 ----------------

    private static class Feed {
        long ts;
        int kind;           // 0 录音 1 生成 2 待办
        String title;
        String meta;
        String viewId;      // kind=1
        String noteId;      // kind=0 的笔记 id
        String body;        // kind=0 的完整文本
        String reply;       // kind=0 时 Agent 的回复
        String wav;         // kind=0 时的录音文件
    }

    private List<Feed> collectFeed() {
        List<Feed> list = new ArrayList<>();
        try {
            for (JSONObject n : AgentDb.get(this).recentNotesJson(30)) {
                Feed f = new Feed();
                f.ts = n.optLong("created");
                f.kind = 0;
                String summary = n.optString("summary", "");
                String text = n.optString("text", "");
                f.title = summary.isEmpty() ? "「" + clip(text, 40) + "」" : summary;
                f.body = text;
                f.reply = n.optString("reply", "");
                f.wav = n.optString("wav", "");
                f.noteId = n.optString("id", "");
                f.meta = Ui.when(f.ts) + " · " + text.length() + " 字";
                list.add(f);
            }
        } catch (Exception ignored) {
        }
        for (String id : ViewStore.list(this)) {
            if (ViewHostActivity.VIEW_DEMO.equals(id)) continue;
            Feed f = new Feed();
            f.ts = ViewStore.created(this, id);
            f.kind = 1;
            f.viewId = id;
            f.title = ViewStore.label(this, id);
            f.meta = Ui.when(f.ts) + " · 生成看板 · " + Ui.bytes(ViewStore.size(this, id));
            list.add(f);
        }
        Collections.sort(list, (a, b) -> Long.compare(a.ts, b.ts));   // 旧 → 新
        return list.size() > 14 ? list.subList(0, 14) : list;
    }

    // ---------------- 转录中的占位卡 ----------------
    private LinearLayout pendingCard;
    private TextView pendingTitle;
    private TextView pendingBody;
    private android.widget.ProgressBar pendingSpin;
    private LinearLayout feedBox;
    private String pendingHint;
    private String pendingText;

    /** 在动态区顶部插一张「正在转录」卡片；transcribed 为空时只转圈。 */
    private void showPendingCard(String transcribed, String hint) {
        pendingHint = hint;
        pendingText = transcribed;
        try {
            if (feedBox == null) return;
            if (pendingCard == null) {
                pendingCard = Ui.col(this);
                pendingCard.setBackground(Ui.round(this, 16, Ui.CARD, Ui.STROKE));
                pendingCard.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));

                LinearLayout top = Ui.row(this);
                top.setGravity(Gravity.CENTER_VERTICAL);
                pendingSpin = new android.widget.ProgressBar(this, null,
                        android.R.attr.progressBarStyleSmall);
                pendingSpin.setIndeterminate(true);
                LinearLayout.LayoutParams plp = Ui.lp(Ui.dp(this, 20), Ui.dp(this, 20));
                plp.setMarginEnd(Ui.dp(this, 10));
                top.addView(pendingSpin, plp);
                pendingTitle = Ui.tv(this, hint, 12, 0xFF9FC0F5);
                top.addView(pendingTitle, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                pendingCard.addView(top);

                pendingBody = Ui.tv(this, "", 12.5f, 0xFFD5DAE2);
                pendingBody.setLineSpacing(Ui.dp(this, 2), 1.3f);
                pendingBody.setPadding(0, Ui.dp(this, 8), 0, 0);
                pendingBody.setVisibility(View.GONE);
                pendingCard.addView(pendingBody);
            }
            if (pendingCard.getParent() == null) {
                LinearLayout.LayoutParams clp = Ui.matchWrap();
                clp.setMargins(0, 0, 0, Ui.dp(this, 8));
                feedBox.addView(pendingCard, 0, clp);
            }
            if (hint != null) pendingTitle.setText(hint);
            if (transcribed != null && !transcribed.trim().isEmpty()) {
                pendingBody.setText(transcribed.trim());
                pendingBody.setVisibility(View.VISIBLE);
            } else {
                pendingBody.setVisibility(View.GONE);
            }
            pendingSpin.setVisibility(transcribed == null ? View.VISIBLE : View.GONE);
            pendingCard.setVisibility(View.VISIBLE);
        } catch (Exception ignored) {
        }
    }

    /** 转录失败时，在占位卡上挂一个「重试」。 */
    private void showRetryChip(final String wavName) {
        try {
            if (pendingCard == null || wavName == null) return;
            TextView retry = Ui.tv(this, "重试", 11.5f, 0xFF9FC0F5);
            retry.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
            retry.setBackground(Ui.round(this, 9, 0xFF1B2432, 0xFF2A313D));
            retry.setOnClickListener(v -> {
                File f = TranscriptStore.find(this, wavName);
                if (!f.exists()) {
                    Notify.show(this, "音频文件不在了，无法重试", Notify.WARN);
                    return;
                }
                TranscriptQueue.get(this).enqueue(f, true);
                Notify.show(this, "已重新加入转录队列", Notify.OK);
            });
            LinearLayout.LayoutParams lp = Ui.matchWrap();
            lp.setMargins(0, Ui.dp(this, 8), 0, 0);
            pendingCard.addView(retry, lp);
        } catch (Exception ignored) {
        }
    }

    private void clearPendingCard() {
        pendingHint = null;
        pendingText = null;
        try {
            if (pendingCard != null && pendingCard.getParent() != null) {
                ((ViewGroup) pendingCard.getParent()).removeView(pendingCard);
            }
        } catch (Exception ignored) {
        }
    }

    private View buildFeed() {
        LinearLayout box = Ui.col(this);
        feedBox = box;
        if (pendingHint != null) {
            if (TranscriptQueue.get(this).pendingCount() == 0) {
                pendingHint = null;          // 队列已清空，旧的「整理中」不再显示
                pendingCard = null;
            } else {
                pendingCard = null;          // 强制重建视图
                showPendingCard(pendingText, pendingHint);
            }
        }
        List<Feed> feed = collectFeed();
        if (feed.isEmpty()) {
            box.addView(emptyState("还没有对话",
                    "在下面说一句，或长按录音"));
            return box;
        }

        // 内部滚动区：最多占约一屏，超出则内部滚动
        LinearLayout inner = Ui.col(this);
        inner.setPadding(0, 0, 0, Ui.dp(this, 8));
        int visible = showAllFeed ? feed.size() : Math.min(feed.size(), 8);
        if (feed.size() > visible) {
            TextView more = Ui.tv(this, "▲ 查看更早的对话（" + (feed.size() - visible) + " 条）",
                    11, Ui.ACCENT);
            more.setGravity(Gravity.CENTER);
            more.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 8));
            more.setOnClickListener(v -> {
                showAllFeed = true;
                refreshFeed();
            });
            inner.addView(more);
        }
        for (int i = feed.size() - visible; i < feed.size(); i++) {
            inner.addView(conversationRow(feed.get(i)));
        }

        final ScrollView scroller = new ScrollView(this);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.setFillViewport(false);
        int h = (int) (getResources().getDisplayMetrics().heightPixels * 0.8f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.min(h, Ui.dp(this, 560)));
        scroller.addView(inner);
        box.addView(scroller, slp);
        scroller.post(() -> scroller.fullScroll(ScrollView.FOCUS_DOWN));   // 默认看到最新
        return box;
    }

    /** 一条对话：用户居右，Agent 居左。 */
    private View conversationRow(Feed f) {
        if (f.kind != 0) return feedRow(f);
        LinearLayout wrap = Ui.col(this);

        // 用户消息（右）：语音时把 ▶ 直接贴进文字，打字则无
        if (f.body != null && !f.body.trim().isEmpty()) {
            LinearLayout ur = Ui.row(this);
            ur.setGravity(Gravity.END);
            final boolean hasAudio = f.wav != null && !f.wav.isEmpty();
            String label = hasAudio ? "\u25B6\u00A0" + f.body : f.body;   // ▶ + 不换行空格 + 正文
            LinearLayout box = Ui.col(this);
            TextView u = Ui.tv(this, "", 12.5f, 0xFFEAF0F8);
            u.setLineSpacing(Ui.dp(this, 1), 1.2f);
            u.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9));
            u.setBackground(Ui.round(this, 14, 0xFF22304A, 0xFF33487A));
            box.addView(u, Ui.matchWrap());
            Fold.attach(u, RichText.of(label, 0xFFEAF0F8, this::openMathSheet),
                    6, box, Ui.ACCENT);
            u.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
            u.setHighlightColor(0x00000000);
            if (hasAudio) {
                android.text.SpannableString ss = new android.text.SpannableString(label);
                ss.setSpan(new android.text.style.ForegroundColorSpan(0xFF9FC0F5), 0, 1,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                u.setText(ss);
                u.setOnClickListener(v -> playRecording(f.wav));
            }
            LinearLayout.LayoutParams ulp = Ui.matchWrap();
            ulp.setMargins(Ui.dp(this, 40), Ui.dp(this, 4), 0, 0);
            ur.addView(box, ulp);
            wrap.addView(ur);
        }

        // Agent 消息（左）
        String reply = f.reply == null ? "" : f.reply.trim();
        if (reply.isEmpty()) reply = f.title;   // 没回复时退化为摘要
        if (!reply.isEmpty()) {
            LinearLayout ar = Ui.row(this);
            ar.setGravity(Gravity.START);
            LinearLayout box = Ui.col(this);
            TextView r = Ui.tv(this, "", 12.5f, 0xFFD5E4D9);
            r.setLineSpacing(Ui.dp(this, 1), 1.2f);
            r.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9));
            r.setBackground(Ui.round(this, 14, 0xFF1C2826, 0xFF2A3A38));
            box.addView(r, Ui.matchWrap());
            Fold.attach(r, RichText.of(reply, 0xFFD5E4D9, this::openMathSheet),
                    6, box, Ui.ACCENT);
            r.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
            r.setHighlightColor(0x00000000);
            LinearLayout.LayoutParams rlp = Ui.matchWrap();
            rlp.setMargins(0, Ui.dp(this, 4), Ui.dp(this, 40), 0);
            ar.addView(box, rlp);
            wrap.addView(ar);
        }

        // 时间
        TextView meta = Ui.tv(this, Ui.whenFull(f.ts), 10, Ui.FAINT);
        meta.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
        meta.setGravity(Gravity.CENTER);
        wrap.addView(meta);
        return wrap;
    }

    /** 跟手的横向翻页容器：拖动时实时位移，松手后决定翻页还是回弹。 */
    /** 子视图要求本次手势不切 tab（看板要自己吃掉左右滑）。 */
    public interface TabSwipeBlocker {
        void setBlockTabSwipe(boolean block);
    }

    static class SwipeFrame extends android.widget.FrameLayout implements TabSwipeBlocker {
        interface Listener {
            void onDrag(float dx);              // 拖动中（dx 为相对按下点的位移）
            boolean onRelease(float dx);        // 松手，返回 true 表示已翻页
            void onCancel();
        }

        Listener listener;
        /** 任意触摸（在分发前调用），用于"点别处收键盘"。 */
        android.view.View.OnTouchListener anyTouch;
        private float downX, downY;
        private boolean dragging;
        private boolean inHScroller;   // 按下点落在横向滚动区（收藏分类条等）里，交给它自己滚

        boolean blockTabSwipe;         // 子视图显式要求本次手势不切 tab

        @Override
        public void setBlockTabSwipe(boolean block) {
            blockTabSwipe = block;
        }

        SwipeFrame(android.content.Context c) { super(c); }

        /** 按下点是否落在某个 HorizontalScrollView（或它的子视图）上。 */
        private boolean hitHorizontalScroller(android.view.ViewGroup parent, float rawX, float rawY) {
            for (int i = parent.getChildCount() - 1; i >= 0; i--) {
                android.view.View c = parent.getChildAt(i);
                if (c == null || c.getVisibility() != android.view.View.VISIBLE) continue;
                int[] loc = new int[2];
                c.getLocationOnScreen(loc);
                if (rawX < loc[0] || rawX > loc[0] + c.getWidth()
                        || rawY < loc[1] || rawY > loc[1] + c.getHeight()) continue;
                if (c instanceof android.widget.HorizontalScrollView) return true;
                if (c instanceof android.view.ViewGroup
                        && hitHorizontalScroller((android.view.ViewGroup) c, rawX, rawY)) return true;
            }
            return false;
        }

        @Override
        public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
            if (anyTouch != null) anyTouch.onTouch(this, ev);
            float slop = 24 * getResources().getDisplayMetrics().density;
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downX = ev.getX();
                    downY = ev.getY();
                    dragging = false;
                    inHScroller = hitHorizontalScroller(this, ev.getRawX(), ev.getRawY());
                    break;
                case android.view.MotionEvent.ACTION_MOVE: {
                    float dx = ev.getX() - downX;
                    float dy = ev.getY() - downY;
                    if (blockTabSwipe || inHScroller) return super.dispatchTouchEvent(ev);
                    if (!dragging && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                        dragging = true;
                        // 关键：先给子 view 发一个 CANCEL，取消它已经启动的长按计时器，
                        // 否则滑动到一半会弹出"是否删除"。
                        android.view.MotionEvent cancel = android.view.MotionEvent.obtain(ev);
                        cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancel);
                        cancel.recycle();
                    }
                    if (dragging) {
                        if (listener != null) listener.onDrag(dx);
                        return true;
                    }
                    break;
                }
                case android.view.MotionEvent.ACTION_UP:
                    if (dragging) {
                        dragging = false;
                        float dx = ev.getX() - downX;
                        if (listener != null) listener.onRelease(dx);
                        return true;
                    }
                    break;
                case android.view.MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        if (listener != null) listener.onCancel();
                    }
                    break;
            }
            return super.dispatchTouchEvent(ev);
        }
    }

    private View feedRow(Feed f) {
        final LinearLayout wrap = Ui.col(this);
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        row.setBackground(null);

        int fill = f.kind == 0 ? Ui.BLUE_BG : f.kind == 1 ? Ui.PURPLE_BG : Ui.AMBER_BG;
        int fg = f.kind == 0 ? Ui.ACCENT : f.kind == 1 ? Ui.PURPLE : Ui.AMBER;
        TextView badge = Ui.tv(this, f.kind == 0 ? "●" : f.kind == 1 ? "✦" : "✓", 10, fg);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(Ui.round(this, 9, fill));
        row.addView(badge, Ui.lp(Ui.dp(this, 26), Ui.dp(this, 26)));
        LinearLayout.LayoutParams bp = (LinearLayout.LayoutParams) badge.getLayoutParams();
        bp.setMarginEnd(Ui.dp(this, 11));
        badge.setLayoutParams(bp);

        LinearLayout main = Ui.col(this);
        TextView title = Ui.tv(this, f.title, 12.5f, 0xFFD5DAE2);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        main.addView(title);

        // 第二行小字：用户的原始输入（转录原文），让"Agent 概括"和"我说了什么"能对上
        if (f.kind == 0 && f.body != null && !f.body.trim().isEmpty()
                && !f.body.trim().equals(f.title.trim())) {
            TextView raw = Ui.tv(this, "「" + clip(f.body, 60) + "」", 10.5f, 0x99A6AEB8);
            raw.setMaxLines(2);
            raw.setEllipsize(android.text.TextUtils.TruncateAt.END);
            raw.setPadding(0, Ui.dp(this, 3), 0, 0);
            main.addView(raw);
        }

        // Agent 的回复：Super Agent 直接在这里回话
        if (f.kind == 0 && f.reply != null && !f.reply.trim().isEmpty()) {
            TextView rp = Ui.tv(this, f.reply, 12, 0xFFB9E3C8);
            rp.setLineSpacing(Ui.dp(this, 1), 1.2f);
            rp.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8));
            rp.setBackground(Ui.round(this, 12, 0xFF14241C, 0xFF1F3A2C));
            LinearLayout.LayoutParams rlp = Ui.matchWrap();
            rlp.setMargins(0, Ui.dp(this, 7), Ui.dp(this, 24), 0);
            main.addView(rp, rlp);
        }

        TextView meta = Ui.tv(this, f.meta, 10, Ui.DIM);
        meta.setPadding(0, Ui.dp(this, 3), 0, 0);
        main.addView(meta);
        row.addView(main, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (f.kind == 1) {
            TextView go = Ui.tv(this, "›", 16, Ui.FAINT);
            go.setPadding(Ui.dp(this, 6), 0, 0, 0);
            row.addView(go);
            row.setOnClickListener(v -> openView(f.viewId));
            row.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                confirm("删除这张看板？", ViewStore.label(this, f.viewId) + " 的 HTML 会被删除，记录数据不受影响。",
                        "删除", () -> {
                            ViewStore.delete(this, f.viewId);
                            removeRowInPlace(wrap);
                        });
                return true;
            });
        } else if (f.noteId != null && !f.noteId.isEmpty()) {
            row.setOnClickListener(v -> showNoteDetail(f.noteId));
            row.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                confirm("删除这条记录？", "录音文件和转录都会删除，账本条目也会一起移除。",
                        "删除", () -> {
                            deleteNoteQuiet(f.noteId);
                            removeRowInPlace(wrap);
                        });
                return true;
            });
        }

        View line = new View(this);
        line.setBackgroundColor(0xFF1A1F28);
        wrap.addView(row);
        wrap.addView(line, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return wrap;
    }

    /** 只把这一行淡出移除，不重建页面，滚动位置保持不变。 */
    private void removeRowInPlace(View rowWrap) {
        rowWrap.animate().alpha(0f).setDuration(140).withEndAction(() -> {
            View parent = (View) rowWrap.getParent();
            if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(rowWrap);
            updateSub();          // 只刷新顶部那行统计
        }).start();
    }

    /** 笔记详情：深色卡片弹窗，和 App 的视觉一致（原文 / 整理 / 答复 / 抽取项 / 操作）。 */
    /** 删除一条笔记：数据库 + wav + txt/json（不重建页面）。 */
    private void deleteNoteQuiet(String noteId) {
        try {
            org.json.JSONObject n = AgentDb.get(this).noteJson(noteId);
            String wavPath = n == null ? "" : n.optString("wav", "");
            String wavName = wavPath.isEmpty() ? "" : new File(wavPath).getName();
            if (!wavName.isEmpty()) {
                AgentDb.get(this).deleteByWav(wavName);
                File f = TranscriptStore.find(this, wavName);
                TranscriptStore.txtFor(f).delete();
                TranscriptStore.jsonFor(f).delete();
                f.delete();
            }
            Notify.show(this, "已删除");
        } catch (Exception e) {
            Notify.show(this, "删除失败：" + e.getMessage());
        }
    }

    /** 删除一条笔记：数据库 + wav + txt/json。 */
    private void deleteNote(String noteId) {
        try {
            org.json.JSONObject n = AgentDb.get(this).noteJson(noteId);
            String wavPath = n == null ? "" : n.optString("wav", "");
            String wavName = wavPath.isEmpty() ? "" : new File(wavPath).getName();
            if (!wavName.isEmpty()) {
                AgentDb.get(this).deleteByWav(wavName);
                File f = TranscriptStore.find(this, wavName);
                TranscriptStore.txtFor(f).delete();
                TranscriptStore.jsonFor(f).delete();
                f.delete();
            }
            Notify.show(this, "已删除");
        } catch (Exception e) {
            Notify.show(this, "删除失败：" + e.getMessage());
        }
        switchTab(TAB_TODAY);
    }

    /** 笔记详情：统一用 UiSheet。 */
    private void showNoteDetail(String noteId) {
        org.json.JSONObject n;
        try {
            n = AgentDb.get(this).noteJson(noteId);
        } catch (Exception e) {
            n = null;
        }
        if (n == null) {
            Notify.show(this, "找不到这条记录");
            return;
        }
        long ts = n.optLong("created");
        String text = n.optString("text", "");
        String summary = n.optString("summary", "");
        String reply = n.optString("reply", "");
        String wavPath = n.optString("wav", "");
        String engine = n.optString("engine", "");
        String wavName = wavPath.isEmpty() ? "" : new File(wavPath).getName();
        java.util.List<String> ledger = AgentDb.get(this).ledgerLinesFor(noteId);
        java.util.List<String> todos = AgentDb.get(this).todosFor(noteId);

        final UiSheet sheet = UiSheet.create(this);
        LinearLayout body = sheet.body;

        // 头部（和任务详情同一套字号层级）
        TextView h1 = Ui.tv(this, Ui.when(ts), 17, Ui.TEXT);
        h1.setTypeface(null, android.graphics.Typeface.BOLD);
        body.addView(h1);
        String metaStr = (text.isEmpty() ? "" : text.length() + " 字")
                + (engine.isEmpty() ? "" : " · " + engine);
        TextView h2 = Ui.tv(this, metaStr, 11, Ui.DIM);
        h2.setPadding(0, Ui.dp(this, 6), 0, 0);
        body.addView(h2);

        // 你的原话（默认折叠）
        if (!text.isEmpty()) {
            final View rawBlock = quoteBlock(text, 0xFFC3CAD4, 0xFF12161D);
            rawBlock.setVisibility(View.GONE);
            LinearLayout rawHead = Ui.row(this);
            rawHead.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 6));
            rawHead.setClickable(true);
            final TextView chevron = Ui.tv(this, "▸", 11, Ui.DIM);
            chevron.setPadding(0, 0, Ui.dp(this, 6), 0);
            rawHead.addView(chevron);
            rawHead.addView(Ui.tv(this, "你的原话 · " + text.length() + " 字", 10.5f, Ui.DIM),
                    Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (!wavName.isEmpty()) {
                TextView playSmall = Ui.tv(this, "▶ 播放", 10.5f, 0xFF9FC0F5);
                playSmall.setGravity(Gravity.CENTER);
                playSmall.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
                playSmall.setBackground(Ui.round(this, 9, 0xFF1B2432, 0xFF2A313D));
                playSmall.setOnClickListener(v -> playRecording(wavName));
                rawHead.addView(playSmall);
            }
            rawHead.setOnClickListener(v -> {
                boolean show = rawBlock.getVisibility() != View.VISIBLE;
                rawBlock.setVisibility(show ? View.VISIBLE : View.GONE);
                chevron.setText(show ? "▾" : "▸");
            });
            body.addView(rawHead);
            body.addView(rawBlock);
        }

        if (!summary.isEmpty()) {
            body.addView(sectionLabel("Agent 整理"));
            TextView s1 = Ui.tv(this, "", 13, 0xFFE4E8EE);
            s1.setText(RichText.of(summary, 0xFFE4E8EE));
            s1.setLineSpacing(Ui.dp(this, 2), 1.35f);
            body.addView(s1);
        }
        if (!reply.isEmpty()) {
            body.addView(sectionLabel("答复"));
            body.addView(quoteBlock(reply, 0xFFCFE0FF, 0xFF16202E));
        }
        java.util.List<String[]> msgs = AgentDb.get(this).messagesFor(noteId);
        if (!msgs.isEmpty()) {
            body.addView(sectionLabel("对话记录"));
            for (String[] m : msgs) {
                boolean user = "user".equals(m[0]);
                TextView t = Ui.tv(this, (user ? "你：" : "管家：") + m[1], 12.5f,
                        user ? 0xFFCFE0FF : 0xFFD5DAE2);
                t.setLineSpacing(Ui.dp(this, 2), 1.35f);
                t.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9));
                t.setBackground(Ui.round(this, 12, user ? 0xFF1B2A3C : 0xFF141821));
                LinearLayout.LayoutParams lp = Ui.matchWrap();
                lp.setMargins(0, Ui.dp(this, 6), 0, 0);
                body.addView(t, lp);
            }
        }
        if (!ledger.isEmpty()) {
            body.addView(sectionLabel("抽取记录"));
            for (String line : ledger) body.addView(itemRow("· " + line));
        }
        if (!todos.isEmpty()) {
            body.addView(sectionLabel("待办"));
            for (String line : todos) body.addView(itemRow("☐ " + line));
        }

        final String nid = noteId;
        TextView cont = actionChip("继续对话", 0xFF24344C, 0xFFD6E4FF);
        cont.setOnClickListener(v -> {
            sheet.dialog.dismiss();
            startActivity(new Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_NOTE_ID, nid));
            overridePendingTransition(R.anim.up_in, R.anim.none);
        });

        // 上拉（内容已在顶部、继续上拉）= 进入继续对话，和任务面板一致
        sheet.setOnPullUp(() -> {
            startActivity(new Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_NOTE_ID, nid));
            overridePendingTransition(R.anim.up_in, R.anim.none);
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> {
                        try {
                            sheet.dialog.dismiss();
                        } catch (Exception ignored) {
                        }
                    }, 400);
        });
        sheet.actions.addView(cont, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44)));

        sheet.show();
    }

    /** 统一的深色确认弹窗（替代系统浅色 AlertDialog）。 */
    private void confirm(String title, String message, String positive, Runnable onYes) {
        confirmAction(title, message, positive, Ui.DANGER, onYes);
    }

    /** 同 confirm，但确认按钮可以用别的颜色（比如「认为已完成」用绿）。 */
    private void confirmAction(String title, String message, String positive, int chipColor,
                               Runnable onYes) {
        android.app.Dialog d = new android.app.Dialog(this);
        LinearLayout root = Ui.col(this);
        root.setBackground(Ui.round(this, 20, Ui.CARD));
        root.setPadding(Ui.dp(this, 20), Ui.dp(this, 18), Ui.dp(this, 20), Ui.dp(this, 14));

        TextView t = Ui.tv(this, title, 15, Ui.TEXT);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(t);
        TextView m = Ui.tv(this, message, 12.5f, 0xFF9AA3B2);
        m.setLineSpacing(Ui.dp(this, 2), 1.35f);
        m.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 16));
        root.addView(m);

        LinearLayout actions = Ui.row(this);
        TextView cancel = actionChip("取消", Ui.CARD2, 0xFF9AA3B2);
        cancel.setOnClickListener(v -> d.dismiss());
        actions.addView(cancel, chipLp(true));
        TextView ok = actionChip(positive, 0xFF1B2029, chipColor);
        ok.setOnClickListener(v -> {
            d.dismiss();
            onYes.run();
        });
        actions.addView(ok, chipLp(true));
        root.addView(actions);

        d.setContentView(root);
        root.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        d.setCanceledOnTouchOutside(true);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            w.setLayout(Ui.dp(this, 300), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
        }
        d.show();
    }

    private TextView sectionLabel(String s) {
        TextView t = Ui.tv(this, s, 10.5f, Ui.DIM);
        t.setLetterSpacing(0.08f);
        t.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 6));
        return t;
    }

    private View quoteBlock(String text, int color, int bg) {
        TextView t = Ui.tv(this, text, 12.5f, color);
        t.setLineSpacing(Ui.dp(this, 2), 1.4f);
        t.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        t.setBackground(Ui.round(this, 12, bg));
        t.setTextIsSelectable(true);
        return t;
    }

    private TextView itemRow(String text) {
        TextView t = Ui.tv(this, text, 12.5f, 0xFFD5DAE2);
        t.setPadding(0, Ui.dp(this, 5), 0, 0);
        return t;
    }

    private TextView actionChip(String label, int bg, int fg) {
        TextView t = Ui.tv(this, label, 12, fg);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0);
        t.setBackground(Ui.round(this, 12, bg, 0xFF2A313D));
        return t;
    }

    private LinearLayout.LayoutParams chipLp(boolean weight) {
        LinearLayout.LayoutParams p = weight
                ? Ui.lp(0, Ui.dp(this, 40), 1f)
                : Ui.lp(Ui.dp(this, 76), Ui.dp(this, 40));
        p.setMarginEnd(Ui.dp(this, 8));
        return p;
    }

    /** 播放这条录音的 wav。 */
    private void playRecording(String wavName) {
        if (wavName == null || wavName.isEmpty()) {
            Notify.show(this, "这条记录没有音频");
            return;
        }
        try {
            // 有的记录存的是完整路径，有的只存文件名，两种情况都兼容
            File f = wavName.contains("/")
                    ? new File(wavName)
                    : TranscriptStore.find(this, wavName);
            if (!f.exists()) {
                Notify.show(this, "音频文件已不存在");
                return;
            }
            stopPlayback();
            player = new android.media.MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.setOnCompletionListener(mp -> stopPlayback());
            player.prepare();
            player.start();
            Notify.show(this, "播放中…");
        } catch (Exception e) {
            stopPlayback();
            Notify.show(this, "播放失败：" + e.getMessage());
        }
    }

    private android.media.MediaPlayer player;

    /** 停掉并释放当前播放器（避免多个播放器叠加）。 */
    private void stopPlayback() {
        try {
            if (player != null) {
                if (player.isPlaying()) player.stop();
                player.release();
            }
        } catch (Exception ignored) {
        }
        player = null;
    }

    private View emptyState(String title, String sub) {
        LinearLayout box = Ui.col(this);
        box.setPadding(0, Ui.dp(this, 24), 0, Ui.dp(this, 24));
        TextView t = Ui.tv(this, title, 13, Ui.MUTED);
        TextView s = Ui.tv(this, sub, 11, Ui.FAINT);
        s.setPadding(0, Ui.dp(this, 4), 0, 0);
        box.addView(t);
        box.addView(s);
        return box;
    }

    /**
     * 返回键的唯一出口。
     *
     * Android 16（targetSdk 36）默认开启 predictive back：只重写 onBackPressed 不再被调用，
     * 返回会直接把 Activity 收掉。所以 33+ 同时注册 OnBackInvokedCallback，两条路都走这里。
     */
    private void handleBack() {
        if (tab != TAB_TODAY) {
            switchTab(TAB_TODAY);          // Agent/收藏/录音 → 先回首页
            return;
        }
        finish();
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    private static String shortDate(String d) {
        if (d == null || d.length() < 10) return d == null ? "" : d;
        return d.substring(5);
    }

    /** 首页卡片区里的「股价看板」：显示纳斯达克 + 谷歌，点开看全部。 */
    private View buildMarketRailCard() {
        LinearLayout card = Ui.col(this);
        card.setBackground(Ui.round(this, 18, Ui.CARD, Ui.STROKE));
        card.setPadding(Ui.dp(this, 13), Ui.dp(this, 12), Ui.dp(this, 13), Ui.dp(this, 12));
        card.setClickable(true);
        card.addView(Ui.tv(this, "股价看板", 12.5f, 0xFFDFE3EA));

        final TextView line1 = Ui.tv(this, "纳斯达克 —", 10.5f, Ui.DIM);
        line1.setPadding(0, Ui.dp(this, 4), 0, 0);
        card.addView(line1);
        final TextView line2 = Ui.tv(this, "谷歌 —", 10.5f, Ui.DIM);
        card.addView(line2);

        LinearLayout.LayoutParams p = Ui.lp(Ui.dp(this, 178), Ui.dp(this, 84));
        p.setMarginEnd(Ui.dp(this, 12));
        card.setLayoutParams(p);

        card.setOnClickListener(v -> showMarketSheet());

        new Thread(() -> {
            try {
                org.json.JSONObject r = TaskHub.fetchMarket(this);
                String text = r.optString("text", "");
                if (text.isEmpty()) return;
                org.json.JSONArray items = new org.json.JSONObject(text).optJSONArray("items");
                runOnUiThread(() -> {
                    for (int i = 0; items != null && i < items.length(); i++) {
                        org.json.JSONObject o = items.optJSONObject(i);
                        if (o == null) continue;
                        String sym = o.optString("symbol", "");
                        double chg = o.optDouble("change_pct", 0);
                        String txt = o.optString("name", sym) + "  " + o.optString("price", "-")
                                + "  " + String.format(java.util.Locale.CHINA, "%+.2f%%", chg);
                        int color = chg >= 0 ? 0xFF5FD08A : 0xFFE5677A;
                        if (sym.contains("IXIC")) {
                            line1.setText(txt);
                            line1.setTextColor(color);
                        } else if (sym.contains("GOOG")) {
                            line2.setText(txt);
                            line2.setTextColor(color);
                        }
                    }
                });
            } catch (Exception ignored) {
            }
        }, "market-rail").start();
        return card;
    }

    /** 点持仓行：修改份额和成本。 */
    private void editHolding(final String symbol) {
        if (symbol == null || symbol.isEmpty()) return;
        new Thread(() -> {
            try {
                org.json.JSONObject r = TaskHub.fetchHoldings(this);
                org.json.JSONObject doc = new org.json.JSONObject(r.optString("text", "{}"));
                org.json.JSONArray arr = doc.optJSONArray("items");
                org.json.JSONObject found = null;
                for (int i = 0; arr != null && i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o != null && symbol.equalsIgnoreCase(o.optString("symbol"))) found = o;
                }
                if (found == null) return;
                final org.json.JSONObject target = found;
                final String prefill = target.optString("shares", "") + " " + target.optString("cost", "");
                runOnUiThread(() -> inputDialog("修改 " + symbol, "格式：份额 成本价\n例如：" + prefill,
                        text -> {
                            String[] p2 = text.trim().split("\\s+");
                            if (p2.length < 1) return;
                            try {
                                target.put("shares", p2[0]);
                                if (p2.length > 1) target.put("cost", p2[1]);
                                new Thread(() -> {
                                    try {
                                        TaskHub.pushHoldings(this, doc.toString());
                                        MarketView.refresh(this);
                                        runOnUiThread(() -> {
                                            Notify.show(this, "已更新");
                                            switchTab(TAB_VIEWS);
                                        });
                                    } catch (Exception e) {
                                        runOnUiThread(() -> Notify.show(this, "失败：" + e.getMessage()));
                                    }
                                }).start();
                            } catch (Exception ignored) {
                            }
                        }));
            } catch (Exception ignored) {
            }
        }, "edit-holding").start();
    }

    /** 点虚拟持仓行：改仓位或删除。 */
    private void editVirtual(final String symbol) {
        if (symbol == null || symbol.isEmpty()) return;
        new Thread(() -> {
            try {
                org.json.JSONObject r = TaskHub.fetchVirtual(this);
                org.json.JSONObject doc = new org.json.JSONObject(r.optString("text", "{}"));
                org.json.JSONArray arr = doc.optJSONArray("items");
                org.json.JSONObject found = null;
                for (int i = 0; arr != null && i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o != null && symbol.equalsIgnoreCase(o.optString("symbol"))) found = o;
                }
                if (found == null) return;
                final org.json.JSONObject target = found;
                final String prefill = target.optString("shares", "") + " " + target.optString("cost", "");
                runOnUiThread(() -> {
                    final UiSheet sheet = UiSheet.create(this);
                    sheet.body.addView(Ui.tv(this, "虚拟持仓 " + symbol, 16, Ui.TEXT));
                    final EditText in = new EditText(this);
                    in.setText(prefill);
                    in.setTextSize(14);
                    in.setTextColor(Ui.TEXT);
                    in.setHintTextColor(Ui.DIM);
                    in.setHint("份额 成本价");
                    int pad = Ui.dp(this, 8);
                    in.setPadding(0, pad, 0, pad);
                    sheet.body.addView(in, Ui.matchWrap());
                    TextView save = actionChip("保存", 0xFF24344C, 0xFFD6E4FF);
                    save.setOnClickListener(x -> {
                        String[] p2 = in.getText().toString().trim().split("\\s+");
                        if (p2.length < 1 || p2[0].isEmpty()) return;
                        try {
                            target.put("shares", p2[0]);
                            if (p2.length > 1) target.put("cost", p2[1]);
                            pushVirtualAndRefresh(doc.toString());
                        } catch (Exception ignored) {
                        }
                        sheet.dialog.dismiss();
                    });
                    sheet.actions.addView(save, chipLp(true));
                    TextView del = actionChip("删除", 0xFF3A2530, 0xFFF08AA0);
                    del.setOnClickListener(x -> {
                        try {
                            org.json.JSONArray keep = new org.json.JSONArray();
                            for (int i = 0; i < doc.optJSONArray("items").length(); i++) {
                                org.json.JSONObject o = doc.optJSONArray("items").optJSONObject(i);
                                if (o != null && !symbol.equalsIgnoreCase(o.optString("symbol"))) keep.put(o);
                            }
                            pushVirtualAndRefresh(new org.json.JSONObject().put("items", keep).toString());
                        } catch (Exception ignored) {
                        }
                        sheet.dialog.dismiss();
                    });
                    sheet.actions.addView(del, chipLp(false));
                    sheet.show();
                });
            } catch (Exception ignored) {
            }
        }, "edit-virtual").start();
    }

    private void pushVirtualAndRefresh(String json) {
        new Thread(() -> {
            try {
                TaskHub.pushVirtual(this, json);
                MarketView.refresh(this);
                runOnUiThread(() -> {
                    Notify.show(this, "已更新");
                    switchTab(TAB_VIEWS);
                });
            } catch (Exception e) {
                runOnUiThread(() -> Notify.show(this, "失败：" + e.getMessage()));
            }
        }).start();
    }

    /** 虚拟买入：假设买入某只股票，看板上会多一条虚线。 */
    private void virtualBuy() {
        inputDialog("虚拟买入", "格式：代码 份额 成本价\n例如：GOOG 10 280\n（和持仓一样的填法；价格按该股票本币）",
                text -> {
                    try {
                        String[] p2 = text.trim().split("\\s+");
                        if (p2.length < 3) {
                            Notify.show(this, "格式：代码 投入 成本价");
                            return;
                        }
                        org.json.JSONArray items = new org.json.JSONArray();
                        org.json.JSONObject o = new org.json.JSONObject();
                        String sym = p2[0].toUpperCase();
                        o.put("symbol", sym);
                        o.put("shares", p2[1]);
                        o.put("cost", p2[2]);
                        o.put("currency", sym.endsWith(".HK") || sym.startsWith("IE00") ? "HKD" : "USD");
                        items.put(o);
                        String json = new org.json.JSONObject().put("items", items).toString();
                        new Thread(() -> {
                            try {
                                TaskHub.pushVirtual(this, json);
                                MarketView.refresh(this);
                                runOnUiThread(() -> {
                                    Notify.show(this, "已加入假设买入");
                                    switchTab(TAB_VIEWS);
                                });
                            } catch (Exception e) {
                                runOnUiThread(() -> Notify.show(this, "失败：" + e.getMessage()));
                            }
                        }).start();
                    } catch (Exception e) {
                        Notify.show(this, "格式不对：" + e.getMessage());
                    }
                });
    }

    /** 管理自选：加/删跟踪的标的，改完自动刷新看板。 */
    private void manageWatchlist() {
        final UiSheet sheet = UiSheet.create(this);
        sheet.body.addView(Ui.tv(this, "管理自选", 16, Ui.TEXT));
        final LinearLayout list = Ui.col(this);
        sheet.body.addView(list, Ui.matchWrap());

        final LinearLayout addRow = Ui.row(this);
        addRow.setGravity(Gravity.CENTER_VERTICAL);
        final EditText sym = new EditText(this);
        sym.setHint("代码，如 AMD / 0700.HK");
        sym.setTextSize(13);
        sym.setTextColor(Ui.TEXT);
        sym.setHintTextColor(Ui.DIM);
        addRow.addView(sym, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView add = Ui.tv(this, "添加", 13, 0xFF9FC0F5);
        add.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
        addRow.addView(add);

        final java.util.List<org.json.JSONObject> items = new java.util.ArrayList<>();

        final Runnable[] render = new Runnable[1];
        render[0] = () -> {
            list.removeAllViews();
            for (int i = 0; i < items.size(); i++) {
                org.json.JSONObject o = items.get(i);
                LinearLayout row = Ui.row(this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, Ui.dp(this, 9), 0, Ui.dp(this, 9));
                LinearLayout col = Ui.col(this);
                col.addView(Ui.tv(this, o.optString("name", o.optString("symbol")), 13, 0xFFD5DAE2));
                col.addView(Ui.tv(this, o.optString("symbol"), 10.5f, Ui.DIM));
                row.addView(col, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView del = Ui.tv(this, "×", 16, Ui.DIM);
                final int idx = i;
                del.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 6), 0);
                del.setOnClickListener(v -> {
                    items.remove(idx);
                    render[0].run();
                });
                row.addView(del);
                list.addView(row);
            }
        };

        new Thread(() -> {
            try {
                org.json.JSONObject r = TaskHub.fetchWatchlist(this);
                String text = r.optString("text", "");
                if (!text.isEmpty()) {
                    org.json.JSONArray arr = new org.json.JSONArray(text);
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject o = arr.optJSONObject(i);
                        if (o != null) items.add(o);
                    }
                }
            } catch (Exception ignored) {
            }
            runOnUiThread(() -> render[0].run());
        }, "watchlist-load").start();

        add.setOnClickListener(v -> {
            String code = sym.getText().toString().trim().toUpperCase();
            if (code.isEmpty()) return;
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("symbol", code);
                o.put("name", code);
                items.add(o);
                sym.setText("");
                render[0].run();
            } catch (Exception ignored) {
            }
        });

        TextView save = actionChip("保存并刷新", 0xFF24344C, 0xFFD6E4FF);
        save.setOnClickListener(v -> {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (org.json.JSONObject o : items) arr.put(o);
                final String json = arr.toString();
                new Thread(() -> {
                    try {
                        TaskHub.pushWatchlist(this, json);
                        MarketView.refresh(this);
                        runOnUiThread(() -> {
                            Notify.show(this, "已保存，下个周期生效");
                            sheet.dialog.dismiss();
                            switchTab(TAB_VIEWS);
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> Notify.show(this, "保存失败：" + e.getMessage()));
                    }
                }).start();
            } catch (Exception ignored) {
            }
        });
        sheet.actions.addView(save, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44)));
        sheet.show();
        sheet.body.addView(addRow, Ui.matchWrap());
    }

    /** 持仓管理：列表带删除，底部可新增（代码 / 份额 / 成本价）。 */
    private void editHoldings() {
        final UiSheet sheet = UiSheet.create(this);
        sheet.body.addView(Ui.tv(this, "管理持仓", 16, Ui.TEXT));
        final LinearLayout list = Ui.col(this);
        sheet.body.addView(list, Ui.matchWrap());

        final java.util.List<org.json.JSONObject> items = new java.util.ArrayList<>();
        final org.json.JSONObject doc = new org.json.JSONObject();

        final LinearLayout addBox = Ui.col(this);
        addBox.setPadding(0, Ui.dp(this, 10), 0, 0);
        addBox.addView(Ui.tv(this, "新增持仓", 11, Ui.DIM));
        final EditText sym = new EditText(this);
        sym.setHint("代码，如 AMD / 0700.HK");
        final EditText sh = new EditText(this);
        sh.setHint("份额");
        final EditText cost = new EditText(this);
        cost.setHint("成本价");
        for (EditText e : new EditText[]{sym, sh, cost}) {
            e.setTextSize(13.5f);
            e.setTextColor(Ui.TEXT);
            e.setHintTextColor(Ui.DIM);
            e.setSingleLine(true);
            addBox.addView(e, Ui.matchWrap());
        }
        addBox.setVisibility(View.GONE);

        final Runnable[] render = new Runnable[1];
        render[0] = () -> {
            list.removeAllViews();
            for (int k = 0; k < items.size(); k++) {
                org.json.JSONObject o = items.get(k);
                LinearLayout row = Ui.row(this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, Ui.dp(this, 9), 0, Ui.dp(this, 9));
                LinearLayout col = Ui.col(this);
                col.addView(Ui.tv(this, o.optString("name", o.optString("symbol")), 13, 0xFFD5DAE2));
                col.addView(Ui.tv(this, o.optString("shares", "") + " 份 · 成本 "
                        + o.optString("cost", ""), 10.5f, Ui.DIM));
                row.addView(col, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView del = Ui.tv(this, "×", 16, Ui.DIM);
                final int idx = k;
                del.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 6), 0);
                del.setOnClickListener(x -> {
                    items.remove(idx);
                    render[0].run();
                });
                row.addView(del);
                list.addView(row);
            }
        };

        new Thread(() -> {
            try {
                org.json.JSONObject r = TaskHub.fetchHoldings(this);
                String text = r.optString("text", "");
                if (!text.isEmpty()) {
                    org.json.JSONObject d = new org.json.JSONObject(text);
                    org.json.JSONArray arr = d.optJSONArray("items");
                    for (int k = 0; arr != null && k < arr.length(); k++) {
                        org.json.JSONObject o = arr.optJSONObject(k);
                        if (o != null) items.add(o);
                    }
                    for (java.util.Iterator<String> it = d.keys(); it.hasNext(); ) {
                        String key = it.next();
                        if (!"items".equals(key)) doc.put(key, d.get(key));
                    }
                }
            } catch (Exception ignored) {
            }
            runOnUiThread(() -> render[0].run());
        }, "holdings-load").start();

        TextView addToggle = actionChip("＋ 新增", 0xFF1B2432, 0xFFB9C6DA);
        addToggle.setOnClickListener(x -> addBox.setVisibility(View.VISIBLE));
        sheet.body.addView(addToggle, Ui.matchWrap());

        TextView confirm = actionChip("添加到列表", 0xFF24344C, 0xFFD6E4FF);
        confirm.setOnClickListener(x -> {
            String code = sym.getText().toString().trim().toUpperCase();
            if (code.isEmpty()) return;
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("symbol", code);
                o.put("name", code);
                o.put("shares", sh.getText().toString().trim());
                o.put("cost", cost.getText().toString().trim());
                o.put("currency", code.endsWith(".HK") || code.startsWith("IE00") ? "HKD" : "USD");
                items.add(o);
                sym.setText("");
                sh.setText("");
                cost.setText("");
                addBox.setVisibility(View.GONE);
                render[0].run();
            } catch (Exception ignored) {
            }
        });
        addBox.addView(confirm, Ui.matchWrap());
        sheet.body.addView(addBox, Ui.matchWrap());

        TextView save = actionChip("保存并刷新", 0xFF24344C, 0xFFD6E4FF);
        save.setOnClickListener(x -> {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (org.json.JSONObject o : items) arr.put(o);
                doc.put("items", arr);
                final String json = doc.toString();
                new Thread(() -> {
                    try {
                        TaskHub.pushHoldings(this, json);
                        MarketView.refresh(this);
                        runOnUiThread(() -> {
                            Notify.show(this, "已保存");
                            sheet.dialog.dismiss();
                            switchTab(TAB_VIEWS);
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> Notify.show(this, "失败：" + e.getMessage()));
                    }
                }).start();
            } catch (Exception ignored) {
            }
        });
        sheet.actions.addView(save, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44)));
        sheet.show();
    }


    /** 全部行情：底部面板。 */
    private void showMarketSheet() {
        final UiSheet sheet = UiSheet.create(this);
        sheet.body.addView(Ui.tv(this, "股价看板", 16, Ui.TEXT));
        final TextView tip = Ui.tv(this, "加载中…", 11.5f, Ui.DIM);
        tip.setPadding(0, Ui.dp(this, 8), 0, 0);
        sheet.body.addView(tip);
        TextView wl = actionChip("管理自选", 0xFF24344C, 0xFFD6E4FF);
        wl.setOnClickListener(v -> { sheet.dialog.dismiss(); manageWatchlist(); });
        sheet.actions.addView(wl, chipLp(true));

        TextView edit = actionChip("编辑持仓", 0xFF24344C, 0xFFD6E4FF);
        edit.setOnClickListener(v -> {
            sheet.dialog.dismiss();
            editHoldings();
        });
        sheet.actions.addView(edit, chipLp(false));
        sheet.show();
        new Thread(() -> {
            try {
                org.json.JSONObject r = TaskHub.fetchMarket(this);
                String text = r.optString("text", "");
                if (text.isEmpty()) {
                    runOnUiThread(() -> tip.setText("还没有数据（VPS 每 30 分钟更新）"));
                    return;
                }
                org.json.JSONArray items = new org.json.JSONObject(text).optJSONArray("items");
                runOnUiThread(() -> {
                    sheet.body.removeView(tip);
                    for (int i = 0; items != null && i < items.length(); i++) {
                        org.json.JSONObject o = items.optJSONObject(i);
                        if (o == null) continue;
                        LinearLayout row = Ui.row(this);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setPadding(0, Ui.dp(this, 9), 0, Ui.dp(this, 9));
                        row.addView(Ui.tv(this, o.optString("name", o.optString("symbol")), 13,
                                0xFFD5DAE2), Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        double chg = o.optDouble("change_pct", 0);
                        row.addView(Ui.tv(this, o.optString("price", "-") + "  "
                                        + String.format(java.util.Locale.CHINA, "%+.2f%%", chg),
                                13, chg >= 0 ? 0xFF5FD08A : 0xFFE5677A));
                        sheet.body.addView(row);
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> tip.setText("拉取失败：" + e.getMessage()));
            }
        }, "market-sheet").start();
    }

    /** 收藏页：抖音 / 小红书 / 公众号链接。 */
    private View buildViews() {
        if (System.currentTimeMillis() - lastBookmarkSync > 30_000L) {
            lastBookmarkSync = System.currentTimeMillis();
            syncBookmarks();
        }
        ScrollView sv = new ScrollView(this);
        LinearLayout v = Ui.col(this);
        v.setPadding(0, 0, 0, Ui.dp(this, 20));

        final LinearLayout chips = Ui.row(this);
        android.widget.HorizontalScrollView chipScroll = new android.widget.HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipScroll.addView(chips, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams clp2 = Ui.matchWrap();
        clp2.setMargins(0, 0, 0, Ui.dp(this, 10));
        v.addView(chipScroll, clp2);
        buildTagChips(chips);

        LinearLayout box = Ui.col(this);
        v.addView(box, Ui.matchWrap());


        new Thread(() -> {
            java.util.List<org.json.JSONObject> links = new java.util.ArrayList<>();
            try {
                links = AgentDb.get(this).savedLinks(60);
            } catch (Exception ignored) {
            }
            final java.util.List<org.json.JSONObject> ls = links;
            runOnUiThread(() -> {
                box.removeAllViews();
                if (ls.isEmpty()) {
                    LinearLayout empty = Ui.col(this);
                    empty.setPadding(0, Ui.dp(this, 30), 0, Ui.dp(this, 30));
                    empty.setGravity(Gravity.CENTER);
                    empty.addView(Ui.tv(this, "还没有收藏的链接", 13, 0xFF8A93A2));
                    TextView hint = Ui.tv(this, "把链接粘到下面的输入框，回车即可归档\nMac 上收藏的也会出现在这里", 11, Ui.DIM);
                    hint.setGravity(Gravity.CENTER);
                    hint.setPadding(0, Ui.dp(this, 6), 0, 0);
                    empty.addView(hint);
                    box.addView(empty);
                    return;
                }
                int shown = 0;
                for (org.json.JSONObject o : ls) {
                    String tags = o.optString("tags", "");
                    String st = o.optString("state", "inbox");
                    if ("待读".equals(linkFilter)) {
                        if ("done".equals(st)) continue;
                    } else if ("已读".equals(linkFilter)) {
                        if (!"done".equals(st)) continue;
                    } else if (!"全部".equals(linkFilter)
                            && !linkFilter.equals(o.optString("topic"))) {
                        continue;
                    }
                    if (!linkQuery.isEmpty()) {
                        String hay = (o.optString("summary") + " " + o.optString("tags")
                                + " " + o.optString("comment") + " " + o.optString("text"))
                                .toLowerCase();
                        if (!hay.contains(linkQuery.toLowerCase())) continue;
                    }
                    box.addView(linkRow(o));
                    shown++;
                }
                if (shown == 0) {
                    LinearLayout empty = Ui.col(this);
                    empty.setPadding(0, Ui.dp(this, 30), 0, Ui.dp(this, 30));
                    empty.setGravity(Gravity.CENTER);
                    empty.addView(Ui.tv(this, "这个分类下还没有收藏", 12.5f, 0xFF8A93A2));
                    box.addView(empty);
                }
            });
        }, "links").start();

        sv.addView(v);
        return sv;
    }

    private String linkFilter = "全部";
    private String linkQuery = "";
    private long lastWaterTapMs;

    private void buildTagChips(LinearLayout box) {
        box.removeAllViews();

        if (!linkQuery.isEmpty()) {
            TextView clear = Ui.tv(this, "✕ " + linkQuery, 11.5f, 0xFFDFE3EA);
            clear.setGravity(Gravity.CENTER);
            clear.setBackground(Ui.round(this, 999, 0xFF2A313D));
            clear.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
            LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            qlp.setMarginEnd(Ui.dp(this, 8));
            clear.setOnClickListener(qz -> {
                linkQuery = "";
                switchTab(TAB_VIEWS);
            });
            box.addView(clear, qlp);
        }

        for (String tag : LinkTag.FILTERS) {
            boolean on = tag.equals(linkFilter);
            TextView chip = Ui.tv(this, tag, 11.5f, on ? 0xFF0B0D10 : 0xFFB9C6DA);
            chip.setGravity(Gravity.CENTER);
            chip.setBackground(Ui.round(this, 999, on ? Ui.ACCENT : 0xFF1B2432));
            chip.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(Ui.dp(this, 8));
            chip.setOnClickListener(x -> {
                linkFilter = tag;
                switchTab(TAB_VIEWS);
            });
            box.addView(chip, lp);
        }
    }

    /** 读取剪贴板里的链接并归档。 */
    private void addLinkFromClipboard() {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                Notify.show(this, "剪贴板是空的", Notify.WARN);
                return;
            }
            android.content.ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence t = clip.getItemAt(0).coerceToText(this);
            String text = t == null ? "" : t.toString().trim();
            if (!text.contains("http")) {
                Notify.show(this, "剪贴板里没有链接", Notify.WARN);
                return;
            }
            Notify.show(this, "正在归档…");
            ShareIngest.ingest(this, text, (noteId, summary, err) -> {
                if (err != null) {
                    Notify.show(this, "失败：" + err);
                    return;
                }
                Notify.show(this, "已收藏");
                lastBookmarkSync = 0;
                switchTab(TAB_VIEWS);
            });
        } catch (Exception e) {
            Notify.show(this, "读取剪贴板失败", Notify.WARN);
        }
    }

    /** 就这条收藏向 Mac 提问。 */
    private void askAboutLink(org.json.JSONObject o) {
        final UiSheet sheet = UiSheet.create(this);
        sheet.body.addView(Ui.tv(this, "问这条资料", 15, Ui.TEXT));
        TextView head = Ui.tv(this, o.optString("summary", ""), 11.5f, Ui.DIM);
        head.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 8));
        sheet.body.addView(head);

        final EditText input = new EditText(this);
        input.setHint("比如：他说成本多少？");
        input.setTextSize(13);
        input.setTextColor(Ui.TEXT);
        input.setHintTextColor(Ui.DIM);
        sheet.body.addView(input, Ui.matchWrap());

        final LinearLayout answerBox = Ui.col(this);
        sheet.body.addView(answerBox, Ui.matchWrap());

        TextView send = Ui.tv(this, "提问（Mac 上找答案）", 13, 0xFF0B0D10);
        send.setGravity(Gravity.CENTER);
        send.setBackground(Ui.round(this, 12, Ui.ACCENT));
        send.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        send.setOnClickListener(v -> {
            String q = input.getText().toString().trim();
            if (q.isEmpty()) {
                Notify.show(this, "先写问题", Notify.WARN);
                return;
            }
            answerBox.removeAllViews();
            TextView wait = Ui.tv(this, "已发给 Mac，等它读完资料…", 11.5f, Ui.DIM);
            wait.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 8));
            answerBox.addView(wait);
            new Thread(() -> {
                try {
                    TaskHub.askAdd(this, o.optString("id"), q);
                } catch (Exception e) {
                    runOnUiThread(() -> Notify.show(this, "发送失败：" + e.getMessage(), Notify.WARN));
                    return;
                }
                // 轮询答案，最多 3 分钟
                for (int i = 0; i < 90; i++) {
                    try {
                        Thread.sleep(2000);
                        org.json.JSONArray jobs = TaskHub.askList(this, o.optString("id"));
                        if (jobs == null || jobs.length() == 0) continue;
                        org.json.JSONObject top = jobs.getJSONObject(0);
                        if (!"done".equals(top.optString("status"))) continue;
                        String a = top.optString("answer", "");
                        runOnUiThread(() -> {
                            answerBox.removeAllViews();
                            TextView label = Ui.tv(this, "Mac 的回答", 10.5f, Ui.DIM);
                            answerBox.addView(label);
                            TextView tv = Ui.tv(this, a.isEmpty() ? "没有答案" : a, 12.5f, 0xFFD5DAE2);
                            tv.setPadding(0, Ui.dp(this, 4), 0, 0);
                            tv.setTextIsSelectable(true);
                            answerBox.addView(tv);
                        });
                        return;
                    } catch (Exception ignored) {
                    }
                }
                runOnUiThread(() -> Notify.show(this, "Mac 还没答复，稍后再问", Notify.WARN));
            }, "ask-mac").start();
        });
        sheet.body.addView(send, Ui.matchWrap());
        sheet.show();
    }

    /** 收藏详情：基本信息 + 点评 + 与 Agent 对话。 */
    private void linkDetail(org.json.JSONObject o) {
        final UiSheet sheet = UiSheet.create(this);
        final String noteId = o.optString("id", "");
        final String tags = o.optString("tags", "");
        final String url = firstUrl(o.optString("text"));

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView badge = Ui.tv(this, o.optString("host", "链"), 9.5f, 0xFF0B0D10);
        badge.setGravity(Gravity.CENTER);
        int color = "小红书".equals(o.optString("host")) ? 0xFFFF6B81
                : "B站".equals(o.optString("host")) ? 0xFFFB7299
                : "抖音".equals(o.optString("host")) ? 0xFF4FC3F7 : 0xFF5FD08A;
        badge.setBackground(Ui.round(this, 8, color));
        LinearLayout.LayoutParams blp = Ui.lp(Ui.dp(this, 42), Ui.dp(this, 20));
        blp.setMarginEnd(Ui.dp(this, 10));
        head.addView(badge, blp);
        head.addView(Ui.tv(this, Ui.when(o.optLong("created")), 10.5f, Ui.DIM),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView readBtn = Ui.tv(this, "标记已读", 10.5f, 0xFF5FD08A);
        readBtn.setOnClickListener(v -> {
            AgentDb.get(this).setNoteState(noteId, "done");
            Notify.show(this, "已标记已读", Notify.OK);
            sheet.dialog.dismiss();
            switchTab(TAB_VIEWS);
        });
        head.addView(readBtn);
        sheet.body.addView(head, Ui.matchWrap());

        TextView title = Ui.tv(this, o.optString("summary", "未命名"), 15, Ui.TEXT);
        title.setPadding(0, Ui.dp(this, 10), 0, 0);
        sheet.body.addView(title);

        TextView linkView = Ui.tv(this, url.isEmpty() ? "（没有链接）" : url, 10.5f, 0xFF9FC0F5);
        linkView.setPadding(0, Ui.dp(this, 6), 0, 0);
        linkView.setMaxLines(2);
        linkView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        linkView.setOnClickListener(v -> openOriginal(url));
        sheet.body.addView(linkView);

        final TextView answerBox = Ui.tv(this, "", 12.5f, 0xFFD5DAE2);
        answerBox.setPadding(0, Ui.dp(this, 12), 0, 0);
        answerBox.setTextIsSelectable(true);

        // 点评
        final EditText comment = new EditText(this);
        comment.setHint("我的见解 / 为什么存它");
        comment.setTextSize(12.5f);
        comment.setTextColor(Ui.TEXT);
        comment.setHintTextColor(Ui.DIM);
        comment.setText(o.optString("comment", ""));
        comment.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 6));
        sheet.body.addView(comment, Ui.matchWrap());

        // 与 Agent 对话
        LinearLayout askRow = Ui.row(this);
        askRow.setGravity(Gravity.CENTER_VERTICAL);
        final EditText askInput = new EditText(this);
        askInput.setHint("问这条资料…");
        askInput.setTextSize(12.5f);
        askInput.setTextColor(Ui.TEXT);
        askInput.setHintTextColor(Ui.DIM);
        askRow.addView(askInput, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView askBtn = Ui.tv(this, "问", 13, 0xFF9FC0F5);
        askBtn.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
        askRow.addView(askBtn);
        sheet.body.addView(askRow, Ui.matchWrap());
        sheet.body.addView(answerBox, Ui.matchWrap());

        askBtn.setOnClickListener(v -> {
            String q = askInput.getText().toString().trim();
            if (q.isEmpty()) return;
            answerBox.setText("已发给 Mac，等它读完资料…");
            new Thread(() -> {
                try {
                    TaskHub.askAdd(this, noteId, q);
                } catch (Exception e) {
                    runOnUiThread(() -> answerBox.setText("发送失败：" + e.getMessage()));
                    return;
                }
                for (int i = 0; i < 90; i++) {
                    try {
                        Thread.sleep(2000);
                        org.json.JSONArray jobs = TaskHub.askList(this, noteId);
                        if (jobs == null || jobs.length() == 0) continue;
                        org.json.JSONObject top = jobs.getJSONObject(0);
                        if (!"done".equals(top.optString("status"))) continue;
                        String a = top.optString("answer", "（没有答案）");
                        runOnUiThread(() -> answerBox.setText("Agent：" + a));
                        return;
                    } catch (Exception ignored) {
                    }
                }
            }, "ask-detail").start();
        });

        TextView save = Ui.tv(this, "保存点评", 13, 0xFF0B0D10);
        save.setGravity(Gravity.CENTER);
        save.setBackground(Ui.round(this, 12, Ui.ACCENT));
        save.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        save.setOnClickListener(v -> {
            String text = comment.getText().toString().trim();
            AgentDb.get(this).setNoteComment(noteId, text);
            new Thread(() -> {
                try {
                    TaskHub.captureNote(this, noteId, text, tags);
                } catch (Exception ignored) {
                }
            }, "capture-note").start();
            Notify.show(this, "点评已保存", Notify.OK);
            sheet.dialog.dismiss();
            switchTab(TAB_VIEWS);
        });
        LinearLayout.LayoutParams slp = Ui.matchWrap();
        slp.setMargins(0, Ui.dp(this, 14), 0, 0);
        sheet.body.addView(save, slp);
        sheet.show();
    }

    /** 收藏项的操作面板：摘要 / 写评论 / 打开原链接。 */
    private void linkActions(org.json.JSONObject o) {
        final UiSheet sheet = UiSheet.create(this);
        sheet.body.addView(Ui.tv(this, "这条收藏", 15, Ui.TEXT));
        TextView sum = Ui.tv(this, o.optString("summary", ""), 12.5f, 0xFFB9C2CE);
        sum.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 10));
        sheet.body.addView(sum);

        LinearLayout acts = Ui.row(this);
        TextView open = actionChip("打开原链接", 0xFF1B2432, 0xFFB9C6DA);
        open.setOnClickListener(v -> {
            sheet.dialog.dismiss();
            openOriginal(o.optString("text"));
        });
        acts.addView(open, chipLp(true));
        TextView detail = actionChip("看整理详情", 0xFF1B2432, 0xFFB9C6DA);
        detail.setOnClickListener(v -> {
            sheet.dialog.dismiss();
            showNoteDetail(o.optString("id"));
        });
        acts.addView(detail, chipLp(false));
        TextView askChip = actionChip("问这条", 0xFF1B2432, 0xFF9FC0F5);
        askChip.setOnClickListener(v -> {
            sheet.dialog.dismiss();
            askAboutLink(o);
        });
        sheet.show();
        acts.addView(askChip, chipLp(true));
        sheet.body.addView(acts, Ui.matchWrap());
        sheet.show();

        final EditText input = new EditText(this);
        input.setHint("写点想法，比如「这条是自媒体参考」");
        input.setTextSize(13);
        input.setTextColor(Ui.TEXT);
        input.setHintTextColor(Ui.DIM);
        input.setText(o.optString("comment", ""));
        input.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 6));
        sheet.body.addView(input, Ui.matchWrap());

        TextView save = Ui.tv(this, "保存并交给 Mac 归类", 13, 0xFF0B0D10);
        save.setGravity(Gravity.CENTER);
        save.setBackground(Ui.round(this, 12, Ui.ACCENT));
        save.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        save.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            if (text.isEmpty()) {
                Notify.show(this, "先写一句", Notify.WARN);
                return;
            }
            AgentDb.get(this).setNoteComment(o.optString("id"), text);
            sheet.dialog.dismiss();
            Notify.show(this, "已保存");
            final String tags = o.optString("tags", "");
            new Thread(() -> {
                try {
                    TaskHub.captureNote(this, o.optString("id"), text, tags);
                } catch (Exception ignored) {
                }
            }, "capture-note").start();
            // 推给 Mac，让那边的 agent 读原文并归类
            if (TaskHub.configured(this)) {
                new Thread(() -> {
                    try {
                        TaskHub.pushTask(this, "收藏评论：" + text
                                + "\n原链接：" + firstUrl(o.optString("text"))
                                + "\n请抓取原文、写 300 字笔记，并按评论重新归类。", "mac");
                        runOnUiThread(() -> Notify.show(this, "已派给 Mac", Notify.OK));
                    } catch (Exception e) {
                        runOnUiThread(() -> Notify.show(this, "派发失败：" + e.getMessage(), Notify.WARN));
                    }
                }, "mac-task").start();
            }
            switchTab(TAB_VIEWS);
        });
        sheet.body.addView(save, Ui.matchWrap());
    }

    private String firstUrl(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("https?://\\S+").matcher(text == null ? "" : text);
        return m.find() ? m.group() : "";
    }

    /** 打开原始链接（会跳到抖音/小红书 App 或浏览器）。 */
    private void openOriginal(String text) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("https?://\\S+").matcher(text == null ? "" : text);
            if (!m.find()) {
                Notify.show(this, "这条没有可用链接", Notify.WARN);
                return;
            }
            String url = m.group();
            startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(url)));
        } catch (Exception e) {
            Notify.show(this, "打开失败：" + e.getMessage(), Notify.WARN);
        }
    }

    private View linkRow(org.json.JSONObject o) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        row.setClickable(true);

        TextView badge = Ui.tv(this, o.optString("host", "链"), 9.5f, 0xFF0B0D10);
        badge.setGravity(Gravity.CENTER);
        int color = "小红书".equals(o.optString("host")) ? 0xFFFF6B81
                : "抖音".equals(o.optString("host")) ? 0xFF4FC3F7 : 0xFF5FD08A;
        badge.setBackground(Ui.round(this, 8, color));
        LinearLayout.LayoutParams blp = Ui.lp(Ui.dp(this, 40), Ui.dp(this, 20));
        blp.setMarginEnd(Ui.dp(this, 10));
        row.addView(badge, blp);

        LinearLayout main = Ui.col(this);
        String title = o.optString("summary", "").trim();
        if (title.isEmpty()) title = "未命名链接";
        TextView t = Ui.tv(this, title, 12.5f, 0xFFDFE3EA);
        t.setMaxLines(2);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        main.addView(t);
        boolean done = "done".equals(o.optString("state", "inbox"));
        TextView meta = Ui.tv(this, (done ? "✓ " : "○ ") + o.optString("tags", "")
                        + " · " + Ui.when(o.optLong("created")), 10, done ? 0xFF5FD08A : Ui.DIM);
        meta.setPadding(0, Ui.dp(this, 2), 0, 0);
        main.addView(meta);
        String cm = o.optString("comment", "").trim();
        if (!cm.isEmpty()) {
            TextView cv = Ui.tv(this, "💬 " + cm, 10.5f, 0xFF9FC0F5);
            cv.setMaxLines(2);
            cv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            cv.setPadding(0, Ui.dp(this, 3), 0, 0);
            main.addView(cv);
        }
        row.addView(main, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row.setOnClickListener(x -> {
            startActivity(new android.content.Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_LINK_ID, o.optString("id")));
        });
        final org.json.JSONObject item = o;
        row.setOnLongClickListener(x -> {
            final String id = item.optString("id");
            boolean doneNow = "done".equals(item.optString("state", "inbox"));
            AgentDb.get(this).setNoteState(id, doneNow ? "inbox" : "done");
            Notify.show(this, doneNow ? "已标回未读" : "已标记已读", Notify.OK);
            switchTab(TAB_VIEWS);
            return true;
        });
        return row;
    }



    private View viewRow(String id) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        row.setClickable(true);

        TextView icon = Ui.tv(this, id.startsWith("gen") ? "图" : "单", 10, Ui.MUTED);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(Ui.round(this, 9, 0xFF1B2129, Ui.STROKE));
        row.addView(icon, Ui.lp(Ui.dp(this, 30), Ui.dp(this, 30)));
        ((LinearLayout.LayoutParams) icon.getLayoutParams()).setMarginEnd(Ui.dp(this, 12));

        LinearLayout main = Ui.col(this);
        main.addView(Ui.tv(this, viewTitle(id), 12.5f, 0xFFDFE3EA));
        TextView meta = Ui.tv(this, id + " · " + Ui.bytes(ViewStore.size(this, id))
                + " · " + Ui.when(ViewStore.created(this, id)), 10, Ui.DIM);
        meta.setPadding(0, Ui.dp(this, 2), 0, 0);
        main.addView(meta);
        row.addView(main, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView more = Ui.tv(this, "⋯", 15, Ui.FAINT);
        more.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        more.setOnClickListener(v -> showViewMenu(id));
        row.addView(more);

        row.setOnClickListener(v -> openView(id));

        LinearLayout wrap = Ui.col(this);
        wrap.addView(row);
        View line = new View(this);
        line.setBackgroundColor(0xFF1A1F28);
        wrap.addView(line, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return wrap;
    }

    private void showViewMenu(final String id) {
        String[] items = {"打开", "重命名", "导出 HTML", "再改一版", "删除"};
        new AlertDialog.Builder(this)
                .setTitle(ViewStore.label(this, id))
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            openView(id);
                            break;
                        case 1:
                            renameView(id);
                            break;
                        case 2:
                            exportView(id);
                            break;
                        case 3:
                            startActivity(new Intent(this, ChatActivity.class)
                                    .putExtra(ChatActivity.EXTRA_PREV_ID, id));
                            break;
                        default:
                            confirmDelete(id);
                            break;
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void renameView(String id) {
        EditText input = new EditText(this);
        input.setText(ViewStore.label(this, id));
        input.setSelection(input.getText().length());
        input.setPadding(Ui.dp(this, 24), Ui.dp(this, 12), Ui.dp(this, 24), Ui.dp(this, 12));
        new AlertDialog.Builder(this)
                .setTitle("重命名")
                .setView(input)
                .setPositiveButton("保存", (d, w) -> {
                    try {
                        ViewStore.rename(this, id, input.getText().toString().trim());
                        switchTab(TAB_VIEWS);
                    } catch (Exception e) {
                        Notify.show(this, "失败：" + e.getMessage());
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void exportView(String id) {
        try {
            String html = ViewStore.readHtml(this, id);
            exportViewId = id;
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("text/html");
            i.putExtra(Intent.EXTRA_TITLE, ViewStore.label(this, id) + ".html");
            startActivityForResult(i, REQ_EXPORT);
            pendingHtml = html;
        } catch (Exception e) {
            Notify.show(this, "导出失败：" + e.getMessage());
        }
    }

    private String pendingHtml;

    private void confirmDelete(final String id) {
        new AlertDialog.Builder(this)
                .setTitle("删除「" + ViewStore.label(this, id) + "」？")
                .setMessage("只会删掉 views/" + id + " 目录，数据不受影响。")
                .setPositiveButton("删除", (d, w) -> {
                    ViewStore.delete(this, id);
                    switchTab(TAB_VIEWS);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------- 录音 tab ----------------

    private View buildRecordings() {
        ScrollView sv = new ScrollView(this);
        LinearLayout v = Ui.col(this);
        v.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 20));
        List<TranscriptStore.Recording> list = TranscriptStore.list(this);
        if (list.isEmpty()) {
            v.addView(emptyState("还没有录音",
                    "双击耳机、按板子 KEYA 或点右下角麦克风开始"));
        } else {
            for (TranscriptStore.Recording r : list) v.addView(recordingRow(r));
        }
        sv.addView(v);
        return sv;
    }

    private View recordingRow(TranscriptStore.Recording r) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        row.setClickable(true);

        boolean hasText = r.hasTranscript();
        TextView icon = Ui.tv(this, "●", 9, hasText ? Ui.ACCENT : Ui.FAINT);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(Ui.round(this, 9, hasText ? Ui.BLUE_BG : 0xFF1B2129));
        row.addView(icon, Ui.lp(Ui.dp(this, 30), Ui.dp(this, 30)));
        ((LinearLayout.LayoutParams) icon.getLayoutParams()).setMarginEnd(Ui.dp(this, 12));

        LinearLayout main = Ui.col(this);
        String text = r.transcript();
        main.addView(Ui.tv(this, hasText ? clip(text, 60) : r.label(), 12.5f, 0xFFDFE3EA));
        TextView meta = Ui.tv(this, Ui.when(r.modified) + " · " + r.durationSec() + " 秒 · "
                + (hasText ? "已转录" : "未转录"), 10, Ui.DIM);
        meta.setPadding(0, Ui.dp(this, 2), 0, 0);
        main.addView(meta);
        row.addView(main, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView play = Ui.tv(this, "▶", 13, 0xFF9FC0F5);
        play.setGravity(Gravity.CENTER);
        play.setBackground(Ui.round(this, 9, 0xFF1B2432, 0xFF2A313D));
        play.setPadding(Ui.dp(this, 11), Ui.dp(this, 6), Ui.dp(this, 11), Ui.dp(this, 6));
        play.setOnClickListener(v -> playRecording(r.wav.getName()));
        row.addView(play);

        row.setOnClickListener(v -> showRecording(r));
        row.setOnLongClickListener(v -> {
            confirm("删除这段录音？", r.wav.getName() + "（转录文本也会一起删除）", "删除", () -> {
                TranscriptStore.delete(r.wav);
                switchTab(TAB_REC);
            });
            return true;
        });
        LinearLayout wrap = Ui.col(this);
        wrap.addView(row);
        View line = new View(this);
        line.setBackgroundColor(0xFF1A1F28);
        wrap.addView(line, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return wrap;
    }

    /** 录音详情：底部面板，播放 + 转录，和 App 其它面板一致。 */
    private void showRecording(final TranscriptStore.Recording rec) {
        final UiSheet sheet = UiSheet.create(this);
        final String text = rec.transcript();
        boolean exists = rec.wav != null && rec.wav.exists();

        TextView title = Ui.tv(this, rec.wav == null ? "录音" : rec.wav.getName(), 16, Ui.TEXT);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        sheet.body.addView(title);

        TextView meta = Ui.tv(this, Ui.when(rec.modified) + " · " + rec.durationSec() + " 秒 · "
                + (exists ? formatSize(rec.wav.length()) : "音频文件已不存在"), 11,
                exists ? Ui.DIM : Ui.FAINT);
        meta.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 10));
        sheet.body.addView(meta);

        if (text.isEmpty()) {
            TextView tip = Ui.tv(this, "这段录音还没有转录。", 12.5f, Ui.DIM);
            tip.setPadding(0, 0, 0, Ui.dp(this, 10));
            sheet.body.addView(tip);
        } else {
            TextView tv = Ui.tv(this, text, 13.5f, 0xFFD5DAE2);
            tv.setTextIsSelectable(true);
            tv.setLineSpacing(Ui.dp(this, 2), 1.4f);
            sheet.body.addView(tv);
        }

        TextView playBtn = actionChip(exists ? "▶  播放" : "音频已丢失", 0xFF24344C, 0xFFD6E4FF);
        playBtn.setEnabled(exists);
        playBtn.setOnClickListener(v -> playRecording(rec.wav.getName()));
        sheet.actions.addView(playBtn, chipLp(true));

        TextView txBtn = actionChip(text.isEmpty() ? "立即转录" : "重新转录", 0xFF24344C, 0xFFD6E4FF);
        txBtn.setOnClickListener(v -> {
            TranscriptQueue.get(this).enqueue(rec.wav, true);
            Notify.show(this, "已加入转录队列");
        });
        sheet.actions.addView(txBtn, chipLp(false));

        sheet.show();
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024 * 1024) return String.format(java.util.Locale.CHINA, "%.1f MB", bytes / 1048576.0);
        if (bytes >= 1024) return (bytes / 1024) + " KB";
        return bytes + " B";
    }

    // ---------------- 待办 tab ----------------

    /** 提交输入框内容：@name 派活，否则记为文字笔记。 */
    private void submitComposer(EditText input) {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        input.setText("");
        if (text.startsWith("@")) {
            int sp = text.indexOf(' ');
            final String agent = (sp > 1 ? text.substring(1, sp) : text.substring(1)).trim();
            final String body = sp > 1 ? text.substring(sp + 1).trim() : "";
            if (body.isEmpty()) {
                Notify.show(this, "格式：@mac 帮我做…");
                return;
            }
            if (!TaskHub.configured(this)) {
                Notify.show(this, "先在设置里填中转站地址");
                return;
            }
            Notify.show(this, "已派给 " + agent + "…");
            new Thread(() -> {
                try {
                    int id = TaskHub.pushTask(this, body, agent);
                    runOnUiThread(() -> Notify.show(this, "已派给 " + agent + " #" + id));
                } catch (Exception e) {
                    runOnUiThread(() -> Notify.show(this, "派活失败：" + e.getMessage()));
                }
            }).start();
            return;
        }
        Notify.show(this, "记下了");
        new Thread(() -> TextNote.save(this, text, (id, out, err) ->
                runOnUiThread(() -> {
                    if (err != null) Notify.show(this, "整理失败：" + err);
                    switchTab(TAB_TODAY);
                })), "text-note").start();
    }
    /** 录音浮层：波形 + 计时 + 松开发送/上滑取消。 */
    private void showRecOverlay() {
        if (recOverlay == null) {
            recOverlay = Ui.col(this);
            recOverlay.setBackground(Ui.round(this, 18, 0xFF1C212B, 0xFF303845));
            recOverlay.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 12));
            recOverlay.setGravity(Gravity.CENTER);

            LinearLayout bars = Ui.row(this);
            bars.setGravity(Gravity.CENTER);
            recBars.clear();
            for (int i = 0; i < 7; i++) {
                View bar = new View(this);
                bar.setBackground(Ui.round(this, 2, Ui.ACCENT));
                LinearLayout.LayoutParams bp = Ui.lp(Ui.dp(this, 4), Ui.dp(this, 10));
                bp.setMarginEnd(Ui.dp(this, 4));
                bars.addView(bar, bp);
                recBars.add(bar);
            }
            recOverlay.addView(bars);
            recTimer = Ui.tv(this, "0:00", 13, Ui.TEXT);
            recTimer.setPadding(0, Ui.dp(this, 8), 0, 0);
            recOverlay.addView(recTimer);
            recHint = Ui.tv(this, "松开发送 · 上滑取消", 10.5f, Ui.DIM);
            recHint.setPadding(0, Ui.dp(this, 4), 0, 0);
            recOverlay.addView(recHint);

            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    Ui.dp(this, 190), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.bottomMargin = Ui.dp(this, 170);
            ((ViewGroup) findViewById(android.R.id.content)).addView(recOverlay, lp);
        }
        recOverlay.setVisibility(View.VISIBLE);
        recStartMs = System.currentTimeMillis();
        startRecTicker();
    }

    private void startRecTicker() {
        stopRecTicker();
        recTicker = new Runnable() {
            @Override
            public void run() {
                if (recOverlay == null || recOverlay.getVisibility() != View.VISIBLE) return;
                long s2 = (System.currentTimeMillis() - recStartMs) / 1000;
                if (recTimer != null) recTimer.setText(String.format(java.util.Locale.CHINA, "%d:%02d", s2 / 60, s2 % 60));
                for (View bar : recBars) {
                    int h = Ui.dp(HomeActivity.this, 6 + (int) (Math.random() * 22));
                    ViewGroup.LayoutParams lp = bar.getLayoutParams();
                    lp.height = h;
                    bar.setLayoutParams(lp);
                }
                ui.postDelayed(this, 100);
            }
        };
        ui.post(recTicker);
    }

    private void stopRecTicker() {
        if (recTicker != null) ui.removeCallbacks(recTicker);
        recTicker = null;
    }

    private void hideRecOverlay() {
        stopRecTicker();
        if (recOverlay != null) recOverlay.setVisibility(View.GONE);
    }

    /** 输入 @ 时在输入框上方就地展开在线 agent 列表（不弹窗）。 */
    private void showAgentPanel(EditText input, Runnable onDone) {
        if (!TaskHub.configured(this)) {
            onDone.run();
            Notify.show(this, "先填中转站地址");
            return;
        }
        new Thread(() -> {
            try {
                org.json.JSONArray arr = TaskHub.fetchAgents(this);
                final java.util.List<String> names = new java.util.ArrayList<>();
                final java.util.List<String> labels = new java.util.ArrayList<>();
                final java.util.List<String> roles = new java.util.ArrayList<>();
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        org.json.JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String n = o.optString("name", "");
                        String role = o.optString("role", "");
                        boolean online = o.optBoolean("online", false);
                        names.add(n);
                        roles.add(role + (online ? "" : " · 离线"));
                    }
                }
                runOnUiThread(() -> {
                    onDone.run();
                    if (names.isEmpty()) {
                        Notify.show(this, "中转站上还没有 agent");
                        return;
                    }
                    agentPanel.removeAllViews();
                    for (int i = 0; i < names.size(); i++) {
                        final String nm = names.get(i);
                        LinearLayout row = Ui.row(this);
                        row.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
                        row.setBackground(Ui.round(this, 10, 0x00000000));

                        TextView at = Ui.tv(this, "@" + nm, 13, 0xFFD6E4FF);
                        at.setTypeface(null, android.graphics.Typeface.BOLD);
                        row.addView(at);
                        TextView role = Ui.tv(this, roles.get(i), 11, Ui.DIM);
                        role.setPadding(Ui.dp(this, 8), 0, 0, 0);
                        row.addView(role, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        row.setOnClickListener(v -> {
                            input.setText("@" + nm + " ");
                            input.setSelection(input.getText().length());
                            hideAgentPanel();
                        });
                        agentPanel.addView(row);
                    }
                    if (agentPanel.getVisibility() != View.VISIBLE) {
                        agentPanel.setAlpha(0f);
                        agentPanel.setTranslationY(Ui.dp(this, 8));
                        agentPanel.setVisibility(View.VISIBLE);
                        agentPanel.animate().alpha(1f).translationY(0).setDuration(140).start();
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    onDone.run();
                    Notify.show(this, "拉取 agent 失败：" + e.getMessage());
                });
            }
        }, "agent-panel").start();
    }

    private void hideAgentPanel() {
        if (agentPanel == null || agentPanel.getVisibility() != View.VISIBLE) return;
        agentPanel.animate().alpha(0f).setDuration(100)
                .withEndAction(() -> agentPanel.setVisibility(View.GONE)).start();
    }

    // ---------------- 首页任务区（参考 GlassToDo：分组 + 子任务 + 进度） ----------------

    private final java.util.Set<String> collapsedGroups = new java.util.HashSet<>();
    /** 被手动折叠的主任务（默认展开，子任务层级直接可见） */
    private final java.util.Set<Long> collapsedTasks = new java.util.HashSet<>();
    private boolean doneExpanded = false;

    private View buildTodoSection() {
        LinearLayout box = Ui.col(this);
        box.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 4));

        final java.util.List<AgentDb.TodoRow> mains = AgentDb.get(this).mainTasks(100);
        java.util.List<AgentDb.TodoRow> active = new java.util.ArrayList<>();
        java.util.List<AgentDb.TodoRow> done = new java.util.ArrayList<>();
        for (AgentDb.TodoRow r : mains) {
            if ("done".equals(r.status)) done.add(r); else active.add(r);
        }

        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.tv(this, "任务", 12, 0xFFCDD4DE),
                Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(Ui.tv(this, active.size() + " 条待办", 10.5f, Ui.DIM));
        TextView plus = Ui.tv(this, "＋", 15, Ui.ACCENT);
        plus.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 4), 0);
        plus.setOnClickListener(v -> quickAddTask());
        head.addView(plus);
        box.addView(head);

        if (active.isEmpty() && done.isEmpty()) {
            TextView empty = Ui.tv(this, "说一句「明天下午三点提醒我…」就会出现在这里", 10.5f, Ui.FAINT);
            empty.setPadding(0, Ui.dp(this, 8), 0, 0);
            box.addView(empty);
            return box;
        }

        for (AgentDb.TodoRow r : active) box.addView(taskTree(r, 0));

        if (!done.isEmpty()) {
            boolean showDone = doneExpanded;
            TextView dh = Ui.tv(this, (showDone ? "▾ " : "▸ ") + "已完成 " + done.size(), 11, Ui.DIM);
            dh.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
            dh.setOnClickListener(v -> {
                doneExpanded = !showDone;
                switchTab(TAB_TODAY);
            });
            box.addView(dh);
            if (showDone) {
                for (AgentDb.TodoRow r : done) box.addView(taskTree(r, 0));
            }
        }
        return box;
    }

    /** 主任务 + 可展开的子任务（缩进树）。 */
    private View taskTree(final AgentDb.TodoRow r, int depth) {
        final AgentDb db = AgentDb.get(this);
        final java.util.List<AgentDb.TodoRow> kids = db.childrenOf(r.id);
        final boolean expanded = !collapsedTasks.contains(r.id);
        boolean isDone = "done".equals(r.status);

        LinearLayout wrap = Ui.col(this);
        wrap.setPadding(Ui.dp(this, depth * 18), depth > 0 ? Ui.dp(this, 4) : Ui.dp(this, 9),
                0, depth > 0 ? Ui.dp(this, 4) : Ui.dp(this, 9));

        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView box = Ui.tv(this, isDone ? "☑" : "☐", depth > 0 ? 13 : 16,
                isDone ? Ui.GREEN : Ui.MUTED);
        box.setPadding(0, 0, Ui.dp(this, 9), 0);
        box.setOnClickListener(v -> {
            if (depth == 0) {
                // 主任务：整体完成/恢复，子任务跟着一起走
                db.setTodoStatusDeep(r.id, isDone ? "open" : "done");
            } else {
                db.setTodoStatus(r.id, isDone ? "open" : "done");
            }
            taskRefresh.run();
        });
        row.addView(box);

        LinearLayout texts = Ui.col(this);
        TextView t = Ui.tv(this, "", depth > 0 ? 12 : 13, isDone ? Ui.FAINT : 0xFFD5DAE2);
        t.setText(RichText.of(TexText.prettify(r.text == null ? "" : r.text),
                isDone ? Ui.FAINT : 0xFFD5DAE2, this::openMathSheet));
        t.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        t.setHighlightColor(0x00000000);
        t.setMaxLines(2);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (isDone) t.setPaintFlags(t.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
        texts.addView(t);

        StringBuilder meta = new StringBuilder();
        if (!kids.isEmpty()) {
            int d = 0;
            for (AgentDb.TodoRow k : kids) if ("done".equals(k.status)) d++;
            meta.append(d).append("/").append(kids.size()).append(" 子任务");
        }
        if (!r.due.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(r.due.substring(5));
        }
        if (meta.length() > 0) {
            if (depth == 0) {
                TextView m = Ui.tv(this, meta.toString(), 10, Ui.DIM);
                m.setPadding(0, Ui.dp(this, 2), 0, 0);
                texts.addView(m);
            }
        }
        // 父任务带子任务时，加一条迷你进度条
        if (depth == 0 && !kids.isEmpty()) {
            int done = 0;
            for (AgentDb.TodoRow k : kids) if ("done".equals(k.status)) done++;
            float ratio = (float) done / kids.size();
            LinearLayout track = Ui.row(this);
            track.setBackground(Ui.round(this, 3, 0xFF232A35));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 5));
            tlp.setMargins(0, Ui.dp(this, 5), Ui.dp(this, 6), 0);
            if (ratio > 0) {
                View fill = new View(this);
                fill.setBackground(Ui.round(this, 3, 0xFF5FD08A));
                track.addView(fill, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, ratio)));
                track.addView(new View(this), new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(0.001f, 1 - ratio)));
            }
            texts.addView(track, tlp);
        }
        row.addView(texts, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!kids.isEmpty() && depth == 0) {
            TextView chev = Ui.tv(this, expanded ? "▾" : "›", 13, Ui.FAINT);
            chev.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 2), Ui.dp(this, 4));
            chev.setOnClickListener(v -> {
                if (expanded) collapsedTasks.add(r.id); else collapsedTasks.remove(r.id);
                taskRefresh.run();
            });
            row.addView(chev);
        }
        row.setOnClickListener(v -> {
            if (depth == 0) {
                taskDetail(r);
            } else {
                db.setTodoStatus(r.id, isDone ? "open" : "done");
                taskRefresh.run();
            }
        });
        row.setOnLongClickListener(v -> {
            confirm("删除任务？", r.text + (depth == 0 ? "（子任务会一起删除）" : ""), "删除", () -> {
                db.deleteTodo(r.id);
                syncTodosUp();
                taskRefresh.run();
            });
            return true;
        });
        wrap.addView(row);

        if (expanded && depth == 0) {
            for (AgentDb.TodoRow k : kids) wrap.addView(taskTree(k, 1));
        }
        return wrap;
    }

    /** 列内的一行：勾选框 + 标题 + 进度，点击打开任务详情。 */
    private View card(final AgentDb.TodoRow r, boolean first) {
        final AgentDb db = AgentDb.get(this);
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 9), 0, Ui.dp(this, 9));

        TextView box = Ui.tv(this, "done".equals(r.status) ? "☑" : "☐", 15,
                "done".equals(r.status) ? Ui.GREEN : Ui.MUTED);
        box.setPadding(0, 0, Ui.dp(this, 8), 0);
        box.setOnClickListener(v -> {
            db.setTodoStatus(r.id, "done".equals(r.status) ? "open" : "done");
            taskRefresh.run();
        });
        row.addView(box);

        LinearLayout texts = Ui.col(this);
        TextView t = Ui.tv(this, r.text, 11.5f, "done".equals(r.status) ? Ui.FAINT : 0xFFD5DAE2);
        t.setMaxLines(2);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if ("done".equals(r.status)) {
            t.setPaintFlags(t.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
        }
        texts.addView(t);

        java.util.List<AgentDb.TodoRow> kids = db.childrenOf(r.id);
        StringBuilder meta = new StringBuilder();
        if (!kids.isEmpty()) {
            int d = 0;
            for (AgentDb.TodoRow k : kids) if ("done".equals(k.status)) d++;
            meta.append(d).append("/").append(kids.size());
        }
        if (!r.due.isEmpty()) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(r.due.substring(5));
        }
        if (meta.length() > 0) {
            TextView m = Ui.tv(this, meta.toString(), 9.5f, Ui.DIM);
            m.setPadding(0, Ui.dp(this, 2), 0, 0);
            texts.addView(m);
        }
        row.addView(texts, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row.setOnClickListener(v -> taskDetail(r));

        LinearLayout wrap = Ui.col(this);
        if (!first) {
            View line = new View(this);
            line.setBackgroundColor(0xFF1D2430);
            wrap.addView(line, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        }
        wrap.addView(row);
        return wrap;
    }

    /** 深色输入弹窗，和 App 视觉一致（替代系统 AlertDialog）。 */
    private void inputDialog(String title, String hint, java.util.function.Consumer<String> onOk) {
        android.app.Dialog dlg = new android.app.Dialog(this);
        LinearLayout box = Ui.col(this);
        box.setBackground(Ui.round(this, 20, 0xFF1C212B, 0xFF303845));
        box.setPadding(Ui.dp(this, 18), Ui.dp(this, 16), Ui.dp(this, 18), Ui.dp(this, 12));

        TextView t = Ui.tv(this, title, 15, Ui.TEXT);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        box.addView(t);

        final EditText input = new EditText(this);
        input.setHint(hint);
        input.setTextSize(14);
        input.setTextColor(Ui.TEXT);
        input.setHintTextColor(Ui.FAINT);
        input.setBackground(null);
        input.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 10));
        box.addView(input);

        View underline = new View(this);
        underline.setBackgroundColor(0xFF2A313D);
        box.addView(underline, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout actions = Ui.row(this);
        actions.setPadding(0, Ui.dp(this, 12), 0, 0);
        TextView cancel = actionChip("取消", Ui.CARD2, 0xFF9AA3B2);
        cancel.setOnClickListener(v -> dlg.dismiss());
        actions.addView(cancel, chipLp(true));
        TextView ok = actionChip("添加", 0xFF24344C, 0xFFD6E4FF);
        ok.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            dlg.dismiss();
            if (!text.isEmpty()) onOk.accept(text);
        });
        actions.addView(ok, chipLp(true));
        box.addView(actions);

        dlg.setContentView(box);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            w.setLayout(Ui.dp(this, 320), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
        }
        dlg.show();
        input.requestFocus();
    }

    /** 首页快速新建任务（可写「明天 …」）。 */
    private void quickAddTask() {
        inputDialog("新建任务", "做什么？（可写「明天 10:00 …」）", text -> {
            String due = "", body = text;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^(今天|明天|后天)\\s*").matcher(text);
            if (m.find()) {
                long base = System.currentTimeMillis();
                if ("明天".equals(m.group(1))) base += 86400000L;
                if ("后天".equals(m.group(1))) base += 2 * 86400000L;
                due = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                        .format(new java.util.Date(base));
                body = text.substring(m.end()).trim();
                if (body.isEmpty()) body = text;
            }
            AgentDb.get(this).addTodo(body, "收件箱", due, 0, "open");
            switchTab(TAB_TODAY);
        });
    }
    /** 任务详情：底部面板，和笔记详情同一套视觉。 */
    /** 子任务列表底部的「＋ 添加子任务」：点开变成内联输入，不再弹二级窗口。 */
    private View addSubtaskRow(final AgentDb.TodoRow parent, final AgentDb db, final Runnable onChanged) {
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
                String text = in.getText().toString().trim();
                if (!text.isEmpty()) {
                    db.addTodo(text, parent.project, "", parent.id, "open");
                    db.setTodoStatus(parent.id, "open");
                }
                onChanged.run();
                switchTab(TAB_TODAY);
            };
            ok.setOnClickListener(v2 -> apply.run());
            in.setOnEditorActionListener((v2, actionId, ev) -> {
                apply.run();
                return true;
            });
        });
        return holder;
    }

    /** Mac 侧上下文简报（缓存在 prefs，按任务 id）。 */
    private String briefOf(long taskId) {
        return getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .getString("ctx_" + taskId, "");
    }

    /** 从上下文包里找出与任务最相关的一段（### 项目名）。 */
    private String[] bundleSectionParts(String bundle, String task) {
        String best = "";
        int bestScore = 0;
        String curName = null;
        StringBuilder cur = new StringBuilder();
        java.util.List<String[]> sections = new java.util.ArrayList<>();
        for (String line : bundle.split("\n")) {
            if (line.startsWith("### ")) {
                if (curName != null) sections.add(new String[]{curName, cur.toString()});
                curName = line.substring(4).trim();
                cur.setLength(0);
            } else if (curName != null) {
                cur.append(line).append("\n");
            }
        }
        if (curName != null) sections.add(new String[]{curName, cur.toString()});
        String t = task.toLowerCase();
        for (String[] sec : sections) {
            int score = 0;
            if (t.contains(sec[0].toLowerCase())) score += 5;
            for (String w : sec[0].split("[\\s/]+")) {
                if (w.length() >= 2 && t.contains(w.toLowerCase())) score += 3;
            }
            if (score > bestScore) {
                bestScore = score;
                best = sec[0] + "\n" + sec[1];
            }
        }
        if (bestScore == 0) return new String[]{"", ""};
        int nl = best.indexOf('\n');
        return new String[]{best.substring(0, nl), best.substring(nl + 1)};
    }

    private long lastTodoSync;
    private long lastBankSync;
    private final Runnable todoTicker = new Runnable() {
        @Override
        public void run() {
            lastTodoSync = System.currentTimeMillis();
            syncTodos();
            ui.postDelayed(this, 120_000L);
        }
    };

    /** 本地 todo 变了就上传快照（Mac 的 todos.md 随之更新）。 */
    private void syncTodosUp() {
        if (!TaskHub.configured(this)) return;
        lastTodoSync = 0;      // 强制下一次同步
        syncTodos();
    }

    private LinearLayout clipBar;
    private TextView clipLabel;
    private String clipPending = "";
    private boolean clipBarDismissed;

    /** 底部悬浮的「剪贴板里有链接」提示条。 */
    private void buildClipBar() {
        clipBar = Ui.row(this);
        clipBar.setGravity(Gravity.CENTER_VERTICAL);
        clipBar.setBackground(Ui.round(this, 14, 0xFF1B2A3C, 0xFF2F4A6B));
        clipBar.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        clipBar.setVisibility(View.GONE);

        clipLabel = Ui.tv(this, "", 11.5f, 0xFFCFE0FF);
        clipLabel.setMaxLines(2);
        clipLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        clipBar.addView(clipLabel, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView go = Ui.tv(this, "归档", 11.5f, 0xFF0B0D10);
        go.setGravity(Gravity.CENTER);
        go.setBackground(Ui.round(this, 9, Ui.ACCENT));
        go.setPadding(Ui.dp(this, 12), Ui.dp(this, 5), Ui.dp(this, 12), Ui.dp(this, 5));
        clipBar.addView(go);

        TextView no = Ui.tv(this, "×", 14, Ui.DIM);
        no.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 4), 0);
        clipBar.addView(no);
        no.setOnClickListener(v -> {
            clipBarDismissed = true;
            clipBar.setVisibility(View.GONE);
        });

        go.setOnClickListener(v -> {
            clipBar.setVisibility(View.GONE);
            if (clipPending.isEmpty()) return;
            markClipSeen(clipFingerprint(clipPending));
            Notify.show(this, "正在抓取剪贴板里的链接…");
            ShareIngest.ingest(this, clipPending, (noteId, summary, err) -> {
                if (err != null) {
                    Notify.show(this, "失败：" + err);
                    return;
                }
                Notify.show(this, "已归档");
                switchTab(TAB_TODAY);
                if (noteId != null) showNoteDetail(noteId);
            });
        });

        // 放到最外层，浮在输入条上方
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        lp.setMargins(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 96));
        ((ViewGroup) findViewById(android.R.id.content)).addView(clipBar, lp);


    }
    /**
     * 剪贴板内容指纹：先把链接归一化成平台内的稳定 ID，再 hash。
     * 小红书短链每次分享的 token 不同，YouTube 带 ?si= 追踪参数，都要归一。
     */
    private String clipFingerprint(String text) {
        try {
            String key = normalizeUrl(text);
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(key.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(text.hashCode());
        }
    }

    /** 提取链接并归一化成稳定标识（同一内容多次分享得到同一个 key）。 */
    private String normalizeUrl(String text) {
        String t = text == null ? "" : text.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("https?://\\S+").matcher(t);
        if (!m.find()) {
            return t.substring(0, Math.min(80, t.length()));
        }
        String url = m.group();
        try {
            // 小红书：/explore/<id> 或 /discovery/item/<id>
            java.util.regex.Matcher x = java.util.regex.Pattern
                    .compile("/(?:explore|discovery/item)/([0-9a-f]{12,})").matcher(url);
            if (x.find()) return "xhs:" + x.group(1);
            // YouTube：v=<id> 或 youtu.be/<id>
            java.util.regex.Matcher y = java.util.regex.Pattern
                    .compile("[?&]v=([\\w-]{6,})").matcher(url);
            if (y.find()) return "yt:" + y.group(1);
            java.util.regex.Matcher y2 = java.util.regex.Pattern
                    .compile("youtu\\.be/([\\w-]{6,})").matcher(url);
            if (y2.find()) return "yt:" + y2.group(1);
            // Twitter/X：/status/<id>
            java.util.regex.Matcher tw = java.util.regex.Pattern
                    .compile("(?:twitter|x)\\.com/[^/]+/status/(\\d+)").matcher(url);
            if (tw.find()) return "tw:" + tw.group(1);
            // 抖音：/video/<id>
            java.util.regex.Matcher dy = java.util.regex.Pattern
                    .compile("douyin\\.com/(?:share/)?video/(\\d+)").matcher(url);
            if (dy.find()) return "dy:" + dy.group(1);
            // 微信：保留 __biz/mid/idx/sn 这几个关键参数
            if (url.contains("mp.weixin.qq.com")) {
                StringBuilder sb = new StringBuilder("wx:");
                for (String p : new String[]{"__biz", "mid", "idx", "sn"}) {
                    java.util.regex.Matcher pm = java.util.regex.Pattern
                            .compile("[?&]" + p + "=([^&]+)").matcher(url);
                    if (pm.find()) sb.append(p).append("=").append(pm.group(1)).append("&");
                }
                if (sb.length() > 3) return sb.toString();
            }
            // 其它：去掉追踪参数
            int q = url.indexOf('?');
            return q > 0 ? url.substring(0, q) : url;
        } catch (Exception e) {
            return url;
        }
    }

    /** 这个链接是否已经作为某条动态归档过。 */
    private boolean urlAlreadyArchived(String text) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("https?://\\S+").matcher(text);
            if (!m.find()) return false;
            String url = m.group();
            String key = normalizeUrl(text);
            String id = key.contains(":") ? key.substring(key.indexOf(':') + 1) : url;
            try (android.database.Cursor c = AgentDb.get(this).getReadableDatabase().rawQuery(
                    "SELECT text FROM notes ORDER BY created DESC LIMIT 60", null)) {
                while (c.moveToNext()) {
                    String body = c.getString(0);
                    if (body == null) continue;
                    if (body.contains(url) || body.contains(id)) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 记住某段内容已经处理过（最多保留 60 条）。 */
    private void markClipSeen(String fp) {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("audio_agent_options", MODE_PRIVATE);
            String cur = sp.getString("clip_seen", "");
            if (cur.contains(fp)) return;
            String next = cur + fp + ",";
            String[] parts = next.split(",");
            if (parts.length > 60) {
                StringBuilder sb = new StringBuilder();
                for (int i = parts.length - 60; i < parts.length; i++) sb.append(parts[i]).append(",");
                next = sb.toString();
            }
            sp.edit().putString("clip_seen", next).apply();
        } catch (Exception ignored) {
        }
    }

    /** 回前台时看一眼剪贴板，有支持的链接就提示。 */
    private void maybeOfferClipboard() {
        if (clipBar == null) return;
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return;
            android.content.ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence t = clip.getItemAt(0).coerceToText(this);
            if (t == null) return;
            String text = t.toString().trim();
            EventLogger.get(this).log("CLIP", "自动检测剪贴板，长度=" + text.length());
            if (text.length() < 10 || text.length() > 2000) return;
            boolean interesting = text.contains("xhslink") || text.contains("xiaohongshu")
                    || text.contains("mp.weixin.qq.com") || text.contains("douyin")
                    || text.contains("bilibili.com") || text.contains("b23.tv")
                    || text.contains("x.com/") || text.contains("twitter.com/");
            if (!interesting) {
                EventLogger.get(this).log("CLIP", "内容不是支持的链接");
                clipBar.setVisibility(View.GONE);
                return;
            }
            android.content.SharedPreferences sp2 = getSharedPreferences("audio_agent_options", MODE_PRIVATE);
            String fp = clipFingerprint(text);
            boolean archived = urlAlreadyArchived(text);
            boolean seen = sp2.getString("clip_seen", "").contains(fp);
            EventLogger.get(this).log("CLIP", "候选链接 archived=" + archived
                    + " seen=" + seen + " fp=" + fp);
            // 提示过一次（归档或忽略都算）就不再打扰
            if (archived || seen) {
                // 这段内容已经归档过，静默跳过（并补记指纹）
                markClipSeen(fp);
                return;
            }
            clipPending = text;
            String host = text.contains("xhslink") || text.contains("xiaohongshu") ? "小红书"
                    : text.contains("mp.weixin") ? "公众号"
                    : (text.contains("bilibili.com") || text.contains("b23.tv")) ? "B站"
                    : (text.contains("x.com/") || text.contains("twitter.com/")) ? "X" : "抖音";
            clipLabel.setText("剪贴板里的" + host + "链接，要归档吗？");
            clipBar.setVisibility(View.VISIBLE);
            // 只在真正归档成功后标记；这里先记进「已提示」，避免反复弹
            markClipSeen(fp);
        } catch (Exception ignored) {
        }
    }

    /** todo 双向同步：先拉 Mac 新增，再上传本机快照。 */
    private long lastBookmarkSync;

    /** 收藏：先推手机端快照，再拉 Mac 端权威文档合并。 */
    private void syncBookmarks() {
        if (!TaskHub.configured(this)) return;
        new Thread(() -> {
            try {
                TaskHub.pushBookmarksMine(this, AgentDb.get(this).bookmarksSnapshot());
            } catch (Exception ignored) {
            }
            try {
                org.json.JSONObject o = TaskHub.fetchBookmarks(this);
                String text = o.optString("text", "");
                if (text.isEmpty()) return;
                org.json.JSONArray arr = new org.json.JSONObject(text).optJSONArray("bookmarks");
                int n = AgentDb.get(this).applyBookmarksDoc(arr);
                if (n > 0) runOnUiThread(() -> {
                    if (tab == TAB_VIEWS) switchTab(TAB_VIEWS);
                });
            } catch (Exception ignored) {
            }
        }, "bm-sync").start();
    }

    /** 拉 Mac 端题库（跨 session 加题/改题/删题都走这条路）。 */
    private void syncProblemsBank() {
        if (!TaskHub.configured(this)) return;
        new Thread(() -> {
            try {
                org.json.JSONObject o = TaskHub.fetchProblems(this);
                int n = AgentDb.get(this).syncBank(o.optString("text", ""), o.optLong("ts", 0));
                if (n > 0) runOnUiThread(() -> {
                    if (tab == TAB_TODAY) switchTab(TAB_TODAY);
                });
            } catch (Exception ignored) {
            }
        }, "bank-sync").start();
    }

    private void syncTodos() {
        if (!TaskHub.configured(this)) return;
        new Thread(() -> {
            android.content.SharedPreferences sp = getSharedPreferences("audio_agent_options", MODE_PRIVATE);
            boolean changed = false;
            // 1) 推本机变更
            try {
                long since = sp.getLong("todos_pushed_ts", 0);
                org.json.JSONArray ops = AgentDb.get(this).dirtyOps(since);
                if (ops.length() > 0) {
                    long now = System.currentTimeMillis();
                    TaskHub.pushTodoOps(this, ops);
                    sp.edit().putLong("todos_pushed_ts", now - 2000).apply();
                }
            } catch (Exception ignored) {
            }
            // 2) 拉合并结果
            try {
                org.json.JSONObject doc = TaskHub.fetchTodoDoc(this, sp.getString("todos_doc_hash", ""));
                if (doc.optBoolean("changed", true)) {
                    String text = doc.optString("text", "");
                    if (!text.isEmpty()) {
                        int n = AgentDb.get(this).applyRemoteDoc(new org.json.JSONArray(text));
                        sp.edit().putString("todos_doc_hash", doc.optString("hash", "")).apply();
                        changed = n > 0;
                    }
                }
            } catch (Exception ignored) {
            }
            sp.edit().putLong("todos_last_sync", System.currentTimeMillis()).apply();
            final boolean c2 = changed;
            if (c2) runOnUiThread(() -> switchTab(TAB_TODAY));
        }, "todos-sync").start();
    }

    /** 刷新 Personal Agent 上下文包（应用启动时调用，30 分钟一次）。 */
    private void refreshBundle() {
        android.content.SharedPreferences sp = getSharedPreferences("audio_agent_options", MODE_PRIVATE);
        long last = sp.getLong("ctx_bundle_ts", 0);
        if (System.currentTimeMillis() - last < 30 * 60_000L) return;
        if (!TaskHub.configured(this)) return;
        new Thread(() -> {
            try {
                String localHash = sp.getString("ctx_bundle_hash", "");
                org.json.JSONObject o = TaskHub.fetchBundle(this, localHash);
                sp.edit().putLong("ctx_bundle_ts", System.currentTimeMillis()).apply();
                if (!o.optBoolean("changed", true)) return;   // 没变化，不下载
                String text = o.optString("text", "");
                if (!text.isEmpty()) {
                    sp.edit().putString("ctx_bundle", text)
                            .putString("ctx_bundle_hash", o.optString("hash", "")).apply();
                }
            } catch (Exception ignored) {
            }
        }, "bundle").start();
    }
    /** 任务的子任务拼成文本，喂给模型。 */
    private String taskStructureOf(long taskId) {
        StringBuilder sb = new StringBuilder();
        for (AgentDb.TodoRow k : AgentDb.get(this).childrenOf(taskId)) {
            sb.append("- [").append("done".equals(k.status) ? "x" : " ").append("] ")
                    .append(k.text).append("\n");
        }
        return sb.length() == 0 ? "（无）" : sb.toString();
    }

    /** 任务详情：与 LeetCode / LLM 卡片共用同一套全屏模板（顶部固定栏 + 工具栏，主对话独占 sheet.body）。 */
    private void taskDetail(final AgentDb.TodoRow r) {
        final AgentDb db = AgentDb.get(this);
        final UiSheet sheet = UiSheet.create(this);
        sheet.fullscreen();
        sheet.header.setVisibility(View.VISIBLE);

        // 1) 顶部标题 + 精简副标题
        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.tv(this, "\u2039", 22, Ui.ACCENT);
        back.setPadding(0, 0, Ui.dp(this, 10), 0);
        back.setOnClickListener(v -> sheet.dialog.dismiss());
        head.addView(back);
        LinearLayout titleBox = Ui.col(this);
        TextView title = Ui.tv(this, r.text, 16.5f, Ui.TEXT);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleBox.addView(title);

        StringBuilder sub = new StringBuilder();
        if (!r.project.isEmpty()) sub.append(r.project);
        if (!r.due.isEmpty()) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append("截止 ").append(r.due);
        }
        String bundle = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .getString("ctx_bundle", "");
        if (!bundle.isEmpty()) {
            String[] parts = bundleSectionParts(bundle, r.text);
            if (sub.length() > 0) sub.append(" · ");
            sub.append("已同步").append(parts[0].isEmpty() ? "" : "（" + parts[0] + "）");
        }
        TextView subTv = Ui.tv(this, sub.length() == 0 ? "待办" : sub.toString(), 11.5f, Ui.DIM);
        subTv.setSingleLine(true);
        subTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        subTv.setPadding(0, Ui.dp(this, 2), 0, 0);
        titleBox.addView(subTv);
        head.addView(titleBox, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sheet.header.addView(head, Ui.matchWrap());

        // 2) 统一工具栏（原文导读 / 子任务半屏抽屉 / 题面 / 打开原文）
        final AgentDb.ProblemRow prob = r.problemId > 0 ? db.problemById(r.problemId) : null;
        AgentDb.TodoItem guideItem = null;
        AgentDb.TodoItem linkItem = null;
        for (AgentDb.TodoItem it : db.todoItems(r.id)) {
            if (guideItem == null && "note".equals(it.kind) && "电脑端导读".equals(it.title)) {
                guideItem = it;
            } else if (linkItem == null && "link".equals(it.kind) && it.url != null && !it.url.isEmpty()) {
                linkItem = it;
            }
        }
        final LinearLayout toolBar = Ui.row(this);
        toolBar.setGravity(Gravity.CENTER_VERTICAL);
        toolBar.setPadding(0, Ui.dp(this, 10), 0, 0);

        final Runnable[] refreshToolBar = new Runnable[1];
        final AgentDb.TodoItem finalGuide = guideItem;
        final AgentDb.TodoItem finalLink = linkItem;
        refreshToolBar[0] = () -> {
            toolBar.removeAllViews();
            if (finalGuide != null) {
                toolBar.addView(detailToolBtn("原文导读", Ui.SYN_STR, v -> openTodoNoteSheet(finalGuide)));
            }
            java.util.List<AgentDb.TodoRow> kids = db.childrenOf(r.id);
            int doneN = 0;
            for (AgentDb.TodoRow k : kids) if ("done".equals(k.status)) doneN++;
            String subLabel = kids.isEmpty() ? "子任务" : "子任务 " + doneN + "/" + kids.size();
            toolBar.addView(detailToolBtn(subLabel, Ui.ACCENT,
                    v -> openSubtasksDrawer(r, () -> {
                        refreshToolBar[0].run();
                        reloadTodoCard();
                    })));
            if (prob != null) {
                toolBar.addView(detailToolBtn("查看题面", masteryColor(prob.mastery),
                        v -> openStatementSheet(shortTitle(prob), prob.statement)));
            }
            if (finalLink != null) {
                toolBar.addView(detailToolBtn("原文", 0, v -> openTodoItem(finalLink)));
            }
        };
        refreshToolBar[0].run();
        android.widget.HorizontalScrollView toolScroll = new android.widget.HorizontalScrollView(this);
        toolScroll.setHorizontalScrollBarEnabled(false);
        toolScroll.addView(toolBar);
        sheet.header.addView(toolScroll, Ui.matchWrap());
        sheet.header.addView(detailDivider());

        // 3) 主对话区 100% 独占 sheet.body（不再使用固定高度的 sheet.footer，彻底消除遮挡）
        final String chatKey = prob != null ? "problem_" + prob.id : "task_" + r.id;
        AgentDb.get(this).dedupeMessages(chatKey);
        final LinearLayout msgsBox = Ui.col(this);
        LinearLayout.LayoutParams mlp = Ui.matchWrap();
        mlp.setMargins(0, Ui.dp(this, 2), 0, Ui.dp(this, 8));
        sheet.body.addView(msgsBox, mlp);

        final boolean[] busy = {false};
        final String[] busyLabel = {"思考中"};
        final java.util.Set<String> selectedOpt = new java.util.HashSet<>();
        final java.util.function.BiConsumer<String, Boolean>[] askRef =
                new java.util.function.BiConsumer[1];

        final Runnable renderMsgs = new Runnable() {
            @Override
            public void run() {
                msgsBox.removeAllViews();
                java.util.List<String[]> all = AgentDb.get(HomeActivity.this).messagesFor(chatKey);
                java.util.List<java.util.Map<String, Object>> hist = prob != null
                        ? loadOptionHistory(chatKey) : new java.util.ArrayList<>();
                int hi = 0;
                int[] legacyMap = legacyAnchors(hist, all);
                for (int i = 0; i < all.size(); i++) {
                    while (hi < hist.size() && anchorOf(hist.get(hi), legacyMap, hi) == i) {
                        @SuppressWarnings("unchecked")
                        java.util.List<String> batch = (java.util.List<String>) hist.get(hi).get("opts");
                        for (String o : batch)
                            msgsBox.addView(socraticOptionRow(o, false, true, null));
                        hi++;
                    }
                    String[] m = all.get(i);
                    msgsBox.addView(chatBubbleRow("user".equals(m[0]), m[1]));
                }
                if (busy[0]) {
                    LinearLayout wait = Ui.row(HomeActivity.this);
                    wait.setGravity(Gravity.START);
                    LinearLayout b = Ui.thinking(HomeActivity.this, busyLabel[0]);
                    LinearLayout.LayoutParams wlp = Ui.matchWrap();
                    wlp.setMargins(0, Ui.dp(HomeActivity.this, 4), Ui.dp(HomeActivity.this, 40), 0);
                    wait.addView(b, wlp);
                    msgsBox.addView(wait);
                }
                for (; hi < hist.size(); hi++) {
                    @SuppressWarnings("unchecked")
                    java.util.List<String> batch = (java.util.List<String>) hist.get(hi).get("opts");
                    for (String o : batch)
                        msgsBox.addView(socraticOptionRow(o, false, true, null));
                }
                if (prob != null) {
                    for (final String opt : loadSocraticOptions(chatKey)) {
                        msgsBox.addView(socraticOptionRow(opt, selectedOpt.contains(opt), false, v -> {
                            selectedOpt.add(opt);
                            if (askRef[0] != null) askRef[0].accept(opt, false);
                        }));
                    }
                }
                if (all.isEmpty() && !busy[0]) {
                    TextView tip = Ui.tv(HomeActivity.this,
                            finalGuide != null
                                    ? "可以先点上方「原文导读」了解脉络，或直接在下面提问。"
                                    : "直接发文字、语音或图片，开始推进这条待办。",
                            12.5f, Ui.DIM);
                    tip.setPadding(Ui.dp(HomeActivity.this, 4), Ui.dp(HomeActivity.this, 16),
                            Ui.dp(HomeActivity.this, 4), 0);
                    msgsBox.addView(tip);
                }
                sheet.scrollToBottom();
            }
        };
        if (prob != null && AgentDb.get(this).messagesFor(chatKey).isEmpty()) {
            // 点进详情的第一眼就该有东西：先场景，再第一个问题
            String opening = prob.opening == null ? "" : prob.opening.trim();
            AgentDb.get(this).addMessage(chatKey, "agent", opening.isEmpty()
                    ? "开始：「" + shortTitle(prob) + "」· 掌握 " + masteryLabel(prob.mastery)
                    + "。先说你的思路，我逐步问你。" : opening);
        }
        renderMsgs.run();

        // saved=true：录音路径，队列已经写过库；false：打字路径，这里补写
        final java.util.function.BiConsumer<String, Boolean> askSocratic = (text, saved) -> {
            if (!saved) AgentDb.get(HomeActivity.this).addMessage(chatKey, "user", text);
            busy[0] = true;
            busyLabel[0] = "思考中";
            renderMsgs.run();
            new Thread(() -> {
                    if (prob != null) {
                        // 挂题的待办：按题目判分（同看板里的题库会话，掌握度共用）
                        try {
                            LlmClient.tagFeature = "socratic";
                            LlmClient.tagProject = "llm".equals(prob.track) ? "大语言模型" : "LeetCode";
                            String out = LlmClient.chatJson(LlmConfig.baseUrl(HomeActivity.this),
                                    LlmConfig.apiKey(HomeActivity.this), LlmConfig.model(HomeActivity.this),
                                    socraticSystem(), socraticUser(prob, chatKey));
                            org.json.JSONObject res = parseSocratic(out);
                            String reply = res.optString("reply", "（没收到回复）");
                            int mastery = res.optInt("mastery", prob.mastery);
                            boolean passed = res.optBoolean("passed", false) || mastery >= 4;
                            org.json.JSONArray skillsArr = res.optJSONArray("skills");
                            if (skillsArr != null && skillsArr.length() > 0) {
                                db.setProblemSkills(prob.id, skillsArr.toString());
                            }
                            AgentDb.get(HomeActivity.this).addMessage(chatKey, "agent", reply);
                            saveSocraticOptions(chatKey, passed ? null : res.optJSONArray("options"));
                            if (passed) {
                                boolean firstPass = prob.mastery < 4;
                                db.setProblemMastery(prob.id, Math.max(mastery, 4));
                                db.setTodoStatusDeep(r.id, "done");
                                syncTodosUp();
                                if (firstPass) {
                                    AgentDb.get(HomeActivity.this).addMessage(chatKey, "sys",
                                            "✅ 已掌握（" + Math.max(mastery, 4) + "/5）· 这条待办已勾掉");
                                    pushInterviewNow();
                                }
                            }
                            runOnUiThread(() -> {
                                busy[0] = false;
                                renderMsgs.run();
                            });
                        } catch (Exception e) {
                            runOnUiThread(() -> {
                                busy[0] = false;
                                renderMsgs.run();
                                Notify.show(HomeActivity.this, "评估失败：" + e.getMessage());
                            });
                        }
                        return;
                    }
                    LlmClient.tagFeature = "socratic";
                    LlmClient.tagProject = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                            .getString("ctxmeta_" + r.id, "").replace("匹配 ", "").trim();
                    String sys = "你是用户的私人学习管家（Minder）。"
                            + "规则：1) 如果用户在问具体概念、公式或要求直接给答案，必须先直接、清晰、准确地回答（公式一律用 $...$ 包裹，如 $y = \\sigma(Wx + b)$），禁止绕圈子反问；"
                            + "2) 若问题脱离当前任务本身（比如单独问基础概念），直接按独立问题回答即可，不要强行硬扯回任务；"
                            + "3) 在直接回答完后，仅在有助于推进任务时附带最多 1 句简短追问。";
                    String bundleNow = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                            .getString("ctx_bundle", "");
                    String[] parts = bundleSectionParts(bundleNow, r.text);
                    String brief = parts[1].isEmpty() ? briefOf(r.id) : parts[0] + "\n" + parts[1];
                    String prof = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                            .getString("ctx_profile", "");
                    StringBuilder guideCtx = new StringBuilder();
                    for (AgentDb.TodoItem it : db.todoItems(r.id)) {
                        if ("note".equals(it.kind) && it.body != null && !it.body.isEmpty()) {
                            String b = it.body.length() > 1200 ? it.body.substring(0, 1200) + "…" : it.body;
                            guideCtx.append(b).append("\n");
                            break;
                        }
                    }
                    java.util.List<String[]> msgs = AgentDb.get(HomeActivity.this).messagesFor(chatKey);
                    int histStart = Math.max(0, msgs.size() - 16);
                    StringBuilder histBuf = new StringBuilder();
                    for (int i = histStart; i < msgs.size(); i++) {
                        String[] mm = msgs.get(i);
                        histBuf.append("user".equals(mm[0]) ? "我：" : "管家：").append(mm[1]).append("\n");
                    }
                    String user = "当前待办：" + r.text
                            + "\n\n子任务：\n" + taskStructureOf(r.id)
                            + (guideCtx.length() == 0 ? "" : "\n\n已有导读摘要：\n" + guideCtx)
                            + (prof.isEmpty() ? "" : "\n\n用户档案：\n" + prof)
                            + (brief.isEmpty() ? "" : "\n\nMac 侧上下文简报：\n" + brief)
                            + "\n\n最近对话历史（含我刚发的那句）：\n" + histBuf;
                    try {
                        String out = LlmClient.chat(LlmConfig.baseUrl(HomeActivity.this),
                                LlmConfig.apiKey(HomeActivity.this), LlmConfig.model(HomeActivity.this),
                                sys, user, 800, 60000, false);
                        AgentDb.get(HomeActivity.this).addMessage(chatKey, "agent", out);
                        runOnUiThread(() -> {
                            busy[0] = false;
                            renderMsgs.run();
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> {
                            busy[0] = false;
                            AgentDb.get(HomeActivity.this).addMessage(chatKey, "sys",
                                    "（请求失败：" + e.getMessage() + "，再发一次）");
                            renderMsgs.run();
                            Notify.show(HomeActivity.this, "失败：" + e.getMessage());
                        });
                    }
            }).start();
        };

        askRef[0] = askSocratic;

        // 对话里录的音，转录完直接进对话（不是动态）
        final android.content.BroadcastReceiver chatRx = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context c, Intent i) {
                if (i == null || !chatKey.equals(i.getStringExtra("key"))) return;
                String t = i.getStringExtra("text");
                busy[0] = false;
                if (t != null && !t.trim().isEmpty()) {
                    askSocratic.accept(t.trim(), true);
                }
            }
        };
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(chatRx, new android.content.IntentFilter("com.example.helloworld.CHAT_TRANSCRIPT"),
                    android.content.Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(chatRx, new android.content.IntentFilter("com.example.helloworld.CHAT_TRANSCRIPT"));
        }
        sheet.dialog.setOnDismissListener(d -> {
            try {
                unregisterReceiver(chatRx);
            } catch (Exception ignored) {
            }
            reloadTodoCard();
            rebuildDynamicStack();
        });

        final Composer chatComposer = new Composer(this, "长按与苏格拉底进行对话", new Composer.Host() {
            @Override
            public void onSubmit(String text) {
                askSocratic.accept(text, false);
            }

            @Override
            public void onSubmitImage(String text, Uri imageUri) {
                Notify.show(HomeActivity.this, "正在识别图片…");
                new Thread(() -> {
                    try {
                        String dataUrl = LlmClient.encodeImageDataUrl(HomeActivity.this, imageUri);
                        String ocr = LlmClient.chatVision(
                                LlmConfig.baseUrl(HomeActivity.this),
                                LlmConfig.apiKey(HomeActivity.this),
                                LlmConfig.model(HomeActivity.this),
                                "请提取图片中的文字、公式或解题步骤，用简洁文本输出。",
                                text == null || text.isEmpty() ? "请识别图片内容" : text, dataUrl);
                        String combined = (text == null || text.isEmpty() ? "" : text + "\n") + "[图片识别]\n" + ocr;
                        runOnUiThread(() -> askSocratic.accept(combined, false));
                    } catch (Exception e) {
                        runOnUiThread(() -> Notify.show(HomeActivity.this, "图片识别失败：" + e.getMessage()));
                    }
                }, "socratic-img").start();
            }

            @Override
            public void onRecordStart() {
                getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                        .edit().putString("chat_capture_key", chatKey).apply();
                startServiceSafely(new Intent(HomeActivity.this, AudioService.class)
                        .setAction(AudioService.ACTION_START_RECORDING));
            }

            @Override
            public void onRecordStop(boolean send) {
                if (!send) {
                    getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                            .edit().remove("chat_capture_key").apply();
                } else {
                    busy[0] = true;
                    busyLabel[0] = "转录中";
                    renderMsgs.run();
                }
                startServiceSafely(new Intent(HomeActivity.this, AudioService.class)
                        .setAction(send ? AudioService.ACTION_STOP_RECORDING : AudioService.ACTION_DISCARD));
            }
        });
        LinearLayout.LayoutParams clp = Ui.matchWrap();
        clp.setMargins(0, Ui.dp(this, 8), 0, 0);
        sheet.footer.setVisibility(View.VISIBLE);
        sheet.footer.addView(chatComposer.bar, clp);
        sheet.actions.setVisibility(View.GONE);
        // 录音浮层要挂在 Dialog 窗口上，否则会被弹窗挡住
        sheet.dialog.setOnShowListener(d -> {
            chatComposer.setOverlayHost((ViewGroup) sheet.dialog.getWindow().getDecorView());
            sheet.scrollToBottom();
        });
        // 正在打字时，点外面先收键盘，面板不关
        sheet.setTypingGuard(chatComposer::isTyping, chatComposer::blur);
        // 上拉 → 进入独立的对话页（不拉伸弹窗）
        sheet.setOnPullUp(() -> {
            // 弹窗先留在底下，让新页面从它的顶边升起来，动画结束再收起
            startActivity(new Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_TASK_ID, r.id));
            overridePendingTransition(R.anim.up_in, R.anim.none);
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> {
                        try {
                            sheet.dialog.dismiss();
                        } catch (Exception ignored) {
                        }
                    }, 400);
        });

        sheet.show();
    }

    private final java.util.Set<Long> splitting = new java.util.HashSet<>();
    private void addSubtask(final AgentDb.TodoRow r) {
        inputDialog("添加子任务", "这一步要做什么？", s2 -> {
            AgentDb.get(this).addTodo(s2, r.project, "", r.id, "open");
            collapsedTasks.remove(r.id);
            switchTab(TAB_TODAY);
        });
    }

    // ---------------- 动作 ----------------

    private void openView(String id) {
        startActivity(new Intent(this, ViewHostActivity.class)
                .putExtra(ViewHostActivity.EXTRA_VIEW, id));
    }

    private void openChat(String request) {
        Intent i = new Intent(this, ChatActivity.class);
        if (request != null && !request.isEmpty()) i.putExtra(ChatActivity.EXTRA_REQUEST, request);
        startActivity(i);
    }

    private void toggleListening() {
        Intent i = new Intent(this, AudioService.class);
        i.setAction(listening ? AudioService.ACTION_STOP_LISTENING : AudioService.ACTION_START_LISTENING);
        if (!listening) attachOptions(i);
        startServiceSafely(i);
    }

    private void toggleRecording() {
        startServiceSafely(new Intent(this, AudioService.class).setAction(AudioService.ACTION_TOGGLE));
    }

    private void attachOptions(Intent i) {
        i.putExtra(AudioService.EXTRA_USE_SCO_MIC, false);
        i.putExtra(AudioService.EXTRA_AUTO_STOP_MS, 600_000L);
        i.putExtra(AudioService.EXTRA_SILENCE_STOP_MS, 0L);
    }

    private void startServiceSafely(Intent i) {
        try {
            startService(i);
        } catch (IllegalStateException e) {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else throw e;
        }
    }

    /** 首页自己也会把服务拉起来（用户不用先去设置里点"启动监听"）。 */
    private void autoStartServiceIfNeeded() {
        startServiceSafely(new Intent(this, AudioService.class)
                .setAction(AudioService.ACTION_QUERY_STATUS));
        maybeOfferClipboard();
        // 回到前台时同步一次 todo（Mac 端新增的能看到）
        if (System.currentTimeMillis() - lastTodoSync > 60_000L) {
            lastTodoSync = System.currentTimeMillis();
            syncTodos();
        }
        // 题库：回到前台顺手拉一次（Mac 端新加的题立刻可见）
        if (System.currentTimeMillis() - lastBankSync > 60_000L) {
            lastBankSync = System.currentTimeMillis();
            syncProblemsBank();
        }
        // 停留在前台时也每 2 分钟同步一次，Mac 的改动不用等重开 App
        ui.postDelayed(todoTicker, 120_000L);
    }

    private int countViews() {
        return ViewStore.list(this).size();
    }

    private int todayNotes() {
        int n = 0;
        long from = startOfToday();
        try {
            for (JSONObject o : AgentDb.get(this).recentNotesJson(200)) {
                if (o.optLong("created") >= from) n++;
            }
        } catch (Exception ignored) {
        }
        return n;
    }

    private int todayViews() {
        int n = 0;
        long from = startOfToday();
        for (String id : ViewStore.list(this)) {
            if (ViewStore.created(this, id) >= from) n++;
        }
        return n;
    }

    private static long startOfToday() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    // ---------------- 权限 / 生命周期 ----------------

    private void requestNeededPermissions() {
        String[] all = {Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT};
        List<String> need = new ArrayList<>();
        for (String p : all) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) ui.postDelayed(this::maybeOfferClipboard, 500);
    }

    @Override
    protected void onResume() {
        new Thread(() -> {
            java.util.List<String> got = StrategyCheck.runAll(this);
            if (!got.isEmpty()) {
                Notifier.invest(this, got.get(0));
                runOnUiThread(() -> {
                    Notify.show(this, "有 " + got.size() + " 条新的盯盘提醒");
                    if (tab == TAB_VIEWS) switchTab(TAB_VIEWS);
                });
            }
        }, "strategy-check").start();
        super.onResume();
        IntentFilter filter = new IntentFilter(AudioService.ACTION_STATUS);
        filter.addAction(TranscriptQueue.ACTION_ASR_STATUS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, filter);
        }
        // 从详情/对话返回时刷新一次
        if (tab == TAB_TODAY || tab == TAB_VIEWS) switchTab(tab);
        else updateSub();
        startServiceSafely(new Intent(this, AudioService.class)
                .setAction(AudioService.ACTION_QUERY_STATUS));
        maybeOfferClipboard();
        // 回到前台时同步一次 todo（Mac 端新增的能看到）
        if (System.currentTimeMillis() - lastTodoSync > 60_000L) {
            lastTodoSync = System.currentTimeMillis();
            syncTodos();
        }
        // 停留在前台时也每 2 分钟同步一次，Mac 的改动不用等重开 App
        ui.postDelayed(todoTicker, 120_000L);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(todoTicker);
        try {
            unregisterReceiver(receiver);
        } catch (Exception ignored) {
        }
        super.onPause();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (Composer.handleActivityResult(requestCode, resultCode, data)) return;
        if (requestCode == REQ_TODO_FILE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {
                }
                String name = "", mime = getContentResolver().getType(uri);
                try (android.database.Cursor c = getContentResolver()
                        .query(uri, null, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        int ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                        if (ni >= 0) name = c.getString(ni);
                    }
                } catch (Exception ignored) {
                }
                if (name == null || name.isEmpty()) name = "素材";
                AgentDb.get(this).addTodoItem(pendingTodoId, "file", name, "", "",
                        uri.toString(), mime == null ? "" : mime);
                rebuildDynamicStack();
                Notify.show(this, "已加入素材");
            }
            pendingTodoId = 0;
            return;
        }
        if (requestCode == REQ_EXPORT && resultCode == RESULT_OK
                && data != null && data.getData() != null && pendingHtml != null) {
            Uri uri = data.getData();
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new Exception("打不开目标文件");
                out.write(pendingHtml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                Notify.show(this, "已导出");
            } catch (Exception e) {
                Notify.show(this, "导出失败：" + e.getMessage());
            } finally {
                pendingHtml = null;
            }
        }
    }
}
