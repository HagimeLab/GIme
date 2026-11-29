package com.fan.shuatiku;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 抖音收藏数据的传输层：一个常驻的轻量页内 fetch WebView。
 *
 * <p>为什么非有它不可（2026-11-23 真上游探针）：抖音收藏/详情接口在 a_bogus 之外还有
 * Argus/UIFID + secsdk 逐请求签名层，纯原生重放会被 403。唯一稳的办法是让请求从
 * <b>真实 douyin.com 页面上下文</b>发出——抖音自己的 JS 会自动补全全部签名。
 * 这个 WebView 停在 douyin.com，登录后的会话 cookie 由进程级 CookieManager 共享，
 * 我们只把 {@code fetch()} 注进去，JSON 经 {@code DyFetch.result} 桥回原生。
 *
 * <p><b>性能纪律（2026-11-25，修「渠道加载慢 + 全局卡顿」）：</b>
 * ① 这里只要签名能力，不要首页内容——{@link #blocked} 把图片/视频/字体/CSS/信息流
 *    全部拦成空响应，secsdk 照常初始化，但页面成了空壳，不再抢 CPU/GPU/带宽；
 * ② 就绪不再死等 1200ms，改为探测页内 fetch 钩子（被抖音 JS 改写即就绪），200ms 一探；
 * ③ 没有请求在飞时就 {@code web.onPause()} 休眠渲染，下一次 fetch 前唤醒；
 *    宿主退后台也休眠（{@link #hostPause}）。注意不能用 pauseTimers()——那是进程级的，
 *    会连主界面 WebView 的 JS 一起冻住。
 *
 * <p>纪律照 B 站：页面（App 自己的 WebView）永远拿不到 cookie 与上游直链；
 * 这里取回的播放地址只交给 {@link BiliStream} 回环代理。本 WebView 1×1、全透明，
 * 不参与渲染，惰性创建（没看抖音收藏的人不会多这一个）。
 */
public final class DouyinWorker {

    public interface Callback { void onResult(String token, String raw); }

    private final Activity activity;
    private WebView web;
    private volatile boolean ready;
    private final Map<String, Callback> pending = new ConcurrentHashMap<String, Callback>();
    private final java.util.List<String[]> waitQueue = new java.util.ArrayList<String[]>();
    /* 已经注进页内的 token：页面一旦重载/跳走，这些在飞 fetch 的 JS 上下文被销毁，
       promise 永远不会 settle、桥回调永远不来 —— 必须主动判失败，否则页面永久转圈。 */
    private final java.util.Set<String> injected =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private final Map<String, Runnable> watchdogs = new ConcurrentHashMap<String, Runnable>();
    private static final long FETCH_TIMEOUT_MS = 25000L;
    private static final String ERR_TIMEOUT =
            "{\"status_code\":-1,\"status_msg\":\"fetch timeout\"}";

    /* 以下状态只在 UI 线程读写（Handler 主Looper），不用加锁。 */
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean hostPaused;      /* 宿主 Activity 在后台 */
    private boolean idlePaused;      /* 空闲休眠中（web.onPause 已调） */
    private int probeTries;
    private boolean quieted;         /* 首页剩余加载已叫停（stopLoading） */
    private int quietTries;
    private volatile String uifid = "";   /* 风控指纹 ID：cookie 里的值，部分接口要它做请求头 */

    public DouyinWorker(Activity activity) { this.activity = activity; }

    /* 对照实验开关：置 false 即完全不拦（排查 UIFID 这类风控依赖时用），发布前必须为 true。 */
    static final boolean BLOCK_RES = true;

    /** 必须在 UI 线程调用。惰性建 WebView 并加载 douyin.com（装好 secsdk + 共享 cookie）。 */
    public void ensure() {
        if (web != null) return;
        android.util.Log.i("DyWorker", "ensure: load " + DouyinWeb.SITE + " t=" + android.os.SystemClock.elapsedRealtime());
        web = new WebView(activity);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUserAgentString(DouyinWeb.UA);
        /* 必须要用户手势：这个页面只是签名通道，不能让它自己把信息流视频连声音放出来。 */
        s.setMediaPlaybackRequiresUserGesture(true);
        /* 双保险：即便有漏网的图片请求（如 CSS 里引用的），也不下载。 */
        s.setLoadsImagesAutomatically(false);
        s.setBlockNetworkImage(true);
        CookieManager.getInstance().setAcceptCookie(true);
        web.addJavascriptInterface(new FetchBridge(), "DyFetch");
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
                /* 主框架一开始导航，旧页 JS 上下文就没了：在飞 fetch 全部判失败，
                   否则它们的桥回调永远不来（抖音首页自己也会偶发重载/跳转）。 */
                failInjected("nav");
            }
            @Override public void onPageFinished(WebView v, String url) {
                /* DOM 完成后 secsdk 还可能异步初始化：探测 fetch 钩子，就绪即放行。 */
                android.util.Log.i("DyWorker", "pageFinished t=" + android.os.SystemClock.elapsedRealtime());
                /* 页面自己跳走/重载后 JS 上下文是新的：断粮/冻结包装没了，
                   已就绪的话直接补注，别让 SPA 在新上下文里重新烧主线程。 */
                if (ready) {
                    try { v.evaluateJavascript(starveJs(), null); } catch (Throwable ignored) { }
                    if (quieted) { try { v.evaluateJavascript(freezeJs(), null); } catch (Throwable ignored) { } }
                }
                startProbe();
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                if (BLOCK_RES && req != null && !req.isForMainFrame() && req.getUrl() != null
                        && blocked(req.getUrl().toString())) {
                    String u = req.getUrl().toString();
                    android.util.Log.i("DyWorker", "block " + (u.length() > 140 ? u.substring(0, 140) : u));
                    return emptyResponse(req.getUrl().getPath());
                }
                return null;
            }
        });
        FrameLayout content = (FrameLayout) activity.findViewById(android.R.id.content);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(1, 1);
        web.setLayoutParams(lp);
        web.setAlpha(0f);
        if (content != null) content.addView(web);
        web.loadUrl(DouyinWeb.SITE + "/");
        if (hostPaused) { idlePaused = true; web.onPause(); }
    }

    /** 登录后重载，让页面带上会话态（cookie 已在 CookieManager 里）。 */
    public void reload() {
        if (web == null) { ensure(); return; }
        failInjected("reload");
        ready = false;
        quieted = false;
        quietTries = 0;
        ui.removeCallbacks(quietTask);
        wake();
        web.loadUrl(DouyinWeb.SITE + "/");
    }

    public boolean isReady() { return ready; }

    /**
     * 在页内发一次 fetch，结果经回调返回（JavaBridge 线程）。
     * url 不含 a_bogus —— 抖音的 fetch 钩子会自动补签。method 只 GET/POST。
     */
    public void fetch(final String token, final String url, final String method,
                      final String body, final Callback cb) {
        if (token == null || cb == null) return;
        pending.put(token, cb);
        armWatchdog(token);
        android.util.Log.i("DyWorker", "fetch " + token + " ready=" + ready + " t=" + android.os.SystemClock.elapsedRealtime());
        final String js = fetchJs(token, url, method, body, uifid);
        activity.runOnUiThread(new Runnable() {
            @Override public void run() {
                ensure();
                wake();
                if (ready) {
                    injected.add(token);
                    web.evaluateJavascript(js, null);
                } else {
                    synchronized (waitQueue) { waitQueue.add(new String[]{token, js}); }
                }
            }
        });
    }

    /** 25s 还没回桥就判失败：页面重载丢上下文、弱网卡死都不该让界面永久转圈。 */
    private void armWatchdog(final String token) {
        Runnable r = new Runnable() {
            @Override public void run() {
                watchdogs.remove(token);
                injected.remove(token);
                Callback cb = pending.remove(token);
                if (cb != null) {
                    android.util.Log.i("DyWorker", "watchdog timeout " + token);
                    try { cb.onResult(token, ERR_TIMEOUT); } catch (Throwable ignored) { }
                }
            }
        };
        Runnable old = watchdogs.put(token, r);
        if (old != null) ui.removeCallbacks(old);
        ui.postDelayed(r, FETCH_TIMEOUT_MS);
    }

    private void disarmWatchdog(String token) {
        Runnable r = watchdogs.remove(token);
        if (r != null) ui.removeCallbacks(r);
    }

    /** 页内 JS 上下文没了（重载/跳走/销毁）：把已注入的在飞请求全部判失败，让页面能重试。 */
    private void failInjected(String reason) {
        for (String token : injected.toArray(new String[0])) {
            injected.remove(token);
            disarmWatchdog(token);
            Callback cb = pending.remove(token);
            if (cb != null) {
                android.util.Log.i("DyWorker", "fail-injected " + token + " " + reason);
                try { cb.onResult(token, ERR_TIMEOUT); } catch (Throwable ignored) { }
            }
        }
    }

    /* ==================== 就绪探测（替代固定 1200ms） ==================== */

    private void startProbe() {
        probeTries = 0;
        ui.removeCallbacks(probeTask);
        ui.post(probeTask);
    }

    /** 抖音的 acrawler 会改写 window.fetch；String(fetch) 不再是 native code 即已挂上钩子。 */
    private static final String PROBE_JS =
            "(function(){try{return String(window.fetch).indexOf('[native code]')<0"
            + "||!!window.byted_acrawler;}catch(e){return false;}})()";

    private final Runnable probeTask = new Runnable() {
        @Override public void run() {
            if (web == null || ready) return;
            probeTries++;
            /* 兜底：约 3 秒还没探到就照旧放行（钩子检测只是启发式，不能永远卡着队列）。 */
            if (probeTries > 15) { markReady(); return; }
            web.evaluateJavascript(PROBE_JS, new ValueCallback<String>() {
                @Override public void onReceiveValue(String v) {
                    if (web == null || ready) return;
                    if ("true".equals(v)) markReady();
                    else ui.postDelayed(probeTask, 200);
                }
            });
        }
    };

    private void markReady() {
        if (ready) return;
        ready = true;
        android.util.Log.i("DyWorker", "ready tries=" + probeTries + " t=" + android.os.SystemClock.elapsedRealtime());
        logCookieNames();
        flushQueue();
        scheduleIdlePause();
        scheduleQuiet();
        /* 钩子就绪即断 SPA 的网络粮：签名通道只留我们自己的接口与安全域。
           不断粮时首页 SPA 对着被拦的空响应无限重试，和主界面共用渲染主线程，
           把整个 App 的交互拖卡（2026-11-28 真机剖面实锤）。 */
        try { web.evaluateJavascript(starveJs(), null); } catch (Throwable ignored) { }
    }

    /* ==================== 叫停首页剩余加载（渠道整体提速的关键） ====================
       钩子就绪 ≠ 页面闲下来：抖音首页在钩子挂上之后还要继续加载几十个 JS chunk、跑信息流
       渲染，JS 线程被占满时我们注进去的 fetch 要排 9~17 秒的队（2026-11-27 实测）。
       而签名能力在 UIFID cookie 落地那一刻就齐了（secsdk 靠首笔信息流请求注册它）。
       所以：每 500ms 看一眼 UIFID，一落地就 stopLoading() 掐掉首页剩余加载——
       页面 JS 环境原样保留（fetch 钩子、acrawler、cookie 都在），只是不再抢线程。
       20 秒还没等到 UIFID 也照停：再等下去多半是风控没放行，留着满负荷首页只会更慢。 */

    private void scheduleQuiet() {
        quietTries = 0;
        ui.removeCallbacks(quietTask);
        ui.postDelayed(quietTask, 500);
    }

    private final Runnable quietTask = new Runnable() {
        @Override public void run() {
            if (web == null || quieted || !ready) return;
            quietTries++;
            readUifid();
            if (!uifid.isEmpty() || quietTries > 40) {
                quieted = true;
                try { web.stopLoading(); } catch (Throwable ignored) { }
                /* UIFID 已落地（或等满 20s）：再冻掉 SPA 的定时器/rAF/动画/媒体。
                   断粮只停网络重试，SPA 还有定时器驱动的轮询（cookie 轮询等）在烧
                   共用主线程；冻结后页内只剩我们注入的 fetch 能跑。 */
                try { web.evaluateJavascript(freezeJs(), null); } catch (Throwable ignored) { }
                android.util.Log.i("DyWorker", "quiet tries=" + quietTries
                        + " uifid=" + (uifid.isEmpty() ? "MISS" : "ok")
                        + " t=" + android.os.SystemClock.elapsedRealtime());
                return;
            }
            ui.postDelayed(quietTask, 500);
        }
    };

    /** 只刷新 UIFID 缓存，不打日志（quiet 轮询每 500ms 一次，别刷屏）。 */
    private void readUifid() {
        try {
            String c = CookieManager.getInstance().getCookie(DouyinWeb.SITE);
            if (c == null) return;
            for (String p : c.split(";")) {
                String s = p.trim();
                if (s.startsWith("UIFID=") && s.length() > 6) { uifid = s.substring(6); return; }
            }
        } catch (Throwable ignored) { }
    }

    /** 只打名字不打值：排查 UIFID 这类风控 cookie 有没有落地。顺带缓存 UIFID 值。 */
    private void logCookieNames() {
        try {
            String c = CookieManager.getInstance().getCookie(DouyinWeb.SITE);
            if (c == null || c.isEmpty()) return;
            StringBuilder n = new StringBuilder();
            for (String p : c.split(";")) {
                String k = p.split("=")[0].trim();
                if (!k.isEmpty()) n.append(k).append(' ');
                if ("UIFID".equals(k) && p.indexOf('=') >= 0) {
                    uifid = p.substring(p.indexOf('=') + 1).trim();
                }
            }
            android.util.Log.i("DyWorker", "cookies=" + n);
        } catch (Throwable ignored) { }
    }

    private void flushQueue() {
        java.util.List<String[]> copy;
        synchronized (waitQueue) {
            copy = new java.util.ArrayList<String[]>(waitQueue);
            waitQueue.clear();
        }
        if (copy.isEmpty()) return;
        wake();
        for (String[] pair : copy) {
            if (web != null) {
                injected.add(pair[0]);
                web.evaluateJavascript(pair[1], null);
            }
        }
    }

    /* ==================== 空闲休眠 / 宿主生命周期 ==================== */

    /** 请求都回来后歇 1.5s 再睡：连着翻页/取地址时不必反复醒。 */
    private void scheduleIdlePause() {
        ui.removeCallbacks(idlePauseTask);
        ui.postDelayed(idlePauseTask, 1500);
    }

    private final Runnable idlePauseTask = new Runnable() {
        @Override public void run() {
            if (web == null || !pending.isEmpty() || idlePaused) return;
            idlePaused = true;
            try { web.onPause(); } catch (Throwable ignored) { }
        }
    };

    /** 要发 JS 前先醒过来（onPause 会停渲染/动画，醒来才保证页内环境完整）。 */
    private void wake() {
        ui.removeCallbacks(idlePauseTask);
        if (web != null && idlePaused && !hostPaused) {
            idlePaused = false;
            try { web.onResume(); } catch (Throwable ignored) { }
        }
    }

    /** 宿主退后台：签名通道跟着睡，不再和前台应用抢资源。 */
    public void hostPause() {
        ui.post(new Runnable() {
            @Override public void run() {
                hostPaused = true;
                ui.removeCallbacks(idlePauseTask);
                if (web != null && !idlePaused) {
                    idlePaused = true;
                    try { web.onPause(); } catch (Throwable ignored) { }
                }
            }
        });
    }

    /** 宿主回前台：只摘后台标记，页面继续睡到下一次 fetch 再醒。 */
    public void hostResume() {
        ui.post(new Runnable() {
            @Override public void run() { hostPaused = false; }
        });
    }

    /* ==================== 资源拦截：只要签名，不要首页内容 ==================== */

    /**
     * 该请求是否拦下。放行原则：主文档（调用方已排除）、签名相关 JS、我们自己的四个
     * 收藏/详情接口、mssdk 等安全域；拦下：图片/视频/字体/CSS 与首页信息流、遥测。
     * 注意 lf-douyin-pc-web.douyinstatic.com 承载页面 JS bundle，不能按 host 拦。
     */
    static boolean blocked(String rawUrl) {
        if (rawUrl == null) return false;
        String url = rawUrl.toLowerCase();
        int q = url.indexOf('?');
        String base = q >= 0 ? url.substring(0, q) : url;

        /* 我们自己要用的接口，永远放行（先于一切拦截规则）。
           注意 mix/listcollection 与 mix/aweme 也在这里：下面按 "/aweme/v1/web/mix" 前缀拦
           首页信息流时会把它们一起带走，实机实测（2026-11-27）合集请求就是这样拿到空响应的。 */
        if (base.contains("/aweme/v1/web/aweme/listcollection")
                || base.contains("/aweme/v1/web/collects/list")
                || base.contains("/aweme/v1/web/collects/video/list")
                || base.contains("/aweme/v1/web/mix/listcollection")
                || base.contains("/aweme/v1/web/mix/aweme")
                || base.contains("/aweme/v1/web/aweme/detail")
                || base.contains("/aweme/v1/web/user/profile/self")) {
            return false;
        }

        /* 静态重物：图片 / 视频 / 音频 / 字体 / 样式。签名不依赖它们。 */
        if (base.endsWith(".jpg") || base.endsWith(".jpeg") || base.endsWith(".png")
                || base.endsWith(".webp") || base.endsWith(".gif") || base.endsWith(".avif")
                || base.endsWith(".heic") || base.endsWith(".ico") || base.endsWith(".svg")
                || base.endsWith(".mp4") || base.endsWith(".m4s") || base.endsWith(".m3u8")
                || base.endsWith(".flv") || base.endsWith(".mp3") || base.endsWith(".m4a")
                || base.endsWith(".aac") || base.endsWith(".woff") || base.endsWith(".woff2")
                || base.endsWith(".ttf") || base.endsWith(".otf") || base.endsWith(".css")) {
            return true;
        }

        /* 媒体/图片 CDN（视频分片、封面、头像）。 */
        if (url.contains("douyinvod.com") || url.contains("douyinpic.com")
                || url.contains("byteimg.com") || url.contains("ixigua.com")
                || url.contains("zjcdn.com") || url.contains("volcvod.com")
                || url.contains("volccdn.com")) {
            return true;
        }

        /* 风控 SDK（secsdk / Argus）的配置与上报端点在 zijieapi.com 上，比如
           mon.zijieapi.com/monitor_web/settings/browser-settings?bid=uc_secure_sdk。
           它们体量很小，但少了它 UIFID 注册不起来 —— 而「指定收藏夹」接口
           (collects/video/list) 会直接回 Blocked by ArgusSecurityPlugin Uifid Not Found。
           所以这里整体放行监控/安全域，遥测那点流量不值得用功能去换。 */
        if (url.contains("zijieapi.com") || url.contains("snssdk.com")
                || url.contains("bytegoofy.com") || url.contains("ibytedtos.com")) {
            return false;
        }

        /* 首页信息流 / 推荐 / 遥测：空壳页面用不上，还最耗 CPU 和带宽。
           只拦确认无关的，其余（含 mssdk / secsdk / passport）一律放行，别伤签名。
           注意 tab/feed 不在拦截名单里：实测「指定收藏夹」接口要求 UIFID，而 UIFID
           是 secsdk 在第一笔信息流请求后才注册完成的，拦了它收藏夹就永远 403。 */
        if (base.contains("/aweme/v1/web/related") || base.contains("/aweme/v1/web/hot/search")
                || base.contains("/aweme/v1/web/comment") || base.contains("/aweme/v1/web/aweme/post")
                || base.contains("/aweme/v1/web/general/search") || base.contains("/aweme/v1/web/search")
                || base.contains("/aweme/v1/web/seo") || base.contains("/aweme/v1/web/follow")
                || base.contains("/aweme/v1/web/mix") || base.contains("/aweme/v1/web/music")
                || base.contains("/aweme/v1/web/challenge") || base.contains("/aweme/v1/web/danmaku")
                || base.contains("/aweme/v1/web/ecom") || base.contains("/aweme/v1/web/hotspot")
                || base.contains("/aweme/v1/web/im/")) {
            return true;
        }
        return false;
    }

    /* ==================== 断粮 + 冻结：把共用主线程还给主界面 ====================
       WebView 关站点隔离时，本 1×1 页与主界面页共用一个渲染主线程。抖音首页 SPA
       对着被拦的空响应会无限重试、secsdk 还有定时器轮询，剖面里 CrRendererMain
       常年 70~100%，主界面所有交互（尤其加字幕后）排在它后面卡（2026-11-28 实锤）。
       对策两层：① 就绪即断粮——页内 fetch/XHR 只放行我们自己的接口与安全域，
       其余请求挂起不结算，SPA 的重试循环没有燃料自然停；② UIFID 落地后冻结——
       清掉全部已排定时器并把 setTimeout/setInterval/rAF 换空操作，媒体卸载、动画取消。
       签名链不受影响：acrawler 钩子在断粮包装之内，我们的白名单请求照常补签；
       注入脚本自己的定时器走 __gimeST 私有通道（见 DyFetchScript）。 */

    /** 断粮：只留我们的接口 + 风控安全域，其余 fetch/XHR 永不结算。 */
    private static String starveJs() {
        return "(function(){try{"
                + "if(window.__gimeStarved)return 'already';window.__gimeStarved=1;"
                + "var allow=function(u){u=String(u||'');"
                + "return u.indexOf('/aweme/v1/web/aweme/listcollection')>=0"
                + "||u.indexOf('/aweme/v1/web/collects/list')>=0"
                + "||u.indexOf('/aweme/v1/web/collects/video/list')>=0"
                + "||u.indexOf('/aweme/v1/web/mix/listcollection')>=0"
                + "||u.indexOf('/aweme/v1/web/mix/aweme')>=0"
                + "||u.indexOf('/aweme/v1/web/aweme/detail')>=0"
                + "||u.indexOf('/aweme/v1/web/user/profile/self')>=0"
                + "||u.indexOf('zijieapi.com')>=0||u.indexOf('snssdk.com')>=0"
                + "||u.indexOf('bytegoofy.com')>=0||u.indexOf('ibytedtos.com')>=0;};"
                + "var rf=window.fetch;"
                + "window.fetch=function(u,o){var s=(typeof u==='string')?u:(u&&u.url)||'';"
                + "if(allow(s))return rf.apply(this,arguments);"
                + "return new Promise(function(){});};"
                + "var xo=XMLHttpRequest.prototype.open,xs=XMLHttpRequest.prototype.send;"
                + "XMLHttpRequest.prototype.open=function(m,u){this.__gimeU=String(u||'');return xo.apply(this,arguments);};"
                + "XMLHttpRequest.prototype.send=function(){if(allow(this.__gimeU))return xs.apply(this,arguments);};"
                + "return 'starved';}catch(e){return 'err:'+e;}})()";
    }

    /** 冻结：清已排定时器、空操作化定时器/rAF、卸载媒体、取消动画。 */
    private static String freezeJs() {
        return "(function(){try{"
                + "if(window.__gimeFrozen)return 'already';window.__gimeFrozen=1;"
                + "var w=window;"
                + "w.__gimeST=w.setTimeout.bind(w);w.__gimeSI=w.setInterval.bind(w);"
                + "var mx=w.__gimeST(function(){},0);if(mx>200000)mx=200000;"
                + "for(var i=1;i<=mx;i++){w.clearTimeout(i);w.clearInterval(i);}"
                + "w.setTimeout=function(){return 0;};w.setInterval=function(){return 0;};"
                + "if(w.requestAnimationFrame){w.__gimeRAF=w.requestAnimationFrame.bind(w);"
                + "w.requestAnimationFrame=function(){return 0;};w.cancelAnimationFrame=function(){};}"
                + "try{var ms=document.querySelectorAll('video,audio');"
                + "for(var j=0;j<ms.length;j++){ms[j].pause();ms[j].removeAttribute('src');"
                + "try{ms[j].load();}catch(_){}}}catch(_){}"
                + "try{if(document.getAnimations){var as=document.getAnimations();"
                + "for(var k=0;k<as.length;k++)as[k].cancel();}}catch(_){}"
                + "return 'frozen';}catch(e){return 'err:'+e;}})()";
    }

    /** 被拦的请求回 200 空体：接口类回 {} 让页面 JS 正常走完，静态类回空字节。 */
    private static WebResourceResponse emptyResponse(String path) {
        String p = path == null ? "" : path;
        if (p.contains("/aweme/") || p.contains("/web/") || p.contains("/applog")
                || p.contains("/monitor")) {
            return new WebResourceResponse("application/json", "utf-8",
                    new ByteArrayInputStream(new byte[]{'{', '}'}));
        }
        return new WebResourceResponse("text/plain", "utf-8",
                new ByteArrayInputStream(new byte[0]));
    }

    private static String fetchJs(String token, String url, String method, String body, String uifid) {
        return DyFetchScript.build(token, url, method, body, uifid);
    }

    /** 页面侧取消所有在飞的请求（换合集 / 离开抖音来源时调用）：
        大合集一页 1.4MB，用户已经走了就不该再下完；abort 后回调会走 fail 分支，
        页面按「这一页失败」收手，不会把已拿到的行撤掉。 */
    public void abortAll() {
        final WebView w = web;
        if (w == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override public void run() {
                try { w.evaluateJavascript(DyFetchScript.abortAll(), null); } catch (Throwable ignored) { }
            }
        });
    }

    /** 退出登录：销毁 WebView、清回调，绝不留旧会话给下一个账号。 */
    public void destroy() {
        activity.runOnUiThread(new Runnable() {
            @Override public void run() {
                ui.removeCallbacks(probeTask);
                ui.removeCallbacks(idlePauseTask);
                ui.removeCallbacks(quietTask);
                failInjected("destroy");
                pending.clear();
                synchronized (waitQueue) { waitQueue.clear(); }
                ready = false;
                idlePaused = false;
                quieted = false;
                if (web != null) {
                    try {
                        ViewGroup parent = (ViewGroup) web.getParent();
                        if (parent != null) parent.removeView(web);
                        web.stopLoading();
                        web.destroy();
                    } catch (Exception ignored) { }
                    web = null;
                }
            }
        });
    }

    private final class FetchBridge {
        @JavascriptInterface
        public void result(String token, String raw) {
            android.util.Log.i("DyWorker", "result " + token + " len=" + (raw == null ? 0 : raw.length())
                    + " t=" + android.os.SystemClock.elapsedRealtime());
            Callback cb = pending.remove(token);
            disarmWatchdog(token);
            injected.remove(token);
            if (cb != null) {
                try { cb.onResult(token, raw == null ? "" : raw); }
                catch (Throwable ignored) { }
            }
            /* 这一单完结了；没有在飞的请求就安排休眠（回 UI 线程判定）。 */
            ui.post(new Runnable() {
                @Override public void run() {
                    if (pending.isEmpty()) scheduleIdlePause();
                }
            });
        }
    }
}