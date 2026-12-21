# -*- coding: utf-8 -*-
"""
WristGuard 账户 / 凭据 / 会话（SQLite + Python 标准库安全实现）。

设计要点：
  - 存储：sqlite3（标准库，零依赖，与现有「本地运行、零框架」一致），WAL 模式。
  - 口令：hashlib.scrypt（内存硬），每用户独立随机盐；参数随记录保存，便于升级。
  - 会话：服务端不透明令牌（secrets.token_urlsafe），库里只存其 SHA-256；
          Cookie 为 HttpOnly + SameSite=Strict，滑动空闲过期 + 绝对过期。
  - 防护：登录失败计数与临时锁定，避免暴力破解；错误信息不区分「用户不存在/密码错」。

所有时间以 UTC ISO8601 字符串存储（YYYY-MM-DDTHH:MM:SSZ）。
"""

import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
from datetime import datetime, timedelta, timezone

DB_PATH = None            # 由 init_db() 设置
SCHEMA_VERSION = 2

# scrypt 参数（n=2^14, r=8, p=1 → 约 16MB 内存，单次数十毫秒）
SCRYPT_N, SCRYPT_R, SCRYPT_P, DKLEN = 1 << 14, 8, 1, 32
SCRYPT_MAXMEM = 64 * 1024 * 1024

SESSION_IDLE_SECONDS = 12 * 3600       # 空闲 12 小时过期（滑动续期）
SESSION_ABS_SECONDS = 7 * 24 * 3600    # 绝对 7 天过期
LOCK_WINDOW_SECONDS = 15 * 60          # 统计窗口 15 分钟
LOCK_MAX_FAILS = 5                     # 窗口内失败 5 次即锁定

PW_MIN, PW_MAX = 8, 128
USERNAME_RE = re.compile(r"^[A-Za-z0-9_\u4e00-\u9fa5][A-Za-z0-9_\-\.\u4e00-\u9fa5]{1,31}$")

SCHEMA = """
CREATE TABLE IF NOT EXISTS schema_meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS users (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    username       TEXT NOT NULL,
    username_lower TEXT NOT NULL UNIQUE,
    display_name   TEXT,
    status         TEXT NOT NULL DEFAULT 'active'
                   CHECK (status IN ('active', 'disabled')),
    role           TEXT NOT NULL DEFAULT 'patient'
                   CHECK (role IN ('patient', 'doctor', 'admin')),
    created_at     TEXT NOT NULL,
    updated_at     TEXT NOT NULL,
    last_login_at  TEXT
);

CREATE TABLE IF NOT EXISTS credentials (
    user_id    INTEGER PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    algo       TEXT NOT NULL,
    params     TEXT NOT NULL,
    salt       BLOB NOT NULL,
    hash       BLOB NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS sessions (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id         INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    token_hash      TEXT NOT NULL UNIQUE,
    created_at      TEXT NOT NULL,
    last_seen_at    TEXT NOT NULL,
    expires_at      TEXT NOT NULL,
    idle_expires_at TEXT NOT NULL,
    ua              TEXT,
    ip              TEXT
);
CREATE INDEX IF NOT EXISTS idx_sessions_user ON sessions(user_id);
CREATE INDEX IF NOT EXISTS idx_sessions_exp  ON sessions(expires_at);

CREATE TABLE IF NOT EXISTS login_attempts (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    username_lower TEXT,
    ip             TEXT,
    ok             INTEGER NOT NULL,
    reason         TEXT,
    created_at     TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_attempts ON login_attempts(username_lower, created_at);

CREATE TABLE IF NOT EXISTS audit_log (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id    INTEGER,
    action     TEXT NOT NULL,
    detail     TEXT,
    created_at TEXT NOT NULL
);
"""


class AuthError(Exception):
    """业务层认证错误，携带稳定错误码与可展示信息。"""

    def __init__(self, code, msg):
        super().__init__(msg)
        self.code = code
        self.msg = msg


def _utcnow():
    return datetime.now(timezone.utc)


def _iso(dt):
    return dt.strftime("%Y-%m-%dT%H:%M:%SZ")


def _parse(s):
    return datetime.strptime(s, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)


def connect():
    if not DB_PATH:
        raise RuntimeError("auth_db 未初始化：请先调用 init_db(path)")
    conn = sqlite3.connect(DB_PATH, timeout=10)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys=ON")
    return conn


def init_db(path):
    """创建数据库与表结构（幂等）。返回数据库绝对路径。"""
    global DB_PATH
    DB_PATH = os.path.abspath(path)
    os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
    with connect() as c:
        c.execute("PRAGMA journal_mode=WAL")
        c.executescript(SCHEMA)
        # 迁移：旧库补 role 列
        cols = [r["name"] for r in c.execute("PRAGMA table_info(users)")]
        if "role" not in cols:
            c.execute("ALTER TABLE users ADD COLUMN role TEXT NOT NULL DEFAULT 'patient'")
        c.execute("INSERT INTO schema_meta(key, value) VALUES('schema_version', ?) "
                  "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                  (str(SCHEMA_VERSION),))
    return DB_PATH


# ---------------- 校验 ----------------
def validate_username(username):
    username = (username or "").strip()
    if not USERNAME_RE.match(username):
        return False, "用户名需 2~32 位，可用中英文、数字、下划线、点或连字符"
    return True, ""


def validate_password(password):
    if not isinstance(password, str) or not (PW_MIN <= len(password) <= PW_MAX):
        return False, "密码长度需为 {}~{} 位".format(PW_MIN, PW_MAX)
    if not re.search(r"[A-Za-z]", password) or not re.search(r"\d", password):
        return False, "密码需同时包含字母和数字"
    return True, ""


# ---------------- 口令散列 ----------------
def _hash_password(password, salt=None, params=None):
    if salt is None:
        salt = secrets.token_bytes(16)
    if params is None:
        params = {"n": SCRYPT_N, "r": SCRYPT_R, "p": SCRYPT_P, "dklen": DKLEN}
    dk = hashlib.scrypt(password.encode("utf-8"), salt=salt,
                        n=int(params["n"]), r=int(params["r"]), p=int(params["p"]),
                        dklen=int(params["dklen"]), maxmem=SCRYPT_MAXMEM)
    return salt, dk, params


def _sha256_hex(token):
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


# ---------------- 用户 ----------------
def count_users():
    with connect() as c:
        return c.execute("SELECT COUNT(*) AS n FROM users").fetchone()["n"]


def get_user(user_id):
    with connect() as c:
        row = c.execute("SELECT id, username, display_name, status, role, created_at, last_login_at "
                        "FROM users WHERE id=?", (user_id,)).fetchone()
        return dict(row) if row else None


def list_users(limit=200):
    with connect() as c:
        rows = c.execute("SELECT id, username, display_name, status, role, created_at, last_login_at "
                         "FROM users ORDER BY id LIMIT ?", (limit,)).fetchall()
        return [dict(r) for r in rows]


def set_role(user_id, role):
    if role not in ("patient", "doctor", "admin"):
        raise AuthError("invalid_role", "角色无效")
    with connect() as c:
        cur = c.execute("UPDATE users SET role=?, updated_at=? WHERE id=?",
                        (role, _iso(_utcnow()), user_id))
        return cur.rowcount > 0


def register(username, password, display_name=None, role="patient"):
    """注册新用户；成功返回用户字典，失败抛 AuthError。"""
    username = (username or "").strip()
    ok, msg = validate_username(username)
    if not ok:
        raise AuthError("invalid_username", msg)
    ok, msg = validate_password(password)
    if not ok:
        raise AuthError("weak_password", msg)
    if role not in ("patient", "doctor", "admin"):
        raise AuthError("invalid_role", "角色无效")

    now = _iso(_utcnow())
    uname_lower = username.lower()
    salt, dk, params = _hash_password(password)

    with connect() as c:
        try:
            cur = c.execute(
                "INSERT INTO users(username, username_lower, display_name, status, role, created_at, updated_at) "
                "VALUES(?, ?, ?, 'active', ?, ?, ?)",
                (username, uname_lower, (display_name or "").strip() or username, role, now, now))
        except sqlite3.IntegrityError:
            raise AuthError("username_taken", "该用户名已被注册")
        uid = cur.lastrowid
        c.execute(
            "INSERT INTO credentials(user_id, algo, params, salt, hash, updated_at) "
            "VALUES(?, 'scrypt', ?, ?, ?, ?)",
            (uid, json.dumps(params), salt, dk, now))
        _audit(c, uid, "register", role)
    return {"id": uid, "username": username, "role": role}


def _is_locked(username_lower):
    since = _iso(_utcnow() - timedelta(seconds=LOCK_WINDOW_SECONDS))
    with connect() as c:
        row = c.execute(
            "SELECT COUNT(*) AS n FROM login_attempts "
            "WHERE username_lower=? AND ok=0 AND created_at>=?",
            (username_lower, since)).fetchone()
        return row["n"] >= LOCK_MAX_FAILS


def _record_attempt(username_lower, ok, reason, ip=None):
    with connect() as c:
        c.execute(
            "INSERT INTO login_attempts(username_lower, ip, ok, reason, created_at) "
            "VALUES(?, ?, ?, ?, ?)",
            (username_lower, ip, 1 if ok else 0, reason, _iso(_utcnow())))


def authenticate(username, password, ip=None):
    """校验账号口令；成功返回用户字典，失败抛 AuthError。"""
    username = (username or "").strip()
    uname_lower = username.lower()
    if not username or not password:
        raise AuthError("missing_fields", "请输入用户名和密码")
    if _is_locked(uname_lower):
        raise AuthError("locked", "尝试次数过多，请 15 分钟后再试")

    with connect() as c:
        row = c.execute(
            "SELECT u.id, u.username, u.status, u.role, cr.params, cr.salt, cr.hash "
            "FROM users u JOIN credentials cr ON cr.user_id = u.id "
            "WHERE u.username_lower = ?", (uname_lower,)).fetchone()

    ok = False
    if row and row["status"] == "active":
        try:
            params = json.loads(row["params"])
            _, dk, _ = _hash_password(password, salt=row["salt"], params=params)
            ok = hmac.compare_digest(dk, row["hash"])
        except Exception:                                   # noqa: BLE001
            ok = False
    else:
        # 用户不存在也做一次散列，降低时序侧信道泄露
        _hash_password(password, salt=b"\x00" * 16)

    if not ok:
        _record_attempt(uname_lower, False, "bad_credentials", ip)
        raise AuthError("bad_credentials", "用户名或密码错误")

    _record_attempt(uname_lower, True, None, ip)
    now = _iso(_utcnow())
    with connect() as c:
        c.execute("UPDATE users SET last_login_at=?, updated_at=? WHERE id=?", (now, now, row["id"]))
        _audit(c, row["id"], "login", None)
    return {"id": row["id"], "username": row["username"], "role": row["role"]}


# ---------------- 会话 ----------------
def create_session(user_id, ua=None, ip=None):
    token = secrets.token_urlsafe(32)
    th = _sha256_hex(token)
    now = _utcnow()
    with connect() as c:
        c.execute(
            "INSERT INTO sessions(user_id, token_hash, created_at, last_seen_at, "
            "expires_at, idle_expires_at, ua, ip) VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
            (user_id, th, _iso(now), _iso(now),
             _iso(now + timedelta(seconds=SESSION_ABS_SECONDS)),
             _iso(now + timedelta(seconds=SESSION_IDLE_SECONDS)), ua, ip))
        c.execute("DELETE FROM sessions WHERE expires_at < ? OR idle_expires_at < ?",
                  (_iso(now), _iso(now)))
    return token, SESSION_IDLE_SECONDS


def get_session(token):
    """凭令牌取会话；有效则滑动续期并返回用户。"""
    if not token:
        return None
    th = _sha256_hex(token)
    now = _utcnow()
    with connect() as c:
        row = c.execute(
            "SELECT s.id, s.user_id, s.expires_at, s.idle_expires_at, u.username, u.status, u.role "
            "FROM sessions s JOIN users u ON u.id = s.user_id "
            "WHERE s.token_hash = ?", (th,)).fetchone()
        if not row or row["status"] != "active":
            return None
        if _parse(row["expires_at"]) <= now or _parse(row["idle_expires_at"]) <= now:
            c.execute("DELETE FROM sessions WHERE id=?", (row["id"],))
            return None
        c.execute("UPDATE sessions SET last_seen_at=?, idle_expires_at=? WHERE id=?",
                  (_iso(now), _iso(now + timedelta(seconds=SESSION_IDLE_SECONDS)), row["id"]))
        return {"id": row["user_id"], "username": row["username"],
                "role": row["role"], "session_id": row["id"]}


def revoke_session(token):
    if not token:
        return
    with connect() as c:
        c.execute("DELETE FROM sessions WHERE token_hash=?", (_sha256_hex(token),))


def revoke_all_sessions(user_id):
    with connect() as c:
        c.execute("DELETE FROM sessions WHERE user_id=?", (user_id,))


def cleanup_expired():
    now = _iso(_utcnow())
    with connect() as c:
        c.execute("DELETE FROM sessions WHERE expires_at < ? OR idle_expires_at < ?", (now, now))


def _audit(conn, user_id, action, detail):
    try:
        conn.execute("INSERT INTO audit_log(user_id, action, detail, created_at) VALUES(?,?,?,?)",
                     (user_id, action, detail, _iso(_utcnow())))
    except Exception:                                       # noqa: BLE001
        pass


def _cli():
    """运维命令：
        python auth_db.py list   [--db logs/wristguard.db]
        python auth_db.py promote <username> [--role admin]
        python auth_db.py init   [--db ...]
    """
    import argparse
    ap = argparse.ArgumentParser(description="WristGuard 账户运维")
    ap.add_argument("cmd", choices=["init", "list", "promote"])
    ap.add_argument("username", nargs="?")
    ap.add_argument("--role", default="admin", choices=["patient", "doctor", "admin"])
    ap.add_argument("--db", default=os.path.join("logs", "wristguard.db"))
    a = ap.parse_args()
    init_db(a.db)
    if a.cmd == "list":
        for u in list_users():
            print(u["id"], u["username"], u["role"], u["status"])
        return
    if a.cmd == "promote":
        if not a.username:
            print("请提供用户名"); return
        with connect() as c:
            row = c.execute("SELECT id, username FROM users WHERE username_lower=?",
                            (a.username.lower(),)).fetchone()
        if not row:
            print("未找到用户：" + a.username); return
        set_role(row["id"], a.role)
        print("已将 {} 设为 {}".format(row["username"], a.role))
        return
    print("数据库已初始化：" + DB_PATH)


if __name__ == "__main__":
    _cli()
