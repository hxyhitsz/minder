# Minder — Personal Butler & Knowledge Workbench

> **你的私人管家：随手记下想法与 To Do → 电脑端 / Orca 自动准备资料与总结 → 手机看板即时查看与推进。**
> 一套以 Android 客户端为核心输入终端、配合轻量级 Python 中转服务与 ESP32-S3 BLE 无线麦克风固件的个人管家工作台。

[![Platform](https://img.shields.io/badge/Platform-Android%20(minSdk%2024%20%7C%20targetSdk%2036)-3DDC84?logo=android&logoColor=white)](app/build.gradle)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Python](https://img.shields.io/badge/Relay-Python%203%20Stdlib-3776AB?logo=python&logoColor=white)](server/server.py)
[![Hardware](https://img.shields.io/badge/Hardware-ESP32--S3%20BLE%20Mic-E7352C?logo=espressif&logoColor=white)](firmware/README.md)

---

## 界面与看板展示

### 实机功能截图（1080 × 2400 等比对齐）

<table>
  <tr>
    <th width="33%" align="center">主页看板 &amp; 苏格拉底刷题</th>
    <th width="33%" align="center">多平台链接收藏 &amp; 标签筛选</th>
    <th width="33%" align="center">自然语言生成自定义看板</th>
  </tr>
  <tr>
    <td width="33%" align="center"><img src="docs/shots/diffusion-card.png" width="220" alt="主页与苏格拉底刷题卡片" /></td>
    <td width="33%" align="center"><img src="docs/shots/fav-page.png" width="220" alt="多平台收藏页" /></td>
    <td width="33%" align="center"><img src="docs/shots/view-create.png" width="220" alt="生成自定义看板" /></td>
  </tr>
  <tr>
    <td width="33%" align="center"><sub>顶部切换 LeetCode / LLM / 待办卡片，支持子知识点掌握度追踪与对话检验</sub></td>
    <td width="33%" align="center"><sub>归档博客、视频、公众号、抖音、帖子链接，按主题标签与阅读状态过滤</sub></td>
    <td width="33%" align="center"><sub>用一句话描述需求，本地生成交互式 HTML / 图表看板并保存</sub></td>
  </tr>
  <tr>
    <th width="33%" align="center">饮食与消耗周看板</th>
    <th width="33%" align="center">自定义热量收支看板</th>
    <th width="33%" align="center">流式思考与看板生成过程</th>
  </tr>
  <tr>
    <td width="33%" align="center"><img src="docs/shots/view-week.png" width="220" alt="本周饮食与消耗看板" /></td>
    <td width="33%" align="center"><img src="docs/shots/view-generated.png" width="220" alt="自定义热量收支看板" /></td>
    <td width="33%" align="center"><img src="docs/shots/view-streaming.png" width="220" alt="流式生成自定义看板" /></td>
  </tr>
  <tr>
    <td width="33%" align="center"><sub>7 天摄入 / 消耗柱状图、净热量统计，点击柱子查看当日明细</sub></td>
    <td width="33%" align="center"><sub>基于本地 SQLite 账本实时渲染的 HTML 视图，统一暗色设计语言</sub></td>
    <td width="33%" align="center"><sub>实时展示模型思考流与代码生成进度，生成后即刻保存打开</sub></td>
  </tr>
</table>

### 硬件端：ESP32-S3 BLE 无线麦克风 UI（Sweetie 16）

<div align="center">
  <img src="docs/shots/board-ui-sweetie16.png" width="520" alt="Chain Captain BLE 麦克风板端界面" />
  <br />
  <sub>ESP32-S3 屏幕端实时显示 BLE 连接状态、电量、录音计时与丢帧统计（待机 / 录音中）</sub>
</div>

### UI 设计稿（Dark Bento + 命令面板）

> 视觉规范定义于 [`docs/mockups/README.md`](docs/mockups/README.md)：深色背景 `#0B0D10`、卡片 `#13161C`、描边 `#1F242E`、主强调色 `#4F8CFF`。

| 管家首页 & 看板详情设计稿 | Vibe Coding 对话生成 & 面板管理设计稿 |
| :---: | :---: |
| <img src="docs/mockups/v2-home.png" width="380" alt="首页与看板详情设计稿" /> | <img src="docs/mockups/v2-agent.png" width="380" alt="对话生成与管理面板设计稿" /> |

---

## 核心特性

- **多源语音输入**：支持手机麦克风、蓝牙耳机（MediaSession 双击媒体键 / SCO）、以及自研 **ESP32-S3 BLE 无线麦克风**（ADPCM 压缩传输 + 抖动缓冲）。
- **语音结构化（`Extractor`）**：语音转写后自动抽取为笔记摘要、饮食/运动账本（`ledger`）、主/子待办树（`todos`）或 `@agent` 派活指令。
- **动态 HTML 看板（`ViewGenerator`）**：用自然语言在对话中生成本地 HTML + Chart.js 看板，通过 `DataBridge` 直接读取手机 SQLite 数据。
- **苏格拉底式题库看板（`ProblemBoard`）**：内置算法与 LLM 面试题库（`assets/problems.json`），支持子知识点掌握度追踪、KaTeX 公式渲染与多轮引导对话。
- **手机 To Do ↔ 电脑端 / Orca 协同（`TodoBoard` + `tools/todo_worker.py`）**：手机看板点击「`✦ 准备`」派给电脑端，自动下载论文 PDF / 抓取网页、生成结构化导读与子任务，回流到手机 `todo_items` 看板直接阅读。
- **零重型依赖的 Android 工程**：以原生 Java View 为主（轻量引入 Jetpack Compose 用于看板栈），`minSdk 24 / targetSdk 36`。

---

## 系统架构

```text
┌─────────────────── 手机 App (Android) ───────────────────┐
│ AudioService     前台服务 + MediaSession（耳机按键监听）   │
│ PcmSource        手机麦 / 蓝牙 SCO / BLE 无线麦统一抽象    │
│ TranscriptQueue  异步转录队列 + Extractor 结构化抽取       │
│ HomeActivity     今天 / Agent / 收藏 / 录音 四大工作区     │
│ ChatActivity     看板生成 / 笔记追问 / 苏格拉底刷题对话     │
│ AgentDb          SQLite (notes / todos / ledger / problems) │
└──────────────────────────┬───────────────────────────────┘
                           │ HTTPS / HTTP (X-Token)
┌──────────────────────────▼───────────────────────────────┐
│ 中转站 server/server.py（纯 Python 标准库 + SQLite）      │
│ 任务队列 / 待办同步 / 上下文分发 / 收藏与题库快照 / 用量统计│
└──────────────────────────▲───────────────────────────────┘
                           │ 拉取 / 回写
┌──────────────────────────┴───────────────────────────────┐
│ 桌面端 / Orca 工作站（tools/todo_worker.py）               │
│ 认领 prepare_todo 任务 · 下载论文与摘要 · 回写待办看板材料  │
└──────────────────────────────────────────────────────────┘
```

---

## 快速开始

### 1. 构建 Android App

环境要求：JDK 17+（推荐直接使用 Android Studio 自带 JBR）、Android SDK（API 36）。

```bash
git clone https://github.com/hxyhitsz/minder.git
cd minder

# 1) 配置本地 Android SDK 路径
cp local.properties.example local.properties
# 编辑 local.properties，将 sdk.dir 指向你的 Android SDK 目录

# 2) 构建 Debug APK（项目内含 Gradle Wrapper）
source tools/env.sh
./gradlew assembleDebug --no-daemon
```

- 产物路径：`app/build/outputs/apk/debug/app-debug.apk`
- 一键构建并安装到已连接设备：`./tools/build_install.sh`
- **签名说明**：若本地存在 `.android/debug.keystore`，构建会自动沿用它（方便真机覆盖安装保留数据）；若不存在则自动回退到 Android Gradle 默认 debug keystore，开箱即编。

### 2. 部署中转服务端（可选）

中转服务 [`server/server.py`](server/server.py) 仅依赖 Python 3 标准库 + SQLite：

```bash
cp server/.env.example server/.env
# 编辑 server/.env，设置强随机 TASKHUB_TOKEN

export $(grep -v '^#' server/.env | xargs)
python3 server/server.py
```

如需局域网 Whisper 转录代理、行情抓取或链接原文抓取 Worker，请参考：
- 本地转录服务：[`server/README.md`](server/README.md)
- 中转站与 Worker 部署：[`server/README-relay.md`](server/README-relay.md)

### 3. 硬件 BLE 无线麦克风（可选）

支持 **M5Stack Chain Captain (ESP32-S3)** 作为低功耗 BLE 无线麦克风：
- 固件源码：[`firmware/`](firmware/)（ESP-IDF）与 [`firmware-ui/chain-mic-ui/`](firmware-ui/chain-mic-ui/)
- 协议与设计文档：[`docs/ble-mic.md`](docs/ble-mic.md)

---

## 目录结构

```text
.
├── app/                   Android 客户端源码与资源
├── server/                Python 标准库中转站、Whisper 代理与抓取 Worker
├── firmware/              ESP32-S3 BLE 麦克风固件（ESP-IDF）
├── firmware-ui/           板端 UI 与 Mac 测试客户端
├── tools/                 构建、adb 调试与日志脚本
├── scripts/               题库解析等辅助脚本
├── docs/                  架构说明、UI 设计稿与实机截图
├── local.properties.example
├── server/.env.example
└── LICENSE                MIT License
```

---

## 安全与配置说明

- 所有 Token、API Key、内网/VPS 地址均**不硬编码在仓库中**，请在 App 设置页或环境变量（`TASKHUB_TOKEN` 等）中配置。
- `AudioService` 默认 `exported="false"`，仅在 `debug` 构建中放开以便 `tools/start_listen.sh` 通过 `adb` 调试。
- 更多版本迭代记录见 [`CHANGELOG.md`](CHANGELOG.md)。

---

## License

本项目基于 [MIT License](LICENSE) 开源。
