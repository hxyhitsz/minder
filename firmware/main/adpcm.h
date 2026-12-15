#pragma once

#include <stdint.h>

/*
 * IMA ADPCM（4bit）编解码。
 *
 * 选它而不是 LC3/Opus 的原因：编码器只有几十行、零依赖、不需要 PSRAM，
 * 16kHz 单声道压到 64kbps，BLE 完全吃得下；手机端解码同样是几十行 Java。
 *
 * 每帧都把 (pred, index) 带在包头里，所以任何一帧丢了也不会让后面的
 * 解码状态跑飞 —— 这是弱网下最省心的做法。
 */
typedef struct {
    int16_t pred;
    int8_t index;
} adpcm_state_t;

void adpcm_reset(adpcm_state_t *st);

/** 编码 n 个采样（n 必须是偶数）到 out，输出 n/2 字节。 */
void adpcm_encode(adpcm_state_t *st, const int16_t *in, int n, uint8_t *out);

/** 解码 nbytes 字节到 out，输出 nbytes*2 个采样。 */
void adpcm_decode(adpcm_state_t *st, const uint8_t *in, int nbytes, int16_t *out);
