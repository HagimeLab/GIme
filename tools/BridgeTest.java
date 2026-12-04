package com.fan.shuatiku;

/**
 * JS 桥入参闸门的桌面回归。
 *
 * <p>桥方法对页面完全开放，P0 的三条硬规则都钉在这里：
 * 交给系统的地址只认 http(s)、下载包只认发布源白名单、带 id 的回调必须像自己发出去的。
 * 直接调产品代码里的 {@link BridgeGuard}，不在测试里另抄一份判断——
 * 「测试和实现一起写错」是这类安全断言最常见的失效方式。
 *
 * <p>不碰网络、不依赖 Android，{@code tools\check.cmd} 里单独编一遍就能跑。
 */
public class BridgeTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        /* ---------- 1. openUrl：只许 http(s) ---------- */
        allow("https 发布页放行", BridgeGuard.navUrl("https://github.com/HagimeLab/GIme/releases/tag/v1.1.2"));
        allow("http 也放行（老站点还在用）", BridgeGuard.navUrl("http://example.com/a"));
        reject("javascript: 伪协议必须拒", BridgeGuard.navUrl("javascript:alert(1)"));
        reject("JavaScript 大写变体也拒", BridgeGuard.navUrl("JaVaScRiPt:alert(1)"));
        reject("file:// 必须拒", BridgeGuard.navUrl("file:///android_asset/index.html"));
        reject("intent: 必须拒", BridgeGuard.navUrl("intent://scan/#Intent;scheme=zxing;end"));
        reject("data: 必须拒", BridgeGuard.navUrl("data:text/html,<script>alert(1)</script>"));
        reject("空地址必须拒", BridgeGuard.navUrl(""));
        reject("null 必须拒", BridgeGuard.navUrl(null));
        reject("超长地址必须拒", BridgeGuard.navUrl("https://a.com/" + repeat('x', BridgeGuard.MAX_URL)));
        allow("恰好等于上限的地址放行", BridgeGuard.navUrl("https://a.com/" + repeat('x', BridgeGuard.MAX_URL - "https://a.com/".length())));
        allow("前后空白会被接受（URI 侧再 trim）", BridgeGuard.navUrl("  https://a.com/x  "));
        reject("只给协议头没有主机也拒", BridgeGuard.navUrl("https://"));

        /* ---------- 1b. 抖音退绑的 cookie 取舍：清登录态、留设备指纹 ---------- */
        ok("留 ttwid", DyCookiePolicy.keep("ttwid"));
        ok("留 UIFID（大小写不敏感）", DyCookiePolicy.keep("UIFID"));
        ok("留 UIFID_TEMP 同族", DyCookiePolicy.keep("UIFID_TEMP"));
        ok("留 s_v_web_id", DyCookiePolicy.keep("s_v_web_id"));
        ok("留 msToken（大小写不敏感）", DyCookiePolicy.keep("msToken"));
        ok("留 __ac_nonce", DyCookiePolicy.keep("__ac_nonce"));
        ok("留 odin_tt", DyCookiePolicy.keep("odin_tt"));
        ok("留 tt_scid", DyCookiePolicy.keep("tt_scid"));
        ok("清 sessionid", !DyCookiePolicy.keep("sessionid"));
        ok("清 sessionid_ss", !DyCookiePolicy.keep("sessionid_ss"));
        ok("清 sid_tt", !DyCookiePolicy.keep("sid_tt"));
        ok("清 sid_guard", !DyCookiePolicy.keep("sid_guard"));
        ok("清 uid_tt", !DyCookiePolicy.keep("uid_tt"));
        ok("清 passport_csrf_token", !DyCookiePolicy.keep("passport_csrf_token"));
        ok("清 passport_auth_status", !DyCookiePolicy.keep("passport_auth_status"));
        ok("清 sso_uid_tt", !DyCookiePolicy.keep("sso_uid_tt"));
        ok("空名不留", !DyCookiePolicy.keep(""));
        ok("null 不留", !DyCookiePolicy.keep(null));

        /* ---------- 1c. 抖音页内 fetch 脚本：请求头补齐，且不硬写浏览器保留头 ---------- */
        String getJs = DyFetchScript.build("t1", DouyinWeb.collectsUrl(0, 10), "GET", null, "uifid-1");
        ok("GET 用 referrer 选项补 Referer", getJs.contains(",referrer:\"https://www.douyin.com/\""));
        ok("GET 带 Accept", getJs.contains("'Accept':'application/json"));
        ok("GET 带 UIFID 头", getJs.contains("'UIFID':\"uifid-1\""));
        ok("GET 不带 csrf 头", !getJs.contains("x-secsdk-csrf-token"));
        ok("GET 不硬写 Referer 头（会被过滤）", !getJs.contains("'Referer'"));
        ok("不硬写 sec-fetch-* 保留头", !getJs.contains("sec-fetch-"));
        ok("credentials=include", getJs.contains("credentials:'include'"));
        ok("mode=cors", getJs.contains("mode:'cors'"));

        String postJs = DyFetchScript.build("t2", DouyinWeb.mixAwemeUrl("7500000000000000001", 0, 20),
                "POST", "{}", "");
        ok("POST 带 x-secsdk-csrf-token", postJs.contains("x-secsdk-csrf-token"));
        ok("POST csrf 取 tt_scid", postJs.contains("tt_scid"));
        ok("POST method=POST", postJs.contains("method:\"POST\""));
        ok("POST body 原样传入", postJs.contains(",body:\"{}"));
        ok("未给 uifid 时不带该头", !postJs.contains("'UIFID'"));
        ok("高风险接口带 x-tt-argus", DyFetchScript.build("t3",
                DouyinWeb.collectsVideoUrl("7400000000000000001", 0, 10), "GET", null, "u")
                .contains("'x-tt-argus':'1'"));

        /* 两段脚本落盘，供 node --check 做真实语法校验（仅临时目录，不污染仓库）。 */
        try {
            java.nio.file.Path tmp = java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"));
            java.nio.file.Files.write(tmp.resolve("dyfetch_get.js"), getJs.getBytes("UTF-8"));
            java.nio.file.Files.write(tmp.resolve("dyfetch_post.js"), postJs.getBytes("UTF-8"));
        } catch (Exception ignored) { }

        /* ---------- 2. fpProbe：同上，但空串表示用内置默认值 ---------- */
        allow("指纹体检允许空串（走默认页）", BridgeGuard.probeUrl(""));
        allow("指纹体检允许 null", BridgeGuard.probeUrl(null));
        allow("指纹体检放行 https", BridgeGuard.probeUrl("https://tls.peet.ws/api/all"));
        reject("指纹体检拒绝 file://", BridgeGuard.probeUrl("file:///etc/passwd"));
        reject("指纹体检拒绝 javascript:", BridgeGuard.probeUrl("javascript:1"));

        /* ---------- 3. chatApi：内置通道 + http(s) ---------- */
        allow("内置通道放行", BridgeGuard.chatUrl("builtin://deepseek"));
        allow("内置通道带路径也放行", BridgeGuard.chatUrl("builtin://deepseek/chat/completions"));
        allow("外部 OpenAI 兼容接口放行", BridgeGuard.chatUrl("https://api.openai.com/v1/chat/completions"));
        allow("本地 mock 的 http 也放行", BridgeGuard.chatUrl("http://127.0.0.1:9701/v1/chat/completions"));
        reject("chatApi 拒绝 file://", BridgeGuard.chatUrl("file:///data/local/tmp/x"));
        reject("chatApi 拒绝空地址", BridgeGuard.chatUrl(""));

        /* ---------- 4. downloadUpdate：https + 发布源白名单 + 本仓库 release/*.apk ---------- */
        final String apk = "release/GIme-v1.1.2-531077a4.apk";
        allow("jsDelivr 主源放行",
                BridgeGuard.downloadUrl("https://cdn.jsdelivr.net/gh/HagimeLab/GIme@main/" + apk));
        allow("jsDelivr fastly 放行",
                BridgeGuard.downloadUrl("https://fastly.jsdelivr.net/gh/HagimeLab/GIme@main/" + apk));
        allow("jsDelivr testingcf 放行",
                BridgeGuard.downloadUrl("https://testingcf.jsdelivr.net/gh/HagimeLab/GIme@main/" + apk));
        allow("jsDelivr gcore 放行",
                BridgeGuard.downloadUrl("https://gcore.jsdelivr.net/gh/HagimeLab/GIme@main/" + apk));
        allow("github raw 兜底放行",
                BridgeGuard.downloadUrl("https://github.com/HagimeLab/GIme/raw/main/" + apk));
        allow("raw.githubusercontent 放行",
                BridgeGuard.downloadUrl("https://raw.githubusercontent.com/HagimeLab/GIme/main/" + apk));
        allow("带查询串也认（CDN 常带版本参数）",
                BridgeGuard.downloadUrl("https://cdn.jsdelivr.net/gh/HagimeLab/GIme@main/" + apk + "?v=2"));

        reject("明文 http 下载必须拒（防中间人换包）",
                BridgeGuard.downloadUrl("http://cdn.jsdelivr.net/gh/HagimeLab/GIme@main/" + apk));
        reject("非白名单主机必须拒",
                BridgeGuard.downloadUrl("https://evil.example.com/HagimeLab/GIme/release/x.apk"));
        reject("白名单主机但路径不在本仓库必须拒",
                BridgeGuard.downloadUrl("https://cdn.jsdelivr.net/gh/Other/Repo@main/release/x.apk"));
        reject("本仓库但不在 release 目录必须拒",
                BridgeGuard.downloadUrl("https://cdn.jsdelivr.net/gh/HagimeLab/GIme@main/docs/x.apk"));
        reject("不是 apk 必须拒",
                BridgeGuard.downloadUrl("https://cdn.jsdelivr.net/gh/HagimeLab/GIme@main/release/latest.json"));
        reject("带用户信息的地址必须拒",
                BridgeGuard.downloadUrl("https://user:pw@cdn.jsdelivr.net/gh/HagimeLab/GIme@main/" + apk));
        reject("主机名后加端口冒充必须拒",
                BridgeGuard.downloadUrl("https://cdn.jsdelivr.net.evil.com/gh/HagimeLab/GIme@main/" + apk));
        reject("下载地址空串必须拒", BridgeGuard.downloadUrl(""));
        reject("下载地址 null 必须拒", BridgeGuard.downloadUrl(null));
        reject("下载地址超长必须拒",
                BridgeGuard.downloadUrl("https://cdn.jsdelivr.net/gh/HagimeLab/GIme@main/" + apk
                        + repeat('x', BridgeGuard.MAX_URL)));

        /* ---------- 5. 回调 id：配对核验 ---------- */
        ok("普通 id 放行", BridgeGuard.okId("c12"));
        ok("mcp 前缀放行", BridgeGuard.okId("mcp3"));
        ok("下划线与减号放行", BridgeGuard.okId("chat_mvv51fux_8"));
        ok("恰好 64 字符放行", BridgeGuard.okId(repeat('a', BridgeGuard.MAX_ID)));
        rejectBool("65 字符必须拒", BridgeGuard.okId(repeat('a', BridgeGuard.MAX_ID + 1)));
        rejectBool("空 id 必须拒", BridgeGuard.okId(""));
        rejectBool("null 必须拒", BridgeGuard.okId(null));
        rejectBool("带引号与括号的注入型 id 必须拒", BridgeGuard.okId("c1\");alert(1);//"));
        rejectBool("带反斜杠的 id 必须拒", BridgeGuard.okId("c1\\z"));
        rejectBool("带空格的 id 必须拒", BridgeGuard.okId("c1 c2"));
        rejectBool("带换行的 id 必须拒", BridgeGuard.okId("c1\nc2"));
        rejectBool("路径型 id 必须拒", BridgeGuard.okId("../../etc/passwd"));

        /* ---------- 6. 长度上限 ---------- */
        allow("正常请求体放行", BridgeGuard.body("{\"model\":\"deepseek-web\"}"));
        allow("恰好 512KB 放行", BridgeGuard.body(repeat('a', BridgeGuard.MAX_BODY)));
        reject("512KB+1 必须拒", BridgeGuard.body(repeat('a', BridgeGuard.MAX_BODY + 1)));
        reject("null 请求体必须拒", BridgeGuard.body(null));
        allow("正常 MCP 回包放行", BridgeGuard.reply("{\"jsonrpc\":\"2.0\"}"));
        allow("MCP 回包 null 视为空串（与原有语义一致）", BridgeGuard.reply(null));
        reject("MCP 回包超 4MB 必须拒", BridgeGuard.reply(repeat('a', BridgeGuard.MAX_REPLY + 1)));

        /* ---------- 7. 与页面真实调用对齐（防止白名单和生成规则脱节） ---------- */
        /* 页面拿到的是 DownloadSources 生成的地址；这里直接生成一遍，
           确认每一源都能过闸——两边任何一边改动都会在这里先红。
           注意不要引 Updater.REPO：那个类依赖 Android，桌面编不过，
           仓库名在这里写死，一旦改名 DownloadSources 侧会先红。 */
        java.util.List<String> real = DownloadSources.forVersion("HagimeLab/GIme", "1.1.2");
        boolean all = true;
        for (String u : real) {
            String bad = BridgeGuard.downloadUrl(u);
            if (bad != null) {
                all = false;
                System.out.println("    [FAIL] 发布源过不了闸：" + u + " → " + bad);
            }
        }
        ok("DownloadSources 生成的 " + real.size() + " 个发布源全部能过闸", all);

        /* ---- 8. 哔哩哔哩收藏闸门（v1.1.7 P5） ---- */
        System.out.println();
        System.out.println("[8] bili guards (fid / bvid / pn / page)");
        allow("biliFid 正常数字", BridgeGuard.biliFid("123456"));
        reject("biliFid 空串", BridgeGuard.biliFid(""));
        reject("biliFid 带字母", BridgeGuard.biliFid("12a"));
        reject("biliFid 注入尝试", BridgeGuard.biliFid("1 OR 1=1"));
        reject("biliFid 超长", BridgeGuard.biliFid(repeat('9', 21)));
        allow("biliBvid BV 号", BridgeGuard.biliBvid("BV1xx411c7mD"));
        allow("biliBvid av 号", BridgeGuard.biliBvid("av170001"));
        reject("biliBvid 空", BridgeGuard.biliBvid(""));
        reject("biliBvid 少一位", BridgeGuard.biliBvid("BV1xx411c7m"));
        reject("biliBvid 路径注入", BridgeGuard.biliBvid("BV1xx411c7mD/../x"));
        reject("biliBvid av 带字母", BridgeGuard.biliBvid("av12x"));
        allow("biliPn 1", BridgeGuard.biliPn(1));
        allow("biliPn 100", BridgeGuard.biliPn(100));
        reject("biliPn 0", BridgeGuard.biliPn(0));
        reject("biliPn 101", BridgeGuard.biliPn(101));
        allow("biliPage 1", BridgeGuard.biliPage(1));
        allow("biliPage 1000", BridgeGuard.biliPage(1000));
        reject("biliPage 0", BridgeGuard.biliPage(0));
        reject("biliPage 1001", BridgeGuard.biliPage(1001));
        allow("dyId 正常 aweme_id", BridgeGuard.dyId("7412345678901234567"));
        allow("dyId 短 collects_id", BridgeGuard.dyId("123456"));
        reject("dyId 空串", BridgeGuard.dyId(""));
        reject("dyId 带字母", BridgeGuard.dyId("74123abc"));
        reject("dyId 注入尝试", BridgeGuard.dyId("1 OR 1=1"));
        reject("dyId 超长", BridgeGuard.dyId(repeat('9', 21)));
        reject("dyId all 不进闸门", BridgeGuard.dyId("all"));
        allow("dyCursor 0", BridgeGuard.dyCursor(0));
        allow("dyCursor 毫秒游标", BridgeGuard.dyCursor(1721836800000L));
        reject("dyCursor 负数", BridgeGuard.dyCursor(-1));
        allow("mixId 正常雪花号", BridgeGuard.mixId("7500000000000000001"));
        reject("mixId 空串", BridgeGuard.mixId(""));
        reject("mixId 带字母", BridgeGuard.mixId("75abc"));
        reject("mixId 超长", BridgeGuard.mixId(repeat('9', 31)));
        reject("mixId 注入尝试", BridgeGuard.mixId("1 OR 1"));
        allow("lvId 正常发号形状", BridgeGuard.lvId("lv0123456789abcdef"));
        reject("lvId 空串", BridgeGuard.lvId(""));
        reject("lvId 前缀不对", BridgeGuard.lvId("lv0123456789abcde"));   /* 17 位 */
        reject("lvId 大写 hex", BridgeGuard.lvId("lv0123456789ABCDEF"));
        reject("lvId 路径穿越", BridgeGuard.lvId("lv../../etc/passwd"));
        reject("lvId 超长", BridgeGuard.lvId("lv" + repeat('a', 17)));

        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static String repeat(char c, int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) b.append(c);
        return b.toString();
    }

    private static void ok(String name, boolean cond) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.out.println("  [FAIL] " + name);
        }
    }

    /** 断言「被拒」，并且要把原因也一起看：空白的拒绝和写得清的拒绝不是一回事。 */
    private static void reject(String name, String reason) {
        ok(name + "（原因：" + (reason == null ? "null" : reason) + "）", reason != null && !reason.isEmpty());
    }

    /** 断言「放行」：闸门返回 null 才算过。 */
    private static void allow(String name, String reason) {
        ok(name + "（原因：" + (reason == null ? "null" : reason) + "）", reason == null);
    }

    /** 布尔闸门（如 okId）的「被拒」断言。 */
    private static void rejectBool(String name, boolean pass) {
        ok(name, !pass);
    }
}

