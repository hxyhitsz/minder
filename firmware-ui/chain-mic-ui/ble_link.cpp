#include "ble_link.h"

#include <Arduino.h>

#include <NimBLEDevice.h>

#include <cstring>

#define SVC_UUID "6d69632d-0001-4d35-5354-414700000000"
#define AUDIO_UUID "6d69632d-0001-4d35-5354-414700000001"
#define CTL_UUID "6d69632d-0001-4d35-5354-414700000002"
#define STATUS_UUID "6d69632d-0001-4d35-5354-414700000003"
#define EVT_UUID "6d69632d-0001-4d35-5354-414700000004"
#define TEXT_UUID "6d69632d-0001-4d35-5354-414700000005"

static NimBLEServer *s_server = nullptr;
static NimBLECharacteristic *s_audio = nullptr;
static NimBLECharacteristic *s_ctl = nullptr;
static NimBLECharacteristic *s_evt = nullptr;
static NimBLECharacteristic *s_status = nullptr;
static NimBLECharacteristic *s_text = nullptr;

/* 文本分片拼装：每片 [idx][total][len][payload]，按 200 字节固定步长放 */
#define TEXT_STRIDE 200
static char s_text_buf[1024];
static uint8_t s_text_total = 0;
static uint8_t s_text_rcvd = 0;
static ble_text_cb_t s_text_cb = nullptr;

struct Peer {
    uint16_t handle;
    bool audio_sub;      /* 订阅了 Audio 通知 */
    bool queue_ack;      /* 声明过能接收补发录音（老客户端不会发，于是永远不会收到回溯） */
    char name[16];
};
static Peer s_peers[BLE_MAX_PEERS];
static int s_peer_count = 0;
static int s_target = -1;    /* 默认：最后一次发 START 的那台 */
static volatile uint16_t s_mtu = 23;
static volatile uint32_t s_notify_fail = 0;

uint32_t bleNotifyFail(void) { return s_notify_fail; }
static ble_cmd_cb_t s_cmd_cb = nullptr;
static uint8_t s_status_buf[4] = {0, 0, 0, 0};

class SrvCB : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer *srv, NimBLEConnInfo &info) override
    {
        (void)srv;
        (void)info;
        uint16_t h = info.getConnHandle();
        if (s_peer_count < BLE_MAX_PEERS) {
            Peer &p = s_peers[s_peer_count++];
            p.handle = h;
            p.audio_sub = false;
            p.queue_ack = false;
            snprintf(p.name, sizeof(p.name), "device");
        }
        if (s_target < 0) s_target = s_peer_count - 1;
        Serial.printf("[ble] connected handle=%u peers=%d\n", h, s_peer_count);

        /* 连上之后继续广播，否则第二台设备（Mac）永远发现不了板子。
         * NimBLE 支持"连接中同时广播"，上限受 MAX_CONNECTIONS 约束。 */
        if (s_peer_count < BLE_MAX_PEERS) {
            NimBLEDevice::startAdvertising();
            Serial.println("[ble] keep advertising for 2nd device");
        }
    }

    void onDisconnect(NimBLEServer *srv, NimBLEConnInfo &info, int reason) override
    {
        (void)srv;
        (void)info;
        (void)reason;
        uint16_t h = info.getConnHandle();
        Serial.printf("[ble] disconnect handle=%u reason=0x%02x\n", h, (unsigned)reason);
        for (int i = 0; i < s_peer_count; i++) {
            if (s_peers[i].handle == h) {
                Serial.printf("[ble] %s disconnected\n", s_peers[i].name);
                for (int k = i; k < s_peer_count - 1; k++) s_peers[k] = s_peers[k + 1];
                s_peer_count--;
                if (s_target == i) s_target = s_peer_count > 0 ? 0 : -1;
                else if (s_target > i) s_target--;
                break;
            }
        }
        if (s_peer_count < BLE_MAX_PEERS) NimBLEDevice::startAdvertising();
    }

    void onMTUChange(uint16_t mtu, NimBLEConnInfo &info) override
    {
        (void)info;
        s_mtu = mtu;
        Serial.printf("[ble] mtu=%u\n", mtu);
    }
};

class AudioCB : public NimBLECharacteristicCallbacks {
    void onSubscribe(NimBLECharacteristic *ch, NimBLEConnInfo &info, uint16_t subValue) override
    {
        (void)ch;
        uint16_t h = info.getConnHandle();
        for (int i = 0; i < s_peer_count; i++) {
            if (s_peers[i].handle != h) continue;
            s_peers[i].audio_sub = subValue != 0;
            if (subValue != 0) s_target = i;   /* 谁订阅音频就把声音送给谁 */
            Serial.printf("[ble] %s audio_sub=%d\n", s_peers[i].name, subValue ? 1 : 0);
        }
    }
};

class TextCB : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic *ch, NimBLEConnInfo &info) override
    {
        (void)info;
        std::string v = ch->getValue();
        if (v.size() < 3) return;
        uint8_t idx = (uint8_t)v[0];
        uint8_t total = (uint8_t)v[1];
        size_t len = (uint8_t)v[2];
        if (len > v.size() - 3) len = v.size() - 3;
        size_t off = (size_t)idx * TEXT_STRIDE;
        if (off + len >= sizeof(s_text_buf)) return;
        if (idx == 0) {
            memset(s_text_buf, 0, sizeof(s_text_buf));
            s_text_total = total;
            s_text_rcvd = 0;
        }
        memcpy(s_text_buf + off, v.data() + 3, len);
        s_text_rcvd++;
        if (s_text_rcvd >= s_text_total) {
            s_text_buf[sizeof(s_text_buf) - 1] = 0;
            Serial.printf("[text] %u chunks, %u bytes\n", s_text_total,
                          (unsigned)strlen(s_text_buf));
            if (s_text_cb != nullptr) s_text_cb(s_text_buf);
        }
    }
};

class CtlCB : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic *ch, NimBLEConnInfo &info) override
    {
        std::string v = ch->getValue();
        if (v.empty()) return;
        uint8_t op = (uint8_t)v[0];

        /* 0x20 = hello：客户端自报名字，屏幕用来显示"当前送给谁" */
        if (op == 0x20) {
            uint16_t h = info.getConnHandle();
            Serial.printf("[ble] hello attempt handle=%u peers=%d (h0=%u h1=%u)\n", h,
                          s_peer_count,
                          s_peer_count > 0 ? s_peers[0].handle : 0,
                          s_peer_count > 1 ? s_peers[1].handle : 0);
            for (int i = 0; i < s_peer_count; i++) {
                if (s_peers[i].handle != h) continue;
                size_t n = v.size() - 1;
                if (n > sizeof(s_peers[i].name) - 1) n = sizeof(s_peers[i].name) - 1;
                memcpy(s_peers[i].name, v.data() + 1, n);
                s_peers[i].name[n] = 0;
                Serial.printf("[ble] hello from %s (handle=%u)\n", s_peers[i].name, h);
            }
            return;
        }

        /* 0x06 = 客户端支持接收队列补发。
         * 老 App 不发这个，板子就不会自动往回灌音频，
         * 否则补发的帧会被当成实时录音写进手机的文件里。 */
        if (op == MIC_CMD_QUEUE_ACK) {
            uint16_t h = info.getConnHandle();
            for (int i = 0; i < s_peer_count; i++) {
                if (s_peers[i].handle != h) continue;
                s_peers[i].queue_ack = true;
                Serial.printf("[ble] %s supports queue replay\n", s_peers[i].name);
            }
            return;
        }

        /* 谁发 START，就把音频目标切到谁 */
        if (op == MIC_CMD_START) {
            uint16_t h = info.getConnHandle();
            for (int i = 0; i < s_peer_count; i++) {
                if (s_peers[i].handle == h) s_target = i;
            }
        }
        if (s_cmd_cb != nullptr) s_cmd_cb(op, (const uint8_t *)v.data() + 1, (int)v.size() - 1);
    }
};

void bleInit(void)
{
    NimBLEDevice::init("ChainCaptain-Mic");
    NimBLEDevice::setMTU(247);
    /* 只允许一条连接（默认 3）：编译时加
     *   -DCONFIG_BT_NIMBLE_MAX_CONNECTIONS=1
     * 老链路才能被彻底拒绝。见 README。 */

    s_server = NimBLEDevice::createServer();
    s_server->setCallbacks(new SrvCB());

    NimBLEService *svc = s_server->createService(SVC_UUID);
    s_audio = svc->createCharacteristic(AUDIO_UUID, NIMBLE_PROPERTY::NOTIFY);
    s_audio->setCallbacks(new AudioCB());
    s_ctl = svc->createCharacteristic(CTL_UUID,
                                      NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
    s_evt = svc->createCharacteristic(EVT_UUID, NIMBLE_PROPERTY::NOTIFY);
    s_status = svc->createCharacteristic(
        STATUS_UUID, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
    s_ctl->setCallbacks(new CtlCB());

    s_text = svc->createCharacteristic(TEXT_UUID, NIMBLE_PROPERTY::WRITE);
    s_text->setCallbacks(new TextCB());

    s_status->setValue(s_status_buf, sizeof(s_status_buf));
    svc->start();

    NimBLEAdvertising *adv = NimBLEDevice::getAdvertising();
    adv->addServiceUUID(SVC_UUID);
    adv->setName("ChainCaptain-Mic");
    adv->enableScanResponse(true);
    /* 128bit UUID + 名字放不进同一个包，用 scan response 装名字 */
    NimBLEDevice::startAdvertising();
    Serial.println("[ble] advertising");
}

bool bleConnected(void)
{
    return s_peer_count > 0;
}

int blePeerCount(void) { return s_peer_count; }

const char *blePeerName(int idx)
{
    if (idx < 0 || idx >= s_peer_count) return "-";
    return s_peers[idx].name;
}

int bleTargetIndex(void) { return s_target; }

const char *bleTargetName(void)
{
    if (s_target < 0 || s_target >= s_peer_count) return "-";
    return s_peers[s_target].name;
}

void bleCycleTarget(void)
{
    if (s_peer_count == 0) return;
    s_target = (s_target + 1) % s_peer_count;
    Serial.printf("[ble] target -> %s\n", s_peers[s_target].name);
}

uint16_t bleMtu(void)
{
    return s_mtu;
}

int bleSendAudio(const uint8_t *data, uint16_t len)
{
    if (s_peer_count == 0 || s_target < 0 || s_target >= s_peer_count || s_audio == nullptr)
        return -1;
    if (len > (uint16_t)(s_mtu - 3)) return -2;
    s_audio->setValue(data, len);
    if (!s_audio->notify(s_peers[s_target].handle)) {
        s_notify_fail++;
        return -3;
    }
    return 0;
}

int bleSendEventRaw(uint8_t type, const uint8_t *payload, uint8_t len)
{
    if (s_peer_count == 0 || s_target < 0 || s_target >= s_peer_count || s_evt == nullptr)
        return -1;
    uint8_t buf[20];
    if ((size_t)len + 1 > sizeof(buf)) len = sizeof(buf) - 1;
    buf[0] = type;
    if (len > 0 && payload != nullptr) memcpy(buf + 1, payload, len);
    s_evt->setValue(buf, (size_t)len + 1);
    bool ok = s_evt->notify(s_peers[s_target].handle);
    if (!ok && type == 0x02) {
        Serial.printf("[ble] ping to %s (h=%u) failed\n", s_peers[s_target].name,
                      s_peers[s_target].handle);
    }
    return ok ? 0 : -1;
}

int bleSendEvent(uint8_t type, uint8_t id)
{
    return bleSendEventRaw(type, &id, 1);
}

bool bleTargetQueueReady(void)
{
    if (s_target < 0 || s_target >= s_peer_count) return false;
    return s_peers[s_target].queue_ack;
}

void bleForceDisconnect(void)
{
    if (s_server == nullptr || s_target < 0 || s_target >= s_peer_count) return;
    uint16_t h = s_peers[s_target].handle;
    Serial.printf("[ble] force disconnect %s (handle=%u)\n", s_peers[s_target].name, h);
    s_server->disconnect(h);
}

void bleSetStatus(uint16_t battery_mv, uint8_t state)
{
    s_status_buf[0] = (uint8_t)(battery_mv & 0xFF);
    s_status_buf[1] = (uint8_t)(battery_mv >> 8);
    s_status_buf[2] = state;
    if (s_status != nullptr) s_status->setValue(s_status_buf, sizeof(s_status_buf));
}

void bleSetTextCallback(ble_text_cb_t cb)
{
    s_text_cb = cb;
}

void bleSetCmdCallback(ble_cmd_cb_t cb)
{
    s_cmd_cb = cb;
}
