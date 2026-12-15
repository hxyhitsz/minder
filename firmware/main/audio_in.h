#pragma once

#include <stdbool.h>
#include <stdint.h>

#include "esp_err.h"

/** 初始化 I2S + ES8311（麦克风通路）。成功返回 ESP_OK。 */
esp_err_t audio_in_init(uint32_t sample_rate);

/** 读 samples 个 16bit 单声道采样；返回读到的采样数，<0 表示错误。 */
int audio_in_read(int16_t *buf, int samples);

/** 麦克风 PGA 增益（dB）。ES8311 大约 0~42dB 可用。 */
esp_err_t audio_in_set_gain(float db);

bool audio_in_ready(void);
