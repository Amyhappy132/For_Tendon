# -*- coding: utf-8 -*-
"""
局域网模式：设备发现（UDP 广播）、配对码、在线心跳。

用途：同一 Wi-Fi / 交换机下的多台设备（PC、手机、医生端、管理端）无需配置服务器地址，
      自动发现主机并发起连接；首次连接用配对码授权，之后走账号登录。
协议：UDP 8767 广播 JSON；纯标准库，无第三方依赖。
"""

import json
import secrets
import socket
import threading
import time

BEACON_PORT = 8767
APP_ID = "wristguard"
PRESENCE_TTL = 30.0          # 30 秒无心跳视为离线


def get_lan_ip():
    """取本机在局域网中的地址（不实际发包）。"""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(0.4)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:                                      # noqa: BLE001
        return "127.0.0.1"


def make_pair_code(n=6):
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"   # 去掉易混字符
    return "".join(secrets.choice(alphabet) for _ in range(n))


class Beacon(threading.Thread):
    """定时向局域网广播本服务的存在。"""

    def __init__(self, port, name, pair_required, auto_fn=None):
        super().__init__(daemon=True)
        self.port = port
        self.srv_name = name
        self.pair_required = pair_required
        # auto_fn：动态读取「允许自动配对」开关（管理员可在运行期切换）
        self.auto_fn = auto_fn or (lambda: False)
        self._stop = threading.Event()

    def _payload(self):
        try:
            auto = bool(self.auto_fn())
        except Exception:                                  # noqa: BLE001
            auto = False
        return json.dumps({
            "app": APP_ID, "name": self.srv_name, "ip": get_lan_ip(),
            "port": self.port, "pair": bool(self.pair_required),
            "auto": auto,
            "ts": int(time.time()), "ver": 1,
        }, ensure_ascii=False).encode("utf-8")

    def run(self):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        while not self._stop.is_set():
            data = self._payload()
            for addr in ("255.255.255.255", "127.0.0.1"):
                try:
                    s.sendto(data, (addr, BEACON_PORT))
                except Exception:                          # noqa: BLE001
                    pass
            self._stop.wait(2.0)
        s.close()

    def stop(self):
        self._stop.set()


def discover(timeout=3.0, port=BEACON_PORT):
    """监听广播，返回发现的服务器列表（按 ip:port 去重）。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        s.bind(("", port))
    except OSError:
        s.close()
        return []
    s.settimeout(0.5)
    found = {}
    end = time.time() + float(timeout)
    while time.time() < end:
        try:
            data, _addr = s.recvfrom(2048)
        except socket.timeout:
            continue
        except OSError:
            break
        try:
            j = json.loads(data.decode("utf-8"))
        except Exception:                                  # noqa: BLE001
            continue
        if j.get("app") != APP_ID:
            continue
        found["{}:{}".format(j.get("ip"), j.get("port"))] = j
    s.close()
    return list(found.values())


class LanState:
    """服务端持有的局域网状态：配对码校验、在线设备表。"""

    def __init__(self, name, port, pair_code=None):
        self.name = name
        self.port = port
        self.pair_code = pair_code or None
        # 管理员开关：允许 App 免配对码自动接入（默认关闭，持久化在 app_settings）
        self.auto_pair = False
        self.presence = {}                                  # device_id -> dict
        self._lock = threading.Lock()
        self._fails = {}                                    # ip -> [count, window_start]

    @property
    def pair_required(self):
        return bool(self.pair_code)

    def check_pair(self, code, ip=None):
        """校验配对码，带简单限流（每分钟最多 10 次失败）。"""
        if not self.pair_code:
            return True
        if not code:
            return False
        now = time.time()
        with self._lock:
            rec = self._fails.get(ip or "-")
            if rec and now - rec[1] > 60:
                self._fails[ip or "-"] = [0, now]
                rec = self._fails[ip or "-"]
            if rec and rec[0] >= 10:
                return False
        ok = secrets.compare_digest(str(code).strip().upper(),
                                    str(self.pair_code).strip().upper())
        with self._lock:
            rec = self._fails.setdefault(ip or "-", [0, now])
            if not ok:
                rec[0] += 1
            else:
                rec[0] = 0
        return ok

    def heartbeat(self, device_id, name, role, ip):
        with self._lock:
            self.presence[device_id] = {
                "device_id": device_id, "name": name, "role": role,
                "ip": ip, "last_seen": time.time()}

    def devices(self):
        now = time.time()
        with self._lock:
            return [{**v, "online": (now - v["last_seen"]) <= PRESENCE_TTL,
                     "age_s": round(now - v["last_seen"], 1)}
                    for v in self.presence.values()]
