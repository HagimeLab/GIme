package com.fan.shuatiku;

import android.content.Context;
import android.util.Log;
import android.webkit.CookieManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class BiliSmsLogin {
    static final String PASSPORT = "https://passport.bilibili.com";
    static final String SITE = "https://www.bilibili.com";
    private static final String LOCALE = "{\"c_locale\":{\"language\":\"zh\",\"region\":\"CN\"},\"always_translate\":true}";

    private BiliSmsLogin() {}

    public static final class ApiError extends Exception {
        public final int code;
        ApiError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    public static final class Captcha {
        String type;
        String token;
        String gt;
        String challenge;
        String imageUrl;
    }

    public static final class Verified {
        String validate;
        String seccode;
        String challenge;
        String lotNumber;
        String captchaOutput;
        String passToken;
        String genTime;
        String imageCode;
    }

    public static final class Account {
        public final String cookie;
        public final long mid;
        public final String uname;
        public final String face;
        Account(String cookie, long mid, String uname, String face) {
            this.cookie = cookie;
            this.mid = mid;
            this.uname = uname;
            this.face = face;
        }
    }

    public static final class Session {
        private final Context context;
        private final String ua;
        final LinkedHashMap<String, String> cookies = new LinkedHashMap<String, String>();

        Session(Context context) {
            this.context = context.getApplicationContext();
            this.ua = DeepSeekLoginActivity.loginUa(context);
            String existing = CookieManager.getInstance().getCookie(SITE);
            absorbCookieHeader(existing);
            for (String name : new String[]{"SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5", "sid"}) {
                cookies.remove(name);
            }
        }

        private void absorbCookieHeader(String header) {
            if (header == null) return;
            for (String part : header.split(";")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length == 2 && !kv[0].isEmpty()) cookies.put(kv[0], kv[1]);
            }
        }

        String cookieHeader() {
            StringBuilder b = new StringBuilder();
            for (Map.Entry<String, String> e : cookies.entrySet()) {
                if (b.length() > 0) b.append("; ");
                b.append(e.getKey()).append('=').append(e.getValue());
            }
            return b.toString();
        }

        String buvid() {
            String b = cookies.get("buvid3");
            return b == null ? "" : b;
        }
    }

    public static Session session(Context context) throws Exception {
        Session s = new Session(context);
        if (s.buvid().isEmpty()) {
            Response finger = exchange(null, "GET", "https://api.bilibili.com/x/frontend/finger/spi", s.cookieHeader(), null);
            JSONObject root = json(finger.body);
            JSONObject data = root.optJSONObject("data");
            if (data != null) {
                String b3 = data.optString("b_3");
                String b4 = data.optString("b_4");
                if (!b3.isEmpty()) s.cookies.put("buvid3", b3);
                if (!b4.isEmpty()) s.cookies.put("buvid4", b4);
            }
        }
        if (s.buvid().isEmpty()) throw new ApiError(-1, "没能取得 B 站设备标识");
        return s;
    }

    public static Captcha captcha(Session session) throws Exception {
        String query = "source=main_h5&buvid=" + enc(session.buvid())
                + "&x-bili-locale-json=" + enc(LOCALE) + "&x-bili-redirect=1";
        Response r = exchange(session, "GET", PASSPORT + "/x/passport-login/captcha?" + query, session.cookieHeader(), null);
        JSONObject data = result(r);
        Captcha c = new Captcha();
        c.type = data.optString("recaptcha_type", data.optString("type"));
        c.token = data.optString("recaptcha_token", data.optString("token"));
        JSONObject gt = data.optJSONObject("geetest");
        if (gt != null) {
            c.gt = gt.optString("gt");
            c.challenge = gt.optString("challenge");
        }
        c.gt = data.optString("gee_gt", c.gt);
        c.challenge = data.optString("gee_challenge", c.challenge);
        if ("img".equals(c.type)) {
            c.imageUrl = "https://api.bilibili.com/x/recaptcha/img?_=" + System.currentTimeMillis()
                    + "&token=" + enc(c.token);
        }
        debug("captcha type=" + c.type + " tokenLen=" + len(c.token)
                + " challengeLen=" + len(c.challenge));
        return c;
    }

    public static String sendCode(Session session, Captcha captcha, Verified verified,
                                  String tel, String cid) throws Exception {
        LinkedHashMap<String, String> form = new LinkedHashMap<String, String>();
        form.put("source", "main_h5");
        form.put("tel", tel);
        form.put("cid", cid);
        if ("geetest".equals(captcha.type)) {
            form.put("validate", verified.validate);
            form.put("token", captcha.token);
            form.put("seccode", verified.seccode);
            form.put("challenge", verified.challenge);
        } else if ("geetest4".equals(captcha.type)) {
            form.put("lot_number", verified.lotNumber);
            form.put("token", captcha.token);
            form.put("captcha_output", verified.captchaOutput);
            form.put("pass_token", verified.passToken);
            form.put("gen_time", verified.genTime);
        } else {
            form.put("captcha", verified.imageCode);
            form.put("token", captcha.token);
        }
        Response r = post(session, PASSPORT + "/x/passport-login/web/sms/send", form);
        debug("sms/send validateLen=" + len(verified.validate) + " seccodeLen=" + len(verified.seccode)
                + " challengeLen=" + len(verified.challenge));
        JSONObject data = result(r);
        String key = data.optString("captcha_key");
        if (key.isEmpty()) throw new ApiError(-1, "发码成功但没拿到 captcha_key");
        return key;
    }

    public static Account login(Session session, String tel, String cid, String code, String captchaKey) throws Exception {
        LinkedHashMap<String, String> form = new LinkedHashMap<String, String>();
        form.put("cid", cid);
        form.put("tel", tel);
        form.put("code", code);
        form.put("source", "main_h5");
        form.put("captcha_key", captchaKey);
        form.put("go_url", PASSPORT + "/login");
        form.put("keep", "true");
        Response r = post(session, PASSPORT + "/x/passport-login/web/login/sms", form);
        debug("login/sms submitted");
        JSONObject data = result(r);
        String url = data.optString("url");
        if (url.isEmpty()) throw new ApiError(-1, "登录成功但没拿到跨域地址");
        exchange(session, "GET", url, session.cookieHeader(), null);
        String cookie = session.cookieHeader();
        JSONObject nav = BiliWeb.nav(cookie);
        long mid = nav.optLong("mid");
        if (mid <= 0) throw new ApiError(-1, "没拿到有效登录会话，请重试");
        return new Account(cookie, mid, nav.optString("uname"), nav.optString("face"));
    }

    private static Response post(Session session, String url, LinkedHashMap<String, String> form) throws Exception {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (body.length() > 0) body.append('&');
            body.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return exchange(session, "POST", url, session.cookieHeader(), body.toString());
    }

    private static Response exchange(Session session, String method, String url, String cookie, String body) throws Exception {
        URI current = new URI(url);
        String payload = body;
        for (int hop = 0; hop < 6; hop++) {
            String requestCookie = session == null ? cookie : session.cookieHeader();
            HttpURLConnection c = (HttpURLConnection) current.toURL().openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            c.setRequestMethod(method);
            String ua = session == null ? DeepSeekWeb.UA : session.ua;
            c.setRequestProperty("User-Agent", ua);
            c.setRequestProperty("Referer", PASSPORT + "/login");
            c.setRequestProperty("Accept", "application/json, text/plain, */*");
            c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            if (requestCookie != null && !requestCookie.isEmpty()) c.setRequestProperty("Cookie", requestCookie);
            if (payload != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                c.setRequestProperty("Origin", PASSPORT);
                byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = c.getOutputStream()) { out.write(bytes); }
            }
            int status = c.getResponseCode();
            collectCookies(session, c.getHeaderFields());
            if (status >= 300 && status < 400) {
                String location = c.getHeaderField("Location");
                c.disconnect();
                if (location == null || location.isEmpty()) throw new ApiError(-status, "重定向缺少地址");
                current = current.resolve(location);
                if (status == 303) method = "GET";
                payload = null;
                continue;
            }
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = readAll(in);
            c.disconnect();
            return new Response(status, text);
        }
        throw new ApiError(-1, "重定向次数过多");
    }

    private static void collectCookies(Session session, Map<String, List<String>> headers) {
        if (session == null || headers == null) return;
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() == null || !"set-cookie".equals(e.getKey().toLowerCase(Locale.US))) continue;
            for (String line : e.getValue()) {
                String first = line.split(";", 2)[0];
                String[] kv = first.split("=", 2);
                if (kv.length == 2 && !kv[0].trim().isEmpty()) session.cookies.put(kv[0].trim(), kv[1]);
            }
        }
    }

    private static JSONObject result(Response response) throws Exception {
        if (response.status != 200) throw new ApiError(-response.status, "B 站登录接口 HTTP " + response.status);
        JSONObject root = json(response.body);
        int code = root.optInt("code", -1);
        if (code != 0) {
            String msg = root.optString("message", "");
            debug("api error code=" + code + " message=" + msg);
            throw new ApiError(code, msg.isEmpty() ? "B 站拒绝了请求（" + code + "）" : msg + "（" + code + "）");
        }
        JSONObject data = root.optJSONObject("data");
        return data == null ? new JSONObject() : data;
    }

    private static JSONObject json(String raw) throws Exception {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty() || s.charAt(0) == '<') throw new ApiError(-1, "B 站返回的不是接口数据");
        try { return new JSONObject(s); }
        catch (Exception e) { throw new ApiError(-1, "没看懂 B 站的返回"); }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    static String enc(String value) {
        if (value == null) return "";
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (Exception e) { return value; }
    }

    static String dec(String value) {
        try { return URLDecoder.decode(value, "UTF-8"); }
        catch (Exception e) { return value; }
    }

    private static int len(String value) { return value == null ? 0 : value.length(); }

    private static void debug(String message) {
        if (BuildConfig.DEBUG) Log.i("BiliSmsLogin", message);
    }

    private static final class Response {
        final int status;
        final String body;
        Response(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }
}