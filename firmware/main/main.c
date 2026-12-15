/*
 * Chain Captain BLE 麦克风固件
 *
 * 数据流：ES8311 ADC -> I2S(16k/mono) -> ADPCM 4bit 压缩 -> BLE Notify -> 手机 App
 *
 * 包格式（8 字节头 + 负载）：
 *   [0] seq        包序号，App 用来查丢包
 *   [1] len        负载长度
 *   [2] codec      0=raw(8k, 采样已抽掉一半) 1=adpcm(16k)
 *   [3] flags      保留
 *   [4..5] pred    ADPCM 预测值 (int16 LE)，每包带状态，丢包不会污染后续帧
 *   [6] index      ADPCM 步长索引
 *   [7] reserved
 */
#include <inttypes.h>
#include <string.h>

#include "adpcm.h"
#include "audio_in.h"
#include "ble_mic.h"
#include "board.h"
#include "buttons.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs_flash.h"

static const char *TAG = "mic";

/* 联调开关：>0 时，连上后等这么多秒自动模拟按一下 KEYA（用来验证按键链路，
 * 不需要真的用手按）。正式固件保持 0。 */
#ifndef SIM_BUTTON_TEST
#define SIM_BUTTON_TEST 0
#endif

#define SAMPLE_RATE 16000
#define FRAME_MS 20
#define FRAME_SAMPLES (SAMPLE_RATE / 1000 * FRAME_MS) /* 320 */
#define ADPCM_BYTES (FRAME_SAMPLES / 2)               /* 160 */
#define HDR_LEN 8
#define PKT_MAX (HDR_LEN + 320)

#define CODEC_RAW8K 0
#define CODEC_ADPCM16K 1

static volatile bool s_streaming;
static volatile uint8_t s_codec = CODEC_ADPCM16K;
static volatile float s_gain_db = 30.0f;
static volatile bool s_codec_dirty;

/* 按一下 KEYA：立刻开流并通知 App 开始/停止录音。
 * 板子先开流，App 那边紧接着建录音，音频先进抖动缓冲，不会有前摇丢字。 */
static void on_button(int id)
{
    if (id != BTN_KEYA) {
        return;
    }
    if (!ble_mic_connected()) {
        ESP_LOGW(TAG, "未连接，按键忽略");
        return;
    }
    s_streaming = true;
    ble_mic_send_event(MIC_EVT_BUTTON, (uint8_t)id);
    ESP_LOGI(TAG, "KEYA -> 事件已发送");
}

static void on_cmd(uint8_t op, const uint8_t *arg, int len)
{
    switch (op) {
        case MIC_CMD_START:
            s_streaming = true;
            ESP_LOGI(TAG, "stream start (codec=%d)", s_codec);
            break;
        case MIC_CMD_STOP:
            s_streaming = false;
            ESP_LOGI(TAG, "stream stop");
            break;
        case MIC_CMD_GAIN:
            if (len >= 1) {
                s_gain_db = (float)arg[0];
                audio_in_set_gain(s_gain_db);
                ESP_LOGI(TAG, "gain -> %.0f dB", s_gain_db);
            }
            break;
        case MIC_CMD_CODEC:
            if (len >= 1 && (arg[0] == CODEC_RAW8K || arg[0] == CODEC_ADPCM16K)) {
                s_codec = arg[0];
                s_codec_dirty = true;
                ESP_LOGI(TAG, "codec -> %d", s_codec);
            }
            break;
        default:
            ESP_LOGW(TAG, "unknown cmd 0x%02x", op);
            break;
    }
}

static volatile uint32_t s_frames_in_window;
static volatile uint32_t s_dup_blocks;

static void mic_task(void *arg)
{
    static int16_t pcm[FRAME_SAMPLES];
    static uint8_t pkt[PKT_MAX];
    adpcm_state_t st;
    adpcm_reset(&st);
    uint8_t seq = 0;

    while (true) {
        if (!audio_in_ready()) {
            vTaskDelay(pdMS_TO_TICKS(200));
            continue;
        }

        int n = audio_in_read(pcm, FRAME_SAMPLES);
        if (n != FRAME_SAMPLES) {
            vTaskDelay(pdMS_TO_TICKS(10));
            continue;
        }

        if (s_codec_dirty) {
            adpcm_reset(&st);
            s_codec_dirty = false;
        }

        /* 不推流时也要一直读，否则 I2S DMA 会溢出 */
        if (!s_streaming) {
            continue;
        }

        if (s_codec == CODEC_ADPCM16K) {
            pkt[0] = seq++;
            pkt[1] = ADPCM_BYTES;
            pkt[2] = CODEC_ADPCM16K;
            pkt[3] = 0;
            pkt[4] = (uint8_t)(st.pred & 0xFF);
            pkt[5] = (uint8_t)((st.pred >> 8) & 0xFF);
            pkt[6] = (uint8_t)st.index;
            pkt[7] = 0;
            adpcm_encode(&st, pcm, FRAME_SAMPLES, &pkt[HDR_LEN]);
            ble_mic_send_frame(pkt, HDR_LEN + ADPCM_BYTES);
            s_frames_in_window++;
            {   /* 检查相邻两次 I2S 读是不是同一块数据（同一缓冲被读两遍） */
                static int16_t prev[FRAME_SAMPLES];
                static bool has_prev;
                if (has_prev && memcmp(prev, pcm, sizeof(prev)) == 0) {
                    s_dup_blocks++;
                }
                memcpy(prev, pcm, sizeof(prev));
                has_prev = true;
            }
        } else {
            /* raw 8k：16k 隔点抽样成 8k，20ms 分成两包各 10ms(160B) */
            static int16_t ds[FRAME_SAMPLES / 2];
            for (int i = 0; i < FRAME_SAMPLES / 2; i++) {
                ds[i] = pcm[i * 2];
            }
            for (int half = 0; half < 2; half++) {
                pkt[0] = seq++;
                pkt[1] = 160;
                pkt[2] = CODEC_RAW8K;
                pkt[3] = 0;
                memset(&pkt[4], 0, 4);
                memcpy(&pkt[HDR_LEN], &ds[half * 80], 160);
                ble_mic_send_frame(pkt, HDR_LEN + 160);
            }
        }
    }
}

/* 每秒钟报一次实际推流速率：正常应该是 50 fps（20ms 一帧，16000 采样/秒） */
static void fps_task(void *arg)
{
    int64_t last = esp_timer_get_time();
    while (true) {
        vTaskDelay(pdMS_TO_TICKS(5000));
        int64_t now = esp_timer_get_time();
        uint32_t n = s_frames_in_window;
        s_frames_in_window = 0;
        if (n > 0) {
            int64_t dt = now - last;
            ESP_LOGI(TAG, "fps=%u 帧间隔=%dms 等效采样率=%.0fHz 重复块=%" PRIu32,
                     (unsigned)n, (int)(dt / 1000 / (n ? n : 1)),
                     (double)n * FRAME_SAMPLES * 1000000.0 / (double)dt, s_dup_blocks);
            s_dup_blocks = 0;
        }
        last = now;
    }
}

static void status_task(void *arg)
{
    bool sim_done = (SIM_BUTTON_TEST <= 0);
    while (true) {
        ble_mic_set_status((uint16_t)(board_battery_mv() < 0 ? 0 : board_battery_mv()),
                           s_streaming ? 1 : 0);
        if (!sim_done && ble_mic_connected()) {
            ESP_LOGW(TAG, "SIM: %d 秒后模拟按下 KEYA", SIM_BUTTON_TEST);
            vTaskDelay(pdMS_TO_TICKS(SIM_BUTTON_TEST * 1000));
            sim_done = true;
            on_button(BTN_KEYA);
        }
        vTaskDelay(pdMS_TO_TICKS(2000));
    }
}

void app_main(void)
{
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        nvs_flash_erase();
        nvs_flash_init();
    }

    ESP_ERROR_CHECK(board_init());
    ESP_ERROR_CHECK(audio_in_init(SAMPLE_RATE));
    ESP_ERROR_CHECK(ble_mic_init());

    ble_mic_set_cmd_cb(on_cmd);
    buttons_init(on_button);
    xTaskCreatePinnedToCore(fps_task, "fps", 3072, NULL, 2, NULL, 0);

    xTaskCreatePinnedToCore(mic_task, "mic", 4096, NULL, 8, NULL, 1);
    xTaskCreatePinnedToCore(status_task, "status", 3072, NULL, 3, NULL, 0);

    ESP_LOGI(TAG, "ready: %d Hz, adpcm %d B / %d ms", SAMPLE_RATE, ADPCM_BYTES, FRAME_MS);
}
