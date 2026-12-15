package com.example.helloworld;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 连 Chain Captain 的 BLE 麦克风。
 *
 * 生命周期：待命时就连着（为了能收到板子按键事件），录音时只是多开一个流，
 * 录完发 STOP 但连接保留。断开后由 {@link AudioService} 决定要不要重连。
 *
 * 协议见 firmware/main/main.c 顶部注释：
 *   [0] seq [1] len [2] codec [3] flags [4..5] pred [6] index [7] - + payload
 */
final class BleMicClient implements PcmSource {

    private static final String TAG = "BleMic";

    static final UUID SVC = UUID.fromString("6d69632d-0001-4d35-5354-414700000000");
    static final UUID CH_AUDIO = UUID.fromString("6d69632d-0001-4d35-5354-414700000001");
    static final UUID CH_CTRL = UUID.fromString("6d69632d-0001-4d35-5354-414700000002");
    static final UUID CH_STATUS = UUID.fromString("6d69632d-0001-4d35-5354-414700000003");
    static final UUID CH_EVENT = UUID.fromString("6d69632d-0001-4d35-5354-414700000004");
    /** 手机 → 板子的文本通道（转录结果上屏） */
    static final UUID CH_TEXT = UUID.fromString("6d69632d-0001-4d35-5354-414700000005");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    static final int CMD_START = 0x01;
    static final int CMD_STOP = 0x02;
    static final int CMD_GAIN = 0x03;
    static final int CMD_CODEC = 0x04;
    /** 自报名字，板子屏幕会显示"当前送给谁" */
    static final int CMD_HELLO = 0x20;

    static final int EVT_BUTTON = 0x01;
    /** 0 = 录音开关，6 = 下一个视频，7 = 上一个视频（G5 短按/长按） */
    static final int KEY_REC_TOGGLE = 0;
    static final int KEY_NEXT_VIDEO = 6;
    static final int KEY_PREV_VIDEO = 7;

    /* ---- 板端录音队列（断线补发） ---- */
    static final int CMD_SET_TIME = 0x05;
    static final int CMD_QUEUE_ACK = 0x06;
    static final int CMD_QUEUE_DELETE = 0x07;
    static final int CMD_QUEUE_REPLAY = 0x08;
    static final int EVT_QUEUE_ITEM = 0x03;
    static final int EVT_REPLAY_BEGIN = 0x04;
    static final int EVT_REPLAY_END = 0x05;
    static final int AUDIO_FLAG_REPLAY = 0x02;

    private static final int CODEC_RAW8K = 0;
    private static final int CODEC_ADPCM16K = 1;

    /** 20ms @16k = 320 采样；抖动缓冲最多存 1 秒。 */
    private static final int QUEUE_FRAMES = 50;

    /** 板子补发的历史录音（没连上时它自己录的）。 */
    interface ReplaySink {
        /** 一条新录音要来了：epoch 单位秒，板子没时间就是 0。 */
        void onQueueItem(int idx, int total, int durSec, long epoch);

        /** 一帧 PCM（16kHz mono）。注意在 BLE 回调线程上。 */
        void onReplayFrame(short[] pcm);

        /** 这条发完了。 */
        void onReplayEnd(int idx);
    }

    interface Listener {
        void onConnected();

        void onDisconnected();

        void onStatus(int batteryMv, int streaming);

        /** 板子上的按键。id：0=KEYA 1=KEYB 2=KEYC */
        void onButton(int id);
    }

    private final Context app;
    private final ArrayBlockingQueue<short[]> queue = new ArrayBlockingQueue<>(QUEUE_FRAMES);
    private final AdpcmDecoder decoder = new AdpcmDecoder();
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic ctlChar;
    private BluetoothGattCharacteristic textChar;
    private BluetoothGattCharacteristic eventChar;
    private Listener listener;
    private ReplaySink replaySink;
    private volatile int replayIndex = -1;
    private volatile long replayFrames = 0;
    private volatile boolean newCallbackActive;
    /** 正在建连（防止 applyOptions + startListening 各调一次 connect，开出两条连接） */
    private volatile boolean connecting;
    private boolean audioSubscribed;
    private boolean eventSubscribed;
    private int lastSeq = -1;
    private volatile int droppedFrames;
    private volatile int gapFrames;
    private long fpsWindowStart = System.currentTimeMillis();
    private int fpsCount;
    private int dupFrames;
    private volatile int acceptedFrames;
    private volatile int lateFrames;
    private volatile long samplesEnqueued;

    BleMicClient(Context context) {
        this.app = context.getApplicationContext();
    }

    // ---------------------------------------------------------------- 扫描

    interface ScanListener {
        void onFound(BluetoothDevice device, String name, int rssi);

        void onScanTimeout();
    }

    static boolean hasScanPermission(Context c) {
        if (Build.VERSION.SDK_INT < 31) {
            return c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN)
                == PackageManager.PERMISSION_GRANTED;
    }

    static BluetoothAdapter adapter(Context c) {
        BluetoothManager bm = (BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm == null ? null : bm.getAdapter();
    }

    /** 只扫带我们 Service UUID 的设备，扫 ms 毫秒后回调超时。 */
    static void scan(Context context, long ms, ScanListener l) {
        final Context c = context.getApplicationContext();
        final BluetoothAdapter a = adapter(c);
        if (a == null || !a.isEnabled()) {
            EventLogger.get(c).log("BLE", "蓝牙未开启，无法扫描");
            l.onScanTimeout();
            return;
        }
        if (!hasScanPermission(c)) {
            EventLogger.get(c).log("BLE", "缺少扫描权限（BLUETOOTH_SCAN / 位置）");
            l.onScanTimeout();
            return;
        }
        final BluetoothLeScanner scanner = a.getBluetoothLeScanner();
        if (scanner == null) {
            l.onScanTimeout();
            return;
        }

        final List<ScanFilter> filters = new ArrayList<>();
        filters.add(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(SVC)).build());
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();

        final ScanCallback cb = new ScanCallback() {
            @Override
            public void onScanResult(int type, ScanResult result) {
                String name = null;
                try {
                    name = result.getDevice().getName();
                } catch (SecurityException ignored) {
                }
                l.onFound(result.getDevice(), name, result.getRssi());
            }

            @Override
            public void onScanFailed(int errorCode) {
                EventLogger.get(c).log("BLE", "扫描失败 code=" + errorCode);
                l.onScanTimeout();
            }
        };

        try {
            scanner.startScan(filters, settings, cb);
        } catch (SecurityException e) {
            l.onScanTimeout();
            return;
        }
        EventLogger.get(c).log("BLE", "开始扫描（" + ms + "ms）");

        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.postDelayed(() -> {
            try {
                scanner.stopScan(cb);
            } catch (Exception ignored) {
            }
            l.onScanTimeout();
        }, ms);
    }

    // ---------------------------------------------------------------- 连接

    void connect(String mac, Listener l) {
        this.listener = l;
        closed.set(false);
        if (connected.get() || connecting) {
            return; /* 已经连着 / 正在连，别再开第二条 */
        }
        BluetoothAdapter a = adapter(app);
        if (a == null || !a.isEnabled()) {
            EventLogger.get(app).log("BLE", "蓝牙未开启");
            return;
        }
        BluetoothDevice dev;
        try {
            dev = a.getRemoteDevice(mac);
        } catch (Exception e) {
            EventLogger.get(app).log("BLE", "MAC 无效: " + mac);
            return;
        }
        EventLogger.get(app).log("BLE", "连接 " + mac);
        /* 先把上一条 GATT 关干净，否则重连会在系统里堆出多条 LE 连接，
         * 通知可能发到废链路，表现为"按键没反应"。 */
        if (gatt != null) closeQuietly();
        connecting = true;
        gatt = connectCompat(app, dev, callback);
        if (gatt == null) {
            connecting = false;
            EventLogger.get(app).log("BLE", "connectGatt 返回 null，稍后重试");
            return;
        }
        /* 建连看门狗：10 秒还没连上就允许下次重试，避免卡在 connecting */
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (!connected.get()) connecting = false;
        }, 10_000);
    }

    /** 等连接建立（最多 ms 毫秒）。 */
    boolean awaitConnected(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (connected.get()) return true;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return connected.get();
    }

    private static BluetoothGatt connectCompat(Context c, BluetoothDevice d, BluetoothGattCallback cb) {
        if (Build.VERSION.SDK_INT >= 26) {
            return d.connectGatt(c, false, cb, BluetoothDevice.TRANSPORT_LE);
        }
        return d.connectGatt(c, false, cb);
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connecting = false;
                EventLogger.get(app).log("BLE", "已连接，发现服务…");
                g.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connecting = false;
                connected.set(false);
                audioSubscribed = false;
                eventSubscribed = false;
                EventLogger.get(app).log("BLE", "断开，丢帧=" + droppedFrames + " 缺口=" + gapFrames);
                if (listener != null) listener.onDisconnected();
                closeQuietly();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                EventLogger.get(app).log("BLE", "服务发现失败 status=" + status);
                return;
            }
            BluetoothGattService svc = g.getService(SVC);
            if (svc == null) {
                EventLogger.get(app).log("BLE", "没找到音频服务，设备固件不对？");
                g.disconnect();
                return;
            }
            ctlChar = svc.getCharacteristic(CH_CTRL);
            eventChar = svc.getCharacteristic(CH_EVENT);
            textChar = svc.getCharacteristic(CH_TEXT);
            g.requestMtu(247);
            /* 高优先级连接 = 更短的连接间隔（11.25ms 档），
             * 实时流的抖动和离线录音补发的吞吐都靠它。失败无所谓。 */
            try {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
            } catch (Exception ignored) {
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            EventLogger.get(app).log("BLE", "MTU=" + mtu);
            BluetoothGattService svc = g.getService(SVC);
            if (svc == null) return;
            BluetoothGattCharacteristic audio = svc.getCharacteristic(CH_AUDIO);
            BluetoothGattCharacteristic event = svc.getCharacteristic(CH_EVENT);
            if (audio == null) return;
            audioSubscribed = false;
            eventSubscribed = false;
            g.setCharacteristicNotification(audio, true);
            if (event != null) g.setCharacteristicNotification(event, true);
            writeCccd(g, audio);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                EventLogger.get(app).log("BLE", "CCCD 写入失败 status=" + status);
                return;
            }
            UUID uuid = d.getCharacteristic().getUuid();
            if (CH_AUDIO.equals(uuid)) {
                audioSubscribed = true;
                if (eventChar != null) writeCccd(g, eventChar);
                else finishSubscribe();
            } else if (CH_EVENT.equals(uuid)) {
                eventSubscribed = true;
                finishSubscribe();
            }
        }

        /* 新旧两个回调只能听一个。
         *
         * 之前按 Build.VERSION.SDK_INT 判断是错的：这台手机的 SDK_INT 被伪装成 21，
         * 但系统其实是新版本，两个回调都会触发 —— 每帧处理两次，录音变成 2 倍速。
         * 改成运行时判断：只要新回调来过一次，就永久忽略旧回调。 */
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            newCallbackActive = true;
            dispatch(ch.getUuid(), value);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            if (newCallbackActive) return;
            dispatch(ch.getUuid(), ch.getValue());
        }
    };

    private void finishSubscribe() {
        if (!audioSubscribed || connected.get()) return;
        connected.set(true);
        EventLogger.get(app).log("BLE", "通知已开启（音频=" + audioSubscribed
                + "，按键=" + eventSubscribed + "）");
        if (listener != null) listener.onConnected();
        /* 错开 400ms 再报名字：CCCD 刚写完 GATT 队列还占着，立刻写会静默失败 */
        new Thread(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
            }
            sendHello();
            if (replaySink != null) {
                try {
                    Thread.sleep(250);   /* 一次只能有一个 GATT 写，错开 */
                } catch (InterruptedException ignored) {
                }
                sendSetTime();
                try {
                    Thread.sleep(150);
                } catch (InterruptedException ignored) {
                }
                sendQueueAck();
            }
        }, "ble-hello").start();
    }

    private void writeCccd(BluetoothGatt g, BluetoothGattCharacteristic ch) {
        BluetoothGattDescriptor d = ch.getDescriptor(CCCD);
        if (d == null) return;
        d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        try {
            g.writeDescriptor(d);
        } catch (Exception e) {
            Log.w(TAG, "writeDescriptor failed", e);
        }
    }

    private void dispatch(UUID uuid, byte[] value) {
        if (CH_AUDIO.equals(uuid)) {
            onFrame(value);
        } else if (CH_EVENT.equals(uuid)) {
            if (value != null && value.length >= 1 && value[0] == EVT_QUEUE_ITEM && replaySink != null) {
                if (value.length >= 9) {
                    int idx = value[1] & 0xFF;
                    int total = value[2] & 0xFF;
                    int dur = (value[3] & 0xFF) | ((value[4] & 0xFF) << 8);
                    long epoch = ((long) (value[5] & 0xFF)) | ((long) (value[6] & 0xFF) << 8)
                            | ((long) (value[7] & 0xFF) << 16) | ((long) (value[8] & 0xFF) << 24);
                    replayIndex = idx;
                    replayFrames = 0;
                    replaySink.onQueueItem(idx, total, dur, epoch);
                }
                return;
            }
            if (value != null && value.length >= 1 && value[0] == EVT_REPLAY_END && replaySink != null) {
                replaySink.onReplayEnd(replayIndex);
                return;
            }
            if (value != null && value.length >= 1 && value[0] == EVT_REPLAY_BEGIN) {
                EventLogger.get(app).log("BLE", "板子开始补发离线录音");
                return;
            }
            if (value != null && value.length >= 2 && value[0] == EVT_BUTTON) {
                EventLogger.get(app).log("BLE", "按键事件 id=" + value[1]);
                if (listener != null) listener.onButton(value[1] & 0xFF);
            }
        } else if (CH_STATUS.equals(uuid)) {
            if (value != null && value.length >= 3) {
                int mv = (value[0] & 0xFF) | ((value[1] & 0xFF) << 8);
                if (listener != null) listener.onStatus(mv, value[2] & 0xFF);
            }
        }
    }

    // ---------------------------------------------------------------- 收帧

    private void onFrame(byte[] v) {
        if (v == null || v.length < 8) return;
        int seq = v[0] & 0xFF;
        int len = v[1] & 0xFF;
        int codec = v[2] & 0xFF;
        int flags = v[3] & 0xFF;
        if (8 + len > v.length) return;

        /* 补发帧：不走实时缓冲，直接交给上层落成单独的文件。
         * 序号是板子重新编的，所以不参与实时流的去重窗口。 */
        if ((flags & AUDIO_FLAG_REPLAY) != 0) {
            short[] rpcm = decodeFrame(v, codec, len);
            if (rpcm != null && replaySink != null) {
                replayFrames++;
                replaySink.onReplayFrame(rpcm);
            }
            return;
        }

        /* 这台的蓝牙栈会把同一帧回调两次，而且顺序偶尔是乱的（10,11,9,11）。
         * 只比对上一帧不够：迟到的重复帧会被当成新帧写进去，音频就变长/加速。
         * 用 RTP 那套序号窗口：向前跳就是丢包，向后跳（>128）就是迟到，一律丢。 */
        if (lastSeq >= 0) {
            int diff = (seq - lastSeq) & 0xFF;
            if (diff == 0) {
                dupFrames++;
                return;
            }
            if (diff > 128) {
                lateFrames++;
                return;
            }
            if (diff > 1) {
                gapFrames += diff - 1;
            }
        }
        lastSeq = seq;
        acceptedFrames++;

        short[] pcm = decodeFrame(v, codec, len);
        if (pcm == null) return;

        samplesEnqueued += pcm.length;
        if (!queue.offer(pcm)) {
            queue.poll();
            queue.offer(pcm);
            droppedFrames++;
        }

        /* 每 500 帧（约 10 秒）报一次：正常应该是 10000ms 左右 */
        if (++fpsCount >= 500) {
            int frames = fpsCount;
            long now = System.currentTimeMillis();
            EventLogger.get(app).log("BLE", "收到 " + frames + " 帧耗时 " + (now - fpsWindowStart)
                    + "ms（丢=" + droppedFrames + " 缺口=" + gapFrames
                    + " 重复=" + dupFrames + "）");
            dupFrames = 0;
            fpsCount = 0;
            fpsWindowStart = now;
        }
    }

    /** 解一帧 ADPCM/raw 成 16k PCM；codec 不认识就返回 null。 */
    private short[] decodeFrame(byte[] v, int codec, int len) {
        if (codec == CODEC_ADPCM16K) {
            int pred = (short) ((v[4] & 0xFF) | ((v[5] & 0xFF) << 8));
            decoder.setState(pred, v[6]);
            short[] tmp = new short[len * 2];
            decoder.decode(Arrays.copyOfRange(v, 8, 8 + len), tmp);
            return tmp;
        }
        if (codec == CODEC_RAW8K) {
            short[] tmp = new short[len / 2];
            for (int i = 0; i < tmp.length; i++) {
                tmp[i] = (short) ((v[8 + 2 * i] & 0xFF) | (v[9 + 2 * i] << 8));
            }
            return upsample2(tmp);
        }
        return null;
    }

    /** 8k -> 16k：线性插值，够用就行。 */
    private static short[] upsample2(short[] in) {
        short[] out = new short[in.length * 2];
        short prev = in.length > 0 ? in[0] : 0;
        for (int i = 0; i < in.length; i++) {
            out[2 * i] = prev;
            out[2 * i + 1] = in[i];
            prev = in[i];
        }
        return out;
    }

    // ---------------------------------------------------------------- PcmSource

    /**
     * 阻塞取数据。返回 0 表示暂时没数据（继续等），-1 表示已经断开或关闭。
     */
    @Override
    public int read(short[] buf) {
        if (closed.get() && queue.isEmpty()) return -1;
        int filled = 0;
        while (filled < buf.length) {
            short[] f;
            try {
                f = queue.poll(filled == 0 ? 200 : 20, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
            if (f == null) break;
            int n = Math.min(f.length, buf.length - filled);
            System.arraycopy(f, 0, buf, filled, n);
            filled += n;
        }
        if (filled == 0 && !connected.get()) return -1;
        return filled;
    }

    @Override
    public void close() {
        closed.set(true);
        try {
            if (gatt != null && connected.get()) sendCommand(CMD_STOP, null);
        } catch (Exception ignored) {
        }
        closeQuietly();
    }

    // ---------------------------------------------------------------- 控制

    void sendCommand(int op, byte[] arg) {
        byte[] payload = arg == null ? new byte[]{(byte) op} : new byte[]{(byte) op, arg[0]};
        sendRaw(payload);
    }

    /** 原样写一串字节到 Control 特征（多字节参数用这个）。 */
    void sendRaw(byte[] payload) {
        if (gatt == null || ctlChar == null || payload == null || payload.length == 0) return;
        try {
            ctlChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            ctlChar.setValue(payload);
            gatt.writeCharacteristic(ctlChar);
        } catch (Exception e) {
            Log.w(TAG, "write cmd failed", e);
        }
    }

    /** 丢掉缓冲区里还没写的帧（开始新一轮录音前用）。 */
    void flush() {
        queue.clear();
        lastSeq = -1;
    }

    /**
     * 把一段文本分片写到板子的 Text 特征：每片 [idx][total][len][payload]。
     * 板子按 200 字节固定步长拼回去（见固件 ble_link.cpp）。
     */
    boolean sendText(String text) {
        if (gatt == null || textChar == null || text == null || text.isEmpty()) return false;
        byte[] all = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        final int CHUNK = 200;
        int total = (all.length + CHUNK - 1) / CHUNK;
        if (total > 255) total = 255;
        try {
            for (int i = 0; i < total; i++) {
                int off = i * CHUNK;
                int len = Math.min(CHUNK, all.length - off);
                byte[] frame = new byte[3 + len];
                frame[0] = (byte) i;
                frame[1] = (byte) total;
                frame[2] = (byte) len;
                System.arraycopy(all, off, frame, 3, len);
                textChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                textChar.setValue(frame);
                if (!gatt.writeCharacteristic(textChar)) return false;
                Thread.sleep(30);   /* 顺序写，别把 GATT 队列冲爆 */
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "sendText failed", e);
            return false;
        }
    }

    void setReplaySink(ReplaySink sink) {
        replaySink = sink;
        if (sink != null && gatt != null && connected.get()) {
            sendSetTime();
            sendQueueAck();
        }
    }

    /** 把手机时间告诉板子，离线录音才能显示成 HH:MM。 */
    void sendSetTime() {
        long sec = System.currentTimeMillis() / 1000L;
        byte[] p = new byte[5];
        p[0] = (byte) CMD_SET_TIME;
        p[1] = (byte) (sec & 0xFF);
        p[2] = (byte) ((sec >> 8) & 0xFF);
        p[3] = (byte) ((sec >> 16) & 0xFF);
        p[4] = (byte) ((sec >> 24) & 0xFF);
        sendRaw(p);
    }

    /**
     * 声明"我能接收补发录音"。
     * 板子收到才会主动把积压的录音推过来 —— 没有这个开关，
     * 老客户端会被灌进一堆补发音频，写进它正在录的文件里。
     */
    void sendQueueAck() {
        sendRaw(new byte[]{(byte) CMD_QUEUE_ACK});
    }

    /** 请求板子清空队列（0xFF = 全删）。 */
    void sendQueueDelete(int idx) {
        sendRaw(new byte[]{(byte) CMD_QUEUE_DELETE, (byte) idx});
    }

    /** 请求立即补发（0xFF = 全部）。 */
    void sendQueueReplay(int idx) {
        sendRaw(new byte[]{(byte) CMD_QUEUE_REPLAY, (byte) idx});
    }

    /** 告诉板子"我是谁"，屏幕会显示成当前音频目标。 */
    private void sendHello() {
        if (gatt == null || ctlChar == null) return;
        try {
            byte[] name = "PHONE".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] payload = new byte[1 + name.length];
            payload[0] = (byte) CMD_HELLO;
            System.arraycopy(name, 0, payload, 1, name.length);
            ctlChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            ctlChar.setValue(payload);
            boolean ok = gatt.writeCharacteristic(ctlChar);
            EventLogger.get(app).log("BLE", "hello(PHONE) write=" + ok);
        } catch (Exception e) {
            EventLogger.get(app).log("BLE", "hello 异常：" + e);
        }
    }

    /** 只停流，不断连接（连接要留给按键用）。 */
    void stopStream() {
        sendCommand(CMD_STOP, null);
        queue.clear();
    }

    void setGain(int db) {
        sendCommand(CMD_GAIN, new byte[]{(byte) db});
    }

    void setCodec(int codec) {
        sendCommand(CMD_CODEC, new byte[]{(byte) codec});
    }

    boolean isConnected() {
        return connected.get();
    }

    int droppedFrames() {
        return droppedFrames;
    }

    int gapFrames() {
        return gapFrames;
    }

    int acceptedFrames() {
        return acceptedFrames;
    }

    int lateFrames() {
        return lateFrames;
    }

    int pendingFrames() {
        return queue.size();
    }

    long samplesEnqueued() {
        return samplesEnqueued;
    }

    private void closeQuietly() {
        BluetoothGatt g = gatt;
        gatt = null;
        ctlChar = null;
        eventChar = null;
        if (g != null) {
            try {
                g.disconnect();
            } catch (Exception ignored) {
            }
            try {
                g.close();
            } catch (Exception ignored) {
            }
        }
    }
}
