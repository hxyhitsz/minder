#!/bin/bash
# 干净启动监听：清掉会抢媒体键的音乐 App，重启服务，确认路由指向本 App。
# 用法：tools/start_listen.sh [耳机麦 true|false] [自动停止毫秒]
set -e
source "$(dirname "$0")/env.sh"
SCO="${1:-false}"
AUTO="${2:-600000}"
"$ADB" shell am force-stop com.tencent.qqmusic 2>/dev/null || true
"$ADB" shell am force-stop com.kugou.android 2>/dev/null || true
"$ADB" shell am force-stop com.netease.cloudmusic 2>/dev/null || true
"$ADB" shell am force-stop "$PKG"
sleep 1
"$ADB" shell am start-foreground-service -n "$SVC" -a com.example.helloworld.START_LISTENING \
    --ez useScoMic "$SCO" --el autoStopMs "$AUTO"
sleep 2
"$ADB" shell am startservice -n "$SVC" -a com.example.helloworld.CLEAR_LOG
sleep 1
echo "== 媒体键路由 =="
"$ADB" shell dumpsys media_session | grep -E "Media button session|Last MediaButtonReceiver" | head -2
echo "== 蓝牙 A2DP =="
"$ADB" shell dumpsys bluetooth_manager | grep -E "mIsPlaying" | head -3
echo "现在按耳机上的播放/暂停键即可开始/停止录音。"
