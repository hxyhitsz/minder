# AudioAgent v1.1.0 — 录音 + 本地转录

发布日期：2026-12-03
安装包：`AudioAgent-v1.1.0-debug.apk`（debug 签名，覆盖安装保留数据）

```
package     com.example.helloworld
versionCode 2
versionName 1.1.0
minSdk      24
targetSdk   36
sha256      b31fe363ee50ddd01517a3674e3fad05b4a4a64025bcb4907859a78927746a40
```

## 本版新增

**录音（v1.0.0 已有）**：蓝牙耳机双击开/停，震动+提示音反馈，锁屏/后台可用，静音自动停止。

**转录（本版）**：

- 录音保存后自动入队，上传到 Mac 上的 whisper.cpp 服务，结果写同名 `.txt` / `.json`。
- App 面板新增「转录服务」：地址 / token / 语言 / 自动转录开关 / 测试连接。
- 「录音与转录」列表：查看时长与状态，点开看文字，可立即转录 / 重新转录。
- 静音录音自动跳过（不会产生幻觉文本）；服务不可达时 3 次退避重试后标为失败。

## 用法

1. Mac 上启动服务：

   ```bash
   cd server && ./start_server.sh
   ```

2. 手机 App 里填 `http://<Mac IP>:8765` 和 `server/.token` 的内容，点「测试连接」。
3. 双击耳机录音，停止后约 5 秒出文字，点「录音与转录」查看。

## 已知限制

- 未实现端侧离线转录（需要 Mac 在同一局域网）。
- 播放/分享/导出文字尚未做，目前只能查看与复制（文本框可选中）。
- 静音阈值、噪声环境下可能误判。

详见 `README.md` §12 与 `server/README.md`。
