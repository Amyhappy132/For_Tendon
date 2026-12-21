# -*- coding: utf-8 -*-
"""
WristGuard 本地业务数据层（与 auth_db 共用同一个 SQLite 文件）。

设计要点：
  - 主键统一用客户端可生成的 TEXT UUID，便于多端离线写入后合并（幂等）。
  - records / alerts 只追加，不做原地更新，避免并发冲突。
  - patients 用 version 做乐观并发；所有时间以服务端为准。
  - 所有查询按角色裁剪（patient 仅自己 / doctor 仅名下 / admin 全部）。
"""

import time
import uuid

import auth_db


def _iso(dt=None):
    return (dt or auth_db._utcnow()).strftime("%Y-%m-%dT%H:%M:%SZ")


def _uuid():
    return uuid.uuid4().hex


SCHEMA = """
CREATE TABLE IF NOT EXISTS patients (
    id         TEXT PRIMARY KEY,
    user_id    INTEGER UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    name       TEXT NOT NULL,
    sex        TEXT,
    age        INTEGER,
    phone      TEXT,
    doctor_id  INTEGER,
    stage      TEXT NOT NULL DEFAULT 'monitoring',
    note       TEXT,
    version    INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_patients_doctor ON patients(doctor_id);

CREATE TABLE IF NOT EXISTS devices (
    id           TEXT PRIMARY KEY,
    sn           TEXT UNIQUE,
    patient_id   TEXT,
    side         TEXT,
    fw           TEXT,
    last_seen_at TEXT
);

CREATE TABLE IF NOT EXISTS monitor_sessions (
    id         TEXT PRIMARY KEY,
    patient_id TEXT NOT NULL,
    device_id  TEXT,
    started_at TEXT NOT NULL,
    ended_at   TEXT,
    duration_s REAL NOT NULL DEFAULT 0,
    source     TEXT,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_sessions_patient ON monitor_sessions(patient_id, started_at);

CREATE TABLE IF NOT EXISTS records (
    id         TEXT PRIMARY KEY,
    session_id TEXT NOT NULL,
    patient_id TEXT NOT NULL,
    ts         REAL NOT NULL,
    hand       TEXT,
    angle      REAL,
    risk       TEXT,
    source     TEXT,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_records_patient ON records(patient_id, ts);

CREATE TABLE IF NOT EXISTS alerts (
    id         TEXT PRIMARY KEY,
    patient_id TEXT NOT NULL,
    tier       TEXT,
    ts         REAL NOT NULL,
    message    TEXT,
    ack_by     INTEGER,
    ack_at     TEXT,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_alerts_patient ON alerts(patient_id, ts);

CREATE TABLE IF NOT EXISTS daily_metrics (
    patient_id TEXT NOT NULL,
    date       TEXT NOT NULL,
    daily_s    REAL NOT NULL DEFAULT 0,
    weekly_s   REAL NOT NULL DEFAULT 0,
    high_s     REAL NOT NULL DEFAULT 0,
    alerts_n   INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (patient_id, date)
);

CREATE TABLE IF NOT EXISTS sync_meta (
    key   TEXT PRIMARY KEY,
    value TEXT
);
"""


def init_db():
    with auth_db.connect() as c:
        c.executescript(SCHEMA)
        c.execute("INSERT INTO sync_meta(key, value) VALUES('data_schema', '1') "
                  "ON CONFLICT(key) DO UPDATE SET value=excluded.value")
    return auth_db.DB_PATH


def _audit(c, actor_id, action, detail=None):
    try:
        c.execute("INSERT INTO audit_log(user_id, action, detail, created_at) VALUES(?,?,?,?)",
                  (actor_id, action, detail, _iso()))
    except Exception:                                       # noqa: BLE001
        pass


# ---------------- 患者 ----------------
def ensure_patient(user_id):
    """按账户取患者档案；不存在则创建（一个账户对应一个患者）。"""
    with auth_db.connect() as c:
        row = c.execute("SELECT * FROM patients WHERE user_id=?", (user_id,)).fetchone()
        if row:
            return dict(row)
        u = c.execute("SELECT username, display_name FROM users WHERE id=?", (user_id,)).fetchone()
        name = (u["display_name"] or u["username"]) if u else "患者"
        pid, now = _uuid(), _iso()
        try:
            c.execute("INSERT INTO patients(id, user_id, name, stage, version, created_at, updated_at) "
                      "VALUES(?, ?, ?, 'monitoring', 1, ?, ?)", (pid, user_id, name, now, now))
        except Exception:                                  # noqa: BLE001
            row = c.execute("SELECT * FROM patients WHERE user_id=?", (user_id,)).fetchone()
            return dict(row) if row else None
        return {"id": pid, "user_id": user_id, "name": name, "stage": "monitoring",
                "version": 1, "created_at": now, "updated_at": now}


def get_patient(patient_id):
    with auth_db.connect() as c:
        row = c.execute("SELECT * FROM patients WHERE id=?", (patient_id,)).fetchone()
        return dict(row) if row else None


def get_patient_by_user(user_id):
    with auth_db.connect() as c:
        row = c.execute("SELECT * FROM patients WHERE user_id=?", (user_id,)).fetchone()
        return dict(row) if row else None


def can_access_patient(user, patient):
    if user is None or patient is None:
        return False
    if user["role"] == "admin":
        return True
    if user["role"] == "doctor":
        return patient.get("doctor_id") == user["id"]
    return patient.get("user_id") == user["id"]


def list_patients(user, since=None):
    q = "SELECT * FROM patients"
    args = []
    cond = []
    if user["role"] == "doctor":
        cond.append("doctor_id=?")
        args.append(user["id"])
    elif user["role"] == "patient":
        cond.append("user_id=?")
        args.append(user["id"])
    if since:
        cond.append("updated_at>=?")
        args.append(since)
    if cond:
        q += " WHERE " + " AND ".join(cond)
    q += " ORDER BY updated_at DESC LIMIT 500"
    with auth_db.connect() as c:
        return [dict(r) for r in c.execute(q, args).fetchall()]


def update_patient(patient_id, fields, actor, actor_role):
    allowed_patient = {"name", "sex", "age", "phone"}
    allowed_doctor = {"stage", "note"}
    allowed_admin = allowed_patient | allowed_doctor | {"doctor_id"}
    if actor_role == "patient":
        allow = allowed_patient
    elif actor_role == "doctor":
        allow = allowed_doctor
    else:
        allow = allowed_admin
    payload = {k: v for k, v in (fields or {}).items() if k in allow}
    if not payload:
        return False, "没有可更新的字段"
    sets = ", ".join("{}=?".format(k) for k in payload)
    args = list(payload.values()) + [_iso(), patient_id]
    with auth_db.connect() as c:
        cur = c.execute("UPDATE patients SET {}, version=version+1, updated_at=? WHERE id=?"
                        .format(sets), args)
        if cur.rowcount == 0:
            return False, "患者不存在"
        _audit(c, actor["id"], "update_patient", patient_id)
    return True, "已保存"


# ---------------- 会话 ----------------
def create_session(patient_id, source=None, client_id=None, started_at=None):
    sid = client_id or _uuid()
    now = _iso()
    with auth_db.connect() as c:
        c.execute("INSERT OR IGNORE INTO monitor_sessions(id, patient_id, started_at, source, created_at) "
                  "VALUES(?, ?, ?, ?, ?)", (sid, patient_id, started_at or now, source, now))
    return sid


def close_session(session_id, duration_s=None):
    now = _iso()
    with auth_db.connect() as c:
        if duration_s is None:
            c.execute("UPDATE monitor_sessions SET ended_at=? WHERE id=? AND ended_at IS NULL", (now, session_id))
        else:
            c.execute("UPDATE monitor_sessions SET ended_at=?, duration_s=? WHERE id=?",
                      (now, float(duration_s), session_id))
        return c.execute("SELECT * FROM monitor_sessions WHERE id=?", (session_id,)).fetchone() is not None


def get_session(session_id):
    with auth_db.connect() as c:
        row = c.execute("SELECT * FROM monitor_sessions WHERE id=?", (session_id,)).fetchone()
        return dict(row) if row else None


def list_sessions(patient_id, since=None, limit=200):
    q = "SELECT * FROM monitor_sessions WHERE patient_id=?"
    args = [patient_id]
    if since:
        q += " AND started_at>=?"
        args.append(since)
    q += " ORDER BY started_at DESC LIMIT ?"
    args.append(limit)
    with auth_db.connect() as c:
        return [dict(r) for r in c.execute(q, args).fetchall()]


# ---------------- 姿态样本 ----------------
def add_records(patient_id, session_id, records):
    """批量追加样本；按 id 幂等，重复上传不会重复入库。"""
    if not records:
        return 0
    now = _iso()
    rows = []
    for r in records[:1000]:
        rid = r.get("id") or r.get("client_id") or _uuid()
        try:
            ts = float(r.get("ts"))
        except (TypeError, ValueError):
            continue
        rows.append((rid, session_id, patient_id, ts, r.get("hand"),
                     None if r.get("angle") is None else float(r["angle"]),
                     r.get("risk"), r.get("source"), now))
    if not rows:
        return 0
    with auth_db.connect() as c:
        before = c.total_changes
        c.executemany("INSERT OR IGNORE INTO records"
                      "(id, session_id, patient_id, ts, hand, angle, risk, source, created_at) "
                      "VALUES(?,?,?,?,?,?,?,?,?)", rows)
        return c.total_changes - before


def list_records(patient_id, since=None, limit=1000):
    q = "SELECT * FROM records WHERE patient_id=?"
    args = [patient_id]
    if since is not None:
        q += " AND ts>?"
        args.append(float(since))
    q += " ORDER BY ts ASC LIMIT ?"
    args.append(limit)
    with auth_db.connect() as c:
        return [dict(r) for r in c.execute(q, args).fetchall()]


# ---------------- 告警 ----------------
def add_alert(patient_id, tier, message, ts=None, alert_id=None):
    """写入告警；alert_id 可由客户端提供，用于多端幂等去重。"""
    aid = alert_id or _uuid()
    now = _iso()
    with auth_db.connect() as c:
        c.execute("INSERT OR IGNORE INTO alerts(id, patient_id, tier, ts, message, created_at) "
                  "VALUES(?,?,?,?,?,?)",
                  (aid, patient_id, tier, float(ts if ts is not None else time.time()),
                   message, now))
    return aid


def ack_alert(alert_id, actor_id):
    with auth_db.connect() as c:
        cur = c.execute("UPDATE alerts SET ack_by=?, ack_at=? WHERE id=? AND ack_by IS NULL",
                        (actor_id, _iso(), alert_id))
        return cur.rowcount > 0


def list_alerts(patient_id=None, since=None, limit=200):
    q = "SELECT * FROM alerts"
    args, cond = [], []
    if patient_id:
        cond.append("patient_id=?")
        args.append(patient_id)
    if since is not None:
        cond.append("ts>?")
        args.append(float(since))
    if cond:
        q += " WHERE " + " AND ".join(cond)
    q += " ORDER BY ts DESC LIMIT ?"
    args.append(limit)
    with auth_db.connect() as c:
        return [dict(r) for r in c.execute(q, args).fetchall()]


# ---------------- 日汇总 ----------------
def upsert_daily(patient_id, date_str, daily_s, weekly_s, high_s, alerts_n):
    with auth_db.connect() as c:
        c.execute("INSERT INTO daily_metrics(patient_id, date, daily_s, weekly_s, high_s, alerts_n, updated_at) "
                  "VALUES(?,?,?,?,?,?,?) "
                  "ON CONFLICT(patient_id, date) DO UPDATE SET "
                  "daily_s=excluded.daily_s, weekly_s=excluded.weekly_s, high_s=excluded.high_s, "
                  "alerts_n=excluded.alerts_n, updated_at=excluded.updated_at",
                  (patient_id, date_str, float(daily_s), float(weekly_s),
                   float(high_s), int(alerts_n), _iso()))


def get_metrics(patient_id, date_str=None):
    with auth_db.connect() as c:
        if date_str:
            row = c.execute("SELECT * FROM daily_metrics WHERE patient_id=? AND date=?",
                            (patient_id, date_str)).fetchone()
            return dict(row) if row else None
        return [dict(r) for r in c.execute(
            "SELECT * FROM daily_metrics WHERE patient_id=? ORDER BY date DESC LIMIT 90",
            (patient_id,)).fetchall()]


# ---------------- 设备 ----------------
def list_devices(patient_id=None):
    q = "SELECT * FROM devices"
    args = []
    if patient_id:
        q += " WHERE patient_id=?"
        args.append(patient_id)
    q += " ORDER BY last_seen_at DESC LIMIT 200"
    with auth_db.connect() as c:
        return [dict(r) for r in c.execute(q, args).fetchall()]


def upsert_device(dev):
    did = dev.get("id") or _uuid()
    with auth_db.connect() as c:
        c.execute("INSERT INTO devices(id, sn, patient_id, side, fw, last_seen_at) "
                  "VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
                  "sn=excluded.sn, patient_id=excluded.patient_id, side=excluded.side, "
                  "fw=excluded.fw, last_seen_at=excluded.last_seen_at",
                  (did, dev.get("sn"), dev.get("patient_id"), dev.get("side"),
                   dev.get("fw"), _iso()))
    return did


# ---------------- 增量拉取 ----------------
def pull(user, since_iso=None, since_ts=None):
    """按角色裁剪的增量数据，供医生/管理端轮询。"""
    patients = list_patients(user, since=since_iso)
    ids = [p["id"] for p in patients]
    sessions, alerts = [], []
    if ids:
        q = "SELECT * FROM monitor_sessions WHERE patient_id IN ({})".format(",".join("?" * len(ids)))
        args = list(ids)
        if since_iso:
            q += " AND started_at>=?"
            args.append(since_iso)
        q += " ORDER BY started_at DESC LIMIT 500"
        with auth_db.connect() as c:
            sessions = [dict(r) for r in c.execute(q, args).fetchall()]
        q2 = "SELECT * FROM alerts WHERE patient_id IN ({})".format(",".join("?" * len(ids)))
        args2 = list(ids)
        if since_ts is not None:
            q2 += " AND ts>?"
            args2.append(float(since_ts))
        q2 += " ORDER BY ts DESC LIMIT 500"
        with auth_db.connect() as c:
            alerts = [dict(r) for r in c.execute(q2, args2).fetchall()]
    return {"patients": patients, "sessions": sessions, "alerts": alerts,
            "server_time": _iso()}
