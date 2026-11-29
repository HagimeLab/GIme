package com.fan.shuatiku;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 只绑 127.0.0.1 的播放流代理 —— B 站收藏夹功能的原生半边。
 *
 * <p>为什么非有它不可：2026-11-04 实测，B 站 CDN 拉流<b>同时</b>校验
 * {@code Referer} 与浏览器系 {@code User-Agent}，只带其中一个回 403；而
 * {@code <video src=直链>} 在 WebView 里既改不动 Origin 也塞不进 Referer。
 * 于是把「谁去拉流」换成原生：页面只看到一个本机回环地址，请求由这里带上
 * Referer / UA / Cookie 转发，并把 {@code Range} 原样透传（拖动进度条全靠它）。
 *
 * <p>顺带解决第二件事：直链带 {@code deadline}、几十分钟就废，而且 URL 里就编着
 * 会话身份。这两样都不该出现在页面手里 —— 页面拿到的是一个一次性编号，
 * 真地址只活在这张进程内的表里。
 *
 * <p>形状照 {@link McpServer}（同一个仓库里已有的回环服务），但语义完全不同：
 * 那边是 JSON-RPC 一问一答，这边是字节流转发，所以不共用端口，也不走它的口令。
 */
public final class BiliStream {

    public static final int PORT = 8766;
    /** 编号存活时间。直链本身就比这个短命，做长了也没意义。 */
    /** 播放票有效期：长视频要看两小时，过期只影响「新开的 Range」，一次访问就续期。 */
    static final long TTL_MS = 2 * 60 * 60 * 1000L;
    /** 同时在拉的上游条数上限：一次拖动会瞬发 12 个左右的 Range 请求，
        原来卡在 8 个，剩下 4 个要排队 50ms 轮询才拿到名额，体感就是「松手后停半秒」。
        放到 12 让它一次全进（每个都是短连接、上游本身就是 CDN 直链）。 */
    static final int MAX_ACTIVE = 12;
    /** 表里最多留多少个旧编号，超了就挤掉最老的（过期回收之外的兜底）。 */
    static final int MAX_TICKETS = 32;

    /* 播放流的两段超时：首包容忍 12s（弱网握手/首片慢是常态），
       开了头之后卡 60s 才算真断；断流缝合最多接 3 次。
       首包从 20s 收到 12s：坏节点/被限速的 CDN 早一点被判死，切备用节点，
       体感上「点了加载转圈」的时间短很多（连接超时也同步收到 5s）。 */
    static final int FIRST_BYTE_TIMEOUT_MS = 12000;
    static final int IDLE_TIMEOUT_MS = 60000;
    static final int CONNECT_TIMEOUT_MS = 5000;
    /** 并发名额满时最多排队这么久，再回 503。 */
    static final long MAX_WAIT_MS = 3000L;
    /** 中途断流后按已写字节续 Range 的次数上限。 */
    static final int RESUME_RETRIES = 3;

    /** 观看诊断：每次 Range 打一行（上游码 / 头耗时 / 主机）。查「拖动后转圈」靠它。 */
    static final boolean DEBUG_LOG = true;

    private static final int MAX_HEAD = 8 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 15000;
    private static final String TAG = "GImeBili";

    /**
     * 允许代理的主机后缀。
     *
     * <p>这张表的职责不是「判 URL 是不是 B 站的」（URL 只可能来自
     * {@link BiliWeb#play} 的上游响应，页面碰不到），而是「万一有 bug，
     * 这台回环服务也不许变成任意 HTTP 代理」。所以宁可窄：
     * 哪天 B 站换了 CDN，这里会明确报「不在允许的主机里」，而不是悄悄放行。
     */
    private static final String[] ALLOW_SUFFIXES = {
            ".bilivideo.com",
            ".bilivideo.cn",
            ".mcdn.bilivideo.cn",
            ".bilibili.com",
            ".hdslb.com",
            // 2026-11-04 playurl 实际给出的边缘节点就是这一族
            ".mountaintoys.cn",
    };

    /**
     * 抖音播放允许的主机后缀。play_addr 是 www.douyin.com/aweme/v1/play/ 重定向器，
     * 302 跳到 CDN（douyinvod / zjcdn 等）。宁可窄：换 CDN 时明确报错而非悄悄放行。
     */
    private static final String[] DY_ALLOW_SUFFIXES = {
            ".douyin.com",
            ".douyinvod.com",
            ".zjcdn.com",
            ".snssdk.com",
            ".ixigua.com",
            ".bytecdn.cn",
            ".douyinstatic.com",
            ".pstatp.com",
    };

    /** 取当前 cookie 的口子，由 {@code MainActivity.Bridge} 在启动时接上。 */
    public interface CookieSource { String cookie(); }

    private static volatile CookieSource cookies = new CookieSource() {
        @Override public String cookie() { return ""; }
    };

    /** 抖音整串 cookie 的口子（与 B 站分开，互不串号）。 */
    private static volatile CookieSource dyCookies = new CookieSource() {
        @Override public String cookie() { return ""; }
    };

    private static final class Ticket {
        /**
         * 当前优先连的上游地址。抖音的 play_addr 是 302 重定向器，第一次 Range 走完
         * 重定向链后这里被换成最终 CDN 直链（{@link #origin} 留作回退），
         * 之后每个 Range 都省一次 302 往返 —— 起播/拖动都要好几十个 Range。
         */
        volatile String url;
        final String origin;          // 发票时给的地址（重定向器）；替身失败时回退
        final String source;          // "bili" | "dy" | "local"（local 时 url 是私有文件绝对路径）
        volatile String[] alts;       // 备用 CDN（dy 用）：主节点失效/受限时逐个退避
        volatile long at;
        Ticket(String url, String source) { this(url, source, null); }
        Ticket(String url, String source, String[] alts) {
            this.url = url;
            this.origin = url;
            this.source = source == null ? "bili" : source;
            this.alts = alts;
            this.at = System.currentTimeMillis();
        }
        boolean alive() { return System.currentTimeMillis() - at < TTL_MS; }
        /** 每被用一次就续期：播了两小时后拖进度条不会突然 410。 */
        void touch() { at = System.currentTimeMillis(); }
    }

    /** 访问序 LinkedHashMap：正在播的编号不会被最久没碰的挤掉。 */
    private static final LinkedHashMap<String, Ticket> TICKETS =
            new LinkedHashMap<String, Ticket>(16, 0.75f, true);

    private static final AtomicInteger ACTIVE = new AtomicInteger();
    private static volatile ServerSocket server;
    private static volatile boolean running;
    private static volatile String error = "";

    private BiliStream() { }

    public static void setCookieSource(CookieSource s) {
        if (s != null) cookies = s;
    }

    public static void setDyCookieSource(CookieSource s) {
        if (s != null) dyCookies = s;
    }

    /**
     * 按票的来源与目标主机决定上游请求头。
     * B 站：Referer + UA + cookie（CDN 两个都校验）。
     * 抖音：UA + Referer 恒带；cookie 只给 douyin.com 域（play 重定向器），
     * 跳到的 CDN 域不带 cookie —— 不需要，也不该把会话外泄给 CDN。
     */
    static Map<String, String> upHeaders(String source, String url) {
        if ("dy".equals(source)) {
            Map<String, String> h = new LinkedHashMap<String, String>();
            h.put("User-Agent", DouyinWeb.UA);
            h.put("Referer", DouyinWeb.REFERER);
            h.put("Accept", "*/*");
            String host = hostOf(url).toLowerCase(Locale.US);
            if (host.equals("www.douyin.com") || host.endsWith(".douyin.com")) {
                String c = dyCookies.cookie();
                if (c != null && !c.trim().isEmpty()) h.put("Cookie", c.trim());
            }
            return h;
        }
        return BiliWeb.headers(cookies.cookie());
    }

    public static boolean isRunning() { return running; }
    public static String error() { return error; }

    /** 号发出去多少个（诊断用：拖动进度条时这里会跳）。 */
    public static int openCount() { return ACTIVE.get(); }

    /**
     * 为一个播放地址发一个编号，返回页面可以直接塞进 {@code <video src>} 的地址。
     *
     * <p>启动是惰性的：没看过收藏夹的人不会多一个监听端口。
     */
    public static String issue(String url) throws IOException {
        return issue(url, "bili");
    }

    /** 带来源的发票：bili 走 /bili/，dy 走 /dy/，白名单与请求头按来源分开。 */
    public static String issue(String url, String source) throws IOException {
        return issue(url, source, null);
    }

    /** 带备用地址的发票：主 CDN 连不上/回 403/404 时，代理在写响应头之前逐个换备用节点。 */
    public static String issue(String url, String source, String[] alts) throws IOException {
        String src = "dy".equals(source) ? "dy" : "bili";
        String host = hostOf(url);
        if (!allowed(url, host, src)) throw new IOException("播放地址不在允许的主机里：" + host);
        java.util.List<String> ok = new java.util.ArrayList<String>();
        if (alts != null) {
            for (String a : alts) {
                if (a == null || a.isEmpty() || a.equals(url)) continue;
                if (allowed(a, hostOf(a), src)) ok.add(a);
            }
        }
        ensureStarted();
        String token = McpServer.randomHex(16);
        synchronized (TICKETS) {
            pruneLocked();
            TICKETS.put(token, new Ticket(url, src, ok.toArray(new String[0])));
            if (TICKETS.size() > MAX_TICKETS) {
                java.util.Iterator<String> it = TICKETS.keySet().iterator();
                while (it.hasNext() && TICKETS.size() > MAX_TICKETS) {
                    it.next();
                    it.remove();
                }
            }
        }
        return "http://127.0.0.1:" + PORT + "/" + src + "/" + token + ".mp4";
    }

    /**
     * 本地视频发编号：url 位置存私有目录里的绝对路径（source=local），不校验主机白名单
     * （根本没有上游）。与在线票同一张表、同一套 TTL / 淘汰；serve() 见到 local 就走
     * 本地文件 Range 分支。页面拿到的地址形状与 B 站 / 抖音完全一致。
     */
    public static String issueLocal(String path) throws IOException {
        if (path == null || path.isEmpty()) throw new IOException("本地文件路径为空");
        ensureStarted();
        String token = McpServer.randomHex(16);
        synchronized (TICKETS) {
            pruneLocked();
            TICKETS.put(token, new Ticket(path, "local"));
            if (TICKETS.size() > MAX_TICKETS) {
                java.util.Iterator<String> it = TICKETS.keySet().iterator();
                while (it.hasNext() && TICKETS.size() > MAX_TICKETS) {
                    it.next();
                    it.remove();
                }
            }
        }
        return "http://127.0.0.1:" + PORT + "/local/" + token + ".mp4";
    }

    /** 删本地视频时撤掉指向它的票：正在播的连接读完当前段即止，新请求 404。 */
    public static void revokeLocalPath(String path) {
        if (path == null) return;
        synchronized (TICKETS) {
            java.util.Iterator<Map.Entry<String, Ticket>> it = TICKETS.entrySet().iterator();
            while (it.hasNext()) {
                Ticket t = it.next().getValue();
                if ("local".equals(t.source) && path.equals(t.url)) it.remove();
            }
        }
    }

    /** 退出登录：编号全清，正在放的这一路自然断，但绝不留旧地址给下一个会话。 */
    public static void revokeAll() {
        synchronized (TICKETS) { TICKETS.clear(); }
    }

    /** 只回收某一来源的票（抖音退出不动 B 站正在播的流）。 */
    public static void revokeDy() {
        synchronized (TICKETS) {
            java.util.Iterator<Map.Entry<String, Ticket>> it = TICKETS.entrySet().iterator();
            while (it.hasNext()) {
                if ("dy".equals(it.next().getValue().source)) it.remove();
            }
        }
    }

    public static synchronized void stop() {
        running = false;
        ServerSocket ss = server;
        server = null;
        if (ss != null) {
            try { ss.close(); } catch (Exception ignored) { }
        }
    }

    private static synchronized void ensureStarted() throws IOException {
        if (running && server != null) return;
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 16);
        server = ss;
        running = true;
        error = "";
        Thread t = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "gime-bili");
        t.setDaemon(true);
        t.start();
    }

    private static void acceptLoop() {
        while (running) {
            ServerSocket ss = server;
            if (ss == null) break;
            try {
                final Socket sock = ss.accept();
                Thread t = new Thread(new Runnable() {
                    @Override public void run() { serve(sock); }
                }, "gime-bili-conn");
                t.setDaemon(true);
                t.start();
            } catch (Exception e) {
                if (ss.isClosed() || !running) break;
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
        }
    }

    /**
     * 416 原样透传给播放器。
     *
     * <p>播放器（Chromium 的多媒体栈）在开播前和拖动时会主动发越界 Range 试探
     * 可 seek 的最大位置，期望拿到 {@code Content-Range: bytes *}{@code /总长}。
     * 以前这里把它当节点故障去换备用重试，重试全失败后回 502 —— 播放器既拿不到
     * 总长，又得重来一轮，"拖动后转圈很久"里有它一份。
     */
    private static void passRangeMiss(OutputStream out, HttpNet.Conn up) throws IOException {
        String cr = up.header("Content-Range");
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 416 Range Not Satisfiable\r\n");
        if (cr != null && !cr.isEmpty()) sb.append("Content-Range: ").append(cr).append("\r\n");
        sb.append("Accept-Ranges: bytes\r\n");
        sb.append("Content-Length: 0\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * 记住 302 之后的最终 CDN 直链：后一个 Range 直接从 CDN 拉，省一次重定向往返。
     *
     * <p>抖音 play_addr 指向 {@code www.douyin.com/aweme/v1/play/}（要带 cookie、可能过
     * 风控线路），每跳一次 302 都要多一个 RTT。一次播放/一次拖动会发几十个 Range，
     * 全都重新走 302 是纯浪费。这里换成直链，并且把原地址与其它备用节点留在
     * {@link Ticket#alts} 里 —— 直链过期时还能退回去。
     *
     * @return 可用来替代本次连接地址的最终直链；没有变化返回 null。
     */
    private static String rememberFinal(String token, String used, HttpNet.Conn up, String source) {
        if (!"dy".equals(source)) return null;   /* B 站给的就是终址，本就没有这层 */
        String fu;
        try { fu = up.finalUrl(); } catch (Throwable t) { return null; }
        if (fu == null || fu.isEmpty() || fu.equals(used)) return null;
        if (!allowed(fu, hostOf(fu), source)) return null;
        synchronized (TICKETS) {
            Ticket t = TICKETS.get(token);
            if (t == null) return fu;
            java.util.List<String> back = new java.util.ArrayList<String>();
            back.add(t.origin);
            if (!back.contains(used)) back.add(used);
            String[] old = t.alts;
            if (old != null) {
                for (String a : old) if (a != null && !a.isEmpty() && !back.contains(a)) back.add(a);
            }
            back.remove(fu);
            String[] arr = back.toArray(new String[0]);
            t.alts = arr;
            t.url = fu;
            return fu;
        }
    }

    private static void serve(Socket sock) {
        HttpNet.Conn up = null;
        OutputStream out = null;
        boolean headSent = false;
        try {
            /* 这里只读请求头，一次写完就进转发；给足时间，别在慢网络下把
               一次正常的请求读断（读超时会让 serve 直接退出，播放器就卡在加载态）。 */
            CLIENT_GONE.remove();
            sock.setSoTimeout(SOCKET_TIMEOUT_MS);
            try { sock.setTcpNoDelay(true); } catch (Exception ignored) { }
            /* 发送缓冲加大：高 RTT 链路上小窗口会把「本地代理 → 播放器」这一段卡成瓶颈 */
            try { sock.setSendBufferSize(256 * 1024); } catch (Exception ignored) { }
            InputStream in = sock.getInputStream();
            out = sock.getOutputStream();
            String head = readHead(in);
            if (head == null) return;

            String[] lines = head.split("\r\n");
            String[] start = lines.length == 0 ? new String[0] : lines[0].split(" ");
            if (start.length < 2) { plain(out, 400, "bad request line"); return; }
            String method = start[0].toUpperCase(Locale.US);
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                plain(out, 405, "GET or HEAD only");
                return;
            }

            Map<String, String> h = new LinkedHashMap<String, String>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) h.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US),
                                  lines[i].substring(c + 1).trim());
            }

            String token = tokenOf(start[1]);
            if (token == null) { plain(out, 404, "no such stream"); return; }
            String url;
            String source;
            String[] alts;
            synchronized (TICKETS) {
                Ticket t = TICKETS.get(token);
                if (t == null) { plain(out, 404, "no such stream"); return; }
                if (!t.alive()) { plain(out, 410, "link expired"); return; }
                t.touch();
                url = t.url;
                source = t.source;
                alts = t.alts;
            }

            /* 播放器拖进度条会瞬发好几个 Range（实测 12 个并发里 4 个被 503 挡掉，
               播放器只能报错重试）。超限就先排队，等不到才回 503。 */
            if (!acquireSlot(MAX_WAIT_MS)) {
                plain(out, 503, "too many concurrent streams");
                return;
            }
            try {
                String range = h.get("range");
                /* 本地视频：没有上游，直接按 Range 读私有文件。头与字节都由 serveLocal
                   自己写（含 404 / 416），写完即返回，不走下面的连上游 / 缝合逻辑。 */
                if ("local".equals(source)) {
                    serveLocal(out, method, url, range);
                    headSent = true;
                    return;
                }
                long cliStart = rangeStart(range);
                long cliEnd = rangeEnd(range);
                long t00 = System.currentTimeMillis();
                Exception last = null;
                /* 阶段一：连上游、拿响应头。还没写给播放器，整条可以重来。
                   主节点失败（连不上 / 403 / 404 / 410）就换备用 CDN 再试——
                   抖音个别作品在某个边缘节点上失效或受限，url_list 里其余节点往往还是好的。 */
                java.util.List<String> cand = new java.util.ArrayList<String>();
                cand.add(url);
                if (alts != null) {
                    for (String a : alts) if (a != null && !a.isEmpty() && !cand.contains(a)) cand.add(a);
                }
                for (int ci = 0; ci < cand.size() && up == null; ci++) {
                    String cu = cand.get(ci);
                    for (int attempt = 0; attempt < 2; attempt++) {
                        Map<String, String> up1 = upHeaders(source, cu);
                        if (range != null && !range.isEmpty()) up1.put("Range", range);
                        try {
                            up = HttpNet.open(new HttpNet.Request(cu, method, up1, null,
                                    CONNECT_TIMEOUT_MS, FIRST_BYTE_TIMEOUT_MS, IDLE_TIMEOUT_MS, null));
                            int code = up.code();
                            /* 416 = 客户端要的范围超出文件尾。这不是节点故障，是播放器在
                               探测/校准可 seek 范围，必须原样透传 —— 以前当成失败去换节点重试，
                               白等 5s×2×候选，最后回 502，播放器只能报错重来。 */
                            if (code == 416) {
                                passRangeMiss(out, up);
                                headSent = true;
                                return;
                            }
                            if (code != 200 && code != 206) {
                                last = new IOException("upstream " + code);
                                closeQuietly(up);
                                up = null;
                                continue;
                            }
                            last = null;
                            url = cu;      /* 后续断流缝合用真正连上的这个节点 */
                            String fu = rememberFinal(token, cu, up, source);
                            if (fu != null) url = fu;   /* 缝合也直连 CDN，不再过 302 */
                            break;
                        } catch (Exception pe) {
                            last = pe;
                            closeQuietly(up);
                            up = null;
                        }
                    }
                }
                if (up == null) throw last;
                if (DEBUG_LOG) {
                    System.err.println("[GImeBili] " + source + " range=" + range + " up=" + up.code()
                            + " head=" + (System.currentTimeMillis() - t00) + "ms host=" + hostOf(url));
                }

                long need = writeHead(out, up, method, cliStart);
                headSent = true;   /* 响应头已写给播放器（含 writeHead 内部的 502），不能再写第二个头 */
                if (need > 0 && !"HEAD".equals(method)) {
                    /* 阶段二：吐字节。中途断流时按「已写字节」续 Range 缝合，
                       播放器完全无感，也不用整段重下。 */
                    long absStart = upstreamStart(up, cliStart);
                    long wrote = 0;
                    int fails = 0;
                    /* 上游停滞看门狗：暂停很久再播时，那条挂了十几分钟的上游 TCP
                       可能已经被 CDN 半回收（不 FIN 也不给数据）。以前只能等 60s 空闲
                       超时才换节点，体感就是「恢复播放后画面一顿一顿地爬」。
                       这里区分「客户端不读（写阻塞）」与「上游不给数据」：
                       - 正在写给socket = 客户端在消费，记一次心跳；
                       - 不在写却 4 秒没拿到新数据 = 上游卡住，直接 abort 触发缝合重连。 */
                    final java.util.concurrent.atomic.AtomicReference<HttpNet.Conn> curUp =
                            new java.util.concurrent.atomic.AtomicReference<HttpNet.Conn>(up);
                    final java.util.concurrent.atomic.AtomicLong lastData =
                            new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
                    final java.util.concurrent.atomic.AtomicBoolean busy =
                            new java.util.concurrent.atomic.AtomicBoolean(false);
                    java.util.concurrent.ScheduledFuture<?> stallJob = STALL.scheduleAtFixedRate(
                            new Runnable() {
                                @Override public void run() {
                                    HttpNet.Conn c = curUp.get();
                                    if (c == null) return;
                                    long now = System.currentTimeMillis();
                                    if (busy.get()) {          /* 正卡在写 socket：客户端不读，不是上游问题 */
                                        lastData.set(now);
                                        return;
                                    }
                                    if (now - lastData.get() > STALL_MS) {
                                        lastData.set(now);
                                        if (DEBUG_LOG) System.err.println("[GImeBili] stall -> abort upstream");
                                        try { c.abort(); } catch (Throwable ignored) { }
                                    }
                                }
                            }, 1000, 1000, java.util.concurrent.TimeUnit.MILLISECONDS);
                    try {
                    while (wrote < need) {
                        /* 进度必须由 pump 回传：抛异常时调用方拿不到返回值，
                           少了这一份就会把断点算成 0，续流从头发、数据整段错位。 */
                        long[] prog = new long[1];
                        try {
                            pump(out, up, need - wrote, prog, lastData, busy);
                            wrote += prog[0];
                            if (prog[0] <= 0) break;       /* 上游正常结束但没给满 */
                        } catch (IOException e) {
                            wrote += prog[0];              /* 已经写给播放器的那部分要算数 */
                            if (clientGone()) break;       /* 播放器自己走了，别再连上游 */
                            last = e;
                        }
                        if (wrote >= need) break;
                        if (++fails > RESUME_RETRIES) break;
                        try {
                            Thread.sleep(200L * fails);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        long from = absStart + wrote;
                        Map<String, String> h2 = upHeaders(source, url);
                        h2.put("Range", "bytes=" + from + (cliEnd > 0 ? "-" + cliEnd : "-"));
                        closeQuietly(up);
                        try {
                            up = HttpNet.open(new HttpNet.Request(url, method, h2, null,
                                    CONNECT_TIMEOUT_MS, FIRST_BYTE_TIMEOUT_MS, IDLE_TIMEOUT_MS, null));
                            curUp.set(up);
                            lastData.set(System.currentTimeMillis());
                        } catch (Exception e) {
                            up = null;
                            break;
                        }
                        if (up.code() != 206) break;
                        /* 起点对不上的话（CDN 回了别的区间）宁可放弃缝合，
                           也别把错位的数据接着往播放器里灌。 */
                        if (upstreamStart(up, from) != from) break;
                    }
                    } finally {
                        curUp.set(null);
                        try { stallJob.cancel(false); } catch (Throwable ignored) { }
                    }
                    if (DEBUG_LOG && wrote > 0) {
                        long ms = Math.max(1, System.currentTimeMillis() - t00);
                        System.err.println("[GImeBili] bytes " + wrote + "/" + need + " in " + ms
                                + "ms (" + (wrote / ms) + "KB/s)");
                    }
                    if (last != null && wrote < need && !clientGone()) throw last;
                }
            } finally {
                ACTIVE.decrementAndGet();
            }
        } catch (Exception e) {
            /* 头还没写给播放器（阶段一连上游失败等）：给一个干净的 502，
               而不是直接掐连接让播放器只看到 connection reset、丢了诊断信息。
               头已写则不能再写第二个响应头；半截断开是常态，静默收尾。 */
            if (!headSent && out != null) {
                try { plain(out, 502, "upstream failed: " + e.getMessage()); } catch (Exception ignored) { }
            }
            if (running) androidFree(e);
        } finally {
            if (up != null) {
                try { up.abort(); } catch (Exception ignored) { }
                try { up.close(); } catch (Exception ignored) { }
            }
            try { sock.close(); } catch (Exception ignored) { }
        }
    }

    /** 异常只在「不是客户端先挂」时才有信息量；这里统一交给日志钩子，保持零 Android 依赖。 */
    private static void androidFree(Exception e) {
        System.err.println("[GImeBili] " + e.getClass().getSimpleName() + ": " + e.getMessage());
    }

    /**
     * 本地文件分支：按客户端 Range 读私有目录里的视频文件，写 200 / 206 给播放器。
     *
     * <p>与上游分支共用同一套响应头纪律（CORS 放行 Web Audio 实时字幕、no-store、
     * Connection: close）。文件不存在回 404、Range 越界回 416，都在写媒体头之前处理；
     * 头一旦写出，后续 IO 异常（播放器划走）静默收尾，不再写第二个头。
     */
    private static void serveLocal(OutputStream out, String method, String path, String range)
            throws IOException {
        java.io.File f = new java.io.File(path);
        if (!f.isFile()) { plain(out, 404, "no such local video"); return; }
        long total = f.length();
        long start = rangeStart(range);
        long end = rangeEnd(range);
        boolean partial = range != null && !range.isEmpty() && start >= 0;
        if (partial) {
            if (start >= total) { plain(out, 416, "range not satisfiable"); return; }
            if (end < 0 || end >= total) end = total - 1;
            if (end < start) end = start;
        } else {
            start = 0;
            end = total - 1;
        }
        long len = end - start + 1;
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(partial ? 206 : 200).append(' ')
          .append(reason(partial ? 206 : 200)).append("\r\n");
        sb.append("Content-Type: ").append(localType(path)).append("\r\n");
        sb.append("Content-Length: ").append(len).append("\r\n");
        if (partial) sb.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n");
        sb.append("Accept-Ranges: bytes\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
        if ("HEAD".equals(method) || len <= 0) return;
        java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r");
        try {
            raf.seek(start);
            byte[] buf = new byte[64 * 1024];
            long left = len;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                try {
                    out.write(buf, 0, n);
                } catch (IOException e) {
                    CLIENT_GONE.set(Boolean.TRUE);   /* 播放器自己走了（拖进度条/划走） */
                    return;
                }
                left -= n;
            }
            try { out.flush(); } catch (IOException e) { CLIENT_GONE.set(Boolean.TRUE); }
        } finally {
            try { raf.close(); } catch (Exception ignored) { }
        }
    }

    /** 本地容器类型：mp4/m4v 给 video/mp4，其余按容器给；WebView 解不了的自然报错。 */
    private static String localType(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".webm")) return "video/webm";
        if (p.endsWith(".mkv")) return "video/x-matroska";
        if (p.endsWith(".mov")) return "video/quicktime";
        if (p.endsWith(".3gp")) return "video/3gpp";
        if (p.endsWith(".ts")) return "video/mp2t";
        return "video/mp4";
    }

    /**
     * 把上游响应头写给播放器，返回本次响应的 Content-Length（拿不到时为 0）。
     *
     * <p>上游的头只透传这几个，其余一概不带 —— 特别是 transfer-encoding 与 set-cookie。
     */
    private static long writeHead(OutputStream out, HttpNet.Conn up, String method,
                                  long cliStart) throws IOException {
        int code = up.code();
        String type = pick(up, "content-type", "video/mp4");
        /* CDN 对 mp4 经常回 application/octet-stream，个别 <video> 会当成「不认识的类型」直接报
           MEDIA_ERR_SRC_NOT_SUPPORTED。这里是本机代理，内容只有一种，统一按 video/mp4 回。 */
        if (type == null || type.toLowerCase(Locale.US).contains("octet-stream")
                || type.toLowerCase(Locale.US).startsWith("text/")) type = "video/mp4";
        String len = pick(up, "content-length", null);
        String range = up.header("content-range");
        String acc = pick(up, "accept-ranges", "bytes");
        if (len == null) {
            // 没有长度就没法写 Content-Length，也就没法定位「拖到第几秒」；宁可明说
            plain(out, 502, "upstream gave no content length");
            return 0;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        sb.append("Content-Type: ").append(type).append("\r\n");
        sb.append("Content-Length: ").append(len).append("\r\n");
        if (range != null) sb.append("Content-Range: ").append(range).append("\r\n");
        sb.append("Accept-Ranges: ").append(acc).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        /* 页面用 Web Audio 抓 <video> 的采样做实时字幕：跨源媒体源不带 CORS 头时
           createMediaElementSource 会输出静音，这里必须显式放行。 */
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
        try {
            return Long.parseLong(len.trim());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * 从一个上游连接搬最多 limit 字节给播放器；返回实际搬了多少。
     *
     * <p>{@code prog[0]} 是「已经写给播放器的字节数」，中途抛异常时调用方靠它知道断在哪，
     * 所以每写一块就必须先更新它、再往下走。
     */
    /** 正在写给 socket（客户端在消费）时刷心跳，用来区分「客户端不读」与「上游卡住」。 */
    private static final long STALL_MS = 4000;
    private static final java.util.concurrent.ScheduledExecutorService STALL =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    new java.util.concurrent.ThreadFactory() {
                        @Override public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "gime-bili-stall");
                            t.setDaemon(true);
                            return t;
                        }
                    });

    private static long pump(OutputStream out, HttpNet.Conn up, long limit, long[] prog,
                             java.util.concurrent.atomic.AtomicLong lastData,
                             java.util.concurrent.atomic.AtomicBoolean busy)
            throws IOException {
        InputStream body = up.body();
        if (body == null) return 0;
        byte[] buf = new byte[64 * 1024];
        long got = 0;
        while (got < limit) {
            int n = body.read(buf);
            if (n <= 0) break;
            lastData.set(System.currentTimeMillis());
            int w = (int) Math.min(n, limit - got);
            busy.set(true);           /* 写 socket 可能被暂停的播放器卡住，这段时间不算上游无数据 */
            try {
                out.write(buf, 0, w);
            } catch (IOException e) {
                /* 写不出去是播放器先走了（拖进度条/划走页面），不是上游的问题 */
                CLIENT_GONE.set(Boolean.TRUE);
                throw e;
            } finally {
                busy.set(false);
            }
            lastData.set(System.currentTimeMillis());
            got += w;
            prog[0] = got;
        }
        try {
            out.flush();
        } catch (IOException e) {
            CLIENT_GONE.set(Boolean.TRUE);
            throw e;
        }
        return got;
    }

    /** 本次这类连接里，客户端是否已经断开（断开了就别再白连上游）。 */
    private static final ThreadLocal<Boolean> CLIENT_GONE = new ThreadLocal<Boolean>();

    private static boolean clientGone() {
        Boolean b = CLIENT_GONE.get();
        return b != null && b;
    }

    /** 拿并发名额：满了先等一会儿再回 503，避免播放器并发预读时直接报错。 */
    private static boolean acquireSlot(long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (true) {
            int n = ACTIVE.get();
            if (n < MAX_ACTIVE && ACTIVE.compareAndSet(n, n + 1)) return true;
            if (System.currentTimeMillis() >= deadline) return false;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** 客户端 Range 的起点；没有/不可解析返回 -1。 */
    static long rangeStart(String range) {
        if (range == null) return -1;
        int i = range.indexOf('=');
        if (i < 0) return -1;
        String s = range.substring(i + 1).trim();
        int dash = s.indexOf('-');
        if (dash < 0) return -1;
        try {
            String a = s.substring(0, dash).trim();
            return a.isEmpty() ? -1 : Long.parseLong(a);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 客户端 Range 的终点（含）；开放区间返回 -1。 */
    static long rangeEnd(String range) {
        if (range == null) return -1;
        int i = range.indexOf('=');
        if (i < 0) return -1;
        String s = range.substring(i + 1).trim();
        int dash = s.indexOf('-');
        if (dash < 0) return -1;
        try {
            String b = s.substring(dash + 1).trim();
            return b.isEmpty() ? -1 : Long.parseLong(b);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 上游这条响应的绝对起点（续流缝合时的基准）：优先 Content-Range，其次客户端 Range。 */
    static long upstreamStart(HttpNet.Conn up, long cliStart) {
        String cr = up.header("content-range");
        if (cr != null) {
            int i = cr.indexOf(' ');
            if (i >= 0) {
                int dash = cr.indexOf('-', i);
                if (dash > 0) {
                    try { return Long.parseLong(cr.substring(i + 1, dash).trim()); }
                    catch (Throwable ignored) { }
                }
            }
        }
        return up.code() == 206 && cliStart > 0 ? cliStart : 0;
    }

    private static void closeQuietly(HttpNet.Conn c) {
        if (c == null) return;
        try { c.abort(); } catch (Throwable ignored) { }
        try { c.close(); } catch (Throwable ignored) { }
    }

    private static String pick(HttpNet.Conn up, String name, String fallback) {
        String v = up.header(name);
        return v == null || v.isEmpty() ? fallback : v;
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 404: return "Not Found";
            case 403: return "Forbidden";
            case 410: return "Gone";
            case 416: return "Range Not Satisfiable";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return "Status";
        }
    }

    /** 认 {@code /bili/}、{@code /dy/}、{@code /local/} + {@code <32 hex>.mp4}；形状不对当没有这个流。 */
    static String tokenOf(String path) {
        if (path == null) return null;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        String prefix;
        if (path.startsWith("/bili/")) prefix = "/bili/";
        else if (path.startsWith("/dy/")) prefix = "/dy/";
        else if (path.startsWith("/local/")) prefix = "/local/";
        else return null;
        if (!path.endsWith(".mp4")) return null;
        String t = path.substring(prefix.length(), path.length() - ".mp4".length());
        if (t.length() != 32) return null;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return null;
        }
        return t;
    }

    /** 默认按 B 站白名单（保留旧签名，单测与既有调用不动）。 */
    static boolean allowed(String url, String host) {
        return allowed(url, host, "bili");
    }

    /** https + 主机落在对应来源的允许后缀里。两条都过才算允许。 */
    static boolean allowed(String url, String host, String source) {
        if (url == null || host == null) return false;
        String h = host.toLowerCase(Locale.US);
        if (!url.toLowerCase(Locale.US).startsWith("https://")) return false;
        String[] table = "dy".equals(source) ? DY_ALLOW_SUFFIXES : ALLOW_SUFFIXES;
        for (int i = 0; i < table.length; i++) {
            if (h.endsWith(table[i])) return true;
        }
        return false;
    }

    /** 取主机名（去端口、去用户信息）。手搓是因为不想为这一个动作引入 android.net.Uri。 */
    static String hostOf(String url) {
        if (url == null) return "";
        int s = url.indexOf("://");
        if (s < 0) return "";
        int e = s + 3;
        while (e < url.length() && url.charAt(e) != '/' && url.charAt(e) != '?'
                && url.charAt(e) != '#') e++;
        String host = url.substring(s + 3, e);
        int at = host.lastIndexOf('@');
        if (at >= 0) host = host.substring(at + 1);
        int colon = host.indexOf(':');
        if (colon >= 0) host = host.substring(0, colon);
        return host;
    }

    private static void pruneLocked() {
        java.util.Iterator<Map.Entry<String, Ticket>> it = TICKETS.entrySet().iterator();
        while (it.hasNext()) {
            if (!it.next().getValue().alive()) it.remove();
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            b.write(c);
            int n = b.size();
            if (n >= 4) {
                byte[] a = b.toByteArray();
                if (a[n - 4] == '\r' && a[n - 3] == '\n' && a[n - 2] == '\r' && a[n - 1] == '\n') {
                    return new String(a, 0, n - 4, StandardCharsets.ISO_8859_1);
                }
            }
            if (n > MAX_HEAD) return null;
        }
        return null;
    }

    private static void plain(OutputStream out, int code, String msg) throws IOException {
        byte[] b = msg.getBytes(StandardCharsets.UTF_8);
        String h = "HTTP/1.1 " + code + " " + reason(code) + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }
}
