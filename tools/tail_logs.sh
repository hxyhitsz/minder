#!/bin/bash
# 实时看 App 事件日志（按键 / 录音 / A2DP）。
source "$(dirname "$0")/env.sh"
"$ADB" shell "while true; do cat /sdcard/Android/data/$PKG/files/logs/events.log; sleep 2; done" | \
  awk '!seen[$0]++' | tail -n 40
