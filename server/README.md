# 本地转录服务（whisper.cpp）

给 AudioAgent 用的局域网 ASR 服务。手机录完音 → 上传 WAV → 这里用 whisper.cpp 转成文字 → 手机存成同名 `.txt`。

```
手机 App ──HTTP(token)──> :8765  Python 代理（鉴权 + 固定 JSON 契约）
                                   └──HTTP(localhost)──> :8766 whisper-server（常驻模型）
```

## 一次性准备

```bash
brew install whisper-cpp          # 已装可跳过，验证：which whisper-cli whisper-server
cd server
# 模型（约 547 MB，走镜像）
curl -L -o models/ggml-large-v3-turbo-q5_0.bin \
  https://hf-mirror.com/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q5_0.bin
```

## 启动 / 停止

```bash
cd server
./start_server.sh
```

首次运行会生成 `server/.token`（权限 600），并把 token 打印出来。App 里要填的地址和 token：

```bash
ipconfig getifaddr en0         # 例如 192.168.1.100
cat server/.token              # 例如 191ffbfa...
```

停止：`Ctrl-C`（脚本会连带杀掉 whisper-server）。

## 接口

```http
GET  /api/v1/health
     Header: X-AudioAgent-Token: <token>
     -> {"ok":true,"engine":"whisper.cpp","model":"large-v3-turbo","uptime_s":12}

POST /api/v1/transcribe?language=zh
     Header: X-AudioAgent-Token: <token>
     Body:   multipart/form-data
               file=<16 kHz / 16 bit / mono WAV>
               language=zh（可选，也可用 query）
     -> {"text":"…",
         "segments":[{"start":0.0,"end":6.48,"text":"…"}],
         "language":"chinese","duration":6.48,
         "engine":"whisper.cpp","model":"large-v3-turbo",
         "elapsed_ms":4311,"audio_ms":6764}
```

也可以直接 POST 原始 WAV 字节（`Content-Type: audio/wav`），不包 multipart。

## 收件箱（agent 的输入口）

每次转录成功后，服务会把这次录音落成"原始笔记"，供后面的整理 agent 消费：

```
~/AudioAgent/                     # 数据目录，可用 AUDIOAGENT_DATA 覆盖
└── inbox/
    ├── 20261203_183639.wav       # 原始音频
    └── 20261203_183639.md        # front-matter + 正文 + 分段
```

笔记格式（只增不改，agent 不得编辑）：

```markdown
---
id: 20261203_183639
type: voice-note
created: 2026-12-03T18:36:39+08:00
duration_s: 5
asr: whisper.cpp/large-v3-turbo
lang: zh
audio: 20261203_183639.wav
source: phone
---

<转录正文>

## segments
- 00:00  …
```

- 笔记**只增不改**；整理进度记在 `~/AudioAgent/state.json`（`{"processed": ["id", ...]}`），不回写笔记。
- 代码在 `server/`，数据在 `~/AudioAgent/`：**换机器时整个拷走这个目录即可**。

## 性能参考（M1 / 16 GB / turbo q5）

| 音频时长 | 耗时 | 倍速 |
|---|---|---|
| 6.5 s | 4.3 s | ≈1.5× |
| 61 s | 10.7 s | ≈5.7× |

模型常驻内存（whisper-server 启动时加载，约几秒），之后每次请求只算推理。

## 排查

```bash
# 1) 服务活着吗
curl -s -H "X-AudioAgent-Token: $(cat server/.token)" http://127.0.0.1:8765/api/v1/health

# 2) 手动转一段音频
curl -s -H "X-AudioAgent-Token: $(cat server/.token)" \
     -F "file=@/tmp/test_zh.wav" -F "language=zh" \
     http://127.0.0.1:8765/api/v1/transcribe

# 3) 手机连不上？
adb shell curl -s -m 6 -H "X-AudioAgent-Token: <token>" http://<mac-ip>:8765/api/v1/health
# 失败通常是：mac 开了防火墙 / 手机不在同一个 Wi-Fi / 代理没监听 0.0.0.0
```

- 服务日志：`-` 打到标准输出；whisper 自身日志在 `server/logs/whisper.log`。
- 临时文件：`server/tmp/`（每次请求结束即删）。

## 可选：开机自启（launchd）

手动安装，不需要就跳过：

```bash
cd server && ./install_autostart.sh
```

会在 `~/Library/LaunchAgents` 放一个 `com.audioagent.asr.plist`，登录时启动、崩溃自动拉起；日志在 `server/logs/`。
卸载：`launchctl unload ~/Library/LaunchAgents/com.audioagent.asr.plist && rm ~/Library/LaunchAgents/com.audioagent.asr.plist`
