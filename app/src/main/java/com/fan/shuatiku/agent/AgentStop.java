package com.fan.shuatiku.agent;

/**
 * 一次 run 的「死法」与「活法」都在这里，各是一张封闭的清单。
 *
 * <p>为什么不用布尔：状态码只能分出「完成 / 出错」，而真正决定后续处置的是更细的区分——
 * 轮次用满该加预算、token 用满该砍上下文、被用户打断该保留半成品、等你确认该把卡片
 * 留在屏幕上。这一张表就是统计口径、界面文案与恢复策略的共同底座。
 *
 * <p>两类原因分开存：{@link #END} 里的值进 {@link RunTrace} 的 status/stopReason，
 * {@link #CONT} 里的值只作为 trace 的 note（第几次、为什么继续），不参与收口判定。
 */
public final class AgentStop {

    /* ================= 终止原因（互斥，一次 run 只有一个） ================= */

    /** 正常交付：模型给出了回答，且过了完成闸门。 */
    public static final String DONE = "DONE";
    /** 轮次用满：再加轮次就能继续。 */
    public static final String BUDGET_ROUNDS = "BUDGET_ROUNDS";
    /** token 预算用满：该砍上下文，不是加预算。 */
    public static final String BUDGET_TOKENS = "BUDGET_TOKENS";
    /** 工具调用次数用满：模型在原地高频调工具，先收口。 */
    public static final String BUDGET_TOOLCALLS = "BUDGET_TOOLCALLS";
    /** 墙钟超时：手机在后台跑太久，先把已有的说清。 */
    public static final String BUDGET_TIME = "BUDGET_TIME";
    /** 用户在等模型时说停。 */
    public static final String USER_STOP = "USER_STOP";
    /** 用户点停的时候正卡在工具执行里：与上一格分开记，因为要额外处置半成品。 */
    public static final String USER_STOP_TOOL = "USER_STOP_TOOL";
    /** 护栏拦下了这次调用（被拒 / 参数不合法），这一轮没法继续。 */
    public static final String TOOL_DENIED = "TOOL_DENIED";
    /** 同一调用反复重放，熔断收口。 */
    public static final String REPEAT_LOOP = "REPEAT_LOOP";
    /** 上游吐出的工具调用既解析不出也不像回答。 */
    public static final String PROTOCOL_ERROR = "PROTOCOL_ERROR";
    /** 网络反复失败，重试用尽。 */
    public static final String NET_FAILED = "NET_FAILED";
    /** 停在「等你确认变更 / 等你回答」上，不是结束。 */
    public static final String PENDING_USER = "PENDING_USER";
    /** 未分类异常。 */
    public static final String ERROR = "ERROR";

    /** 全部合法终止原因。新增一格必须同步这里、{@link #text}、RunTrace 的分组与页面文案。 */
    public static final String[] END = {
            DONE, BUDGET_ROUNDS, BUDGET_TOKENS, BUDGET_TOOLCALLS, BUDGET_TIME,
            USER_STOP, USER_STOP_TOOL, TOOL_DENIED, REPEAT_LOOP, PROTOCOL_ERROR,
            NET_FAILED, PENDING_USER, ERROR
    };

    /* ================= 继续原因（可多次，只留痕不判定） ================= */

    /** 自然进入下一轮。 */
    public static final String CONT_NEXT = "NEXT_ROUND";
    /** 网络抖动后的整轮重发。 */
    public static final String CONT_NET = "RETRY_NET";
    /** 工具调用格式坏掉后的同轮重试。 */
    public static final String CONT_BAD_TOOL = "RETRY_BAD_TOOL";
    /** 只说了「我将调用」却没真调用，催一次。 */
    public static final String CONT_NUDGE = "NUDGE_TOOL_INTENT";
    /** 输出被长度上限截断后的续写。 */
    public static final String CONT_LENGTH = "CONTINUE_LENGTH";
    /** 被截断的工具调用另起一条隐藏续跑。 */
    public static final String CONT_TOOL_RESUME = "RESUME_TOOL_CALL";
    /** 完成闸门把「看起来收工」打回继续。 */
    public static final String CONT_AUDIT = "AUDIT_BLOCKED";
    /** 上游收口包比流式增量早，等它落定。 */
    public static final String CONT_SETTLE = "SETTLE_STREAM";

    private AgentStop() { }

    /** 给人看的一句话。界面、诊断包、模型提示共用，别在别处再写一份。 */
    public static String text(String reason) {
        if (reason == null) return "未知原因";
        if (DONE.equals(reason)) return "答完了";
        if (BUDGET_ROUNDS.equals(reason)) return "轮次用满";
        if (BUDGET_TOKENS.equals(reason)) return "token 预算用满";
        if (BUDGET_TOOLCALLS.equals(reason)) return "工具次数用满";
        if (BUDGET_TIME.equals(reason)) return "耗时到上限";
        if (USER_STOP.equals(reason)) return "你点了停止";
        if (USER_STOP_TOOL.equals(reason)) return "停在工具执行里（半成品未落盘）";
        if (TOOL_DENIED.equals(reason)) return "调用被拦下";
        if (REPEAT_LOOP.equals(reason)) return "原地绕圈被熔断";
        if (PROTOCOL_ERROR.equals(reason)) return "工具调用格式坏了";
        if (NET_FAILED.equals(reason)) return "网络一直没恢复";
        if (PENDING_USER.equals(reason)) return "等你在卡片上拍板";
        if (ERROR.equals(reason)) return "出错了";
        return reason;
    }

    /** 预算类：处置是「加预算」或「砍上下文」，不是重试。 */
    public static boolean budget(String reason) {
        return BUDGET_ROUNDS.equals(reason) || BUDGET_TOKENS.equals(reason)
                || BUDGET_TOOLCALLS.equals(reason) || BUDGET_TIME.equals(reason);
    }

    /** 用户主动收手：已经流出的内容要保留，不再自动续跑。 */
    public static boolean userStop(String reason) {
        return USER_STOP.equals(reason) || USER_STOP_TOOL.equals(reason);
    }

    /** 正常交付。只有它算「这次是干完了」，其余一律不算。 */
    public static boolean completed(String reason) {
        return DONE.equals(reason);
    }

    /** 未交付但可补救（预算类、协议类、网络类）：这些才值得自动续跑。 */
    public static boolean retryable(String reason) {
        return budget(reason) || PROTOCOL_ERROR.equals(reason) || NET_FAILED.equals(reason);
    }

    /** 规范一个外部传进来的原因；不认识就归到 {@link #ERROR}，不让脏值进统计。 */
    public static String normalize(String reason) {
        String r = reason == null ? "" : reason.trim();
        for (int i = 0; i < END.length; i++) if (END[i].equals(r)) return r;
        return ERROR;
    }
}
