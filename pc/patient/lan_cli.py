# -*- coding: utf-8 -*-
"""
局域网互操作命令行工具 / 自动化验证。

用法：
  python lan_cli.py discover [--timeout 3]
  python lan_cli.py selftest --server http://192.168.1.10:8765 --code ABC123
  python lan_cli.py login  --server URL --user U --pass P [--code C]
  python lan_cli.py push   --server URL --file records.json
  python lan_cli.py pull   --server URL --patient-id PID
  python lan_cli.py flush  --server URL
  python lan_cli.py heartbeat --server URL

离线时 push 会写入本地 outbox（~/.wristguard_outbox.json），恢复后 flush 补传。
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request

import lan_service

CONF = os.path.expanduser("~/.wristguard_lan.json")
OUTBOX = os.path.expanduser("~/.wristguard_outbox.json")

# 局域网请求必须绕过系统代理，否则断网会被代理吞掉或直接连不上内网地址
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class Client:
    def __init__(self, base, code=None):
        self.base = base.rstrip("/")
        self.code = code
        self.cookie = None
        try:
            with open(CONF, encoding="utf-8") as f:
                c = json.load(f)
            if c.get("server") == self.base:
                self.cookie = c.get("cookie")
                if not self.code:
                    self.code = c.get("code")
        except Exception:                                      # noqa: BLE001
            pass

    def _save(self):
        try:
            with open(CONF, "w", encoding="utf-8") as f:
                json.dump({"server": self.base, "code": self.code,
                           "cookie": self.cookie}, f)
        except OSError:
            pass

    def req(self, method, path, body=None, timeout=6):
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {"Content-Type": "application/json"}
        if self.code:
            headers["X-Pair-Code"] = self.code
        if self.cookie:
            headers["Cookie"] = self.cookie
        r = urllib.request.Request(self.base + path, data=data, headers=headers,
                                   method=method)
        try:
            with OPENER.open(r, timeout=timeout) as resp:
                sc = resp.headers.get("Set-Cookie")
                if sc and "wg_session=" in sc:
                    self.cookie = sc.split(";")[0]
                    self._save()
                raw = resp.read().decode("utf-8")
                return resp.status, (json.loads(raw) if raw else {})
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", "ignore")
            try:
                return e.code, json.loads(raw)
            except Exception:
                return e.code, {"error": raw[:200]}
        except Exception as e:                                  # noqa: BLE001
            raise ConnectionError(str(e))


def load_outbox():
    try:
        with open(OUTBOX, encoding="utf-8") as f:
            return json.load(f)
    except Exception:                                          # noqa: BLE001
        return []


def save_outbox(items):
    try:
        with open(OUTBOX, "w", encoding="utf-8") as f:
            json.dump(items, f)
    except OSError:
        pass


def cmd_discover(args):
    servers = lan_service.discover(args.timeout)
    if not servers:
        print("未发现可用主机（确认主机已用 --lan 启动、处于同一网段）")
        return 1
    for s in servers:
        print("{}  {}  http://{}:{}  配对={}".format(
            s.get("name"), "在线", s.get("ip"), s.get("port"), s.get("pair")))
    return 0


def cmd_pair(args):
    c = Client(args.server, args.code)
    st, j = c.req("POST", "/api/lan/pair", {"code": args.code})
    print(st, j)
    return 0 if j.get("ok") else 1


def cmd_login(args):
    c = Client(args.server, args.code)
    st, j = c.req("POST", "/api/auth/login",
                  {"username": args.user, "password": args.pass_})
    print(st, j)
    return 0 if j.get("ok") else 1


def ensure_session(c):
    st, me = c.req("GET", "/api/patients/me")
    if st != 200 or not me.get("ok"):
        return None, None, me
    pid = me["patient"]["id"]
    st, s = c.req("POST", "/api/sessions", {"source": "lan-cli"})
    if not s.get("ok"):
        return pid, None, s
    return pid, s.get("session_id"), s


def cmd_push(args):
    c = Client(args.server, args.code)
    with open(args.file, encoding="utf-8") as f:
        records = json.load(f)
    try:
        pid, sid, meta = ensure_session(c)
        if not sid:
            print("无法建立会话：", meta)
            return 1
        st, j = c.req("POST", "/api/records:batch",
                      {"session_id": sid, "records": records})
        if st == 200 and j.get("ok"):
            print("已上报 {} 条（新增 {}）".format(len(records), j.get("inserted")))
            return 0
        print("上报失败：", st, j)
        return 1
    except ConnectionError as e:
        items = load_outbox()
        items.append({"records": records, "source": "lan-cli"})
        save_outbox(items)
        print("主机不可达（{}），已写入离线队列，共 {} 批".format(e, len(items)))
        return 2


def cmd_flush(args):
    c = Client(args.server, args.code)
    items = load_outbox()
    if not items:
        print("离线队列为空")
        return 0
    rest = []
    for it in items:
        try:
            sid = it.get("session_id")
            if not sid:
                _pid, sid, _meta = ensure_session(c)
            if not sid:
                rest.append(it)
                continue
            st, j = c.req("POST", "/api/records:batch",
                          {"session_id": sid, "records": it.get("records") or []})
            if st != 200 or not j.get("ok"):
                rest.append(it)
        except ConnectionError:
            rest.append(it)
    save_outbox(rest)
    print("补传完成，剩余 {} 批".format(len(rest)))
    return 0 if not rest else 2


def cmd_pull(args):
    c = Client(args.server, args.code)
    st, j = c.req("GET", "/api/patients/{}/records".format(args.patient_id))
    print(st, "records:", len(j.get("records") or []))
    return 0 if st == 200 else 1


def cmd_heartbeat(args):
    c = Client(args.server, args.code)
    st, j = c.req("POST", "/api/lan/heartbeat",
                  {"device_id": args.device, "name": args.name})
    print(st, j)
    return 0 if j.get("ok") else 1


def cmd_selftest(args):
    print("=" * 56)
    print(" 局域网互通自检")
    print("=" * 56)
    base = args.server
    if not base:
        servers = lan_service.discover(3.0)
        if not servers:
            print("[失败] 未发现主机")
            return 1
        base = "http://{}:{}".format(servers[0]["ip"], servers[0]["port"])
        print("[通过] 发现主机", base)
    c = Client(base, args.code)
    st, info = c.req("GET", "/api/lan/info")
    print("[{}] /api/lan/info {}".format("通过" if st == 200 else "失败", info))
    if st != 200:
        return 1

    if info.get("pair_required"):
        if not args.code:
            print("[失败] 主机要求配对码，请用 --code 指定")
            return 1
        st, j = c.req("POST", "/api/lan/pair", {"code": "WRONG0"})
        print("[{}] 错误配对码被拒绝".format("通过" if st == 401 else "失败"))
        st, j = c.req("POST", "/api/lan/pair", {"code": args.code})
        print("[{}] 正确配对码通过".format("通过" if j.get("ok") else "失败"))
        if not j.get("ok"):
            return 1
    else:
        print("[跳过] 主机未启用配对码（仅本机模式）")

    uname = "lan_" + str(int(time.time()))[-6:]
    st, j = c.req("POST", "/api/auth/register",
                  {"username": uname, "password": "abc12345"})
    if not j.get("ok"):
        st, j = c.req("POST", "/api/auth/login",
                      {"username": uname, "password": "abc12345"})
    print("[{}] 账号就绪 {}".format("通过" if j.get("ok") else "失败", uname))
    if not j.get("ok"):
        print("   ", j)
        return 1

    st, me = c.req("GET", "/api/auth/me")
    print("[{}] 会话有效".format("通过" if me.get("authenticated") else "失败"))

    # 新库的首个账号是管理员；患者侧操作需要患者账号
    role = (me.get("user") or {}).get("role")
    if role != "patient":
        uname2 = uname + "p"
        st, j2 = c.req("POST", "/api/auth/register",
                       {"username": uname2, "password": "abc12345"})
        if not j2.get("ok"):
            st, j2 = c.req("POST", "/api/auth/login",
                           {"username": uname2, "password": "abc12345"})
        print("[{}] 切换患者账号 {}（原角色 {}）".format(
            "通过" if j2.get("ok") else "失败", uname2, role))
        if not j2.get("ok"):
            print("   ", j2)
            return 1

    st, pm = c.req("GET", "/api/patients/me")
    pid = pm.get("patient", {}).get("id")
    print("[{}] 患者档案 {}".format("通过" if pid else "失败", pid))
    if not pid:
        return 1

    st, s = c.req("POST", "/api/sessions", {"source": "selftest"})
    sid = s.get("session_id")
    print("[{}] 建立会话 {}".format("通过" if sid else "失败", sid))
    if not sid:
        return 1

    recs = [{"id": "t1", "ts": 1.0, "hand": "R", "angle": 12.0, "risk": "LOW", "source": "camera"},
            {"id": "t2", "ts": 2.0, "hand": "R", "angle": 35.0, "risk": "HIGH", "source": "camera"},
            {"id": "t1", "ts": 1.0, "hand": "R", "angle": 12.0, "risk": "LOW", "source": "camera"}]
    st, j = c.req("POST", "/api/records:batch", {"session_id": sid, "records": recs})
    print("[{}] 批量上报，新增 {}（3 条含 1 条重复）".format(
        "通过" if j.get("ok") and j.get("inserted") == 2 else "失败", j.get("inserted")))

    st, j = c.req("GET", "/api/patients/{}/records".format(pid))
    n = len(j.get("records") or [])
    print("[{}] 拉回样本 {} 条".format("通过" if n >= 2 else "失败", n))

    st, j = c.req("POST", "/api/lan/heartbeat",
                  {"device_id": "selftest-dev", "name": "lan-cli"})
    print("[{}] 心跳上报".format("通过" if j.get("ok") else "失败"))

    ok = n >= 2 and j.get("ok")
    print("=" * 56)
    print("结论：" + ("全部通过" if ok else "存在失败项"))
    print("=" * 56)
    return 0 if ok else 1


def main():
    ap = argparse.ArgumentParser(description="WristGuard 局域网工具")
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("discover"); p.add_argument("--timeout", type=float, default=3.0)
    p.set_defaults(fn=cmd_discover)

    p = sub.add_parser("pair"); p.add_argument("--server", required=True)
    p.add_argument("--code", required=True); p.set_defaults(fn=cmd_pair)

    p = sub.add_parser("login"); p.add_argument("--server", required=True)
    p.add_argument("--user", required=True); p.add_argument("--pass", dest="pass_", required=True)
    p.add_argument("--code", default=None); p.set_defaults(fn=cmd_login)

    p = sub.add_parser("push"); p.add_argument("--server", required=True)
    p.add_argument("--file", required=True); p.add_argument("--code", default=None)
    p.set_defaults(fn=cmd_push)

    p = sub.add_parser("pull"); p.add_argument("--server", required=True)
    p.add_argument("--patient-id", required=True); p.add_argument("--code", default=None)
    p.set_defaults(fn=cmd_pull)

    p = sub.add_parser("flush"); p.add_argument("--server", required=True)
    p.add_argument("--code", default=None); p.set_defaults(fn=cmd_flush)

    p = sub.add_parser("heartbeat"); p.add_argument("--server", required=True)
    p.add_argument("--device", default="cli"); p.add_argument("--name", default="lan-cli")
    p.add_argument("--code", default=None); p.set_defaults(fn=cmd_heartbeat)

    p = sub.add_parser("selftest"); p.add_argument("--server", default=None)
    p.add_argument("--code", default=None); p.set_defaults(fn=cmd_selftest)

    a = ap.parse_args()
    sys.exit(a.fn(a))


if __name__ == "__main__":
    main()
