# -*- coding: utf-8 -*-
"""DeepSeek API Key 的服务端存储、检测与调用代理。

设计要点（对应「API Key 安全管理」要求）：
  - 密钥不入代码、不入日志：明文只在服务端内存中短暂存在，落库一律是密文；
  - 静态加密：AES 不可用（本工程零第三方依赖），改用「HMAC-SHA256 计数器模式
    生成密钥流 + Encrypt-then-MAC 校验」的对称加密，主密钥放在数据库同目录的
    .wg_master.key（0600 权限），与数据库文件分开存放；
  - 所有管理接口的权限校验在服务端做（只认 users.role == 'admin'）；
  - 对外只返回掩码（如 sk-ab********wxyz），完整 Key 永不下发普通用户；
  - 普通用户的 AI 调用走服务端代理 /api/ai/chat，服务端用库里的 Key 去请求
    DeepSeek，Key 不经过客户端；
  - 审计日志只记录掩码与结果，不记录完整 Key。
"""

import base64
import hashlib
import hmac
import json
import os
import socket
import time
import urllib.error
import urllib.request

import auth_db

# DeepSeek 官方接口
API_BASE = "https://api.deepseek.com"
MODELS_PATH = "/models"           # 轻量、不消耗 token，用来鉴别 Key 有效性
BALANCE_PATH = "/user/balance"    # 用来识别「余额不足 / 额度受限」
CHAT_PATH = "/chat/completions"
MODEL = "deepseek-chat"

TIMEOUT = 10

# 检测结果状态 → 中文说明（前端直接展示 label）
STATUS_LABEL = {
    "valid": "API Key 有效，连接成功",
    "invalid_key": "API Key 无效或认证失败",
    "insufficient_balance": "余额不足或账户额度受限",
    "rate_limited": "API 请求频率受限",
    "network_error": "网络连接失败",
    "service_error": "API 服务异常",
    "timeout": "请求超时",
    "no_key": "尚未配置 API Key",
}

SETTINGS_DDL = """
CREATE TABLE IF NOT EXISTS app_settings (
    key        TEXT PRIMARY KEY,
    value      TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    updated_by INTEGER
);
"""

KEY_CIPHER = "deepseek_api_key"          # 密文
KEY_META = "deepseek_api_key_meta"       # {updated_at, updated_by, updated_by_name}
KEY_TEST = "deepseek_last_test"          # {at, status, label, message, by, by_name}

_MASTER_CACHE = {}


# ---------------------------------------------------------------- 初始化

def init_db():
    """建表（幂等），在 data_db.init_db 之后调用。"""
    with auth_db.connect() as c:
        c.executescript(SETTINGS_DDL)
    return auth_db.DB_PATH


# ---------------------------------------------------------------- 加解密

def _master_key():
    """读取/生成主密钥。优先环境变量 WG_MASTER_KEY（base64），否则落到文件。"""
    env = os.environ.get("WG_MASTER_KEY")
    if env:
        return base64.b64decode(env)

    db_dir = os.path.dirname(os.path.abspath(auth_db.DB_PATH or "wristguard.db"))
    path = os.path.join(db_dir, ".wg_master.key")
    if path in _MASTER_CACHE:
        return _MASTER_CACHE[path]
    data = None
    try:
        with open(path, "rb") as f:
            data = f.read()
    except OSError:
        data = None
    if not data or len(data) != 32:
        data = os.urandom(32)
        try:
            with open(path, "wb") as f:
                f.write(data)
            try:
                os.chmod(path, 0o600)
            except OSError:
                pass
        except OSError:
            pass
    _MASTER_CACHE[path] = data
    return data


def _keystream(master, nonce, length):
    """HMAC-SHA256 计数器模式密钥流。"""
    out = bytearray()
    counter = 0
    while len(out) < length:
        block = hmac.new(master, b"ks" + nonce + counter.to_bytes(4, "big"),
                         hashlib.sha256).digest()
        out.extend(block)
        counter += 1
    return bytes(out[:length])


def encrypt_text(plain):
    master = _master_key()
    raw = plain.encode("utf-8")
    nonce = os.urandom(16)
    ks = _keystream(master, nonce, len(raw))
    ct = bytes(a ^ b for a, b in zip(raw, ks))
    tag = hmac.new(master, b"enc" + nonce + ct, hashlib.sha256).digest()
    return base64.b64encode(nonce + tag + ct).decode("ascii")


def decrypt_text(blob):
    try:
        data = base64.b64decode(blob.encode("ascii"))
        if len(data) < 48:
            return None
        nonce, tag, ct = data[:16], data[16:48], data[48:]
        master = _master_key()
        want = hmac.new(master, b"enc" + nonce + ct, hashlib.sha256).digest()
        if not hmac.compare_digest(tag, want):
            return None
        ks = _keystream(master, nonce, len(ct))
        return bytes(a ^ b for a, b in zip(ct, ks)).decode("utf-8")
    except Exception:                                       # noqa: BLE001
        return None


# ---------------------------------------------------------------- 基础读写

def _get_setting(key):
    with auth_db.connect() as c:
        row = c.execute("SELECT value FROM app_settings WHERE key=?", (key,)).fetchone()
        return row["value"] if row else None


def _set_setting(key, value, user_id=None):
    with auth_db.connect() as c:
        c.execute(
            "INSERT INTO app_settings(key, value, updated_at, updated_by) VALUES(?,?,?,?) "
            "ON CONFLICT(key) DO UPDATE SET value=excluded.value, "
            "updated_at=excluded.updated_at, updated_by=excluded.updated_by",
            (key, value, _now_iso(), user_id))


def _del_setting(key):
    with auth_db.connect() as c:
        c.execute("DELETE FROM app_settings WHERE key=?", (key,))


def _now_iso():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def _audit(user, action, detail):
    """写审计日志；detail 只允许出现掩码与结果，禁止放完整 Key。"""
    try:
        with auth_db.connect() as c:
            c.execute("INSERT INTO audit_log(user_id, action, detail, created_at) "
                      "VALUES(?,?,?,?)",
                      (user.get("id") if user else None, action, detail, _now_iso()))
    except Exception:                                       # noqa: BLE001
        pass


def mask(key):
    """掩码显示：保留前缀 sk- 与末 4 位，中间固定打码。"""
    if not key:
        return ""
    if len(key) <= 10:
        return key[:2] + "****"
    return key[:5] + "********" + key[-4:]


# ---------------------------------------------------------------- 校验与增删改查

def validate_format(key):
    """只做格式预检（真正的有效性必须联网检测，不能只看前缀）。"""
    if not isinstance(key, str):
        return False, "API Key 格式错误"
    k = key.strip()
    if not k:
        return False, "API Key 不能为空"
    if len(k) > 200:
        return False, "API Key 过长"
    if not k.startswith("sk-"):
        return False, "API Key 应以 sk- 开头，请核对是否复制完整"
    body = k[3:]
    if len(body) < 16:
        return False, "API Key 长度不足，请核对是否复制完整"
    if any(not (ch.isalnum() or ch in "-_") for ch in body):
        return False, "API Key 含有非法字符（应为字母、数字、- 或 _）"
    return True, ""


def has_key():
    return bool(_get_setting(KEY_CIPHER))


def get_key():
    """仅服务端内部使用：取明文 Key。"""
    blob = _get_setting(KEY_CIPHER)
    if not blob:
        return None
    return decrypt_text(blob)


def set_key(key, user):
    ok, msg = validate_format(key)
    if not ok:
        return False, msg
    k = key.strip()
    # 先写密文再写元信息；任一步失败都不破坏原有配置
    try:
        _set_setting(KEY_CIPHER, encrypt_text(k), user.get("id") if user else None)
        _set_setting(KEY_META, json.dumps({
            "updated_at": _now_iso(),
            "updated_by": user.get("id") if user else None,
            "updated_by_name": (user or {}).get("username", ""),
        }, ensure_ascii=False))
    except Exception as e:                                  # noqa: BLE001
        return False, "保存失败：{}".format(e)
    _audit(user, "apikey.set", "masked={} result=ok".format(mask(k)))
    return True, ""


def delete_key(user):
    try:
        _del_setting(KEY_CIPHER)
        _del_setting(KEY_META)
    except Exception as e:                                  # noqa: BLE001
        return False, "删除失败：{}".format(e)
    _audit(user, "apikey.delete", "result=ok")
    return True, ""


def _meta():
    raw = _get_setting(KEY_META)
    if not raw:
        return {}
    try:
        return json.loads(raw)
    except Exception:                                       # noqa: BLE001
        return {}


def _last_test():
    raw = _get_setting(KEY_TEST)
    if not raw:
        return None
    try:
        return json.loads(raw)
    except Exception:                                       # noqa: BLE001
        return None


def status():
    """返回给管理端的状态（永远不含完整 Key）。"""
    key = get_key()
    meta = _meta()
    return {
        "configured": bool(key),
        "masked": mask(key) if key else "",
        "updated_at": meta.get("updated_at", ""),
        "updated_by": meta.get("updated_by_name", ""),
        "last_test": _last_test(),
        "model": MODEL,
    }


def record_test(user, status_code, message):
    rec = {
        "at": _now_iso(),
        "status": status_code,
        "label": STATUS_LABEL.get(status_code, status_code),
        "message": message or "",
        "by": (user or {}).get("username", ""),
    }
    _set_setting(KEY_TEST, json.dumps(rec, ensure_ascii=False), (user or {}).get("id"))
    _audit(user, "apikey.test", "result={} msg={}".format(status_code, (message or "")[:120]))
    return rec


# ---------------------------------------------------------------- DeepSeek 调用

def _opener():
    # 绕过系统代理：主机与 DeepSeek 直连，避免本地代理把请求带回错误页
    return urllib.request.build_opener(urllib.request.ProxyHandler({}))


def _request(method, path, key, payload=None):
    """返回 (http_code, json_obj, err_kind)；err_kind 为 timeout/network_error/None。"""
    url = API_BASE + path
    data = None
    headers = {
        "Authorization": "Bearer " + key,
        "Accept": "application/json",
        "User-Agent": "WristGuard/1.0",
    }
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with _opener().open(req, timeout=TIMEOUT) as r:
            raw = r.read().decode("utf-8", "replace")
            try:
                js = json.loads(raw)
            except Exception:                               # noqa: BLE001
                js = None
            return r.status, js, None
    except socket.timeout:
        return 0, None, "timeout"
    except urllib.error.HTTPError as e:
        raw = ""
        try:
            raw = e.read().decode("utf-8", "replace")
        except Exception:                                   # noqa: BLE001
            pass
        try:
            js = json.loads(raw) if raw else None
        except Exception:                                   # noqa: BLE001
            js = None
        return e.code, js, None
    except Exception:                                       # noqa: BLE001
        return 0, None, "network_error"


def _classify(http_code, err_kind):
    """把 HTTP 结果归一到统一状态码。"""
    if err_kind:
        return err_kind
    if http_code == 200:
        return "valid"
    if http_code in (401, 403):
        return "invalid_key"
    if http_code == 402:
        return "insufficient_balance"
    if http_code == 429:
        return "rate_limited"
    if http_code >= 500:
        return "service_error"
    if http_code == 0:
        return "network_error"
    return "service_error"


def _error_message(js, default=""):
    if isinstance(js, dict):
        err = js.get("error")
        if isinstance(err, dict):
            return err.get("message") or default
        if isinstance(err, str):
            return err
        if js.get("message"):
            return js["message"]
    return default


def test_key(key):
    """用 DeepSeek 官方接口做一次轻量有效性检测，返回 (status, message)。

    第一步：GET /models —— 鉴权通过即视为 Key 有效（不消耗 token）；
    第二步：GET /user/balance —— 抓「余额为 0 / 账户不可用」的情况。
    """
    if not key:
        return "no_key", STATUS_LABEL["no_key"]
    if not str(key).startswith("sk-"):
        return "invalid_key", "格式不正确：应以 sk- 开头"

    code, js, err = _request("GET", MODELS_PATH, key)
    st = _classify(code, err)
    if st != "valid":
        msg = _error_message(js, "")
        if st == "invalid_key" and not msg:
            msg = "服务端返回 401，认证未通过"
        elif st == "insufficient_balance" and not msg:
            msg = "服务端返回 402，余额不足"
        elif st == "rate_limited" and not msg:
            msg = "服务端返回 429，请求过于频繁"
        elif st == "service_error" and not msg:
            msg = "服务端返回 {}，接口暂不可用".format(code or "5xx")
        return st, msg

    # 鉴权通过，再看余额（该接口失败不影响「有效」结论）
    bcode, bjs, berr = _request("GET", BALANCE_PATH, key)
    if bcode == 200 and isinstance(bjs, dict):
        try:
            if bjs.get("is_available") is False:
                return "insufficient_balance", "账户余额不足或额度受限"
            infos = bjs.get("balance_infos") or []
            total = 0.0
            for it in infos:
                total += float(it.get("total_balance") or 0)
            if infos and total <= 0:
                return "insufficient_balance", "账户余额为 0，请充值后再使用"
        except Exception:                                   # noqa: BLE001
            pass
    elif bcode == 402:
        return "insufficient_balance", "账户余额不足或额度受限"
    return "valid", "鉴权通过（GET /models 200）"


def chat(messages, temperature=0.7, max_tokens=1024):
    """普通用户 AI 咨询的服务端代理：用库里的 Key 调 DeepSeek。

    返回 (ok, content_or_error_status, message)。
    """
    key = get_key()
    if not key:
        return False, "no_key", "管理员尚未配置 API Key"
    payload = {
        "model": MODEL,
        "messages": messages,
        "stream": False,
        "temperature": temperature,
        "max_tokens": max_tokens,
    }
    code, js, err = _request("POST", CHAT_PATH, key, payload)
    if code == 200 and isinstance(js, dict):
        try:
            content = js["choices"][0]["message"]["content"]
            return True, "ok", content
        except Exception:                                   # noqa: BLE001
            return False, "service_error", "响应格式异常"
    st = _classify(code, err)
    msg = _error_message(js, STATUS_LABEL.get(st, "调用失败"))
    return False, st, msg
