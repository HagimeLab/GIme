package com.fan.shuatiku;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * 绑定抖音：App 内底部浮层（不是跳去另一个全屏网页）。
 *
 * <p>只留一条路：浮层里直接是抖音自己的移动登录页（passport 独立路由 {@code /login_page}，
 * aid 6383）。端外 WebView 打得开，不用先点网页上的「登录」，也不会被扔去
 * {@code snssdk1128://} 深链；页面自带手机号 + 验证码表单，登录即注册。
 * {@code service} 是登录成功后的落地页，给 {@code https://www.douyin.com} 就落在同一域，
 * 会话 cookie（sessionid/sid_tt）直接种在 .douyin.com 上。
 *
 * <p>为什么必须还是真实 WebView：抖音登录（短信下发/校验）会被风控要求滑块/极验
 * 的 verify 票据，纯原生请求拿不到；而且登录后读收藏仍需 UIFID + secsdk 逐请求签名，
 * 只有页面上下文里的抖音 JS 能生成。所以这里只把「外壳」做成 App 自己的：
 * 底部浮层 + 压暗背景 + 应用自己的标题栏，页面仍是抖音的登录页。
 *
 * <p>登录判据<b>以会话为准</b>：cookie 里出现 sessionid/sid_tt 且与进来时的值不同，
 * 就认定这次网页登录已经发生——立刻抓整串 cookie 落盘、返回 RESULT_OK，页面据此刷新。
 * {@code user/profile/self} 只是在同一时间顺手补 uid/昵称/头像（页内 fetch、抖音 JS 自动
 * 补签），<b>拿不到也不阻止绑定</b>：收藏请求只需要会话，uid 只用于展示。
 *
 * <p>取到的是整串 cookie（含 httpOnly 的 sessionid，以及真实浏览器生成的 UIFID 等），
 * 落盘前一律过 {@link SecurePrefs}。之后收藏请求由 {@link DouyinWorker} 页内 fetch 发出
 * （worker 用桌面 UA 重新生成 UIFID），播放由原生带 cookie 发；App 自己的页面一个字节都看不到。
 */
public class DouyinLoginActivity extends Activity {

    private static final String TAG = "GIDyLogin";

    static final String PREFS = "douyin";
    static final String PREF_COOKIE = "cookie";
    static final String PREF_UID = "uid";
    static final String PREF_NICK = "nick";
    static final String PREF_AVATAR = "avatar";
    static final String PREF_LOGIN_AT = "login_at";

    /**
     * 登录页：抖音 passport 的移动 H5 登录页（+86 手机号 → 验证码 → 登录）。
     *
     * <p>{@code service} 决定登录成功后的落地页；给 {@code https://www.douyin.com} 就落在同一域，
     * 会话 cookie 直接种在 .douyin.com 上，绑定判据照旧。
     */
    private static final String LOGIN_URL =
            DouyinWeb.SITE + "/login_page?service=https%3A%2F%2Fwww.douyin.com";
    private static final String HINT = "手机号验证码登录 · 登录后自动返回 · 只读不写入";
    private static final long POLL_MS = 1500L;
    private static final int MAX_ROUNDS = 200;

    private WebView web;
    private TextView hint;
    private LinearLayout card;
    private volatile boolean captured;
    private volatile boolean destroyed;
    private volatile String lastProbed = "";

    /* 登录判定：进来时的 sessionid 值作为基线，值变了就是这次真的登录了。 */
    private volatile String sessionAtStart = "";
    private volatile boolean sessionSeen;
    private volatile long lastUid;
    private volatile String lastNick = "";
    private volatile String lastAvatar = "";
    private String lastLoggedCookie = "";

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        CronetNet.install(this);
        setTitle("绑定抖音");

        /* 底部浮层：窗口铺满全屏（这样压暗才是整屏的），内容按 1:9 分，卡片贴底。 */
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
        w.setDimAmount(0.55f);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.TRANSPARENT);

        /* 上方 10%：只透出压暗后的主页面，读起来像弹层。 */
        View gap = new View(this);
        root.addView(gap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFF7F8FA);
        float r = dp(22);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        card.setBackground(bg);
        root.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 9f));

        /* 标题栏：左标题、右关闭（页面自带的登录框已经是完整入口，不需要别的切换）。 */
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(18), dp(14), dp(10), dp(8));

        TextView title = new TextView(this);
        title.setText("绑定抖音");
        title.setTextSize(16);
        title.setTextColor(0xFF14161A);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(title);

        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextSize(18);
        close.setTextColor(0xFF6B7078);
        close.setGravity(Gravity.CENTER);
        close.setPadding(dp(12), dp(8), dp(12), dp(8));
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                setResult(RESULT_CANCELED);
                finish();
            }
        });
        head.addView(close);
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hint = new TextView(this);
        hint.setTextSize(12);
        hint.setTextColor(0xFF6B7078);
        hint.setPadding(dp(18), 0, dp(18), dp(10));
        hint.setText(HINT);
        card.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        /* 移动 UA 在这一条路由上才成立：页面按 device-width 铺满整屏，直接摆出手机号表单 */
        s.setUserAgentString(DouyinWeb.LOGIN_UA);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        CookieManager.getInstance().setAcceptCookie(true);
        /* 抖音登录要经 passport/sso 的中转页种 sessionid，第三方 cookie 必须放行，
           否则 www.douyin.com 上永远读不到 sessionid（表现为「登录了还是未绑定」）。 */
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.addJavascriptInterface(new LoginBridge(), "DyLogin");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return blockAppJump(r.getUrl() == null ? "" : r.getUrl().toString());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return blockAppJump(url == null ? "" : url);
            }
        });
        card.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        /* 铺满全屏后自己吃掉状态栏/导航栏/键盘的 inset：卡片底部留出导航手势区，
           键盘弹出时把网页整体顶上去（adjustResize 在 edge-to-edge 下靠 inset）。 */
        card.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets ins) {
                card.setPadding(0, 0, 0, ins.getSystemWindowInsetBottom());
                return ins;
            }
        });

        setContentView(root);
        sessionAtStart = sessionValue(cookieHeader());
        Log.i(TAG, "sheet open, sessionAtStart=" + (sessionAtStart.isEmpty() ? "none" : "present"));
        loadLogin();
        poll(0);
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private void loadLogin() {
        if (web == null) return;
        java.util.Map<String, String> headers = new java.util.HashMap<String, String>();
        headers.put("Accept-Language", "zh-CN,zh;q=0.9");
        headers.put("Referer", DouyinWeb.SITE + "/");
        lastProbed = "";
        setHint(HINT);
        web.loadUrl(LOGIN_URL, headers);
    }

    /** 抖音网页会把「登录」跳去 App 的 deep link（snssdk1128://…），WebView 里没得接，直接拦掉。 */
    private boolean blockAppJump(String url) {
        String u = url.toLowerCase(java.util.Locale.ROOT);
        if (u.startsWith("http://") || u.startsWith("https://")) return false;
        if (u.startsWith("snssdk") || u.startsWith("aweme") || u.startsWith("douyin")
                || u.startsWith("intent:") || u.startsWith("bytedance")) {
            Log.i(TAG, "appjump blocked " + url);
            setHint("这里不支持跳转抖音 App，请在上面的登录框里用手机号登录");
        }
        return true;   // 其它自定义 scheme 一律不交给系统处理
    }

    private void poll(final int round) {
        if (captured || destroyed || round >= MAX_ROUNDS || web == null) return;
        web.postDelayed(new Runnable() {
            @Override public void run() {
                if (captured || destroyed || web == null) return;
                checkSession();
                probe();
                poll(round + 1);
            }
        }, POLL_MS);
    }

    /**
     * 登录判定的主判据：cookie 里的 sessionid 值相对进来时变了 → 这次网页登录已经成功。
     * 立即排一次保存（留 1.2s 让登录会话把 sid_tt/uid_tt 等一并种完再抓），不等 profile。
     */
    private void checkSession() {
        if (captured || web == null) return;
        final String cookie = cookieHeader();
        if (!cookie.equals(lastLoggedCookie)) {
            lastLoggedCookie = cookie;
            Log.i(TAG, "cookies=" + cookieNames(cookie));
        }
        String cur = sessionValue(cookie);
        if (cur.isEmpty() || cur.equals(sessionAtStart) || sessionSeen) return;
        sessionSeen = true;
        Log.i(TAG, "session appeared, schedule save");
        setHint("检测到登录，正在保存会话…");
        web.postDelayed(new Runnable() {
            @Override public void run() { saveNow(); }
        }, 1200);
    }

    /** sessionid / sid_tt 的值（没有就是空串）；值变化 = 新登录。 */
    private static String sessionValue(String cookie) {
        for (String part : cookie.split(";")) {
            String s = part.trim();
            if (s.startsWith("sessionid=")) return s.substring(10);
            if (s.startsWith("sid_tt=")) return s.substring(7);
        }
        return "";
    }

    /** 只记录 cookie 名（不落值），够判断登录会话有没有种下来。 */
    private static String cookieNames(String cookie) {
        StringBuilder b = new StringBuilder();
        for (String part : cookie.split(";")) {
            String s = part.trim();
            if (s.isEmpty()) continue;
            int eq = s.indexOf('=');
            if (b.length() > 0) b.append(',');
            b.append(eq > 0 ? s.substring(0, eq) : s);
        }
        return b.toString();
    }

    /** 保存会话：cookie 是硬条件，uid/昵称/头像有就带上，没有也不阻止绑定。 */
    private void saveNow() {
        if (captured || destroyed) return;
        String cookie = cookieHeader();
        if (cookie.isEmpty()) { setHint("没读到会话 cookie，请再登录一次"); return; }
        Log.i(TAG, "save uid=" + lastUid + " cookieLen=" + cookie.length());
        finishSave(cookie, lastUid, lastNick, lastAvatar);
    }

    /** 顺手问一次上游补账号信息（页内 fetch，抖音 JS 自动补签）；不成功不影响绑定。 */
    private void probe() {
        if (captured || web == null || (sessionSeen && lastUid > 0)) return;
        final String cookie = cookieHeader();
        String cur = sessionValue(cookie);
        if (cur.isEmpty() || cookie.equals(lastProbed)) return;
        lastProbed = cookie;
        String js = "(function(){try{fetch(" + JSONObject.quote(DouyinWeb.profileUrl())
                + ",{credentials:'include',headers:{'Accept':'application/json'}})"
                + ".then(function(r){return r.text();}).then(function(t){DyLogin.profile(t);})"
                + ".catch(function(e){});}catch(e){}})();";
        web.evaluateJavascript(js, null);
    }

    /** 整串 cookie（含 httpOnly 的 sessionid 与真实浏览器的 UIFID 等）。 */
    private String cookieHeader() {
        try {
            String c = CookieManager.getInstance().getCookie(DouyinWeb.SITE);
            if (c == null) return "";
            StringBuilder b = new StringBuilder();
            for (String part : c.split(";")) {
                String s = part.trim();
                if (s.isEmpty()) continue;
                if (b.length() > 0) b.append("; ");
                b.append(s);
            }
            return b.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private void finishSave(String cookie, long uid, String nick, String avatar) {
        if (destroyed || captured) return;
        captured = true;
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        p.edit()
                .putString(PREF_COOKIE, SecurePrefs.enc(cookie))
                .putLong(PREF_UID, uid)
                .putString(PREF_NICK, SecurePrefs.enc(nick))
                .putString(PREF_AVATAR, SecurePrefs.enc(avatar))
                .putLong(PREF_LOGIN_AT, System.currentTimeMillis())
                .apply();
        try { CookieManager.getInstance().flush(); } catch (Exception ignored) { }
        setHint("已绑定" + (nick.isEmpty() ? "" : " " + nick) + "，正在返回…");
        setResult(RESULT_OK);
        if (web != null) web.postDelayed(new Runnable() {
            @Override public void run() { finish(); }
        }, 350);
    }

    private void setHint(String text) {
        if (hint != null) hint.setText(text);
    }

    @Override
    public void onBackPressed() {
        setResult(RESULT_CANCELED);
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (web != null) {
            web.loadUrl("about:blank");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /** 页内 fetch profile/self 的回执：只补账号信息，绑定与否由会话决定。 */
    private final class LoginBridge {
        @JavascriptInterface
        public void profile(String raw) {
            if (captured || destroyed) return;
            Log.i(TAG, "profile raw len=" + (raw == null ? 0 : raw.length()));
            try {
                JSONObject root = tolerantRoot(raw);
                JSONObject prof = DouyinWeb.profileOf(root);
                long uid = prof.optLong("uid", 0);
                Log.i(TAG, "profile uid=" + uid + " keys=" + keysOf(root));
                if (uid <= 0) { lastProbed = ""; return; }   // 账号信息没拿到，下一轮再问
                lastUid = uid;
                lastNick = prof.optString("nickname");
                lastAvatar = prof.optString("avatar");
                runOnUiThread(new Runnable() {
                    @Override public void run() { saveNow(); }
                });
            } catch (Exception e) {
                lastProbed = "";   // 这次没问成，下一轮再试
            }
        }
    }

    /** profile/self 有时不带 status_code，有时把 user 包在 data 里；两种都认。 */
    private static JSONObject tolerantRoot(String raw) throws Exception {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty() || s.charAt(0) == '<') throw new Exception("not json");
        JSONObject j = new JSONObject(s);
        if (j.optJSONObject("user") != null) return j;
        JSONObject d = j.optJSONObject("data");
        if (d != null && d.optJSONObject("user") != null) return d;
        return j;
    }

    private static String keysOf(JSONObject j) {
        StringBuilder b = new StringBuilder();
        java.util.Iterator<String> it = j.keys();
        while (it.hasNext()) {
            if (b.length() > 0) b.append(',');
            b.append(it.next());
        }
        return b.toString();
    }
}
