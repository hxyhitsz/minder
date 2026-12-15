/*
 * Chain Captain (SKU C160) 板级初始化。
 *
 * 引脚与上电时序抄自 M5Stack 官方 UIFlow 板级代码
 * (uiflow-micropython / m5stack/boards/M5STACK_ChainCaptain/board_init.c)，
 * 也就是 M5Unified 的 board_M5ChainCaptain：
 *   - 音频 codec 电源由 M5IOE1 的 G5 控制（PYG5 / IOEG5_CODER_L3B_EN）
 *   - 板子 3V3 主电源上电默认就是开的，不需要写 M5PM1
 *   - AW8737A 功放使能在 GPIO21（只放音才需要拉高）
 */
#include "board.h"

#include <string.h>

#include "driver/gpio.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

static const char *TAG = "board";

static i2c_master_bus_handle_t s_bus;
static i2c_master_dev_handle_t s_ioe;
static i2c_master_dev_handle_t s_pm1;

/* M5IOE1 寄存器（与官方库一致） */
#define IOE_REG_I2C_CFG 0x23
#define IOE_REG_GPIO_MODE_L 0x03
#define IOE_REG_GPIO_OUT_L 0x05
#define IOE_REG_GPIO_DRV_L 0x13

/* G5 在 OUT_L 里的位（bit0=P1 ... bit7=P8，所以 P5 = bit4） */
#define IOE_G5_AUDIO_PWR (1u << 4)

/* M5PM1 寄存器 */
#define PM1_REG_VBAT_L 0x22
#define PM1_REG_VBAT_H 0x23

static esp_err_t ioe_write(uint8_t reg, uint8_t val)
{
    uint8_t buf[2] = {reg, val};
    return i2c_master_transmit(s_ioe, buf, sizeof(buf), 100);
}

static esp_err_t ioe_read(uint8_t reg, uint8_t *val)
{
    return i2c_master_transmit_receive(s_ioe, &reg, 1, val, 1, 100);
}

static esp_err_t ioe_update(uint8_t reg, uint8_t mask, bool set)
{
    uint8_t v = 0;
    esp_err_t err = ioe_read(reg, &v);
    if (err != ESP_OK) {
        return err;
    }
    v = set ? (v | mask) : (v & (uint8_t)~mask);
    return ioe_write(reg, v);
}

i2c_master_bus_handle_t board_i2c_bus(void)
{
    return s_bus;
}

esp_err_t board_codec_power(bool on)
{
    if (s_ioe == NULL) {
        return ESP_ERR_INVALID_STATE;
    }
    return ioe_update(IOE_REG_GPIO_OUT_L, IOE_G5_AUDIO_PWR, on);
}

esp_err_t board_speaker_enable(bool on)
{
    return gpio_set_level(PIN_PA_EN, on ? 1 : 0);
}

int board_battery_mv(void)
{
    if (s_pm1 == NULL) {
        return -1;
    }
    uint8_t lo = 0, hi = 0;
    if (i2c_master_transmit_receive(s_pm1, (uint8_t[]){PM1_REG_VBAT_L}, 1, &lo, 1, 100) != ESP_OK) {
        return -1;
    }
    if (i2c_master_transmit_receive(s_pm1, (uint8_t[]){PM1_REG_VBAT_H}, 1, &hi, 1, 100) != ESP_OK) {
        return -1;
    }
    int mv = (int)(((hi & 0x0F) << 8) | lo);
    /* 读数明显不合理时当成未知（M5PM1 的 VBAT 编码还没完全对上） */
    return (mv < 3000 || mv > 4400) ? -1 : mv;
}

esp_err_t board_init(void)
{
    esp_err_t err;

    /* 1) I2C：SCL=G2 SDA=G3 */
    i2c_master_bus_config_t bus_cfg = {
        .clk_source = I2C_CLK_SRC_DEFAULT,
        .i2c_port = I2C_NUM_0,
        .scl_io_num = PIN_I2C_SCL,
        .sda_io_num = PIN_I2C_SDA,
        .glitch_ignore_cnt = 7,
        .flags.enable_internal_pullup = true,
    };
    err = i2c_new_master_bus(&bus_cfg, &s_bus);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "i2c bus init failed: %s", esp_err_to_name(err));
        return err;
    }

    /* 1.5) 总线扫描：把挂在 G2/G3 上的设备都找出来，方便定位硬件问题 */
    ESP_LOGI(TAG, "I2C scan:");
    for (uint8_t addr = 0x08; addr < 0x78; addr++) {
        if (i2c_master_probe(s_bus, addr, 50) == ESP_OK) {
            ESP_LOGI(TAG, "  found 0x%02X", addr);
        }
    }

    /* 2) M5IOE1 @0x4F */
    i2c_device_config_t ioe_cfg = {
        .dev_addr_length = I2C_ADDR_BIT_LEN_7,
        .device_address = IOE_ADDR,
        .scl_speed_hz = 100000,
    };
    err = i2c_master_bus_add_device(s_bus, &ioe_cfg, &s_ioe);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "add M5IOE1 failed: %s", esp_err_to_name(err));
        return err;
    }
    if (ioe_write(IOE_REG_I2C_CFG, 0x00) != ESP_OK) {
        ESP_LOGE(TAG, "M5IOE1 不应答（写 I2C_CFG 失败）");
    }                       /* 100kHz，不睡眠 */
    ioe_update(IOE_REG_GPIO_DRV_L, IOE_G5_AUDIO_PWR, false); /* 默认驱动能力 */
    ioe_update(IOE_REG_GPIO_MODE_L, IOE_G5_AUDIO_PWR, true); /* G5 设为输出 */
    if (ioe_update(IOE_REG_GPIO_OUT_L, IOE_G5_AUDIO_PWR, false) != ESP_OK) {
        ESP_LOGE(TAG, "M5IOE1 G5 拉低失败");
    }
    vTaskDelay(pdMS_TO_TICKS(10));

    /* 3) 功放使能脚，先关掉（只录音时不需要） */
    gpio_reset_pin(PIN_PA_EN);
    gpio_set_direction(PIN_PA_EN, GPIO_MODE_OUTPUT);
    gpio_set_level(PIN_PA_EN, 0);

    /* 4) M5PM1 @0x6E：只用来读电池电压，读失败不影响录音 */
    i2c_device_config_t pm1_cfg = {
        .dev_addr_length = I2C_ADDR_BIT_LEN_7,
        .device_address = PM1_ADDR,
        .scl_speed_hz = 100000,
    };
    if (i2c_master_bus_add_device(s_bus, &pm1_cfg, &s_pm1) != ESP_OK) {
        ESP_LOGW(TAG, "M5PM1 不可用，电池电压读不到（不影响录音）");
        s_pm1 = NULL;
    }

    int mv = board_battery_mv();
    ESP_LOGI(TAG, "board init ok (bat=%d mV%s)", mv, (mv < 3000 || mv > 4400) ? " ?" : "");
    return ESP_OK;
}
