/*
 * BLE 音频外设（NimBLE GATT Server）。
 *
 * 只能走 GATT Notify：ESP32-S3 没有经典蓝牙，也没有 LE Audio 的 ISO 通道，
 * 所以手机系统不会把它当麦克风；必须要配套 App 来收。
 *
 * UUID 用 "mic-" 的 ASCII 打头，便于辨认：
 *   Service  6d69632d-0001-4d35-5354-414700000000
 *   Audio    6d69632d-0001-4d35-5354-414700000001  (Notify)
 *   Control  6d69632d-0001-4d35-5354-414700000002  (Write)
 *   Status   6d69632d-0001-4d35-5354-414700000003  (Read/Notify)
 */
#include "ble_mic.h"

#include <inttypes.h>
#include <string.h>

#include "esp_log.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

static const char *TAG = "ble";

/* BLE_UUID128_INIT 要的是小端字节序（字符串倒着写） */
static const ble_uuid128_t s_svc_uuid =
    BLE_UUID128_INIT(0x00, 0x00, 0x00, 0x00, 0x47, 0x41, 0x54, 0x53, 0x35, 0x4d, 0x01, 0x00, 0x2d, 0x63,
                     0x69, 0x6d);
static const ble_uuid128_t s_audio_uuid =
    BLE_UUID128_INIT(0x01, 0x00, 0x00, 0x00, 0x47, 0x41, 0x54, 0x53, 0x35, 0x4d, 0x01, 0x00, 0x2d, 0x63,
                     0x69, 0x6d);
static const ble_uuid128_t s_ctl_uuid =
    BLE_UUID128_INIT(0x02, 0x00, 0x00, 0x00, 0x47, 0x41, 0x54, 0x53, 0x35, 0x4d, 0x01, 0x00, 0x2d, 0x63,
                     0x69, 0x6d);
static const ble_uuid128_t s_event_uuid =
    BLE_UUID128_INIT(0x04, 0x00, 0x00, 0x00, 0x47, 0x41, 0x54, 0x53, 0x35, 0x4d, 0x01, 0x00, 0x2d, 0x63,
                     0x69, 0x6d);
static const ble_uuid128_t s_status_uuid =
    BLE_UUID128_INIT(0x03, 0x00, 0x00, 0x00, 0x47, 0x41, 0x54, 0x53, 0x35, 0x4d, 0x01, 0x00, 0x2d, 0x63,
                     0x69, 0x6d);

static uint8_t s_own_addr_type;
static uint16_t s_conn_handle = 0;
static uint16_t s_audio_handle;
static uint16_t s_status_handle;
static uint16_t s_event_handle;
static volatile bool s_subscribed;
static volatile bool s_event_subscribed;
static volatile uint32_t s_dropped;
static ble_mic_cmd_cb_t s_cmd_cb;
static uint8_t s_status[4] = {0, 0, 0, 0};

static int gatt_access(uint16_t conn_handle, uint16_t attr_handle, struct ble_gatt_access_ctxt *ctxt,
                       void *arg);

static const struct ble_gatt_chr_def s_chrs[] = {
    {
        .uuid = &s_audio_uuid.u,
        .access_cb = gatt_access,
        .arg = (void *)1,
        .flags = BLE_GATT_CHR_F_NOTIFY,
        .val_handle = &s_audio_handle,
    },
    {
        .uuid = &s_ctl_uuid.u,
        .access_cb = gatt_access,
        .arg = (void *)2,
        .flags = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_NO_RSP,
    },
    {
        .uuid = &s_event_uuid.u,
        .access_cb = gatt_access,
        .arg = (void *)4,
        .flags = BLE_GATT_CHR_F_NOTIFY,
        .val_handle = &s_event_handle,
    },
    {
        .uuid = &s_status_uuid.u,
        .access_cb = gatt_access,
        .arg = (void *)3,
        .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY,
        .val_handle = &s_status_handle,
    },
    {0},
};

static const struct ble_gatt_svc_def s_svcs[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &s_svc_uuid.u,
        .characteristics = s_chrs,
    },
    {0},
};

static int gatt_access(uint16_t conn_handle, uint16_t attr_handle, struct ble_gatt_access_ctxt *ctxt,
                       void *arg)
{
    intptr_t which = (intptr_t)arg;

    if (which == 3 && ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
        return os_mbuf_append(ctxt->om, s_status, sizeof(s_status)) == 0 ? 0
                                                                       : BLE_ATT_ERR_INSUFFICIENT_RES;
    }

    if (which == 2 && ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR) {
        uint8_t buf[20] = {0};
        uint16_t len = OS_MBUF_PKTLEN(ctxt->om);
        if (len > sizeof(buf)) {
            len = sizeof(buf);
        }
        if (os_mbuf_copydata(ctxt->om, 0, len, buf) != 0) {
            return BLE_ATT_ERR_UNLIKELY;
        }
        if (len >= 1 && s_cmd_cb != NULL) {
            s_cmd_cb(buf[0], &buf[1], len - 1);
        }
        return 0;
    }
    return 0;
}

void ble_mic_set_cmd_cb(ble_mic_cmd_cb_t cb)
{
    s_cmd_cb = cb;
}

bool ble_mic_connected(void)
{
    return s_conn_handle != 0 && s_subscribed;
}

int ble_mic_send_frame(const uint8_t *data, uint16_t len)
{
    if (s_conn_handle == 0 || !s_subscribed) {
        return -1;
    }
    uint16_t mtu = ble_att_mtu(s_conn_handle);
    if (mtu > 3 && len > (uint16_t)(mtu - 3)) {
        s_dropped++;
        return -2;
    }
    struct os_mbuf *om = ble_hs_mbuf_from_flat(data, len);
    if (om == NULL) {
        s_dropped++;
        return -3;
    }
    int rc = ble_gatts_notify_custom(s_conn_handle, s_audio_handle, om);
    if (rc != 0) {
        s_dropped++;
    }
    return rc;
}

static int gap_event(struct ble_gap_event *event, void *arg);

int ble_mic_send_event(uint8_t type, uint8_t data)
{
    if (s_conn_handle == 0 || !s_event_subscribed) {
        return -1;
    }
    uint8_t buf[2] = {type, data};
    struct os_mbuf *om = ble_hs_mbuf_from_flat(buf, sizeof(buf));
    if (om == NULL) {
        return -2;
    }
    return ble_gatts_notify_custom(s_conn_handle, s_event_handle, om);
}

static void advertise(void)
{
    struct ble_hs_adv_fields fields;
    memset(&fields, 0, sizeof(fields));
    fields.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    fields.uuids128 = &s_svc_uuid;
    fields.num_uuids128 = 1;
    fields.uuids128_is_complete = 1;
    /* 128bit UUID + flags 已经 21 字节，设备名放 scan response（广播包上限 31 字节） */

    int rc = ble_gap_adv_set_fields(&fields);
    if (rc != 0) {
        ESP_LOGE(TAG, "adv_set_fields: %d", rc);
        return;
    }

    struct ble_hs_adv_fields rsp;
    memset(&rsp, 0, sizeof(rsp));
    rsp.name = (uint8_t *)"ChainCaptain-Mic";
    rsp.name_len = strlen("ChainCaptain-Mic");
    rsp.name_is_complete = 1;
    rc = ble_gap_adv_rsp_set_fields(&rsp);
    if (rc != 0) {
        ESP_LOGW(TAG, "adv_rsp_set_fields: %d", rc);
    }

    struct ble_gap_adv_params params;
    memset(&params, 0, sizeof(params));
    params.conn_mode = BLE_GAP_CONN_MODE_UND;
    params.disc_mode = BLE_GAP_DISC_MODE_GEN;

    rc = ble_gap_adv_start(s_own_addr_type, NULL, BLE_HS_FOREVER, &params, gap_event, NULL);
    if (rc != 0 && rc != BLE_HS_EALREADY) {
        ESP_LOGE(TAG, "adv_start: %d", rc);
    } else {
        ESP_LOGI(TAG, "advertising as ChainCaptain-Mic");
    }
}

static int gap_event(struct ble_gap_event *event, void *arg)
{
    switch (event->type) {
        case BLE_GAP_EVENT_CONNECT:
            if (event->connect.status == 0) {
                s_conn_handle = event->connect.conn_handle;
                s_subscribed = false;
                s_event_subscribed = false;
                ESP_LOGI(TAG, "connected, conn=%d", s_conn_handle);
            } else {
                s_conn_handle = 0;
                advertise();
            }
            return 0;

        case BLE_GAP_EVENT_DISCONNECT:
            ESP_LOGI(TAG, "disconnect, reason=%d, dropped=%" PRIu32, event->disconnect.reason,
                     s_dropped);
            s_conn_handle = 0;
            s_subscribed = false;
            s_event_subscribed = false;
            advertise();
            return 0;

        case BLE_GAP_EVENT_ADV_COMPLETE:
            advertise();
            return 0;

        case BLE_GAP_EVENT_MTU:
            ESP_LOGI(TAG, "mtu updated: %d", event->mtu.value);
            return 0;

        case BLE_GAP_EVENT_SUBSCRIBE:
            if (event->subscribe.attr_handle == s_audio_handle) {
                s_subscribed = event->subscribe.cur_notify != 0;
                ESP_LOGI(TAG, "audio notify %s", s_subscribed ? "on" : "off");
            } else if (event->subscribe.attr_handle == s_event_handle) {
                s_event_subscribed = event->subscribe.cur_notify != 0;
                ESP_LOGI(TAG, "event notify %s", s_event_subscribed ? "on" : "off");
            }
            return 0;

        default:
            return 0;
    }
}

static void on_sync(void)
{
    int rc = ble_hs_util_ensure_addr(0);
    if (rc != 0) {
        ESP_LOGE(TAG, "ensure_addr: %d", rc);
        return;
    }
    rc = ble_hs_id_infer_auto(0, &s_own_addr_type);
    if (rc != 0) {
        ESP_LOGE(TAG, "infer addr type: %d", rc);
        return;
    }
    advertise();
}

static void on_reset(int reason)
{
    ESP_LOGW(TAG, "host reset, reason=%d", reason);
}

static void host_task(void *param)
{
    nimble_port_run();
    nimble_port_freertos_deinit();
}

esp_err_t ble_mic_init(void)
{
    esp_err_t err = nimble_port_init();
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "nimble_port_init: %s", esp_err_to_name(err));
        return err;
    }

    ble_hs_cfg.sync_cb = on_sync;
    ble_hs_cfg.reset_cb = on_reset;

    ble_svc_gap_init();
    ble_svc_gatt_init();
    ble_svc_gap_device_name_set("ChainCaptain-Mic");

    int rc = ble_gatts_count_cfg(s_svcs);
    if (rc != 0) {
        ESP_LOGE(TAG, "count_cfg: %d", rc);
        return ESP_FAIL;
    }
    rc = ble_gatts_add_svcs(s_svcs);
    if (rc != 0) {
        ESP_LOGE(TAG, "add_svcs: %d", rc);
        return ESP_FAIL;
    }

    nimble_port_freertos_init(host_task);
    return ESP_OK;
}

void ble_mic_set_status(uint16_t battery_mv, uint8_t state)
{
    s_status[0] = (uint8_t)(battery_mv & 0xFF);
    s_status[1] = (uint8_t)(battery_mv >> 8);
    s_status[2] = state;
    s_status[3] = 0;
}
