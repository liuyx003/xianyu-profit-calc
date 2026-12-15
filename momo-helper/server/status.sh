#!/bin/bash
# 检查 Momo Helper 服务器状态（HTTP + MQTT + 最近心跳）。
set -u
BASE="$(cd "$(dirname "$0")" && pwd)"
echo "== server =="
if [ -f "$BASE/.run/server.pid" ] && kill -0 "$(cat "$BASE/.run/server.pid")" 2>/dev/null; then
  echo "running pid $(cat "$BASE/.run/server.pid")"
  curl -s -m 5 http://127.0.0.1:8765/health; echo
else
  echo "NOT running"
fi
echo "== mqtt log (last 5 lines) =="
grep -E "mqtt (connected|disconnected|event|published|ack|bridge)" "$BASE/server.log" 2>/dev/null | tail -5
echo "== last heartbeat =="
python3 -c "import json; s=json.load(open('$BASE/data/state.json')); print(s.get('phone'))" 2>/dev/null || echo "(no state yet)"
echo "== pending commands =="
python3 -c "import json; c=json.load(open('$BASE/data/commands.json')); print([x for x in c['queue'] if x['status']=='pending'])" 2>/dev/null || echo "(none)"
