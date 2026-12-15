# BLE 麦克风（Chain Captain → AudioAgent）

把 M5Stack **Chain Captain**（ESP32-S3R8，SKU C160）当成 AudioAgent 的无线麦克风。
替代 DJI Mic 那种"蓝牙连上就自动录"的用法，只是这次音频走的是自定义 BLE GATT，不是 HFP。

> 背景：ESP32-S3 没有 Classic Bluetooth、也没有 LE Audio 的 ISO 通道，
> 手机**系统**不会把它当麦克风（微信 / 电话 / 系统录音机都用不了）。
> 只有本 App 自己的录音管线能用它 —— 这是硬限制，不是实现问题。

## 一、能干什么

- App 的「录音输入设备」里多了一个 **🔵 蓝牙麦（BLE）** 选项
- 选它之后，`AudioService` 的录音源从手机麦换成了板子的 ES8311
- 后面的链路完全不变：WAV → `TranscriptQueue` → ASR → 抽取 → 落库
- 静音自动停、自动停止时限、媒体键开关全部照旧

## 二、怎么用

**第一次（只在设置里做一次）**

1. 板子上电（普通 BLE 外设，不需要系统配对）
2. App → 设置 → **录音输入设备** → **🔍 扫描并绑定蓝牙麦…** → 选 `ChainCaptain-Mic`
3. 再回 **录音输入设备** 选 **🔵 蓝牙麦（BLE · Chain Captain）**

绑定信息存在 `audio_agent_options` 这个 SharedPreferences 里：
`useBleMic=true` + `bleMicMac=XX:XX:...`。

**之后（日常）**

4. 把 App 的监听打开（通知栏那条"监听中"）
5. **按板子上的 KEYA 开始录音，再按一下停止**

> **用哪个麦克风，由"你按了什么"决定**，不需要切设置：
>
> | 触发方式 | 用的麦克风 |
> |---|---|
> | 板子 KEYA | **板子麦**（BLE） |
> | 耳机媒体键 / App 按钮 / 通知栏 | 设置里的**默认输入**（手机麦 / 耳机麦） |
>
> BLE 连接是**常驻**的：即使默认输入是手机麦，板子也一直连着，
> 按键随时能让它接管这次录音。切默认输入只发一个 `SET_OPTIONS`，
> 不会再重启服务（以前那种"切一下闪一次通知、连接还断掉"的问题没有了）。

按键映射（`firmware/main/buttons.c`）：

| 按键 | GPIO | 行为 |
|---|---|---|
| KEYA | 1 | 开始 / 停止录音（已实现） |
| KEYB | 4 | 预留（可以接"撤回上一次"） |
| KEYC | 5 | 预留 |

## 三、数据链路

```
ES8311 ADC ──I2S 16k/mono──> IMA ADPCM 4bit（64kbps）──> BLE Notify ──> BleMicClient
                                                                            │
                                                    jitter buffer（50 帧 = 1s）
                                                                            │
                                                         PcmSource ──> AudioService.recordLoop
                                                                            │
                                                                        WavWriter / VAD / ASR
```

延时大约 60–100ms（20ms 一帧 + 连接间隔 + 缓冲），对"说完再转写"的用法没影响。

## 四、协议

```
Service   6d69632d-0001-4d35-5354-414700000000
  Audio   6d69632d-0001-4d35-5354-414700000001  Notify（音频）
  Control 6d69632d-0001-4d35-5354-414700000002  Write（控制）
  Status  6d69632d-0001-4d35-5354-414700000003  Read/Notify（电量、状态）
  Event   6d69632d-0001-4d35-5354-414700000004  Notify（按键等事件）
```

按键事件：`[type=0x01][id]`。`id` 是**语义**不是物理键位，由手机端决定动作：

| id | 板子来源 | 手机端动作 |
|---|---|---|
| 0 | KEYA 短按 | 录音开/关 |
| 1 | KEYA 长按 | 撤回本次 |
| 6 | G5 短按 | 短视频上滑（下一个） |
| 7 | G5 长按 | 短视频下滑（上一个） |

板子按下 KEYA 时会**先开流**再发事件，所以 App 建好录音时音频已经在抖动缓冲里，不会丢开头。
id=6/7 不期待回执，不参与 `s_cmd_pending` 的 2 秒超时判定（否则屏幕会误报 `NO REPLY`）。

翻页事件在手机端由 `RemoteKeyService`（无障碍服务）用 `dispatchGesture()` 派发竖直滑动——
Android 不给普通 App 注入触摸，这是唯一入口，所以必须用户在「设置 → 无障碍」里手动开一次。
只在前台是短视频/信息流类包名时生效：抖音（`aweme` / `.lite` / `ugc.live`）、TikTok、Instagram、YouTube、快手、B站、小红书；锁屏无效。

音频包 168 字节：`[seq][len][codec][flags][pred_lo][pred_hi][index][reserved] + 160B 负载`。

- `codec=1`：ADPCM 16kHz，20ms/帧（默认）
- `codec=0`：raw 8kHz，10ms/帧（调试用，App 会插值成 16k）

ADPCM 每包都带 `(pred, index)`，丢一包不会让后面的解码跑飞。

控制指令：`0x01` 开始 / `0x02` 停止 / `0x03`+dB 增益 / `0x04`+codec 切编码。

### 4.1 板端录音队列（断线补发）

链路断了以后板子不停止采集，而是把音频写进板载 FAT（16MB flash 的 12.5MB 分区）。
设备连上并**显式声明能收回溯**之后，板子把积压的录音按顺序一条条补发。

新增控制指令（手机 → 板）：

| op | 名字 | 参数 | 作用 |
|---|---|---|---|
| `0x05` | SET_TIME | 4B LE 本地 epoch 秒 | 给离线录音打时间戳（不发送就显示 `T+`） |
| `0x06` | QUEUE_ACK | 无 | 声明"我能接收补发音频"。**不发就永远不会收到补发**，老 App 因此不受影响 |
| `0x07` | QUEUE_DELETE | `[idx]` 或 `0xFF` 全删 | 手动清队列 |
| `0x08` | QUEUE_REPLAY | `[idx]` 或 `0xFF` | 手动要求立即补发 |

新增事件（板 → 手机，走 Event 特征）：

| type | 名字 | 负载 |
|---|---|---|
| `0x03` | QUEUE_ITEM | `[idx][total][dur_lo][dur_hi][epoch 4B]`，dur 单位秒 |
| `0x04` | REPLAY_BEGIN | 无 |
| `0x05` | REPLAY_END | 无 |

补发的音频帧与实时帧**同一个特征、同一种格式**，只有区别：

- `flags` 的 bit1（`0x02`）置位 → 这一帧是补发的
- `seq` 在发送时重新编号（文件里存的是当时的序号，直接发会客户端按"迟到帧"丢掉）

接收方应该：`QUEUE_ITEM` → 开一个新文件；收到的 `flags&0x02` 帧写进去；
`REPLAY_END` → 关文件（可选送 ASR）。板子发完就删，所以**接收方要保证写入成功**。

补发节奏是自适应的：目标 8ms 一帧（2.5× 实时），notify 失败就退让重试，
连续 5 秒发不动就放弃这一条（保留在队列里，5 秒后再试）。录音优先 ——
一旦麦克风开始采集，补发立即暂停。

板端存储只有 RAM 里的队列结构 + 每条文件自己的头部：

```
/rec/r00001.adp
  record 0   { 'R','Q','C',1, epoch(LE32), id(LE32), … }   168B
  record 1.. 原样 BLE 音频包（含 pred/index）                168B/帧
```

帧数由文件大小推出（`size/168 - 1`），开机扫目录重建队列，不需要索引文件 ——
最初用 `/rec/idx.bin`，实测"关文件 + 重写索引"要 340ms，拆掉索引后降到 108ms。

## 五、代码位置

> 板端有两套固件：
> - `firmware/` —— ESP-IDF，无屏，纯麦克风（稳定，已长期验证）
> - `firmware-ui/` —— Arduino + M5Unified，带 240x240 界面和 A/B/C 短按长按
>
> 两套 BLE 协议完全一致，区别是 BLE MAC 不同（见 `firmware-ui/README.md`）。

| 侧 | 文件 |
|---|---|
| 固件 | `firmware/main/{main,board,audio_in,adpcm,ble_mic}.c` |
| App | `BleMicClient.java`（GATT + 抖动缓冲）、`BleMicSource.java`（PcmSource 适配）、`AdpcmDecoder.java`、`PcmSource.java` |
| App 接入 | `AudioService.startBleRecording()`、`recordLoop(PcmSource, WavWriter)` |
| 入口 UI | `MainActivity.showInputPicker()` / `showBleMicPicker()` |

### 手机端怎么接离线录音（已实现）

`BleMicClient` 里三个口子：

```java
bleMic.setReplaySink(sink);   // 注册回调，同时会发 SET_TIME + QUEUE_ACK
sink.onQueueItem(idx, total, durSec, epoch);  // 开新文件
sink.onReplayFrame(short[] pcm);              // 写文件（BLE 回调线程上）
sink.onReplayEnd(idx);                        // 关文件 → 入转录队列
```

`AudioService` 的实现是 `BleReplaySink`：每条落一个
`recordings/offline_<时间>_<序号>.wav`，收完直接 `TranscriptQueue.enqueue()`，
所以离线录音和正常录音走**同一条**转录链路，不需要额外 UI。

另外 `onServicesDiscovered` 里加了 `requestConnectionPriority(HIGH)`：
补发吞吐和实时流抖动都吃连接间隔。

## 六、固件烧录 / 回滚

```bash
. ~/esp/esp-idf/export.sh
cd firmware
idf.py build
idf.py -p /dev/cu.usbmodem11201 flash
```

原厂固件（ChainCaptain-UserDemo）备份在 `firmware/backup/`（gitignore，不提交）：

```bash
esptool -p /dev/cu.usbmodem11201 write-flash \
  0x0     firmware/backup/original-head-0x0-0x10000.bin \
  0x10000 firmware/backup/original-factory-app-0x10000.bin
```

## 七、踩过的坑：录音变 2 倍速

**现象**：录出来的 WAV 时长是墙钟的 2 倍，播放像慢放。

**原因**：这台手机的 `Build.VERSION.SDK_INT` 报的是 **21（Android 6.0.1）**，
但系统其实是新版本（FGS/MediaSession 这些 API 都能跑）。结果
`onCharacteristicChanged` 的**新旧两个回调都会被调用**，每个 20ms 帧被处理两次，
写进 WAV 就是 640 采样 / 20ms = 32000 Hz。

**修复**（`BleMicClient`）：

1. 不再按 `SDK_INT` 判断走哪个回调，改成运行时判断——
   新回调来过一次就把旧回调永久关掉（`newCallbackActive`）
2. 序号窗口去重（RTP 那套）：向前跳 = 丢包，向后跳 >128 = 迟到，都丢弃
3. 开始录音前 `flush()`，避免上一轮的残留帧混进来

**效果**：2.00× → 1.01×。

### 第二个坑：日志里每条 BLE 记录都是两份

`applyOptions()` 和 `startListening()` 各调了一次 `ensureBleMic()`，而 connect 是异步的，
两次 `isConnected()` 都是 false → **开出了两条 GATT 连接**：

```
[BLE] 连接 C4:9E:...   ← 22:39:54.599
[BLE] 连接 C4:9E:...   ← 22:39:54.609（10ms 后又连了一次）
```

后果：两路流一起灌，抖动缓冲被冲爆（`丢=13`），帧交错到达让序号窗口误判（1~2% 时长偏差）。

修复：`BleMicClient.connect()` 里加 `connecting` 闸门（带 10 秒看门狗），并发调用直接返回。

**最终实测**（单连接，10 秒）：

```
[REC] 采样 160960（等效 15995.2 Hz） 接受帧=503 迟到帧=0 缺口=0 丢=0
文件 10.06s，重复相邻帧 0 (0.00%)
```

## 八、实测记录（2026-12-07）

| 项 | 结果 |
|---|---|
| 固件编译 | 528KB，分区剩 75% |
| I2C 总线 | 0x18(ES8311) / 0x32(RTC) / 0x4F(IOE) / 0x68(IMU) / 0x6E(PM1) 全部应答 |
| BLE 广播 | `ChainCaptain-Mic`，128bit UUID 在广播包，名字放 scan response |
| 端到端录音 | 7.14s / 16kHz / mono WAV，帧边界无跳变（39.0 vs 全局 37.9） |
| 增益 | 30dB → 40dB 后 RMS 109 → 175，麦克风工作正常 |
| 按键→录音 | 常驻连接建立后，KEYA 事件 → `[BLE] 板子 KEYA 按下 -> 开始录音` → `[REC] 来源=BLE 麦克风`，整链路 < 20ms |

## 九、还没做的（下一步）

1. **KEYB**：只做本地切页/背光，没发事件；可以接成"切换模式"。
2. **按键长按**：现在只有短按；长按 KEYA 可以做成"取消本次录音"。
3. **扫描权限**：MIUI/HyperOS 上 `adb shell pm grant` 会被拒，第一次用必须在 App 里手动点授权。
   另外因为 `SDK_INT` 被伪装成 21，`requestNeededPermissions()` 会走"老系统"分支去申请
   `ACCESS_FINE_LOCATION` 而不是 `BLUETOOTH_SCAN`——**设置页的扫描功能在这台手机上可能拿不到权限**。
   规避：绑定一次 MAC 即可，之后不再需要扫描；要彻底修就把权限判断改成"两个都申请"。
4. **电量显示**：`M5PM1` 的 VBAT 编码还没完全对上（读数不合理），Status 特征先留空。
5. **增益/编码设置 UI**：现在只能用默认 40dB / ADPCM。
6. **多设备**：只支持绑定一台（固件侧 `CONFIG_BT_NIMBLE_MAX_CONNECTIONS=1`）。
7. **抖动缓冲**：抖动缓冲固定 1s，弱网可考虑自适应。
