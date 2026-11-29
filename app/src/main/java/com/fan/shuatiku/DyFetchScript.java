package com.fan.shuatiku;

import org.json.JSONObject;

/**
 * 抖音页内 fetch 的脚本装配：<b>纯字符串，零 Android 依赖</b>，便于桌面侧断言与语法检查。
 *
 * <p>为什么要“像网页”：请求虽然从真实 douyin.com 页面发出（签名由抖音自己的 JS 补），
 * 但 caller 能控制的头太少会被风控记一笔。这里把能控制的部分按浏览器实际行为补齐：
 *
 * <ul>
 *   <li><b>Referer</b>：用 `fetch` 的 {@code referrer} 选项。直接往 headers 里写 Referer
 *       属于 forbidden header name，会被浏览器过滤，写了也没有。</li>
 *   <li><b>Origin / Sec-Fetch-Site / Sec-Fetch-Mode / Sec-Fetch-Dest</b>：同属禁止脚本设置
 *       的保留头，浏览器对同源 `credentials:'include'` 请求本来就会带
 *       {@code sec-fetch-site: same-origin}、{@code sec-fetch-mode: cors}。我们什么都不写才是对的——
 *       硬写会被过滤，且容易让人误以为“已经补上了”。</li>
 *   <li><b>x-secsdk-csrf-token</b>：POST 必带。值取 cookie 里的 {@code tt_scid}（secsdk 下发），
 *       取不到就不带（宁缺勿错值，错值同样会被判异常）。</li>
 *   <li><b>UIFID / x-tt-argus</b>：ArgusSecurityPlugin 要的请求头，按接口风险按需带（原有的逻辑）。</li>
 * </ul>
 */
public final class DyFetchScript {

    private DyFetchScript() { }

    /** 页内请求的硬超时。合集单页 1.1~1.7MB，弱网 10s 上下；25s 还没回来基本是卡死或已被风控挂住。 */
    public static final int TIMEOUT_MS = 25000;

    /** 页面侧取消所有在飞的 fetch（换合集/离开抖音来源时调用；令牌失效的请求原地 abort）。 */
    public static String abortAll() {
        return "(function(){try{var m=window.__dyCtl||{};for(var k in m){try{m[k].abort();}catch(_){}}"
                + "window.__dyCtl={};}catch(_){}})();";
    }
    /** 生成一次 fetch 的整段 JS。method 只认 GET/POST，其余按 GET 处理。 */
    public static String build(String token, String url, String method, String body, String uifid) {
        boolean post = "POST".equalsIgnoreCase(method);
        String m = post ? "POST" : "GET";
        String bodyExpr = (body == null || body.isEmpty()) ? "null" : JSONObject.quote(body);

        StringBuilder hdr = new StringBuilder("'Accept':'application/json, text/plain, */*'");
        if (uifid != null && !uifid.isEmpty()) {
            hdr.append(",'UIFID':").append(JSONObject.quote(uifid));
        }
        /* 补了 UIFID 之后网关下一道要 x-tt-argus（错误从 Uifid Not Found 变 Signature Not Found）。
           实测当前网关不校验该头的取值，填占位值即可；只给「指定收藏夹」这个高风险接口带。 */
        if (url != null && url.contains("/collects/video/list")) {
            hdr.append(",'x-tt-argus':'1'");
        }

        /* POST 补 secsdk 的 csrf 头：网页端缺它是明确的异常信号。值从 tt_scid cookie 取，
           读不到就不加这个头——错值比没有更容易被记异常。 */
        String csrfJs = post
                ? "try{var m=String(document.cookie).match(/(?:^|; )tt_scid=([^;]+)/);"
                  + "if(m&&m[1])h['x-secsdk-csrf-token']=decodeURIComponent(m[1]);}catch(e){}"
                : "";

        return "(function(){var tok=" + JSONObject.quote(token) + ";"
                + "var h={" + hdr + "};"
                + csrfJs
                + "var done=false,ctl=null,tm=0;"
                + "try{ctl=new AbortController();}catch(_){}"
                + "function fin(){if(tm){clearTimeout(tm);tm=0;}try{if(window.__dyCtl)delete window.__dyCtl[tok];}catch(_){}}"
                + "function fail(e){if(done)return;done=true;fin();"
                + "try{DyFetch.result(tok,JSON.stringify({status_code:-1,status_msg:String(e)}));}catch(_){}}"
                + "function ok(t){if(done)return;done=true;fin();"
                + "try{DyFetch.result(tok,t);}catch(_){}}"
                + "try{if(ctl){window.__dyCtl=window.__dyCtl||{};window.__dyCtl[tok]=ctl;"
                /* _worker 页冻结后全局 setTimeout 是空操作，看门狗走私有真实定时器通道。 */
                + "tm=(window.__gimeST||setTimeout)(function(){try{ctl.abort();}catch(_){}},"
                + TIMEOUT_MS + ");}}catch(_){}"
                + "try{fetch(" + JSONObject.quote(url) + ",{method:" + JSONObject.quote(m)
                + ",credentials:'include',mode:'cors',referrer:" + JSONObject.quote(DouyinWeb.REFERER)
                + ",headers:h,body:" + bodyExpr
                + ",signal:(ctl?ctl.signal:undefined)})"
                + ".then(function(r){return r.text();})"
                + ".then(ok)"
                + ".catch(function(e){fail(e);});}catch(e){fail(e);}})();";
    }
}
