#include "buttons.h"

#include "board.h"
#include "driver/gpio.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

static const char *TAG = "btn";

#define POLL_MS 15
#define DEBOUNCE_TICKS 2 /* 连续 2 次（≈30ms）读到同一电平才算数 */

typedef struct {
    int gpio;
    const char *name;
    int stable;      /* 消抖后的电平，1=松开 */
    int last_raw;
    int same_count;
} btn_t;

static btn_t s_btns[] = {
    {.gpio = 1, .name = "KEYA", .stable = 1, .last_raw = 1},
    {.gpio = 4, .name = "KEYB", .stable = 1, .last_raw = 1},
    {.gpio = 5, .name = "KEYC", .stable = 1, .last_raw = 1},
};

static button_cb_t s_cb;

static void btn_task(void *arg)
{
    while (true) {
        for (int i = 0; i < (int)(sizeof(s_btns) / sizeof(s_btns[0])); i++) {
            btn_t *b = &s_btns[i];
            int raw = gpio_get_level(b->gpio);
            if (raw != b->last_raw) {
                b->last_raw = raw;
                b->same_count = 0;
                continue;
            }
            if (b->same_count < DEBOUNCE_TICKS) {
                b->same_count++;
                continue;
            }
            if (raw != b->stable) {
                b->stable = raw;
                if (raw == 0) { /* 按下沿 */
                    ESP_LOGI(TAG, "%s pressed", b->name);
                    if (s_cb != NULL) s_cb(i);
                }
            }
        }
        vTaskDelay(pdMS_TO_TICKS(POLL_MS));
    }
}

void buttons_init(button_cb_t cb)
{
    s_cb = cb;
    for (int i = 0; i < (int)(sizeof(s_btns) / sizeof(s_btns[0])); i++) {
        gpio_config_t cfg = {
            .pin_bit_mask = 1ULL << s_btns[i].gpio,
            .mode = GPIO_MODE_INPUT,
            .pull_up_en = GPIO_PULLUP_ENABLE,
            .pull_down_en = GPIO_PULLDOWN_DISABLE,
            .intr_type = GPIO_INTR_DISABLE,
        };
        gpio_config(&cfg);
    }
    xTaskCreatePinnedToCore(btn_task, "btn", 3072, NULL, 5, NULL, 0);
    ESP_LOGI(TAG, "buttons ready (A=G1 B=G4 C=G5)");
}
