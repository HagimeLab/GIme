package com.fan.shuatiku;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 外部 OpenAI 兼容接口的流式客户端（走用户自己的 API Key）。
 *
 * <p>和内置通道是两条完全不同的协议：
 * <ul>
 *   <li>{@link DeepSeekWeb} —— 目标站的私有 SSE 方言，要算 PoW、自己拆 fragment；</li>
 *   <li>本类 —— 标准 OpenAI {@code chat.completion.chunk}，eventsource 的
 *       {@code data: {...}} 一行一帧，末帧 {@code [DONE]}。</li>
 * </ul>
 *
 * <p>为什么要单独一个类：内置通道的流式是「原生解析 + 回抛给页面」，
 * 而这里也要做同样的事——否则 API Key 模式只能等整段返回，用户看到的是
 * 转圈半天然后突然蹦出一大坨字。
 */
final class OpenAiStream {

    private static final int CONNECT_TIMEOUT = 20000;
    /** 真正的「上游一直不说话」上限（原读超时语义，保留）。 */
    private static final int READ_TIMEOUT = 180000;
    /**
     * socket 读的单次等待。桌面 JDK 上 close / disconnect 都打断不了阻塞读，
     * 只能设小一点、每轮超时先看取消标记（数据不会丢：自己缓存半行）。
     * 安卓不走这条路——真机上 1.5s 读超时会把连接判死（见 {@link StreamCancel}），
     * 安卓用 180s 长读 + disconnect。
     */
    private static final int READ_POLL_MS = 1500;
    /** 跑在安卓运行时上：用长读 + disconnect 取消，而不是短线轮询。 */
    private static final boolean ON_ANDROID;
    static {
        boolean a = false;
        try { Class.forName("android.os.Build"); a = true; } catch (Throwable ignored) { }
        ON_ANDROID = a;
    }
    /** 实际 socket 读超时：安卓 180s（空闲即真超时），桌面 1.5s（当轮询用）。 */
    private static final int READ_WAIT_MS = ON_ANDROID ? READ_TIMEOUT : READ_POLL_MS;

    /** 回调：正文增量、思维链增量、结束原因、真实用量，以及工具调用增量。 */
    interface Listener {
        void onContent(String delta);
        void onReasoning(String delta);
        void onFinish(String reason);

        /**
         * 上游带回来的真实用量（prompt / completion tokens）。
         *
         * <p>开流时已经要了 {@code stream_options.include_usage}，但用量帧没有
         * {@code choices}，旧实现直接 continue 掉了，页面只能按字符数估。
         * 上下文预算、费用与诊断都靠这个数，必须完整透传。
         */
        default void onUsage(JSONObject usage) { }

        /**
         * 工具调用增量。上游按 index 分片推（arguments 是一截一截来的），
         * 所以这里只交分片，由调用方按 index 合并。
         */
        default void onToolCall(int index, String id, String name, String argsChunk) { }
    }

    /** 把连接与「中止器」交给调用方：用户点停止时才能真的掐断 socket。 */
    interface ConnBinder {
        void bind(HttpURLConnection c, Cancel cancel);
    }

    /** 中止一次正在进行的流读取。 */
    interface Cancel {
        void cancel();
    }

    /**
     * 流读取的中止器。
     *
     * <p>真机上不能靠 1.5s 的读超时来轮询取消：安卓的 HttpURLConnection 一旦
     * {@code SocketTimeoutException} 就把这条连接判死（实测空闲 1.5s 后上游就看到
     * 客户端断开），正常的长思考、首帧慢都会被误杀。所以安卓上改成「长读 +
     * 另起线程 disconnect」：正常读最多等 180s，用户点停止时由独立线程关连接，
     * 读循环随即以 IOException 收场（真机实测 0.4s 收场）。disconnect 放到独立
     * 线程是为了不让它卡住调用方（WebView 的 JS 桥线程）。
     *
     * <p>桌面 JDK 的阻塞读不认 disconnect（实测会一直挂到上游发完），所以桌面
     * 仍用 1.5s 读超时轮询取消；那只是跑单测的环境，不是发布目标。
     */
    static final class StreamCancel implements Cancel {
        private volatile boolean cancelled;
        private volatile HttpURLConnection conn;

        /** 连接建好后登记：取消时要能关掉它。 */
        void bind(HttpURLConnection c) { conn = c; }

        public void cancel() {
            cancelled = true;
            final HttpURLConnection c = conn;
            if (c == null) return;
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try { c.disconnect(); } catch (Throwable ignored) { }
                }
            }, "gime-chat-abort");
            t.setDaemon(true);
            t.start();
        }

        boolean isCancelled() { return cancelled; }
    }

    private OpenAiStream() {}

    /**
     * 发一次流式请求并边读边回调。
     *
     * @return 上游的 finish_reason（拿不到就返回 "stop"）
     */
    static String run(String url, String apiKey, String bodyJson, Listener listener) throws Exception {
        return run(url, apiKey, bodyJson, listener, null);
    }

    /**
     * 同 {@link #run(String, String, String, Listener)}，可把连接与中止器交出去。
     *
     * <p>绑定发生在 connect 之前；若调用方在此之前就点过停止，拿到中止器后立即
     * {@link Cancel#cancel()} 即可，这里的读循环会以 IOException 收场。
     */
    static String run(String url, String apiKey, String bodyJson, Listener listener,
                      ConnBinder binder) throws Exception {
        // 请求体加 stream:true，并让上游把 usage 一起带回来
        JSONObject body = new JSONObject(bodyJson);
        body.put("stream", true);
        try {
            JSONObject opts = body.optJSONObject("stream_options");
            if (opts == null) opts = new JSONObject();
            opts.put("include_usage", true);
            body.put("stream_options", opts);
        } catch (Exception ignored) { }

        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(CONNECT_TIMEOUT);
        c.setReadTimeout(READ_WAIT_MS);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "text/event-stream");
        if (apiKey != null && !apiKey.isEmpty()) {
            c.setRequestProperty("Authorization", "Bearer " + apiKey);
        }
        /* 连接刚建好（还没 connect）就交出去：用户点停止时另一端才能关掉输入流 */
        final StreamCancel cancel = new StreamCancel();
        /* 先登记连接：页面若在建连前就点停止，bind 之后 cancel 也能直接关掉它 */
        cancel.bind(c);
        if (binder != null) {
            try { binder.bind(c, cancel); } catch (Throwable ignored) { }
        }
        byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(b.length);
        String finish = "stop";
        try {
            OutputStream os = c.getOutputStream();
            try { os.write(b); } finally { os.close(); }

            int code = c.getResponseCode();
            String ct = c.getContentType();

            /* 上游不支持流式时会回 application/json 的完整响应（有些兼容实现如此）。
               这种情况要退回「一次性解析」，不能报错。 */
            if (code >= 400 || ct == null || ct.indexOf("event-stream") < 0) {
                /* 4xx/5xx 与「上游不认 stream」在这里汇合，必须分开处理。 */
                if (code >= 400) {
                    /* 踩过的坑：设了 Accept: text/event-stream + setFixedLengthStreamingMode
                       之后，HttpURLConnection 在 4xx 上会把 getErrorStream() 置空、
                       且 getInputStream() 抛 HttpRetryException —— 响应体根本拿不到。
                       所以错误体读不到时，退回「状态码 + 一句人话」，别把原始状态码
                       直接抛给用户（他看不懂，也不知道该改什么）。 */
                    String raw = "";
                    try { raw = readAll(c.getErrorStream(), cancel); } catch (Exception ignored) { }
                    String msg = raw.isEmpty() ? httpHint(code) : extractError(raw, code);
                    throw new ApiException(code, msg);
                }
                String raw = readAll(c.getInputStream(), cancel);
                // 非流式回包：整段解析后当作一次增量吐出去
                JSONObject one = new JSONObject(raw);
                JSONObject usage = one.optJSONObject("usage");
                if (usage != null) listener.onUsage(usage);
                JSONObject msg = one.optJSONArray("choices") == null ? null
                        : one.getJSONArray("choices").optJSONObject(0);
                JSONObject m = msg == null ? null : msg.optJSONObject("message");
                if (m != null) {
                    String reasoning = text(m, "reasoning_content");
                    if (!reasoning.isEmpty()) listener.onReasoning(reasoning);
                    String content = text(m, "content");
                    if (!content.isEmpty()) listener.onContent(content);
                    emitToolCalls(m.optJSONArray("tool_calls"), listener);
                }
                String fr = text(msg, "finish_reason");
                if (fr.isEmpty()) fr = "stop";
                listener.onFinish(fr);
                return fr;
            }

            InputStream stream = c.getInputStream();
            LineReader lr = new LineReader(stream, cancel);
            String line;
            while ((line = lr.next()) != null) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith(":")) continue;      // 空行/注释心跳
                if (!s.startsWith("data:")) continue;                // 只认 data 行
                String payload = s.substring(5).trim();
                if (payload.isEmpty()) continue;
                if ("[DONE]".equals(payload)) break;

                JSONObject o;
                try { o = new JSONObject(payload); } catch (Exception e) { continue; }

                // 有的实现把错误塞进流里
                JSONObject err = o.optJSONObject("error");
                if (err != null) {
                    throw new ApiException(0, err.optString("message", "upstream stream error"));
                }

                JSONArray choices = o.optJSONArray("choices");
                /* 用量帧没有 choices（include_usage 的收尾帧），以前在这里被丢掉，
                   于是 API Key 模式永远只能按字符数估 token。先收用量再判断正文。 */
                JSONObject usage = o.optJSONObject("usage");
                if (usage != null) listener.onUsage(usage);
                if (choices == null || choices.length() == 0) continue;
                JSONObject ch = choices.optJSONObject(0);
                if (ch == null) continue;

                // 标准增量在 delta；少数实现在首帧给 message，这里都兜一下
                JSONObject d = ch.optJSONObject("delta");
                if (d == null) d = ch.optJSONObject("message");
                if (d != null) {
                    String reasoning = text(d, "reasoning_content");
                    if (reasoning.isEmpty()) reasoning = text(d, "reasoning");
                    if (!reasoning.isEmpty()) listener.onReasoning(reasoning);
                    String content = text(d, "content");
                    if (!content.isEmpty()) listener.onContent(content);
                    emitToolCalls(d.optJSONArray("tool_calls"), listener);
                }
                String fr = ch.optString("finish_reason", "");
                if (!fr.isEmpty() && !"null".equals(fr)) finish = fr;
            }
        } finally {
            c.disconnect();
        }
        listener.onFinish(finish);
        return finish;
    }

    /**
     * 把一帧里的 tool_calls 逐条推给回调。流式帧里 arguments 是一截一截来的，
     * 所以这里不合并，只按上游给的 index 交出去。
     */
    private static void emitToolCalls(JSONArray arr, Listener listener) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            listener.onToolCall(t.has("index") ? t.optInt("index", i) : i,
                    text(t, "id"), fn == null ? "" : text(fn, "name"),
                    fn == null ? "" : text(fn, "arguments"));
        }
    }

    /**
     * 按 index 合并 {@code tool_calls} 分片，收口成 OpenAI 非流式的形状。
     *
     * <p>为什么要有这个类：上游把一次调用拆成「首帧给 id 和函数名、后面每帧只补一截
     * arguments」，不拼回去页面就只会看到「模型没回答」——真机报过一次，且只在
     * API Key 这条路上（内置通道是文本约定，本来就整段给）。
     */
    static final class ToolCalls {
        private final java.util.Map<Integer, JSONObject> by = new java.util.TreeMap<>();

        void add(int index, String id, String name, String argsChunk) {
            try {
                JSONObject call = by.get(index);
                if (call == null) call = new JSONObject().put("type", "function");
                if (id != null && !id.isEmpty() && call.optString("id").isEmpty()) call.put("id", id);
                JSONObject fn = call.optJSONObject("function");
                if (fn == null) fn = new JSONObject();
                /* 函数名只在首帧给一次，后面重复给的同一名字不能再拼上去，否则 name 变重复串 */
                if (fn.optString("name").isEmpty() && name != null && !name.isEmpty()) fn.put("name", name);
                String prev = fn.optString("arguments");
                String delta = argsChunk == null ? "" : argsChunk;
                String merged;
                /* 有的上游每帧把「到目前为止的全部 arguments」整段重发而不是增量：
                   此时 delta 以已累计内容开头（或完全相等），直接以它为准，不能叠加，
                   否则一次调用的参数会被拼成两份 JSON，页面解析工具调用直接失败。 */
                if (prev.isEmpty()) merged = delta;
                else if (delta.equals(prev) || delta.startsWith(prev)) merged = delta;
                else merged = prev + delta;
                fn.put("arguments", merged);
                by.put(index, call.put("function", fn));
            } catch (Exception ignored) {
                // 拼不动就少一条调用，不能让整条回复丢掉
            }
        }

        boolean isEmpty() { return by.isEmpty(); }

        JSONArray toArray() {
            JSONArray arr = new JSONArray();
            for (JSONObject c : by.values()) arr.put(c);
            return arr;
        }
    }

    /**
     * 取字符串字段，JSON null 当空串。
     *
     * <p>不能用 {@code optString(k, "")}：Android 的 org.json 在值显式为 null 时会返回
     * 字面量 "null"。流式首帧（只有 role）和纯思维链帧的 content 都是 null，逐帧拼起来
     * 就成了回复开头一长串 "null"——真机报过的那个 bug。
     */
    static String text(JSONObject o, String key) {
        if (o == null || o.isNull(key)) return "";
        String v = o.optString(key, "");
        return v == null ? "" : v;
    }

    /** 错误体拿不到时的兜底文案：把状态码翻成「用户该改什么」。 */
    private static String httpHint(int code) {
        switch (code) {
            case 400: return "请求被上游拒绝（400）。检查接口地址与模型名。";
            case 401: return "API Key 无效或已过期（401）。请到设置里换一个 Key。";
            case 402: return "上游账号余额不足（402）。";
            case 403: return "上游拒绝访问（403）。Key 可能没有该模型的权限。";
            case 404: return "接口地址不存在（404）。检查地址是否少写了 /v1。";
            case 413: return "请求太大（413）。题目或历史过长。";
            case 429: return "请求太频繁或额度用尽（429）。歇一会儿再试。";
            case 500:
            case 502:
            case 503:
            case 504: return "上游服务暂时不可用（" + code + "）。稍后重试。";
            default: return "上游返回 HTTP " + code + "。";
        }
    }

    private static String readAll(InputStream in, StreamCancel cancel) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            long last = System.currentTimeMillis();
            byte[] buf = new byte[8192];
            while (true) {
                if (cancel.isCancelled()) throw new java.io.IOException("aborted");
                try {
                    int n = in.read(buf);
                    if (n < 0) break;
                    if (n == 0) continue;
                    out.write(buf, 0, n);
                    last = System.currentTimeMillis();
                } catch (java.net.SocketTimeoutException te) {
                    /* 单次读超时只是「暂时没数据」：取消/整体空闲超时才真结束。 */
                    if (cancel.isCancelled()) throw new java.io.IOException("aborted");
                    if (System.currentTimeMillis() - last > READ_TIMEOUT) {
                        throw new java.io.IOException("read timeout");
                    }
                }
            }
        } finally { in.close(); }
        return out.toString("UTF-8");
    }

    /**
     * 按行读 SSE，但把 socket 的读超时当时钟用。
     *
     * <p>为什么不用 BufferedReader：桌面 JDK 的阻塞 {@code read()} 不认外面的
     * close / disconnect（实测会挂到上游发完），所以桌面把单次读压到 READ_POLL_MS
     * 当轮询；安卓不受这个限制，用 180s 长读 + disconnect 取消（见 {@link StreamCancel}）。
     * 半行数据存在自己的缓冲里，一次超时不会丢字。
     */
    private static final class LineReader {
        private final InputStream in;
        private final StreamCancel cancel;
        private final byte[] buf = new byte[4096];
        private int pos, len;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private long lastData = System.currentTimeMillis();

        LineReader(InputStream in, StreamCancel cancel) {
            this.in = in;
            this.cancel = cancel;
        }

        String next() throws java.io.IOException {
            while (true) {
                if (pos < len) {
                    byte b = buf[pos++];
                    if (b == '\n') {
                        String s = line.toString("UTF-8");
                        line.reset();
                        return s;
                    }
                    line.write(b);
                    continue;
                }
                if (cancel.isCancelled()) throw new java.io.IOException("aborted");
                try {
                    int n = in.read(buf, 0, buf.length);
                    if (n < 0) {
                        if (line.size() > 0) {
                            String s = line.toString("UTF-8");
                            line.reset();
                            return s;
                        }
                        return null;
                    }
                    pos = 0;
                    len = n;
                    lastData = System.currentTimeMillis();
                } catch (java.io.IOException ioe) {
                    /* 取消时读会以 IOException 收场（disconnect 关连接）；先认标记，
                       别把用户主动停止报成网络错误。 */
                    if (cancel.isCancelled()) throw new java.io.IOException("aborted", ioe);
                    if (ioe instanceof java.net.SocketTimeoutException) {
                        if (System.currentTimeMillis() - lastData > READ_TIMEOUT) {
                            throw new java.io.IOException("read timeout", ioe);
                        }
                        continue;   // 桌面轮询用：只是看一眼取消标记，接着等
                    }
                    throw ioe;
                }
            }
        }
    }

    /** 把上游错误体翻成人话。OpenAI 风格是 {"error":{"message":...}}。 */
    private static String extractError(String raw, int code) {
        try {
            JSONObject j = new JSONObject(raw);
            JSONObject e = j.optJSONObject("error");
            if (e != null) return e.optString("message", "HTTP " + code);
            String m = j.optString("message", "");
            if (!m.isEmpty()) return m;
        } catch (Exception ignored) { }
        String t = raw == null ? "" : raw.replace('\n', ' ').trim();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    /** 上游错误（带 HTTP 码，便于上层区分 401 与 5xx）。 */
    static final class ApiException extends Exception {
        final int code;
        ApiException(int code, String msg) {
            super(msg);
            this.code = code;
        }
    }
}
