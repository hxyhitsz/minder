/*
 * Chain Captain 板端 APP（M5Unified + M5GFX + NimBLE-Arduino）
 *
 * 目标：给原来的无屏麦克风固件加一个 240x240 的小界面，
 *       A/B/C 短按长按都能用，屏幕跟着手机的状态变。
 *
 * BLE 协议与 ESP-IDF 那版完全兼容（同样的 UUID、同样的 8 字节音频头），
 * 所以现有手机 App 不用改就能连。
 *
 * 按键：
 *   A 短按 = 录音 开始/停止（发 EVENT id=0，手机那边 toggle）
 *   A 长按 = 撤回本次录音（EVENT id=1，手机端预留）
 *   B 短按 = 切页（本地）
 *   B 长按 = EVENT id=3（预留）
 *   C 短按 = 背光开关（本地）
 *   C 长按 = EVENT id=5（预留）
 */

#include <M5Unified.h>
#include <NimBLEDevice.h>
#include <esp_mac.h>
#include <esp_system.h>

#include "adpcm.h"
#include "ble_link.h"
#include "recstore.h"
#include "ui.h"

static constexpr uint32_t SAMPLE_RATE = 16000;
static constexpr size_t FRAME_SAMPLES = 320;  /* 20ms */
static constexpr size_t ADPCM_BYTES = FRAME_SAMPLES / 2;
static constexpr size_t PKT_LEN = 8 + ADPCM_BYTES;

/* ---------------- 录音 ---------------- */

static int16_t s_buf[2][FRAME_SAMPLES];
static adpcm_state_t s_adpcm;

/* 三种状态要分清，以前只有一个 s_streaming，容易混：
 *   s_mic_on = 麦克风在采集（屏幕上显示 REC）
 *   s_live   = 采集结果实时发给蓝牙（手机正在听）
 *   s_wfile  = 采集结果正在写盘（没有链路时的本地录音，等会儿补发） */
static volatile bool s_mic_on = false;
static volatile bool s_live = false;
static volatile uint32_t s_mic_start_ms = 0;
static bool s_wfile = false;
static uint32_t s_wfile_epoch = 0;
static volatile uint8_t s_seq = 0;
static volatile uint32_t s_frames = 0;
static volatile uint32_t s_dropped = 0;
static volatile int s_level = 0;

struct Pkt {
    uint8_t data[PKT_LEN];
    uint16_t len;
};

/* 时钟：手机发 0x05 给过本地 epoch 才会有值，否则录出来的条目显示 T+ */
static uint32_t s_clock_epoch = 0;
static uint32_t s_clock_ms = 0;
static volatile bool s_clock_ok = false;

static uint32_t clockNow(void)
{
    if (!s_clock_ok) return 0;
    return s_clock_epoch + (millis() - s_clock_ms) / 1000;
}

static void encodePacket(int16_t *pcm, Pkt *p)
{
    uint8_t *d = p->data;
    d[0] = s_seq++;
    d[1] = ADPCM_BYTES;
    d[2] = 1; /* codec = adpcm16k */
    d[3] = 0;
    d[4] = (uint8_t)(s_adpcm.pred & 0xFF);
    d[5] = (uint8_t)((s_adpcm.pred >> 8) & 0xFF);
    d[6] = (uint8_t)s_adpcm.index;
    d[7] = 0;
    adpcm_encode(&s_adpcm, pcm, FRAME_SAMPLES, &d[8]);
    p->len = PKT_LEN;
}

/* 采集任务回调：一帧填满就被调用。这里只做编码+入队，别阻塞。 */
static QueueHandle_t s_pcm_q = nullptr;

/* 采集回调：只算个电平、把 PCM 丢进队列，然后立刻续采下一轮。
 * 编码和 BLE 发送放到独立任务里做 —— 这个回调跑在 M5Unified 的采集任务上，
 * 栈很小，做 BLE 会直接把栈撑爆（实测 START 瞬间重启）。 */
static void onBufferRelease(void *args, void *data, size_t len)
{
    (void)args;
    (void)len;
    int16_t *pcm = (int16_t *)data;

    if (s_mic_on) {
        int32_t sum = 0;
        for (size_t i = 0; i < FRAME_SAMPLES; i++) sum += (int32_t)pcm[i] * pcm[i];
        int rms = (int)sqrtf((float)sum / FRAME_SAMPLES);
        s_level = rms > 100 ? 100 : rms;

        /* 拷贝一帧进队列；队列满就丢（丢的是旧帧，不影响后面） */
        if (s_pcm_q != nullptr) {
            int16_t frame[FRAME_SAMPLES];
            memcpy(frame, pcm, sizeof(frame));
            if (xQueueSend(s_pcm_q, frame, 0) != pdTRUE) s_dropped++;
        }
    }

    if (s_mic_on) {
        M5.Mic.record(pcm, FRAME_SAMPLES, SAMPLE_RATE);
    }
}

static bool closeLocalClip(bool delivered);

/* 发送任务：出队 → ADPCM 编码 → 有链路就实时发，没链路就落盘。
 * 落盘也在这个任务里做，因为 FATFS 写入会短暂关 cache，
 * 放到 BLE 回调或采集回调里会更糟。 */
static void sendTask(void *arg)
{
    int16_t frame[FRAME_SAMPLES];
    Pkt p;
    while (true) {
        if (xQueueReceive(s_pcm_q, frame, portMAX_DELAY) != pdTRUE) continue;
        encodePacket(frame, &p);

        bool can_live = s_live && bleConnected() && bleTargetIndex() >= 0;
        if (can_live) {
            if (s_wfile) closeLocalClip(true);   /* 链路回来了：这条先收尾入队 */
            if (bleSendAudio(p.data, p.len) != 0) s_dropped++;
            s_frames++;
        } else if (s_mic_on) {
            if (!s_wfile) {
                if (recBegin(clockNow())) {
                    s_wfile = true;
                    s_wfile_epoch = clockNow();
                    Serial.println("[app] no link -> recording to flash");
                } else {
                    s_dropped++;   /* 盘满或没挂载 */
                    continue;
                }
            }
            recWrite(p.data);
        }
    }
}

static void micStart(bool live)
{
    adpcm_reset(&s_adpcm);
    s_seq = 0;
    s_frames = 0;
    s_dropped = 0;
    s_live = live;
    s_mic_on = true;
    s_mic_start_ms = millis();
    if (M5.Mic.isRecording() == 0) {
        M5.Mic.record(s_buf[0], FRAME_SAMPLES, SAMPLE_RATE);
        M5.Mic.record(s_buf[1], FRAME_SAMPLES, SAMPLE_RATE);
    }
}

/* 收尾当前本地录音（delivered=true 表示这一段已经不需要再补发） */
static bool closeLocalClip(bool delivered)
{
    (void)delivered;
    if (!s_wfile) return false;
    s_wfile = false;
    recEnd();
    return true;
}

static void micStop(void)
{
    s_mic_on = false;
    s_live = false;
    closeLocalClip(true);
}

/* ---------------- 手机指令 ---------------- */

static volatile bool s_start_req = false;   /* 请求在主循环里启动采集 */
static volatile bool s_stop_req = false;
static volatile bool s_cmd_pending = false;
static volatile uint32_t s_cmd_sent_at = 0;
static volatile bool s_cmd_timeout = false;
static volatile int s_req_delete = -1;      /* 0xFF = 全删 */
static volatile bool s_req_replay = false;

static void onCmd(uint8_t op, const uint8_t *arg, int len)
{
    if (op == MIC_CMD_START || op == MIC_CMD_STOP) {
        s_cmd_pending = false;
        s_cmd_timeout = false;
    }
    switch (op) {
        case MIC_CMD_START:
            Serial.println("[cmd] START");
            /* 注意：这里是 NimBLE 主机任务的上下文，栈很小。
             * 直接调 M5.Mic.record() 会崩，只置标志，回主循环里启动。 */
            s_live = true;
            s_start_req = true;
            break;
        case MIC_CMD_STOP:
            Serial.println("[cmd] STOP");
            /* 收尾录音要碰 FATFS，不能在这个上下文里做 */
            s_stop_req = true;
            break;
        case MIC_CMD_SET_TIME: {
            if (len >= 4) {
                uint32_t e = (uint32_t)arg[0] | ((uint32_t)arg[1] << 8) |
                             ((uint32_t)arg[2] << 16) | ((uint32_t)arg[3] << 24);
                s_clock_epoch = e;
                s_clock_ms = millis();
                s_clock_ok = true;
                Serial.printf("[cmd] SET_TIME epoch=%lu\n", (unsigned long)e);
            }
            break;
        }
        case MIC_CMD_QUEUE_DELETE:
            s_req_delete = (len >= 1) ? arg[0] : 0xFF;
            break;
        case MIC_CMD_QUEUE_REPLAY:
            s_req_replay = true;
            break;
        default:
            break;
    }
}

/* ---------------- 按键 ---------------- */

static uint32_t s_page_back_at = 0;   /* 转录页自动回状态页的时间点 */
static char s_hint[24] = {0};
static uint32_t s_hint_until = 0;

static bool s_backlight = true;
static int s_page = 0;
static bool s_dirty = true;

/* expect_reply：只有 KEYA 会换来手机的 START/STOP，别的键没人回。
 * 不能给它们挂"等待回复"，否则 2 秒后屏幕会误报 NO REPLY。 */
static void sendKey(uint8_t id, bool expect_reply = true)
{
    int rc = bleSendEvent(MIC_EVT_BUTTON, id);
    Serial.printf("[key] event %u -> rc=%d (t=%lu)\n", id, rc, (unsigned long)millis());
    if (rc == 0 && expect_reply) {
        s_cmd_pending = true;
        s_cmd_timeout = false;
        s_cmd_sent_at = millis();
    }
}

static void handleKeys(void)
{
    /* A：录音主操作。
     * 有链路就把按键转给手机（手机决定录不录）；
     * 没链路就板子自己录到 flash，等连上再补发。 */
    if (M5.BtnA.wasClicked()) {
        if (!bleConnected()) {
            if (s_mic_on) { micStop(); setHint("saved to queue", 2000); }
            else { micStart(false); setHint("recording offline", 2000); }
            s_dirty = true;
        } else if (s_mic_on && !s_live) {
            /* 本地录音进行中，链路又回来了：先停掉，把这段收进队列 */
            micStop();
            setHint("saved to queue", 2000);
            s_dirty = true;
        } else {
            sendKey(0);
        }
    }
    if (M5.BtnA.wasHold()) sendKey(1);

    /* B（左下 PREV）：切页；长按背光 */
    if (M5.BtnB.wasClicked()) {
        s_page = (s_page + 1) % 3;   /* 0=状态 1=转录 2=队列 */
        s_page_back_at = 0;          /* 手动切页就不要自动回去了 */
        s_dirty = true;
    }
    if (M5.BtnB.wasHold()) {
        s_backlight = !s_backlight;
        s_dirty = true;
    }

    /* C（右下 NEXT / G5）：短视频翻页。
     * 板子只发事件，真正的"滑动"由手机端 AccessibilityService 注入手势——
     * Android 不给 App 注入触摸，这是唯一合法入口。 */
    if (M5.BtnC.wasClicked()) {
        if (!bleConnected()) setHint("no link", 2000);
        else sendKey(MIC_KEY_NEXT_VIDEO, false);
        s_dirty = true;
    }
    if (M5.BtnC.wasHold()) {
        if (bleConnected()) sendKey(MIC_KEY_PREV_VIDEO, false);
        s_dirty = true;
    }
}


/* ---------------- 队列补发 ---------------- */
/* 补发节奏：这里不追求实时，目标是把积压尽快送完。
 * 但 BLE notify 说了不算 —— mbuf 满了会失败，失败就退让重试，
 * 让链路自己决定实际速率（实测能跑到 2~3 倍实时）。 */
static constexpr uint32_t DR_INTERVAL_MS = 8;
static constexpr uint32_t DR_RETRY_MS = 3;
static constexpr uint32_t DR_ITEM_GAP_MS = 300;

static uint8_t s_dr_state = 0;      /* 0 = 空闲, 1 = 正在补发一条 */
static uint8_t s_dr_buf[REC_FRAME_BYTES];
static bool s_dr_have_frame = false;
static uint32_t s_dr_next_at = 0;
static uint32_t s_dr_sent = 0;
static uint32_t s_dr_total = 0;
static uint32_t s_dr_stall_at = 0;
static uint32_t s_dr_hold_until = 0;
static uint8_t s_dr_idx = 0;
static uint32_t s_delivered = 0;
static uint32_t s_dr_start_ms = 0;

bool recSending(void) { return s_dr_state == 1; }
int recSendIndex(void) { return s_dr_state == 1 ? (int)s_dr_idx : -1; }
uint32_t recSendSent(void) { return s_dr_sent; }
uint32_t recSendTotal(void) { return s_dr_total; }

static void queueTick(void)
{
    uint32_t now = millis();

    /* 手机发来的删除 / 手动补发请求 */
    int rd = s_req_delete;
    if (rd >= 0) {
        s_req_delete = -1;
        if (rd == 0xFF) {
            recDropAll();
        } else if (recCount() > 0) {
            recDropOldest();
        }
        Serial.printf("[queue] delete req=0x%02x left=%d\n", rd, recCount());
        uiQueueChanged();
    }
    if (s_req_replay) {
        s_req_replay = false;
        s_dr_hold_until = 0;
    }

    /* 麦克风优先：在录音就绝不补发，否则用户会听到两段声音叠在一起 */
    if (s_mic_on) {
        if (s_dr_state == 1) {
            recFinishOldest(false);
            s_dr_state = 0;
            s_dr_have_frame = false;
            Serial.println("[queue] replay paused (mic on)");
        }
        return;
    }

    if (s_dr_state == 1) {
        if (!bleConnected() || !bleTargetQueueReady()) {
            recFinishOldest(false);
            s_dr_state = 0;
            s_dr_have_frame = false;
            Serial.println("[queue] replay paused (link)");
            return;
        }
        if (now < s_dr_next_at) return;

        if (!s_dr_have_frame) {
            int rc = recReadFrame(s_dr_buf);
            if (rc != 1) {
                bleSendEventRaw(MIC_EVT_REPLAY_END, nullptr, 0);
                uint32_t took = millis() - s_dr_start_ms;
                uint32_t audio_ms = s_dr_sent * 20;
                Serial.printf("[queue] done %lu frames in %lums (audio %lums, %.2fx realtime, %lu B/s)\n",
                              (unsigned long)s_dr_sent, (unsigned long)took,
                              (unsigned long)audio_ms,
                              took ? (float)audio_ms / (float)took : 0.0f,
                              took ? (unsigned long)(s_dr_sent * REC_FRAME_BYTES * 1000UL / took) : 0UL);
                recFinishOldest(true);
                s_delivered++;
                s_dr_state = 0;
                s_dr_have_frame = false;
                s_dr_hold_until = now + DR_ITEM_GAP_MS;
                uiQueueChanged();
                return;
            }
            s_dr_have_frame = true;
        }

        /* 序号必须重新生成：文件里存的是当时实时流的序号，
         * 直接发过去手机会按"迟到帧"丢光。flags 打标记告诉客户端这是补发。 */
        s_dr_buf[0] = s_seq;
        s_dr_buf[3] = MIC_AUDIO_FLAG_REPLAY;
        if (bleSendAudio(s_dr_buf, REC_FRAME_BYTES) == 0) {
            s_dr_have_frame = false;
            s_dr_sent++;
            s_seq++;
            s_dr_stall_at = 0;
            s_dr_next_at = now + DR_INTERVAL_MS;
        } else {
            s_dr_next_at = now + DR_RETRY_MS;
            if (s_dr_stall_at == 0) {
                s_dr_stall_at = now;
            } else if (now - s_dr_stall_at > 5000) {
                Serial.println("[queue] replay stalled 5s -> back off");
                recFinishOldest(false);
                s_dr_state = 0;
                s_dr_have_frame = false;
                s_dr_stall_at = 0;
                s_dr_hold_until = now + 5000;
            }
        }
        return;
    }

    /* 空闲：条件齐了就开下一条 */
    if (recCount() == 0 || !bleConnected() || !bleTargetQueueReady()) return;
    if (now < s_dr_hold_until) return;
    if (!recOpenOldest()) return;

    uint32_t epoch = 0, frames = 0;
    recItemAt(0, &epoch, &frames);
    s_dr_total = frames;
    s_dr_sent = 0;
    s_dr_idx = (uint8_t)s_delivered;
    s_dr_state = 1;
    s_dr_have_frame = false;
    s_dr_stall_at = 0;
    s_dr_next_at = now;
    s_dr_start_ms = now;

    uint8_t ev[8];
    uint32_t dur = frames / 50;
    ev[0] = s_dr_idx;
    ev[1] = (uint8_t)recCount();
    ev[2] = (uint8_t)(dur > 0xFFFF ? 0xFFFF : (dur & 0xFFFF));
    ev[3] = (uint8_t)((dur > 0xFFFF ? 0xFFFF : dur) >> 8);
    memcpy(ev + 4, &epoch, 4);
    bleSendEventRaw(MIC_EVT_QUEUE_ITEM, ev, 8);
    bleSendEventRaw(MIC_EVT_REPLAY_BEGIN, nullptr, 0);
    Serial.printf("[queue] replay #%u frames=%lu dur=%lus left=%d\n", s_dr_idx,
                  (unsigned long)frames, (unsigned long)dur, recCount());
    uiQueueChanged();
}

/* ---------------- 主循环 ---------------- */

static uint32_t s_last_draw = 0;
static uint32_t last_draw_ms = 0;

/* 手机推过来的转录文本：直接切到状态页显示 */
static void setHint(const char *h, uint32_t ms)
{
    snprintf(s_hint, sizeof(s_hint), "%s", h);
    s_hint_until = millis() + ms;
}

static void onTextFromPhone(const char *utf8)
{
    Serial.printf("[text] received %u bytes\n", (unsigned)strlen(utf8));
    uiSetText(utf8);
    s_page = 1;
    s_page_back_at = millis() + 8000;   /* 8 秒后自动回状态页 */
}

void setup(void)
{
    auto cfg = M5.config();
    cfg.serial_baudrate = 115200;
    M5.begin(cfg);

    /* 关键：USB CDC 的 TX 缓冲满了以后 Serial.printf 会阻塞。
     * 没人读串口时会卡住主循环好几秒，M5.update() 不跑，按键就丢了。
     * 设 0 = 永不等待，写不进去就丢。 */
    Serial.setTxTimeoutMs(0);

    uiInit();

    /* 板端录音队列（需要 16MB 分区 fatflash：12.5MB FAT） */
    if (!recInit()) {
        Serial.println("[app] no filesystem -> offline recording disabled");
    }


    /* 麦克风和喇叭共用音频电源，二选一 */
    M5.Speaker.end();

    /* 默认 dma_buf_len=128（8ms），交付节奏和我们的 20ms 帧对不上，
     * 实测只有 ~15fps。改成 320 采样（20ms）一块，正好一帧。 */
    {
        auto mic_cfg = M5.Mic.config();
        mic_cfg.dma_buf_len = FRAME_SAMPLES;
        mic_cfg.dma_buf_count = 4;
        mic_cfg.sample_rate = SAMPLE_RATE;
        M5.Mic.config(mic_cfg);
    }

    if (!M5.Mic.begin()) {
        M5.Display.fillScreen(TFT_BLACK);
        M5.Display.setTextColor(TFT_RED, TFT_BLACK);
        M5.Display.drawString("MIC INIT FAILED", 40, 112);
        Serial.println("[mic] begin failed");
    }
    M5.Mic.setBufferReleaseCallback(nullptr, onBufferRelease);


    s_pcm_q = xQueueCreate(4, FRAME_SAMPLES * sizeof(int16_t));
    xTaskCreatePinnedToCore(sendTask, "mic-send", 6144, nullptr, 3, nullptr, 0);

    bleInit();
    bleSetCmdCallback(onCmd);
    bleSetTextCallback(onTextFromPhone);

    Serial.printf("[app] reset_reason=%d\n", (int)esp_reset_reason());
    Serial.printf("[app] ready  bt=%s  max_conns=%d\n",
                  NimBLEDevice::getAddress().toString().c_str(),
                  (int)CONFIG_BT_NIMBLE_MAX_CONNECTIONS);
}

void loop(void)
{
    static uint32_t last_loop = 0;
    static uint32_t max_gap = 0;
    uint32_t loop_start = millis();
    uint32_t gap = loop_start - last_loop;
    if (gap > max_gap) max_gap = gap;
    last_loop = loop_start;

    M5.update();
    handleKeys();

    if (s_start_req) {
        s_start_req = false;
        if (s_mic_on) closeLocalClip(true);   /* 本地录的这段先入队，再转实时 */
        micStart(true);
    }
    if (s_stop_req) {
        s_stop_req = false;
        micStop();
    }

    queueTick();

#ifdef DEV_SELFTEST
    /* 临时自测：没有按键也得能验证"无链路录音→入队→读回"这条路 */
    {
        static int step = 0;
        if (step == 0 && millis() > 4000) {
            step = 1;
            Serial.println("[self] fake offline rec start");
            micStart(false);
        } else if (step == 1 && millis() > 8000) {
            step = 2;
            Serial.println("[self] fake offline rec stop");
            micStop();
            Serial.printf("[self] queue=%d free=%uKB\n", recCount(),
                          (unsigned)(recFreeBytes() / 1024));
            uint32_t e = 0, f = 0;
            if (recItemAt(0, &e, &f)) {
                Serial.printf("[self] item0 epoch=%lu frames=%lu\n", (unsigned long)e,
                              (unsigned long)f);
                uint8_t tmp[REC_FRAME_BYTES];
                if (recOpenOldest()) {
                    int n = 0, rc = 0;
                    while ((rc = recReadFrame(tmp)) == 1 && n < 5000) n++;
                    Serial.printf("[self] read back %d frames (rc=%d)\n", n, rc);
                    recFinishOldest(false);
                }
            }
        } else if (step == 2 && millis() > 9000) {
            step = 3;
            Serial.println("[self] second clip start");
            micStart(false);
        } else if (step == 3 && millis() > 11000) {
            step = 4;
            micStop();
            Serial.printf("[self] two clips queued=%d (不清，留着测开机恢复)\n", recCount());
        }
    }
#endif

    /* 转录页 8 秒后自动回状态页（期间按任意键取消） */
    if (s_page_back_at != 0 && millis() > s_page_back_at) {
        s_page_back_at = 0;
        s_page = 0;
        s_dirty = true;
    }
    if (M5.BtnA.wasClicked() || M5.BtnB.wasClicked() || M5.BtnC.wasClicked()) {
        s_page_back_at = 0;
    }

    /* 状态快照 + 增量重绘：每轮只画一块，别把主循环卡住 */
    static uint32_t last_bat = 0;
    static int batt = 0;
    uint32_t now = millis();
    if (now - last_bat > 2000) {
        last_bat = now;
        int b = (int)M5.Power.getBatteryLevel();
        if (b >= 0) batt = b;
    }

    UiState st;
    st.bleConnected = bleConnected();
    st.streaming = s_mic_on;
    st.localRec = s_mic_on && !s_live;
    st.seconds = s_mic_on ? (now - s_mic_start_ms) / 1000 : 0;
    st.batteryPct = batt;
    st.frames = s_frames;
    st.dropped = s_dropped;
    st.backlight = s_backlight;
    st.level = (uint8_t)s_level;
    st.page = s_page;
    st.cmdTimeout = s_cmd_timeout;
    snprintf(st.target, sizeof(st.target), "%s", bleTargetName());
    st.peers = blePeerCount();
    st.clockOk = s_clock_ok;
    st.queueCount = recCount();
    st.queueSending = recSendIndex();
    st.queueSent = recSendSent();
    st.queueTotal = recSendTotal();
    for (int i = 0; i < UI_QUEUE_ROWS; i++) {
        st.queue[i].epoch = 0;
        st.queue[i].frames = 0;
        uint32_t e = 0, f = 0;
        if (recItemAt(i, &e, &f)) {
            st.queue[i].epoch = e;
            st.queue[i].frames = f;
        }
    }
    if (millis() < s_hint_until) {
        snprintf(st.hint, sizeof(st.hint), "%s", s_hint);
    } else {
        st.hint[0] = 0;
    }

    /* 按键发出去 2 秒还没等到手机的 START/STOP，就在屏幕上提示 */
    if (s_cmd_pending && millis() - s_cmd_sent_at > 2000) {
        s_cmd_pending = false;
        s_cmd_timeout = true;
        Serial.println("[key] phone did not answer in 2s");
    }
    /* NO REPLY 显示 3 秒后自动清掉 */
    if (s_cmd_timeout && millis() - s_cmd_sent_at > 5000) s_cmd_timeout = false;

    uint32_t draw_t0 = millis();
    uiTick(st);
    last_draw_ms = millis() - draw_t0;

    /* 链路断了：不停止采集，改成落盘继续录（用户正在说话，别把内容丢了） */
    if (!bleConnected() && s_live) {
        s_live = false;
        Serial.println("[app] link lost -> keep recording to flash");
        if (s_mic_on) setHint("link lost, local rec", 2500);
        s_dirty = true;
    }

    /* 心跳：连着的时候每 5 秒发一个 ping，失败说明链路僵死 → 主动断开重连 */
    static uint32_t last_ping = 0;
    if (now - last_ping > 5000) {
        last_ping = now;
        if (bleConnected()) {
            static int ping_fail = 0;
            if (bleSendEvent(0x02, 0) != 0) {
                /* 以前这里会直接断开，容易误杀刚连上还没订阅 Event 的客户端。
                 * 现在只记录，连续失败多次才提示。 */
                if (++ping_fail >= 3) {
                    Serial.printf("[ble] ping failed %d times (target=%s)\n", ping_fail,
                                  bleTargetName());
                    ping_fail = 0;
                }
            } else {
                ping_fail = 0;
            }
        }
    }

    static uint32_t last_status = 0;
    if (now - last_status > 2000) {
        last_status = now;
        bleSetStatus(0, s_mic_on ? 1 : 0);
    }

    /* 诊断：广告状态 + 连接状态 */
    {
        static uint32_t last_diag = 0;
        if (now - last_diag > 5000) {
            last_diag = now;
            static uint32_t last_frames = 0;
            static uint32_t last_ms = 0;
            uint32_t df = s_frames - last_frames;
            uint32_t dm = now - last_ms;
            last_frames = s_frames;
            last_ms = now;
            if (dm > 0) {
                Serial.printf("[diag] fps=%u loopgap=%ums draw=%ums ", (unsigned)(df * 1000 / dm),
                              (unsigned)max_gap, (unsigned)last_draw_ms);
                max_gap = 0;
            }
            Serial.printf("up=%lus job=%d jobms=%ums ", (unsigned long)(millis() / 1000),
                          uiLastJob(), (unsigned)uiLastJobMs());
            Serial.printf("q=%d qs=%d wmax=%ums ", recCount(), recSending() ? 1 : 0,
                          (unsigned)recMaxWriteMs());
            recResetMaxWriteMs();
            Serial.printf("adv=%d conn=%d nfail=%u drop=%u\n",
                          NimBLEDevice::getAdvertising()->isAdvertising() ? 1 : 0,
                          bleConnected() ? 1 : 0, (unsigned)bleNotifyFail(),
                          (unsigned)s_dropped);
        }
    }

    delay(1);
}
