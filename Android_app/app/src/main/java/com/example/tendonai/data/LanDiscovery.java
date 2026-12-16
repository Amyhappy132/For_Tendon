package com.example.tendonai.data;

import android.content.Context;
import android.net.wifi.WifiManager;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 局域网主机自动发现：监听主机端每 2 秒广播一次的信标（UDP 8767）。
 *
 * 信标格式（lan_service.Beacon._payload）：
 *   {"app":"wristguard","name":..,"ip":..,"port":..,"pair":true,"auto":false,"ts":..,"ver":1}
 *   - pair：主机是否要求配对码
 *   - auto：管理员是否在管理端开启「允许自动配对」（默认关）
 *
 * 只读广播、不发包、不改主机配置；配对动作由 {@link LanConnector} 发起。
 */
public final class LanDiscovery {

    /** 与主机 lan_service.BEACON_PORT 保持一致。 */
    public static final int BEACON_PORT = 8767;

    public static final class Host {
        public String name = "WristGuard";
        public String ip = "";
        public int port = 8770;
        public boolean pairRequired = true;
        public boolean autoPair = false;
        public long ts = 0L;

        public String baseUrl() {
            return "http://" + ip + ":" + port;
        }

        public String key() {
            return ip + ":" + port;
        }
    }

    private LanDiscovery() { }

    /**
     * 在 timeoutMs 内收集广播。返回按 ip:port 去重后的主机列表（同地址取 ts 最新的一条）。
     * 任何网络异常都吞掉并返回已发现的部分，调用方按空列表提示即可。
     */
    public static List<Host> discover(Context ctx, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(800L, timeoutMs);
        Map<String, Host> found = new LinkedHashMap<>();
        DatagramSocket sock = null;
        WifiManager.MulticastLock lock = null;

        // 部分机型默认丢弃 Wi-Fi 广播帧，持一把 MulticastLock 提高收到广播的概率
        try {
            if (ctx != null) {
                WifiManager wm = (WifiManager) ctx.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    lock = wm.createMulticastLock("wg-lan-discover");
                    lock.setReferenceCounted(false);
                    lock.acquire();
                }
            }
        } catch (Exception ignored) { }

        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(BEACON_PORT));
            sock.setSoTimeout(300);
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(pkt);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }
                String raw = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                try {
                    JSONObject j = new JSONObject(raw);
                    if (!"wristguard".equals(j.optString("app"))) continue;
                    Host h = new Host();
                    h.name = j.optString("name", "WristGuard");
                    h.ip = j.optString("ip",
                            pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : "");
                    h.port = j.optInt("port", 8770);
                    h.pairRequired = j.optBoolean("pair", true);
                    h.autoPair = j.optBoolean("auto", false);
                    h.ts = j.optLong("ts", 0L);
                    if (h.ip == null || h.ip.isEmpty()) continue;
                    Host old = found.get(h.key());
                    if (old == null || h.ts >= old.ts) found.put(h.key(), h);
                } catch (Exception ignored) {
                    // 非本协议包/解析失败：忽略继续听
                }
            }
        } catch (Exception ignored) {
            // 绑定失败（如端口被占）：按未发现处理
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Exception ignored) { }
            }
            if (lock != null) {
                try { lock.release(); } catch (Exception ignored) { }
            }
        }

        List<Host> list = new ArrayList<>(found.values());
        Collections.sort(list, new Comparator<Host>() {
            @Override
            public int compare(Host a, Host b) {
                int c = String.valueOf(a.name).compareTo(String.valueOf(b.name));
                return c != 0 ? c : String.valueOf(a.ip).compareTo(String.valueOf(b.ip));
            }
        });
        return list;
    }
}
