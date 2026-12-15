#!/bin/bash
# 启动 Momo Helper 中继服务器（HTTP API + MQTT 桥接，同一进程）。
# 用法：bash ~/workspace/momo-helper/server/start.sh
# 停止：bash ~/workspace/momo-helper/server/stop.sh
set -u
BASE="$(cd "$(dirname "$0")" && pwd)"
LOG="$BASE/server.log"
PID_DIR="$BASE/.run"
mkdir -p "$PID_DIR" "$BASE/data"

if [ -f "$PID_DIR/server.pid" ] && kill -0 "$(cat "$PID_DIR/server.pid")" 2>/dev/null; then
  echo "server already running pid $(cat "$PID_DIR/server.pid")"
  exit 0
fi
cd "$BASE"
nohup "$BASE/.venv/bin/python" server.py >> "$LOG" 2>&1 &
echo $! > "$PID_DIR/server.pid"
echo "server started pid $!"
sleep 2
curl -s -m 5 http://127.0.0.1:8765/health; echo
echo "topic prefix: $(cat "$BASE/topic.txt" 2>/dev/null)"
echo "token file: $BASE/token.txt (do not share)"
