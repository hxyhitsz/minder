#pragma once

#include <stdint.h>

/*
 * IMA ADPCM（4bit）编解码 —— 从 firmware/main/adpcm.c 原样移植。
 *
 * 16kHz 单声道压到 64kbps，手机端用同款算法解。
 * 每帧都把 (pred, index) 带在包头里，丢一帧不会让后续解码跑飞。
 */
typedef struct {
    int16_t pred;
    int8_t index;
} adpcm_state_t;

#ifdef __cplusplus
extern "C" {
#endif

void adpcm_reset(adpcm_state_t *st);
void adpcm_encode(adpcm_state_t *st, const int16_t *in, int n, uint8_t *out);
void adpcm_decode(adpcm_state_t *st, const uint8_t *in, int nbytes, int16_t *out);

#ifdef __cplusplus
}
#endif
