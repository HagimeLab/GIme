package com.fan.shuatiku;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * App 内「大肥鱼」的后端：把页面的 OpenAI 请求直接接到 DeepSeek 网页版。
 *
 * <p>这是整件事的落点 —— 用户只需要在手机上用官方手机号登录一次，
 * 之后 App 自己就是那个「反代」，不需要 API Key、不需要电脑、不需要中间服务。
 *
 * <p>页面侧接口保持原样（{@code Android.chatApi(id, url, body, key)}），
 * 只是当 base 指向内置通道时改走 {@link #ask}。这样页面代码与回归测试都不用动。
 */
public final class DeepSeekBridge {

    /** 页面把接口地址填成这个值，就表示「用 App 内置通道」。 */
    static final String BUILTIN_BASE = "builtin://deepseek";
    /** 对外回显的模型名。 */
    static final String MODEL = "deepseek-web";

    private static final String PREFS = DeepSeekLoginActivity.PREFS;
    private static final String PREF_TOKEN = DeepSeekLoginActivity.PREF_TOKEN;
    private static final String PREF_MOBILE = DeepSeekLoginActivity.PREF_MOBILE;
    private static final String PREF_LOGIN_AT = DeepSeekLoginActivity.PREF_LOGIN_AT;
    private static final String PREF_COOKIE = DeepSeekLoginActivity.PREF_COOKIE;
    private static final String PREF_DEVICE_ID = DeepSeekLoginActivity.PREF_DEVICE_ID;

    /** 会话缓存：页面传的 user 字段 → (chat_session_id, 上一轮 response_message_id)。 */
    private static final class Turn {
        final String sessionId;
        final Long parent;
        final long at;
        /** 这个上游会话最后一次收到的固定规则指纹；空表示老记录，下一轮补发一次。 */
        final String rulesHash;
        Turn(String sessionId, Long parent, long at) { this(sessionId, parent, at, ""); }
        Turn(String sessionId, Long parent, long at, String rulesHash) {
            this.sessionId = sessionId;
            this.parent = parent;
            this.at = at;
            this.rulesHash = rulesHash == null ? "" : rulesHash;
        }
    }

    /**
     * 是否复用上游会话：**开**。
     *
     * <p>以前是关的（怕历史重复），代价是**每问一句就在上游新建一个会话**——
     * 真人不会每说一句话换一个会话，这在风控眼里就是脚本。现在按会话键复用，
     * 并且每个会话只发「最新一轮」的 prompt（历史交给上游会话链维护），
     * 所以既不会重复，也不再刷 create_session。
     *
     * <p>页面「新建会话」会换一个新的 user 值，自然就落到新会话上。
     */
    private static final boolean REUSE_SESSION = true;

    /**
     * 上游会话闲置多久就丢掉、下次重建。
     *
     * <p>上游 ttl 约 3 天，真人也会在同一个会话里连着问很久；每小时内重建一次
     * 会话本身就是多余的动作。这里取 12 小时：即便会话真的过期了，
     * 下面的重试会把「复用失败」当成会话坏了、重建一次再问，用户看不出来。
     */
    private static final long SESSION_TTL_MS = 12 * 60 * 60 * 1000L;

    /**
     * 两次上游请求的最小间隔：真人打字没那么快。
     *
     * <p>再叠加一段随机抖动（{@link #JITTER_MS}）：固定 1.2 秒一次的节奏本身就是
     * 最好认的机器特征——人手打字的间隔从来不是等长的。
     */
    private static final long MIN_GAP_MS = 1200;
    /** 间隔抖动的上限（毫秒）：实际间隔 = MIN_GAP + 随机 0..JITTER。 */
    private static final int JITTER_MS = 900;
    /** 一分钟内最多发几次上游请求（建会话与对话各算一次，PoW 挑战随对话一起走）。 */
    private static final int MAX_PER_MINUTE = 12;

    /** 出站节流的上次发送时刻与 60 秒窗口：重启后仍要守同一份额度。 */
    private static final String PREF_SEND_LAST = "send_last_at";
    private static final String PREF_SEND_WINDOW = "send_window";
    /** 页面会话 id → 上游会话的映射：重启后还能复用，删会话时才能同步删网页侧。 */
    private static final String PREF_TURNS = "turns";

    /** 网络类失败最多重试几次（总共最多跑 MAX_RETRY+1 次）。 */
    private static final int MAX_RETRY = 2;
    /** 退避基数：第 n 次重试前等 n 倍（1s、2s），不要一断就狂打上游。 */
    private static final int RETRY_DELAY_MS = 1000;

    /**
     * 正在跑的请求（含还在队列里排队的）→ 取消状态。
     *
     * <p>必须在 {@link #ask} 入口就登记：如果等任务出队再挂句柄，用户在这段时间
     * 点停止，cancel 找不到人，后台随后照样建会话、发请求。
     */
    private final ConcurrentHashMap<String, BridgeReq> requests =
            new ConcurrentHashMap<String, BridgeReq>();

    private final SendThrottle throttle;

    private final Activity activity;
    private final SharedPreferences prefs;
    private final ConcurrentHashMap<String, Turn> turns = new ConcurrentHashMap<String, Turn>();
    /**
     * 一次只跑一轮对话。
     *
     * <p>真人不会同时开两个会话各问一句——同一账号在几分钟内出现两条并行链路，
     * 比「问得慢一点」更像脚本。缓存命中也要排队，反正它不发请求、几乎不占时间。
     */
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final AtomicInteger seq = new AtomicInteger();

    /** 结果回抛给页面的回调（MainActivity 用 js() 实现）。 */
    interface Sink {
        void toJs(String script);
    }

    private final Sink sink;

    DeepSeekBridge(Activity activity, Sink sink) {
        this.activity = activity;
        this.sink = sink;
        this.prefs = activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
        // 页面会话 ↔ 上游会话的映射跨重启：删会话时要能找到网页侧那条
        restoreTurns();
        // 节流器要能在状态变化时落盘，所以把回调接上再恢复窗口
        throttle = new SendThrottle(MIN_GAP_MS, JITTER_MS, MAX_PER_MINUTE,
                new java.util.Random(), new Runnable() {
            @Override public void run() { persistThrottle(); }
        });
        throttle.restore(prefs.getLong(PREF_SEND_LAST, 0), prefs.getString(PREF_SEND_WINDOW, ""));
    }

    /** 节流窗口落盘：跨重启仍守同一份额度。 */
    private void persistThrottle() {
        prefs.edit().putLong(PREF_SEND_LAST, throttle.lastAt())
                .putString(PREF_SEND_WINDOW, throttle.windowCsv()).apply();
    }

    /** 页面会话 → 上游会话映射落盘，重启后删会话仍能找到网页侧那一份。 */
    private void persistTurns() {
        try {
            JSONArray arr = new JSONArray();
            for (Map.Entry<String, Turn> e : turns.entrySet()) {
                Turn t = e.getValue();
                if (t == null) continue;
                JSONObject o = new JSONObject();
                o.put("k", e.getKey());
                o.put("sid", t.sessionId);
                o.put("p", t.parent == null ? JSONObject.NULL : t.parent);
                o.put("at", t.at);
                o.put("rh", t.rulesHash);
                arr.put(o);
            }
            prefs.edit().putString(PREF_TURNS, arr.toString()).apply();
        } catch (Exception ignored) { }
    }

    private void restoreTurns() {
        String raw = prefs.getString(PREF_TURNS, "");
        if (raw == null || raw.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String k = o.optString("k", "");
                String sid = o.optString("sid", "");
                if (k.isEmpty() || sid.isEmpty()) continue;
                Long parent = o.isNull("p") ? null : o.optLong("p");
                turns.put(k, new Turn(sid, parent, o.optLong("at", 0), o.optString("rh", "")));
            }
        } catch (Exception ignored) {
            prefs.edit().remove(PREF_TURNS).apply();
        }
    }

    private DeepSeekWeb openWeb(String token) {
        return new DeepSeekWeb(token, SecurePrefs.dec(prefs.getString(PREF_COOKIE, "")),
                SecurePrefs.dec(prefs.getString(PREF_DEVICE_ID, "")), new DeepSeekWeb.CookieSink() {
                    @Override public void onCookies(String cookie) {
                        prefs.edit().putString(PREF_COOKIE, SecurePrefs.enc(cookie)).apply();
                    }
                });
    }

    /**
     * 上传一张图片，返回网页版的 file id（阻塞，调用方放后台线程）。
     *
     * <p>上传完还要等解析：网页端的文件是异步解析的，只有 {@code SUCCESS} 才能在完成请求里
     * 被 {@code ref_file_ids} 引用。PENDING/PARSING 每 1.5s 看一次，最多等 20s。
     */
    String uploadImage(byte[] data, String name, String mime) throws Exception {
        return uploadImage(data, name, mime, null);
    }

    /** @param progress 上传进度（可为 null）：一路透传给 HTTP 层 */
    String uploadImage(byte[] data, String name, String mime, HttpNet.Progress progress) throws Exception {
        String token = token();
        if (token.isEmpty()) {
            throw new DeepSeekWeb.DeepSeekException(40003, "还没登录 DeepSeek，请先在设置里用手机号登录");
        }
        DeepSeekWeb web = openWeb(token);
        throttle.acquire(null, null);
        JSONObject biz = web.uploadBytes(data, name, mime, true, "default", progress);
        String id = biz.optString("id", "");
        if (id.isEmpty()) throw new DeepSeekWeb.DeepSeekException(-1, "上传成功但没拿到 file id");
        long deadline = System.currentTimeMillis() + 20000;
        String last = biz.optString("status", "");
        while (System.currentTimeMillis() < deadline) {
            if ("SUCCESS".equals(last)) return id;
            if (!last.isEmpty() && !"PENDING".equals(last) && !"PARSING".equals(last)) {
                throw new DeepSeekWeb.DeepSeekException(-1, "图片解析失败（" + last + "）");
            }
            Thread.sleep(1500);
            last = web.fileStatus(id);
        }
        throw new DeepSeekWeb.DeepSeekException(-1, "图片解析超时，换一张再试");
    }

    /**
     * 页面删掉一个会话时，把网页侧那条会话也删掉。
     *
     * <p>映射先移除再发请求：本地删除不该等网络；删失败就留在网页侧，下一次不会再找它。
     */
    void deleteChat(final String convKey) {
        if (convKey == null || convKey.isEmpty()) return;
        final Turn t = turns.remove(convKey);
        persistTurns();
        final String token = token();
        if (t == null || token.isEmpty()) return;
        pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    DeepSeekWeb web = openWeb(token);
                    throttle.acquire(null, null);
                    web.deleteSession(t.sessionId);
                    if (BuildConfig.DEBUG) {
                        android.util.Log.d("GImeDS", "session deleted key=" + shortSid(convKey)
                                + " sid=" + shortSid(t.sessionId));
                    }
                } catch (Exception ignored) {
                    // 本地已删；网页侧删失败不挡用户
                    if (BuildConfig.DEBUG) {
                        android.util.Log.d("GImeDS", "session delete failed: " + ignored.getMessage());
                    }
                }
            }
        });
    }

    /** 当前登录态（给页面显示用）。 */
    static String statusJson(Activity a) {
        SharedPreferences p = a.getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
        String token = SecurePrefs.dec(p.getString(PREF_TOKEN, ""));
        long at = p.getLong(PREF_LOGIN_AT, 0);
        String mobile = SecurePrefs.dec(p.getString(PREF_MOBILE, ""));
        JSONObject o = new JSONObject();
        try {
            o.put("loggedIn", token != null && !token.isEmpty());
            o.put("loginAt", at);
            o.put("mobile", mobile == null ? "" : mobile);
            o.put("base", BUILTIN_BASE);
            o.put("model", MODEL);
        } catch (Exception ignored) { }
        return o.toString();
    }

    /**
     * 清掉登录态（退出登录 / 换号）：一条链路把整套凭据都收走。
     *
     * <ol>
     *   <li>App 私有配置：token / 手机号 / 登录时间 / Cookie / 设备指纹；</li>
     *   <li>会话映射：那是「这个账号的上游会话 id」，换号后拿新凭证去续旧会话只会多一条报错；</li>
     *   <li>WebView 里 chat.deepseek.com 的 Cookie：登录页自己的会话是跨进程持久化的，
     *       不清的话下一次打开登录页还带着上个账号的 {@code ds_session_id} / WAF 会话。</li>
     * </ol>
     *
     * <p>登录页 localStorage 里的 {@code userToken} 只能在那个 WebView 里清，登录页打开时
     * 会自己处理（见 {@link DeepSeekLoginActivity}）。
     */
    static void clear(Activity a) {
        a.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit()
                .remove(PREF_TOKEN).remove(PREF_MOBILE).remove(PREF_LOGIN_AT)
                .remove(PREF_COOKIE).remove(PREF_DEVICE_ID)
                .remove(PREF_TURNS).apply();
        clearCookies();
    }

    /**
     * 把登录 WebView 里 deepseek 域的 Cookie 全部设成过期。
     *
     * <p>CookieManager 没有按域删除的接口，只能拿现有 Cookie 的名字逐个过期。
     * 两个域都设一遍：{@code chat.deepseek.com} 的会话 Cookie 和
     * {@code .deepseek.com} 的 WAF/统计 Cookie 落在不同域上。
     */
    static void clearCookies() {
        try {
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            String jar = cm.getCookie(DeepSeekWeb.ORIGIN);
            if (jar != null && !jar.isEmpty()) {
                String[] domains = {"chat.deepseek.com", ".deepseek.com"};
                for (String part : jar.split(";")) {
                    String kv = part.trim();
                    int eq = kv.indexOf('=');
                    if (eq <= 0) continue;
                    String name = kv.substring(0, eq).trim();
                    if (name.isEmpty()) continue;
                    for (String d : domains) {
                        cm.setCookie(DeepSeekWeb.ORIGIN, name + "=; Max-Age=0; Path=/; Domain=" + d);
                    }
                }
            }
            cm.flush();
            if (BuildConfig.DEBUG) android.util.Log.d("GImeDS", "cookies cleared");
        } catch (Exception e) {
            android.util.Log.d("GImeDS", "clear cookies failed: " + e);
        }
    }

    /** 退出登录时由实例侧同步清内存里的会话映射（静态 clear 只清盘）。 */
    void clearTurns() {
        turns.clear();
        prefs.edit().remove(PREF_TURNS).apply();
    }

    /** 打开登录页。 */
    void openLogin() {
        activity.startActivity(new Intent(activity, DeepSeekLoginActivity.class));
    }

    /**
     * 取 token。兼容历史脏数据：老版本曾把 localStorage 的 JSON 包装
     * {@code {"value":"cnd...","__version":"0"}} 整串存进来（导致 401），
     * 读到这种就解包取 value 并回写修好，用户不用重新登录。
     */
    private String token() {
        String t = SecurePrefs.dec(prefs.getString(PREF_TOKEN, ""));
        if (t == null) t = "";
        t = t.trim();
        if (t.startsWith("{")) {
            try {
                String v = new org.json.JSONObject(t).optString("value", "");
                if (v != null && !v.isEmpty()) {
                    t = v.trim();
                    prefs.edit().putString(PREF_TOKEN, SecurePrefs.enc(t)).apply();
                }
            } catch (Exception ignored) { }
        }
        logTokenAgeOnce(t);
        return t;
    }

    /** 诊断用（仅 debug 包）：报 JWT 的 iat/exp 与当前时间差，不泄露令牌本体。 */
    private static boolean tokenAgeLogged;
    private void logTokenAgeOnce(String t) {
        if (tokenAgeLogged || !BuildConfig.DEBUG || t.isEmpty()) return;
        tokenAgeLogged = true;
        try {
            String[] parts = t.split("\\.");
            if (parts.length >= 2) {
                byte[] payload = android.util.Base64.decode(parts[1],
                        android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP);
                org.json.JSONObject j = new org.json.JSONObject(new String(payload, "UTF-8"));
                long iat = j.optLong("iat", 0), exp = j.optLong("exp", 0);
                long now = System.currentTimeMillis() / 1000L;
                android.util.Log.i("GImeDS", "token age iat=" + iat + " exp=" + exp
                        + " now=" + now + " leftSec=" + (exp - now)
                        + " keys=" + j.names());
            } else {
                android.util.Log.i("GImeDS", "token not-jwt parts=" + parts.length);
            }
        } catch (Exception e) {
            android.util.Log.i("GImeDS", "token age parse fail " + e);
        }
        try {
            String ck = SecurePrefs.dec(prefs.getString(DeepSeekLoginActivity.PREF_COOKIE, ""));
            StringBuilder names = new StringBuilder();
            for (String kv : ck.split(";")) {
                String k = kv.trim();
                int eq = k.indexOf('=');
                if (eq > 0) names.append(k.substring(0, eq)).append(',');
            }
            android.util.Log.i("GImeDS", "token shape len=" + t.length()
                    + " head=" + t.substring(0, Math.min(6, t.length()))
                    + " loginAt=" + prefs.getLong(DeepSeekLoginActivity.PREF_LOGIN_AT, 0)
                    + " cookieNames=" + names);
        } catch (Exception ignored) { }
    }

    /**
     * 诊断用（仅 debug 包）：401 之后用三种凭证组合各问一次 users/current，
     * 区分「token 被上游作废」与「Cookie 会话还活着、响应回显了新 token」。
     * 只报长度与是否同值，不泄露凭证本体。
     */
    private void probeAuth() {
        String tk = token();
        String ck = SecurePrefs.dec(prefs.getString(DeepSeekLoginActivity.PREF_COOKIE, ""));
        String dv = SecurePrefs.dec(prefs.getString(DeepSeekLoginActivity.PREF_DEVICE_ID, ""));
        String[][] modes = {{"token", tk, "", ""}, {"cookie", "", ck, dv}, {"both", tk, ck, dv}};
        for (String[] m : modes) {
            try {
                String raw = new DeepSeekWeb(m[1], m[2], m[3]).currentRaw();
                org.json.JSONObject j = new org.json.JSONObject(raw);
                org.json.JSONObject biz = j.optJSONObject("data") == null
                        ? null : j.optJSONObject("data").optJSONObject("biz_data");
                String echo = biz == null ? "" : biz.optString("token", "");
                android.util.Log.i("GImeDS", "probe " + m[0] + " code=" + j.optInt("code", -1)
                        + " msg=" + j.optString("msg", "")
                        + " mobile=" + (biz != null && !biz.optString("mobile_number", "").isEmpty())
                        + " echoLen=" + echo.length() + " echoSame=" + echo.equals(tk));
            } catch (Exception ex) {
                android.util.Log.i("GImeDS", "probe " + m[0] + " err=" + ex);
            }
        }
    }

    /**
     * 处理一次 chatApi 调用。与 {@code MainActivity.chatApi} 的签名保持一致，
     * 页面完全感知不到差别。
     *
     * @param id   请求 id，回包时原样带回
     * @param body OpenAI 请求体（JSON 字符串）
     */
    void ask(final String id, final String body) {
        /* 先登记再入队：任务可能在这条单线程池里排几十秒（前面还有一轮、或在
           节流窗口里睡），这期间用户点停止必须立刻找得到这个请求。 */
        final BridgeReq r = new BridgeReq();
        requests.put(id, r);
        try {
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (r.isCancelled()) return;
                        String out = runSync(r, id, body);
                        /* 结果算完、回包前用户刚好点了停止：页面已经收手，别再推一条迟到结果。 */
                        if (r.isCancelled()) return;
                        sink.toJs("window.onChatApi(" + quote(id) + ",200," + quote(out) + ")");
                    } catch (BridgeReq.Cancelled stopped) {
                        /* 用户主动停止：不回调错误。页面本地已经收口，回 502 反而会多插一条报错。 */
                    } catch (DeepSeekWeb.DeepSeekException e) {
                        if (r.isCancelled()) return;
                        if (e.isAuthError()) {
                            if (BuildConfig.DEBUG) probeAuth();
                            /* 上游已不认这份凭证（40003）。本地留着它只会每次发送都 401：
                               清掉 token 让状态回到未登录，下一次发送自动送用户去重新登录。
                               Cookie/设备指纹保留，重登时还能接上 WAF 会话。 */
                            prefs.edit().remove(PREF_TOKEN).apply();
                            fail(id, 401, "登录已失效（上游不认当前凭证），请重新登录 DeepSeek");
                        } else {
                            fail(id, 502, e.getMessage());
                        }
                    } catch (Exception e) {
                        if (r.isCancelled()) return;
                        String m = e.getMessage();
                        if (m == null) m = e.getClass().getSimpleName();
                        fail(id, 502, m);
                    } finally {
                        requests.remove(id, r);
                    }
                }
            });
        } catch (RuntimeException e) {
            /* 线程池已关（Activity 退出）时别把请求留在表里。 */
            requests.remove(id, r);
            throw e;
        }
    }

    /**
     * 这个异常值不值得重试。
     *
     * <p>值得：连接超时、读超时、DNS 解析失败、连接被重置、首帧看门狗掐断（code=-2）。
     * 不值得：登录失效（40003）、PoW 错（40301）、参数错 —— 重试多少次都一样，
     * 只会让用户多等几十秒才看到同样的错误。
     */
    private static boolean isTransient(Exception e) {
        if (e instanceof DeepSeekWeb.DeepSeekException) {
            return ((DeepSeekWeb.DeepSeekException) e).isRetryable();
        }
        return e instanceof java.io.IOException;
    }

    /** 重试提示文案（会以一条小灰字插进对话里）。 */
    private static String retryNote(int attempt, Exception e) {
        String why = e.getMessage();
        if (why == null || why.isEmpty()) why = e.getClass().getSimpleName();
        if (why.length() > 40) why = why.substring(0, 40);
        return "网络不稳定（" + why + "），正在重试 " + attempt + "/" + MAX_RETRY;
    }

    /** 取消一个排队中或正在跑的请求（用户点了「停止」）。 */
    void cancel(String id) {
        BridgeReq r = requests.get(id);
        if (r != null) r.cancel();
    }

    /**
     * 页面新开一个对话时，立刻在上游也建一个会话。
     *
     * <p>以前是「第一条消息才建」，于是两条边界会掉队：第一条命中答案缓存时根本
     * 不会建会话；用户新开后只是看看、没提问，网页侧也看不到这个对话。真实网页
     * 自己就会预建会话，所以这里按同样的节奏来——App 侧和网页侧一一对应。
     *
     * <p>失败不挡用户：第一条提问时还会按老路再建一次。
     */
    void newChat(final String convKey) {
        if (convKey == null || convKey.isEmpty()) return;
        final String token = token();
        if (token.isEmpty()) return;
        pool.execute(new Runnable() {
            @Override public void run() {
                Turn t = turns.get(convKey);
                if (t != null && System.currentTimeMillis() - t.at < SESSION_TTL_MS) return;
                /* 过期映射换成新会话时，顺手把旧的删掉：否则网页版会越攒越多
                   与 App 对不上的那条走廊。新会话建成功前保留旧映射，
                   建失败时下一条消息仍能复用旧会话。 */
                String expiredSid = t == null ? "" : t.sessionId;
                try {
                    DeepSeekWeb web = openWeb(token);
                    throttle.acquire(null, null);
                    String sid = web.createSession();
                    turns.put(convKey, new Turn(sid, null, System.currentTimeMillis()));
                    persistTurns();
                    if (!expiredSid.isEmpty()) {
                        try { web.deleteSession(expiredSid); } catch (Exception ignored) { }
                    }
                    if (BuildConfig.DEBUG) {
                        android.util.Log.d("GImeDS", "newChat session created key="
                                + shortSid(convKey) + " sid=" + shortSid(sid));
                    }
                } catch (Exception ignored) {
                    // 建会话失败不挡用户：第一次提问时还会再试
                }
            }
        });
    }

    private void fail(String id, int status, String msg) {
        JSONObject err = new JSONObject();
        try {
            JSONObject inner = new JSONObject();
            inner.put("message", msg == null ? "" : msg);
            err.put("error", inner);
        } catch (Exception ignored) { }
        sink.toJs("window.onChatApi(" + quote(id) + "," + status + "," + quote(err.toString()) + ")");
    }

    /** 同步跑完一次对话（在池线程里执行）。 */
    private String runSync(BridgeReq r, final String id, String bodyJson) throws Exception {
        r.check();
        String token = token();
        if (token.isEmpty()) {
            throw new DeepSeekWeb.DeepSeekException(40003, "还没登录 DeepSeek，请先在设置里用手机号登录");
        }

        JSONObject req = new JSONObject(bodyJson);
        JSONArray messages = req.optJSONArray("messages");
        if (messages == null) messages = new JSONArray();
        JSONArray tools = req.optJSONArray("tools");
        boolean search = req.optBoolean("search", true);
        r.check();
        /* 带图的一轮：页面先把图传上来拿到 id，这里原样转给完成请求。
           只有解析状态是 SUCCESS 的 id 才有效，页面侧已经替我们等过了。 */
        java.util.List<String> refFileIds = null;
        JSONArray refs = req.optJSONArray("refFileIds");
        if (refs != null && refs.length() > 0) {
            refFileIds = new java.util.ArrayList<String>();
            for (int i = 0; i < refs.length(); i++) {
                String one = refs.optString(i, "");
                if (!one.isEmpty()) refFileIds.add(one);
            }
            if (refFileIds.isEmpty()) refFileIds = null;
        }

        // 页面传的 user 当会话键；没有就退化成一个固定值（单用户 App 足够）
        String convKey = req.optString("user", "");
        if (convKey.isEmpty()) convKey = "default";

        final DeepSeekWeb web = openWeb(token);
        /* 取消若发生在 openWeb 与 attach 之间，attach 会立刻把取消转给 web。 */
        r.attach(new Runnable() {
            @Override public void run() { web.cancel(); }
        });
        r.check();

        /* 拿会话：命中就用，过期就重建。
           复用时只发「最新这一轮」，历史由上游会话链负责，
           所以既不会把历史灌两遍，也不用每句都 create_session。
           convKey 来自页面传来的会话 id：不同页面对话走不同上游链路，
           免得新对话被上一段历史带偏。 */
        Turn prev = null;
        /* 过期/失效被换掉的旧会话，等新的这一轮成功后再删：
           建会话或流式失败时旧映射还在，下一条消息仍能拿它兜底。 */
        String deleteAfter = null;
        if (REUSE_SESSION) {
            Turn t = turns.get(convKey);
            if (t != null && System.currentTimeMillis() - t.at < SESSION_TTL_MS) prev = t;
            else if (t != null) deleteAfter = t.sessionId;
        }
        String prompt;
        String sid;
        Long parent;
        /* 固定规则（页面第一条 system）+ 工具说明只在「新会话」或「规则真的变了」时发。
           上游会话本身记得前面说过什么，逐轮把 9k 规则和 9k 工具定义再灌一遍纯属烧 token。
           最后一轮页面故意不给 tools：不能因为少了工具就误判成规则变化、又把规则重发。 */
        String rulesHashNow = DeepSeekClient.rulesHash(messages, tools);
        String usedHash = rulesHashNow;
        boolean sendRules = true;
        if (prev != null) {
            boolean noTools = tools == null || tools.length() == 0;
            sendRules = !noTools && (prev.rulesHash.isEmpty() || !prev.rulesHash.equals(rulesHashNow));
            if (!sendRules) usedHash = prev.rulesHash.isEmpty() ? rulesHashNow : prev.rulesHash;
        }
        if (prev != null) {
            sid = prev.sessionId;
            parent = prev.parent;
            prompt = DeepSeekClient.buildPrompt(
                    DeepSeekClient.latestTurn(messages, !sendRules), sendRules ? tools : null);
        } else {
            if (!throttle.acquire(ms -> sink.toJs("window.onChatThrottle(" + quote(id) + "," + ms + ")"),
                    r::isCancelled)) throw new BridgeReq.Cancelled();
            r.check();
            sid = web.createSession();
            parent = null;
            prompt = DeepSeekClient.buildPrompt(messages, tools);
            usedHash = rulesHashNow;
        }
        /* 这一轮是不是在复用一个已有会话：复用失败要能分辨「会话过期」和「真的出错」，
           前者重建一次就好，后者重试只会白撞上游。 */
        boolean reused = prev != null;
        if (BuildConfig.DEBUG) {
            android.util.Log.d("GImeDS", "ask key=" + shortSid(convKey)
                    + " reused=" + reused + " sid=" + shortSid(sid));
        }

        final StringBuilder content = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        final long[] respId = {-1};
        final int[] usage = {-1};

        /* 流式回抛：边收边推给页面，用户不用盯着「正在想…」等十几秒。
           思维链单独走一条通道（kind=think），页面拿它画可折叠的「思考中」。 */
        final Streamer thinkOut = new Streamer(id, "think");
        final Streamer textOut = new Streamer(id, "text");

        /* 重试：只在「一个字都没收到」时重来。
           一旦已经有字流到页面上了，重试就会让用户看到重复的正文，
           所以那种情况宁可报错也不重试。 */
        int attempt = 0;
        try {
        while (true) {
            try {
                content.setLength(0);
                reasoning.setLength(0);
                r.check();
                if (!throttle.acquire(ms -> sink.toJs("window.onChatThrottle(" + quote(id) + "," + ms + ")"),
                        r::isCancelled)) throw new BridgeReq.Cancelled();
                r.check();
                web.stream(prompt, sid, parent, true, search, refFileIds, new DeepSeekWeb.Listener() {
                    @Override public void onThinking(String t) {
                        reasoning.append(t);
                        thinkOut.feed(t);
                    }
                    @Override public void onContent(String t) {
                        content.append(t);
                        textOut.feed(t);
                    }
                    @Override public void onMeta(long rid) { respId[0] = rid; }
                    @Override public void onUsage(int total) { usage[0] = total; }
                    @Override public void onDone() { }
                });
                break;
            } catch (Exception e) {
                /* 取消可能表现为 IOException / 读超时：先认取消，别把它当网络抖动重试。 */
                if (r.isCancelled() || web.isCancelled()) throw new BridgeReq.Cancelled();
                boolean gotSomething = content.length() > 0 || reasoning.length() > 0;
                attempt++;

                /* 上游表达「别问了」就直接计一次风险并停手，不重试。
                   这是防封的核心：被提醒之后继续重试，等于把警告当耳旁风。 */
                if (e instanceof DeepSeekWeb.DeepSeekException) {
                    DeepSeekWeb.DeepSeekException de = (DeepSeekWeb.DeepSeekException) e;
                    /* 上游表达「别问了」就停手，不重试、也不做超时封停：
                       继续撞等于把警告当耳旁风；要不要接着问交给用户判断。 */
                    if (RiskGuard.isRisk(de.code, de.getMessage())) throw de;
                    // 登录失效只能靠重新登录，重建会话只是多撞一次上游
                    if (de.isAuthError()) throw de;
                }

                if (gotSomething || attempt > MAX_RETRY) throw e;
                /* 用户按了「停止」：掐断会表现为网络错误，但这里绝不能重试——
                   否则页面已经收手了，App 还在背后继续打上游。 */
                if (web.isCancelled()) throw e;
                /* 复用中的会话可能已在上游过期（会话 ttl 比本地记的早到）：
                   这时回的是业务错误，重建一次就能接着问。只给一次机会，
                   重建之后再错就照实报错，别把这个口子变成无限重发。 */
                boolean staleSession = reused && e instanceof DeepSeekWeb.DeepSeekException;
                if (!isTransient(e) && !staleSession) throw e;
                /* 只有上游明确说这条会话不能用（业务错误）才重建。
                   网络抖动（超时/断连）沿用原会话重试——以前这里一律重建，
                   一次网络波动就把同一段页面对话拆成两条网页会话（用户报的 bug）。 */
                String oldSid = sid;
                if (staleSession) {
                    reused = false;
                    if (!throttle.acquire(null, r::isCancelled)) throw new BridgeReq.Cancelled();
                    r.check();
                    sid = web.createSession();
                    r.check();
                    parent = null;
                    /* 新会话没看过固定规则：必须整段补发，否则重建后模型是「失忆」的。 */
                    prompt = DeepSeekClient.buildPrompt(messages, tools);
                    usedHash = rulesHashNow;
                    /* 旧会话已经失效；等这一轮成功后再删，避免网页版留下
                       一条与 App 对不上的孤儿会话，也避免新建失败时无处可退。 */
                    deleteAfter = oldSid;
                }
                if (BuildConfig.DEBUG) {
                    android.util.Log.d("GImeDS", "retry " + attempt + " key=" + shortSid(convKey)
                            + " rebuilt=" + staleSession + " sid=" + shortSid(sid));
                }
                sink.toJs("window.onChatRetry(" + quote(id) + "," + attempt + ","
                        + quote(retryNote(attempt, e)) + ")");
                r.sleep(RETRY_DELAY_MS * (long) attempt);
            }
        }
        } finally {
            /* 停止/异常路径也要把缓冲尾巴推给页面：以前只在成功 break 之后才 flush，
               Streamer 要攒够 24 字或 40ms 才发，被中断时最多 23 个字连同异常一起丢掉。 */
            thinkOut.finish();
            textOut.finish();
        }
        if (BuildConfig.DEBUG) {
            // 只报长度与是否挂上，不输出令牌值；用 logcat -s GImeDS 看
            android.util.Log.d("GImeDS", "hif " + web.hifState());
        }

        if (REUSE_SESSION && respId[0] >= 0) {
            turns.put(convKey, new Turn(sid, respId[0], System.currentTimeMillis(), usedHash));
            persistTurns();
            if (deleteAfter != null && !deleteAfter.equals(sid)) {
                try { web.deleteSession(deleteAfter); } catch (Exception ignored) { }
            }
        }

        // 解析工具调用：只要本轮带了 tools 就必须解析，否则页面永远收不到 tool_calls
        DeepSeekClient.Parsed parsed = (tools != null && tools.length() > 0)
                ? DeepSeekClient.parseAssistant(content.toString())
                : new DeepSeekClient.Parsed(content.toString(), new JSONArray());

        JSONObject msg = new JSONObject();
        msg.put("role", "assistant");
        msg.put("content", parsed.text);
        if (parsed.toolCalls.length() > 0) {
            msg.put("tool_calls", parsed.toolCalls);
        }
        if (reasoning.length() > 0) {
            msg.put("reasoning_content", reasoning.toString());
        }

        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("message", msg);
        choice.put("finish_reason", parsed.toolCalls.length() > 0 ? "tool_calls" : "stop");

        JSONObject resp = new JSONObject();
        resp.put("id", "chatcmpl-" + Long.toHexString(System.nanoTime()) + (seq.incrementAndGet()));
        resp.put("object", "chat.completion");
        resp.put("created", System.currentTimeMillis() / 1000);
        resp.put("model", MODEL);
        resp.put("choices", new JSONArray().put(choice));
        resp.put("usage", buildUsage(prompt, parsed.text, reasoning.toString(), usage[0]));
        return resp.toString();
    }

    /** 组装 OpenAI usage。上游只给总数时按字符比例分配，保证「输入+输出=总量」。 */
    private static JSONObject buildUsage(String prompt, String content, String reasoning, int total) {
        int estP = Math.max(1, prompt.length() / 2);
        int estC = Math.max(1, (content.length() + reasoning.length()) / 2);
        int pt, ct, tt;
        if (total > 0) {
            tt = total;
            pt = Math.max(1, Math.round((float) tt * estP / (estP + estC)));
            ct = Math.max(1, tt - pt);
        } else {
            pt = estP;
            ct = estC;
            tt = pt + ct;
        }
        JSONObject u = new JSONObject();
        try {
            u.put("prompt_tokens", pt);
            u.put("completion_tokens", ct);
            u.put("total_tokens", tt);
        } catch (Exception ignored) { }
        return u;
    }

    /**
     * 把一个通道的增量攒成小批再推给页面。
     *
     * <p>上游的 token 帧有时一两个字一条，逐条 {@code evaluateJavascript} 会把
     * WebView 主线程打满（页面会卡、字反而更慢）。这里按「至少 40ms 或攒够 24 字」
     * 合并成一次推送 —— 视觉上仍是逐字冒出来，调用次数降一个数量级。
     */
    private final class Streamer {
        private final String id;
        private final String kind;
        private final StringBuilder buf = new StringBuilder();
        private long last = 0;

        Streamer(String id, String kind) {
            this.id = id;
            this.kind = kind;
        }

        synchronized void feed(String delta) {
            if (delta == null || delta.isEmpty()) return;
            buf.append(delta);
            long now = System.currentTimeMillis();
            if (buf.length() >= 24 || now - last >= 40) flush();
        }

        /** 把缓冲里的内容立刻推出去（流结束时必须调，否则尾巴会丢）。 */
        synchronized void finish() {
            flush();
        }

        private void flush() {
            if (buf.length() == 0) return;
            String chunk = buf.toString();
            buf.setLength(0);
            last = System.currentTimeMillis();
            sink.toJs("window.onChatStream(" + quote(id) + "," + quote(kind) + ","
                    + quote(chunk) + ")");
        }
    }

    /** 日志里只留前缀：够对上会话，又不把整串 id 写进 logcat。 */
    private static String shortSid(String s) {
        if (s == null || s.isEmpty()) return "-";
        return s.length() <= 8 ? s : s.substring(0, 8);
    }

    /** 与 MainActivity.quote 同构：把字符串安全嵌进 JS 源码。 */
    private static String quote(String s) {
        if (s == null) s = "";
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
                    /* U+2028/U+2029 是合法 JSON 字符，但内嵌进 JS 源码会让脚本解析中断：
                        一起转义掉，否则含这两个字符的正文能把整个 onChatStream 调用搞挂。 */
                    if (c == '\u2028') b.append("\\u2028");
                    else if (c == '\u2029') b.append("\\u2029");
                    else if (c < 0x20) b.append(String.format(java.util.Locale.US, "\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    void shutdown() {
        pool.shutdownNow();
    }
}
