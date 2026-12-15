#!/bin/bash
# 公共环境变量：所有脚本 source 这个文件。
export ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export PROJECT_DIR
# Gradle 缓存放在项目内，避免写入 ~/.gradle（某些沙箱/权限环境下会失败）
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$PROJECT_DIR/.gradle-home}"
APK="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
export APK
SVC="com.example.helloworld/.AudioService"
export SVC
PKG="com.example.helloworld"
export PKG
