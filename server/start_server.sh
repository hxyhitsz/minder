#!/bin/bash
# 启动本地转录服务：whisper-server（常驻模型，127.0.0.1:8766）+ 代理（0.0.0.0:8765）
set -euo pipefail
cd "$(dirname "$0")"

MODEL="${MODEL:-models/ggml-large-v3-turbo-q5_0.bin}"
PORT="${PORT:-8765}"
INTERNAL="${INTERNAL:-8766}"
THREADS="${THREADS:-8}"

if [ ! -f "$MODEL" ]; then
  echo "缺少模型：$MODEL" >&2
  echo "下载：curl -L -o server/models/ggml-large-v3-turbo-q5_0.bin \\" >&2
  echo "  https://hf-mirror.com/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q5_0.bin" >&2
  exit 1
fi

mkdir -p logs tmp
echo "[1/2] 启动 whisper-server（模型 $MODEL，端口 $INTERNAL）…"
whisper-server -m "$MODEL" -l zh -t "$THREADS" --host 127.0.0.1 --port "$INTERNAL" \
  >> logs/whisper.log 2>&1 &
WPID=$!
cleanup() { kill "$WPID" 2>/dev/null || true; }
trap cleanup EXIT INT TERM

for i in $(seq 1 90); do
  if nc -z 127.0.0.1 "$INTERNAL" 2>/dev/null; then
    echo "      whisper-server 就绪（${i}s）"
    break
  fi
  if ! kill -0 "$WPID" 2>/dev/null; then
    echo "whisper-server 启动失败，见 logs/whisper.log" >&2
    tail -20 logs/whisper.log >&2
    exit 1
  fi
  sleep 1
done

echo "[2/2] 启动 AudioAgent ASR 代理（0.0.0.0:$PORT）"
echo "      健康检查：curl http://127.0.0.1:$PORT/api/v1/health -H \"X-AudioAgent-Token: \$(cat .token)\""
python3 audio_agent_server.py --port "$PORT" --upstream "http://127.0.0.1:$INTERNAL"
