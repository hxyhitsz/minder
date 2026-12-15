## v2.0.0 — 2026-12-07

从「耳机按键录音」演进成「个人助理终端」。

**交互**
- 全局统一输入条 `Composer`：短按打字、长按说话（波形/计时/上滑取消），三处复用
- 全局统一底部面板 `UiSheet`：2/3 屏高、下拉关闭、上拉进全屏详情（从面板顶边升起）、点遮罩自动收键盘
- 主页任务区改为「主任务 → 子任务」默认展开树；子任务勾选不再影响主任务
- 任务面板内联添加子任务（不再弹二级窗口）

**个人上下文**
- `KB/personal/profile.md` 个人档案 + 各项目 `LATEST.md`（看门狗每天生成）
- `bundle.py` 合成 `context.md` 上传；手机启动拉取（MD5 比对），本地匹配项目段落
- 任务对话接入苏格拉底提示词：档案 + 项目 + 子任务

**待办同步**
- Mac 为权威源：`todos.json`（uid / updated / deleted），手机 ↔ VPS ↔ Mac 双向合并（LWW）
- 离线可用：Mac 关机时手机照常操作，开机后自动补齐

**用量**
- 中转站 `usage` 表汇总 phone / mac / dsh 三来源，设置页按用途、项目、来源展示
- `dsh_usage.py` 解析 DSH 会话 usage（按天、按 section 聚合）

# 版本记录（CHANGELOG）

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)；版本号 `MAJOR.MINOR.PATCH`。

- 当前版本：**v1.0.0**（首个可用版本，2026-12-03）
- 安装包：`releases/v1.0.0/AudioAgent-v1.0.0-debug.apk`（debug 签名，versionCode 1）
- 应用信息：`com.example.helloworld`，minSdk 24 / targetSdk 36，无第三方依赖

---

## 未发布（统一云端转录 / UI 细化）— 2026-12-05

### 移除端侧识别（Breaking）
- **删除 sherpa-onnx + SenseVoice 端侧转录**：`OnDeviceAsr.java`、`libs/sherpa-onnx-2.0.3.aar`（50 MB）、
  设置里的「端侧离线识别」开关与模型状态、详情页的「API 重转 / 采用这一版」对比流程。
- APK **80 MB+ → 33 MB**；转录链路简化为 `DeepSeek 云端 ASR → 自建局域网服务`。
- 理由：同一段 12 s 耳机录音，云端 27 字 / 1.3 s，端侧 20 字 / 1.7 s（首次 +1~2 s），且省 276 MB。
- 手机上的旧模型目录 `files/models/sensevoice/`（约 226 MB）需手动删除。

### 媒体卡片（手表）
- 待命如实报 `PAUSED`（手表显示 ▶，不再伪装正在播放）；录音中报 `PLAYING`。
- 录音中：暂停=保存，**上一首=撤回本次录音**（删文件、不写库、不转录），下一首=停止。
- 卡片两页轮播（每 5 秒）：今天录了几段 / 最近一条转录摘要；录完 12 秒内不轮播。
- 尝试过「音量滚轮=翻页」：协议上拿不到可靠的翻页信号，且会真的改音量，已移除。
- 结论：手表只能当遥控 + 两行文字显示；**当麦克风不可行**（需 HFP，第三方 App 无权拉起）。

### 动态与详情
- 动态每条在 Agent 摘要下用小字显示用户原始转录。
- 长按动态条目删除（笔记 / 看板都支持，深色二次确认）。
- 详情改成**底部浮层**：60% 屏高、四角圆角、顶部拖拽条可下拉收起、点外部收回。
- 「你的原话」默认折叠（显示字数），播放按钮移到折叠标题右侧。
- 新增「继续对话」：带原记录上下文追问，回复里的一句话要点会自动追加回记录；
  对话历史存 `messages` 表（DB v4），重新打开详情可见。
- DB 迁移从"DROP 重建"改为增量建表，升级不再清空数据。

### 其他
- 输入设备选择器：可指定 DJI / 耳机 / 手表 / 自动 / 手机麦。
- 录音圆钮 38 → 48 dp；输入框去掉 ✦ 按钮。
- 键盘弹出时输入框会被 IME inset 顶起（edge-to-edge 下 adjustResize 失效）。
- 修复：详情里 wav 存的是绝对路径，导致播放/删除失效。

## 未发布（开机自动录音）— 2026-12-04

### 新增
- `AutoRecord`：把一台蓝牙设备（如 DJI 麦克）绑成"开关"——**连上即开录，断开即停**。
  绕开了"设备按键不发任何协议消息"的限制：开机/关机 = ACL 连接/断开，是系统稳定可收的事件。
- 设置页新增「开机自动录音」：复选框 + 绑定最近连接的设备 + 当前状态。
- 停止三条件：设备断开 / 静音 8 秒 / 单次上限 10 分钟。
- 自动录音强制走 SCO（用户绑定的是耳机麦克风），若 3 秒内 SCO 建不起来就**放弃本次**而不是
  偷偷降级成手机麦（错的声音比没录上更糟），并震动提示。
- 防抖：停止后 5 秒内的重连不触发；连接后延迟 2 秒再开录（等链路稳定）。

### 已验证 / 未验证
- 编译通过；设备侧未实测（手机当时未连接）。

---

## 未发布（v2 UI 重构）— 2026-12-03

### 新增
- `HomeActivity`：管家首页（今天 / 看板 / 录音 / 待办），蓝牙状态条、看板横向卡片、动�态流、底部输入条。
- `ChatActivity`：对话式 Vibe Coding（流式思考 → 看板卡片 → 继续说改），替代原 `ViewCreatorActivity`。
- `Ui.java` 设计系统：色板、间距、圆角、tab/卡片/圆点等小部件统一从这里取。
- `ViewHostActivity`：原生工具栏（返回 / 标题 / ⋯）+ 刷新 / 导出 HTML / 再改一版 / 删除。
- `ViewStore`：`created` / `size` / `rename`，配合详情页与管理菜单。
- 看板可导出为 HTML（SAF `ACTION_CREATE_DOCUMENT`，不需要存储权限）。

### 变更
- 启动页从 `MainActivity` 改为 `HomeActivity`；原控制面板降级为「设置 · 调试」，从右上角 ⚙ 进入。
- 删除 `ViewCreatorActivity`（能力并入对话页）。

### 验证
- 编译安装通过；冷启动无崩溃（设备端 smoke test）。

---

## 未发布（v1.2.0 候选）— 2026-12-03

### 新增
- **自定义视图（WebView 宿）**：用系统 Chromium 渲染本地单文件 HTML，视图 = `views/<id>/index.html`（+ 可选 `view.json` 标题）。
  入口「自定义视图」：打开示例看板 / 打开已装视图 / 从文件导入 HTML / 管理（删除）。
- **只读数据桥 `DataBridge`**（`window.__AudioAgent.call(method, argsJson)`）：`meta`、`summary.today`、
  `ledger.range`、`ledger.daily`、`notes.recent`、`notes.search`、`todos.open`；不暴露 SQL，不能改数据。
- 示例看板（`assets/views/demo`）：环形图 + 7 天柱状图 + 最近笔记 + 待办；Chart.js 4 打包在 `assets/lib`，离线可用。
- **App 内生成看板 `ViewGenerator` + `ViewCreatorActivity`**：一句话需求 → DeepSeek 出 HTML → 预览 → 保存；
  二次生成会把上一版 HTML 作为上下文做增量修改。
- `ViewStore`：`writeView` / `label` / `newId` / 预览目录；`AgentDb.ledgerTypes` / `dbSummary` 供生成器描述数据现状。
- `SystemBars`：统一处理 Android 15+ 强制 edge-to-edge 的状态栏/手势条内边距与图标明暗。

### 修复
- **打开 App 就崩（`ForegroundServiceDidNotStartInTimeException`）**：界面里所有 `startForegroundService`
  改为优先 `startService`（界面在前台合法、没有 5 秒死线），失败再降级。此前 `ACTION_QUERY_STATUS`
  这类不落通知的动作会让系统在 5 秒后杀掉整个进程 —— 实测把正在生成的看板一起带走了。
- 视图页/生成页内容画到状态栏下面（全面屏适配）。

- **流式生成**：`LlmClient.chatStream`（SSE）+ `ViewGenerator.Progress`；生成页实时显示模型吐出的
  `reasoning_content`（思考过程）和正文，带字数与「第 n/2 次尝试」；每 120 ms 刷一次 UI，不卡主线程。
- 「先思考再写」开关：关掉时请求带 `thinking:{type:"disabled"}`，更快更省。

### 修复
- 流式解析把 `content: null` 当字符串 `"null"` 拼进正文（`org.json` 的 `optString` 行为），
  显示成一堆 "null"，改为判空。
- 生成页在思考阶段把 `max_tokens` 用光 → 无正文；限额 8192 → 16000。
- 模型用 `top` 当变量名/元素 id 导致 `top.appendChild is not a function`：
  prompt 加保留字规则 + 静态校验拦截 + 失败原因回灌重试。

### 验证（小米 25019PNF3C / Android 17 / WebView 157）
- 生成「最近 7 天热量收支双柱看板」：首次输出被截断（3675 字符、无 `</html>`），自动重试成功（6209 字符），
  保存为 `gen-1203-2246`；页面显示今日 +800 千卡、7 天柱状图（仅 12-03 有数据）、每日明细表。
- 预览与保存后的页面数据一致（同一个只读桥）。
- 流式：生成中实时看到 11707 字符的思考过程；完成时 `usage: prompt 1411 / completion 9130 / reasoning 6286`，
  约 40 s；保存为 `gen-1203-2254`，页面顶部四个数字、7 天柱状图、点柱子看当天明细都正常。

---

## v1.1.0 — 2026-12-03

> 安装包：`releases/v1.1.0/AudioAgent-v1.1.0-debug.apk`（versionCode 2）

### 新增
- 本地转录链路：录音结束自动入队 → 上传到 Mac 上的 whisper.cpp 服务 → 结果写同名 `.txt` / `.json`。
- `server/`：`whisper-server`（模型常驻）+ Python 标准库代理（token 鉴权、固定 JSON 契约、健康检查），
  一键启动脚本 `start_server.sh`、可选 launchd 自启 `install_autostart.sh`。
- App 端新增 `AsrConfig` / `AsrClient` / `TranscriptStore` / `TranscriptQueue`
  （单线程队列、3 次退避重试、队列落盘、`ASR_STATUS` 广播），无第三方依赖。
- App 面板：服务地址 / token / 语言 / 自动转录开关 / 测试连接 / 录音与转录列表（查看、立即转录、重新转录）。
- 静音录音跳过转录（`recordSpeechMs` 阈值），避免 Whisper 在噪声上产生幻觉文本。
- `adb` 调试动作 `SET_ASR`，可脚本化配置转录服务。

### 验证
- 9 s 中文录音 → 27 字，耗时 4.1 s（M1 / turbo q5）。
- 6 s 静音录音 → 正确跳过。
- 手机经局域网访问服务：health + multipart 上传 + 返回分段结果均通过。

---

## 未发布（自定义视图 / WebView）

- 新增 `ViewHostActivity`：用系统 Chromium WebView 渲染本地 HTML 视图，不打包内核。
- 新增 `DataBridge`：只读 JS 桥（summary/ledger/notes/todos/search），`window.__AudioAgent.call()`。
- 新增 `ViewStore`：视图目录管理、示例安装、HTML 导入。
- App 面板新增「自定义视图」；内置 Chart.js 4 与示例看板（今日环形图 + 7 天趋势 + 最近笔记 + 待办）。
- 安全：禁网络、禁 file 跨域、禁内容访问、视图 Activity 不导出。
- 实测：示例看板正常渲染（800 kcal、7 天柱状图、笔记列表）。

---

## 未发布（DeepSeek 云端 ASR 兜底）

- 接入 DeepSeek 官方 `POST /v1/tools/asr`（¥0.39/小时，限时 5 折），与 LLM 共用同一个 key。
- `DeepSeekAsr`：超过接口限制（约 120 s / 8 MB）自动按 90 秒切片再拼接。
- 引擎优先级：端侧 SenseVoice → DeepSeek ASR → 自建局域网服务；结果里标明实际引擎。
- 文档补充 TTS 与 ASR 的区别，以及 DeepSeek Search/Fetch 可用于后续调研。

---

## 未发布（结构化整理）

- 新增 `LlmClient` / `LlmConfig`：DeepSeek（或任意 OpenAI 兼容）chat/completions + JSON 模式，无第三方依赖。
- 新增 `Extractor`：转录完成后抽取摘要 / 待办 / 账本事件，写入 SQLite。
- 新增 `AgentDb`：notes / ledger / todos / FTS4 全文索引；热量等聚合用 SQL，不让模型心算。
- App 面板：「结构化整理」配置（key/模型/地址）、测试连接、今日概览（摄入/消耗/净值 + 待办）、最近答复。
- 支持**估算**：用户只说"吃了半斤榴莲蛋糕"这类没给数值的话，模型按常识估算并标 `estimated`，
  概览里显示 `*`；`reply` 给出估算区间与依据。
- 抽取策略：既成事实（已吃/已运动）倾向记账，假设性提问只回答不记账。
- 上下文注入：每次请求带「今日已记账数 + 最近 3 条摘要 + 未完成待办」，重复内容不再重复记账。
  （DeepSeek API 本身无记忆，messages 每次全量重发。）
- 未配置 key 时自动跳过，不影响录音与转录。

---

## 未发布（端侧转录）

- 集成 sherpa-onnx v2.0.3 官方 AAR + SenseVoice int8 中文模型，录音在**手机本地**离线转录，不再依赖 Mac。
- `OnDeviceAsr`：WAV → float[] → OfflineRecognizer；自动过滤 SenseVoice 的 `<|zh|>` 之类标签。
- 队列策略：端侧优先，模型缺失/识别失败自动回退到局域网服务。
- App 面板新增「端侧离线识别」开关与模型状态；`tools/fetch_asr_assets.sh` 一键下载 AAR + 模型并推送。
- APK 32 MB（仅 arm64）；模型 226 MB 放外部私有目录，不进 APK。
- 实测：7 s 音频端侧 1.7 s（服务端 4.0 s）；关闭 Wi-Fi 后仍可转录。

---

## 未发布（M1 收件箱）

- 转录服务新增收件箱落盘：每次成功转录后写 `~/AudioAgent/inbox/<录音名>.md` + `<录音名>.wav`。
- 笔记格式固定：YAML front-matter（id/created/duration/asr/lang/audio/processed）+ 正文 + `## segments`。
- 数据目录与代码分离，可用 `AUDIOAGENT_DATA` 覆盖；换机器整目录搬迁，为后续"不带 Mac"做准备。
- 验证：手机录音 5 s → 转录 17 字 → 收件箱出现对应 md/wav。

---

## 未发布（代码精简，无行为变化）

- 删除死代码：`onMediaButtonEvent` 里算而不用的 `actionName`；`silentThread` 只赋值不读取的字段。
- 删除已废弃 API：`AudioManager.registerMediaButtonEventReceiver` / `unregisterMediaButtonEventReceiver`
  自 API 21 起为空实现，媒体键路由只保留 `MediaSession.setMediaButtonReceiver`；连带去掉
  `mediaButtonReceiverRegistered`、`btMonitorRegistered` 两个无效状态位和 `ComponentName` 依赖。
- 三处 `SDK>=33 ? registerReceiver(..., NOT_EXPORTED) : ...` 样板收敛为 `registerLocalReceiver()`；
  `stopListening()` 与 `onDestroy()` 两份重复清理收敛为 `teardown()`。
- `EventLogger`：原来每写一行都整文件读一遍做截断检查，改为每 200 行检查一次 + 96 KB 门槛，
  日志量越大收益越明显（日志内容与格式完全不变）。
- `WavWriter`：复用 PCM 输出缓冲，去掉每 128 ms 一次的 `ByteBuffer` 分配。
- `keyCodeName()` 由 12 行 switch 改为 `KeyEvent.keyCodeToString()`，少维护一张表。
- 全限定名收敛（`KeyEvent`、`SharedPreferences`、`BluetoothDevice`、`BluetoothA2dp`、`VibrationEffect`）。
- 清理重复 import（`BluetoothMonitor` 的 `PackageManager`）与 import 顺序。
- 回归验证：构建通过；真机路由仍指向本 App；模拟按键开/停正常；WAV 16 kHz/16 bit/mono 校验通过。

---

## v1.0.0 — 2026-12-03

首个可用版本：**戴着蓝牙耳机双击，就能开始/停止一段录音，并落成 WAV。**

### 新增

**核心**
- 蓝牙耳机媒体键启停录音：`MEDIA_PLAY` / `MEDIA_PAUSE` / `MEDIA_PLAY_PAUSE` / `HEADSETHOOK` 都映射为「切换录音」，`MEDIA_NEXT` / `MEDIA_STOP` 为停止，`MEDIA_PREVIOUS` 为开始，600 ms 防抖。
- MediaSession 抢占媒体键路由：`setActive` + `setMediaButtonReceiver` + 音频焦点 + 常驻流式静音 AudioTrack（让 HyperOS 把 `Media button session` 指向本 App，并让 A2DP 真的处于 PLAYING）。
- `MediaButtonReceiver` 兜底通道：media button session 为 null 时由它转发给服务。
- 两种录音源：手机麦（默认，按键全程可用）/ 耳机麦 SCO（`startBluetoothSco` + `setPreferredDevice` + `VOICE_COMMUNICATION`，3 秒连不上自动回退）。
- WAV 落盘：16 kHz / 16 bit / mono，停止时回填头部；收尾在后台线程，不阻塞主线程。

**交互与反馈**
- 按键即时反馈：开始 = 短震动 + `TONE_PROP_BEEP`；停止 = 双震动 + `TONE_PROP_ACK`；空操作 = 长震动。
- 通知栏常驻卡片：录音中显示文件名 + 计时器，动作按钮「停止并保存 / 开始录音」。
- 静音自动停止（VAD）：连续静音 N 秒自动保存；耳机麦模式默认 8 秒，手机麦模式默认关闭，可配。
- 音量键双击停止：录音中快速按两下音量键即停止（适用于有音量键的耳机）。
- 超时自动停止：默认 60 秒，可配（最小 5 秒）。
- App 控制面板：启动/停止监听、开始/停止录音、SCO 勾选、自动停止/静音停止秒数、模拟按键、最近按键、日志查看、电池白名单。
- 设置持久化（SharedPreferences）。

**可观测性**
- 事件日志 `files/logs/events.log`（按键 keycode、SCO 状态、A2DP 状态、录音来源、保存结果，保留 1500 行）。
- 蓝牙监控：ACL / HFP / A2DP 播放状态广播。
- `tools/` 运维脚本：构建安装、干净启动、实时日志、现场快照。

### 修复

- **核心 bug：能开始、停不下来**。静音轨原为 `MODE_STATIC` + `setVolume(0f)`，被 AudioFlinger 标记 `mutedState:clientVolume` → A2DP 被 suspend → 蓝牙栈把 AVRCP 状态改成暂停（`MetadataChanged: set to pause due to a2dp suspend`）→ 耳机后续 PAUSE 键被 "music not playing" 规则丢弃。改为流式全 0 PCM、正常音量、监听期间常驻后消失。
- 主线程 `recordThread.join(1000)` 造成的卡顿/ANR 风险；录音收尾全部搬到 `AudioAgent-save` 线程。
- `recorder` 字段在停止时被置空导致的 NPE 竞态；录音线程改用局部引用。
- 唤醒锁 `acquire(10 分钟)` 固定超时导致长录音中途失效；改为按自动停止时长 + 60 秒。
- 通知栏按钮点击无效：`MediaStyle` 会把按钮换成 MediaSession 命令（走 `onPlay/onPause`，此前未实现）；同时通知渠道 `IMPORTANCE_LOW` 会折叠动作按钮。已实现 `onPlay/onPause/onStop/onSkipToNext/onSkipToPrevious`，并改用 `IMPORTANCE_DEFAULT`（静音）的 `audio_agent_v2` 渠道。
- Android 13+ 动态注册广播未带 `RECEIVER_NOT_EXPORTED` 导致闪退。
- `START_STICKY` 重启后服务不恢复监听；用 `wasListening` 标记自动恢复。
- 从 `MediaButtonReceiver` 启动服务在 Android 12+ 可能抛 `ForegroundServiceStartNotAllowedException`；改为先 `startService`，失败再回退前台服务。

### 验证（真机：小米 25019PNF3C / HyperOS 4.0.4.0 / Android 17）

- 连续 4 次真耳机双击：开始 9 s → 停止 → 开始 → 三击 NEXT 停止，全部正确，`AvrcpTargetService` / `MediaSessionService` / App 日志逐条对应。
- 路由：`Media button session is com.example.helloworld/PersonalAudioAgent`，`Last MediaButtonReceiver` 亦指向本 App。
- 录音期间 A2DP `mIsPlaying: true`；空闲时同样保持（静音流常驻）。
- WAV 校验：16 kHz / 16 bit / mono，峰值 9070（手机麦）、9660（耳机麦）。
- 自动停止：5 秒设定 → 到点自动保存。
- 静音自动停止：耳机麦录音，静音 8 秒 → 自动保存（时长 11 s / 14 s 两次）。
- 锁屏状态下双击可正常停止并保存。

### 已知问题 / 限制

1. **耳机麦（SCO）模式下耳机手势无法用于停止**：一旦接通 SCO，耳机的双击/三击/长按被固件解释为通话控制（HFP），安卓没有 API 交给第三方 App。只能靠静音自动停止 / 超时 / 通知栏 / App 按钮。想全程免手请用手机麦模式。
2. **正在放歌的音乐 App 会抢走媒体键**：需要先 `force-stop` 竞争应用再启动监听（`tools/start_listen.sh` 已处理常见应用）。
3. **持续静音 A2DP 有额外功耗**：监听期间静音流常驻，LDAC 连接时尤其明显。
4. **静音阈值固定 RMS 150**：嘈杂环境（地铁/风噪）可能不触发静音停止。
5. **WH-1000XM4（本机）按键不发送**：耳机侧问题，用音乐 App 对照也无效。
6. `AudioService` 仍 `exported="true"`（为 adb 调试），发布前需收紧。
7. 转录（Whisper）与 DJI Mic Mini 2S 的 RFCOMM 解析未实现（方案 Step 4/5）。

---

## 版本路线（计划）

- **v1.0.x** — 稳定性修复：自适应静音阈值、音乐 App 抢占后的"重新抢占"按钮、通知栏动作布局。
- **v1.1.0** — 离线转录：whisper.cpp（tiny/base）+ JNI，录完自动生成同名 `.txt`，录音列表可回放。
- **v1.2.0** — 录音管理：列表/重命名/分享/删除，导出到公共目录。
- **v2.0.0** — DJI Mic Mini 2S：RFCOMM/SPP 按键解析，硬件按键绑定录音。
