import json, sys, time, urllib.request

TOKEN = open("/home/hatch/workspace/momo-helper/server/token.txt").read().strip()
BASE = "http://127.0.0.1:8765"

def api(method, path, body=None):
    req = urllib.request.Request(BASE + path, method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)

action = sys.argv[1]
params = json.loads(sys.argv[2]) if len(sys.argv) > 2 else {}
res = api("POST", "/api/muse/command", {"action": action, "params": params})
cmd_id = res.get("id") or res.get("command_id")
print("sent:", json.dumps(res, ensure_ascii=False)[:300])
for i in range(45):
    time.sleep(2)
    cmds = api("GET", "/api/muse/commands")
    items = cmds if isinstance(cmds, list) else cmds.get("commands", [])
    for c in items:
        if str(c.get("id")) == str(cmd_id):
            st = c.get("status") or c.get("state")
            if st in ("done", "completed", "failed", "error"):
                print("RESULT:", json.dumps(c, ensure_ascii=False)[:4000])
                sys.exit(0)
print("TIMEOUT waiting for", cmd_id)
