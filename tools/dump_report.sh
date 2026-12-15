#!/bin/bash
# 出问题时的现场快照：路由、A2DP、最近事件、最近按键。
source "$(dirname "$0")/env.sh"
echo "===== media_session ====="
"$ADB" shell dumpsys media_session | grep -E "Media button session|Last MediaButtonReceiver|state=PlaybackState" | head -6
echo "===== bluetooth ====="
"$ADB" shell dumpsys bluetooth_manager | grep -E "StateMachine for|mConnectionState|mIsPlaying" | head -8
echo "===== app events (last 40) ====="
"$ADB" exec-out cat "/sdcard/Android/data/$PKG/files/logs/events.log" | tail -40
echo "===== recordings ====="
"$ADB" shell ls -l "/sdcard/Android/data/$PKG/files/recordings/" | tail -5
