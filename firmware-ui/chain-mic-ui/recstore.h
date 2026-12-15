#pragma once

#include <stdint.h>

/*
 * 板端录音队列（FFat / FATFS）。
 *
 * 为什么存在：蓝牙没连上（或者中途断了）的时候麦克风照录，
 * 音频按帧落盘；等设备连上并声明"能收回溯"以后再一条一条补发。
 *
 * 存储格式刻意保持"就是 BLE 音频帧原样"：
 *   每条录音 = 若干个 168 字节的记录 = [seq][len][codec][flags][pred][pred][idx][rsv][160B ADPCM]
 * 补发时把 seq/flags 改掉直接 notify，不需要重新编码，音质和实时流完全一致。
 * 168/160 只多 5% 体积，换来解码状态（pred/index）不会丢。
 *
 * 目录布局：
 *   /rec/idx.bin      队列索引（magic + count + 每条 {id, epoch, frames}）
 *   /rec/r00001.adp   一条录音
 */

#define REC_FRAME_BYTES 168
#define REC_MAX_ITEMS 32

/** 挂载文件系统并恢复上次断电前的队列。返回 false = 没文件系统可用。 */
bool recInit(void);

/** 文件系统总容量 / 剩余容量（字节）。 */
uint32_t recTotalBytes(void);
uint32_t recFreeBytes(void);

/* ---- 队列查询（i=0 是最旧的一条） ---- */
int recCount(void);
bool recItemAt(int i, uint32_t *epoch, uint32_t *frames);

/** 开始一条新录音。epoch 传 0 表示时钟未知（界面显示 T+）。 */
bool recBegin(uint32_t epoch);

/** 追加一帧（REC_FRAME_BYTES 字节，原样 BLE 包）。 */
void recWrite(const uint8_t *frame);

/** 收尾：帧数 >0 就入队，==0 就把空文件删掉。 */
void recEnd(void);

bool recRecording(void);
uint32_t recRecordingFrames(void);

/** 单次刷盘最长时间（ms）—— 这个值会直接变成主循环的卡顿。 */
uint32_t recMaxWriteMs(void);
void recResetMaxWriteMs(void);

/* ---- 补发 ---- */

/** 打开最旧的一条准备读。 */
bool recOpenOldest(void);

/** 读一帧到 out（REC_FRAME_BYTES 字节）。返回 1=成功，0=读完，-1=出错。 */
int recReadFrame(uint8_t *out);

/** 关闭当前补发文件；delivered=true 就删掉（已成功送达）。 */
void recFinishOldest(bool delivered);

/** 丢弃最旧的一条（空间不足时调用）。 */
bool recDropOldest(void);

/** 丢掉所有待发录音。 */
void recDropAll(void);
