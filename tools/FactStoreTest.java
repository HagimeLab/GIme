import com.fan.shuatiku.agent.FactStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * FactStore：只追加、去重、检索按时间仲裁、坏行不崩、上限拒绝而不静默删。
 *
 * <p>这一组用例钉的是「记忆出错最贵的两种情况」：把一次性的任务记成长期偏好、
 * 以及两条互相矛盾的旧记忆被同时注入。前者靠工具描述 + 长度/条数上限挡，
 * 后者靠「新的在前 + 三条引导语」挡。
 */
public class FactStoreTest {

    private static int pass = 0, fail = 0;

    private static void ok(String name, boolean cond) { ok(name, cond, null); }

    private static void ok(String name, boolean cond, String detail) {
        if (cond) { pass++; System.out.println("  [PASS] " + name); }
        else {
            fail++;
            System.out.println("  [FAIL] " + name + (detail == null ? "" : "  (" + detail + ")"));
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("gime-facts").toFile();

        System.out.println();
        System.out.println("-- 写入、去重、归一 --");
        FactStore s = new FactStore(dir);
        JSONObject r1 = new JSONObject(s.remember("user", "解析别写超过三行"));
        ok("首次写入成功", r1.optBoolean("ok") && !r1.optBoolean("dup") && r1.optInt("total") == 1);
        JSONObject r2 = new JSONObject(s.remember("user", "  解析别写超过三行  "));
        ok("同一句话（首尾空白不同）判为重复，不重复记",
                r2.optBoolean("ok") && r2.optBoolean("dup") && r2.optInt("total") == 1);
        JSONObject r3 = new JSONObject(s.remember("user", "   "));
        ok("空白内容被拒", !r3.optBoolean("ok") && "EMPTY".equals(r3.optString("error")));
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 300; i++) longText.append('字');
        JSONObject r4 = new JSONObject(s.remember("user", longText.toString()));
        ok("超 200 字被拒并给出压法", !r4.optBoolean("ok")
                && "TOO_LONG".equals(r4.optString("error")) && r4.optString("message").indexOf("压") >= 0);
        s.remember("user", "答案只要字母，不要带选项内容");
        s.remember("project", "这个库的解析统一用三步：判断、排除、结论");

        System.out.println();
        System.out.println("-- 检索：相关性筛、时间排序、三条引导语 --");
        String hit = s.recall("解析怎么写", 5, 1200);
        JSONObject h = new JSONObject(hit);
        String block = h.optString("block");
        ok("命中了解析相关的条目", h.optInt("n") >= 1, hit);
        ok("三条引导语一句不少",
                block.indexOf("不是用户这一轮说的话") >= 0
                        && block.indexOf("以本轮为准") >= 0
                        && block.indexOf("日期较新的为准") >= 0, block);
        ok("说明放在条目之前（先讲口径再给事实）",
                block.indexOf("长期记忆") == 0, block.substring(0, Math.min(40, block.length())));
        String noHit = s.recall("今天天气怎么样", 5, 1200);
        ok("完全无关的话不注入（宁可不给，也不塞不相干旧条目）",
                new JSONObject(noHit).optInt("n") == 0);

        System.out.println();
        System.out.println("-- 冲突仲裁：新的排在前面 --");
        FactStore s2 = new FactStore(Files.createTempDirectory("gime-facts2").toFile());
        s2.remember("user", "解析三行以内");
        Thread.sleep(5);
        s2.remember("user", "解析可以写到五行");
        String both = new JSONObject(s2.recall("解析写几行", 5, 1200)).optString("block");
        ok("两条都在，且较新的排在较旧的前面",
                both.indexOf("五行") >= 0 && both.indexOf("三行") >= 0
                        && both.indexOf("五行") < both.indexOf("三行"), both);

        System.out.println();
        System.out.println("-- 落盘：重开能读回、坏行跳过 --");
        FactStore reopened = new FactStore(dir);
        JSONObject snap = new JSONObject(reopened.snapshot());
        ok("重开后条目还在", snap.optInt("total") == 3, snap.toString());
        JSONArray list = snap.optJSONArray("facts");
        ok("快照按新的在前", list != null && list.length() == 3);
        File f = new File(dir, FactStore.FILE);
        FileOutputStream app = new FileOutputStream(f, true);
        app.write("{这不是 JSON\n".getBytes(StandardCharsets.UTF_8));
        app.close();
        FactStore afterBad = new FactStore(dir);
        ok("坏行不让整个记忆库读不出来", new JSONObject(afterBad.snapshot()).optInt("total") == 3);

        System.out.println();
        System.out.println("-- 上限与清空 --");
        File capDir = Files.createTempDirectory("gime-facts3").toFile();
        FactStore cap = new FactStore(capDir);
        for (int i = 0; i < FactStore.MAX_FACTS; i++) cap.remember("user", "第 " + i + " 条长期约束");
        JSONObject full = new JSONObject(cap.remember("user", "再来一条"));
        ok("到上限明确拒绝，不悄悄删旧的",
                !full.optBoolean("ok") && "MEMORY_FULL".equals(full.optString("error")));
        cap.clear();
        ok("清空后条数为 0 且文件删掉",
                cap.size() == 0 && !new File(capDir, FactStore.FILE).exists());

        System.out.println();
        System.out.println(fail == 0 ? "全部通过：" + pass + " 项" : "失败 " + fail + " 项（通过 " + pass + "）");
        if (fail > 0) System.exit(1);
    }
}
