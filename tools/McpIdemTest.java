package com.fan.shuatiku;

import org.json.JSONObject;

/**
 * MCP 幂等键 / 缓存门槛回归。
 *
 * <p>真机踩过的两个坑：
 * <ol>
 *   <li>写工具遇到重名题库先回 input_required，客户端带答案续跑；操作键若不含
 *       requestState/inputResponses，续跑会直接命中「请选择题库」的缓存。</li>
 *   <li>临时写盘失败也会被当成写成功缓存十分钟，挡住同参数重试。</li>
 * </ol>
 */
public final class McpIdemTest {
    private static int pass, fail;

    public static void main(String[] args) throws Exception {
        System.out.println("-- MCP 幂等键：MRTR 首轮与续跑要分开 --");
        String first = op("write_answers", "{\"bank\":\"b\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}",
                "", null);
        String retry = op("write_answers", "{\"bank\":\"b\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}",
                "rs1", "{\"bank\":\"重名题库\"}");
        ok("首轮 input_required 与带答案续跑不同键", !first.equals(retry));

        String sameA = op("write_answers", "{\"bank\":\"b\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}",
                "rs1", "{\"bank\":\"重名题库\",\"x\":1}");
        String sameB = op("write_answers", "{\"items\":[{\"answer\":[\"A\"],\"id\":\"q1\"}],\"bank\":\"b\"}",
                "rs1", "{\"x\":1,\"bank\":\"重名题库\"}");
        ok("键序不同但参数/答案相同仍是同一键", sameA.equals(sameB));

        String otherAnswer = op("write_answers", "{\"bank\":\"b\",\"items\":[{\"id\":\"q1\",\"answer\":[\"A\"]}]}",
                "rs1", "{\"bank\":\"另一个\"}");
        ok("换了用户答案就是另一个操作", !sameA.equals(otherAnswer));

        String plain = op("write_answers", "{\"bank\":\"b\",\"items\":[]}", "", null);
        String stateful = op("write_answers", "{\"bank\":\"b\",\"items\":[]}", "rs2", null);
        ok("requestState 不同不会混成一个操作", !plain.equals(stateful));

        System.out.println();
        System.out.println("-- 缓存门槛：只有真成功的 complete 才留 --");
        ok("complete 且非 error → 可缓存",
                McpIdem.replyCacheable("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"resultType\":\"complete\",\"isError\":false,\"content\":[]}}"));
        ok("input_required → 不缓存（客户端要能带答案续跑）",
                !McpIdem.replyCacheable("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"resultType\":\"input_required\",\"content\":[]}}"));
        ok("isError → 不缓存（写失败要能重试）",
                !McpIdem.replyCacheable("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"resultType\":\"complete\",\"isError\":true,\"content\":[]}}"));
        ok("JSON-RPC error → 不缓存",
                !McpIdem.replyCacheable("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32603,\"message\":\"boom\"}}"));
        ok("空回包 / 坏 JSON → 不缓存",
                !McpIdem.replyCacheable("") && !McpIdem.replyCacheable("{oops"));
        ok("老协议无 resultType 且非错误 → 仍可缓存",
                McpIdem.replyCacheable("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[]}}"));

        System.out.println();
        System.out.println(pass + " 项通过，" + fail + " 项失败");
        if (fail > 0) System.exit(1);
    }

    private static String op(String name, String args, String state, String answers) throws Exception {
        JSONObject p = new JSONObject().put("name", name).put("arguments", new JSONObject(args));
        if (!state.isEmpty()) p.put("requestState", state);
        if (answers != null) p.put("inputResponses", new JSONObject(answers));
        JSONObject q = new JSONObject().put("jsonrpc", "2.0").put("id", 1)
                .put("method", "tools/call").put("params", p);
        return McpIdem.opKey(q.toString());
    }

    private static void ok(String what, boolean cond) {
        if (cond) pass++; else fail++;
        System.out.println((cond ? "  [PASS] " : "  [FAIL] ") + what);
    }
}
