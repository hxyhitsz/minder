#include "ui.h"

#include <Arduino.h>
#include <M5Unified.h>

#include <string.h>

/*
 * 240x240 界面，M5GFX 直接画（不上 LVGL）。
 *
 * 按键区按板子物理布局摆成 2x2：
 *
 *   ┌───────────┬───────────┐
 *   │  POWER    │    OK     │   左上电源键 / 右上 G1(KEYA)
 *   ├───────────┼───────────┤
 *   │   PREV    │   NEXT    │   左下 G4(KEYB) / 右下 G5(KEYC)
 *   └───────────┴───────────┘
 *
 * 性能要点：M5GFX 全屏重绘要 ~50ms，主循环会被卡住、按键采样跟不上。
 * 所以这里做「脏区 + 每轮最多画一块」，把单次阻塞压到几毫秒。
 */

/* ---------------- 调色板 ---------------- */
/* M5GFX 的颜色是 RGB565（16 位），不能直接塞 24 位 hex，否则高位截断、颜色全乱。
 * 下面用宏在编译期把 #RRGGBB 转成 RGB565。 */
#define RGB565(r, g, b) \
    ((uint16_t)((((r) & 0xF8) << 8) | (((g) & 0xFC) << 3) | ((b) >> 3)))
#define HEXC(h) RGB565(((h) >> 16) & 0xFF, ((h) >> 8) & 0xFF, (h) & 0xFF)

/* 经典像素配色，改这里就能整套换肤。
 * 1 = Sweetie 16（GrafxKid, CC0）  2 = PICO-8  3 = Ink & Paper */
#define PALETTE 1

#if PALETTE == 1
/* Sweetie 16 */
#define COL_BG HEXC(0x1A1C2C)
#define COL_CARD HEXC(0x333C57)
#define COL_BORDER HEXC(0x566C86)
#define COL_TEXT HEXC(0xF4F4F4)
#define COL_DIM HEXC(0x94B0C2)
#define COL_ACCENT HEXC(0x41A6F6)
#define COL_OK HEXC(0xA7F070)
#define COL_REC_BG HEXC(0xEF7D57)
#define COL_REC_TEXT HEXC(0x1A1C2C)
#define COL_BAR HEXC(0xEF7D57)
#define COL_PRESSED HEXC(0x3B5DC9)
#elif PALETTE == 2
/* PICO-8 */
#define COL_BG HEXC(0x000000)
#define COL_CARD HEXC(0x1D2B53)
#define COL_BORDER HEXC(0x5F574F)
#define COL_TEXT HEXC(0xFFF1E8)
#define COL_DIM HEXC(0xC2C3C7)
#define COL_ACCENT HEXC(0x29ADFF)
#define COL_OK HEXC(0x00E436)
#define COL_REC_BG HEXC(0xFF004D)
#define COL_REC_TEXT HEXC(0xFFF1E8)
#define COL_BAR HEXC(0x29ADFF)
#define COL_PRESSED HEXC(0x7E2553)
#else
/* Ink & Paper（浅色） */
#define COL_BG HEXC(0xF4F4F4)
#define COL_CARD HEXC(0xFFF1E8)
#define COL_BORDER HEXC(0x94B0C2)
#define COL_TEXT HEXC(0x1A1C2C)
#define COL_DIM HEXC(0x566C86)
#define COL_ACCENT HEXC(0x3B5DC9)
#define COL_OK HEXC(0x38B764)
#define COL_REC_BG HEXC(0xB13E53)
#define COL_REC_TEXT HEXC(0xFFF1E8)
#define COL_BAR HEXC(0xB13E53)
#define COL_PRESSED HEXC(0xFFCD75)
#endif

/* 布局 */
static constexpr int TOP_H = 28;
static constexpr int CARD_X = 8, CARD_Y = 32, CARD_W = 224, CARD_H = 104;
static constexpr int KEY_W = 108, KEY_H = 44;
static constexpr int KEY_X0 = 8, KEY_X1 = 124, KEY_Y0 = 144, KEY_Y1 = 194;

static int s_level_hist[12] = {0};

/* ---------------- 状态页（转录文本） ---------------- */
#define TEXT_MAX 1024
#define TEXT_LINES 48
#define TEXT_FONT (&fonts::FreeSans9pt7b)
static char s_text[TEXT_MAX];
static uint16_t s_line_off[TEXT_LINES];
static uint8_t s_line_len[TEXT_LINES];
static int s_line_count = 0;
static int s_text_scroll = 0;
static uint32_t s_text_scroll_at = 0;
static const int TEXT_VISIBLE = 5;   /* 一屏放几行 */

/* 按像素宽度折行（中英文混排都能用） */
static void wrapText(void)
{
    s_line_count = 0;
    s_text_scroll = 0;
    M5.Display.setFont(TEXT_FONT);

    const char *p = s_text;
    char tmp[128];
    while (*p && s_line_count < TEXT_LINES) {
        const char *line_start = p;
        int bytes = 0;
        while (*p && *p != '\n') {
            int adv = 1;
            unsigned char c = (unsigned char)*p;
            if (c >= 0xF0) adv = 4;
            else if (c >= 0xE0) adv = 3;
            else if (c >= 0xC0) adv = 2;
            if (bytes + adv >= (int)sizeof(tmp)) break;
            memcpy(tmp + bytes, p, adv);
            bytes += adv;
            tmp[bytes] = 0;
            if (M5.Display.textWidth(tmp) > 208) {
                bytes -= adv;   /* 这个字放不下，留给下一行 */
                break;
            }
            p += adv;
        }
        if (bytes == 0) { p++; continue; }   /* 宽度为 0（比如换行符）跳过 */

        /* 英文按词断行：往回退到空格 */
        if (*p != 0 && *p != '\n' && bytes > 0 && tmp[bytes - 1] != ' ') {
            for (int k = bytes - 1; k > bytes / 2; k--) {
                if (tmp[k] == ' ') { bytes = k + 1; p = line_start + bytes; break; }
            }
        }

        s_line_off[s_line_count] = (uint16_t)(line_start - s_text);
        s_line_len[s_line_count] = (uint8_t)bytes;
        s_line_count++;

        if (*p == '\n') p++;
    }
    s_text_scroll_at = millis();
}

void uiSetText(const char *utf8)
{
    if (utf8 == nullptr) return;
    snprintf(s_text, sizeof(s_text), "%s", utf8);
    wrapText();
}

static void drawTextCard(void)
{
    auto &d = M5.Display;
    d.fillRoundRect(CARD_X, CARD_Y, CARD_W, CARD_H, 8, COL_CARD);

    d.setFont(&fonts::Font0);
    d.setTextDatum(top_left);
    d.setTextColor(COL_ACCENT, COL_CARD);
    d.drawString("LAST TRANSCRIPT", CARD_X + 10, CARD_Y + 8);

    if (s_line_count == 0) {
        d.setFont(TEXT_FONT);
        d.setTextColor(COL_DIM, COL_CARD);
        d.drawString("(no transcript yet)", CARD_X + 10, CARD_Y + 40);
        return;
    }

    d.setFont(TEXT_FONT);
    d.setTextColor(COL_TEXT, COL_CARD);
    int y = CARD_Y + 26;
    for (int i = 0; i < TEXT_VISIBLE; i++) {
        int ln = s_text_scroll + i;
        if (ln >= s_line_count) break;
        char line[128];
        int n = s_line_len[ln];
        if (n > (int)sizeof(line) - 1) n = sizeof(line) - 1;
        memcpy(line, s_text + s_line_off[ln], n);
        line[n] = 0;
        d.drawString(line, CARD_X + 10, y);
        y += 15;
    }
}

/* 脏区标记 */
enum {
    JOB_TOP = 0,
    JOB_TITLE,
    JOB_SUB,
    JOB_LEVELS,
    JOB_TEXT,
    JOB_QUEUE,
    JOB_KEYS,
    JOB_COUNT,
};
static bool s_dirty[JOB_COUNT];
static UiState s_shown;

/* 上次画到屏幕上的按键状态，用于判断要不要重画键区 */
static bool s_keyA, s_keyB, s_keyC;
static bool s_key_dirty[4];      /* 4 个键位各自标脏 */
static const char *s_key_action[4]; /* 上次画的动作文案，用来判断要不要重画 */
static int s_last_job = -1;
static uint32_t s_trans_start = 0;
static bool s_trans_pending = false;
static uint32_t s_last_job_ms = 0;

void uiQueueChanged(void)
{
    s_dirty[JOB_QUEUE] = true;
    s_dirty[JOB_TITLE] = true;
    s_dirty[JOB_SUB] = true;
    s_dirty[JOB_LEVELS] = true;
}

int uiLastJob(void) { return s_last_job; }
uint32_t uiLastJobMs(void) { return s_last_job_ms; }

void uiInit(void)
{
    M5.Display.setRotation(0);
    M5.Display.setBrightness(128);
    M5.Display.fillScreen(COL_BG);
    M5.Display.setTextWrap(false);

    M5.Display.fillRoundRect(CARD_X, CARD_Y, CARD_W, CARD_H, 8, COL_CARD);

    memset(&s_shown, 0, sizeof(s_shown));
    s_shown.batteryPct = -1;
    for (int i = 0; i < JOB_COUNT; i++) s_dirty[i] = true;
}

/* ---------------- 各区域 ---------------- */

static void drawTopBar(const UiState &st)
{
    auto &d = M5.Display;
    d.fillRect(0, 0, 240, TOP_H, COL_BG);

    d.setFont(&fonts::FreeSans9pt7b);
    d.setTextDatum(middle_left);
    d.setTextColor(COL_ACCENT, COL_BG);
    d.drawString("ChainCaptain", 10, 14);

    d.fillCircle(160, 14, 4, st.bleConnected ? COL_OK : COL_DIM);

    char bat[8];
    snprintf(bat, sizeof(bat), "%d%%", st.batteryPct);
    d.setTextDatum(middle_right);
    d.setTextColor(st.batteryPct < 20 ? COL_REC_BG : COL_TEXT, COL_BG);
    d.drawString(bat, 230, 14);
}

/* 把 epoch 秒画成 HH:MM（手机给的是本地时间，板子不碰时区） */
static void fmtClock(uint32_t epoch, bool clockOk, char *out, size_t n)
{
    if (epoch == 0) {
        snprintf(out, n, clockOk ? "--:--" : "T+??");
        return;
    }
    snprintf(out, n, "%02u:%02u", (unsigned)((epoch / 3600) % 24), (unsigned)((epoch / 60) % 60));
}

static void fmtDur(uint32_t frames, char *out, size_t n)
{
    uint32_t sec = frames / 50;
    if (sec < 3600) {
        snprintf(out, n, "%u:%02u", (unsigned)(sec / 60), (unsigned)(sec % 60));
    } else {
        snprintf(out, n, "%uh%02u", (unsigned)(sec / 3600), (unsigned)((sec / 60) % 60));
    }
}

static void stateText(const UiState &st, char *title, size_t tlen, char *sub, size_t slen,
                      uint16_t *color)
{
    if (st.localRec) {
        snprintf(title, tlen, "REC  %02u:%02u", (unsigned)(st.seconds / 60),
                 (unsigned)(st.seconds % 60));
        snprintf(sub, slen, "offline - saving on board");
        *color = COL_REC_BG;
    } else if (st.streaming && st.bleConnected) {
        snprintf(title, tlen, "REC  %02u:%02u", (unsigned)(st.seconds / 60),
                 (unsigned)(st.seconds % 60));
        snprintf(sub, slen, "-> %s", st.target);
        *color = COL_REC_BG;
    } else if (!st.bleConnected) {
        snprintf(title, tlen, "NO LINK");
        if (st.queueCount > 0) {
            snprintf(sub, slen, "%d clip%s on board", st.queueCount,
                     st.queueCount > 1 ? "s" : "");
        } else {
            snprintf(sub, slen, "press A to record");
        }
        *color = COL_DIM;
    } else if (st.queueSending >= 0) {
        snprintf(title, tlen, "SENDING");
        snprintf(sub, slen, "clip %d, %d left", st.queueSending + 1, st.queueCount);
        *color = COL_ACCENT;
    } else if (st.cmdTimeout) {
        snprintf(title, tlen, "NO REPLY");
        snprintf(sub, slen, "phone did not answer");
        *color = COL_REC_BG;
    } else if (st.hint[0] != 0) {
        snprintf(title, tlen, "READY");
        snprintf(sub, slen, "%s", st.hint);
        *color = COL_OK;
    } else {
        snprintf(title, tlen, "READY");
        if (st.queueCount > 0) {
            snprintf(sub, slen, "-> %s  +%d queued", st.target, st.queueCount);
        } else if (st.peers > 1) {
            snprintf(sub, slen, "-> %s  (%d devices)", st.target, st.peers);
        } else {
            snprintf(sub, slen, "-> %s", st.target);
        }
        *color = COL_OK;
    }
}

static void drawCardBase(void)
{
    M5.Display.fillRoundRect(CARD_X, CARD_Y, CARD_W, CARD_H, 8, COL_CARD);
}

static void drawCardTitle(const UiState &st)
{
    auto &d = M5.Display;
    char title[24], sub[40];
    uint16_t color;
    stateText(st, title, sizeof(title), sub, sizeof(sub), &color);

    /* 本地录音（无链路）也用红色卡片：用户只需要一眼看出"在录" */
    bool rec = st.streaming;
    uint16_t card_bg = rec ? COL_REC_BG : COL_CARD;
    uint16_t title_col = rec ? COL_REC_TEXT : color;

    d.fillRect(CARD_X, CARD_Y, CARD_W, 56, card_bg);
    d.setFont(&fonts::FreeSansBold18pt7b);
    d.setTextDatum(middle_center);
    d.setTextColor(title_col, card_bg);
    d.drawString(title, 120, CARD_Y + 36);
}

static void drawCardSub(const UiState &st)
{
    auto &d = M5.Display;
    char title[24], sub[40];
    uint16_t color;
    stateText(st, title, sizeof(title), sub, sizeof(sub), &color);

    bool rec = st.streaming;
    uint16_t card_bg = rec ? COL_REC_BG : COL_CARD;

    d.fillRect(CARD_X, CARD_Y + 56, CARD_W, 24, card_bg);
    d.setFont(&fonts::FreeSans9pt7b);
    d.setTextDatum(middle_center);
    d.setTextColor(rec ? COL_REC_TEXT : COL_DIM, card_bg);
    d.drawString(sub, 120, CARD_Y + 66);
}

static void drawLevels(const UiState &st)
{
    auto &d = M5.Display;
    const int y = CARD_Y + CARD_H - 26;
    bool rec = st.streaming;
    uint16_t card_bg = rec ? COL_REC_BG : COL_CARD;
    d.fillRect(CARD_X, y, CARD_W, 26, card_bg);

    /* 补发时这块区域改成进度条：比电平条更能说明"还要多久" */
    if (!st.streaming && st.queueSending >= 0 && st.queueTotal > 0) {
        int w = 200;
        int x0 = (240 - w) / 2;
        uint32_t pct = (uint32_t)((uint64_t)st.queueSent * 100 / st.queueTotal);
        if (pct > 100) pct = 100;
        d.drawRect(x0, y + 9, w, 8, COL_BORDER);
        d.fillRect(x0 + 1, y + 10, (int)((w - 2) * pct / 100), 6, COL_ACCENT);
        return;
    }

    if (!st.streaming) return;

    const int bw = 12, gap = 6;
    int total = 12 * bw + 11 * gap;
    int x0 = (240 - total) / 2;
    for (int i = 0; i < 12; i++) {
        int v = s_level_hist[i];
        int bh = 3 + v * 11 / 100;
        uint16_t c = rec ? (v > 33 ? COL_REC_TEXT : card_bg) : (v > 33 ? COL_BAR : COL_CARD);
        d.fillRect(x0 + i * (bw + gap), y + 24 - bh, bw, bh, c);
    }
}

static void drawKeyBox(int x, int y, int w, int h, const char *name, const char *action,
                       const char *hint, bool pressed, bool dim)
{
    auto &d = M5.Display;
    uint16_t bg = pressed ? COL_PRESSED : COL_CARD;
    uint16_t border = pressed ? COL_ACCENT : HEXC(0x232B36);
    uint16_t name_col = dim ? COL_DIM : (pressed ? COL_ACCENT : COL_DIM);
    uint16_t act_col = dim ? COL_DIM : (pressed ? COL_ACCENT : COL_TEXT);

    d.fillRoundRect(x, y, w, h, 6, bg);
    d.drawRoundRect(x, y, w, h, 6, border);
    d.drawRoundRect(x + 1, y + 1, w - 2, h - 2, 5, bg);

    d.setTextDatum(top_left);
    d.setFont(&fonts::Font0);
    d.setTextColor(name_col, bg);
    d.drawString(name, x + 8, y + 5);

    d.setFont(&fonts::FreeSansBold12pt7b);
    d.setTextColor(act_col, bg);
    d.drawString(action, x + 8, y + 16);

    if (hint != nullptr && hint[0] != 0) {
        d.setFont(&fonts::Font0);
        d.setTextDatum(bottom_right);
        d.setTextColor(COL_DIM, bg);
        d.drawString(hint, x + w - 8, y + h - 6);
    }
}

/* 4 个键位逐个画，避免一次 26ms 的长时间阻塞 */
static int s_key_box = 0;

static void drawKeyBoxAt(int idx, const UiState &st)
{
    switch (idx) {
        case 0:
            drawKeyBox(KEY_X0, KEY_Y0, KEY_W, KEY_H, "POWER", "off", "2x", false, true);
            break;
        case 1:
            drawKeyBox(KEY_X1, KEY_Y0, KEY_W, KEY_H, "OK / G1", st.streaming ? "STOP" : "REC",
                       "hold", M5.BtnA.isPressed(), false);
            break;
        case 2:
            drawKeyBox(KEY_X0, KEY_Y1, KEY_W, KEY_H, "PREV / G4", "< PAGE", "light",
                       M5.BtnB.isPressed(), false);
            break;
        default:
            drawKeyBox(KEY_X1, KEY_Y1, KEY_W, KEY_H, "NEXT / G5", "VID >", "hold <",
                       M5.BtnC.isPressed(), false);
            break;
    }
}

/* ---------------- 第 3 页：板端录音队列 ---------------- */

static void drawQueuePage(const UiState &st)
{
    auto &d = M5.Display;
    d.fillRoundRect(CARD_X, CARD_Y, CARD_W, CARD_H, 8, COL_CARD);

    d.setFont(&fonts::Font0);
    d.setTextDatum(top_left);
    d.setTextColor(COL_ACCENT, COL_CARD);

    char head[40];
    uint32_t total_frames = 0;
    for (int i = 0; i < st.queueCount && i < UI_QUEUE_ROWS; i++) total_frames += st.queue[i].frames;
    char t[12];
    fmtDur(total_frames, t, sizeof(t));
    snprintf(head, sizeof(head), "QUEUE %d clip%s / %s", st.queueCount,
             st.queueCount == 1 ? "" : "s", t);
    d.drawString(head, CARD_X + 10, CARD_Y + 7);

    if (st.queueCount == 0) {
        d.setFont(TEXT_FONT);
        d.setTextColor(COL_DIM, COL_CARD);
        d.drawString("(empty)", CARD_X + 10, CARD_Y + 40);
        d.setFont(&fonts::Font0);
        d.drawString("A: record offline", CARD_X + 10, CARD_Y + 74);
        return;
    }

    int y = CARD_Y + 24;
    for (int i = 0; i < st.queueCount && i < UI_QUEUE_ROWS; i++) {
        bool sending = (st.queueSending == i);
        uint16_t bg = sending ? COL_PRESSED : COL_CARD;
        d.fillRect(CARD_X + 6, y - 1, CARD_W - 12, 13, bg);

        char clock[12], dur[12], line[40];
        fmtClock(st.queue[i].epoch, st.clockOk, clock, sizeof(clock));
        fmtDur(st.queue[i].frames, dur, sizeof(dur));
        snprintf(line, sizeof(line), "%s#%-2d %s  %s", sending ? ">" : " ", i + 1, clock, dur);
        d.setTextColor(sending ? COL_TEXT : COL_DIM, bg);
        d.drawString(line, CARD_X + 10, y);
        if (sending && st.queueTotal > 0) {
            uint32_t pct = (uint32_t)((uint64_t)st.queueSent * 100 / st.queueTotal);
            char p[8];
            snprintf(p, sizeof(p), "%u%%", (unsigned)(pct > 100 ? 100 : pct));
            d.setTextDatum(top_right);
            d.drawString(p, CARD_X + CARD_W - 10, y);
            d.setTextDatum(top_left);
        }
        y += 13;
        if (y > CARD_Y + CARD_H - 14) break;
    }

    d.setFont(&fonts::Font0);
    d.setTextColor(COL_DIM, COL_CARD);
    d.setTextDatum(bottom_left);
    d.drawString(st.queueCount > UI_QUEUE_ROWS ? "+more" : "", CARD_X + 10, CARD_Y + CARD_H - 4);
    d.setTextDatum(bottom_right);
    d.drawString(st.clockOk ? "auto-send" : "set time by phone", CARD_X + CARD_W - 10,
                 CARD_Y + CARD_H - 4);
    d.setTextDatum(top_left);
}

/* ---------------- 脏区调度 ---------------- */

static bool sameKeyState(const UiState &a, const UiState &b)
{
    return a.streaming == b.streaming && a.page == b.page &&
           a.bleConnected == b.bleConnected;
}

void uiTick(const UiState &st)
{
    /* 背光变化立刻生效 */
    if (st.backlight != s_shown.backlight) {
        s_shown.backlight = st.backlight;
        M5.Display.setBrightness(st.backlight ? 128 : 0);
        if (!st.backlight) return;
        for (int i = 0; i < JOB_COUNT; i++) s_dirty[i] = true;
    }
    if (!st.backlight) return;

    /* 状态差分 */
    if (st.bleConnected != s_shown.bleConnected || st.batteryPct != s_shown.batteryPct) {
        s_dirty[JOB_TOP] = true;
    }
    if (st.page != s_shown.page) {
        drawCardBase();
        if (st.page == 1) {
            s_dirty[JOB_TEXT] = true;
        } else if (st.page == 2) {
            s_dirty[JOB_QUEUE] = true;
        } else {
            s_dirty[JOB_TITLE] = true;
            s_dirty[JOB_SUB] = true;
            s_dirty[JOB_LEVELS] = true;
        }
    }

    /* 队列：条数 / 正在发第几条 / 进度变了才重画，进度 5Hz 节流 */
    {
        static int last_qcount = -1, last_qsend = -2;
        static uint32_t last_qsent = 0, last_qdraw = 0;
        bool struct_change = st.queueCount != last_qcount || st.queueSending != last_qsend;
        bool prog_change = st.queueSent != last_qsent;
        if (struct_change) {
            last_qcount = st.queueCount;
            last_qsend = st.queueSending;
            last_qsent = st.queueSent;
            s_dirty[JOB_TITLE] = true;
            s_dirty[JOB_SUB] = true;
            s_dirty[JOB_LEVELS] = true;
            if (st.page == 2) s_dirty[JOB_QUEUE] = true;
        } else if (prog_change && st.page == 2 && millis() - last_qdraw >= 200) {
            last_qsent = st.queueSent;
            last_qdraw = millis();
            s_dirty[JOB_QUEUE] = true;
        }
    }

    if (strcmp(st.hint, s_shown.hint) != 0) {
        s_dirty[JOB_SUB] = true;
    }

    /* 音频目标或设备数变了也要重绘 —— 之前漏了这个判断，
     * 导致按 NEXT 后屏幕上的 "-> MAC" 不变（实际已切到 PHONE）。 */
    if (strcmp(st.target, s_shown.target) != 0 || st.peers != s_shown.peers) {
        s_dirty[JOB_TITLE] = true;
        s_dirty[JOB_SUB] = true;
    }
    if (st.cmdTimeout != s_shown.cmdTimeout) {
        s_dirty[JOB_TITLE] = true;
        s_dirty[JOB_SUB] = true;
    }
    if (st.streaming != s_shown.streaming || st.bleConnected != s_shown.bleConnected ||
        st.localRec != s_shown.localRec) {
        s_trans_pending = true;
        s_trans_start = millis();
    }
    if (st.page == 0 &&
        (st.streaming != s_shown.streaming || st.bleConnected != s_shown.bleConnected ||
         st.localRec != s_shown.localRec || st.seconds != s_shown.seconds)) {
        s_dirty[JOB_TITLE] = true;
        s_dirty[JOB_SUB] = true;
    }
    /* 帧数每 20ms 就变，不能拿它当重绘条件，否则 SUB 每秒画 50 次。
     * 跟秒数一起更新，1 秒刷一次足够。 */

    /* 电平条：拖尾 + 10Hz 节流（50Hz 刷会把别的绘制挤掉） */
    static uint32_t last_levels = 0;
    uint32_t now_ms = millis();
    if (st.streaming) {
        if (now_ms - last_levels >= 100) {
            last_levels = now_ms;
            for (int i = 0; i < 11; i++) s_level_hist[i] = s_level_hist[i + 1];
            s_level_hist[11] = st.level;
            s_dirty[JOB_LEVELS] = true;
        }
    } else if (s_shown.streaming) {
        s_dirty[JOB_LEVELS] = true;
    }

    /* 只有 OK 键的文案会随录音状态变；其余键位固定 */
    if (st.streaming != s_shown.streaming) s_key_dirty[1] = true;

    /* 按键按下/松开也要重画键区 */
    bool ka = M5.BtnA.isPressed(), kb = M5.BtnB.isPressed(), kc = M5.BtnC.isPressed();
    if (ka != s_keyA) { s_keyA = ka; s_key_dirty[1] = true; }
    if (kb != s_keyB) { s_keyB = kb; s_key_dirty[2] = true; }
    if (kc != s_keyC) { s_keyC = kc; s_key_dirty[3] = true; }

    /* 第 2 页：文本超过一屏就每 2.5 秒滚一行 */
    if (st.page == 1 && s_line_count > TEXT_VISIBLE &&
        millis() - s_text_scroll_at > 2500) {
        s_text_scroll_at = millis();
        s_text_scroll++;
        if (s_text_scroll > s_line_count - TEXT_VISIBLE) s_text_scroll = 0;
        s_dirty[JOB_TEXT] = true;
    }

    /* 每轮最多画一块，保证主循环不被长时间占用 */
    static const int order[JOB_COUNT] = {JOB_TEXT, JOB_QUEUE, JOB_TITLE, JOB_KEYS, JOB_SUB,
                                         JOB_TOP, JOB_LEVELS};

    /* 键位：优先处理，一次只画一个盒子 */
    for (int i = 0; i < 4; i++) {
        if (!s_key_dirty[i]) continue;
        s_key_dirty[i] = false;
        uint32_t t0 = millis();
        drawKeyBoxAt(i, st);
        s_last_job = JOB_KEYS;
        s_last_job_ms = millis() - t0;
        s_shown = st;
        return;
    }
    for (int i = 0; i < JOB_COUNT; i++) {
        int job = order[i];
        if (!s_dirty[job]) continue;
        s_dirty[job] = false;
        uint32_t t0 = millis();
        switch (job) {
            case JOB_TOP:
                drawTopBar(st);
                break;
            case JOB_KEYS:
                break; /* 键位在调度前面单独处理 */
            case JOB_TITLE:
                drawCardTitle(st);
                break;
            case JOB_SUB:
                drawCardSub(st);
                break;
            case JOB_LEVELS:
                drawLevels(st);
                break;
            case JOB_TEXT:
                if (st.page == 2) {
                    drawQueuePage(st);
                } else {
                    drawTextCard();
                }
                break;
            case JOB_QUEUE:
                if (st.page == 2) drawQueuePage(st);
                break;
            default:
                break;
        }
        uint32_t dt = millis() - t0;
        s_last_job = job;
        s_last_job_ms = dt;
        s_shown = st;
        return; /* 一轮只做一件事 */
    }
    s_shown = st;

    /* 状态切换（READY<->REC）的所有脏区都画完了 */
    bool any = false;
    for (int i = 0; i < JOB_COUNT; i++) if (s_dirty[i]) any = true;
    for (int i = 0; i < 4; i++) if (s_key_dirty[i]) any = true;
    if (s_trans_pending && !any) {
        s_trans_pending = false;
        Serial.printf("[ui] state switch drawn in %ums\n", (unsigned)(millis() - s_trans_start));
    }
}
