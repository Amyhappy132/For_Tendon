import java.util.*;

/**
 * 演示：Java 原生接口的用法
 * 关键点：业务代码只依赖 HospitalAgent 这个 interface，
 * 换成远程 HTTP 实现时，除了 new 的那一行，其余代码一个字都不用改。
 */
public class AgentDemo {

    public static void main(String[] args) {
        String kb = kbPath(args);

        // ===== 方式一：Java 原生接口，进程内直连（零网络、零 JSON）=====
        System.out.println("========== 方式一：Java 原生接口（本地直连）==========");
        HospitalAgent agent = new LocalHospitalAgent(kb);

        System.out.println("接口就绪: " + agent.isReady() + " | 模式: " + agent.getMode());
        System.out.println("会话: " + agent.currentSession());
        System.out.println();

        // 三轮对话，验证多轮记忆与指代
        String[][] dialogs = {
                {"最近头晕失眠，挂什么科？", "分诊"},
                {"那这个科在几楼？", "多轮指代承接"},
                {"眼科在哪，厕所在哪？", "院内导航"},
        };
        for (String[] d : dialogs) {
            ConsultResult r = agent.chat("demo-01", d[0]);
            System.out.println("【" + d[1] + "】问：" + d[0]);
            System.out.println("  科室=" + r.getDepartments()
                    + " 急症=" + r.isEmergency() + " 位置提问=" + r.isLocationQuery());
            System.out.println("  答：" + r.getAnswer().replace("\n", " / ").substring(0,
                    Math.min(90, r.getAnswer().length())) + "...");
            System.out.println();
        }

        // 急症与拒答
        ConsultResult em = agent.chat("demo-01", "胸口剧烈疼痛还出汗");
        System.out.println("【急症】命中关键词=" + em.getEmergencyKeywords()
                + " → " + em.getAnswer().split("\n")[0]);

        ConsultResult rf = agent.chat("demo-01", "我得了什么病，吃什么药");
        System.out.println("【拒答】" + rf.getAnswer().split("\n")[0]);
        System.out.println();

        // reset 后记忆清空
        agent.reset("demo-01");
        System.out.println("已调用 reset(\"demo-01\")，接口方法调用完毕（无 HTTP 请求产生）");
        System.out.println();

        // ===== 方式二：同一接口，换成远程实现 =====
        System.out.println("========== 方式二：同一接口换成远程 HTTP 实现 ==========");
        String url = args.length > 1 ? args[1] : "http://localhost:8000";
        HospitalAgent remote = new HttpHospitalAgent(url);
        if (remote.isReady()) {
            ConsultResult r = remote.chat("demo-http", "牙疼挂什么科");
            System.out.println("远程调用成功：" + r.getTopDepartment() + " | " + r);
            remote.reset("demo-http");
        } else {
            System.out.println("后端未启动（" + url + "），跳过远程演示。");
            System.out.println("启动方式：bash run.sh 8000");
        }
    }

    /** 自动探测知识库路径，兼容不同运行目录 */
    private static String kbPath(String[] args) {
        if (args.length > 0 && args[0].startsWith("/")) return args[0];
        String[] candidates = {
                "../data/knowledge_base.json",
                "data/knowledge_base.json",
                "/workspace/hospital-agent/data/knowledge_base.json",
        };
        for (String c : candidates) {
            if (new java.io.File(c).exists()) return c;
        }
        return "/workspace/hospital-agent/data/knowledge_base.json";
    }
}
