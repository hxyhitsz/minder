#!/bin/bash
# 每 10 分钟跑一次：把收件箱里的新录音整理进知识库（带锁，避免并发）
set -uo pipefail
DATA="${AUDIOAGENT_DATA:-$HOME/AudioAgent}"
HERE="$(cd "$(dirname "$0")" && pwd)"
DSH_BIN="$(command -v dsh || echo /opt/homebrew/bin/dsh)"
# headless 方式需要 API key；优先用环境变量，其次读本地 key 文件（不带入仓库）
if [ -z "${DEEPSEEK_API_KEY:-}" ] && [ -f "$HOME/.dsh/deepseek-api-key" ]; then
  DEEPSEEK_API_KEY="$(cat "$HOME/.dsh/deepseek-api-key")"
  export DEEPSEEK_API_KEY
fi
LOCK="$DATA/.triage.lock"
LOG="$DATA/logs/triage.log"

mkdir -p "$DATA/logs"
if ! mkdir "$LOCK" 2>/dev/null; then
  echo "$(date '+%F %T') skip: 上一次还在跑" >> "$LOG"
  exit 0
fi
trap 'rmdir "$LOCK" 2>/dev/null' EXIT

cd "$DATA" || exit 1
{
  echo "===== $(date '+%F %T') triage start ====="
  "$DSH_BIN" --profile headless --permission-mode workspace-write - < "$HERE/prompts/triage.md"
  echo "===== $(date '+%F %T') triage end rc=$? ====="
} >> "$LOG" 2>&1
