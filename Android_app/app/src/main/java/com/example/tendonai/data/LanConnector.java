package com.example.tendonai.data;

import android.content.Context;

import java.io.IOException;
import java.util.List;

/**
 * 局域网主机「自动配对」流程编排：发现 → 选择 → 配对 → 记住。
 *
 * 优先级：
 *   1) 上次用过的那台主机（BackendConfig.base 相同的 ip:port）；
 *   2) 开启了「允许自动配对」或本来就不需要配对码的主机；
 *   3) 发现的第一台。
 *
 * 配对策略（不改动任何安全边界）：
 *   - 主机 pair_required=false：直接接入；
 *   - 主机 auto_pair=true（管理员在管理端开启）：POST /api/lan/pair {auto:true} 免码配对；
 *   - 否则若本地保存过配对码：用它自动试一次；
 *   - 都不行：把地址填好，提示用户输入 6 位配对码。
 */
public final class LanConnector {

    public static final class Result {
        public boolean ok = false;
        /** 是否走的是免配对码的自动配对。 */
        public boolean auto = false;
        /** 发现的 http://ip:port；即使没配对成功也会填上，便于弹窗回填。 */
        public String base = "";
        public String name = "";
        /** 给用户看的一句话结果/原因。 */
        public String message = "";
    }

    private LanConnector() { }

    public static Result autoPair(Context ctx, long timeoutMs) {
        Result res = new Result();
        List<LanDiscovery.Host> hosts = LanDiscovery.discover(ctx, timeoutMs);
        if (hosts.isEmpty()) {
            res.message = "未发现局域网主机：请确认手机与主机在同一 Wi-Fi，且主机已开启局域网模式";
            return res;
        }

        String savedBase = BackendConfig.base(ctx);
        LanDiscovery.Host pick = null;
        for (LanDiscovery.Host h : hosts) {
            if (h.baseUrl().equalsIgnoreCase(savedBase)) {
                pick = h;
                break;
            }
        }
        if (pick == null) {
            for (LanDiscovery.Host h : hosts) {
                if (!h.pairRequired || h.autoPair) {
                    pick = h;
                    break;
                }
            }
        }
        if (pick == null) pick = hosts.get(0);

        res.base = pick.baseUrl();
        res.name = pick.name;

        // 再探一次实时信息：确认端口可达，并拿到最新的开关状态（广播可能滞后 2 秒）
        boolean pairRequired = pick.pairRequired;
        boolean autoPair = pick.autoPair;
        try {
            LanClient.Resp info = LanClient.lanInfo(res.base);
            if (info.json != null) {
                pairRequired = info.json.optBoolean("pair_required", pairRequired);
                autoPair = info.json.optBoolean("auto_pair", autoPair);
                String n = info.json.optString("name", "");
                if (!n.isEmpty()) res.name = n;
            }
        } catch (IOException e) {
            res.message = "发现主机但连接失败：" + (e.getMessage() == null ? "网络不可达" : e.getMessage());
            return res;
        }

        String where = res.name + "（" + pick.ip + ":" + pick.port + "）";

        // 1) 主机本来就不需要配对码
        if (!pairRequired) {
            BackendConfig.saveServer(ctx, res.base, "");
            BackendConfig.markAutoPaired(ctx);
            res.ok = true;
            res.auto = true;
            res.message = "已连接主机 " + where + "（该主机无需配对码）";
            return res;
        }

        // 2) 管理员开启了自动配对：免码接入
        if (autoPair) {
            try {
                LanClient.Resp r = LanClient.lanPairAuto(res.base);
                if (r.ok()) {
                    BackendConfig.saveServer(ctx, res.base, "");
                    BackendConfig.markAutoPaired(ctx);
                    res.ok = true;
                    res.auto = true;
                    res.message = "已自动配对主机 " + where;
                    return res;
                }
                res.message = "自动配对失败：" + r.msg();
            } catch (IOException e) {
                res.message = "自动配对失败：" + (e.getMessage() == null ? "网络不可达" : e.getMessage());
            }
            return res;
        }

        // 3) 主机未开启自动配对：用上次保存的配对码自动试一次
        String savedPair = BackendConfig.pair(ctx);
        if (savedPair != null && !savedPair.isEmpty()) {
            try {
                LanClient.Resp r = LanClient.lanPairCode(res.base, savedPair);
                if (r.ok()) {
                    BackendConfig.saveServer(ctx, res.base, savedPair);
                    res.ok = true;
                    res.auto = false;
                    res.message = "已用本机保存的配对码完成配对：" + where;
                    return res;
                }
            } catch (IOException ignored) {
                // 继续走下面的提示
            }
        }

        res.ok = false;
        res.auto = false;
        res.message = "发现主机 " + where + "，但主机未开启自动配对，请输入 6 位配对码后登录";
        return res;
    }
}
