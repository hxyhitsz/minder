# Chain Captain 板端 APP（有屏版）

`chain-mic-ui/` 是一个 Arduino 工程（M5Unified + M5GFX + NimBLE-Arduino），
把原来无屏的 `firmware/`（ESP-IDF）换成带界面的一版。

## 配色

用的是 **Sweetie 16**（GrafxKid, CC0）——经典 16 色像素调色板：

| 用途 | 色值 |
|---|---|
| 背景 | `#1A1C2C` |
| 卡片 | `#333C57` |
| 主文字 | `#F4F4F4` |
| 次要文字 | `#94B0C2` |
| 强调（连接/按钮） | `#41A6F6` |
| 就绪 | `#A7F070` |
| **录音中卡片** | **`#EF7D57` 暖橙 + `#1A1C2C` 深色字** |

录音时整块状态卡换成暖橙实底，不再是深色——

![board ui](docs/shots/board-ui-sweetie16.png)

> ⚠️ **M5GFX 的颜色是 RGB565（16 位）**，不能直接把 `#RRGGBB` 塞进去——
> 高位会被截断，颜色全乱（曾出现"READY 是粉的、背景是蓝的"）。
> 调色板里的 hex 都过了编译期宏 `HEXC()`：
>
> ```cpp
> #define RGB565(r,g,b) ((uint16_t)((((r)&0xF8)<<8) | (((g)&0xFC)<<3) | ((b)>>3)))
> #define HEXC(h) RGB565(((h)>>16)&0xFF, ((h)>>8)&0xFF, (h)&0xFF)
> ```

**换肤**：`ui.cpp` 顶部 `#define PALETTE 1`，可选：
`1` = Sweetie 16（默认）、`2` = PICO-8（黑底 + 荧光红）、`3` = Ink & Paper（浅色纸感）。

## 界面

```
┌───────────────────────────┐
│ ChainCaptain    ●BLE  87% │
├───────────────────────────┤
│         REC 00:12         │
│        320 帧 · 丢 0       │
│   ▁▂▃▅▆▇▆▅▃▂▁▂▃▅        │
├───────────────────────────┤
│  [A]      [B]      [C]    │
│  录音     页面     背光    │
└───────────────────────────┘
```

## 布局与按键

按键区按板子**物理位置**摆成 2x2，屏幕上的方位和手放上去的位置一致：

```
┌───────────┬───────────┐
│  POWER    │    OK     │   左上：电源   右上：G1 (KEYA)
├───────────┼───────────┤
│   PREV    │   NEXT    │   左下：G4 (KEYB)  右下：G5 (KEYC)
└───────────┴───────────┘
```

| 位置 | 键 | 短按 | 长按 |
|---|---|---|---|
| 左上 | POWER（物理） | — | 双击关机（系统行为） |
| 右上 | OK / G1 (`M5.BtnA`) | 录音开始/停止 → EVENT id=0 | 撤回本次 → EVENT id=1 |
| 左下 | PREV / G4 (`M5.BtnB`) | 上一页 | 背光开关 |
| 右下 | NEXT / G5 (`M5.BtnC`) | 短视频下一个 → EVENT id=6 | 短视频上一个 → EVENT id=7 |

长按阈值默认 500ms，可调：`M5.BtnA.setHoldThresh(800);`

### 短视频翻页（G5）

按 G5 只是发一条事件，真正的"滑动"在手机上：`EVENT 0x01 id=6/7` → 手机端 `RemoteKeyService`
用 `AccessibilityService.dispatchGesture()` 在屏幕中间竖着划一下（120ms，屏宽 50%，y 72%↔28%）。

- 必须手机上手动开一次：**设置 → 无障碍 → 板子翻页键**（App 起不了自己的无障碍服务）
- 前台是短视频/信息流类包名才生效（抖音、TikTok、Instagram、YouTube、快手、B站、小红书），锁屏无效
- 板子端不挂"等待回执"，所以不会误报 `NO REPLY`

## 多设备：板子当"通用无线麦克风"

板子可以同时连最多 3 台设备（手机 / Mac），音频**只发给当前目标**：

| 键 | 作用 |
|---|---|
| OK / G1 | 开始/停止说话（事件发给当前目标） |
| **NEXT / G5** | 短视频翻页（上/下滑，见下） |
| PREV / G4 | 切页（麦克风页 / 转录页），长按背光 |

- 屏幕上显示 `-> PHONE` / `-> MAC` 和已连接设备数
- 谁发 `START`，目标自动切到谁（`bleCycleTarget()` 还在，只是没有键再调它）
- `NEXT` 原来切目标，现在改给短视频翻页——Mac 端暂停后只剩一台设备，切了也没意义
- 客户端连上后通过 `Control:0x20` 自报名字，屏幕显示的就是这个名字

Mac 端客户端见 `mac-client/mac_mic.py`（Python + bleak）：

```bash
cd firmware-ui/mac-client
./run.sh                       # 跟着板子 OK 键录音
./run.sh --seconds 5           # 自测：连上就录 5 秒
DEEPSEEK_API_KEY=sk-xxx ./run.sh --asr   # 录完转写
```

`run.sh` 会自动建 venv 装 bleak（Homebrew 的 python 受 PEP 668 保护，不能直接 pip install）。

> **Mac 端暂停（2026-12）**：现在主力是手机 App，Mac 这边不再跑 `run.sh`。
> 代码留着，但**默认不发送 `QUEUE_ACK`**，所以板子不会往 Mac 灌离线录音；
> 要试补发得显式加 `--queue`。

> macOS 第一次运行会弹「终端 想要使用蓝牙」，必须允许；否则进程会直接 abort。

## BLE

UUID 与 `firmware/`（ESP-IDF 版）**完全一致**，现有手机 App 不用改：

| 特征 | 方向 |
|---|---|
| Audio `…0001` | 板 → 手机，ADPCM 音频帧 |
| Control `…0002` | 手机 → 板，开始/停止 |
| Status `…0003` | 板 → 手机，电量/状态 |
| Event `…0004` | 板 → 手机，按键事件 / 队列条目 / 补发开始结束 |
| Text `…0005` | 手机 → 板，转录文本（分片） |

音频帧格式沿用：`[seq][len][codec][flags][pred_lo][pred_hi][index][rsv] + 160B`
`flags` 的 bit1（`0x02`）表示这一帧不是实时采集的，是队列补发。

### 板端录音队列 / 断线补发

没连上蓝牙的时候麦克风照录，音频按帧写进板载 FAT；等设备连上并声明
`0x06 QUEUE_ACK` 之后，板子把积压的录音一条条补发出去（见 `docs/ble-mic.md`）。

| 动作 | 触发 | 说明 |
|---|---|---|
| 本地录音 | 无链路时按 A | 屏幕显示 `REC … offline`，再按 A 收尾入队 |
| 断线续录 | 实时流中链路断开 | 不停止采集，自动转为写盘 |
| 自动补发 | 连上 + 对方发过 `QUEUE_ACK` + 没在录音 | 一条一条发，发完删除；录音优先，随时可被打断 |
| 看队列 | B 键切到第 3 页 | 每条显示 `HH:MM`（手机给的本地时间）和时长 |

> **兼容性**：老客户端（包括现有手机 App）不发 `QUEUE_ACK`，所以板子永远不会
> 往它灌补发音频 —— 否则这些帧会被当成实时录音写进它的文件里。

## 编译

```bash
arduino-cli core install m5stack:esp32
arduino-cli lib install "M5Unified" "NimBLE-Arduino"

# 分区必须是 16M fatflash（2MB APP + 12.5MB FAT），并且要显式告诉工具链芯片是 16MB
FQBN="m5stack:esp32:m5stack_chain_captain:PartitionScheme=fatflash"
PROP="--build-property build.flash_size=16MB"

arduino-cli compile --fqbn "$FQBN" $PROP firmware-ui/chain-mic-ui
arduino-cli upload  --fqbn "$FQBN" $PROP firmware-ui/chain-mic-ui -p /dev/cu.usbmodem11201
```

> `build.flash_size=16MB` 不能省：`platform.txt` 默认写死 4MB，Chain Captain 的板定义
> 没有覆盖它，于是 16M 分区表在开机自检时直接报
> `partition 3 invalid - size exceeds flash chip size 0x400000` 并且跑不起来。
> 改完先擦一次 FAT 区更稳：`esptool --port … erase-region 0x410000 0xbe0000`。

> 工具链复用技巧：本机 IDF 装的 `esp-14.2.0_20260121` 与 M5Stack 板包要的
> `esp-x32@2601` 是同一版本，直接拷进 `~/Library/Arduino15/packages/m5stack/tools/esp-x32/2601/`
> 就能跳过 311MB 下载。

## 实测踩到的两个坑

**1. `M5.Mic` 的交付节奏和我们的帧长对不上**

默认 `dma_buf_len=128`（8ms），实测请求 320 采样（20ms）只能拿到 ~15fps。
改成 `dma_buf_len = 320`、`dma_buf_count = 4`、`sample_rate = 16000` 后恢复 50fps：

```cpp
auto mic_cfg = M5.Mic.config();
mic_cfg.dma_buf_len = 320;
mic_cfg.dma_buf_count = 4;
mic_cfg.sample_rate = 16000;
M5.Mic.config(mic_cfg);
M5.Mic.begin();
```

**2. 全屏重绘会把按键采样拖垮**

第一版每 200ms 全屏重绘一次，实测单次 48–53ms，主循环一次被卡 56ms；
按键（`M5.update()` 每轮才采样一次）因此漏按，表现为「按好几次才响应一次」。

改成**脏区 + 每轮最多画一块**（`uiTick()`）：

| | 改之前 | 改之后 |
|---|---|---|
| 单次阻塞 | 48–53ms（全屏） | 2–15ms（一块区域） |
| 主循环最大间隔 | 56ms | 14ms |
| 录音帧率 | 49fps | 49fps（不变） |

键区还进一步拆成 4 个盒子分 4 轮画，避免一次画 4 个圆角矩形。

**3. 不能在 loop 里批量 notify**

最初用队列把编码好的包塞给 loop 统一发，结果一连接事件里连发多包，超出上限被丢，
手机侧只收到 ~36fps、缺口上百。改成**在采集回调里逐帧直接 notify**（和 IDF 版一致）后
恢复到 16002 Hz、0 重复帧。

## MAC 地址差异（重要）

同一块板子，两套固件的 BLE 地址不一样：

| 固件 | 地址 |
|---|---|
| `firmware/`（ESP-IDF 控制器） | `c4:9e:7e:13:f1:f6` |
| `firmware-ui/`（Arduino / NimBLE） | `c4:9e:7e:13:f1:f5` |

原因：Arduino 核心的 `esp_read_mac(ESP_MAC_BT)` 给的是 base+1，而 IDF 控制器日志打的是 base+2。
**来回刷两套固件时，手机端要重新绑定一次 MAC**（设置 → 录音输入设备 → 扫描并绑定）。

## 当成系统麦克风（微信输入法 / 会议软件）

板子不是 CoreAudio 设备，**不会**出现在系统输入源列表里。要让它当系统麦克风，
用 BlackHole 做桥：

```
板子 ──BLE──▶ mac_mic.py ──▶ BlackHole 2ch ──▶ 任意 App 选它当输入
```

```bash
# 1. 装 BlackHole（brew install blackhole-2ch），已有可跳过
# 2. 常开转接
cd firmware-ui/mac-client
./run.sh --to-device "BlackHole 2ch" --always
# 3. 微信输入法 / 飞书 / 腾讯会议里，把输入源选成 "BlackHole 2ch"
```

> 名字是 **BlackHole 2ch**，不是 M5Stack。想让所有 App 都听到，把系统
> 「声音 → 输入」也切成 BlackHole 2ch。

## 还没做

- 手机推送转录文本上屏（需要新增 Msg 特征 + 分片协议）
- 中文显示（M5GFX 默认字体无 CJK，需要挂 efont 或自带字库）
- 板端设置页（增益、编码、息屏时间）
