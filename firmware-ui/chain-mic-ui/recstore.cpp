#include "recstore.h"

#include <Arduino.h>
#include <FFat.h>

#include <cstdio>
#include <cstring>

#define REC_DIR "/rec"

/*
 * 不再单独维护索引文件。
 *
 * 一开始用了 /rec/idx.bin，实测"关文件 + 重写索引"要 340ms，
 * 其中 idx.bin 那 230ms 全花在 FAT 上（截断 + 重写目录项）。
 * 现在每条录音自己带头：文件第 0 条记录就是元数据，帧数由文件大小推出来，
 * 开机扫目录重建队列，省掉所有索引导入导出。
 *
 *   record 0 : { 'R','Q','C',1, epoch(LE32), id(LE32), ... }  ← 168 字节
 *   record 1..: 原样的 BLE 音频包（含 pred/index，补发不需要重编码）
 */

static constexpr uint8_t HDR_MAGIC0 = 'R';
static constexpr uint8_t HDR_MAGIC1 = 'Q';
static constexpr uint8_t HDR_MAGIC2 = 'C';

struct Item {
    uint32_t id;
    uint32_t epoch;   /* 0 = 时钟未知 */
    uint32_t frames;
};

static Item s_items[REC_MAX_ITEMS];
static int s_count = 0;
static uint32_t s_next_id = 1;
static bool s_mounted = false;

static constexpr int WFLUSH_FRAMES = 16;
static uint8_t s_wbuf[WFLUSH_FRAMES * REC_FRAME_BYTES];
static int s_wbuf_n = 0;

static File s_wfile;
static bool s_writing = false;
static uint32_t s_w_frames = 0;
static uint32_t s_w_id = 0;
static uint32_t s_w_epoch = 0;

static File s_rfile;
static bool s_reading = false;

static uint32_t s_max_write_ms = 0;

static void fileName(uint32_t id, char *out, size_t n)
{
    snprintf(out, n, REC_DIR "/r%05lu.adp", (unsigned long)id);
}

static void makeHeader(uint8_t *rec, uint32_t epoch, uint32_t id)
{
    memset(rec, 0, REC_FRAME_BYTES);
    rec[0] = HDR_MAGIC0;
    rec[1] = HDR_MAGIC1;
    rec[2] = HDR_MAGIC2;
    rec[3] = 1;
    memcpy(rec + 4, &epoch, 4);
    memcpy(rec + 8, &id, 4);
}

static bool parseHeader(const uint8_t *rec, uint32_t *epoch, uint32_t *id)
{
    if (rec[0] != HDR_MAGIC0 || rec[1] != HDR_MAGIC1 || rec[2] != HDR_MAGIC2) return false;
    if (epoch) memcpy(epoch, rec + 4, 4);
    if (id) memcpy(id, rec + 8, 4);
    return true;
}

/* ---------------- 开机扫目录，重建队列 ---------------- */

static void scanDir(void)
{
    s_count = 0;
    s_next_id = 1;

    File dir = FFat.open(REC_DIR);
    if (!dir || !dir.isDirectory()) return;

    /* 目录项不多（≤32 条），直接边扫边插入排序，省内存也省代码 */
    File e;
    while ((e = dir.openNextFile())) {
        bool is_dir = e.isDirectory();
        char name[64];
        snprintf(name, sizeof(name), "%s", e.name());
        size_t size = e.size();
        e.close();
        if (is_dir) continue;

        unsigned long id = 0;
        const char *base = strrchr(name, '/');
        base = base ? base + 1 : name;
        if (sscanf(base, "r%5lu.adp", &id) != 1) continue;

        char path[40];
        snprintf(path, sizeof(path), REC_DIR "/%s", base);
        File f = FFat.open(path, FILE_READ);
        if (!f) continue;
        uint8_t hdr[REC_FRAME_BYTES];
        size_t got = f.read(hdr, sizeof(hdr));
        f.close();
        uint32_t epoch = 0, hid = 0;
        if (got != sizeof(hdr) || !parseHeader(hdr, &epoch, &hid)) {
            Serial.printf("[rec] %s bad header -> removed\n", base);
            FFat.remove(path);
            continue;
        }
        if (size <= REC_FRAME_BYTES) {
            FFat.remove(path);   /* 录了 0 帧就掉电留下的空壳 */
            continue;
        }
        Item it = {hid ? hid : (uint32_t)id, epoch,
                   (uint32_t)(size / REC_FRAME_BYTES) - 1};

        if (s_count < REC_MAX_ITEMS) {
            int pos = s_count++;
            while (pos > 0 && s_items[pos - 1].id > it.id) {
                s_items[pos] = s_items[pos - 1];
                pos--;
            }
            s_items[pos] = it;
        } else if (it.id > s_items[0].id) {
            char old_path[40];
            fileName(s_items[0].id, old_path, sizeof(old_path));
            FFat.remove(old_path);
            memmove(&s_items[0], &s_items[1], sizeof(Item) * (REC_MAX_ITEMS - 1));
            s_items[REC_MAX_ITEMS - 1] = it;
        } else {
            FFat.remove(path);
            continue;
        }
        if (it.id >= s_next_id) s_next_id = it.id + 1;
    }
}

/* ---------------- 对外接口 ---------------- */

bool recInit(void)
{
    if (!FFat.begin(true, "/ffat", 10, "ffat")) {
        Serial.println("[rec] FFat mount failed");
        s_mounted = false;
        return false;
    }
    s_mounted = true;
    if (!FFat.exists(REC_DIR)) FFat.mkdir(REC_DIR);
    scanDir();
    Serial.printf("[rec] fs total=%uKB free=%uKB items=%d next=%lu\n",
                  (unsigned)(recTotalBytes() / 1024), (unsigned)(recFreeBytes() / 1024), s_count,
                  (unsigned long)s_next_id);
    for (int i = 0; i < s_count; i++) {
        Serial.printf("[rec]   #%d id=%lu epoch=%lu frames=%lu\n", i, (unsigned long)s_items[i].id,
                      (unsigned long)s_items[i].epoch, (unsigned long)s_items[i].frames);
    }
    return true;
}

uint32_t recTotalBytes(void) { return s_mounted ? (uint32_t)FFat.totalBytes() : 0; }
uint32_t recFreeBytes(void) { return s_mounted ? (uint32_t)FFat.freeBytes() : 0; }

int recCount(void) { return s_count; }

bool recItemAt(int i, uint32_t *epoch, uint32_t *frames)
{
    if (i < 0 || i >= s_count) return false;
    if (epoch) *epoch = s_items[i].epoch;
    if (frames) *frames = s_items[i].frames;
    return true;
}

static void removeFileOf(const Item &it)
{
    char path[40];
    fileName(it.id, path, sizeof(path));
    FFat.remove(path);
}

static void dropFirst(void)
{
    if (s_count == 0) return;
    if (s_reading) {
        s_rfile.close();
        s_reading = false;
    }
    removeFileOf(s_items[0]);
    for (int i = 0; i < s_count - 1; i++) s_items[i] = s_items[i + 1];
    s_count--;
}

bool recBegin(uint32_t epoch)
{
    if (!s_mounted) return false;
    if (s_writing) recEnd();

    /* 剩余空间不够再录 30 秒就先腾最旧的（还没发出去的） */
    const uint32_t need = 300 * 20 * REC_FRAME_BYTES / 1000;   /* 30s */
    while (recFreeBytes() < need && s_count > 0) {
        Serial.println("[rec] low space -> drop oldest queued clip");
        dropFirst();
    }
    if (recFreeBytes() < need) return false;

    uint32_t id = s_next_id++;
    char path[40];
    fileName(id, path, sizeof(path));
    uint32_t t0 = millis();
    s_wfile = FFat.open(path, FILE_WRITE);
    if (!s_wfile) {
        Serial.printf("[rec] open %s failed\n", path);
        return false;
    }
    uint8_t hdr[REC_FRAME_BYTES];
    makeHeader(hdr, epoch, id);
    s_wfile.write(hdr, sizeof(hdr));
    uint32_t dt = millis() - t0;
    if (dt > s_max_write_ms) s_max_write_ms = dt;

    s_writing = true;
    s_w_id = id;
    s_w_epoch = epoch;
    s_w_frames = 0;
    s_wbuf_n = 0;
    Serial.printf("[rec] begin %s free=%uKB open=%ums\n", path, (unsigned)(recFreeBytes() / 1024),
                  (unsigned)dt);
    return true;
}

static void flushWbuf(void)
{
    if (s_wbuf_n == 0 || !s_wfile) return;
    size_t n = (size_t)s_wbuf_n * REC_FRAME_BYTES;
    uint32_t t0 = millis();
    s_wfile.write(s_wbuf, n);
    uint32_t dt = millis() - t0;
    if (dt > s_max_write_ms) s_max_write_ms = dt;
    s_wbuf_n = 0;
}

void recWrite(const uint8_t *frame)
{
    if (!s_writing) return;
    memcpy(s_wbuf + (size_t)s_wbuf_n * REC_FRAME_BYTES, frame, REC_FRAME_BYTES);
    if (++s_wbuf_n >= WFLUSH_FRAMES) flushWbuf();
    s_w_frames++;
}

void recEnd(void)
{
    if (!s_writing) return;
    flushWbuf();
    uint32_t t_close = millis();
    s_wfile.close();
    uint32_t dt_close = millis() - t_close;
    s_writing = false;

    char path[40];
    fileName(s_w_id, path, sizeof(path));
    if (s_w_frames == 0) {
        FFat.remove(path);
        return;
    }
    if (s_count >= REC_MAX_ITEMS) dropFirst();
    Item it = {s_w_id, s_w_epoch, s_w_frames};
    s_items[s_count++] = it;
    Serial.printf("[rec] end %s frames=%lu dur=%lus queued=%d close=%ums\n", path,
                  (unsigned long)s_w_frames, (unsigned long)(s_w_frames / 50), s_count,
                  (unsigned)dt_close);
    if (dt_close > s_max_write_ms) s_max_write_ms = dt_close;
}

bool recRecording(void) { return s_writing; }
uint32_t recRecordingFrames(void) { return s_w_frames; }

uint32_t recMaxWriteMs(void) { return s_max_write_ms; }
void recResetMaxWriteMs(void) { s_max_write_ms = 0; }

bool recOpenOldest(void)
{
    if (s_count == 0 || s_reading) return false;
    char path[40];
    fileName(s_items[0].id, path, sizeof(path));
    s_rfile = FFat.open(path, FILE_READ);
    if (!s_rfile) {
        Serial.printf("[rec] reopen %s failed, dropping\n", path);
        dropFirst();
        return false;
    }
    s_rfile.seek(REC_FRAME_BYTES);   /* 跳过元数据 */
    s_reading = true;
    return true;
}

int recReadFrame(uint8_t *out)
{
    if (!s_reading) return -1;
    size_t n = s_rfile.read(out, REC_FRAME_BYTES);
    if (n == REC_FRAME_BYTES) return 1;
    return 0;
}

void recFinishOldest(bool delivered)
{
    if (s_reading) {
        s_rfile.close();
        s_reading = false;
    }
    if (s_count == 0) return;
    if (!delivered) {
        /* 中途放弃（比如用户按了开始录音）：条目留着，下次再发 */
        Serial.printf("[rec] replay aborted, %d still queued\n", s_count);
        return;
    }
    uint32_t id = s_items[0].id;
    uint32_t t0 = millis();
    dropFirst();
    uint32_t dt = millis() - t0;
    if (dt > s_max_write_ms) s_max_write_ms = dt;
    Serial.printf("[rec] delivered id=%lu, %d left (%ums)\n", (unsigned long)id, s_count,
                  (unsigned)dt);
}

bool recDropOldest(void)
{
    if (s_count == 0) return false;
    dropFirst();
    return true;
}

void recDropAll(void)
{
    while (s_count > 0) dropFirst();
}
