#!/bin/bash
set -e
source "$(dirname "$0")/env.sh"
cd "$PROJECT_DIR"
echo "== 构建 debug APK =="
./gradlew assembleDebug --no-daemon --console=plain -q
echo "== 安装到设备 =="
"$ADB" install -r "$APK"
echo "完成：$APK"
