import com.fan.shuatiku.agent.AgentLoop;

import org.json.JSONObject;

/**
 * AgentLoop 的四类剧本：正常多轮收敛 / 超预算收尾 / 死循环熔断 / 写操作未批准不落地。
 * 引擎不碰网络与工具，这里用 JSON 剧本模拟页面每轮问一次闸门。
 */
public class AgentLoopTest {

    private static int pass = 0, fail = 0;

    private static void ok(String name, boolean cond) {
        ok(name, cond, null);
    }

    private static void ok(String name, boolean cond, String detail) {
        if (cond) { pass++; System.out.println("  [PASS] " + name); }
        else {
            fail++;
            System.out.println("  [FAIL] " + name + (detail == null ? "" : "  (" + detail + ")"));
        }
    }

    private static JSONObject gate(String tool, String args) throws Exception {
        return new JSONObject(AgentLoop.handle("check",
                new JSONObject().put("tool", tool).put("args", new JSONObject(args)).toString()));
    }

    private static JSONObject tick(int p, int c) throws Exception {
        return new JSONObject(AgentLoop.handle("tick",
                new JSONObject().put("promptTokens", p).put("completionTokens", c).toString()));
    }

    public static void main(String[] args) throws Exception {
        testNormalMultiRound();
        testBudgetRounds();
        testTokenBudget();
        testToolCallBudget();
        testRepeatBreaker();
        testReadAfterWrite();
        testWriteApproval();
        testWriteDenied();
        testNotifyDedupe();
        testApprovalProvenance();
        testAuditGate();
        testRecoverBreaker();
        testFactsBridge();
        testHandleOps();

        System.out.println();
        if (fail > 0) {
            System.out.println("失败 " + fail + " 项");
            System.exit(1);
        }
        System.out.println("全部通过：" + pass + " 项");
    }

    private static void testNormalMultiRound() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 1：正常多轮收敛 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        ok("读错题 → allow", "allow".equals(gate("list_questions", "{\"bank\":\"b1\",\"query\":\"错题\"}").optString("action")));
        ok("第 1 轮计数", tick(120, 40).optInt("rounds") == 1);
        ok("建方案 → allow", "allow".equals(gate("create_plan", "{\"goal\":\"7 天错题\"}").optString("action")));
        ok("第 2 轮计数", tick(160, 60).optInt("rounds") == 2);
        ok("发通知 → allow", "allow".equals(gate("notify_phone", "{\"body\":\"计划已建好\"}").optString("action")));
        ok("第 3 轮不触顶", !tick(80, 20).optBoolean("stopped"));
        JSONObject fin = new JSONObject(AgentLoop.finish());
        ok("收口统计：3 次工具、0 次熔断", fin.optInt("toolCalls") == 3 && fin.optInt("repeats") == 0,
                fin.toString());
    }

    private static void testBudgetRounds() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 2a：轮次预算 --");
        AgentLoop.reset();
        AgentLoop.begin(2, 24000);
        ok("第 1 轮未触顶", !tick(10, 10).optBoolean("stopped"));
        JSONObject t2 = tick(10, 10);
        ok("第 2 轮触顶", t2.optBoolean("stopped") && "BUDGET_ROUNDS".equals(t2.optString("stopReason")),
                t2.toString());
        JSONObject g = gate("list_questions", "{\"bank\":\"b1\"}");
        ok("触顶后闸门直接 stop", "stop".equals(g.optString("action")) && "BUDGET_ROUNDS".equals(g.optString("reason")),
                g.toString());
    }

    private static void testTokenBudget() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 2b：token 预算 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 100);
        JSONObject t = tick(80, 30);
        ok("token 超限立即停", t.optBoolean("stopped") && "BUDGET_TOKENS".equals(t.optString("stopReason")),
                t.toString());
        ok("闸门同步 stop", "stop".equals(gate("list_plans", "{}").optString("action")));
    }

    private static void testRepeatBreaker() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 3：死循环熔断 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        JSONObject a = gate("list_questions", "{\"bank\":\"b1\",\"ids\":[\"q1\"],\"limit\":5}");
        ok("第一次 allow", "allow".equals(a.optString("action")));
        /* 真实顺序：allow → 页面执行 → toolResult(ok)；完成集合在成功时才记 */
        AgentLoop.handle("toolResult", new JSONObject().put("tool", "list_questions")
                .put("signature", a.optString("signature")).put("ok", true).toString());
        JSONObject b = gate("list_questions", "{\"limit\":5,\"ids\":[\"q1\"],\"bank\":\"b1\"}");
        ok("键序不同也算同一调用 → deny",
                "deny".equals(b.optString("action")) && "REPEAT_CALL".equals(b.optString("reason")), b.toString());
        JSONObject c = gate("list_questions", "{\"bank\":\"b1\",\"ids\":[\"q2\"]}");
        ok("换参数可以继续", "allow".equals(c.optString("action")));
        ok("熔断计数", new JSONObject(AgentLoop.finish()).optInt("repeats") == 1);
    }

    private static void testReadAfterWrite() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 3b：写完之后再查一遍不算绕圈 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        JSONObject a = gate("list_questions", "{\"bank\":\"b1\",\"limit\":5}");
        ok("写前读一次 allow", "allow".equals(a.optString("action")), a.toString());
        /* 写操作落地：状态版本前移，旧读签名失效 */
        AgentLoop.handle("toolResult", new JSONObject().put("tool", "write_answers")
                .put("signature", "write_answers:x").put("ok", true).put("ms", 12).toString());
        JSONObject b = gate("list_questions", "{\"bank\":\"b1\",\"limit\":5}");
        ok("写成功后同参数再读 → allow（不再误伤正常刷新）",
                "allow".equals(b.optString("action")), b.toString());
        AgentLoop.handle("toolResult", new JSONObject().put("tool", "list_questions")
                .put("signature", b.optString("signature")).put("ok", true).toString());
        JSONObject c = gate("list_questions", "{\"bank\":\"b1\",\"limit\":5}");
        ok("状态没变时连读两次仍 deny",
                "deny".equals(c.optString("action")) && "REPEAT_CALL".equals(c.optString("reason")),
                c.toString());
        /* 写失败不该让读签名失效：数据没变，重复读仍是绕圈 */
        AgentLoop.handle("toolResult", new JSONObject().put("tool", "write_answers")
                .put("signature", "write_answers:y").put("ok", false).put("code", "WRITE_FAILED").toString());
        JSONObject d = gate("list_questions", "{\"bank\":\"b1\",\"limit\":5}");
        ok("写失败不算状态变化，重复读仍 deny",
                "deny".equals(d.optString("action")), d.toString());
        /* 写工具本身仍然永久幂等：同一组参数重放直接拒 */
        JSONObject w = gate("write_answers", "{\"bank\":\"b1\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}");
        ok("写工具未批准先 preview", "preview".equals(w.optString("action")), w.toString());
        AgentLoop.approve(w.optString("signature"));
        JSONObject go = gate("write_answers",
                "{\"bank\":\"b1\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}");
        ok("批准后 allow", "allow".equals(go.optString("action")));
        /* HITL 批准后是页面直接执行，不会再进 check；成功由 toolResult 记完成 */
        AgentLoop.handle("toolResult", new JSONObject().put("tool", "write_answers")
                .put("signature", go.optString("signature")).put("ok", true).toString());
        ok("同一写操作成功后被拦（幂等）",
                "deny".equals(gate("write_answers",
                        "{\"bank\":\"b1\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}").optString("action")));
    }

    private static void testWriteApproval() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 4a：写操作未批准不落地 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        JSONObject p = gate("write_answers", "{\"bank\":\"b1\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}");
        ok("第一次只给 preview", "preview".equals(p.optString("action")) &&
                "NEEDS_APPROVAL".equals(p.optString("reason")), p.toString());
        String sig = p.optString("signature");
        ok("未批准前再问一次仍是 preview", "preview".equals(gate("write_answers",
                "{\"bank\":\"b1\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}").optString("action")));
        AgentLoop.approve(sig);
        JSONObject go = gate("write_answers",
                "{\"bank\":\"b1\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}");
        ok("批准后 allow", "allow".equals(go.optString("action")));
        /* 执行失败（临时写盘失败）要释放签名，允许原参数重试 */
        AgentLoop.handle("toolResult", new JSONObject().put("tool", "write_answers")
                .put("signature", go.optString("signature")).put("ok", false)
                .put("code", "WRITE_FAILED").toString());
        ok("写失败后同参数重试 → allow",
                "allow".equals(gate("write_answers",
                        "{\"bank\":\"b1\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}").optString("action")));
        AgentLoop.handle("toolResult", new JSONObject().put("tool", "write_answers")
                .put("signature", go.optString("signature")).put("ok", true).toString());
        ok("成功后同参数再问 → deny（真正幂等）", "deny".equals(gate("write_answers",
                "{\"bank\":\"b1\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}").optString("action")));
    }

    private static void testWriteDenied() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 4b：用户取消后不执行、不重试 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        JSONObject p = gate("delete_plan", "{\"planId\":\"p1\"}");
        AgentLoop.deny(p.optString("signature"));
        JSONObject again = gate("delete_plan", "{\"planId\":\"p1\"}");
        ok("取消后再问直接 deny", "deny".equals(again.optString("action")) &&
                "DENIED".equals(again.optString("reason")), again.toString());
    }

    private static void testNotifyDedupe() throws Exception {
        System.out.println();
        System.out.println("-- notify_phone 按参数去重 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        JSONObject n = gate("notify_phone", "{\"body\":\"去刷题\"}");
        ok("第一次通知 allow", "allow".equals(n.optString("action")));
        AgentLoop.handle("toolResult", new JSONObject().put("tool", "notify_phone")
                .put("signature", n.optString("signature")).put("ok", false).toString());
        ok("通知失败可重试 allow", "allow".equals(gate("notify_phone", "{\"body\":\"去刷题\"}").optString("action")));
        AgentLoop.handle("toolResult", new JSONObject().put("tool", "notify_phone")
                .put("signature", n.optString("signature")).put("ok", true).toString());
        ok("同参数第二次 deny", "deny".equals(gate("notify_phone", "{\"body\":\"去刷题\"}").optString("action")));
        ok("换正文可以再发", "allow".equals(gate("notify_phone", "{\"body\":\"换一句\"}").optString("action")));
    }

    private static void testHandleOps() throws Exception {
        System.out.println();
        System.out.println("-- 桥口分发 --");
        AgentLoop.reset();
        ok("begin 返回 runId", new JSONObject(AgentLoop.handle("begin", "{}")).optString("runId").startsWith("run"));
        ok("未知 op 报错", new JSONObject(AgentLoop.handle("nope", "{}")).has("error"));
        ok("坏 JSON 报错", new JSONObject(AgentLoop.handle("begin", "{")).has("error"));
    }

    /** 工具次数是与轮次分开的一条预算：一轮里翻二十页，轮次拦不住。 */
    private static void testToolCallBudget() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 5：工具调用次数预算 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000, 3, 0);
        JSONObject last = null;
        int allowed = 0;
        for (int i = 0; i < 5; i++) {
            last = gate("list_questions", "{\"bank\":\"b1\",\"offset\":" + i + "}");
            if ("allow".equals(last.optString("action"))) allowed++;
            else break;
        }
        ok("只放行前 3 次，第 4 次直接收口", allowed == 3 && "stop".equals(last.optString("action")),
                String.valueOf(allowed));
        ok("收口原因是工具次数用满",
                AgentStopReasons.TOOL_CALLS.equals(last.optString("reason")), last.toString());
    }

    /** 批准不是一个布尔：来源、范围、那句话都要留痕；连续拒绝到阈值要换策略。 */
    private static void testApprovalProvenance() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 6：审批来源与反馈 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        JSONObject pv = gate("write_answers", "{\"bank\":\"b1\",\"items\":[{\"id\":\"q1\",\"answer\":\"A\"}]}");
        String sig = pv.optString("signature");
        JSONObject ap = new JSONObject(AgentLoop.handle("approve", new JSONObject()
                .put("signature", sig).put("tool", "write_answers").put("scope", "session")
                .put("note", "只改这一题，别的别动").toString()));
        ok("批准返回范围与那句话", ap.optBoolean("ok") && "session".equals(ap.optString("scope"))
                && ap.optString("note").indexOf("只改这一题") >= 0, ap.toString());
        JSONObject list = new JSONObject(AgentLoop.handle("approvals", "{}"));
        ok("审批流水有工具名与范围",
                list.optJSONArray("approvals").length() == 1
                        && "write_answers".equals(list.optJSONArray("approvals").getJSONObject(0).optString("tool")),
                list.toString());
        for (int i = 0; i < 3; i++) {
            JSONObject p = gate("edit_questions", "{\"bank\":\"b1\",\"action\":\"delete\",\"id\":\"x" + i + "\"}");
            AgentLoop.handle("deny", new JSONObject().put("signature", p.optString("signature"))
                    .put("tool", "edit_questions").put("reason", "先不动").toString());
        }
        JSONObject after = new JSONObject(AgentLoop.handle("approvals", "{}"));
        ok("连续拒绝到 3 次提示换策略", after.optInt("consecutiveRejects") == 3,
                after.toString());
        JSONObject d = new JSONObject(AgentLoop.handle("deny", new JSONObject()
                .put("signature", "s").put("tool", "write_answers").put("reason", "口径不对").toString()));
        ok("拒绝也带得出那句理由（会回喂模型）", "口径不对".equals(d.optString("reason")), d.toString());
        ok("拒绝后可报「换策略」", d.optBoolean("switchStrategy", false) == (d.optInt("consecutiveRejects") >= 3));
    }

    /** 完成闸门：说做过但没落地要打回，且只打回一次。 */
    private static void testAuditGate() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 7：完成闸门 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        JSONObject a1 = new JSONObject(AgentLoop.handle("audit", new JSONObject()
                .put("answered", true).put("changed", 0)
                .put("claimed", new org.json.JSONArray().put("改动")).toString()));
        ok("说了改过、但一次都没落地 → 打回", "continue".equals(a1.optString("verdict")), a1.toString());
        ok("打回时给出要补做的提示", a1.optString("nudge").indexOf("没有任何一次写操作") >= 0);
        JSONObject a2 = new JSONObject(AgentLoop.handle("audit", new JSONObject()
                .put("answered", true).put("changed", 0)
                .put("claimed", new org.json.JSONArray().put("改动")).toString()));
        ok("第二次不再打回（闸门自己也会误判）", "accept".equals(a2.optString("verdict")), a2.toString());
        JSONObject a3 = new JSONObject(AgentLoop.handle("audit", new JSONObject()
                .put("answered", true).put("changed", 2)
                .put("claimed", new org.json.JSONArray().put("改动")).toString()));
        ok("真的落地了就放过", "accept".equals(a3.optString("verdict")), a3.toString());
        JSONObject a4 = new JSONObject(AgentLoop.handle("audit", new JSONObject()
                .put("answered", true).put("changed", 0).put("toolError", true)
                .put("claimed", new org.json.JSONArray().put("改动")).toString()));
        ok("工具报错又说完成 → 不是收口（本 run 已打过回，此处放过但留痕）",
                a4.optInt("auditNudges") >= 1, a4.toString());
        JSONObject a5 = new JSONObject(AgentLoop.handle("audit", new JSONObject()
                .put("pendingConfirm", true).toString()));
        ok("等用户在卡上拍板 → 判为 PENDING_USER 而不是完成",
                "stop".equals(a5.optString("verdict"))
                        && "PENDING_USER".equals(a5.optString("stopReason")), a5.toString());
    }

    /** 恢复熔断：每条路径独立上限，到顶给一句「接下来怎么办」。 */
    private static void testRecoverBreaker() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 8：恢复熔断 --");
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        JSONObject r1 = new JSONObject(AgentLoop.handle("recover", "{\"path\":\"RETRY_BAD_TOOL\"}"));
        JSONObject r2 = new JSONObject(AgentLoop.handle("recover", "{\"path\":\"RETRY_BAD_TOOL\"}"));
        JSONObject r3 = new JSONObject(AgentLoop.handle("recover", "{\"path\":\"RETRY_BAD_TOOL\"}"));
        ok("格式重试只给两次", r1.optBoolean("allow") && r2.optBoolean("allow") && !r3.optBoolean("allow"),
                r3.toString());
        ok("到顶给出去向，而不是空 false", r3.optString("giveUp").length() > 0, r3.toString());
        JSONObject net = new JSONObject(AgentLoop.handle("recover", "{\"path\":\"RETRY_NET\"}"));
        ok("不同路径各自计数（网络那条没被格式重试影响）",
                net.optBoolean("allow") && net.optInt("used") == 1, net.toString());
        JSONObject unk = new JSONObject(AgentLoop.handle("recover", "{\"path\":\"WHATEVER\"}"));
        ok("没登记的路径按最紧的 2 次兜底", unk.optInt("cap") == 2, unk.toString());
        /* 合计上限：单路各自没触顶、但整体在反复抢救，同样要收手 */
        AgentLoop.reset();
        AgentLoop.begin(8, 24000);
        String[] paths = {"RETRY_NET", "RETRY_BAD_TOOL", "NUDGE_TOOL_INTENT", "CONTINUE_LENGTH"};
        int allow = 0;
        for (int i = 0; i < 4; i++) {
            for (int k = 0; k < 8; k++) {
                if (new JSONObject(AgentLoop.handle("recover", "{\"path\":\"" + paths[i] + "\"}"))
                        .optBoolean("allow")) allow++;
            }
        }
        ok("合计上限生效（单路合计 13 次机会，整体封在 12）", allow == 12, String.valueOf(allow));
    }

    /** 记忆：remember 走 FactStore，recall 带三条引导语；没注入时明确报错而不是假装记住。 */
    private static void testFactsBridge() throws Exception {
        System.out.println();
        System.out.println("-- 剧本 9：长期记忆桥 --");
        AgentLoop.reset();
        ok("没注入记忆库时 remember 明确说没准备好",
                "NOT_READY".equals(new JSONObject(AgentLoop.handle("remember",
                        "{\"text\":\"解析别写太长\"}")).optString("error")));
        ok("没注入时 recall 返回空块",
                new JSONObject(AgentLoop.handle("recall", "{\"query\":\"解析\"}")).optInt("n") == 0);

        java.io.File dir = java.nio.file.Files.createTempDirectory("gime-loop-facts").toFile();
        AgentLoop.setFactStore(new com.fan.shuatiku.agent.FactStore(dir));
        JSONObject w = new JSONObject(AgentLoop.handle("remember",
                "{\"scope\":\"user\",\"text\":\"解析三行以内，别贴原文\"}"));
        ok("注入后 remember 落盘", w.optBoolean("ok"), w.toString());
        JSONObject rr = new JSONObject(AgentLoop.handle("recall", "{\"query\":\"解析写多长\"}"));
        ok("recall 命中并带引导语",
                rr.optInt("n") == 1 && rr.optString("block").indexOf("不是用户这一轮说的话") >= 0, rr.toString());
        JSONObject snap = new JSONObject(AgentLoop.handle("facts", "{}"));
        ok("facts 能看清单", snap.optInt("total") == 1, snap.toString());
        ok("forget 清空", new JSONObject(AgentLoop.handle("forget", "{}")).optBoolean("ok")
                && new JSONObject(AgentLoop.handle("facts", "{}")).optInt("total") == 0);
        AgentLoop.setFactStore(null);
    }

    /** 只在这里集中写原因常量，避免测试里散落字符串。 */
    private static final class AgentStopReasons {
        static final String TOOL_CALLS = "BUDGET_TOOLCALLS";
    }
}
