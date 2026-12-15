/*
 * I2S + ES8311 麦克风采集。
 *
 * 与官方 UIFlow 板级代码保持同一套参数：I2S0 master、16bit、MCLK 由 ESP32 输出，
 * codec 走 esp_codec_dev 的通用驱动。ES8311 是 I2C 从机（0x18），挂在 board 的 I2C 总线上。
 */
#include "audio_in.h"

#include <inttypes.h>

#include "board.h"
#include "driver/i2s_std.h"
#include "esp_check.h"
#include "esp_codec_dev.h"
#include "esp_codec_dev_defaults.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

static const char *TAG = "audio";

/* 注意：esp_codec_dev 的 I2C 层内部会做 (addr >> 1)，所以要传 8bit 形式 0x30，
 * 而不是 7bit 的 0x18 —— 传 0x18 会被算成 0x0C，设备全程 NAK。 */
#define ES8311_I2C_ADDR (0x18 << 1)

static i2s_chan_handle_t s_tx;
static i2s_chan_handle_t s_rx;
static esp_codec_dev_handle_t s_dev;

bool audio_in_ready(void)
{
    return s_dev != NULL;
}

esp_err_t audio_in_init(uint32_t sample_rate)
{
    esp_err_t err;

    /* 1) codec 电源 */
    ESP_RETURN_ON_ERROR(board_codec_power(true), TAG, "codec power on failed");
    vTaskDelay(pdMS_TO_TICKS(50));

    /* 2) I2S */
    i2s_chan_config_t chan_cfg = I2S_CHANNEL_DEFAULT_CONFIG(I2S_NUM_0, I2S_ROLE_MASTER);
    chan_cfg.dma_desc_num = 4;
    chan_cfg.dma_frame_num = 256;
    err = i2s_new_channel(&chan_cfg, &s_tx, &s_rx);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "i2s_new_channel: %s", esp_err_to_name(err));
        return err;
    }

    i2s_std_config_t std_cfg = {
        .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(sample_rate),
        .slot_cfg = I2S_STD_PHILIPS_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_STEREO),
        .gpio_cfg = {
            .mclk = PIN_I2S_MCLK,
            .bclk = PIN_I2S_BCLK,
            .ws = PIN_I2S_WS,
            .dout = PIN_I2S_DOUT,
            .din = PIN_I2S_DIN,
        },
    };
    if ((err = i2s_channel_init_std_mode(s_tx, &std_cfg)) != ESP_OK) {
        ESP_LOGE(TAG, "tx init: %s", esp_err_to_name(err));
        return err;
    }
    if ((err = i2s_channel_init_std_mode(s_rx, &std_cfg)) != ESP_OK) {
        ESP_LOGE(TAG, "rx init: %s", esp_err_to_name(err));
        return err;
    }
    i2s_channel_enable(s_tx);
    i2s_channel_enable(s_rx);

    /* 3) ES8311（借用 esp_codec_dev 的通用 codec 框架） */
    audio_codec_i2s_cfg_t i2s_cfg = {
        .port = I2S_NUM_0,
        .rx_handle = s_rx,
        .tx_handle = s_tx,
    };
    const audio_codec_data_if_t *data_if = audio_codec_new_i2s_data(&i2s_cfg);
    if (data_if == NULL) {
        ESP_LOGE(TAG, "audio_codec_new_i2s_data failed");
        return ESP_FAIL;
    }

    audio_codec_i2c_cfg_t i2c_cfg = {
        .port = I2C_NUM_0,
        .addr = ES8311_I2C_ADDR,
        .bus_handle = board_i2c_bus(),
    };
    const audio_codec_ctrl_if_t *ctrl_if = audio_codec_new_i2c_ctrl(&i2c_cfg);
    const audio_codec_gpio_if_t *gpio_if = audio_codec_new_gpio();
    if (ctrl_if == NULL || gpio_if == NULL) {
        ESP_LOGE(TAG, "codec ctrl/gpio if failed");
        return ESP_FAIL;
    }

    es8311_codec_cfg_t es_cfg = {
        .ctrl_if = ctrl_if,
        .gpio_if = gpio_if,
        .codec_mode = ESP_CODEC_DEV_WORK_MODE_BOTH,
        .pa_pin = PIN_PA_EN,
        .use_mclk = true,
        .pa_reverted = false,
        .hw_gain = {
            .pa_voltage = 5.0,
            .codec_dac_voltage = 3.3,
        },
    };
    const audio_codec_if_t *codec_if = es8311_codec_new(&es_cfg);
    if (codec_if == NULL) {
        ESP_LOGE(TAG, "es8311_codec_new failed");
        return ESP_FAIL;
    }

    esp_codec_dev_cfg_t dev_cfg = {
        .dev_type = ESP_CODEC_DEV_TYPE_IN_OUT,
        .codec_if = codec_if,
        .data_if = data_if,
    };
    s_dev = esp_codec_dev_new(&dev_cfg);
    if (s_dev == NULL) {
        ESP_LOGE(TAG, "esp_codec_dev_new failed");
        return ESP_FAIL;
    }

    esp_codec_dev_sample_info_t fs = {
        .bits_per_sample = 16,
        .channel = 1,
        .channel_mask = 0,
        .sample_rate = sample_rate,
        .mclk_multiple = 0,
    };
    if ((err = esp_codec_dev_open(s_dev, &fs)) != ESP_OK) {
        ESP_LOGE(TAG, "codec open: %s", esp_err_to_name(err));
        s_dev = NULL;
        return err;
    }
    esp_codec_dev_set_in_gain(s_dev, 40.0f); /* 40dB：板载模拟麦偏小声 */
    board_speaker_enable(false);

    ESP_LOGI(TAG, "mic ready: %" PRIu32 " Hz mono", sample_rate);
    return ESP_OK;
}

int audio_in_read(int16_t *buf, int samples)
{
    if (s_dev == NULL) {
        return -1;
    }
    int bytes = samples * (int)sizeof(int16_t);
    int ret = esp_codec_dev_read(s_dev, buf, bytes);
    if (ret != ESP_CODEC_DEV_OK) {
        return -1;
    }
    return samples;
}

esp_err_t audio_in_set_gain(float db)
{
    if (s_dev == NULL) {
        return ESP_ERR_INVALID_STATE;
    }
    return esp_codec_dev_set_in_gain(s_dev, db);
}
