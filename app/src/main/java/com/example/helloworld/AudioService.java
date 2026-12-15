package com.example.helloworld;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaMetadata;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.view.KeyEvent;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Foreground service: keeps a MediaSession active so headset media buttons are routed here,
 * records from the phone or Bluetooth SCO microphone, and writes a WAV file.
 *
 * 设计要点（详见 README §8）：
 *  - 耳机按键经 AVRCP → MediaSessionService → 本服务 onMediaButtonEvent；蓝牙栈会按播放状态
 *    过滤 PAUSE / PLAY，因此本服务始终向系统报告 STATE_PLAYING，并保持一路静音 AudioTrack，
 *    让系统始终把 media button session 指向本 App。
 *  - 每次按键切换录音，并且立刻给出「震动 + 提示音」反馈：没有反馈时用户无法判断键有没有
 *    送达，会连按多次，反而把刚停的录音又打开了。
 */
public class AudioService extends Service {
    public static final String ACTION_START_LISTENING = "com.example.helloworld.START_LISTENING";
    public static final String ACTION_STOP_LISTENING = "com.example.helloworld.STOP_LISTENING";
    public static final String ACTION_TOGGLE = "com.example.helloworld.TOGGLE_RECORDING";
    /** adb 调试 / 自动化：绑定开机自动录音的设备 */
    /** adb 调试：主动连接某台设备的 HFP（用于把手表当麦克风） */
    public static final String ACTION_CONNECT_HFP = "com.example.helloworld.CONNECT_HFP";
    /** adb 调试：指定录音输入设备名（子串匹配） */
    public static final String ACTION_SET_INPUT = "com.example.helloworld.SET_INPUT";
    /** adb 调试：把指定 wav（文件名）重新加入转录队列 */
    public static final String ACTION_TRANSCRIBE = "com.example.helloworld.TRANSCRIBE";
    public static final String ACTION_START_RECORDING = "com.example.helloworld.START_RECORDING";
    public static final String ACTION_STOP_RECORDING = "com.example.helloworld.STOP_RECORDING";
    public static final String ACTION_QUERY_STATUS = "com.example.helloworld.QUERY_STATUS";
    /** adb 调试：把任意文本推到板子屏幕上 */
    public static final String ACTION_SEND_TEXT = "com.example.helloworld.SEND_TEXT";
    /** 停止并丢弃本次录音（长按上滑取消） */
    public static final String ACTION_DISCARD = "com.example.helloworld.DISCARD";
    public static final String ACTION_STATUS = "com.example.helloworld.STATUS";
    public static final String ACTION_SIMULATE_MEDIA_KEY = "com.example.helloworld.SIMULATE_MEDIA_KEY";
    public static final String ACTION_SIMULATE_MEDIA_PLAY = "com.example.helloworld.SIMULATE_MEDIA_PLAY";
    public static final String ACTION_SIMULATE_MEDIA_NEXT = "com.example.helloworld.SIMULATE_MEDIA_NEXT";
    public static final String ACTION_MEDIA_BUTTON_RECEIVED = "com.example.helloworld.MEDIA_BUTTON_RECEIVED";
    public static final String ACTION_CLEAR_LOG = "com.example.helloworld.CLEAR_LOG";
    public static final String ACTION_SET_OPTIONS = "com.example.helloworld.SET_OPTIONS";
    public static final String ACTION_SET_ASR = "com.example.helloworld.SET_ASR";
    /** 调试用：从 adb 打开自定义视图（ViewHostActivity 本身不导出）。 */
    public static final String ACTION_OPEN_VIEW = "com.example.helloworld.OPEN_VIEW";
    public static final String EXTRA_USE_SCO_MIC = "useScoMic";
    public static final String EXTRA_AUTO_STOP_MS = "autoStopMs";
    /** 静音多少毫秒后自动停止（0=关闭）。耳机麦（SCO）模式下耳机手势会变成通话控制，
     *  拿不到媒体键，所以用「说完安静一会儿就自动保存」来去掉对停止手势的依赖。 */
    public static final String EXTRA_SILENCE_STOP_MS = "silenceStopMs";
    /** 待命时也独占音频焦点（会暂停其他播放器，但媒体键才会稳定归我们） */
    public static final String EXTRA_EXCLUSIVE_FOCUS = "exclusiveFocus";
    /** 首选输入设备名（子串匹配，空=自动取第一个蓝牙SCO设备） */
    public static final String EXTRA_INPUT_NAME = "inputName";
    /** 用 BLE 麦克风（M5Stack Chain Captain）作为录音源 */
    public static final String EXTRA_USE_BLE_MIC = "useBleMic";
    /** 绑定的 BLE 麦克风 MAC */
    public static final String EXTRA_BLE_MAC = "bleMicMac";

    /** 当前活着的服务实例，供 TranscriptQueue 往板子推文本 */
    private static volatile AudioService sInstance;

    /** 把转录文本推到板子屏幕上（没连接就静默丢弃）。 */
    public static void pushTextToBoard(String text) {
        AudioService svc = sInstance;
        if (svc == null || text == null || text.isEmpty()) return;
        BleMicClient c = svc.bleMic;
        if (c == null || !c.isConnected()) return;
        boolean ok = c.sendText(text);
        svc.logger.log("BLE", "转录文本上屏 " + text.length() + " 字 -> " + (ok ? "已发送" : "失败"));
    }

    /** 板子（BLE 麦克风）当前是否连着，供设置页显示 */
    private static volatile boolean bleMicConnected;

    public static boolean isBleMicConnected() {
        return bleMicConnected;
    }

    /** 本次录音用哪个麦：默认（按设置）/ 板子 */
    private static final int SRC_DEFAULT = 0;
    private static final int SRC_BLE = 1;

    private static final String TAG = "AudioService";
    private static final String CHANNEL_ID = "audio_agent_v2";
    private static final int NOTIFICATION_ID = 1001;
    private static final int SAMPLE_RATE = 16000;
    private static final long KEY_DEBOUNCE_MS = 600;
    private static final long DEFAULT_AUTO_STOP_MS = 60_000;
    private static final long PLAYBACK_KEEPER_MS = 5_000;
    private static final String PREFS = "audio_agent_options";
    private static final String PREF_WAS_LISTENING = "wasListening";

    private MediaSession mediaSession;
    private AudioManager audioManager;
    private PowerManager.WakeLock wakeLock;
    /** 待命期间屏幕熄灭时单独持有，避免 CPU 睡死导致静音轨/A2DP 掉线、手表看到"没在播放" */
    private PowerManager.WakeLock idleWakeLock;
    private Handler handler;
    private Runnable scoFallback;
    private BroadcastReceiver screenReceiver;
    private boolean scoPending = false;
    private final AudioManager.OnAudioFocusChangeListener focusListener = focus -> {
        Log.d(TAG, "audio focus change=" + focus);
    };
    private volatile boolean listening = false;
    private volatile boolean recording = false;
    private volatile long lastKeyTime = 0;
    private AudioRecord recorder;
    /** BLE 麦克风：待命时就保持连接（板子按键事件靠这条链路传上来） */
    private BleMicClient bleMic;
    private boolean bleReconnectScheduled = false;
    private boolean useBleMic = false;
    /** 这一轮录音指定的源（板子按键 = SRC_BLE），用完即清 */
    private volatile int pendingSource = SRC_DEFAULT;
    /** 上一次停止录音的时间（用于防抖，避免设备闪断/重连反复开录） */
    private long lastStopTs = 0;
    /** 本次录音一共写了多少个采样（用于核对采样率是否准） */
    private volatile long recordSamples = 0;
    /** 本次停止是否要丢弃（上一首 = 撤回这次录音） */
    private volatile boolean discardOnStop = false;
    /** 取消早于录音真正开始：等下一次录音启动后立刻丢弃 */
    private volatile boolean pendingDiscard = false;
    /** 耳机短按（HFP 音量键）的防抖时间戳 */
    private long lastRemotePressTs = 0;
    /** HFP 代理 + 轮询：这台机器的 ACL 广播不可靠，改用每 2 秒查一次连接状态 */
    private BluetoothHeadset headsetProxy;
    /** 音量滚轮翻页：记录上一次观察到的媒体音量与累计增量 */
    private int prevObservedVol = -1;
    private int volAccum = 0;
    private int stableVol = -1;
    private boolean volRestoring = false;
    private int pageIndex = 0;
    /** 媒体卡片上的临时状态（录完/撤回/转录中），到期自动回到"待命中" */
    private String sessionTitle = null;
    private String sessionSub = null;
    private long sessionStatusUntil = 0;
    /** 最近一段录音，用于"上一首 = 撤回" */
    private File lastSavedFile = null;
    private long lastSavedAt = 0;
    private int lastSavedSecs = 0;
    private boolean proxyWarned = false;
    /** 录音结束后的 12 秒内不轮播，让"已保存/已记录"留在卡片上 */
    private long statusBlockUntil = 0;

    /** 每 5 秒自动翻一页：今天记录数 / 待办 / 最近一条 / 操作提示 */
    private final Runnable pageRotator = new Runnable() {
        @Override
        public void run() {
            if (!listening) return;
            boolean blocked = SystemClock.elapsedRealtime() < statusBlockUntil;
            if (!recording && !blocked) showPage(pageIndex + 1);
            handler.postDelayed(this, 5000);
        }
    };

    private AudioTrack silentTrack;
    private WavWriter writer;
    private File currentFile;
    private Thread recordThread;
    private long recordStartElapsed = 0;
    /** 本次录音中电平超过静音阈值的累计毫秒数；太短说明没说话，转录只会产生幻觉文本。 */
    private volatile long recordSpeechMs = 0;
    private String lastStatus = "未启动";
    private String lastKeyInfo = "无";
    private int keyCount = 0;
    private EventLogger logger;
    private BluetoothMonitor btMonitor;
    private boolean useScoMic = false;
    private long autoStopMs = DEFAULT_AUTO_STOP_MS;
    private long silenceStopMs = -1;   // -1 = 未设置：默认 15 秒无声音自动停止
    private static final int SILENCE_RMS = 150;   // 静音自动停止用的电平阈值
    private static final int SPEECH_RMS = 400;    // 判定"这段录音里有人说话"的电平阈值
    private Runnable autoStopRunnable;
    private Runnable playbackKeeper;
    private ToneGenerator toneGen;
    private Vibrator vibrator;
    private volatile boolean silentRunning = false;

    private final MediaSession.Callback sessionCallback = new MediaSession.Callback() {
        @Override
        public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
            android.view.KeyEvent key = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
            if (key == null) {
                logger.log("KEY", "收到媒体按键事件但无 KeyEvent");
                return super.onMediaButtonEvent(mediaButtonIntent);
            }
            String keyName = keyCodeName(key.getKeyCode());
            if (key.getAction() == KeyEvent.ACTION_DOWN) {
                keyCount++;
                lastKeyInfo = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date())
                        + " " + keyName;
                logger.log("KEY", "按键 DOWN code=" + key.getKeyCode() + " (" + keyName + ") 耳机="
                        + BluetoothMonitor.getLastDeviceInfo() + " 第" + keyCount + "次");
                handleKeyDown(key.getKeyCode(), keyName);
                return true;
            }
            // 消费 UP，避免系统/其它播放器再处理一次。
            return true;
        }

        // 通知栏 / 媒体控制面板的按钮走这些回调（不是 onMediaButtonEvent）。
        @Override
        public void onPlay() {
            logger.log("KEY", "MediaSession onPlay（" + screenTag() + "）");
            if (!recording && !startRecording()) feedbackNoop("onPlay");
        }

        @Override
        public void onPause() {
            // 华为手表这类只发 PAUSE 的控制端：它看到我们在"播放"，按一下必然发暂停。
            // 所以空闲时收到 PAUSE 也当成"开始录音"，否则永远只能停不能起。
            logger.log("KEY", "MediaSession onPause（" + (recording ? "停止" : "开始") + "）");
            if (recording) {
                stopRecording();
            } else if (!startRecording()) {
                feedbackNoop("onPause");
            }
        }

        @Override
        public void onStop() {
            logger.log("KEY", "MediaSession onStop");
            if (!stopRecording()) feedbackNoop("onStop");
        }

        @Override
        public void onSkipToNext() {
            logger.log("KEY", "MediaSession onSkipToNext（停止）");
            if (!recording) return;
            stopRecording();
        }

        @Override
        public void onSkipToPrevious() {
            // 录音中按上一首 = 撤回这次录音（不保存）
            if (!recording) return;
            logger.log("KEY", "MediaSession onSkipToPrevious（撤回本次录音）");
            discardOnStop = true;
            stopRecording();
        }
    };

    /** 耳机键控录音已关闭（暂不使用耳机控制录音）。 */
    private static final boolean HEADSET_KEY_ENABLED = false;

    /** 按键 → 动作。返回值仅用于日志与反馈。 */
    private void handleKeyDown(int code, String keyName) {
        if (!HEADSET_KEY_ENABLED) {
            logger.log("KEY", "耳机键已禁用，忽略 " + keyName);
            return;
        }
        switch (code) {
            // 播放/暂停类手势（realme 双击=MEDIA_PLAY，Sony 单击=MEDIA_PAUSE）统一为「切换录音」。
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                toggleRecording();
                return;
            // 下一首/停止类手势（realme 三击=MEDIA_NEXT）直接停止；空闲时给出「空操作」反馈。
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                if (!recording) return;
                stopRecording();
                return;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (!recording) return;
                logger.log("KEY", "上一首：撤回本次录音");
                discardOnStop = true;
                stopRecording();
                return;
            default:
                logger.log("KEY", "→ 未映射此按键（忽略）");
        }
    }

    /** 直接用系统自带的映射，少维护一张表；去掉 KEYCODE_ 前缀让日志更好读。 */
    private static String keyCodeName(int code) {
        return KeyEvent.keyCodeToString(code).replace("KEYCODE_", "");
    }

    /**
     * 耳机麦（SCO）模式下，部分耳机（realme Buds Clip）在通话链路上不再发送媒体键，
     * 于是没有「停止」的物理入口。这里用系统音量变化做兜底手势：
     * 录音中「音量减」快速按两下 = 停止并保存。AVRCP/HFP 音量键都会触发该广播。
     */
    private long lastVolumeDownTs = 0;
    private final BroadcastReceiver volumeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            // 这些常量在 AudioManager 里是 @hide，SDK 编译不过，直接用字符串值。
            if (!"android.media.VOLUME_CHANGED_ACTION".equals(intent.getAction())) return;
            int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
            int value = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1);

            // DJI 这类设备的短按 = HFP 音量控制（AT+VGS），落到系统上就是「通话音量」变化。
            // 它不会发媒体键、也不是 HID，这是唯一能被我们接住的按键信号。
            if (stream == AudioManager.STREAM_VOICE_CALL) {
                // 绑定过设备就用短按（跟"开机自动录音"开关无关，两者独立）
                if (audioManager.getMode() == AudioManager.MODE_IN_CALL) return;  // 真在通话就别抢
                long now = SystemClock.elapsedRealtime();
                if (now - lastRemotePressTs < 2000) return;   // 一次按键会冒出 1-2 个回调（实测间隔约 1.2 秒）
                lastRemotePressTs = now;
                logger.log("KEY", "耳机短按（HFP 音量键，通话流 " + value + "）→ "
                        + (recording ? "停止录音" : "开始录音"));
                if (recording) stopRecording();
                else startRecording();
                return;
            }

            if (!recording) return;
            logger.log("VOL", "录音中音量变化 stream=" + stream + " value=" + value);
            long now = SystemClock.elapsedRealtime();
            long gap = now - lastVolumeDownTs;
            if (gap < 350) {            // 同一次按键产生的连续回调
                lastVolumeDownTs = now;
                return;
            }
            lastVolumeDownTs = now;
            if (gap <= 2000) {          // 两下之间 < 2 秒 = 手势生效
                lastVolumeDownTs = 0;
                logger.log("VOL", "识别到「双击音量键」手势，停止录音");
                stopRecording();
            }
        }
    };

    /** 打开 HFP 代理，用于查询绑定设备的连接状态（广播不可靠时的兜底）。 */
    private void ensureHeadsetProxy() {
        if (headsetProxy != null) return;
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
            BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
            if (ad == null) return;
            ad.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.HEADSET) headsetProxy = (BluetoothHeadset) proxy;
                }

                @Override
                public void onServiceDisconnected(int profile) {
                    if (profile == BluetoothProfile.HEADSET) headsetProxy = null;
                }
            }, BluetoothProfile.HEADSET);
        } catch (Exception e) {
            Log.w(TAG, "getProfileProxy failed", e);
        }
    }

    private final BroadcastReceiver asrStatusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !TranscriptQueue.ACTION_ASR_STATUS.equals(intent.getAction())) return;
            String status = intent.getStringExtra(TranscriptQueue.EXTRA_STATUS);
            String msg = intent.getStringExtra(TranscriptQueue.EXTRA_MESSAGE);
            String reply = intent.getStringExtra(TranscriptQueue.EXTRA_REPLY);
            if ("running".equals(status) || "queued".equals(status)) {
                setSessionStatus("转录中…", lastSavedSecs > 0 ? "本段 " + lastSavedSecs + " 秒" : "", 60_000);
            } else if ("done".equals(status)) {
                statusBlockUntil = SystemClock.elapsedRealtime() + 12_000;
                String sub = reply != null && !reply.isEmpty()
                        ? clip(reply, 60)
                        : ("已记录 · 本段 " + lastSavedSecs + " 秒");
                setSessionStatus("已记录 · " + lastSavedSecs + " 秒", sub, 12_000);
            } else if ("failed".equals(status)) {
                setSessionStatus("转录失败", msg == null ? "可以再录一次" : clip(msg, 40), 8000);
            }
        }
    };

    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private long lastPageLogAt;

    /** 在卡片上翻到第 n 页（循环），自动轮播用。 */
    private void showPage(int n) {
        int pages = 2;
        pageIndex = ((n % pages) + pages) % pages;
        String title, sub;
        try {
            AgentDb db = AgentDb.get(this);
            if (pageIndex == 1) {
                // 最近一条转录
                java.util.List<org.json.JSONObject> notes = db.recentNotesJson(1);
                if (notes.isEmpty()) {
                    title = "最近一条";
                    sub = "还没有记录";
                } else {
                    org.json.JSONObject o = notes.get(0);
                    String sum = o.optString("summary", "");
                    if (sum.isEmpty()) sum = o.optString("text", "");
                    title = "最近一条";
                    sub = clip(sum, 32);
                }
            } else {
                // 今天录了几段
                long from = todayStart();
                int today = 0;
                for (org.json.JSONObject o : db.recentNotesJson(500)) {
                    if (o.optLong("created") >= from) today++;
                }
                title = "今天 " + today + " 段录音";
                sub = new java.text.SimpleDateFormat("M月d日 EEEE",
                        java.util.Locale.CHINA).format(new java.util.Date());
            }
        } catch (Exception e) {
            title = "AudioAgent";
            sub = "按一下开始录音";
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastPageLogAt > 10 * 60 * 1000L) {   // 10 分钟记一次，避免刷爆日志
            logger.log("PAGE", "翻到第 " + pageIndex + " 页：" + title);
            lastPageLogAt = now;
        }
        setSessionStatus(title, sub, 4_500);
    }

    private static long todayStart() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private final BroadcastReceiver scoReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_DISCONNECTED);
            logger.log("SCO", "SCO状态=" + (state == AudioManager.SCO_AUDIO_STATE_CONNECTED ? "已连接"
                    : state == AudioManager.SCO_AUDIO_STATE_CONNECTING ? "连接中" : "已断开"));
            if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED && scoPending) {
                scoPending = false;
                handler.removeCallbacks(scoFallback);
                reallyStartRecording(true);
            }
        }
    };

    @Override
    public void onCreate() {
        sInstance = this;
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        logger = EventLogger.get(this);
        loadOptions();
        logger.log("SERVICE", "服务创建；耳机麦=" + useScoMic + "，自动停止=" + autoStopMs + "ms");
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioAgent:record");
        vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);

        /* 服务被任何入口创建时，只要上次是在监听，就自动恢复监听。
         * 否则会出现"服务在跑、但没监听、板子一直 NO LINK"的状态。 */
        if (!listening && prefs().getBoolean(PREF_WAS_LISTENING, false)) {
            logger.log("SERVICE", "服务创建时检测到上次在监听，自动恢复");
            handler.postDelayed(this::startListening, 300);
        }

        // Monitor Bluetooth headset connect/disconnect so we know whether a headset is present.
        try {
            btMonitor = new BluetoothMonitor();
            IntentFilter btStateFilter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            registerLocalReceiver(btStateReceiver, btStateFilter);

            IntentFilter btFilter = new IntentFilter();
            btFilter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            btFilter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            btFilter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            btFilter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            btFilter.addAction(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED);
            registerLocalReceiver(btMonitor, btFilter);
            logger.log("BT", "蓝牙连接监控已注册");
            BluetoothMonitor.refresh(this);

        } catch (Exception e) {
            logger.log("BT", "蓝牙监控注册失败: " + e.getMessage());
        }

        createChannel();
        ensureSession();
        updatePlaybackState();

        try {
            registerLocalReceiver(volumeReceiver,
                    new IntentFilter("android.media.VOLUME_CHANGED_ACTION"));
        } catch (Exception e) {
            logger.log("VOL", "音量监听注册失败: " + e.getMessage());
        }

        try {
            registerLocalReceiver(asrStatusReceiver,
                    new IntentFilter(TranscriptQueue.ACTION_ASR_STATUS));
        } catch (Exception e) {
            logger.log("SERVICE", "转录状态监听注册失败: " + e.getMessage());
        }

        IntentFilter filter = new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
        filter.addAction(AudioManager.ACTION_SCO_AUDIO_STATE_CHANGED);
        registerLocalReceiver(scoReceiver, filter);
    }

    /** 动态注册系统广播：Android 13+ 必须显式指定是否对外导出。 */
    /** 蓝牙被关掉/打开时，BLE 连接不会给 onDisconnected，得自己兜底。 */
    private final BroadcastReceiver btStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                return;
            }
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            if (state == BluetoothAdapter.STATE_OFF) {
                logger.log("BLE", "系统蓝牙已关闭，断开麦克风");
                if (bleMic != null) {
                    try { bleMic.close(); } catch (Exception ignored) {}
                    bleMic = null;
                }
                bleMicConnected = false;
            } else if (state == BluetoothAdapter.STATE_ON) {
                logger.log("BLE", "系统蓝牙已开启，稍后重连麦克风");
                if (listening && useBleMic) {
                    handler.postDelayed(AudioService.this::ensureBleMic, 1500);
                }
            }
        }
    };

    private void registerLocalReceiver(BroadcastReceiver receiver, IntentFilter filter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, filter);
        }
    }

    private void unregisterQuietly(BroadcastReceiver receiver) {
        if (receiver == null) return;
        try {
            unregisterReceiver(receiver);
        } catch (Exception ignored) {
            // 已经反注册过，忽略
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // IMPORTANCE_DEFAULT 才会在折叠状态显示动作按钮；声音/震动单独关掉，保持安静。
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "音频记录",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("蓝牙按键录音服务");
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private final Runnable investTicker = new Runnable() {
        @Override
        public void run() {
            new Thread(() -> {
                try {
                    java.util.List<String> list = StrategyCheck.runAll(AudioService.this);
                    if (!list.isEmpty()) {
                        Notifier.invest(AudioService.this, list.get(0));
                    }
                } catch (Exception ignored) {
                }
            }, "invest-ticker").start();
            handler.postDelayed(this, 30 * 60 * 1000L);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        Log.d(TAG, "onStartCommand " + action);
        if (ACTION_START_LISTENING.equals(action)) {
            applyOptions(intent);
            startListening();
        } else if (ACTION_SET_OPTIONS.equals(action)) {
            applyOptions(intent);
        } else if (ACTION_OPEN_VIEW.equals(action)) {
            String view = intent.getStringExtra("view");
            startActivity(new Intent(this, ViewHostActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(ViewHostActivity.EXTRA_VIEW,
                            view == null || view.isEmpty() ? ViewHostActivity.VIEW_DEMO : view));
        } else if (ACTION_SET_ASR.equals(action)) {
            // adb 调试 / 自动化用：直接写入转录服务配置
            AsrConfig.save(this,
                    intent.getStringExtra(AsrConfig.EXTRA_URL),
                    intent.getStringExtra(AsrConfig.EXTRA_TOKEN),
                    intent.getStringExtra(AsrConfig.EXTRA_LANG),
                    intent.getBooleanExtra(AsrConfig.EXTRA_AUTO, AsrConfig.auto(this)));
            logger.log("ASR", "配置更新：" + AsrConfig.baseUrl(this)
                    + " 语言=" + AsrConfig.language(this) + " 自动=" + AsrConfig.auto(this));
            setStatus("转录服务已配置：" + AsrConfig.baseUrl(this));
        } else if (ACTION_SEND_TEXT.equals(action)) {
            String t = intent.getStringExtra("text");
            pushTextToBoard(t == null ? "" : t);
        } else if (ACTION_TRANSCRIBE.equals(action)) {
            String name = intent.getStringExtra("name");
            try {
                java.io.File dir = TranscriptStore.recordingsDir(this);
                java.io.File f = new java.io.File(dir, name == null ? "" : name);
                if (f.exists()) {
                    TranscriptQueue.get(this).enqueue(f, true);
                    logger.log("ASR", "手动入队：" + f.getName());
                } else {
                    logger.log("ASR", "手动入队失败，文件不存在：" + name);
                }
            } catch (Exception e) {
                logger.log("ASR", "手动入队异常：" + e);
            }
        } else if (ACTION_SET_INPUT.equals(action)) {
            String name = intent.getStringExtra("name");
            prefs().edit().putString(EXTRA_INPUT_NAME, name == null ? "" : name).apply();
            logger.log("REC", "输入设备偏好设为：" + (name == null || name.isEmpty() ? "自动" : name));
        } else if (ACTION_DISCARD.equals(action)) {
            if (recording) {
                discardOnStop = true;
                stopRecording();
            } else {
                // 取消比录音启动还早：挂起，等录音起来立刻丢弃
                pendingDiscard = true;
                logger.log("REC", "取消早于录音启动，挂起丢弃");
                handler.postDelayed(() -> pendingDiscard = false, 5000);
            }
        } else if (ACTION_CONNECT_HFP.equals(action)) {
            String mac = intent.getStringExtra("mac");
            try {
                ensureHeadsetProxy();
                BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
                BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
                if (ad == null || mac == null) {
                    logger.log("BT", "HFP 连接失败：参数缺失");
                } else {
                    BluetoothDevice dev = ad.getRemoteDevice(mac);
                    boolean ok = false;
                    String how = "proxy 为空";
                    if (headsetProxy != null) {
                        try {
                            java.lang.reflect.Method m = BluetoothHeadset.class
                                    .getMethod("connect", BluetoothDevice.class);
                            Object r = m.invoke(headsetProxy, dev);
                            ok = Boolean.TRUE.equals(r);
                            how = "反射调用";
                        } catch (Throwable t) {
                            how = "隐藏 API 不可用: " + t;
                        }
                    }
                    logger.log("BT", "主动连接 HFP " + mac + " → " + (ok ? "已发起" : "被拒绝")
                            + "（" + how + "）");
                }
            } catch (Exception e) {
                logger.log("BT", "HFP 连接异常：" + e);
            }
        } else if (ACTION_STOP_LISTENING.equals(action)) {
            stopListening();
        } else if (ACTION_TOGGLE.equals(action)) {
            toggleRecording();
        } else if (ACTION_START_RECORDING.equals(action)) {
            startRecording();
        } else if (ACTION_STOP_RECORDING.equals(action)) {
            stopRecording();
        } else if (ACTION_QUERY_STATUS.equals(action)) {
            broadcastStatus();
        } else if (ACTION_SIMULATE_MEDIA_KEY.equals(action)) {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "MEDIA_PLAY_PAUSE");
        } else if (ACTION_SIMULATE_MEDIA_PLAY.equals(action)) {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY, "MEDIA_PLAY");
        } else if (ACTION_SIMULATE_MEDIA_NEXT.equals(action)) {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT, "MEDIA_NEXT");
        } else if (ACTION_MEDIA_BUTTON_RECEIVED.equals(action) && intent != null) {
            logger.log("KEY", "广播路径收到媒体按键");
            sessionCallback.onMediaButtonEvent(intent);
        } else if (ACTION_CLEAR_LOG.equals(action)) {
            logger.clear();
            logger.log("LOG", "日志已清空");
            setStatus("日志已清空");
        } else if (intent == null && !listening && prefs().getBoolean(PREF_WAS_LISTENING, false)) {
            // START_STICKY 重启（intent=null）：恢复监听，避免服务变成没有通知的僵尸。
            logger.log("SERVICE", "服务被系统重启，恢复监听");
            startListening();
        }
        return START_STICKY;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    /** MediaSession 可能因为服务重启/延迟回调而暂时为空，用到时兜底创建。 */
    private void ensureSession() {
        if (mediaSession != null) return;
        try {
            mediaSession = new MediaSession(this, "PersonalAudioAgent");
            mediaSession.setCallback(sessionCallback);
            mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            mediaSession.setActive(true);
            Log.w(TAG, "MediaSession 为空，已重建");
        } catch (Exception e) {
            Log.w(TAG, "重建 MediaSession 失败", e);
        }
    }

    private void startListening() {
        if (listening) {
            broadcastStatus();
            return;
        }
        listening = true;
        prefs().edit().putBoolean(PREF_WAS_LISTENING, true).apply();
        logger.log("SERVICE", "开始监听；当前耳机=" + BluetoothMonitor.getLastDeviceInfo());

        // Claim the media-button route: register a MediaButtonReceiver and take
        // audio focus so the system routes headset keys to our MediaSession instead
        // of a music app that happens to be playing.
        ensureSession();
        try {
            Intent mbrIntent = new Intent(this, MediaButtonReceiver.class);
            PendingIntent mbrPi = PendingIntent.getBroadcast(
                    this, 0, mbrIntent, PendingIntent.FLAG_IMMUTABLE);
            // MediaSession 的 setMediaButtonReceiver 就是现代（API 21+）唯一有效的注册方式；
            // AudioManager.registerMediaButtonEventReceiver 已废弃且是空实现，去掉了。
            if (mediaSession != null) mediaSession.setMediaButtonReceiver(mbrPi);
            // 默认：只 duck，不影响你听歌；开启「独占媒体键」后改成 GAIN，让其他播放器暂停
            audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                    exclusiveFocus() ? AudioManager.AUDIOFOCUS_GAIN
                            : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            Log.d(TAG, "media button receiver registered + audio focus");
        } catch (Exception e) {
            Log.w(TAG, "failed to claim media button route", e);
        }

        mediaSession.setActive(true);
        ensureBleMic();
        // 音量滚轮翻页：独立于"绑定设备"，只要在监听就轮询
        handler.removeCallbacks(pageRotator);
        handler.postDelayed(pageRotator, 5000);
        startSilentPlayback();
        updatePlaybackState();
        startPlaybackStateKeeper();
        try {
            registerScreenReceiver();
            handler.removeCallbacks(sessionHeartbeat);
            /* 5 秒一次：心跳里带 BLE 自愈检查，别让刚启动时等 60 秒 */
            handler.postDelayed(sessionHeartbeat, 5_000);
        } catch (Exception e) {
            logger.log("SLEEP", "注册屏幕接收器失败：" + e);
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                            | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } catch (Exception e) {
            Log.e(TAG, "startForeground failed", e);
            logger.log("SERVICE", "startForeground 失败: " + e);
        }
        setStatus("监听中 · 耳机键=[" + inputLabel() + "]，板子 KEYA=[板子麦]");
    }

    /** 默认输入的口语化名称，用于通知栏和状态。 */
    private String inputLabel() {
        if (useBleMic) return "板子麦";
        if (useScoMic) return "耳机麦";
        return "手机麦";
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent piOpen = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent piToggle = PendingIntent.getService(this, 1,
                new Intent(this, AudioService.class)
                        .setAction(recording ? ACTION_STOP_RECORDING : ACTION_START_RECORDING),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent piStop = PendingIntent.getService(this, 2,
                new Intent(this, AudioService.class).setAction(ACTION_STOP_LISTENING), PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        String idleTitle = "等待耳机按键";
        String idleText = "耳机键 / 板子 KEYA 开始录音 · 默认：" + inputLabel();
        b.setSmallIcon(recording ? android.R.drawable.ic_btn_speak_now : android.R.drawable.ic_media_play)
                .setContentTitle(recording ? "正在录音" : idleTitle)
                .setContentText(recording
                        ? (currentFile == null ? "" : currentFile.getName())
                        + (effectiveSilenceStopMs() > 0
                                ? " · 静音 " + (effectiveSilenceStopMs() / 1000) + " 秒自动停止（或点这里）"
                                : " · 按耳机键或点「停止并保存」")
                        : idleText)
                .setContentIntent(piOpen)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(recording ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        recording ? "停止并保存" : "手动录音", piToggle)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "退出监听", piStop);
        if (recording) {
            b.setUsesChronometer(true)
                    .setShowWhen(true)
                    .setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - recordStartElapsed));
        } else {
            b.setUsesChronometer(false).setShowWhen(false);
        }
        return b.build();
    }

    private void refreshNotification() {
        if (!listening) return;
        try {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                    .notify(NOTIFICATION_ID, buildNotification());
        } catch (Exception e) {
            Log.w(TAG, "refreshNotification failed", e);
        }
    }

    private void loadOptions() {
        SharedPreferences p = prefs();
        useScoMic = p.getBoolean(EXTRA_USE_SCO_MIC, false);
        autoStopMs = p.getLong(EXTRA_AUTO_STOP_MS, DEFAULT_AUTO_STOP_MS);
        silenceStopMs = p.getLong(EXTRA_SILENCE_STOP_MS, -1);
        useBleMic = p.getBoolean(EXTRA_USE_BLE_MIC, false);
    }

    private void saveOptions() {
        prefs().edit()
                .putBoolean(EXTRA_USE_SCO_MIC, useScoMic)
                .putLong(EXTRA_AUTO_STOP_MS, autoStopMs)
                .putLong(EXTRA_SILENCE_STOP_MS, silenceStopMs)
                .putBoolean(EXTRA_USE_BLE_MIC, useBleMic)
                .apply();
    }

    private void applyOptions(Intent intent) {
        if (intent == null) return;
        if (intent.hasExtra(EXTRA_USE_SCO_MIC)) {
            useScoMic = intent.getBooleanExtra(EXTRA_USE_SCO_MIC, useScoMic);
        }
        if (intent.hasExtra(EXTRA_AUTO_STOP_MS)) {
            long ms = intent.getLongExtra(EXTRA_AUTO_STOP_MS, autoStopMs);
            if (ms >= 5000) autoStopMs = ms;
        }
        if (intent.hasExtra(EXTRA_SILENCE_STOP_MS)) {
            long ms = intent.getLongExtra(EXTRA_SILENCE_STOP_MS, silenceStopMs);
            if (ms >= 0) silenceStopMs = ms;
        }
        if (intent.hasExtra(EXTRA_INPUT_NAME)) {
            String in = intent.getStringExtra(EXTRA_INPUT_NAME);
            prefs().edit().putString(EXTRA_INPUT_NAME, in == null ? "" : in).apply();
        }
        if (intent.hasExtra(EXTRA_USE_BLE_MIC)) {
            useBleMic = intent.getBooleanExtra(EXTRA_USE_BLE_MIC, useBleMic);
            if (useBleMic) useScoMic = false;
        }
        /* 连接保持常驻：即使默认麦克风切成手机麦，板子按键也要能随时用 */
        String bleMac = prefs().getString(EXTRA_BLE_MAC, "");
        if (bleMac == null || bleMac.isEmpty()) {
            if (bleMic != null) {
                bleMic.close();
                bleMic = null;
            }
        } else {
            ensureBleMic();
        }
        saveOptions();
        logger.log("SERVICE", "录音选项：BLE麦=" + useBleMic + "，耳机麦=" + useScoMic
                + "，自动停止=" + autoStopMs + "ms");
        setStatus(useBleMic ? "蓝牙麦模式（BLE）" : (useScoMic ? "耳机麦模式（SCO）" : "手机麦模式（默认）"));
    }

    /**
     * 播放状态 + 静音音频流必须同时成立：
     *  - HyperOS 只有在「有活跃播放会话」时才会把耳机键路由给本 App；
     *  - 蓝牙栈对 PAUSE 有 "music not playing" 过滤，要求 A2DP 真的在出声；
     *  - 所以空闲和录音都报告 PLAYING，并始终挂着一路流式静音轨（见 startSilentPlayback）。
     * 三者（MediaSession 状态 / A2DP 实际播放 / 耳机按键）必须一致，否则按键会被丢掉。
     */
    /** 在手表/车机的媒体卡片上显示一条临时状态，ms 毫秒后恢复"待命中"。 */
    private void setSessionStatus(String title, String sub, long ms) {
        sessionTitle = title;
        sessionSub = sub;
        sessionStatusUntil = SystemClock.elapsedRealtime() + ms;
        updatePlaybackState();
        // 到点再刷一次，让卡片自动回到"待命中"
        handler.postDelayed(this::updatePlaybackState, ms + 200);
    }

    private String artKey;
    private Bitmap artCache;

    /** 用代码画一张封面图（320×320）：文字 + 纯色底，缓存避免每 5 秒重建。 */
    private Bitmap artFor(String big, String small, int bg) {
        String key = big + "|" + small + "|" + bg;
        if (key.equals(artKey) && artCache != null) return artCache;
        int size = 320;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(bg);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(big.length() > 2 ? 58 : 96);
        c.drawText(big, size / 2f, size * 0.54f, p);
        p.setTypeface(Typeface.DEFAULT);
        p.setTextSize(26);
        p.setColor(0xCCFFFFFF);
        c.drawText(small, size / 2f, size * 0.72f, p);
        artKey = key;
        artCache = bmp;
        return bmp;
    }

    private void updatePlaybackState() {
        if (mediaSession == null) return;
        long now = SystemClock.elapsedRealtime();
        PlaybackState.Builder b = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_STOP);
        // 状态跟"是否在录音"绑定，这样控制端（华为手表的音乐卡片、AVRCP 播放状态）能双向同步：
        //   空闲 = PAUSED  → 手表显示「播放」，按一下发 PLAY  → 我们开始录
        //   录音中 = PLAYING → 手表显示「暂停」，按一下发 PAUSE → 我们停止
        // 静音音频流仍然一直播（那才是保 A2DP 路由的东西），只是会话状态不再谎报"在播放"。
        // 如实反映状态：待命 = PAUSED（手表显示 ▶），录音 = PLAYING（显示 ⏸）。
        // 代价：待命时手表会禁用上一首/下一首 —— 但那两个键本来就只在录音中有意义。
        long pos = recording ? Math.max(0, now - recordStartElapsed) : 0;
        b.setState(recording ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                pos, recording ? 1.0f : 0.0f, now);
        mediaSession.setPlaybackState(b.build());

        // 把状态写进媒体元数据：手表/车机的音乐卡片会直接显示这两行字
        String title, artist;
        if (recording) {
            title = "正在录音…";
            artist = "暂停=保存 · 上一首=撤回" + (currentFile == null ? "" : " · " + currentFile.getName());
        } else if (sessionTitle != null && now < sessionStatusUntil) {
            title = sessionTitle;
            artist = sessionSub;
        } else {
            title = "待命中 · 按一下开始";
            artist = "AudioAgent · 上一首 = 撤回刚才那段";
        }
        // 封面图 = 我们自己画的"界面"：手表/车机卡片中间那张图会显示它
        Bitmap art;
        if (recording) {
            art = artFor("REC", ((pos / 1000) % 3600) + "s", 0xFF7A1F1F);
        } else if (sessionTitle != null && now < sessionStatusUntil) {
            String big = sessionTitle.startsWith("已撤回") ? "撤回"
                    : sessionTitle.startsWith("已记录") ? "OK"
                    : sessionTitle.startsWith("待命中") ? "待命" : "·";
            int bg = sessionTitle.startsWith("已记录") ? 0xFF14402A
                    : sessionTitle.startsWith("已撤回") ? 0xFF3A2A14 : 0xFF1B2432;
            art = artFor(big, clip(sessionTitle, 8), bg);
        } else {
            art = artFor("待命", "按一下开始", 0xFF16202E);
        }
        MediaMetadata md = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "AudioAgent")
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                .putBitmap(MediaMetadata.METADATA_KEY_ART, art)
                .build();
        mediaSession.setMetadata(md);
    }

    /** Periodically refresh the playback state so the ROM keeps us as the media button session. */
    private void startPlaybackStateKeeper() {
        if (playbackKeeper != null) return;
        playbackKeeper = new Runnable() {
            @Override
            public void run() {
                if (!listening) return;
                updatePlaybackState();
                handler.postDelayed(this, PLAYBACK_KEEPER_MS);
            }
        };
        handler.post(playbackKeeper);
    }

    /**
     * Dispatch one media key through the system router. Used to reproduce the exact
     * keycode a real headset sends (e.g. RealMe double tap = MEDIA_PLAY / 126).
     */
    private void dispatchMediaKey(int keyCode, String name) {
        if (!listening) startListening();
        logger.log("KEY", "测试派发 " + name + "（当前录音=" + recording + "）");
        android.view.KeyEvent down = new android.view.KeyEvent(
                KeyEvent.ACTION_DOWN, keyCode);
        android.view.KeyEvent up = new android.view.KeyEvent(
                KeyEvent.ACTION_UP, keyCode);
        audioManager.dispatchMediaKeyEvent(down);
        audioManager.dispatchMediaKeyEvent(up);
        Log.d(TAG, "dispatched test " + name);
    }

    private void toggleRecording() {
        toggleRecording(SRC_DEFAULT);
    }

    /** source：SRC_BLE 表示这次想用板子麦（板子按键触发时用）。 */
    private void toggleRecording(int source) {
        long wall = SystemClock.uptimeMillis();
        if (wall - lastKeyTime < KEY_DEBOUNCE_MS) {
            logger.log("KEY", "按键过快，防抖忽略（距上次 " + (wall - lastKeyTime) + "ms）");
            return;
        }
        lastKeyTime = wall;
        logger.log("KEY", "执行切换录音（当前" + (recording ? "录音中→停止" : "空闲→开始") + "）");
        if (recording) {
            pendingSource = SRC_DEFAULT;
            stopRecording();
        } else {
            pendingSource = source;
            if (!startRecording()) {
                pendingSource = SRC_DEFAULT;
                feedbackNoop("开始失败");
            }
        }
    }

    private boolean startRecording() {
        if (!listening) startListening();
        if (recording) return false;
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            setStatus("缺少录音权限");
            logger.log("REC", "开始录音失败：缺少 RECORD_AUDIO 权限");
            return false;
        }

        int src = pendingSource;
        pendingSource = SRC_DEFAULT;
        if (src == SRC_BLE) {
            logger.log("REC", "本次由板子按键触发 → 用板子麦");
            return startBleRecording();
        }
        if (useBleMic) {
            return startBleRecording();
        }

        boolean wantSco = useScoMic;
        // 录音时独占音频焦点：把其他播放器（QQ 音乐等）暂停掉。
        // 两个作用：① 外放的音乐不会被麦克风录进去污染转写；② 我们成为"正在播放"的会话，
        // 手表/耳机的媒体键才可能分派到我们这里。
        try {
            audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN);
            logger.log("REC", "独占音频焦点（其他播放器会被暂停）");
        } catch (Exception e) {
            Log.w(TAG, "requestAudioFocus(GAIN) failed", e);
        }

        logger.log("REC", "请求开始录音；耳机=" + BluetoothMonitor.getLastDeviceInfo()
                + "；模式=" + (wantSco ? "耳机麦(SCO)" : "手机麦"));
        if (!wantSco) {
            // 手机麦克风模式：不建立 SCO 通话链路。SCO 会让耳机从 A2DP 切到 HFP，
            // 部分耳机（如 realme Buds Clip）通话链路上不再发媒体键。
            logger.log("REC", "手机麦克风模式：不启动 SCO，保留耳机按键通道");
            return reallyStartRecording(false);
        }
        // B2：没有任何已连接的 HFP 设备时，等 SCO 只会白等 1~3 秒（用户感觉"按钮迟钝"）。
        // 直接走手机麦，立刻开始录音。
        if (connectedHfpDevice() == null) {
            logger.log("REC", "没有已连接的蓝牙耳机，跳过 SCO，直接用手机麦");
            return reallyStartRecording(false);
        }
        setStatus("正在连接蓝牙 SCO…");
        // 不切 MODE_IN_COMMUNICATION：通话模式会让蓝牙栈屏蔽耳机媒体键。
        logger.log("REC", "保持音频模式=" + audioManager.getMode() + "（不切通话模式，保留媒体键）");
        try {
            audioManager.startBluetoothSco();
        } catch (Exception e) {
            Log.w(TAG, "startBluetoothSco failed", e);
        }
        scoPending = true;
        scoFallback = () -> {
            if (scoPending) {
                scoPending = false;
                logger.log("REC", "SCO 3秒未连接，回退到默认输入（非耳机麦克风）");
                reallyStartRecording(false);
            }
        };
        handler.postDelayed(scoFallback, 3000);
        return true;
    }

    private final BleMicClient.Listener bleListener = new BleMicClient.Listener() {
        @Override
        public void onConnected() {
            bleMicConnected = true;
            broadcastStatus();
            logger.log("BLE", "麦克风已连接");
            if (!recording) {
                setStatus("监听中 · 蓝牙麦已连接，按板子 KEYA 开始录音");
            }
        }

        @Override
        public void onDisconnected() {
            bleMicConnected = false;
            broadcastStatus();
            logger.log("BLE", "麦克风断开");
            if (listening && useBleMic) scheduleBleReconnect();
        }

        @Override
        public void onStatus(int batteryMv, int streaming) {
            // 电量还没对上，先不用
        }

        @Override
        public void onButton(int id) {
            // G5 短按/长按：短视频翻页。板子只发事件，手势由无障碍服务注入。
            if (id == BleMicClient.KEY_NEXT_VIDEO || id == BleMicClient.KEY_PREV_VIDEO) {
                handler.post(() -> swipeVideo(id == BleMicClient.KEY_NEXT_VIDEO));
                return;
            }
            if (id != 0) return; /* 其余只处理 KEYA */
            logger.log("BLE", "板子 KEYA 按下 -> " + (recording ? "停止录音" : "用板子麦开始录音"));
            handler.post(() -> toggleRecording(SRC_BLE));
        }
    };

    /** G5 翻页：真正的手势派发在 RemoteKeyService，这里只做日志和"没开无障碍"的一次性提醒。 */
    private void swipeVideo(boolean next) {
        if (RemoteKeyService.swipe(next)) return;
        if (!RemoteKeyService.isEnabled() && !warnedNoA11y) {
            warnedNoA11y = true;
            logger.log("BLE", "板子翻页键无效：无障碍服务「板子翻页键」没开");
            setSessionStatus("翻页键未启用", "设置 → 无障碍 → 板子翻页键", 6000);
        }
    }

    private boolean warnedNoA11y;

    /**
     * 板子补发的离线录音。
     *
     * 板子在没连上手机的时候自己录到 flash，连上后按顺序推过来：
     * QUEUE_ITEM → 开一个新的 wav，之后的音频帧都写进去，REPLAY_END → 收尾。
     * 每条独立成一个文件，走和正常录音一样的转录队列。
     */
    private final class BleReplaySink implements BleMicClient.ReplaySink {
        private WavWriter w;
        private File f;
        private int samples;
        private int idx = -1;

        @Override
        public void onQueueItem(int itemIdx, int total, int durSec, long epoch) {
            close(false);
            File dir = new File(getExternalFilesDir(null), "recordings");
            if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
                    .format(new Date(epoch > 0 ? epoch * 1000L : System.currentTimeMillis()));
            f = new File(dir, "offline_" + stamp + "_" + itemIdx + ".wav");
            try {
                w = new WavWriter(f, SAMPLE_RATE, 1, 16);
            } catch (Exception e) {
                Log.e(TAG, "补发 wav 创建失败", e);
                w = null;
            }
            samples = 0;
            idx = itemIdx;
            logger.log("BLE", "板子补发第 " + (itemIdx + 1) + " 条，共 " + total
                    + " 条，约 " + durSec + " 秒");
            handler.post(() -> setSessionStatus("收到离线录音",
                    "第 " + (itemIdx + 1) + " 条 · " + durSec + " 秒", 8000));
        }

        @Override
        public void onReplayFrame(short[] pcm) {
            if (w == null) return;
            try {
                w.write(pcm, pcm.length);
                samples += pcm.length;
            } catch (Exception e) {
                Log.w(TAG, "补发写盘失败", e);
            }
        }

        @Override
        public void onReplayEnd(int itemIdx) {
            close(true);
        }

        private void close(boolean enqueue) {
            if (w != null) {
                try {
                    w.close();
                } catch (Exception e) {
                    Log.e(TAG, "补发 wav 关闭失败", e);
                }
            }
            w = null;
            File done = f;
            int n = samples;
            int itemIdx = idx;
            f = null;
            samples = 0;
            idx = -1;
            if (done == null) return;
            if (!enqueue || n < SAMPLE_RATE / 2) {
                logger.log("BLE", "补发第 " + (itemIdx + 1) + " 条太短（" + n + " 采样），丢弃");
                //noinspection ResultOfMethodCallIgnored
                done.delete();
                return;
            }
            int secs = n / SAMPLE_RATE;
            logger.log("BLE", "离线录音已保存 " + done.getName() + "（" + secs + " 秒）");
            handler.post(() -> setSessionStatus("离线录音 " + secs + " 秒", "转录中…", 30_000));
            try {
                if (AsrConfig.auto(getApplicationContext())) {
                    TranscriptQueue.get(getApplicationContext()).enqueue(done);
                }
            } catch (Exception e) {
                Log.w(TAG, "补发入队失败", e);
            }
        }
    }

    private final BleReplaySink replaySink = new BleReplaySink();

    /** 每 5 秒调一次：该连却没连就补一次（幂等，connect() 内部有闸门）。 */
    private void ensureBleMicIfNeeded() {
        if (!listening || !useBleMic) return;
        String mac = prefs().getString(EXTRA_BLE_MAC, "");
        if (mac == null || mac.isEmpty()) return;
        if (bleMic != null && bleMic.isConnected()) return;
        logger.log("BLE", "自愈：期望连接但没有，重试");
        ensureBleMic();
    }

    /** 待命时保持 BLE 连接；已经连着就什么都不做。 */
    private void ensureBleMic() {
        String mac = prefs().getString(EXTRA_BLE_MAC, "");
        if (mac == null || mac.isEmpty()) return;
        if (bleMic == null) {
            bleMic = new BleMicClient(this);
            bleMic.setReplaySink(replaySink);
        }
        if (bleMic.isConnected()) return;
        bleMic.connect(mac, bleListener);
    }

    private void scheduleBleReconnect() {
        if (bleReconnectScheduled) return;
        bleReconnectScheduled = true;
        handler.postDelayed(() -> {
            bleReconnectScheduled = false;
            if (listening && useBleMic) ensureBleMic();
        }, 2000);
    }

    /**
     * BLE 麦克风模式：连 Chain Captain，用它的 ES8311 采集。
     *
     * 和 AudioRecord 路径共用同一个 WavWriter 和 recordLoop，所以静音自动停、
     * 语音时长统计、转录入队这些行为完全一致。
     */
    private boolean startBleRecording() {
        String mac = prefs().getString(EXTRA_BLE_MAC, "");
        if (mac == null || mac.isEmpty()) {
            setStatus("还没绑定蓝牙麦（设置 → 录音输入设备）");
            logger.log("BLE", "没有绑定 MAC，无法开始");
            return false;
        }

        File dir = new File(getExternalFilesDir(null), "recordings");
        if (!dir.exists() && !dir.mkdirs()) {
            logger.log("REC", "创建录音目录失败: " + dir);
        }
        String name = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date())
                + ".wav";
        File file = new File(dir, name);
        WavWriter w;
        try {
            w = new WavWriter(file, SAMPLE_RATE, 1, 16);
        } catch (Exception e) {
            Log.e(TAG, "WavWriter failed", e);
            setStatus("创建文件失败");
            return false;
        }

        ensureBleMic();
        if (bleMic == null || !bleMic.isConnected()) {
            setStatus("正在连接蓝牙麦…");
            if (bleMic == null || !bleMic.awaitConnected(6000)) {
                logger.log("BLE", "6 秒内没连上 " + mac + "，放弃本次录音");
                setStatus("蓝牙麦未连接");
                try {
                    w.close();
                } catch (Exception ignored) {
                }
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                return false;
            }
        }

        // 板子开始推流（先开流再起线程，避免开头丢字）；先清掉上一轮的残留帧
        bleMic.flush();
        bleMic.sendCommand(BleMicClient.CMD_START, null);

        writer = w;
        currentFile = file;
        recording = true;
        recordStartElapsed = SystemClock.elapsedRealtime();
        recordSpeechMs = 0;
        recordSamples = 0;
        recordThread = new Thread(() -> recordLoop(bleMic, w), "AudioAgent-record-ble");
        recordThread.start();

        try {
            wakeLock.acquire(autoStopMs + 60_000L);
        } catch (Exception ignored) {
        }
        updatePlaybackState();
        feedbackStart();
        logger.log("REC", "开始写入 " + file.getName() + " 来源=BLE 麦克风 " + mac);
        setStatus("录音中 · " + file.getName());
        refreshNotification();

        autoStopRunnable = () -> {
            if (recording) {
                logger.log("REC", "达到自动停止时限（" + (autoStopMs / 1000) + "秒），自动保存并停止");
                stopRecording();
            }
        };
        handler.postDelayed(autoStopRunnable, autoStopMs);
        return true;
    }

    /** 屏幕是否亮着（用于区分"息屏时按键有没有到"）。 */
    private String screenTag() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isInteractive() ? "亮屏" : "息屏";
        } catch (Exception e) {
            return "?";
        }
    }

    /** 屏幕开关：息屏时保活并重新声明媒体会话，解决"息屏后手表说没在播放"。 */
    private void registerScreenReceiver() {
        if (screenReceiver != null) return;
        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                boolean off = Intent.ACTION_SCREEN_OFF.equals(intent.getAction());
                logger.log("SLEEP", (off ? "屏幕熄灭" : "屏幕点亮")
                        + "，静音轨=" + (silentTrack != null));
                if (off) {
                    try {
                        if (idleWakeLock != null && !idleWakeLock.isHeld()) {
                            idleWakeLock.acquire(8 * 60 * 60 * 1000L);
                        }
                    } catch (Exception ignored) {
                    }
                    if (silentTrack == null) startSilentPlayback();
                    try {
                        mediaSession.setActive(true);
                        updatePlaybackState();
                    } catch (Exception ignored) {
                    }
                } else {
                    try {
                        if (idleWakeLock != null && idleWakeLock.isHeld()) idleWakeLock.release();
                    } catch (Exception ignored) {
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, f);
    }

    /** 每 60 秒确认一次：会话还活跃、静音轨还在，否则重建。 */
    private final Runnable sessionHeartbeat = new Runnable() {
        @Override
        public void run() {
            if (!listening) return;
            try {
                if (silentTrack == null) {
                    logger.log("SLEEP", "心跳：静音轨丢了，重建");
                    startSilentPlayback();
                    updatePlaybackState();
                }
                mediaSession.setActive(true);
            } catch (Exception e) {
                logger.log("SLEEP", "心跳异常：" + e);
            }
            /* BLE 自愈：服务被系统重启、或漏掉断开回调时，靠这里把连接补回来 */
            try {
                ensureBleMicIfNeeded();
            } catch (Exception e) {
                logger.log("BLE", "自愈检查异常：" + e);
            }
            handler.postDelayed(this, 5_000);
        }
    };

    /** 当前是否有已连接的 HFP（通话音频）设备。 */
    private BluetoothDevice connectedHfpDevice() {
        try {
            ensureHeadsetProxy();
            if (headsetProxy == null) return null;
            java.util.List<BluetoothDevice> list = headsetProxy.getConnectedDevices();
            return list == null || list.isEmpty() ? null : list.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean reallyStartRecording(boolean viaSco) {
        if (recording) return false;
        if (scoPending) {
            scoPending = false;
            handler.removeCallbacks(scoFallback);
        }
        int bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (bufferSize <= 0) bufferSize = SAMPLE_RATE * 2;
        int source = viaSco ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                : MediaRecorder.AudioSource.MIC;

        AudioRecord rec;
        try {
            rec = new AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufferSize * 2);
        } catch (Exception e) {
            Log.e(TAG, "AudioRecord create failed", e);
            setStatus("录音初始化失败");
            logger.log("REC", "AudioRecord 创建失败: " + e.getMessage());
            return false;
        }
        if (viaSco) {
            String want = prefs().getString(EXTRA_INPUT_NAME, "");
            AudioDeviceInfo pick = null;
            java.util.List<String> seen = new java.util.ArrayList<>();
            for (AudioDeviceInfo d : audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                if (d.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) continue;
                String name = String.valueOf(d.getProductName());
                seen.add(name);
                if (pick == null) pick = d;
                if (want != null && !want.isEmpty() && name.contains(want)) {
                    pick = d;
                    break;
                }
            }
            if (pick != null) {
                rec.setPreferredDevice(pick);
                logger.log("REC", "首选输入设备=" + pick.getProductName()
                        + (want == null || want.isEmpty() ? "（自动）" : "（按设置：" + want + "）"));
            } else {
                logger.log("REC", "未发现 BLUETOOTH_SCO 输入设备（可选：" + seen
                        + "），声音可能来自手机麦克风");
            }
        }
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            setStatus("录音初始化失败");
            logger.log("REC", "AudioRecord 未初始化，放弃本次录音");
            return false;
        }

        File dir = new File(getExternalFilesDir(null), "recordings");
        if (!dir.exists() && !dir.mkdirs()) {
            logger.log("REC", "创建录音目录失败: " + dir);
        }
        String name = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date()) + ".wav";
        File file = new File(dir, name);
        WavWriter w;
        try {
            w = new WavWriter(file, SAMPLE_RATE, 1, 16);
        } catch (Exception e) {
            Log.e(TAG, "WavWriter failed", e);
            rec.release();
            setStatus("创建文件失败");
            return false;
        }

        recorder = rec;
        writer = w;
        currentFile = file;
        recording = true;
        recordStartElapsed = SystemClock.elapsedRealtime();
        if (pendingDiscard) {
            pendingDiscard = false;
            discardOnStop = true;
            logger.log("REC", "命中挂起的取消：本次录音立即丢弃");
            handler.postDelayed(this::stopRecording, 300);
        }
        recordSpeechMs = 0;
        recordSamples = 0;
        try {
            rec.startRecording();
        } catch (Exception e) {
            Log.e(TAG, "startRecording failed", e);
            recording = false;
            recorder = null;
            writer = null;
            try { w.close(); } catch (Exception ignored) {}
            rec.release();
            setStatus("录音启动失败");
            return false;
        }
        recordThread = new Thread(() -> recordLoop(new PcmSource.AudioRecordSource(rec), w),
                "AudioAgent-record");
        recordThread.start();

        try {
            wakeLock.acquire(autoStopMs + 60_000L);
        } catch (Exception ignored) {
        }
        startSilentPlayback();
        updatePlaybackState();
        feedbackStart();
        logger.log("REC", "开始写入 " + file.getName() + " 来源=" + (viaSco ? "蓝牙SCO" : "默认输入")
                + (effectiveSilenceStopMs() > 0 ? "，静音 " + (effectiveSilenceStopMs() / 1000) + " 秒自动停止" : ""));
        setStatus("录音中 · " + file.getName());
        updatePlaybackState();
        refreshNotification();

        autoStopRunnable = () -> {
            if (recording) {
                logger.log("REC", "达到自动停止时限（" + (autoStopMs / 1000) + "秒），自动保存并停止");
                stopRecording();
            }
        };
        handler.postDelayed(autoStopRunnable, autoStopMs);
        return true;
    }

    private void recordLoop(PcmSource src, WavWriter w) {
        short[] buf = new short[2048];
        final long silenceLimit = effectiveSilenceStopMs();
        final long startTs = SystemClock.elapsedRealtime();
        /* 蓝牙麦断流看门狗：连不上却一直返回 0 时，3 秒就判定链路废了 */
        long lastDataTs = startTs;
        long silentSince = 0;
        long lastVadLogTs = 0;
        long speechMs = 0;
        while (recording) {
            int n;
            try {
                n = src.read(buf);
            } catch (Exception e) {
                Log.e(TAG, "PcmSource.read threw", e);
                break;
            }
            if (n > 0) {
                lastDataTs = SystemClock.elapsedRealtime();
                recordSamples += n;
                try {
                    w.write(buf, n);
                } catch (Exception e) {
                    Log.e(TAG, "write failed", e);
                    break;
                }
                // 语音时长必须一直统计：静音自动停止=0 时也要靠它决定要不要做转录
                long now = SystemClock.elapsedRealtime();
                int r = rms(buf, n);
                if (r > SPEECH_RMS) speechMs += n * 1000L / SAMPLE_RATE;
                if (silenceLimit > 0) {
                    if (now - startTs > lastVadLogTs + 2000) {
                        lastVadLogTs = now;
                        Log.d(TAG, "vad rms=" + r + " silentMs=" + (silentSince == 0 ? 0 : now - silentSince)
                                + " limit=" + silenceLimit);
                    }
                    if (r > SILENCE_RMS) {
                        silentSince = 0;
                    } else if (silentSince == 0) {
                        silentSince = now;
                    } else if (now - silentSince >= silenceLimit && now - startTs > 2000) {
                        logger.log("REC", "静音 " + (silenceLimit / 1000) + " 秒，自动停止并保存");
                        handler.post(this::stopRecording);
                        break;
                    }
                }
            } else if (n < 0) {
                Log.e(TAG, "AudioRecord.read error " + n);
                break;
            } else if (SystemClock.elapsedRealtime() - lastDataTs > 3000) {
                /* 源一直返回 0：BLE 链路断了但没收到断开回调（蓝牙开关重启常见） */
                logger.log("REC", "3 秒收不到音频数据，判定断流，结束本次录音");
                if (bleMic != null) {
                    BleMicClient dead = bleMic;
                    bleMic = null;
                    bleMicConnected = false;
                    try { dead.close(); } catch (Exception ignored) {}
                    if (listening && useBleMic) scheduleBleReconnect();
                }
                break;
            }
        }
        recordSpeechMs = speechMs;
        if (recording) handler.post(this::stopRecording);
    }

    private static int rms(short[] buf, int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) {
            long v = buf[i];
            sum += v * v;
        }
        return (int) Math.sqrt((double) sum / n);
    }

    /**
     * Stops recording. Cleanup (stopping/releasing AudioRecord, patching the WAV header)
     * runs on a worker thread so the main thread never blocks on join().
     */
    private boolean stopRecording() {
        if (!recording) return false;
        recording = false;
        lastStopTs = SystemClock.elapsedRealtime();
        // 录音期间是 GAIN，停了之后恢复到监听时的焦点策略
        try {
            if (listening) {
                audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                        exclusiveFocus() ? AudioManager.AUDIOFOCUS_GAIN
                                : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            } else {
                audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Exception ignored) {
        }
        if (autoStopRunnable != null) {
            handler.removeCallbacks(autoStopRunnable);
            autoStopRunnable = null;
        }
        final AudioRecord rec = recorder;
        final BleMicClient ble = bleMic;
        final WavWriter w = writer;
        final Thread th = recordThread;
        final File file = currentFile;
        final long durMs = SystemClock.elapsedRealtime() - recordStartElapsed;
        final boolean discard = discardOnStop;
        discardOnStop = false;
        recorder = null;
        writer = null;
        recordThread = null;

        // 不要在这里停掉静音轨：一旦 A2DP 挂起，蓝牙栈会把 AVRCP 状态改成 PAUSE，
        // 紧接着按下的 PAUSE 键会被 "music not playing" 过滤掉，表现为偶发「停不下来」。
        updatePlaybackState();
        feedbackStop();
        setStatus("正在保存…");
        refreshNotification();

        new Thread(() -> {
            try {
                if (rec != null) {
                    try { rec.stop(); } catch (Exception ignored) {}
                    try { rec.release(); } catch (Exception ignored) {}
                }
                if (ble != null) {
                    try { ble.stopStream(); } catch (Exception ignored) {}
                }
                if (th != null) {
                    try { th.join(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
                if (w != null) {
                    try { w.close(); } catch (Exception e) { Log.e(TAG, "close wav failed", e); }
                }
                try { audioManager.stopBluetoothSco(); } catch (Exception ignored) {}
            } finally {
                handler.post(() -> {
                    try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
                    long secs = Math.max(1, durMs / 1000);
                    if (discard) {
                        boolean gone = file != null && file.delete();
                        logger.log("REC", "撤回本次录音（未保存）: "
                                + (file == null ? "?" : file.getName()) + "，删除=" + gone);
                        setStatus("已撤回，未保存");
                        setSessionStatus("已撤回", "本次录音没有保存", 6000);
                        buzz(new long[]{0, 60, 80, 60});
                        return;
                    }
                    logger.log("REC", "停止录音并保存: " + (file == null ? "?" : file.getName())
                            + "，时长 " + secs + " 秒，采样 " + recordSamples
                            + "（等效 " + String.format(Locale.getDefault(), "%.1f", recordSamples * 1.0 / Math.max(1, durMs) * 1000) + " Hz）"
                            + (ble != null ? " 接受帧=" + ble.acceptedFrames() + " 迟到帧=" + ble.lateFrames()
                               + " 缺口=" + ble.gapFrames() + " 丢=" + ble.droppedFrames()
                               + " 入队采样=" + ble.samplesEnqueued() : ""));
                    setStatus("已保存 " + (file == null ? "?" : file.getName()) + "（" + secs + " 秒）");
                    refreshNotification();
                    // 阈值不能随录音时长无限放大：4 分半的录音里说 5 秒话，以前会被判"几乎无声"跳过
                    if (file != null) {
                        lastSavedFile = file;
                        lastSavedAt = System.currentTimeMillis();
                        lastSavedSecs = (int) Math.max(0, durMs / 1000);
                        final int savedSecs = lastSavedSecs;
                        statusBlockUntil = SystemClock.elapsedRealtime() + 12_000;
                        handler.post(() -> setSessionStatus("已保存 · " + savedSecs + " 秒",
                                "转录中…", 30_000));
                    }
                    if (file != null && recordSpeechMs < Math.max(400, Math.min(3000, durMs / 10))) {
                        logger.log("ASR", "录音几乎无声（语音 " + recordSpeechMs
                                + "ms），跳过转录以免产生幻觉文本: " + file.getName());
                    } else if (file != null && AsrConfig.auto(getApplicationContext())) {
                        logger.log("ASR", "录音结束（语音 " + recordSpeechMs + "ms），加入转录队列: "
                                + file.getName());
                        TranscriptQueue.get(getApplicationContext()).enqueue(file);
                    }
                });
            }
        }, "AudioAgent-save").start();
        return true;
    }

    /** 提示音 + 震动：用户必须能立刻知道按键生效了，否则会连按导致刚停又开。 */
    private void feedbackStart() {
        buzz(new long[]{0, 60});
        beep(ToneGenerator.TONE_PROP_BEEP);
    }

    private void feedbackStop() {
        buzz(new long[]{0, 50, 70, 50});
        beep(ToneGenerator.TONE_PROP_ACK);
    }

    /** 空操作（例如空闲时按了「下一首」）：长震一下，明确告诉用户没有状态变化。 */
    private void feedbackNoop(String what) {
        logger.log("KEY", "空操作: " + what);
        buzz(new long[]{0, 220});
    }

    private void buzz(long[] pattern) {
        try {
            if (vibrator == null || !vibrator.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1));
            } else {
                vibrator.vibrate(pattern, -1);
            }
        } catch (Exception e) {
            Log.w(TAG, "vibrate failed", e);
        }
    }

    private void beep(int tone) {
        try {
            if (toneGen == null) toneGen = new ToneGenerator(AudioManager.STREAM_MUSIC, 70);
            toneGen.startTone(tone, 150);
        } catch (Exception e) {
            Log.w(TAG, "tone failed", e);
        }
    }

    /**
     * 监听期间持续写入全 0 的 PCM（正常音量，所以不会被 AudioFlinger 标记成
     * mutedState=clientVolume，也就不会让 A2DP 输出被挂起）。
     *
     * 为什么必须这样：只 setActive(true) + 音频焦点不够——HyperOS 需要"真实音频输出"才把
     * media button session 指向本 App；而一旦 A2DP 被 suspend，蓝牙栈会把 AVRCP 内部状态
     * 改成 PAUSE，之后耳机的 PAUSE 键会被 "music not playing" 规则丢弃，表现为
     * 「能开始录音、按键停不下来」。数据全 0 所以听不到任何声音。
     */
    private void startSilentPlayback() {
        try {
            if (silentTrack != null) return;
            int bufSize = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (bufSize <= 0) bufSize = 3200;
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();
            final AudioTrack track = new AudioTrack(attrs, fmt, bufSize,
                    AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
            track.setVolume(1.0f);
            track.play();
            silentTrack = track;
            silentRunning = true;
            new Thread(() -> {
                short[] zeros = new short[512];
                while (silentRunning && silentTrack == track) {
                    if (track.write(zeros, 0, zeros.length) < 0) break;
                }
            }, "AudioAgent-silent").start();
            Log.d(TAG, "silent playback started (session " + track.getAudioSessionId() + ")");
        } catch (Exception e) {
            Log.w(TAG, "silent playback failed", e);
        }
    }

    private void stopSilentPlayback() {
        silentRunning = false;
        final AudioTrack t = silentTrack;
        silentTrack = null;
        if (t == null) return;
        try {
            t.stop();
        } catch (Exception ignored) {
        }
        try {
            t.release();
        } catch (Exception ignored) {
        }
    }

    private void releaseMediaButtonRoute() {
        try {
            audioManager.abandonAudioFocus(focusListener);
            stopSilentPlayback();
            if (mediaSession != null) mediaSession.setMediaButtonReceiver(null);
        } catch (Exception e) {
            Log.w(TAG, "release media button route failed", e);
        }
    }

    /** 释放监听态资源：定时器、媒体键路由、各类广播接收器。可重复调用。 */
    private void teardown() {
        if (playbackKeeper != null) {
            handler.removeCallbacks(playbackKeeper);
            playbackKeeper = null;
        }
        if (scoFallback != null) {
            handler.removeCallbacks(scoFallback);
            scoFallback = null;
        }
        if (mediaSession != null) {
            mediaSession.setActive(false);
            releaseMediaButtonRoute();
        }
        unregisterQuietly(scoReceiver);
        unregisterQuietly(volumeReceiver);
        unregisterQuietly(btMonitor);
        unregisterQuietly(btStateReceiver);
        if (bleMic != null) {
            bleMic.close();
            bleMic = null;
        }
        bleMicConnected = false;
    }

    private void stopListening() {
        stopRecording();
        listening = false;
        prefs().edit().putBoolean(PREF_WAS_LISTENING, false).apply();
        handler.removeCallbacks(sessionHeartbeat);
        try {
            if (screenReceiver != null) {
                unregisterReceiver(screenReceiver);
                screenReceiver = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (idleWakeLock != null && idleWakeLock.isHeld()) idleWakeLock.release();
        } catch (Exception ignored) {
        }
        teardown();
        logger.log("SERVICE", "停止监听");
        stopForeground(STOP_FOREGROUND_REMOVE);
        setStatus("已停止监听");
        stopSelf();
    }

    /** 静音自动停止的实际生效值。 */
    /** 是否待命时独占音频焦点（直接读配置，改了立即生效）。 */
    private boolean exclusiveFocus() {
        return prefs().getBoolean(EXTRA_EXCLUSIVE_FOCUS, false);
    }

    private long effectiveSilenceStopMs() {
        long v = silenceStopMs >= 0 ? silenceStopMs : (useScoMic ? 15000 : 15000);
        return v;
    }

    private void setStatus(String s) {
        lastStatus = s;
        broadcastStatus();
    }

    private void broadcastStatus() {
        Intent i = new Intent(ACTION_STATUS).setPackage(getPackageName());
        i.putExtra("status", lastStatus);
        i.putExtra("recording", recording);
        i.putExtra("listening", listening);
        i.putExtra("file", currentFile == null ? "" : currentFile.getAbsolutePath());
        i.putExtra("btDevice", BluetoothMonitor.getLastDeviceInfo());
        i.putExtra("useScoMic", useScoMic);
        i.putExtra("useBleMic", useBleMic);
        i.putExtra("bleMic", bleMicConnected);
        i.putExtra("autoStopMs", autoStopMs);
        i.putExtra("silenceStopMs", effectiveSilenceStopMs());
        i.putExtra("lastKey", lastKeyInfo);
        i.putExtra("keyCount", keyCount);
        i.putExtra("logPath", EventLogger.get(this).getFile().getAbsolutePath());
        sendBroadcast(i);
    }

    @Override
    public void onDestroy() {
        try {
            stopRecording();
            teardown();
            if (mediaSession != null) {
                mediaSession.release();
                mediaSession = null;
            }
            if (toneGen != null) {
                toneGen.release();
                toneGen = null;
            }
            logger.log("SERVICE", "服务销毁");
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
