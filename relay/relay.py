#!/usr/bin/env python3
"""
Hermes CoAgent — minimal relay server.

Bridges an Android phone (which dials OUT to us) and a controller (which
POSTs commands to us). Works from anywhere because both sides make outbound
connections; the phone never needs an inbound port through carrier NAT.

Endpoints:
  POST /register  {"device_id","token"}                       -> {"ok":true}
  POST /command   {"device_id","token","action":{...}}        -> {"ok":true,"command_id":"..."}
  GET  /poll?device_id=..    (long-poll, up to 25s)           -> {"commands":[{command_id, action}, ...]}
  POST /result    {"device_id","token","command_id","result"} -> {"ok":true}
  GET  /result?command_id=..[&device_id=..]                   -> {"status":"done","result":..} or {"status":"pending"}
  GET  /devices                                               -> {"ok":true,"devices":[...]}

Auth: tokens for GET requests should be passed via the `X-Hermes-Token`
header. A legacy `?token=` query param is still accepted but discouraged
(URLs land in access logs / proxies). GET /result and /devices require
`token` — either the registered token of the owning device, or the
optional controller token in the env var HERMES_CONTROLLER_TOKEN.
GET /devices requires HERMES_CONTROLLER_TOKEN when it is set; when it is
unset, any registered device token is accepted (single-device dev mode).

In-memory only. Restart wipes state. Stdlib only.
"""

import hmac
import json
import os
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

POLL_TIMEOUT_SEC = 25
POLL_TICK_SEC = 0.25
MAX_BODY_BYTES = 8 * 1024 * 1024   # 8 MB — photo/audio base64 results (4MP JPEG ≈ 2–3 MB base64)
RESULT_TTL_SEC = 300
COMMAND_TTL_SEC = 60  # expire queued commands a device hasn't picked up in 60s
MAX_QUEUE_LEN = 200          # cap pending commands per device (queue-flood guard)
MAX_DEVICES = 1000           # cap distinct registered device_ids (memory guard)
MAX_FRAMES_PER_DEVICE = 200  # cap buffered watch-mode frames per device (drop oldest)
DEVICE_IDLE_TTL_SEC = 24 * 60 * 60  # sweep devices unseen for 24h (queue+event+frames)
SWEEP_INTERVAL_SEC = 300

# Optional out-of-band controller token, set via env. When present, callers
# may pass ?token=<CONTROLLER_TOKEN> to authenticate to GET /result and
# /devices without knowing any device's token.
_CONTROLLER_TOKEN = os.environ.get("HERMES_CONTROLLER_TOKEN", "").strip()

_lock = threading.Lock()
_tokens = {}          # device_id -> token
_result_owner = {}    # command_id -> device_id (who submitted the result)
_queues = {}          # device_id -> [ {command_id, action}, ... ]
_results = {}         # command_id -> {"result": obj, "ts": epoch}
_result_events = {}   # command_id -> threading.Event (set when the result lands)
_events = {}          # device_id -> threading.Event
_frames = {}          # device_id -> [base64_str, ...] (watch-mode frames)
_last_seen = {}       # device_id -> epoch of last successful auth touch
_settings = {}        # shared key/value KB — readable/writable by any agent holding the controller token


def _event_for(device_id):
    ev = _events.get(device_id)
    if ev is None:
        ev = threading.Event()
        _events[device_id] = ev
    return ev


def _touch_device_locked(device_id):
    _last_seen[device_id] = time.time()


def _prune_results_locked():
    cutoff = time.time() - RESULT_TTL_SEC
    stale = [cid for cid, r in _results.items() if r["ts"] < cutoff]
    for cid in stale:
        _results.pop(cid, None)
        _result_owner.pop(cid, None)
        _result_events.pop(cid, None)


def _drain_commands_locked(device_id):
    """Pop a device's queued commands, dropping any older than COMMAND_TTL_SEC
    so a device that reconnects after going offline never executes a stale
    command it should have received minutes/hours ago."""
    q = _queues.get(device_id)
    if not q:
        return []
    now = time.time()
    fresh = [c for c in q if now - c.get("ts", now) < COMMAND_TTL_SEC]
    _queues[device_id] = []
    return fresh


def _sweep_idle_devices_locked():
    cutoff = time.time() - DEVICE_IDLE_TTL_SEC
    for dev_id in list(_last_seen.keys()):
        if _last_seen[dev_id] < cutoff:
            _tokens.pop(dev_id, None)
            _queues.pop(dev_id, None)
            _frames.pop(dev_id, None)
            ev = _events.pop(dev_id, None)
            if ev is not None:
                try: ev.set()  # unblock any lingering long-poll
                except Exception: pass
            _last_seen.pop(dev_id, None)


def _sweeper():
    while True:
        time.sleep(SWEEP_INTERVAL_SEC)
        try:
            with _lock:
                _prune_results_locked()
                _sweep_idle_devices_locked()
        except Exception:
            # Sweeper must never die — the whole relay's health depends on it.
            pass


def _const_eq(a, b):
    """Constant-time string compare. Prevents remote token-timing attacks."""
    if a is None or b is None:
        return False
    try:
        return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))
    except Exception:
        return False


def _auth_ok(device_id, token):
    """Caller holds _lock (or accepts race — it's an in-memory demo)."""
    known = _tokens.get(device_id)
    return known is not None and _const_eq(known, token)


def _device_for_token_locked(token):
    """Reverse lookup: the device_id whose registered token matches. Caller holds _lock."""
    for dev_id, tok in _tokens.items():
        if _const_eq(tok, token):
            return dev_id
    return None


def _controller_auth_ok_locked(token, device_id=None):
    """Token accepted if it matches the configured controller token, or
    matches the specified device's registered token, or (when device_id is
    None) matches ANY registered device token. Caller holds _lock."""
    if not token:
        return False
    if _CONTROLLER_TOKEN and _const_eq(token, _CONTROLLER_TOKEN):
        return True
    if device_id is not None:
        return _auth_ok(device_id, token)
    for dev_token in _tokens.values():
        if _const_eq(token, dev_token):
            return True
    return False


def _strip_token_from_url(s):
    """Remove `token=...` from a URL/log line so tokens never land on disk."""
    if not s or "token=" not in s:
        return s
    out = []
    for part in s.split():
        if "token=" in part:
            # Split on ? and & so we can rebuild without any token= pair.
            base, _, query = part.partition("?")
            if not query:
                # token= might appear in a bare query fragment (rare)
                keep = "&".join(seg for seg in part.split("&")
                                if not seg.startswith("token="))
                out.append(keep)
                continue
            pairs = [seg for seg in query.split("&") if not seg.startswith("token=")]
            rebuilt = base + ("?" + "&".join(pairs) if pairs else "")
            out.append(rebuilt)
        else:
            out.append(part)
    return " ".join(out)


class Handler(BaseHTTPRequestHandler):
    server_version = "HermesRelay/1.0"

    def log_message(self, fmt, *args):
        msg = fmt % args
        sys.stderr.write("[relay] %s - %s\n" % (self.address_string(),
                                                _strip_token_from_url(msg)))

    def _header_token(self):
        """Prefer the X-Hermes-Token header over any ?token= query param."""
        h = self.headers.get("X-Hermes-Token")
        return h.strip() if h else None

    def _read_body(self):
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length <= 0:
            return {}
        if length > MAX_BODY_BYTES:
            return None
        raw = self.rfile.read(length)
        try:
            return json.loads(raw.decode("utf-8"))
        except Exception:
            return None

    def _send_json(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    # ── POST endpoints ──────────────────────────────────────────────────
    def do_POST(self):
        path = urlparse(self.path).path
        body = self._read_body()
        if body is None:
            return self._send_json(400, {"ok": False, "error": "invalid JSON body"})

        if path == "/register":
            device_id = body.get("device_id")
            token = body.get("token")
            if not device_id or not token:
                return self._send_json(400, {"ok": False, "error": "device_id and token required"})
            with _lock:
                existing = _tokens.get(device_id)
                if existing is not None and not _const_eq(existing, token):
                    # Someone else already claimed this device_id. Allow rotation
                    # only if the caller proves knowledge of the previous token
                    # (X-Hermes-Token header) or holds the controller token.
                    proof = self._header_token()
                    if not _const_eq(proof, existing) and not (_CONTROLLER_TOKEN and _const_eq(proof, _CONTROLLER_TOKEN)):
                        return self._send_json(409, {"ok": False, "error": "device_id already registered"})
                if existing is None and len(_tokens) >= MAX_DEVICES:
                    return self._send_json(429, {"ok": False, "error": "device registry full"})
                _tokens[device_id] = token
                _queues.setdefault(device_id, [])
                _event_for(device_id)
                _touch_device_locked(device_id)
            return self._send_json(200, {"ok": True})

        if path == "/command":
            device_id = body.get("device_id")
            token = self._header_token() or body.get("token")
            action = body.get("action")
            if not device_id or not token or action is None:
                return self._send_json(400, {"ok": False, "error": "device_id, token, action required"})
            with _lock:
                if not _auth_ok(device_id, token):
                    return self._send_json(401, {"ok": False, "error": "unknown device or bad token"})
                q = _queues.setdefault(device_id, [])
                if len(q) >= MAX_QUEUE_LEN:
                    return self._send_json(429, {"ok": False, "error": "device queue full"})
                cid = uuid.uuid4().hex
                q.append({"command_id": cid, "action": action, "ts": time.time()})
                ev = _event_for(device_id)
                _touch_device_locked(device_id)
                # Set the signal while holding the lock so a poll clearing
                # the event between queue-append and set() can't lose a wakeup.
                ev.set()
            return self._send_json(200, {"ok": True, "command_id": cid})

        if path == "/result":
            device_id = body.get("device_id")
            token = body.get("token")
            command_id = body.get("command_id")
            result = body.get("result")
            if not device_id or not token or not command_id:
                return self._send_json(400, {"ok": False, "error": "device_id, token, command_id required"})
            with _lock:
                if not _auth_ok(device_id, token):
                    return self._send_json(401, {"ok": False, "error": "unknown device or bad token"})
                _prune_results_locked()
                _results[command_id] = {"result": result, "ts": time.time()}
                _result_owner[command_id] = device_id
                ev = _result_events.pop(command_id, None)
                if ev is not None:
                    ev.set()
                _touch_device_locked(device_id)
            return self._send_json(200, {"ok": True})

        if path == "/frame":
            device_id = body.get("device_id")
            token = body.get("token")
            frame = body.get("frame")
            if not device_id or not token or not frame:
                return self._send_json(400, {"ok": False, "error": "device_id, token, frame required"})
            with _lock:
                if not _auth_ok(device_id, token):
                    return self._send_json(401, {"ok": False, "error": "unknown device or bad token"})
                buf = _frames.setdefault(device_id, [])
                buf.append(frame)
                if len(buf) > MAX_FRAMES_PER_DEVICE:
                    # drop oldest
                    del buf[:len(buf) - MAX_FRAMES_PER_DEVICE]
                buffered = len(buf)
                _touch_device_locked(device_id)
            return self._send_json(200, {"ok": True, "buffered": buffered})

        if path == "/settings":
            token = self._header_token() or body.get("token")
            key = body.get("key")
            value = body.get("value")
            if not key:
                return self._send_json(400, {"ok": False, "error": "key required"})
            if not token:
                return self._send_json(401, {"ok": False, "error": "token required"})
            with _lock:
                if not (_CONTROLLER_TOKEN and _const_eq(token, _CONTROLLER_TOKEN)):
                    return self._send_json(401, {"ok": False, "error": "bad token"})
                if value is None:
                    _settings.pop(key, None)
                else:
                    _settings[key] = value
            return self._send_json(200, {"ok": True, "key": key})

        return self._send_json(404, {"ok": False, "error": "unknown endpoint"})

    # ── GET endpoints ───────────────────────────────────────────────────
    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path
        qs = {k: v[0] for k, v in parse_qs(parsed.query).items()}

        if path == "/poll":
            device_id = qs.get("device_id")
            token = self._header_token() or qs.get("token")
            if not device_id or not token:
                return self._send_json(400, {"ok": False, "error": "device_id and token required"})
            with _lock:
                if not _auth_ok(device_id, token):
                    return self._send_json(401, {"ok": False, "error": "unknown device or bad token"})
                _touch_device_locked(device_id)
                queued = _drain_commands_locked(device_id)
                if queued:
                    return self._send_json(200, {"commands": queued})
                ev = _event_for(device_id)
                ev.clear()

            # Long-poll: wait up to POLL_TIMEOUT_SEC for a command.
            deadline = time.time() + POLL_TIMEOUT_SEC
            while time.time() < deadline:
                remaining = deadline - time.time()
                if remaining <= 0:
                    break
                if ev.wait(min(POLL_TICK_SEC, remaining)):
                    break

            with _lock:
                queued = _drain_commands_locked(device_id)
            return self._send_json(200, {"commands": queued})

        if path == "/result":
            command_id = qs.get("command_id")
            token = self._header_token() or qs.get("token")
            device_id = qs.get("device_id")
            try:
                # Optional long-poll: block up to `timeout` seconds for the
                # result instead of returning "pending" and forcing the client
                # to re-poll. 0 (default) keeps the old immediate-pending path.
                timeout = min(max(float(qs.get("timeout", "0") or "0"), 0.0), POLL_TIMEOUT_SEC)
            except ValueError:
                timeout = 0.0
            if not command_id:
                return self._send_json(400, {"ok": False, "error": "command_id required"})
            if not token:
                return self._send_json(401, {"ok": False, "error": "token required"})
            with _lock:
                # If caller passed device_id, the token must belong to that
                # device (or the controller). Otherwise resolve the device
                # from the result's owner so the token check is not just
                # "any known token" — it must match the owning device.
                owner = _result_owner.get(command_id)
                bound_device = device_id or owner
                # Result not yet submitted and no device_id passed: infer the
                # device from the token so a device's own long-poll isn't
                # 401'd before the phone posts the result (the flaky-401 bug).
                if bound_device is None:
                    bound_device = _device_for_token_locked(token)
                if bound_device is None:
                    # Token matches no device; only the controller may read an
                    # owner-less command (any-device-token auth bypass guard).
                    if not (_CONTROLLER_TOKEN and _const_eq(token, _CONTROLLER_TOKEN)):
                        return self._send_json(401, {"ok": False, "error": "unknown command"})
                elif not _controller_auth_ok_locked(token, bound_device):
                    return self._send_json(401, {"ok": False, "error": "bad token"})
                r = _results.get(command_id)
                if r is not None:
                    return self._send_json(200, {"status": "done", "result": r["result"]})
                ev = _result_events.get(command_id)
                if ev is None:
                    ev = threading.Event()
                    _result_events[command_id] = ev
            if timeout > 0:
                ev.wait(timeout)
                with _lock:
                    r = _results.get(command_id)
                    if r is not None:
                        _result_events.pop(command_id, None)
                        return self._send_json(200, {"status": "done", "result": r["result"]})
            return self._send_json(200, {"status": "pending"})

        if path == "/frames":
            device_id = qs.get("device_id")
            token = self._header_token() or qs.get("token")
            if not device_id or not token:
                return self._send_json(400, {"ok": False, "error": "device_id and token required"})
            with _lock:
                if not _controller_auth_ok_locked(token, device_id):
                    return self._send_json(401, {"ok": False, "error": "bad token"})
                buf = _frames.get(device_id, [])
                _frames[device_id] = []
            return self._send_json(200, {"ok": True, "frames": buf})

        if path == "/settings":
            token = self._header_token() or qs.get("token")
            if not token:
                return self._send_json(401, {"ok": False, "error": "token required"})
            with _lock:
                # READ is open to any registered device token + the controller;
                # WRITE (POST /settings) stays controller-only.
                if not _controller_auth_ok_locked(token):
                    return self._send_json(401, {"ok": False, "error": "bad token"})
                k = qs.get("key")
                if k:
                    return self._send_json(200, {"ok": True, "key": k, "value": _settings.get(k)})
                return self._send_json(200, {"ok": True, "settings": dict(_settings)})

        if path == "/devices":
            token = self._header_token() or qs.get("token")
            if not token:
                return self._send_json(401, {"ok": False, "error": "token required"})
            with _lock:
                # When HERMES_CONTROLLER_TOKEN is configured, ONLY it may list
                # devices — a compromised device token must not enumerate peers.
                if _CONTROLLER_TOKEN:
                    if token != _CONTROLLER_TOKEN:
                        return self._send_json(401, {"ok": False, "error": "bad token"})
                elif not _controller_auth_ok_locked(token):
                    return self._send_json(401, {"ok": False, "error": "bad token"})
                ids = list(_tokens.keys())
            return self._send_json(200, {"ok": True, "devices": ids})

        if path == "/" or path == "/health":
            return self._send_json(200, {"ok": True, "service": "hermes-relay"})

        return self._send_json(404, {"ok": False, "error": "unknown endpoint"})


def main():
    port = 8787
    if len(sys.argv) > 1:
        try:
            port = int(sys.argv[1])
        except ValueError:
            print("usage: relay.py [port]", file=sys.stderr)
            sys.exit(2)
    # Background sweeper: evicts idle devices + stale results so a phone that
    # disappears doesn't pin its queue/event/frames in memory forever.
    threading.Thread(target=_sweeper, name="hermes-sweeper", daemon=True).start()

    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    print("hermes-relay listening on 0.0.0.0:%d" % port, flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
