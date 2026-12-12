#!/usr/bin/env python3
# Amoo 通道本地转发：把 HTTP 请求翻译成 AgentBus（抽象 unix socket "agentbus"）调用。
# 只有本机 loopback 可达，供 StepLink 读取 Amoo 会话与发送消息。
import json
import time
import socket
import struct
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

BUS_NAME = "\0agentbus"
CLIENT_ID = "steplink-desktop-0000000000000001"
MAX_FRAME = 16 * 1024 * 1024
_lock = threading.Lock()


class Bus:
    def __init__(self, timeout=15):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(timeout)
        self.sock.connect(BUS_NAME)
        self.seq = 0
        self.server = {}
        self._hello({
            "minProtocol": 3, "maxProtocol": 3, "role": "channel",
            "client": {"id": CLIENT_ID, "version": "0.9.2",
                       "platform": "android", "mode": "cli"},
        })

    def _hello(self, params):
        self.seq += 1
        rid = "sl-%d" % self.seq
        self._write_frame({"type": "req", "id": rid, "method": "connect", "params": params})
        while True:
            frame = self._read_frame()
            t = frame.get("type")
            if t in ("hello-ok", "res"):
                if frame.get("ok") is False:
                    err = frame.get("error") or {}
                    raise RuntimeError(err.get("message") or "握手失败")
                self.server = frame.get("payload") or {}
                return
            rid2 = frame.get("id")
            if t == "req" and rid2:
                try:
                    self._write_frame({"type": "res", "id": rid2, "ok": True, "payload": {}})
                except Exception:
                    pass

    def _recv_n(self, n):
        buf = b""
        while len(buf) < n:
            d = self.sock.recv(n - len(buf))
            if not d:
                raise IOError("agentbus closed")
            buf += d
        return buf

    def _read_frame(self):
        head = self._recv_n(4)
        size = struct.unpack("!I", head)[0]
        if size <= 0 or size > MAX_FRAME:
            raise IOError("bad frame")
        return json.loads(self._recv_n(size).decode("utf-8", "replace"))

    def _write_frame(self, obj):
        body = json.dumps(obj).encode("utf-8")
        self.sock.sendall(struct.pack("!I", len(body)) + body)

    def _exchange(self, method, params, timeout=15):
        self.seq += 1
        rid = "sl-%d" % self.seq
        self._write_frame({"type": "req", "id": rid, "method": method, "params": params})
        while True:
            frame = self._read_frame()
            if frame.get("type") == "res":
                if frame.get("id") != rid:
                    continue
                if not frame.get("ok"):
                    err = frame.get("error") or {}
                    raise RuntimeError(err.get("message") or "调用失败")
                return frame.get("payload") or {}
            rid2 = frame.get("id")
            if frame.get("type") == "req" and rid2:
                try:
                    self._write_frame({"type": "res", "id": rid2, "ok": True, "payload": {}})
                except Exception:
                    pass

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


class BusWorker:
    """常驻一条连接 + 独立读线程：请求排队发、按 id 回收，服务端推的事件由读线程代答。
    这样既不用每次握手，也不会因为事件推送把请求卡住。"""

    def __init__(self):
        self.lock = threading.Lock()
        self.conn = None
        self.pending = {}
        self.seq = 0

    def _connect_locked(self):
        b = Bus(timeout=30)
        self.conn = b
        t = threading.Thread(target=self._read_loop, args=(b,))
        t.daemon = True
        t.start()

    def _read_loop(self, b):
        while True:
            try:
                frame = b._read_frame()
            except Exception:
                break
            t = frame.get("type")
            if t == "res":
                rid = frame.get("id")
                q = self.pending.pop(rid, None)
                if q is not None:
                    try:
                        q.put(frame, False)
                    except Exception:
                        pass
            elif t == "req":
                rid = frame.get("id")
                if rid:
                    try:
                        b._write_frame({"type": "res", "id": rid, "ok": True, "payload": {}})
                    except Exception:
                        pass
        try:
            b.close()
        except Exception:
            pass
        with self.lock:
            if self.conn is b:
                self.conn = None

    def call(self, method, params, timeout=20):
        import queue as _q
        with self.lock:
            if self.conn is None:
                try:
                    self._connect_locked()
                except Exception:
                    self.conn = None
            if self.conn is None:
                raise RuntimeError("连不上 Amoo")
            self.seq += 1
            rid = "sl-%d" % self.seq
            box = _q.Queue()
            self.pending[rid] = box
            try:
                self.conn._write_frame({"type": "req", "id": rid, "method": method, "params": params})
            except Exception:
                self.pending.pop(rid, None)
                self.conn = None
                raise
        try:
            frame = box.get(timeout=timeout)
        except _q.Empty:
            self.pending.pop(rid, None)
            raise RuntimeError("Amoo 没响应")
        if not frame.get("ok"):
            err = frame.get("error") or {}
            raise RuntimeError(err.get("message") or "调用失败")
        return frame.get("payload") or {}


_worker = BusWorker()
_worker_lock = threading.Lock()


def bus_call(method, params, timeout=15):
    global _worker
    try:
        return _worker.call(method, params, timeout=timeout)
    except Exception:
        # 连接可能坏了：丢掉重来一次
        with _worker_lock:
            try:
                if _worker.conn is not None:
                    _worker.conn.close()
            except Exception:
                pass
            _worker = BusWorker()
        return _worker.call(method, params, timeout=timeout)


def do_tasks(limit):
    payload = bus_call("sessions.list", {"limit": limit})
    rows = payload.get("sessions") or []
    items = []
    for s in rows:
        key = s.get("key") or ""
        if not key:
            continue
        title = s.get("title") or s.get("displayName") or s.get("name") or "未命名任务"
        items.append({
            "id": "amoo:" + key,
            "key": key,
            "title": title,
            "updatedAt": s.get("updatedAt") or s.get("updatedAtMs") or 0,
            "status": s.get("status") or "",
        })
    return {"ok": True, "items": items, "total": len(items)}


_sync_cache = {}
_sync_lock = threading.Lock()


def _msg_view(m):
    role = m.get("role") or ""
    text = m.get("text") or ""
    rid = str(m.get("runId") or "")
    if role != "user":
        src = "amoo"
    elif rid.startswith("slc"):
        src = "pc"
    else:
        src = "phone"
    th = m.get("thinking") or []
    thinking = ""
    if isinstance(th, list):
        thinking = "\n".join([str(x) for x in th if x])
    elif th:
        thinking = str(th)
    tools = []
    for tc in (m.get("toolCalls") or []):
        nm = tc.get("name") if isinstance(tc, dict) else None
        if nm:
            tools.append(str(nm))
    seq = (m.get("__stepclaw") or {}).get("seq")
    return {
        "role": role,
        "who": "me" if role == "user" else "amoo",
        "src": src,
        "seq": int(seq) if seq is not None else 0,
        "runId": rid,
        "text": text,
        "thinking": thinking[:600],
        "tools": tools,
        "stopReason": m.get("stopReason") or "",
        "timestamp": m.get("timestamp") or 0,
    }


_ev_lock = threading.Lock()
_ev_fetch = {}


def cached_history(key, limit):
    now = time.time()
    with _ev_lock:
        hit = _ev_fetch.get(key)
    if hit and now - hit[0] < 1.2:
        return hit[1]
    payload = bus_call("chat.history", {"sessionKey": key, "sessionId": key, "limit": limit})
    with _ev_lock:
        _ev_fetch[key] = (now, payload)
        if len(_ev_fetch) > 120:
            for k in list(_ev_fetch.keys())[:40]:
                _ev_fetch.pop(k, None)
    return payload


def do_events(key, since, wait):
    since = int(since or 0)
    deadline = time.time() + max(1, min(int(wait or 20), 25))
    while True:
        try:
            r = do_sync(key, since)
        except Exception as e:
            return {"ok": False, "error": str(e)}
        if r.get("messages"):
            r["long"] = True
            return r
        if time.time() >= deadline:
            r["long"] = True
            r["timeout"] = True
            return r
        time.sleep(0.6)


def do_sync(key, since):
    """只回比 since 新的消息，顺带把最近的合并进本地缓存。"""
    since = int(since or 0)
    payload = cached_history(key, 80)
    rows = payload.get("messages") or []
    with _sync_lock:
        cache = _sync_cache.setdefault(key, {})
        for m in rows:
            v = _msg_view(m)
            if v["seq"] > 0:
                cache[v["seq"]] = v
        if len(cache) > 600:
            for k in sorted(cache)[:200]:
                cache.pop(k, None)
        items = [cache[k] for k in sorted(cache) if k > since]
        max_seq = max(cache) if cache else since
    return {"ok": True, "messages": items, "seq": max_seq, "count": len(items)}


_hist_cache = {}
_hist_lock = threading.Lock()


def do_history_cached(key, limit):
    """同一会话 1.5 秒内复用上次结果；读失败时退回过期缓存，别让界面空着。"""
    now = time.time()
    with _hist_lock:
        hit = _hist_cache.get(key)
    if hit and now - hit[0] < 1.5 and len(hit[1].get("messages") or []) >= 0:
        return hit[1]
    try:
        res = do_history(key, limit)
    except Exception as e:
        if hit and now - hit[0] < 120:
            res = dict(hit[1])
            res["stale"] = True
            return res
        raise
    with _hist_lock:
        _hist_cache[key] = (now, res)
        if len(_hist_cache) > 200:
            for k in list(_hist_cache.keys())[:50]:
                _hist_cache.pop(k, None)
    return res


def do_history(key, limit):
    limit = max(1, int(limit or 80))
    need = min(2000, max(limit * 2, 120))
    payload = bus_call("chat.history", {"sessionKey": key, "sessionId": key, "limit": need})
    rows = payload.get("messages") or []
    if len(rows) > limit:
        rows = rows[-limit:]
    out = []
    for m in rows:
        text = m.get("text") or ""
        if not str(text).strip():
            continue
        role = m.get("role") or ""
        rid = str(m.get("runId") or "")
        # 谁发的：slc 前缀=电脑发来的，slp/ik=手机侧发的
        if role != "user":
            src = "amoo"
        elif rid.startswith("slc"):
            src = "pc"
        elif rid.startswith("slp") or rid.startswith("ik"):
            src = "phone"
        else:
            src = "phone"
        seq = (m.get("__stepclaw") or {}).get("seq")
        out.append({
            "role": role,
            "who": "me" if role == "user" else "amoo",
            "src": src,
            "seq": int(seq) if seq is not None else 0,
            "runId": rid,
            "text": text,
            "thinking": ("\n".join([str(x) for x in (m.get("thinking") or []) if x]) if isinstance(m.get("thinking"), list) else str(m.get("thinking") or ""))[:600],
            "tools": [str(tc.get("name")) for tc in (m.get("toolCalls") or []) if isinstance(tc, dict) and tc.get("name")],
            "stopReason": m.get("stopReason") or "",
            "timestamp": m.get("timestamp") or 0,
        })
    return {"ok": True, "messages": out, "count": len(out)}


CFG_PATH = "/sdcard/StepLink/abus.json"
BUSY_STATES = ("running", "working", "thinking", "busy", "in_progress", "processing", "queued")


def load_cfg():
    try:
        with open(CFG_PATH, "r", encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}


def session_busy(key):
    try:
        payload = bus_call("sessions.list", {"limit": 200}, timeout=8)
    except Exception:
        return False
    for s in (payload.get("sessions") or []):
        if str(s.get("key") or "") != key:
            continue
        st = str(s.get("status") or "").lower()
        return st in BUSY_STATES
    return False


def target_key(key):
    cfg = load_cfg()
    if not cfg.get("isolated"):
        return key
    if not str(key).startswith("agent:main:"):
        return key
    return str(cfg.get("isolatedSession") or "agent:main:explicit:steplink")


def do_send(key, text, src="phone"):
    real = target_key(key)
    if session_busy(real):
        return {"ok": False, "busy": True, "retryAfterMs": 1500,
                "error": "会话正在执行，先排队，等这一轮结束再发"}
    prefix = "slc" if str(src) == "pc" else "slp"
    run_id = "%s-%d" % (prefix, int(time.time() * 1000))
    ctx = {
        "session_id": real,
        "msg_id": run_id,
        "channelMessageId": run_id,
        "trace_id": "tr-" + run_id,
        "channel": "steplink",
        "source": "steplink",
    }
    payload = bus_call("chat.send", {
        "sessionId": real,
        "sessionKey": real,
        "text": text,
        "idempotencyKey": run_id,
        "stepclaw": ctx,
    }, timeout=60)
    return {"ok": True, "payload": payload, "runId": run_id, "key": real}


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

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        try:
            if u.path == "/health":
                self._send(200, {"ok": True, "service": "amoo-bus-proxy"})
            elif u.path == "/gw-tasks":
                limit = int((q.get("limit") or ["100"])[0])
                self._send(200, do_tasks(limit))
            elif u.path == "/sync":
                key = (q.get("key") or [""])[0]
                since = (q.get("since") or ["0"])[0]
                if not key:
                    self._send(400, {"ok": False, "error": "缺少 key"})
                else:
                    self._send(200, do_sync(key, since))
            elif u.path == "/events":
                key = (q.get("key") or [""])[0]
                since = (q.get("since") or ["0"])[0]
                wait = (q.get("wait") or ["20"])[0]
                if not key:
                    self._send(400, {"ok": False, "error": "缺少 key"})
                else:
                    self._send(200, do_events(key, since, wait))
            elif u.path == "/gw-history":
                key = (q.get("key") or [""])[0]
                limit = int((q.get("limit") or ["80"])[0])
                if not key:
                    self._send(400, {"ok": False, "error": "缺少 key"})
                else:
                    self._send(200, do_history_cached(key, limit))
            else:
                self._send(404, {"ok": False, "error": "没有这个接口"})
        except Exception as e:
            self._send(200, {"ok": False, "error": str(e)})

    def do_POST(self):
        u = urlparse(self.path)
        try:
            n = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(n) if n else b"{}"
            body = json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            body = {}
        try:
            if u.path == "/gw-send":
                key = str(body.get("key") or "")
                text = str(body.get("text") or "")
                if not key or not text.strip():
                    self._send(400, {"ok": False, "error": "缺少会话或内容"})
                else:
                    self._send(200, do_send(key, text, str(body.get("src") or "phone")))
            else:
                self._send(404, {"ok": False, "error": "没有这个接口"})
        except Exception as e:
            self._send(200, {"ok": False, "error": str(e)})


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", int(__import__("os").environ.get("PORT","8688"))), Handler).serve_forever()
