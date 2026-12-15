# AudioAgent v1.0.0（首个可用版本）

发布日期：2026-12-03
安装包：`AudioAgent-v1.0.0-debug.apk`（debug 签名，可直接覆盖安装同签名旧版）

```
package     com.example.helloworld
versionCode 1
versionName 1.0.0
minSdk      24
targetSdk   36
sha256      710b3af51b1ae585c0b25f7664fb436f49facb836172cdfdb493e7d90b0e38c4
```

## 一句话

戴着蓝牙耳机双击「播放/暂停」就能开始一段录音，再双击停止并保存 WAV；全程有震动+提示音反馈，锁屏/后台可用。

## 安装

```bash
adb install -r AudioAgent-v1.0.0-debug.apk
# 或用 Android Studio 打开项目后 Run
```

首次打开 App 需授予「录音」「附近设备」「通知」权限；建议点「加入电池优化白名单」。

## 用法

1. App 内点「启动监听服务」。
2. 双击耳机「播放/暂停」→ 短震+「哔」= 开始录音。
3. 再双击 → 两下短震+「哔哔」= 停止并保存。
4. 文件：`/sdcard/Android/data/com.example.helloworld/files/recordings/*.wav`

默认配置：手机麦、自动停止 60 秒、静音停止关闭（耳机麦模式下静音停止自动为 8 秒）。

## 这一版包含

- 耳机媒体键启停录音（真机验证：连续 4 次双击全部正确）
- 震动 + 提示音反馈
- 通知栏计时 + 停止按钮
- 手机麦 / 耳机麦（SCO）两种录音源
- 静音自动停止（VAD）、超时自动停止、音量键双击停止
- 事件日志、蓝牙/A2DP 状态日志、App 内日志查看
- 崩溃修复：主线程 join、recorder 竞态、广播注册、通知按钮

## 已知限制

- 耳机麦（SCO）模式下耳机手势会变成通话控制，不能用于停止；请用静音自动停止/超时/通知栏。
- 正在放歌的音乐 App 会抢走媒体键，需先 force-stop。
- 监听期间常驻静音 A2DP，有额外功耗。
- 未实现离线转录（Whisper）。

详见项目根目录 `README.md` 与 `CHANGELOG.md`。
