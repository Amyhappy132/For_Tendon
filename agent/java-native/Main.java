import java.util.Scanner;

public class Main {
    public static void main(String[] args) {
        // 知识库路径按实际位置修改
        HospitalAgent agent = new LocalHospitalAgent("../data/knowledge_base.json");

        Scanner scanner = new Scanner(System.in);
        System.out.println("医院咨询 Agent 已启动，输入 exit 退出。");

        while (true) {
            System.out.print("你：");
            String text = scanner.nextLine();
            if ("exit".equalsIgnoreCase(text)) {
                break;
            }

            ConsultResult result = agent.chat("user-001", text);
            System.out.println("Agent：" + result.getAnswer());

            if (result.isEmergency()) {
                System.out.println("命中的急症关键词：" + result.getEmergencyKeywords());
            }
            if (!result.getTopDepartment().isEmpty()) {
                System.out.println("首选科室：" + result.getTopDepartment());
            }
        }

        scanner.close();
        System.out.println("已退出。");
    }
}
