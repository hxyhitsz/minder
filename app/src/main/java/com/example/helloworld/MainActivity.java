package com.example.helloworld;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Simple control panel for the headset-button recorder prototype. */
public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 101;
    private static final int REQ_IMPORT_HTML = 202;
    private TextView statusView;
    private TextView keyView;
    private TextView btView;
    private boolean listeningState = false;
    private Button listenButton;
    private Button toggleButton;
    private Button a11yBtn;
    private CheckBox scoCheck;
    private EditText autoStopEdit;
    private EditText silenceEdit;
    private EditText asrUrlEdit;
    private EditText asrTokenEdit;
    private EditText asrLangEdit;
    private CheckBox asrAutoCheck;
    private TextView asrStatusView;
    private TextView lastReplyView;
    private EditText llmKeyEdit;
    private EditText llmModelEdit;
    private EditText llmBaseEdit;
    private CheckBox exclusiveCheck;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (TranscriptQueue.ACTION_ASR_STATUS.equals(intent.getAction())) {
                String file = intent.getStringExtra(TranscriptQueue.EXTRA_FILE);
                String status = intent.getStringExtra(TranscriptQueue.EXTRA_STATUS);
                String msg = intent.getStringExtra(TranscriptQueue.EXTRA_MESSAGE);
                String label = "queued".equals(status) ? "排队中"
                        : "running".equals(status) ? "转录中"
                        : "done".equals(status) ? "已完成" : "失败";
                asrStatusView.setText("转录：" + file + " · " + label + (msg == null ? "" : " · " + msg));
                String reply = intent.getStringExtra(TranscriptQueue.EXTRA_REPLY);
                if (reply != null && !reply.isEmpty()) lastReplyView.setText("最近答复：" + reply);
                return;
            }
            if (AudioService.ACTION_STATUS.equals(intent.getAction())) {
                String s = intent.getStringExtra("status");
                if (s != null) statusView.setText(s);
                boolean listening = intent.getBooleanExtra("listening", false);
                listeningState = listening;
                listenButton.setText(listening ? "停止监听服务" : "启动监听服务");
                toggleButton.setText(intent.getBooleanExtra("recording", false) ? "停止录音" : "开始录音");
                if (intent.hasExtra("bleMic")) {
                    btView.setText(micStatusText(intent.getBooleanExtra("bleMic", false)));
                }
                if (intent.hasExtra("lastKey")) {
                    keyView.setText("最近按键：" + intent.getStringExtra("lastKey")
                            + "（共 " + intent.getIntExtra("keyCount", 0) + " 次）");
                }
                if (intent.hasExtra("useScoMic")) {
                    scoCheck.setChecked(intent.getBooleanExtra("useScoMic", true));
                }
                if (intent.hasExtra("autoStopMs")) {
                    autoStopEdit.setText(String.valueOf(intent.getLongExtra("autoStopMs", 60000) / 1000));
                }
                if (intent.hasExtra("silenceStopMs")) {
                    silenceEdit.setText(String.valueOf(intent.getLongExtra("silenceStopMs", 0) / 1000));
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("设置 · 调试");

        int pad = 32;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.TOP);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Personal Audio Agent\n蓝牙耳机按键 → 后台录音 → WAV 文件");
        title.setTextSize(20);
        title.setTextColor(Color.parseColor("#1A73E8"));
        root.addView(title);

        statusView = new TextView(this);
        statusView.setText("状态：未启动");
        statusView.setTextSize(15);
        statusView.setPadding(0, 36, 0, 36);
        root.addView(statusView);

        keyView = new TextView(this);
        keyView.setText("最近按键：无");
        keyView.setTextSize(14);
        keyView.setTextColor(Color.parseColor("#666666"));
        root.addView(keyView);

        btView = new TextView(this);
        btView.setText(micStatusText(AudioService.isBleMicConnected()));
        btView.setTextSize(14);
        btView.setTextColor(Color.parseColor("#333333"));
        root.addView(btView);

        scoCheck = new CheckBox(this);
        scoCheck.setText("使用耳机麦克风（SCO）— 音质更贴近嘴边，但通话链路上耳机手势不再发媒体键，只能靠静音/超时/通知栏停止");
        scoCheck.setChecked(false);
        scoCheck.setTextSize(13);
        root.addView(scoCheck);

        root.addView(label("自动停止秒数（默认 60，最小 5）"));

        autoStopEdit = new EditText(this);
        autoStopEdit.setHint("自动停止秒数，例如 60");
        autoStopEdit.setText("60");
        autoStopEdit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        root.addView(autoStopEdit);

        root.addView(label("静音自动停止秒数（0=关闭；耳机麦模式默认 8）"));

        silenceEdit = new EditText(this);
        silenceEdit.setHint("静音自动停止秒数（0=关闭；耳机麦模式默认 8 秒）");
        silenceEdit.setText("8");
        silenceEdit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        root.addView(silenceEdit);

        root.addView(label("媒体键归属 —— 待命时独占音频焦点（会暂停 QQ 音乐等播放器，"
                + "但手表/耳机的「播放/暂停」键才会稳定分给我们）"));
        exclusiveCheck = new CheckBox(this);
        exclusiveCheck.setText("让本 App 独占媒体键");
        exclusiveCheck.setTextSize(13);
        exclusiveCheck.setChecked(getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .getBoolean(AudioService.EXTRA_EXCLUSIVE_FOCUS, false));
        exclusiveCheck.setOnCheckedChangeListener((v, checked) -> {
            getSharedPreferences("audio_agent_options", MODE_PRIVATE).edit()
                    .putBoolean(AudioService.EXTRA_EXCLUSIVE_FOCUS, checked).apply();
            Notify.show(this, checked ? "已开启：待命时会暂停其他播放器" : "已关闭：听歌不受影响");
        });
        root.addView(exclusiveCheck);

        Button inputBtn = button(root, "选择录音输入设备…");
        inputBtn.setOnClickListener(v -> showInputPicker());

        // 板子 G5 翻页要手势注入，系统只认无障碍服务，必须用户手动开一次。
        a11yBtn = button(root, "");
        a11yBtn.setOnClickListener(v ->
                startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        refreshA11yBtn();

        Button applyOpts = button(root, "应用录音设置");
        applyOpts.setOnClickListener(v -> applyOptions());

        listenButton = button(root, "启动监听服务");
        listenButton.setOnClickListener(v -> toggleService());

        toggleButton = button(root, "开始录音");
        toggleButton.setOnClickListener(v -> sendToService(AudioService.ACTION_TOGGLE));

        Button sim = button(root, "模拟耳机按键（测试）");
        sim.setOnClickListener(v -> sendToService(AudioService.ACTION_SIMULATE_MEDIA_KEY));

        Button query = button(root, "刷新状态");
        query.setOnClickListener(v -> sendToService(AudioService.ACTION_QUERY_STATUS));

        Button viewLog = button(root, "查看日志（按键/蓝牙）");
        viewLog.setOnClickListener(v -> showLog());

        Button clearLog = button(root, "清空日志");
        clearLog.setOnClickListener(v -> sendToService(AudioService.ACTION_CLEAR_LOG));

        root.addView(label("转录服务（Mac 上的本地服务，局域网访问）"));
        asrUrlEdit = new EditText(this);
        asrUrlEdit.setHint("http://192.168.1.100:8765");
        asrUrlEdit.setText(AsrConfig.baseUrl(this));
        asrUrlEdit.setInputType(android.text.InputType.TYPE_TEXT_VARIATION_URI);
        root.addView(asrUrlEdit);

        asrTokenEdit = new EditText(this);
        asrTokenEdit.setHint("服务端 server/.token 里的 token");
        asrTokenEdit.setText(AsrConfig.token(this));
        root.addView(asrTokenEdit);

        asrLangEdit = new EditText(this);
        asrLangEdit.setHint("语言，例如 zh / en / auto");
        asrLangEdit.setText(AsrConfig.language(this));
        root.addView(asrLangEdit);

        asrAutoCheck = new CheckBox(this);
        asrAutoCheck.setText("录音结束后自动转录");
        asrAutoCheck.setChecked(AsrConfig.auto(this));
        asrAutoCheck.setTextSize(13);
        root.addView(asrAutoCheck);

        // ---- 站内采集（收藏夹） ----
        TextView collectTitle = new TextView(this);
        collectTitle.setText("收藏夹采集");
        collectTitle.setTextSize(14);
        collectTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        collectTitle.setPadding(0, 22, 0, 4);
        root.addView(collectTitle);

        TextView collectHint = new TextView(this);
        collectHint.setTextSize(11.5f);
        collectHint.setText("在 App 内登录小红书/抖音，进入「我的 → 收藏」，一键滚动采集并归档。\n"
                + "不调接口、只读页面，不需要 Cookie 导出。");
        root.addView(collectHint);

        Button xhs = button(root, "采集小红书收藏");
        xhs.setOnClickListener(v -> startActivity(new Intent(this, CollectActivity.class)
                .putExtra(CollectActivity.EXTRA_START_URL, "https://www.xiaohongshu.com/explore")));

        Button dy = button(root, "采集抖音收藏");
        dy.setOnClickListener(v -> startActivity(new Intent(this, CollectActivity.class)
                .putExtra(CollectActivity.EXTRA_START_URL, "https://www.douyin.com/")));

        // ---- Mac 任务（手机派活 → Mac 上用 DSH 执行）----
        TextView macTitle = new TextView(this);
        macTitle.setText("Mac 任务");
        macTitle.setTextSize(14);
        macTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        macTitle.setPadding(0, 22, 0, 4);
        root.addView(macTitle);

        final TextView macList = new TextView(this);
        macList.setTextSize(11.5f);
        macList.setText("加载中…");
        root.addView(macList);

        Button macRefresh = button(root, "刷新 Mac 任务");
        macRefresh.setOnClickListener(v -> loadMacTasks(macList));
        loadMacTasks(macList);

        // ---- Token 用量 ----
        TextView usageTitle = new TextView(this);
        usageTitle.setText("Token 用量（手机 + Mac 合计）");
        usageTitle.setTextSize(14);
        usageTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        usageTitle.setPadding(0, 22, 0, 6);
        root.addView(usageTitle);

        final TextView usageView = new TextView(this);
        usageView.setTextSize(12);
        usageView.setText("加载中…");
        root.addView(usageView);

        // 同步状态
        final TextView syncState = new TextView(this);
        syncState.setTextSize(11.5f);
        long lastSync = getSharedPreferences("audio_agent_options", MODE_PRIVATE)
                .getLong("todos_last_sync", 0);
        syncState.setText(lastSync == 0 ? "待办同步：尚未同步过"
                : "待办同步：最近 " + android.text.format.DateFormat.format("HH:mm:ss", lastSync));
        syncState.setPadding(0, 0, 0, 8);
        root.addView(syncState);

        Button usageRefresh = button(root, "刷新用量");
        usageRefresh.setOnClickListener(v -> loadUsage(usageView));
        loadUsage(usageView);

        // ---- 任务中转站（手机 -> VPS -> Mac） ----
        TextView hubTitle = new TextView(this);
        hubTitle.setText("任务中转站（手机 → VPS → Mac）");
        hubTitle.setTextSize(14);
        hubTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        hubTitle.setPadding(0, 22, 0, 6);
        root.addView(hubTitle);

        final EditText hubUrl = new EditText(this);
        hubUrl.setHint("https://relay.example.com");
        hubUrl.setText(TaskHub.url(this));
        hubUrl.setTextSize(13);
        hubUrl.setSingleLine(true);
        root.addView(hubUrl);

        final EditText hubToken = new EditText(this);
        hubToken.setHint("X-Token");
        hubToken.setText(TaskHub.token(this));
        hubToken.setTextSize(13);
        hubToken.setSingleLine(true);
        root.addView(hubToken);

        LinearLayout hubRow = new LinearLayout(this);
        hubRow.setOrientation(LinearLayout.HORIZONTAL);
        Button hubSave = button(hubRow, "保存中转站设置");
        hubSave.setOnClickListener(v -> {
            TaskHub.save(this, hubUrl.getText().toString(), hubToken.getText().toString());
            Notify.show(this, "已保存");
        });
        Button hubTest = button(hubRow, "测试推送");
        hubTest.setOnClickListener(v -> {
            TaskHub.save(this, hubUrl.getText().toString(), hubToken.getText().toString());
            new Thread(() -> {
                try {
                    int id = TaskHub.push(this, "来自手机的测试消息 " + new java.text.SimpleDateFormat("HH:mm:ss",
                            java.util.Locale.CHINA).format(new java.util.Date()), "note", null);
                    runOnUiThread(() -> Notify.show(this, "推送成功 #" + id));
                } catch (Exception e) {
                    runOnUiThread(() -> Notify.show(this, "推送失败：" + e.getMessage()));
                }
            }).start();
        });
        root.addView(hubRow);

        asrStatusView = new TextView(this);
        asrStatusView.setText("转录：空闲");
        asrStatusView.setTextSize(13);
        asrStatusView.setTextColor(Color.parseColor("#666666"));
        asrStatusView.setPadding(0, 8, 0, 0);
        root.addView(asrStatusView);

        lastReplyView = new TextView(this);
        lastReplyView.setText("最近答复：—");
        lastReplyView.setTextSize(14);
        lastReplyView.setTextColor(Color.parseColor("#1A73E8"));
        lastReplyView.setPadding(0, 8, 0, 8);
        root.addView(lastReplyView);

        Button saveAsr = button(root, "保存转录设置");
        saveAsr.setOnClickListener(v -> saveAsrSettings());

        Button testAsr = button(root, "测试转录服务连接");
        testAsr.setOnClickListener(v -> testAsrConnection());

        root.addView(label("结构化整理（DeepSeek，手机直连）"));
        llmKeyEdit = new EditText(this);
        llmKeyEdit.setHint("DeepSeek API key（只存本机）");
        llmKeyEdit.setText(LlmConfig.apiKey(this));
        llmKeyEdit.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(llmKeyEdit);

        llmModelEdit = new EditText(this);
        llmModelEdit.setHint("模型，默认 deepseek-flash");
        llmModelEdit.setText(LlmConfig.model(this));
        root.addView(llmModelEdit);

        llmBaseEdit = new EditText(this);
        llmBaseEdit.setHint("接口地址，默认 https://api.deepseek.com");
        llmBaseEdit.setText(LlmConfig.baseUrl(this));
        root.addView(llmBaseEdit);

        Button saveLlm = button(root, "保存 LLM 设置");
        saveLlm.setOnClickListener(v -> {
            LlmConfig.save(this, llmKeyEdit.getText().toString(), llmModelEdit.getText().toString(),
                    llmBaseEdit.getText().toString());
            Notify.show(this, "已保存（仅本机）");
        });

        Button testLlm = button(root, "测试 LLM 连接");
        testLlm.setOnClickListener(v -> testLlm());

        Button today = button(root, "今日概览（热量 / 待办）");
        today.setOnClickListener(v -> showToday());

        Button views = button(root, "自定义视图（HTML 看板）");
        views.setOnClickListener(v -> showViews());

        Button recordings = button(root, "录音与转录（查看 / 转写）");
        recordings.setOnClickListener(v -> showRecordings());

        Button battery = button(root, "加入电池优化白名单");
        battery.setOnClickListener(v -> requestBatteryWhitelist());

        TextView hint = new TextView(this);
        hint.setText("用法 A（DJI 这类没有媒体键的设备）：设置里开启「开机自动录音」→ 设备一开机连上就开始录，"
                + "静音 8 秒或关机自动停。\n\n"
                + "用法 B（有播放/暂停键的耳机）：点「启动监听服务」→ 按耳机双击开始 → 再双击停止。\n\n"
                + "每次按键都有反馈：开始=短震一下+『哔』；停止=两下短震+『哔哔』；空闲时按了不生效的键=长震一下。\n\n"
                + "两种麦克风只能二选一：\n"
                + "• 手机麦（默认）：耳机手势一直是媒体键，双击可开可停，全程免手。声音用手机麦克风。\n"
                + "• 耳机麦（SCO）：声音来自耳机麦克风（更贴近嘴边），但一旦接通通话链路，耳机的双击/三击/长按会变成\n"
                + "  通话控制，系统不会把它们交给任何 App（这是耳机固件+安卓的限制，改不了）。所以这种模式下：\n"
                + "  开始仍然可以用耳机双击；停止请靠「静音自动停止」（默认 8 秒）、录音超时、或通知栏/App 里的按钮。\n\n"
                + "录音中通知栏显示计时，可点「停止并保存」。锁屏、后台都能继续录。\n\n"
                + "转录：音频上传到 DeepSeek 云端 ASR（¥0.39/小时，5 折），失败时回退到局域网服务。\n\n"
                + "录音：/Android/data/" + getPackageName() + "/files/recordings/\n日志：/Android/data/" + getPackageName() + "/files/logs/events.log");
        hint.setTextSize(13);
        hint.setPadding(0, 36, 0, 0);
        root.addView(hint);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
        SystemBars.apply(this, scroll, true);

        requestNeededPermissions();
        handleDebugIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleDebugIntent(intent);
    }

    /**
     * 仅 debug 包可用的命令入口（方便 adb / 自动化测试，release 包忽略）：
     *   adb shell am start -n com.example.helloworld/.MainActivity -e view demo
     *   adb shell am start -n com.example.helloworld/.MainActivity -e gen "按周统计蛋白质摄入"
     *   ... 追加 -e autosave 1 可在生成后直接保存并打开
     */
    private void handleDebugIntent(Intent intent) {
        if (intent == null) return;
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return;
        String view = intent.getStringExtra("view");
        if (view != null && !view.isEmpty()) {
            openView(view);
            return;
        }
        String gen = intent.getStringExtra("gen");
        if (gen != null && !gen.isEmpty()) {
            // 调试自动化时屏幕可能是灭的：把屏幕点亮，方便直接看结果
            setTurnScreenOn(true);
            setShowWhenLocked(true);
            startActivity(new Intent(this, ChatActivity.class)
                    .putExtra(ChatActivity.EXTRA_REQUEST, gen)
                    .putExtra(ChatActivity.EXTRA_AUTOSAVE, intent.hasExtra("autosave"))
                    .putExtra(ChatActivity.EXTRA_NOTHINK, intent.hasExtra("nothink")));
        }
    }

    /** 列出当前可用的蓝牙 SCO 输入设备 + 手机麦，供选择。 */
    /** 设置页顶部那行状态：默认用哪个麦 + 板子连没连。
     *  （原来显示"蓝牙耳机：未检测到"，那是经典蓝牙 HFP 的状态，跟板子无关，容易误导） */
    private String micStatusText(boolean boardConnected) {
        boolean bleDefault = opts().getBoolean(AudioService.EXTRA_USE_BLE_MIC, false);
        boolean scoDefault = opts().getBoolean(AudioService.EXTRA_USE_SCO_MIC, false);
        String def = bleDefault ? "板子麦" : (scoDefault ? "耳机麦" : "手机麦");
        return "麦克风 · 默认：" + def + " · 板子：" + (boardConnected ? "已连接" : "未连接");
    }

    private android.content.SharedPreferences opts() {
        return getSharedPreferences("audio_agent_options", MODE_PRIVATE);
    }

    private void showInputPicker() {
        android.media.AudioManager am =
                (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        final java.util.List<String> names = new java.util.ArrayList<>();
        final java.util.List<String> labels = new java.util.ArrayList<>();
        if (am != null) {
            for (android.media.AudioDeviceInfo d : am.getDevices(
                    android.media.AudioManager.GET_DEVICES_INPUTS)) {
                if (d.getType() == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    String n = String.valueOf(d.getProductName());
                    if (!names.contains(n)) {
                        names.add(n);
                        labels.add("🎙 " + n);
                    }
                }
            }
        }
        final int idxAuto = names.size();
        labels.add("自动（第一个蓝牙麦克风）");
        final int idxPhone = names.size() + 1;
        labels.add("手机麦克风（不用蓝牙）");
        final int idxBle = names.size() + 2;
        labels.add("🔵 蓝牙麦（BLE · Chain Captain）");
        final int idxScan = names.size() + 3;
        labels.add("🔍 扫描并绑定蓝牙麦…");

        String cur = opts().getString(AudioService.EXTRA_INPUT_NAME, "");
        boolean bleNow = opts().getBoolean(AudioService.EXTRA_USE_BLE_MIC, false);
        int checked;
        if (bleNow) {
            checked = idxBle;
        } else {
            checked = names.indexOf(cur);
            if (checked < 0) checked = names.isEmpty() ? idxAuto : idxAuto;
        }
        new AlertDialog.Builder(this)
                .setTitle("录音输入设备" + (cur.isEmpty() ? "（当前：自动）" : "（当前：" + cur + "）"))
                .setSingleChoiceItems(labels.toArray(new CharSequence[0]), checked, (d, which) -> {
                    if (which == idxScan) {
                        d.dismiss();
                        showBleMicPicker();
                        return;
                    }
                    String value = "";
                    boolean useSco = true;
                    boolean useBle = false;
                    if (which < names.size()) {
                        value = names.get(which);
                    } else if (which == idxAuto) {
                        value = "";                 // 自动
                    } else if (which == idxPhone) {
                        useSco = false;             // 手机麦
                    } else {
                        useSco = false;             // BLE 麦
                        useBle = true;
                    }
                    opts().edit()
                            .putString(AudioService.EXTRA_INPUT_NAME, value)
                            .putBoolean(AudioService.EXTRA_USE_BLE_MIC, useBle)
                            .apply();
                    // 只改默认输入源，不重启服务：BLE 连接保持常驻，板子按键随时可用
                    startServiceSafely(new android.content.Intent(this, AudioService.class)
                            .setAction(AudioService.ACTION_SET_OPTIONS)
                            .putExtra(AudioService.EXTRA_INPUT_NAME, value)
                            .putExtra(AudioService.EXTRA_USE_SCO_MIC, useSco)
                            .putExtra(AudioService.EXTRA_USE_BLE_MIC, useBle));
                    Notify.show(this, "已切换：" + labels.get(which)
                            + "（板子 KEYA 始终用板子麦）");
                    d.dismiss();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 扫描 6 秒，把 Chain Captain 列出来让用户绑定。 */
    private void showBleMicPicker() {
        if (!BleMicClient.hasScanPermission(this)) {
            requestNeededPermissions();
            Notify.show(this, "需要蓝牙扫描权限，授权后再点一次");
            return;
        }
        final java.util.LinkedHashMap<String, String> found = new java.util.LinkedHashMap<>();
        Notify.show(this, "扫描蓝牙麦（6 秒）…");
        EventLogger.get(this).log("BLE", "设置页开始扫描");
        BleMicClient.scan(this, 6000, new BleMicClient.ScanListener() {
            private boolean done;

            @Override
            public void onFound(android.bluetooth.BluetoothDevice device, String name, int rssi) {
                String addr;
                try {
                    addr = device.getAddress();
                } catch (SecurityException e) {
                    return;
                }
                if (addr == null) return;
                found.put(addr, (name == null || name.isEmpty() ? "ChainCaptain" : name)
                        + "   " + addr + "   " + rssi + "dBm");
            }

            @Override
            public void onScanTimeout() {
                if (done) return;
                done = true;
                runOnUiThread(() -> showBleMicList(found));
            }
        });
    }

    private void showBleMicList(java.util.Map<String, String> found) {
        String curMac = opts().getString(AudioService.EXTRA_BLE_MAC, "");
        final java.util.List<String> macs = new java.util.ArrayList<>(found.keySet());
        java.util.List<String> labels = new java.util.ArrayList<>(found.values());
        if (found.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("没扫到蓝牙麦")
                    .setMessage("确认板子已上电、靠近手机，且固件是 chain-mic。\n\n已绑定：" +
                            (curMac.isEmpty() ? "无" : curMac))
                    .setPositiveButton("重新扫描", (d, w) -> showBleMicPicker())
                    .setNegativeButton("关闭", null)
                    .show();
            return;
        }
        int checked = macs.indexOf(curMac);
        new AlertDialog.Builder(this)
                .setTitle("选择蓝牙麦")
                .setSingleChoiceItems(labels.toArray(new CharSequence[0]), checked, (d, which) -> {
                    String mac = macs.get(which);
                    opts().edit()
                            .putString(AudioService.EXTRA_BLE_MAC, mac)
                            .putBoolean(AudioService.EXTRA_USE_BLE_MIC, true)
                            .putString(AudioService.EXTRA_INPUT_NAME, "")
                            .apply();
                    EventLogger.get(this).log("BLE", "绑定蓝牙麦 " + mac);
                    // 绑完立刻连上（不重启服务），之后按板子 KEYA 就能用
                    startServiceSafely(new android.content.Intent(this, AudioService.class)
                            .setAction(AudioService.ACTION_SET_OPTIONS)
                            .putExtra(AudioService.EXTRA_USE_SCO_MIC, false)
                            .putExtra(AudioService.EXTRA_USE_BLE_MIC, true));
                    Notify.show(this, "已绑定：" + mac + "，按板子 KEYA 即可录音");
                    d.dismiss();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 拉取并展示 token 用量。 */
    /** 列出手机派给 Mac 的任务及其 DSH 会话。 */
    private void loadMacTasks(final TextView target) {
        new Thread(() -> {
            try {
                org.json.JSONArray arr = TaskHub.fetchTasks(this);
                StringBuilder sb = new StringBuilder();
                int shown = 0;
                if (arr != null) {
                    for (int i = arr.length() - 1; i >= 0 && shown < 8; i--) {
                        org.json.JSONObject t = arr.optJSONObject(i);
                        if (t == null) continue;
                        String text = t.optString("text", "").replace("\n", " ");
                        if (text.length() > 34) text = text.substring(0, 34) + "…";
                        String sess = t.optString("session", "");
                        String st = t.optString("status", "");
                        sb.append("#").append(t.optInt("id")).append("  ")
                                .append("done".equals(st) ? "完成" : "running".equals(st) ? "运行中" : st)
                                .append("  ").append(text).append("\n");
                        if (!sess.isEmpty()) sb.append("     DSH: ").append(sess).append("\n");
                        shown++;
                    }
                }
                if (sb.length() == 0) sb.append("还没有派过任务。在首页输入 @mac 内容 即可。");
                runOnUiThread(() -> target.setText(sb.toString()));
            } catch (Exception e) {
                runOnUiThread(() -> target.setText("拉取失败：" + e.getMessage()));
            }
        }, "mac-tasks").start();
    }

    private void loadUsage(final TextView target) {
        new Thread(() -> {
            try {
                org.json.JSONObject d = TaskHub.fetchUsage(this, 7);
                StringBuilder sb = new StringBuilder();
                sb.append("今日：").append(fmt(d.optLong("today"))).append("\n");
                sb.append("近 7 天：").append(fmt(d.optLong("total"))).append("\n");
                sb.append("\n按用途：\n");
                org.json.JSONArray f = d.optJSONArray("by_feature");
                if (f != null) {
                    for (int i = 0; i < f.length(); i++) {
                        org.json.JSONObject o = f.optJSONObject(i);
                        if (o == null) continue;
                        sb.append("  ").append(labelOf(o.optString("name")))
                                .append("  ").append(fmt(o.optLong("tokens"))).append("\n");
                    }
                }
                sb.append("\n按项目：\n");
                org.json.JSONArray pj = d.optJSONArray("by_project");
                if (pj != null && pj.length() > 0) {
                    for (int i = 0; i < pj.length(); i++) {
                        org.json.JSONObject o = pj.optJSONObject(i);
                        if (o == null) continue;
                        sb.append("  ").append(o.optString("name"))
                                .append("  ").append(fmt(o.optLong("tokens"))).append("\n");
                    }
                } else {
                    sb.append("  （还没有按项目的用量）\n");
                }
                sb.append("\n按来源：\n");
                org.json.JSONArray src = d.optJSONArray("by_source");
                if (src != null) {
                    for (int i = 0; i < src.length(); i++) {
                        org.json.JSONObject o = src.optJSONObject(i);
                        if (o == null) continue;
                        String sn = o.optString("name");
                        sb.append("  ").append("phone".equals(sn) ? "手机"
                                        : "dsh".equals(sn) ? "DSH" : "Mac")
                                .append("  ").append(fmt(o.optLong("tokens"))).append("\n");
                    }
                }
                runOnUiThread(() -> target.setText(sb.toString()));
            } catch (Exception e) {
                runOnUiThread(() -> target.setText("拉取失败：" + e.getMessage()));
            }
        }, "usage").start();
    }

    private static String fmt(long n) {
        if (n >= 1_000_000) return String.format(java.util.Locale.CHINA, "%.1fM", n / 1_000_000.0);
        if (n >= 1000) return String.format(java.util.Locale.CHINA, "%.1fk", n / 1000.0);
        return String.valueOf(n);
    }

    private static String labelOf(String feature) {
        switch (feature == null ? "" : feature) {
            case "extract": return "结构化整理";
            case "socratic": return "任务对话";
            case "followup": return "笔记追问";
            case "split": return "任务拆解";
            case "context": return "上下文简报";
            case "watchdog": return "项目看门狗";
            case "agent": return "Mac 任务";
            case "view": return "看板生成";
            case "session": return "DSH 会话";
            default: return feature;
        }
    }


    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(13);
        t.setTextColor(Color.parseColor("#666666"));
        t.setPadding(0, 16, 0, 0);
        return t;
    }

    private Button button(LinearLayout parent, String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        parent.addView(b, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return b;
    }

    private void requestNeededPermissions() {
        // Android 12+ 用 BLUETOOTH_SCAN；更老的系统扫 BLE 必须给定位权限
        java.util.List<String> all = new java.util.ArrayList<>();
        all.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 31) {
            all.add(Manifest.permission.BLUETOOTH_CONNECT);
            all.add(Manifest.permission.BLUETOOTH_SCAN);
        } else {
            all.add(Manifest.permission.BLUETOOTH_CONNECT);
            all.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        java.util.List<String> need = new java.util.ArrayList<>();
        for (String p : all) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            Notify.show(this, "权限已处理，请再试一次");
        }
    }

    private void toggleService() {
        Intent i = new Intent(this, AudioService.class);
        i.setAction(listeningState ? AudioService.ACTION_STOP_LISTENING : AudioService.ACTION_START_LISTENING);
        if (!listeningState) attachOptions(i);
        startServiceSafely(i);
    }

    /**
     * 从界面上启动服务：优先 startService —— 界面在前台，合法，而且没有
     * "5 秒内必须 startForeground" 的死线。之前所有动作都用 startForegroundService，
     * 像 ACTION_QUERY_STATUS 这种不落通知的动作会让系统抛
     * ForegroundServiceDidNotStartInTimeException，把整个进程（包括正在生成的看板）带走。
     */
    private void startServiceSafely(Intent i) {
        try {
            startService(i);
        } catch (IllegalStateException e) {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else throw e;
        }
    }

    private void attachOptions(Intent i) {
        i.putExtra(AudioService.EXTRA_USE_SCO_MIC, scoCheck.isChecked());
        long seconds;
        try {
            seconds = Long.parseLong(autoStopEdit.getText().toString().trim());
        } catch (Exception e) {
            seconds = 60;
        }
        if (seconds < 5) seconds = 5;
        i.putExtra(AudioService.EXTRA_AUTO_STOP_MS, seconds * 1000L);
        long silenceSeconds;
        try {
            silenceSeconds = Long.parseLong(silenceEdit.getText().toString().trim());
        } catch (Exception e) {
            silenceSeconds = 0;
        }
        if (silenceSeconds < 0) silenceSeconds = 0;
        i.putExtra(AudioService.EXTRA_SILENCE_STOP_MS, silenceSeconds * 1000L);
    }

    private void applyOptions() {
        Intent i = new Intent(this, AudioService.class).setAction(AudioService.ACTION_SET_OPTIONS);
        attachOptions(i);
        startServiceSafely(i);
        Notify.show(this, "录音设置已保存");
    }

    private void sendToService(String action) {
        startServiceSafely(new Intent(this, AudioService.class).setAction(action));
    }

    private void saveAsrSettings() {
        AsrConfig.save(this, asrUrlEdit.getText().toString(), asrTokenEdit.getText().toString(),
                asrLangEdit.getText().toString(), asrAutoCheck.isChecked());
        Notify.show(this, "转录设置已保存");
        asrStatusView.setText("转录：设置已保存（" + AsrConfig.baseUrl(this) + "）");
    }

    private void testAsrConnection() {
        saveAsrSettings();
        final String url = AsrConfig.baseUrl(this);
        final String token = AsrConfig.token(this);
        asrStatusView.setText("转录：正在连接 " + url + " …");
        new Thread(() -> {
            String result;
            try {
                result = AsrClient.health(url, token);
            } catch (Exception e) {
                result = "失败：" + e.getMessage();
            }
            final String msg = result;
            runOnUiThread(() -> {
                asrStatusView.setText("转录：" + msg);
                Notify.show(this, msg);
            });
        }, "asr-health").start();
    }

    private void testLlm() {
        LlmConfig.save(this, llmKeyEdit.getText().toString(), llmModelEdit.getText().toString(),
                llmBaseEdit.getText().toString());
        final String base = LlmConfig.baseUrl(this);
        final String key = LlmConfig.apiKey(this);
        final String model = LlmConfig.model(this);
        asrStatusView.setText("LLM：正在连接 " + base + " …");
        new Thread(() -> {
            String msg;
            try {
                msg = "LLM 正常：" + LlmClient.ping(base, key, model);
            } catch (Exception e) {
                msg = "LLM 失败：" + e.getMessage();
            }
            final String out = msg;
            runOnUiThread(() -> {
                asrStatusView.setText(out);
                Notify.show(this, out);
            });
        }, "llm-ping").start();
    }

    private void showToday() {
        StringBuilder sb = new StringBuilder();
        try {
            buildTodayReport(sb);
        } catch (Exception e) {
            sb.setLength(0);
            sb.append("读取本地数据失败：").append(e).append("\n\n（数据库会在第一次成功结构化后自动重建）");
        }
        TextView tv = new TextView(this);
        tv.setText(sb.toString());
        tv.setTextSize(14);
        tv.setTextIsSelectable(true);
        tv.setPadding(48, 32, 48, 32);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this).setTitle("今日概览").setView(sv)
                .setPositiveButton("关闭", null).show();
    }

    private void buildTodayReport(StringBuilder sb) {
        AgentDb db = AgentDb.get(this);
        long now = System.currentTimeMillis();
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(now);
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        long from = cal.getTimeInMillis();
        long to = from + 86_400_000L;

        java.util.Map<String, Double> totals = db.totals(from, to);
        if (totals.isEmpty()) {
            sb.append("今天还没有饮食/运动记录。\n\n");
        } else {
            double in = totals.getOrDefault("calorie_in", 0.0);
            double out = totals.getOrDefault("calorie_out", 0.0);
            sb.append("摄入 ").append((long) in).append(" kcal · 消耗 ")
                    .append((long) out).append(" kcal · 净 ")
                    .append((long) (in - out)).append(" kcal\n\n明细：\n");
            for (String line : db.ledgerLines(from, to)) sb.append("- ").append(line).append('\n');
            sb.append('\n');
        }
        java.util.List<String> todos = db.openTodos(20);
        sb.append("待办：\n");
        if (todos.isEmpty()) sb.append("（无）");
        else for (String t : todos) sb.append(t).append('\n');
    }

    private static final String ACTION_DEMO = "#demo";
    private static final String ACTION_GENERATE = "#generate";
    private static final String ACTION_IMPORT = "#import";
    private static final String ACTION_MANAGE = "#manage";

    private void showViews() {
        final java.util.List<String> ids = ViewStore.list(this);
        final java.util.List<String> labels = new java.util.ArrayList<>();
        final java.util.List<String> actions = new java.util.ArrayList<>();

        actions.add(ACTION_DEMO);
        labels.add("打开示例看板（热量 / 趋势）");
        actions.add(ACTION_GENERATE);
        labels.add("✦ 描述需求，生成新看板…");
        for (String id : ids) {
            if (ViewHostActivity.VIEW_DEMO.equals(id)) continue;
            actions.add(id);
            labels.add("打开：" + ViewStore.label(this, id));
        }
        actions.add(ACTION_IMPORT);
        labels.add("从文件导入 HTML…");
        actions.add(ACTION_MANAGE);
        labels.add("管理视图（删除）…");

        new AlertDialog.Builder(this)
                .setTitle("自定义视图")
                .setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
                    String action = actions.get(which);
                    if (ACTION_DEMO.equals(action)) {
                        try {
                            ViewStore.installDemo(this);
                        } catch (Exception e) {
                            Notify.show(this, "安装示例失败：" + e.getMessage());
                            return;
                        }
                        openView(ViewHostActivity.VIEW_DEMO);
                    } else if (ACTION_GENERATE.equals(action)) {
                        startActivity(new Intent(this, ChatActivity.class));
                    } else if (ACTION_IMPORT.equals(action)) {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("text/html");
                        startActivityForResult(i, REQ_IMPORT_HTML);
                    } else if (ACTION_MANAGE.equals(action)) {
                        showManageViews(ids);
                    } else {
                        openView(action);
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showManageViews(final java.util.List<String> ids) {
        final java.util.List<String> real = new java.util.ArrayList<>();
        final java.util.List<String> labels = new java.util.ArrayList<>();
        for (String id : ids) {
            if (ViewHostActivity.VIEW_DEMO.equals(id)) continue;
            real.add(id);
            labels.add(ViewStore.label(this, id));
        }
        if (real.isEmpty()) {
            Notify.show(this, "还没有自己添加的视图");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("删除视图")
                .setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
                    final String id = real.get(which);
                    new AlertDialog.Builder(this)
                            .setTitle("删除「" + labels.get(which) + "」？")
                            .setMessage("只会删掉 views/" + id + " 目录，数据不受影响。")
                            .setPositiveButton("删除", (dd, w) -> {
                                ViewStore.delete(this, id);
                                Notify.show(this, "已删除");
                            })
                            .setNegativeButton("取消", null)
                            .show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void openView(String id) {
        startActivity(new Intent(this, ViewHostActivity.class)
                .putExtra(ViewHostActivity.EXTRA_VIEW, id));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT_HTML && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            try {
                String id = ViewStore.importHtml(this, data.getData());
                Notify.show(this, "已导入：" + id);
                openView(id);
            } catch (Exception e) {
                Notify.show(this, "导入失败：" + e.getMessage());
            }
        }
    }

    private void showRecordings() {
        final java.util.List<TranscriptStore.Recording> list = TranscriptStore.list(this);
        if (list.isEmpty()) {
            Notify.show(this, "还没有录音文件");
            return;
        }
        CharSequence[] items = new CharSequence[list.size()];
        for (int i = 0; i < list.size(); i++) items[i] = list.get(i).label();
        new AlertDialog.Builder(this)
                .setTitle("录音与转录（" + list.size() + "）")
                .setItems(items, (d, which) -> showRecording(list.get(which)))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showRecording(TranscriptStore.Recording rec) {
        String text = rec.transcript();
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(rec.wav.getName());
        if (text.isEmpty()) {
            b.setMessage("这段录音还没有转录。\n\n点「立即转录」会上传到本地服务，完成后可以在同一位置查看文字。")
                    .setPositiveButton("立即转录", (d, w) -> {
                        TranscriptQueue.get(this).enqueue(rec.wav, true);
                        Notify.show(this, "已加入转录队列");
                    })
                    .setNegativeButton("关闭", null);
        } else {
            TextView tv = new TextView(this);
            tv.setText(text);
            tv.setTextSize(14);
            tv.setTextIsSelectable(true);
            tv.setPadding(48, 32, 48, 32);
            ScrollView sv = new ScrollView(this);
            sv.addView(tv);
            b.setView(sv)
                    .setPositiveButton("重新转录", (d, w) -> {
                        TranscriptQueue.get(this).enqueue(rec.wav, true);
                        Notify.show(this, "已加入转录队列");
                    })
                    .setNegativeButton("关闭", null);
        }
        b.show();
    }

    private void showLog() {
        String log = EventLogger.get(this).tail(120);
        if (log.trim().isEmpty()) log = "（日志为空，先按几次耳机键或启动监听服务）";
        TextView tv = new TextView(this);
        tv.setText(log);
        tv.setTextSize(11);
        tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("事件日志（最近120行）")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .show();
    }

    private void requestBatteryWhitelist() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            Notify.show(this, "此机型不支持该设置，请在系统设置中手动允许后台运行");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(AudioService.ACTION_STATUS);
        filter.addAction(TranscriptQueue.ACTION_ASR_STATUS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(statusReceiver, filter);
        }
        sendToService(AudioService.ACTION_QUERY_STATUS);
        refreshA11yBtn();
    }

    /** 无障碍服务是在系统设置里手动开的，回到本页时要刷新状态。 */
    private void refreshA11yBtn() {
        if (a11yBtn == null) return;
        a11yBtn.setText(RemoteKeyService.isEnabled()
                ? "板子 G5 翻页键：已启用"
                : "板子 G5 翻页键：未启用");
    }

    @Override
    protected void onPause() {
        try {
            unregisterReceiver(statusReceiver);
        } catch (Exception ignored) {
        }
        super.onPause();
    }
}
