# chain-mic · Chain Captain BLE 麦克风固件

把 M5Stack **Chain Captain**（ESP32-S3R8，SKU C160）变成手机 App 能用的无线麦克风。

> 注意：ESP32-S3 没有经典蓝牙、也没有 LE Audio 的 ISO 通道，所以手机**系统**不会把它当麦克风
> （微信/电话用不了）。这个固件走的是自定义 BLE GATT，配套 App（本仓库的 AudioAgent）来收。

## 数据流

```
ES8311 ADC (板载 MEMS 麦) ──I2S 16k/mono──> IMA ADPCM 4bit ──> BLE Notify ──> 手机 App
                                              64 kbps              20ms/包
```

## 引脚（沿用 M5Unified board_M5ChainCaptain）

| 功能 | GPIO |
|---|---|
| I2C SCL / SDA | 2 / 3 |
| I2S MCLK / BCLK / WS | 40 / 38 / 41 |
| I2S DIN（麦克风进来） | 39 |
| I2S DOUT（扬声器出去） | 42 |
| 功放使能 AW8737A | 21 |
| codec 供电 | M5IOE1 @0x4F 的 P5（`CODER_L3B_EN`） |

`M5PM1`（0x6E）只在读电量时用；主 3V3 上电默认是开的，不需要初始化。

## BLE 协议

```
Service   6d69632d-0001-4d35-5354-414700000000
  Audio   6d69632d-0001-4d35-5354-414700000001  Notify
  Control 6d69632d-0001-4d35-5354-414700000002  Write
  Status  6d69632d-0001-4d35-5354-414700000003  Read/Notify
```

包格式（8 字节头 + 负载，共 168 字节）：

| 偏移 | 长度 | 含义 |
|---|---|---|
| 0 | 1 | seq |
| 1 | 1 | 负载长度 |
| 2 | 1 | codec：0=raw8k，1=adpcm16k |
| 3 | 1 | flags（保留） |
| 4–5 | 2 | ADPCM pred（int16 LE） |
| 6 | 1 | ADPCM index |
| 7 | 1 | 保留 |
| 8… | n | 负载 |

ADPCM 每包都带状态，丢包不会让后续解码跑飞。

控制指令：

| 指令 | 作用 |
|---|---|
| `0x01` | 开始推流 |
| `0x02` | 停止 |
| `0x03` + dB | 设置麦克风 PGA 增益 |
| `0x04` + codec | 切换编码 |

## 编译

```bash
. ~/esp/esp-idf/export.sh
cd firmware
idf.py set-target esp32s3
idf.py build
```

首次编译会从 ESP Component Registry 拉 `esp_codec_dev` 和 `es8311`。

## 烧录

```bash
idf.py -p /dev/cu.usbmodem11201 flash monitor
```

进下载模式：插 USB，**长按电源键**到侧面绿灯开始闪。

烧完记得把 `sdkconfig.defaults` 里的 flash 大小（16MB）和分区表对上；
本工程已经用 `partitions.csv`（app 2MB + storage 1MB）。

## 已知限制

- 只有 1 路连接（`CONFIG_BT_NIMBLE_MAX_CONNECTIONS=1`）
- ADPCM 是固定 4bit / 16kHz；要更省带宽可以换 LC3（编码器代码在 `main/adpcm.c` 旁边对称地加）
- 没有电池低电提示音，只有 Status 特征里的电压值
