#pragma once

#include <stdbool.h>
#include <stdint.h>

#include "driver/i2c_master.h"
#include "esp_err.h"

/* ---- Chain Captain 引脚（官方 board_M5ChainCaptain） ---- */
#define PIN_I2C_SCL 2
#define PIN_I2C_SDA 3

#define PIN_I2S_MCLK 40
#define PIN_I2S_BCLK 38
#define PIN_I2S_WS 41
#define PIN_I2S_DIN 39  /* codec ADC -> ESP32（麦克风） */
#define PIN_I2S_DOUT 42 /* ESP32 -> codec DAC（扬声器） */

#define PIN_PA_EN 21

#define IOE_ADDR 0x4F
#define PM1_ADDR 0x6E

esp_err_t board_init(void);
i2c_master_bus_handle_t board_i2c_bus(void);

/** 打开/关闭 codec 与麦克风的 3V3 电源（M5IOE1 G5）。 */
esp_err_t board_codec_power(bool on);

/** AW8737A 功放使能；纯录音保持关闭，省电也没有底噪。 */
esp_err_t board_speaker_enable(bool on);

/** 电池电压 mV，读不到返回 -1。 */
int board_battery_mv(void);
