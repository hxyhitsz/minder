#pragma once

#include <stdint.h>

/*
 * BLE 链路（NimBLE-Arduino）。
 *
 * UUID 与 ESP-IDF 那版固件完全一致，所以现有手机 App 不用改就能连。
 *   Service 6d69632d-0001-4d35-5354-414700000000
 *   Audio   ...0001  Notify   音频帧
 *   Control ...0002  Write    开始/停止/增益/编码
 *   Status  ...0003  Read     电量
 *   Event   ...0004  Notify   按键事件 [type][id]
 */

#define MIC_CMD_START 0x01
#define MIC_CMD_STOP 0x02
#define MIC_CMD_GAIN 0x03
#define MIC_CMD_CODEC 0x04
#define MIC_CMD_SET_TIME 0x05     /* arg: 4B LE 本地 epoch 秒 */
#define MIC_CMD_QUEUE_ACK 0x06    /* 客户端声明"我能收回溯录音"，不带参数 */
#define MIC_CMD_QUEUE_DELETE 0x07 /* arg: [idx] 或 0xFF 全删 */
#define MIC_CMD_QUEUE_REPLAY 0x08 /* arg: [idx] 或 0xFF 全部补发 */

#define MIC_EVT_BUTTON 0x01

/* EVENT 0x01 的按键 id。前几个是"让手机干某事"的语义，不是物理键位。
 * 手机端收到 id 后决定动作（0 = 录音开关，6/7 = 短视频上/下滑）。 */
#define MIC_KEY_REC_TOGGLE 0
#define MIC_KEY_REC_UNDO 1
#define MIC_KEY_NEXT_VIDEO 6   /* G5 短按：上滑，下一个视频 */
#define MIC_KEY_PREV_VIDEO 7   /* G5 长按：下滑，上一个视频 */
#define MIC_EVT_QUEUE_ITEM 0x03  /* [type][idx][total][dur u16][epoch u32] */
#define MIC_EVT_REPLAY_BEGIN 0x04
#define MIC_EVT_REPLAY_END 0x05

/* 音频包头 flags 位：这条不是实时采集的，是补发的队列录音 */
#define MIC_AUDIO_FLAG_REPLAY 0x02

void bleInit(void);

bool bleConnected(void);

/* ---- 多设备 / 目标切换 ---- */
#define BLE_MAX_PEERS 3
int blePeerCount(void);
const char *blePeerName(int idx);   /* 客户端自报的名字，没报就是 "device" */
int bleTargetIndex(void);           /* 当前音频送往哪台，-1 = 没有 */
const char *bleTargetName(void);
void bleCycleTarget(void);          /* NEXT 键：切下一台 */
uint16_t bleMtu(void);

/** 发一帧音频；没连接就静默丢弃。返回 0 成功。 */
int bleSendAudio(const uint8_t *data, uint16_t len);

/** 发按键事件。 */
int bleSendEvent(uint8_t type, uint8_t id);

/** 发任意长度的事件（type 打头，最多 19 字节）。 */
int bleSendEventRaw(uint8_t type, const uint8_t *payload, uint8_t len);

/** 当前目标设备是否声明过能接收补发录音（MIC_CMD_QUEUE_ACK）。 */
bool bleTargetQueueReady(void);

/** notify 失败次数（连接事件塞不下会丢，用来看节流效果）。 */
uint32_t bleNotifyFail(void);

/** 更新 Status 特征里的电量/状态。 */
void bleSetStatus(uint16_t batteryMv, uint8_t state);

/** 手机下发的控制指令回调（在 BLE 任务上下文里调用，别做重活）。 */
typedef void (*ble_cmd_cb_t)(uint8_t op, const uint8_t *arg, int len);
void bleSetCmdCallback(ble_cmd_cb_t cb);

/** 手机推过来的整段文本（分片已拼好）。 */
typedef void (*ble_text_cb_t)(const char *utf8);
void bleSetTextCallback(ble_text_cb_t cb);

/** 主动断掉当前连接（链路疑似僵死时用，断开后会自动重新广播）。 */
void bleForceDisconnect(void);
