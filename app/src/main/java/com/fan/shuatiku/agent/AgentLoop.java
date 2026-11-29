package com.fan.shuatiku.agent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Agent 循环的护栏引擎：不碰网络、不执行工具，只回答「这一步能不能做」。
 *
 * <p>页面 JS 仍是唯一的循环执行器与工具执行处（流式上屏、题库解析、落盘都在那边）；
 * 这个类持有一次 run 的预算、重复调用集合与写操作批准状态，页面每个工具调用前
 * 经桥 {@code agentCall("check", ...)} 问一次，保证护栏只有一份实现、桌面可穷举测试。
 *
 * <p>三道护栏：
 * <ol>
 *   <li>轮次 / token 预算：超过就 stop。轮次的语义是「主循环允许的模型请求数」：
 *       触顶那一轮的正文只要已经是回答，页面就直接收口展示、不再多发一次请求；
 *       只有该轮仍在调工具或没有正文时，页面才补一次不带工具的收口请求（不计预算，
 *       诊断里标 uncounted）。</li>
 *   <li>重复调用熔断：同一 (tool, args 规范化) 在「状态没变」的情况下第二次直接 deny；
 *       读工具在写操作成功后被新 epoch 失效（写完再 list 一次是正常收尾，不是绕圈），
 *       写工具与通知按参数永久幂等，重放一律拒绝。</li>
 *   <li>写操作 HITL：write_answers / write_explanations / edit_questions / delete_plan
 *       第一次只返回 preview，批准后才 allow；未批准不执行、不重试。</li>
 * </ol>
 *
 * <p>notify_phone 不在写工具名单里，但重复调用同样会被第二道护栏拦住（按参数去重）。
 */
public final class AgentLoop {

    public static final int DEFAULT_MAX_ROUNDS = 8;
    /* 真机实测 4 次工具调用用了 142k（每轮重发全部上下文），120k 会在任务中途收口。 */
    public static final int DEFAULT_MAX_TOKENS = 300000;

    /** 改数据前必须让用户看一眼的工具。 */
    public static final String[] WRITE_TOOLS = {"write_answers", "write_explanations", "edit_questions", "delete_plan"};

    /**
     * 会改变题库 / 方案 / 通知状态的工具：同一组参数重放一律按幂等处理。
     *
     * <p>读工具（list_banks / list_questions / list_plans / get_current_question / ask_user）
     * 不在这里：写完题库再 list 一次是正常且必要的收尾。
     */
    public static final String[] MUTATING_TOOLS = {
            "import_bank", "import_attachment", "write_answers", "write_explanations", "edit_questions",
            "create_plan", "update_plan", "delete_plan", "notify_phone"
    };

    private static final Set<String> WRITE = new HashSet<String>();
    private static final Set<String> MUT = new HashSet<String>();
    static {
        for (String t : WRITE_TOOLS) WRITE.add(t);
        for (String t : MUTATING_TOOLS) MUT.add(t);
    }

    private static String runId = "";
    private static int maxRounds = DEFAULT_MAX_ROUNDS;
    private static int maxTokens = DEFAULT_MAX_TOKENS;
    private static int rounds;
    private static int tokens;
    private static int toolCalls;
    private static int repeats;
    private static int previews;
    private static boolean stopped;
    private static String stopReason = "";
    /** 读工具去重用的状态版本：写操作成功一次就 +1，旧的读签名一并失效。 */
    private static int stateEpoch;
    /** 读工具签名 → 当初执行时的 stateEpoch。 */
    private static final Map<String, Integer> seenRead = new TreeMap<String, Integer>();
    /** 写工具 / 通知签名：按参数永久幂等，重放一律拒绝。 */
    private static final Set<String> seenWrite = new HashSet<String>();
    private static final Set<String> approved = new HashSet<String>();
    private static final Set<String> denied = new HashSet<String>();
    private static long seq;

    private AgentLoop() { }

    public static synchronized void reset() {
        runId = "";
        maxRounds = DEFAULT_MAX_ROUNDS;
        maxTokens = DEFAULT_MAX_TOKENS;
        rounds = tokens = toolCalls = repeats = previews = 0;
        stopped = false;
        stopReason = "";
        stateEpoch = 0;
        seenRead.clear();
        seenWrite.clear();
        approved.clear();
        denied.clear();
    }

    public static synchronized String begin(int roundsLimit, int tokensLimit) {
        reset();
        maxRounds = roundsLimit > 0 ? roundsLimit : DEFAULT_MAX_ROUNDS;
        maxTokens = tokensLimit > 0 ? tokensLimit : DEFAULT_MAX_TOKENS;
        runId = "run" + (++seq);
        RunTrace.start(runId);
        JSONObject o = new JSONObject();
        try {
            o.put("runId", runId);
            o.put("maxRounds", maxRounds);
            o.put("maxTokens", maxTokens);
            o.put("rounds", 0);
            o.put("tokens", 0);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    /** 每收到一轮模型回包调一次。返回是否已经触顶。 */
    public static synchronized String tick(int promptTokens, int completionTokens) {
        if (stopped) return summaryJson();
        rounds++;
        tokens += Math.max(0, promptTokens) + Math.max(0, completionTokens);
        if (rounds >= maxRounds) {
            stopped = true;
            stopReason = "BUDGET_ROUNDS";
        } else if (tokens > maxTokens) {
            stopped = true;
            stopReason = "BUDGET_TOKENS";
        }
        return summaryJson();
    }

    /**
     * 工具执行前的闸门。
     *
     * <p>读工具只在「状态没变」时拦重复：写操作成功落盘后 stateEpoch 前移，
     * 旧的读签名随之失效，所以「写完再查一遍确认」不会被当成绕圈。写工具与通知
     * 按参数幂等，但只在 {@code toolResult(ok=true)} 时才算完成——HITL 的
     * preview→approve→页面执行不经过这里，提前记账会漏拦成功重放、又误伤失败重试。
     *
     * @return action = allow / deny / preview / stop；stop 时 reason 是触顶类型
     */
    public static synchronized String check(String tool, JSONObject args) {
        JSONObject o = new JSONObject();
        try {
            String name = tool == null ? "" : tool.trim();
            String sig = signature(name, args);
            o.put("tool", name);
            o.put("signature", sig);
            if (stopped) return action(o, "stop", stopReason);
            if (denied.contains(sig)) {
                RunTrace.tool(name, sig, "deny", 0, "DENIED");
                return action(o, "deny", "DENIED");
            }
            Boolean repeated;
            if (MUT.contains(name)) repeated = seenWrite.contains(sig);
            else {
                Integer at = seenRead.get(sig);
                repeated = at != null && at.intValue() == stateEpoch;
            }
            if (repeated) {
                repeats++;
                o.put("count", 2);
                o.put("message", "同一个工具和参数刚执行过、数据也没有变化，结果不会变；请停止重试或换一个策略。");
                RunTrace.tool(name, sig, "deny", 0, "REPEAT_CALL");
                return action(o, "deny", "REPEAT_CALL");
            }
            if (WRITE.contains(name) && !approved.contains(sig)) {
                previews++;
                o.put("args", args == null ? new JSONObject() : args);
                RunTrace.tool(name, sig, "preview", 0, "NEEDS_APPROVAL");
                return action(o, "preview", "NEEDS_APPROVAL");
            }
            /* 这里只放行，不记「完成」：HITL 是 preview → approve → 页面执行，
               批准后不会再经过 check；只有 toolResult(ok) 才是真的落地。
               提前记的话，成功过的写操作拦不住重放，失败的写操作反而永远不能重试。 */
            toolCalls++;
            return action(o, "allow", "OK");        } catch (JSONException e) {
            return "{\"action\":\"deny\",\"reason\":\"BAD_REQUEST\"}";
        }
    }

    public static synchronized String approve(String signature) {
        approved.add(signature == null ? "" : signature);
        return "{\"ok\":true,\"signature\":" + quote(signature) + "}";
    }

    public static synchronized String deny(String signature) {
        String s = signature == null ? "" : signature;
        denied.add(s);
        seenWrite.add(s);
        return "{\"ok\":true,\"signature\":" + quote(s) + "}";
    }

    public static synchronized String finish() {
        return summaryJson();
    }

    /** 页面桥口：一个方法分发全部 run 操作，少几个反射面。 */
    public static synchronized String handle(String op, String json) {
        try {
            JSONObject a = json == null || json.trim().isEmpty() ? new JSONObject() : new JSONObject(json);
            String o = op == null ? "" : op.trim();
            if ("begin".equals(o)) return begin(a.optInt("maxRounds", DEFAULT_MAX_ROUNDS),
                    a.optInt("maxTokens", DEFAULT_MAX_TOKENS));
            if ("tick".equals(o)) {
                String t = tick(a.optInt("promptTokens", 0), a.optInt("completionTokens", 0));
                RunTrace.round(rounds, a.optInt("promptTokens", 0), a.optInt("completionTokens", 0),
                        a.optInt("firstTokenMs", 0));
                return t;
            }
            if ("check".equals(o)) return check(a.optString("tool", ""), a.optJSONObject("args"));
            if ("toolResult".equals(o)) {
                String tool = a.optString("tool", "");
                String sig = a.optString("signature", "");
                boolean ok = a.optBoolean("ok", true);
                RunTrace.tool(tool, sig,
                        ok ? "allow" : "error",
                        a.optLong("ms", 0), a.optString("code", ""));
                /* 只有真的执行成功才记「完成」：写操作落地后读签名失效（写完再 list 是正常收尾），
                   执行失败则把签名释放掉，允许原参数重试（临时写盘失败不该被幂等拦住）。 */
                if (ok) {
                    if (sig.isEmpty()) return "{\"ok\":true}";
                    if (MUT.contains(tool)) { seenWrite.add(sig); stateEpoch++; }
                    else seenRead.put(sig, stateEpoch);
                } else if (!sig.isEmpty()) {
                    seenWrite.remove(sig);
                    seenRead.remove(sig);
                }
                return "{\"ok\":true}";
            }
            if ("approve".equals(o)) return approve(a.optString("signature", ""));
            if ("deny".equals(o)) return deny(a.optString("signature", ""));
            if ("finish".equals(o)) {
                String status = a.optString("status", stopped ? "stopped" : "ok");
                RunTrace.finish(status, stopReason, maxTokens);
                return finish();
            }
            if ("uncounted".equals(o)) {
                RunTrace.uncounted(a.optInt("promptTokens", 0));
                return "{\"ok\":true}";
            }
            if ("trace".equals(o)) return RunTrace.exportJson();
            if ("reset".equals(o)) { reset(); RunTrace.reset(); return "{\"ok\":true}"; }
            return "{\"error\":" + quote("未知 op：" + o) + "}";
        } catch (JSONException e) {
            return "{\"error\":\"bad json\"}";
        }
    }

    /* ================= 内部 ================= */

    private static String action(JSONObject o, String action, String reason) throws JSONException {
        o.put("action", action);
        o.put("reason", reason);
        return o.toString();
    }

    private static String summaryJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("runId", runId);
            o.put("rounds", rounds);
            o.put("maxRounds", maxRounds);
            o.put("tokens", tokens);
            o.put("maxTokens", maxTokens);
            o.put("toolCalls", toolCalls);
            o.put("repeats", repeats);
            o.put("previews", previews);
            o.put("stateEpoch", stateEpoch);
            o.put("stopped", stopped);
            o.put("stopReason", stopReason);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    private static String signature(String tool, JSONObject args) {
        return tool + ":" + canon(args == null ? new JSONObject() : args);
    }

    /** 参数规范化：键排序、递归，模型换个键序不会绕开重复调用护栏。 */
    private static String canon(Object v) {
        if (v == null || v == JSONObject.NULL) return "null";
        if (v instanceof JSONObject) {
            TreeMap<String, Object> m = new TreeMap<String, Object>();
            JSONObject o = (JSONObject) v;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                m.put(k, o.opt(k));
            }
            StringBuilder b = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (!first) b.append(',');
                first = false;
                b.append(quote(e.getKey())).append(':').append(canon(e.getValue()));
            }
            return b.append('}').toString();
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            StringBuilder b = new StringBuilder("[");
            for (int i = 0; i < a.length(); i++) {
                if (i > 0) b.append(',');
                b.append(canon(a.opt(i)));
            }
            return b.append(']').toString();
        }
        if (v instanceof String) return quote((String) v);
        return String.valueOf(v);
    }

    private static String quote(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }
}
