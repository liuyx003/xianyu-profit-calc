#!/bin/bash
# 停止 Momo Helper 中继服务器。
set -u
BASE="$(cd "$(dirname "$0")" && pwd)"
PID_DIR="$BASE/.run"
if [ -f "$PID_DIR/server.pid" ]; then
  pid=$(cat "$PID_DIR/server.pid")
  kill "$pid" 2>/dev/null && echo "stopped server pid $pid"
  rm -f "$PID_DIR/server.pid"
fi
