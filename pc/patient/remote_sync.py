# -*- coding: utf-8 -*-
"""
患者端 → 管理端主机 的远端同步客户端。

背景：管理端作为局域网主机时，患者端不再对外提供服务，只负责采集，
      并把本机会话 / 样本 / 告警增量推送到主机，实现三端一致。

配置：logs/remote.json
    {
      "enabled": true,
      "base": "http://192.168.1.10:8765",
      "pair_code": "ABC123",
      "username": "wangxiaoming",
      "password": "abc12345"
    }

游标：logs/remote_cursor.json（记录已推送到的位置，断线重连后从断点续传）
"""

import json
import os
import threading
import time
import urllib.error
import urllib.request

import auth_db

CONF_NAME = "remote.json"
CURSOR_NAME = "remote_cursor.json"
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))
_STOP = threading.Event()
_THREAD = None
_COOKIE = None

DEFAULT_CURSOR = {"sessions": "1970-01-01T00:00:00Z", "records": 0.0, "alerts": 0.0}


def _log_dir():
    import smart_wrist_monitor as core
    return core.LOG_DIR


def load_config():
    try:
        with open(os.path.join(_log_dir(), CONF_NAME), encoding="utf-8") as f:
            cfg = json.load(f)
        if cfg.get("enabled") and cfg.get("base") and cfg.get("username"):
            return cfg
    except Exception:                                      # noqa: BLE001
        pass
    return None


def _load_cursor():
    p = os.path.join(_log_dir(), CURSOR_NAME)
    try:
        with open(p, encoding="utf-8") as f:
            d = json.load(f)
        return {**DEFAULT_CURSOR, **d}
    except Exception:                                      # noqa: BLE001
        return dict(DEFAULT_CURSOR)


def _save_cursor(c):
    try:
        os.makedirs(_log_dir(), exist_ok=True)
        with open(os.path.join(_log_dir(), CURSOR_NAME), "w", encoding="utf-8") as f:
            json.dump(c, f)
    except Exception:                                      # noqa: BLE001
        pass


def _request(cfg, method, path, body=None, timeout=6):
    global _COOKIE
    data = json.dumps(body).encode("utf-8") if body is not None else None
    headers = {"Content-Type": "application/json"}
    if cfg.get("pair_code"):
        headers["X-Pair-Code"] = cfg["pair_code"]
    if _COOKIE:
        headers["Cookie"] = _COOKIE
    req = urllib.request.Request(cfg["base"].rstrip("/") + path, data=data,
                                 headers=headers, method=method)
    try:
        with OPENER.open(req, timeout=timeout) as r:
            sc = r.headers.get("Set-Cookie")
            if sc and "wg_session=" in sc:
                _COOKIE = sc.split(";")[0]
            raw = r.read().decode("utf-8")
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8", "ignore"))
        except Exception:                                  # noqa: BLE001
            return e.code, {}
    except Exception as e:                                 # noqa: BLE001
        raise ConnectionError(str(e))


def login(cfg):
    st, j = _request(cfg, "POST", "/api/auth/login",
                     {"username": cfg["username"], "password": cfg["password"]})
    if st == 200 and j.get("ok"):
        return True
    st, j = _request(cfg, "POST", "/api/auth/register",
                     {"username": cfg["username"], "password": cfg["password"]})
    return st == 200 and j.get("ok")


def _push_sessions(cfg, cursor):
    with auth_db.connect() as c:
        rows = c.execute(
            "SELECT id, started_at, ended_at, duration_s, source FROM monitor_sessions "
            "WHERE started_at > ? ORDER BY started_at LIMIT 100",
            (cursor["sessions"],)).fetchall()
    if not rows:
        return 0
    for r in rows:
        st, j = _request(cfg, "POST", "/api/sessions",
                         {"client_id": r["id"], "started_at": r["started_at"],
                          "source": r["source"]})
        if st != 200 or not j.get("ok"):
            raise RuntimeError("session push failed: %s %s" % (st, j))
        if r["ended_at"]:
            _request(cfg, "POST", "/api/sessions/%s/close" % r["id"],
                     {"duration_s": r["duration_s"] or 0})
        cursor["sessions"] = r["started_at"]
    return len(rows)


def _push_records(cfg, cursor):
    with auth_db.connect() as c:
        rows = c.execute(
            "SELECT id, session_id, ts, hand, angle, risk, source FROM records "
            "WHERE ts > ? ORDER BY ts LIMIT 200", (cursor["records"],)).fetchall()
    if not rows:
        return 0
    by_sid = {}
    for r in rows:
        by_sid.setdefault(r["session_id"], []).append(r)
    for sid, items in by_sid.items():
        payload = [{"id": r["id"], "ts": r["ts"], "hand": r["hand"],
                    "angle": r["angle"], "risk": r["risk"], "source": r["source"]}
                   for r in items]
        st, j = _request(cfg, "POST", "/api/records:batch",
                         {"session_id": sid, "records": payload})
        if st != 200 or not j.get("ok"):
            raise RuntimeError("records push failed: %s %s" % (st, j))
        cursor["records"] = max(cursor["records"], max(r["ts"] for r in items))
    return len(rows)


def _push_alerts(cfg, cursor):
    with auth_db.connect() as c:
        rows = c.execute(
            "SELECT id, tier, ts, message FROM alerts WHERE ts > ? "
            "ORDER BY ts LIMIT 100", (cursor["alerts"],)).fetchall()
    if not rows:
        return 0
    for r in rows:
        st, j = _request(cfg, "POST", "/api/alerts",
                         {"client_id": r["id"], "tier": r["tier"],
                          "ts": r["ts"], "message": r["message"]})
        if st != 200 or not j.get("ok"):
            raise RuntimeError("alert push failed: %s %s" % (st, j))
        cursor["alerts"] = max(cursor["alerts"], r["ts"])
    return len(rows)


def sync_once(cfg=None):
    """执行一轮增量同步；返回本轮推送条数。"""
    cfg = cfg or load_config()
    if not cfg:
        return 0
    if not _COOKIE and not login(cfg):
        raise RuntimeError("remote login failed")
    cursor = _load_cursor()
    total = 0
    total += _push_sessions(cfg, cursor)
    _save_cursor(cursor)
    total += _push_records(cfg, cursor)
    _save_cursor(cursor)
    total += _push_alerts(cfg, cursor)
    _save_cursor(cursor)
    return total


def _loop():
    backoff = 5
    while not _STOP.is_set():
        try:
            cfg = load_config()
            if cfg:
                n = sync_once(cfg)
                backoff = 5
                _STOP.wait(3 if n else 10)
            else:
                _STOP.wait(10)
        except Exception:                                  # noqa: BLE001
            _STOP.wait(backoff)
            backoff = min(60, backoff * 2)


def start_if_configured():
    """有 remote.json 时启动后台同步线程。"""
    global _THREAD
    if _THREAD is not None:
        return False
    if not load_config():
        return False
    _THREAD = threading.Thread(target=_loop, name="remote-sync", daemon=True)
    _THREAD.start()
    print("[同步] 已启用远端同步 →", load_config().get("base"))
    return True


def stop():
    _STOP.set()
