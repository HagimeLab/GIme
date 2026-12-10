package com.fan.shuatiku.agent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Agent 循环的护栏引擎：不碰网络、不执行工具，只回答「这一步能不能做」与「这次算不算做完」。
 *
 * <p>页面 JS 仍是唯一的循环执行器与工具执行处（流式上屏、题库解析、落盘都在那边）；
 * 这个类持有一次 run 的预算、重复调用集合与写操作批准状态，页面每个工具调用前
 * 经桥 {@code agentCall("check", ...)} 问一次，保证护栏只有一份实现、桌面可穷举测试。
 *
 * <p>五道护栏：
 * <ol>
 *   <li><b>预算</b>：轮次 / token / 工具调用次数 / 墙钟，四样分开计。轮次的语义是
 *       「主循环允许的模型请求数」；触顶那一轮的正文只要已经是回答，页面就直接收口展示、
 *       不再多发一次请求；只有该轮仍在调工具或没有正文时，页面才补一次不带工具的收口请求
 *       （不计预算，诊断里标 uncounted）。四种预算分开的理由：加轮次、砍上下文、
 *       治绕圈、压时长是四种完全不同的处置。</li>
 *   <li><b>重复调用熔断</b>：同一 (tool, args 规范化) 在「状态没变」的情况下第二次直接 deny；
 *       读工具在写操作成功后被新 epoch 失效（写完再 list 一次是正常收尾，不是绕圈），
 *       写工具与通知按参数永久幂等，重放一律拒绝。</li>
 *   <li><b>写操作 HITL</b>：write_answers / write_explanations / edit_questions / delete_plan
 *       第一次只返回 preview，批准后才 allow；未批准不执行、不重试。批准是一个「带来源、
 *       带范围、可带一句话」的事件，不是一次布尔返回值。</li>
 *   <li><b>完成闸门</b>：{@link #audit} 拿页面给出的证据（说做过什么 / 真落地了几次）裁决，
 *       把「模型说自己做完了」这件最不可信的信号换成确定性判据。</li>
 *   <li><b>恢复熔断</b>：{@link #recover} 给每条自动恢复路径配一个跨轮次计数与上限，
 *       到顶就返回「放弃之后干什么」，避免「压缩→仍超限→再压缩」这类静默死环。</li>
 * </ol>
 *
 * <p>notify_phone 不在写工具名单里，但重复调用同样会被第二道护栏拦住（按参数去重）。
 */
public final class AgentLoop {

    public static final int DEFAULT_MAX_ROUNDS = 8;
    /* 真机实测 4 次工具调用用了 142k（每轮重发全部上下文），120k 会在任务中途收口。 */
    public static final int DEFAULT_MAX_TOKENS = 300000;
    /** 工具调用次数上限：一轮里塞十几次调用（典型是拿 list_questions 一页页翻）就该收口。 */
    public static final int DEFAULT_MAX_TOOL_CALLS = 24;
    /** 墙钟上限：手机可能被切到后台，跑太久用户只看到转圈。 */
    public static final int DEFAULT_MAX_MS = 8 * 60 * 1000;

    /** 改数据前必须让用户看一眼的工具。 */
    public static final String[] WRITE_TOOLS = {"write_answers", "write_explanations", "edit_questions", "delete_plan"};

    /**
     * 会改变题库 / 方案 / 通知 / 记忆状态的工具：同一组参数重放一律按幂等处理。
     *
     * <p>读工具（list_banks / list_questions / list_plans / get_current_question / ask_user）
     * 不在这里：写完题库再 list 一次是正常且必要的收尾。
     */
    public static final String[] MUTATING_TOOLS = {
            "import_bank", "import_attachment", "write_answers", "write_explanations", "edit_questions",
            "create_plan", "update_plan", "delete_plan", "notify_phone", "remember"
    };

    /**
     * 每条恢复路径的上限。「便宜的先试、贵的后试」体现在数字上：格式重试只给两次，
     * 完成闸门打回只给一次——闸门判错一次就够贵了，再判一次只会把已经做完的事反复折腾。
     */
    private static final Map<String, Integer> RECOVER_CAP = new TreeMap<String, Integer>();
    static {
        RECOVER_CAP.put(AgentStop.CONT_NET, 6);
        RECOVER_CAP.put(AgentStop.CONT_BAD_TOOL, 2);
        RECOVER_CAP.put(AgentStop.CONT_NUDGE, 3);
        RECOVER_CAP.put(AgentStop.CONT_LENGTH, 2);
        RECOVER_CAP.put(AgentStop.CONT_TOOL_RESUME, 2);
        RECOVER_CAP.put(AgentStop.CONT_AUDIT, 1);
        RECOVER_CAP.put(AgentStop.CONT_SETTLE, 1);
    }
    /** 所有恢复路径合计上限：单路都没触顶、但整体在反复抢救时，同样要收手。 */
    private static final int RECOVER_TOTAL_CAP = 12;

    private static final Set<String> WRITE = new HashSet<String>();
    private static final Set<String> MUT = new HashSet<String>();
    static {
        for (String t : WRITE_TOOLS) WRITE.add(t);
        for (String t : MUTATING_TOOLS) MUT.add(t);
    }

    private static FactStore facts;

    private static String runId = "";
    private static int maxRounds = DEFAULT_MAX_ROUNDS;
    private static int maxTokens = DEFAULT_MAX_TOKENS;
    private static int maxToolCalls = DEFAULT_MAX_TOOL_CALLS;
    private static int maxMs = DEFAULT_MAX_MS;
    private static long startedAt;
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
    /** 签名 → 批准事件（范围与那句附加要求），诊断与页面的「本轮放行了什么」都读它。 */
    private static final Map<String, Approval> approvalLog = new TreeMap<String, Approval>();
    private static int rejects;
    private static int consecutiveRejects;
    /** 恢复路径 → 已用次数。跨轮携带，绝不因为某条续跑路径重开而清零。 */
    private static final Map<String, Integer> recoveries = new TreeMap<String, Integer>();
    private static int recoverTotal;
    /** 完成闸门已打回几次。 */
    private static int auditNudges;
    private static long seq;

    private static final class Approval {
        String tool = "";
        String scope = "turn";
        String note = "";
        boolean denied;
    }

    private AgentLoop() { }

    /** 宿主注入记忆库；不注入时 recall 返回空、remember 明确报错，而不是假装记住。 */
    public static synchronized void setFactStore(FactStore store) {
        facts = store;
    }

    public static synchronized void reset() {
        runId = "";
        maxRounds = DEFAULT_MAX_ROUNDS;
        maxTokens = DEFAULT_MAX_TOKENS;
        maxToolCalls = DEFAULT_MAX_TOOL_CALLS;
        maxMs = DEFAULT_MAX_MS;
        startedAt = 0;
        rounds = tokens = toolCalls = repeats = previews = 0;
        stopped = false;
        stopReason = "";
        stateEpoch = 0;
        seenRead.clear();
        seenWrite.clear();
        approved.clear();
        denied.clear();
        approvalLog.clear();
        rejects = 0;
        consecutiveRejects = 0;
        recoveries.clear();
        recoverTotal = 0;
        auditNudges = 0;
    }

    public static synchronized String begin(int roundsLimit, int tokensLimit) {
        return begin(roundsLimit, tokensLimit, 0, 0);
    }

    public static synchronized String begin(int roundsLimit, int tokensLimit, int callsLimit, int msLimit) {
        reset();
        maxRounds = roundsLimit > 0 ? roundsLimit : DEFAULT_MAX_ROUNDS;
        maxTokens = tokensLimit > 0 ? tokensLimit : DEFAULT_MAX_TOKENS;
        maxToolCalls = callsLimit > 0 ? callsLimit : DEFAULT_MAX_TOOL_CALLS;
        maxMs = msLimit > 0 ? msLimit : DEFAULT_MAX_MS;
        startedAt = System.currentTimeMillis();
        runId = "run" + (++seq);
        RunTrace.start(runId);
        JSONObject o = new JSONObject();
        try {
            o.put("runId", runId);
            o.put("maxRounds", maxRounds);
            o.put("maxTokens", maxTokens);
            o.put("maxToolCalls", maxToolCalls);
            o.put("maxMs", maxMs);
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
            stop(AgentStop.BUDGET_ROUNDS);
        } else if (tokens > maxTokens) {
            stop(AgentStop.BUDGET_TOKENS);
        } else if (elapsed() > maxMs) {
            stop(AgentStop.BUDGET_TIME);
        } else if (toolCalls >= maxToolCalls) {
            stop(AgentStop.BUDGET_TOOLCALLS);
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
            if (elapsed() > maxMs) {
                stop(AgentStop.BUDGET_TIME);
                return action(o, "stop", stopReason);
            }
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
            /* 工具次数是独立预算：模型可以在一轮里翻二十页，轮次根本拦不住。 */
            if (toolCalls >= maxToolCalls) {
                stop(AgentStop.BUDGET_TOOLCALLS);
                return action(o, "stop", stopReason);
            }
            /* 这里只放行，不记「完成」：HITL 是 preview → approve → 页面执行，
               批准后不会再经过 check；只有 toolResult(ok) 才是真的落地。
               提前记的话，成功过的写操作拦不住重放，失败的写操作反而永远不能重试。 */
            toolCalls++;
            return action(o, "allow", "OK");
        } catch (JSONException e) {
            return "{\"action\":\"deny\",\"reason\":\"BAD_REQUEST\"}";
        }
    }

    public static synchronized String approve(String signature) {
        return approve(signature, "", "", "");
    }

    /**
     * 批准一次写操作。
     *
     * @param tool  工具名，只用于诊断（签名里已经含名字，这里是为了人能看懂）
     * @param scope turn（只这一次）/ session（本次 run 内同类不再问）
     * @param note  用户随「允许」一并给的那句话；非空时会作为附加要求交给模型
     */
    public static synchronized String approve(String signature, String tool, String scope, String note) {
        String s = signature == null ? "" : signature;
        approved.add(s);
        Approval a = approvalLog.get(s);
        if (a == null) { a = new Approval(); approvalLog.put(s, a); }
        a.tool = tool == null ? "" : tool;
        a.scope = "session".equals(scope) ? "session" : "turn";
        a.note = note == null ? "" : note.trim();
        a.denied = false;
        consecutiveRejects = 0;
        RunTrace.approval(a.tool, s, "allow", "user", a.scope, a.note);
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("signature", s);
            o.put("scope", a.scope);
            o.put("note", a.note);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    public static synchronized String deny(String signature) {
        return deny(signature, "", "");
    }

    /**
     * 拒绝一次写操作。
     *
     * <p>reason 不是终点：它会作为工具结果回喂模型，让它在同一轮里换做法，而不是
     * 让用户重打一遍需求。连续拒绝也要计数——连着拒三次多半是规则/提示配错了，
     * 而不是模型真的在干坏事。
     */
    public static synchronized String deny(String signature, String tool, String reason) {
        String s = signature == null ? "" : signature;
        denied.add(s);
        seenWrite.add(s);
        rejects++;
        consecutiveRejects++;
        Approval a = approvalLog.get(s);
        if (a == null) { a = new Approval(); approvalLog.put(s, a); }
        a.tool = tool == null ? "" : tool;
        a.denied = true;
        a.note = reason == null ? "" : reason.trim();
        RunTrace.approval(a.tool, s, "deny", "user", "turn", a.note);
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
            o.put("signature", s);
            o.put("reason", a.note);
            o.put("consecutiveRejects", consecutiveRejects);
            /* 连续拒绝到阈值：提示上层改问法，别再用同一个弹窗磨用户 */
            o.put("switchStrategy", consecutiveRejects >= 3);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    /**
     * 完成闸门：模型说收工了，由这里决定算不算完。
     *
     * <p>判据全部是确定性的证据，不问模型：「说做过什么」由页面从正文里认出来，
     * 「真落地了几次」来自 toolResult(ok)。证据对不上就打回一次，只一次。
     *
     * @return verdict = accept / continue / stop；continue 时 nudge 是要塞回模型的提示
     */
    public static synchronized String audit(String json) {
        JSONObject a = new JSONObject();
        try {
            a = json == null || json.trim().isEmpty() ? new JSONObject() : new JSONObject(json);
        } catch (JSONException ignored) { }
        boolean answered = a.optBoolean("answered", true);
        boolean pendingConfirm = a.optBoolean("pendingConfirm", false);
        boolean toolError = a.optBoolean("toolError", false);
        int changed = Math.max(0, a.optInt("changed", 0));
        List<String> claimed = new ArrayList<String>();
        JSONArray ca = a.optJSONArray("claimed");
        if (ca != null) {
            for (int i = 0; i < ca.length(); i++) {
                String v = ca.optString(i, "");
                if (!v.isEmpty()) claimed.add(v);
            }
        }
        JSONObject o = new JSONObject();
        String verdict = "accept";
        String reason = "证据对得上";
        String nudge = "";
        try {
            if (pendingConfirm) {
                /* 停在确认上不是完成，也不是失败：界面还有一张卡在等用户 */
                verdict = "stop";
                reason = "还有一张变更卡在等你拍板";
                o.put("stopReason", AgentStop.PENDING_USER);
            } else if (!answered) {
                if (auditNudges < 1) {
                    verdict = "continue";
                    reason = "没有给用户任何回答";
                    nudge = "你还没有给用户任何文字回答。用已经拿到的信息直接回答，或者明确说清缺什么。";
                } else {
                    reason = "已经没有回答，闸门也放过一次，不再逼";
                }
            } else if (!claimed.isEmpty() && changed <= 0 && !toolError) {
                if (auditNudges < 1) {
                    verdict = "continue";
                    reason = "说做过，但没有任何写操作落地";
                    nudge = "你说已完成（" + join(claimed) + "），但这一轮没有任何一次写操作真的成功落地。"
                            + "要么现在真的调用工具完成，要么如实告诉用户还没做、卡在哪一步。";
                } else {
                    reason = "说做过但无落地，闸门已放过一次";
                }
            } else if (!claimed.isEmpty() && toolError && changed <= 0) {
                if (auditNudges < 1) {
                    verdict = "continue";
                    reason = "工具报错，不能算完成";
                    nudge = "刚才有工具执行失败，不能说这件事已经完成。先用已有信息说清失败原因，"
                            + "或者换一个做法再试。";
                } else {
                    reason = "工具报错，闸门已放过一次";
                }
            }
            if ("continue".equals(verdict)) auditNudges++;
            o.put("verdict", verdict);
            o.put("reason", reason);
            if (!nudge.isEmpty()) o.put("nudge", nudge);
            o.put("auditNudges", auditNudges);
            RunTrace.audit(verdict, reason);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    /**
     * 恢复熔断：问「这条恢复还能再来一次吗」。
     *
     * <p>每条路径独立计数，另有合计上限。到顶时 giveUp 是一句明确的「接下来怎么办」——
     * 没有这句话的恢复，等于没有超时时间的重试。
     */
    public static synchronized String recover(String path) {
        String p = path == null || path.trim().isEmpty() ? "UNKNOWN" : path.trim();
        Integer capBox = RECOVER_CAP.get(p);
        int cap = capBox == null ? 2 : capBox.intValue();
        int used = recoveries.containsKey(p) ? recoveries.get(p).intValue() : 0;
        boolean allow = used < cap && recoverTotal < RECOVER_TOTAL_CAP;
        JSONObject o = new JSONObject();
        try {
            if (allow) {
                used++;
                recoverTotal++;
                recoveries.put(p, Integer.valueOf(used));
            }
            o.put("allow", allow);
            o.put("path", p);
            o.put("used", used);
            o.put("cap", cap);
            o.put("total", recoverTotal);
            o.put("totalCap", RECOVER_TOTAL_CAP);
            if (!allow) o.put("giveUp", giveUpText(p));
            RunTrace.recover(p, used, cap, allow);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    public static synchronized String finish() {
        return summaryJson();
    }

    /**
     * 收口。status 沿用旧口径（ok / stopped / error / pending），reason 用 {@link AgentStop} 的清单。
     * 没给 reason 时从既有状态推断，保证每一次 run 都至少有一句「为什么停」。
     */
    public static synchronized String finishWith(String status, String reason) {
        String st = status == null || status.trim().isEmpty() ? (stopped ? "stopped" : "ok") : status.trim();
        String rs;
        if (reason != null && !reason.trim().isEmpty()) {
            rs = AgentStop.normalize(reason);
        } else if (stopped) {
            rs = stopReason.isEmpty() ? AgentStop.ERROR : stopReason;
        } else if ("ok".equals(st)) {
            rs = AgentStop.DONE;
        } else if ("pending".equals(st)) {
            rs = AgentStop.PENDING_USER;
        } else {
            rs = AgentStop.ERROR;
        }
        RunTrace.finish(st, rs, maxTokens);
        JSONObject o;
        try {
            /* Android 的 org.json 构造函数会抛受检异常，桌面 jar 不抛：两边都要编得过 */
            o = new JSONObject(summaryJson());
            o.put("status", st);
            o.put("stopReason", rs);
            o.put("stopText", AgentStop.text(rs));
        } catch (JSONException e) {
            o = new JSONObject();
        }
        return o.toString();
    }

    /** 页面桥口：一个方法分发全部 run 操作，少几个反射面。 */
    public static synchronized String handle(String op, String json) {
        try {
            JSONObject a = json == null || json.trim().isEmpty() ? new JSONObject() : new JSONObject(json);
            String o = op == null ? "" : op.trim();
            if ("begin".equals(o)) {
                return begin(a.optInt("maxRounds", DEFAULT_MAX_ROUNDS),
                        a.optInt("maxTokens", DEFAULT_MAX_TOKENS),
                        a.optInt("maxToolCalls", 0),
                        a.optInt("maxMs", 0));
            }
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
                    else seenRead.put(sig, Integer.valueOf(stateEpoch));
                } else if (!sig.isEmpty()) {
                    seenWrite.remove(sig);
                    seenRead.remove(sig);
                }
                return "{\"ok\":true}";
            }
            if ("approve".equals(o)) {
                return approve(a.optString("signature", ""), a.optString("tool", ""),
                        a.optString("scope", "turn"), a.optString("note", ""));
            }
            if ("deny".equals(o)) {
                return deny(a.optString("signature", ""), a.optString("tool", ""), a.optString("reason", ""));
            }
            if ("audit".equals(o)) return audit(json);
            if ("recover".equals(o)) return recover(a.optString("path", ""));
            if ("approvals".equals(o)) return approvalsJson();
            if ("note".equals(o)) {
                RunTrace.note(a.optString("kind", "note"), a.optString("detail", ""));
                return "{\"ok\":true}";
            }
            if ("remember".equals(o)) {
                if (facts == null) return "{\"ok\":false,\"error\":\"NOT_READY\",\"message\":\"记忆库还没准备好\"}";
                return facts.remember(a.optString("scope", "user"), a.optString("text", ""));
            }
            if ("recall".equals(o)) {
                if (facts == null) return "{\"n\":0,\"block\":\"\"}";
                return facts.recall(a.optString("query", ""), a.optInt("limit", 0), a.optInt("maxChars", 0));
            }
            if ("facts".equals(o)) {
                return facts == null ? "{\"total\":0,\"facts\":[]}" : facts.snapshot();
            }
            if ("forget".equals(o)) {
                return facts == null ? "{\"ok\":false}" : facts.clear();
            }
            if ("finish".equals(o)) {
                return finishWith(a.optString("status", ""), a.optString("reason", ""));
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

    private static void stop(String reason) {
        stopped = true;
        stopReason = reason;
    }

    private static long elapsed() {
        return startedAt <= 0 ? 0 : System.currentTimeMillis() - startedAt;
    }

    private static String approvalsJson() {
        JSONObject o = new JSONObject();
        JSONArray arr = new JSONArray();
        try {
            for (Map.Entry<String, Approval> e : approvalLog.entrySet()) {
                Approval a = e.getValue();
                JSONObject x = new JSONObject();
                x.put("sig", RunTrace.hashOf(e.getKey()));
                x.put("tool", a.tool);
                x.put("scope", a.scope);
                x.put("denied", a.denied);
                if (!a.note.isEmpty()) x.put("note", a.note);
                arr.put(x);
            }
            o.put("approvals", arr);
            o.put("count", arr.length());
            o.put("rejects", rejects);
            o.put("consecutiveRejects", consecutiveRejects);
        } catch (JSONException ignored) { }
        return o.toString();
    }

    /** 到顶之后干什么：一句话，页面直接拿它当提示，不再自己编。 */
    private static String giveUpText(String path) {
        if (AgentStop.CONT_NET.equals(path)) return "网络连续没恢复，已经重试到上限。先把已经拿到的内容作答，稍后再问一次。";
        if (AgentStop.CONT_BAD_TOOL.equals(path)) return "工具调用格式连续坏掉，不再重试。请把问题拆小一点，或换个说法再问。";
        if (AgentStop.CONT_NUDGE.equals(path)) return "已经催过几次，模型仍只描述不执行。这次按已有信息作答。";
        if (AgentStop.CONT_LENGTH.equals(path)) return "输出连续被长度上限截断，不再续写。请让它分段回答，或把问题收窄。";
        if (AgentStop.CONT_TOOL_RESUME.equals(path)) return "工具调用连续被截断，自动续跑次数已到上限。重新发一次，或把任务拆小。";
        if (AgentStop.CONT_AUDIT.equals(path)) return "完成闸门已经打回过一次，不再反复要求补做。按现有结果收口，由用户判断。";
        if (AgentStop.CONT_SETTLE.equals(path)) return "等待流式落定超时，按已经收到的内容收口。";
        return "这条恢复已经到上限，按现有结果收口。";
    }

    private static String join(List<String> list) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) b.append("、");
            b.append(list.get(i));
        }
        return b.toString();
    }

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
            o.put("maxToolCalls", maxToolCalls);
            o.put("elapsedMs", elapsed());
            o.put("maxMs", maxMs);
            o.put("repeats", repeats);
            o.put("previews", previews);
            o.put("stateEpoch", stateEpoch);
            o.put("stopped", stopped);
            o.put("stopReason", stopReason);
            if (!stopReason.isEmpty()) o.put("stopText", AgentStop.text(stopReason));
            o.put("recoverTotal", recoverTotal);
            o.put("recoverCap", RECOVER_TOTAL_CAP);
            o.put("rejects", rejects);
            o.put("auditNudges", auditNudges);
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
