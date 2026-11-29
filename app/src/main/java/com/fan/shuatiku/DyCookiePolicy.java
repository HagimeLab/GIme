package com.fan.shuatiku;

/**
 * 抖音退绑时的 cookie 取舍规则：<b>清登录态、留设备指纹</b>。
 *
 * <p>背景（2026-11-27 真机反馈）：解绑时把 douyin 的 cookie 全部过期，等于把 ttwid /
 * s_v_web_id / UIFID / msToken 这些设备指纹一起抹掉，抖音下次就当成一台全新设备，
 * 哪怕这台手机刚登录过，也要重新走人机验证（扫码/滑块）。
 *
 * <p>所以这里只保留「与账号无关、跨会话复用能证明是同一台手机」的一组；
 * sessionid / sid_* / uid_tt* / passport_* / sso_* 这类一律清掉——留着旧 sessionid
 * 反而会让登录浮层把 cookie 轮换误判成「新登录」，自动绑回旧账号。
 *
 * <p>纯 Java 零 Android 依赖，便于桌面侧单元测试（tools/BridgeTest 风格）。
 */
public final class DyCookiePolicy {

    /** 保留名单，按前缀小写比对（UIFID_TEMP 之类同族一并留）。 */
    private static final String[] KEEP = {
            "ttwid",          /* 设备 ID，抖音最核心的设备信任凭据 */
            "uifid",          /* Argus 风控指纹 ID，缺了收藏夹接口直接 403 */
            "s_v_web_id",     /* verifyFp，滑块/验证的指纹 */
            "mstoken",        /* 反爬 token */
            "__ac_nonce",     /* 设备侧下发的一次性 nonce */
            "__ac_signature", /* 由 nonce 派生的签名 */
            "odin_tt",        /* 设备指纹 */
            "tt_scid"         /* 安全 SDK 的设备标记 */
    };

    private DyCookiePolicy() { }

    /** 该 cookie 名是否属于设备指纹（退绑时保留）。 */
    public static boolean keep(String name) {
        if (name == null) return false;
        String n = name.trim().toLowerCase(java.util.Locale.ROOT);
        if (n.isEmpty()) return false;
        for (String k : KEEP) {
            if (n.startsWith(k)) return true;
        }
        return false;
    }
}
