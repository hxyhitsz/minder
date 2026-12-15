#pragma once

#include <stdbool.h>
#include <stdint.h>

#include "esp_err.h"

/* 控制指令（App 写入 Control 特征） */
#define MIC_CMD_START 0x01 /* 开始推流 */
#define MIC_CMD_STOP 0x02  /* 停止推流 */
#define MIC_CMD_GAIN 0x03  /* 后续 1 字节：麦克风增益 dB */
#define MIC_CMD_CODEC 0x04 /* 后续 1 字节：0=raw8k, 1=adpcm16k */

typedef void (*ble_mic_cmd_cb_t)(uint8_t op, const uint8_t *arg, int len);

esp_err_t ble_mic_init(void);
bool ble_mic_connected(void);

/** 发一帧音频；没连接 / MTU 不够 返回负值，调用方直接丢帧。 */
int ble_mic_send_frame(const uint8_t *data, uint16_t len);

/** 发一个事件（按键等）给 App。type 见 MIC_EVT_*。 */
int ble_mic_send_event(uint8_t type, uint8_t data);

#define MIC_EVT_BUTTON 0x01 /* data = BTN_KEYA/B/C */

void ble_mic_set_cmd_cb(ble_mic_cmd_cb_t cb);

/** 更新 Status 特征里对外暴露的电量/状态。 */
void ble_mic_set_status(uint16_t battery_mv, uint8_t state);
