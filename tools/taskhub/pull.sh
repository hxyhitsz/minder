#!/bin/bash
# 从任务中转站拉取新条目，追加到知识库 inbox.md
# 依赖：系统自带 curl（无需安装任何东西）
set -u
CONF="$HOME/.taskhub.conf"
[ -f "$CONF" ] || { echo "缺少配置 $CONF"; exit 1; }
. "$CONF"          # TASKHUB_URL / TASKHUB_TOKEN / INBOX

CURSOR_FILE="$HOME/.taskhub.cursor"
CURSOR=$(cat "$CURSOR_FILE" 2>/dev/null || echo 0)

RESP=$(curl -sS -m 20 "$TASKHUB_URL/pull?after=$CURSOR" -H "X-Token: $TASKHUB_TOKEN") || exit 1

# 用 python3（macOS 自带）解析 JSON，避免依赖 jq
OUT=$(printf '%s' "$RESP" | /usr/bin/python3 -c '
import json,sys,time
d=json.load(sys.stdin)
for it in d.get("items",[]):
    kind=it.get("kind") or "note"
    print("%d\t%s\t%s\t%s" % (it["id"], it.get("created",""), kind, it["text"].replace("\n"," ")))
print("CURSOR\t%d" % d.get("cursor",0))
') || exit 1

NEW=$(printf '%s\n' "$OUT" | grep -v '^CURSOR' || true)
if [ -n "$NEW" ]; then
  {
    echo ""
    echo "## $(date '+%Y-%m-%d %H:%M') 同步"
    printf '%s\n' "$NEW" | while IFS=$'\t' read -r id created kind text; do
      echo "- [ ] [$kind] $text  <!-- $created -->"
    done
  } >> "$INBOX"
fi

printf '%s\n' "$OUT" | awk -F'\t' '/^CURSOR/{print $2}' > "$CURSOR_FILE"
