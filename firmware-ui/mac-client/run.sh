#!/bin/bash
# 板子麦克风 · Mac 端一键启动
#
# 用法：
#   ./run.sh            # 跟着板子 OK 键录音
#   ./run.sh --asr      # 录完调 DeepSeek 转写（需要 DEEPSEEK_API_KEY）
#   ./run.sh --seconds 5 # 自测：连上就录 5 秒
#
# 第一次运行 macOS 会弹「终端 想要使用蓝牙」——必须点允许，否则会 abort。

cd "$(dirname "$0")" || exit 1

if [ ! -x .venv/bin/python ]; then
    echo "初始化虚拟环境…"
    python3 -m venv .venv || exit 1
    ./.venv/bin/pip install -q --upgrade pip
    ./.venv/bin/pip install -q bleak || exit 1
fi

exec ./.venv/bin/python -u mac_mic.py "$@"   # -u：崩溃也不丢输出
