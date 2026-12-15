#!/usr/bin/env python3
"""Momo Helper 中继服务器（本虚拟机）。

两个面：
  1. 本地 HTTP API（127.0.0.1:8765），只给 Muse 用：
       GET  /health（免鉴权）
       GET  /api/muse/inbox?since=N     读新事件
       POST /api/muse/command           下发命令（open_chat/send_text/dump_tree/status/open_profile/list_nearby/open_nearby_chat/list_conversations/read_chat/home）
       GET  /api/muse/state             各会话最新状态 + 手机心跳
       GET  /api/muse/commands          命令执行情况
     另保留 /api/events、/api/commands、/api/ack 供调试（与 MQTT 同等效力）。
  2. MQTT 桥接（连 broker.emqx.io:8084，WSS，走本机出站代理）：
       订阅 momo-helper/<前缀>/up   收手机事件（AES-GCM 加密）
       发布 momo-helper/<前缀>/down 下发命令（AES-GCM 加密）
     手机和服务器都只出站连 Broker，谁都不需要公网 IP / 入站端口。

鉴权与加密：Token（token.txt，chmod 600）既做 HTTP Bearer 鉴权，
也是 AES-256-GCM 密钥的来源（key = SHA-256(Token)）。
主题前缀（topic.txt，chmod 600）128 bit 随机，只在装机时告诉 liu 一次。

依赖：paho-mqtt、cryptography、PySocks（在 server/.venv 里）。
"""
import base64
import hashlib
import json
import os
import re
import secrets
import ssl
import threading
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

import paho.mqtt.client as mqtt
from paho.mqtt.packettypes import PacketTypes
from paho.mqtt.properties import Properties
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

BASE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(BASE, "data")
TOKEN_FILE = os.path.join(BASE, "token.txt")
TOPIC_FILE = os.path.join(BASE, "topic.txt")
EVENTS_FILE = os.path.join(DATA, "events.jsonl")
STATE_FILE = os.path.join(DATA, "state.json")
COMMANDS_FILE = os.path.join(DATA, "commands.json")
LOG_FILE = os.path.join(BASE, "server.log")
PORT = int(os.environ.get("MOMO_PORT", "8765"))
MAX_BODY = 2 * 1024 * 1024

MQTT_BROKER = os.environ.get("MOMO_MQTT_BROKER", "broker.emqx.io")
MQTT_PORT = int(os.environ.get("MOMO_MQTT_PORT", "8084"))

os.makedirs(DATA, exist_ok=True)


def _read_secret(path, gen):
    if os.path.exists(path):
        with open(path) as f:
            return f.read().strip()
    val = gen()
    with open(path, "w") as f:
        f.write(val + "\n")
    os.chmod(path, 0o600)
    return val


TOKEN = _read_secret(TOKEN_FILE, lambda: secrets.token_urlsafe(32))
TOPIC_PREFIX = _read_secret(TOPIC_FILE, lambda: secrets.token_hex(16))
TOPIC_UP = f"momo-helper/{TOPIC_PREFIX}/up"
TOPIC_DOWN = f"momo-helper/{TOPIC_PREFIX}/down"
_AES_KEY = hashlib.sha256(TOKEN.encode()).digest()
_lock = threading.Lock()


def log(msg):
    # 只写 stdout；start.sh 已把 stdout/stderr 重定向到 server.log。
    # 不要同时再往文件里写，否则每行会重复。
    print(f"{datetime.now(timezone.utc).isoformat()} {msg}", flush=True)


# ---- 加密（与 Android 端 javax.crypto 实现对齐） ----
def encrypt_obj(obj):
    raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
    nonce = os.urandom(12)
    ct = AESGCM(_AES_KEY).encrypt(nonce, raw, None)
    env = {"v": 1, "n": base64.b64encode(nonce).decode(),
           "c": base64.b64encode(ct).decode()}
    return json.dumps(env, ensure_ascii=False)


def decrypt_obj(s):
    env = json.loads(s)
    if env.get("v") != 1:
        raise ValueError("bad envelope version")
    nonce = base64.b64decode(env["n"])
    ct = base64.b64decode(env["c"])
    raw = AESGCM(_AES_KEY).decrypt(nonce, ct, None)
    return json.loads(raw.decode("utf-8"))


# ---- 存储（HTTP 与 MQTT 共用） ----
def _load_json(path, default):
    try:
        with open(path) as f:
            return json.load(f)
    except (OSError, ValueError):
        return default


def _save_json(path, obj):
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(obj, f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


def _next_seq():
    try:
        with open(EVENTS_FILE, "rb") as f:
            return sum(1 for _ in f) + 1
    except OSError:
        return 1


def store_event(ev):
    """事件落盘 + 更新会话状态。返回 seq。"""
    ev.setdefault("received_at", datetime.now(timezone.utc).isoformat())
    with _lock:
        ev["seq"] = _next_seq()
        with open(EVENTS_FILE, "a") as f:
            f.write(json.dumps(ev, ensure_ascii=False) + "\n")
        if ev.get("type") in ("message", "notification"):
            st = _load_json(STATE_FILE, {"conversations": {}, "phone": {}})
            name = ev.get("peer") or ev.get("sender") or "unknown"
            conv = st["conversations"].setdefault(name, {})
            conv["last_event_seq"] = ev["seq"]
            conv["last_text"] = ev.get("text", "")
            conv["last_direction"] = ev.get("direction", "in")
            conv["last_at"] = ev["received_at"]
            if ev.get("direction") == "in":
                conv["unread"] = conv.get("unread", 0) + 1
            elif ev.get("direction") == "out":
                conv["unread"] = 0
            _save_json(STATE_FILE, st)
        if ev.get("type") == "heartbeat":
            st = _load_json(STATE_FILE, {"conversations": {}, "phone": {}})
            st["phone"] = {"last_heartbeat": ev["received_at"],
                           "app_version": ev.get("app_version", ""),
                           "service_on": ev.get("service_on", True),
                           "mqtt": ev.get("mqtt", "")}
            _save_json(STATE_FILE, st)
    return ev["seq"]


def ack_command(cid, ok, detail=""):
    with _lock:
        cmds = _load_json(COMMANDS_FILE, {"next_id": 1, "queue": []})
        for c in cmds["queue"]:
            if c["id"] == cid and c.get("status") == "pending":
                c["status"] = "done" if ok else "failed"
                c["result"] = detail
                c["acked_at"] = datetime.now(timezone.utc).isoformat()
        _save_json(COMMANDS_FILE, cmds)


def enqueue_command(action, params):
    with _lock:
        cmds = _load_json(COMMANDS_FILE, {"next_id": 1, "queue": []})
        cmd = {"id": cmds["next_id"], "action": action, "params": params,
               "status": "pending",
               "created_at": datetime.now(timezone.utc).isoformat()}
        cmds["queue"].append(cmd)
        cmds["next_id"] += 1
        cmds["queue"] = cmds["queue"][-200:]
        _save_json(COMMANDS_FILE, cmds)
    return cmd


# 1.0.35：pending 命令最长存活秒数。超过就标 failed(stale_timeout)，永不再发。
# 旧版 pending 会永远挂着，relay 每次重启还反复重发（cmd 530 在 10:06 和
# 11:11 UTC 各发一次，反复打开杨杨得意的聊天）。
STALE_TIMEOUT_SEC = 300


def sweep_stale_commands():
    """把 pending 超过 STALE_TIMEOUT_SEC 的命令标 failed(stale_timeout)。
    年龄按 published_at（已发过）或 created_at（还没发过）算。返回清理条数。
    便宜操作（小 JSON），dispatch 循环每 2 秒调一次，启动时也调一次。"""
    now = datetime.now(timezone.utc)
    cutoff = now.timestamp() - STALE_TIMEOUT_SEC
    stale = []
    with _lock:
        cmds = _load_json(COMMANDS_FILE, {"next_id": 1, "queue": []})
        for c in cmds["queue"]:
            if c.get("status") != "pending":
                continue
            ref = c.get("published_at") or c.get("created_at")
            try:
                ts = datetime.fromisoformat(ref).timestamp()
            except (TypeError, ValueError):
                ts = 0
            if ts < cutoff:
                c["status"] = "failed"
                c["result"] = "stale_timeout"
                c["acked_at"] = now.isoformat()
                stale.append(c["id"])
        if stale:
            _save_json(COMMANDS_FILE, cmds)
    for cid in stale:
        log(f"stale_timeout command id={cid} "
            f"(pending > {STALE_TIMEOUT_SEC}s, not republished)")
    return len(stale)


# ---- 联系方式拦截 ----
_PHONE_RE = re.compile(r"1[3-9]\d[\s\-]?\d{4}[\s\-]?\d{4}")


def contains_contact_info(text):
    if not isinstance(text, str):
        return False
    if _PHONE_RE.search(text):
        return True
    if re.search(r"(微信\s*[号:]?\s*[A-Za-z0-9_\-]{5,}|加我微信|我的微信)", text):
        return True
    return False


# ---- MQTT 桥接 ----
_mqtt_client = None
_mqtt_connected = threading.Event()
_mqtt_rebuild = threading.Event()  # F1: 看门狗要求重建客户端
# F1（2026-11-27）：进程内自愈看门狗阈值。诊断见 docs/diagnosis-2026-11-27.md。
WATCHDOG_CHECK_SEC = 10       # 看门狗每 10 秒检查一次
WATCHDOG_DEAD_THREAD_SEC = 60  # 断开超 60 秒且 loop 线程已死 → 重建客户端
WATCHDOG_STALLED_SEC = 180     # 断开超 180 秒（paho 已重试多次仍失败）→ 重建客户端
MQTT_KEEPALIVE_SEC = 30        # keepAlive 60→30，与手机 1.0.52 对齐
MQTT_SESSION_EXPIRY_SEC = 3600  # v5 会话过期：断线后 1 小时内重连可续会话
# 1.0.35：_published_ids 已删（内存集合，重启即丢，是反复重发的根因）。
# 改为命令上的 published_at + publish_count（落盘 commands.json），
# dispatch 只发从未发过的 pending 命令；手机 MQTT（cleanSession=false，
# QoS 1）本来就会重发未回执的命令，relay 再重发是多余且有害的。


def _rc_name(rc):
    """ReasonCode/int → 可读名字（v5 reason code 或错误码），绝不抛异常。"""
    try:
        if rc is None:
            return "?"
        if hasattr(rc, "getName"):
            try:
                return f"{rc.getName()}({rc.value})"
            except Exception:
                return str(rc)
        return str(rc)
    except Exception:
        return "?"


def _mqtt_watchdog(client):
    """F1：监视单个 MQTT 客户端的连接与 paho loop 线程。

    每 10 秒检查一次。只负责“发现问题 + 要求重建”（置 _mqtt_rebuild），
    重建本身由 mqtt_bridge_loop 的 dispatch 循环触发，走现成的外层
    while True（新建 client、重新 connect、重新订阅）。
    线程随客户端走：_mqtt_client 一旦换成别的 client，本线程即退出。
    """
    disconnected_since = None
    last_note_s = 0
    while _mqtt_client is client:
        try:
            if _mqtt_connected.is_set():
                disconnected_since = None
                last_note_s = 0
            else:
                now = time.monotonic()
                if disconnected_since is None:
                    disconnected_since = now
                down_s = int(now - disconnected_since)
                try:
                    th = client._thread  # paho 内部属性；线程结束时被置 None
                    thread_alive = th is not None and th.is_alive()
                except Exception:
                    thread_alive = False
                if down_s >= WATCHDOG_DEAD_THREAD_SEC and not thread_alive:
                    if _mqtt_client is client:
                        log(f"mqtt watchdog: rebuilding client "
                            f"(thread_alive=False, disconnected_s={down_s})")
                        _mqtt_rebuild.set()
                    return
                if down_s >= WATCHDOG_STALLED_SEC:
                    # paho loop 线程还活着、但已重试多轮仍连不上：状态可能已
                    # 卡住（旧 socket/代理隧道），换全新 client 再试一次。
                    if _mqtt_client is client:
                        log(f"mqtt watchdog: rebuilding client "
                            f"(thread_alive=True, disconnected_s={down_s}, "
                            f"reason=reconnect-stalled)")
                        _mqtt_rebuild.set()
                    return
                if down_s >= 60 and down_s - last_note_s >= 60:
                    log(f"mqtt watchdog: still disconnected {down_s}s "
                        f"(thread_alive={thread_alive})")
                    last_note_s = down_s
        except Exception as e:
            log(f"mqtt watchdog error: {e}")
        time.sleep(WATCHDOG_CHECK_SEC)


def mqtt_publish_command(cmd):
    if not _mqtt_connected.is_set() or _mqtt_client is None:
        return False
    payload = encrypt_obj({"kind": "command", "id": cmd["id"],
                           "action": cmd["action"], "params": cmd["params"]})
    rc = _mqtt_client.publish(TOPIC_DOWN, payload, qos=1).rc
    return rc == mqtt.MQTT_ERR_SUCCESS


def mqtt_bridge_loop():
    global _mqtt_client
    import socks  # PySocks
    while True:
        try:
            # F1（2026-11-27）：MQTT 升 v5——broker 在 DISCONNECT 包里给
            # reason code（Keep alive timeout / Session taken over / Server
            # shutting down……），下次再断直接知道是谁踢的。v5 不接受构造
            # 器的 clean_session 参数，改走 connect() 的 clean_start；
            # SessionExpiryInterval=3600 保留原先 clean_session=False 的
            # 语义：断线 1 小时内重连可续会话、收 QoS1 积压消息。
            client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2,
                                 client_id=f"momo-relay-{TOPIC_PREFIX}",
                                 transport="websockets",
                                 protocol=mqtt.MQTTv5)
            client.ws_set_options(path="/mqtt")
            client.tls_set(cert_reqs=ssl.CERT_REQUIRED)
            px = os.environ.get("https_proxy") or os.environ.get("HTTPS_PROXY")
            if px:
                u = urlparse(px)
                client.proxy_set(proxy_type=socks.HTTP, proxy_addr=u.hostname,
                                 proxy_port=u.port or 3128,
                                 proxy_username=u.username,
                                 proxy_password=u.password)
            client.reconnect_delay_set(min_delay=2, max_delay=60)
            connect_props = Properties(PacketTypes.CONNECT)
            connect_props.SessionExpiryInterval = MQTT_SESSION_EXPIRY_SEC

            def on_connect(c, u, f, rc, props=None):
                if rc == 0:
                    log("mqtt connected, subscribing " + TOPIC_UP)
                    c.subscribe(TOPIC_UP, qos=1)
                    _mqtt_connected.set()
                else:
                    log(f"mqtt connect failed rc={_rc_name(rc)}")

            def on_disconnect(c, u, flags, rc, props=None):
                # F1 item 4：这里只做两件绝不会抛异常的事（清标志、记日志）。
                _mqtt_connected.clear()
                try:
                    from_server = bool(getattr(
                        flags, "is_disconnect_packet_from_server", False))
                    log(f"mqtt disconnected rc={_rc_name(rc)} "
                        f"from_server={from_server}")
                except Exception:
                    pass

            def on_message(c, u, msg):
                try:
                    obj = decrypt_obj(msg.payload.decode("utf-8"))
                except Exception as e:
                    log(f"mqtt bad payload (decrypt fail): {e}")
                    return
                kind = obj.get("kind", "event")
                if kind == "ack":
                    ack_command(obj.get("id"), obj.get("ok", False),
                                obj.get("detail", ""))
                    log(f"mqtt ack id={obj.get('id')} ok={obj.get('ok')}")
                else:
                    seq = store_event(obj)
                    log(f"mqtt event seq={seq} type={obj.get('type')} "
                        f"peer={obj.get('peer')}")

            client.on_connect = on_connect
            client.on_disconnect = on_disconnect
            client.on_message = on_message
            _mqtt_client = client
            _mqtt_rebuild.clear()
            client.connect(MQTT_BROKER, MQTT_PORT, MQTT_KEEPALIVE_SEC,
                           clean_start=False, properties=connect_props)
            client.loop_start()
            # F1：看门狗线程随本 client 走；client 一换它就退出。
            threading.Thread(target=_mqtt_watchdog, args=(client,),
                             daemon=True).start()
            # 命令下发循环：每 2 秒扫一次。先清过期 pending（stale_timeout，
            # 永不再发），再把从未发过的 pending 命令发一次（只发一次，记
            # published_at + publish_count 到落盘文件里，重启也不重发）。
            while True:
                if _mqtt_rebuild.is_set():
                    # F1：看门狗要求重建。先把旧 client 的 loop 线程停掉，
                    # 否则同 client_id 的新旧两个 client 会在 broker 上互踢
                    # （1.0.50 手机端同款毛病）。停不掉也不阻塞，继续走外层
                    # while True 新建 client。
                    _mqtt_rebuild.clear()
                    log("mqtt watchdog: tearing down stale client")
                    try:
                        client.disconnect()
                    except Exception:
                        pass
                    try:
                        client.loop_stop()
                    except Exception:
                        pass
                    _mqtt_client = None
                    _mqtt_connected.clear()
                    break
                time.sleep(2)
                sweep_stale_commands()
                if not _mqtt_connected.is_set():
                    continue
                with _lock:
                    cmds = _load_json(COMMANDS_FILE, {"next_id": 1, "queue": []})
                    pending = [c for c in cmds["queue"]
                               if c.get("status") == "pending"
                               and c.get("published_at") is None]
                for cmd in pending:
                    if mqtt_publish_command(cmd):
                        now = datetime.now(timezone.utc).isoformat()
                        with _lock:
                            cmds = _load_json(COMMANDS_FILE,
                                              {"next_id": 1, "queue": []})
                            for c in cmds["queue"]:
                                if (c["id"] == cmd["id"]
                                        and c.get("status") == "pending"):
                                    c["published_at"] = now
                                    c["publish_count"] = \
                                        c.get("publish_count", 0) + 1
                            _save_json(COMMANDS_FILE, cmds)
                        log(f"mqtt published command id={cmd['id']} "
                            f"action={cmd['action']}")
        except Exception as e:
            _mqtt_client = None
            _mqtt_connected.clear()
            log(f"mqtt bridge error: {e}; retry in 10s")
            time.sleep(10)


# ---- HTTP API ----
class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def _send(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _auth(self):
        return self.headers.get("Authorization", "") == f"Bearer {TOKEN}"

    def _read_json(self):
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0 or n > MAX_BODY:
            return None
        try:
            return json.loads(self.rfile.read(n).decode("utf-8"))
        except ValueError:
            return None

    def do_GET(self):
        u = urlparse(self.path)
        path, qs = u.path, parse_qs(u.query)
        if path == "/health":
            return self._send(200, {"ok": True, "service": "momo-helper-relay",
                                    "mqtt_connected": _mqtt_connected.is_set(),
                                    "topic_prefix": TOPIC_PREFIX,
                                    "time": datetime.now(timezone.utc).isoformat()})
        if not self._auth():
            return self._send(401, {"ok": False, "error": "unauthorized"})
        if path == "/api/commands":
            with _lock:
                cmds = _load_json(COMMANDS_FILE, {"next_id": 1, "queue": []})
                pending = [c for c in cmds["queue"] if c.get("status") == "pending"]
            return self._send(200, {"ok": True, "commands": pending})
        if path == "/api/muse/inbox":
            since = int(qs.get("since", ["0"])[0] or 0)
            out = []
            try:
                with open(EVENTS_FILE) as f:
                    for line in f:
                        try:
                            ev = json.loads(line)
                        except ValueError:
                            continue
                        if ev.get("seq", 0) > since:
                            out.append(ev)
            except OSError:
                pass
            return self._send(200, {"ok": True, "events": out[-200:]})
        if path == "/api/muse/state":
            with _lock:
                st = _load_json(STATE_FILE, {"conversations": {}, "phone": {}})
            return self._send(200, {"ok": True, "state": st})
        if path == "/api/muse/commands":
            with _lock:
                cmds = _load_json(COMMANDS_FILE, {"next_id": 1, "queue": []})
            return self._send(200, {"ok": True, "commands": cmds["queue"][-50:]})
        return self._send(404, {"ok": False, "error": "not_found"})

    def do_POST(self):
        path = urlparse(self.path).path
        if not self._auth():
            return self._send(401, {"ok": False, "error": "unauthorized"})
        body = self._read_json()
        if body is None:
            return self._send(400, {"ok": False, "error": "bad_json"})
        if path == "/api/events":
            ev = body if isinstance(body, dict) else {"data": body}
            seq = store_event(ev)
            return self._send(200, {"ok": True, "seq": seq})
        if path == "/api/ack":
            if body.get("id") is None:
                return self._send(400, {"ok": False, "error": "missing_id"})
            ack_command(body["id"], body.get("ok", False), body.get("detail", ""))
            return self._send(200, {"ok": True})
        if path == "/api/muse/command":
            action = body.get("action")
            params = body.get("params") or {}
            if action not in ("open_chat", "send_text", "dump_tree", "status",
                            "open_profile", "list_nearby", "open_nearby_chat",
                            "list_conversations", "read_chat", "home", "unlock",
                            "open_settings"):
                return self._send(400, {"ok": False, "error": "bad_action"})
            if action == "send_text":
                text = params.get("text", "")
                if not text:
                    return self._send(400, {"ok": False, "error": "empty_text"})
                if contains_contact_info(text):
                    log(f"BLOCKED send_text with contact info: {text[:40]!r}")
                    return self._send(400, {"ok": False, "error": "contact_info_blocked",
                                            "detail": "文本含疑似手机号/微信号，拒绝下发"})
            cmd = enqueue_command(action, params)
            log(f"muse command id={cmd['id']} action={action} params={params}")
            return self._send(200, {"ok": True, "id": cmd["id"]})
        return self._send(404, {"ok": False, "error": "not_found"})


def main():
    log(f"momo-helper relay starting; topic prefix={TOPIC_PREFIX} "
        f"broker={MQTT_BROKER}:{MQTT_PORT}")
    # 1.0.35：启动时先清一次过期 pending（比如上次运行留下的 cmd 530），
    # 别等 dispatch 循环、也别在清掉之前把它再发一次。
    sweep_stale_commands()
    t = threading.Thread(target=mqtt_bridge_loop, daemon=True)
    t.start()
    srv = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    log(f"http api listening on 127.0.0.1:{PORT}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
