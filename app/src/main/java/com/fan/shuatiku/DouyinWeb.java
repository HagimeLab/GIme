package com.fan.shuatiku;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 抖音网页接口的只读客户端：收藏 + 收藏夹 + 播放地址。
 *
 * <p>零 Android 依赖（只用 org.json），桌面能直接 javac 跑回归，与 {@link BiliWeb} 同一编排。
 *
 * <p><b>与 B 站的关键差别（2026-11-23 真上游探针实测）：</b>抖音收藏/详情接口在 a_bogus
 * 之外还有 Argus/UIFID + secsdk 逐请求签名层，纯原生重放 a_bogus 会被 403。所以本类
 * <b>只负责装配 URL 与解析响应</b>，真正的请求由登录后的真实 WebView 页内 fetch 发出
 * （抖音自己的 JS 自动补全全部签名），见 {@code DouyinWorker}。a_bogus 的纯算法实现
 * （{@link ABogus}）已验证正确，留作可能的原生旁路。
 *
 * <p>三条纪律照 B 站：① 页面永远拿不到 cookie 与上游直链；② 播放地址只交给回环代理；
 * ③ 全程只读。
 */
public final class DouyinWeb {

    static final String SITE = "https://www.douyin.com";
    /** 出站身份：签名第三链绑定 UA，必须与实际发请求的 UA 一字不差。 */
    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    /**
     * 移动端 UA（历史常量，当前登录流程<b>不用</b>，保留作实测记录）。
     *
     * <p>移动 UA 实测矩阵：带 enter_pc_once 偏好 cookie 时服务端仍回桌面 HTML；
     * 不带时是 APP 导流落地页（登录入口全是 snssdk 深链，WebView 接不住）。
     * 干净的手机号+验证码表单只在电脑版登录框的「验证码登录」页签里，
     * 故浮层「手机版」观感 = 桌面登录页 + 自动切页签 + 聚焦缩放短信栏。
     * 出站签名请求一律用桌面 {@link #UA}（签名第三链绑定 UA）。
     */
    public static final String LOGIN_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    static final String REFERER = "https://www.douyin.com/";
    static final int COUNT = 10;
    /** 合集作品的分页大小：服务端单页硬上限 15（count 填 20/50/101 都只回 15）。
        必须如实填 15 —— count>15 时「回包条数 < 请求条数」会让服务端把 has_more 置 0，
        大合集第二页就被误判成翻完了（2026-11-28 真机实测）。 */
    static final int MIX_PAGE = 15;

    private DouyinWeb() { }

    /** 上游拒绝/连不上统一抛这个；message 直接是给人看的那句。 */
    public static final class ApiError extends Exception {
        public final int code;
        ApiError(int code, String msg) { super(msg); this.code = code; }
    }

    /* ==================== URL 装配（不含 a_bogus，页内 fetch 由抖音 JS 补签） ==================== */

    /** 网页端公共参数。缺项会被风控盯上，照真实浏览器的一份固定值。 */
    static Map<String, String> commonParams() {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("device_platform", "webapp");
        m.put("aid", "6383");
        m.put("channel", "channel_pc_web");
        m.put("pc_client_type", "1");
        m.put("version_code", "170400");
        m.put("version_name", "17.4.0");
        m.put("cookie_enabled", "true");
        m.put("screen_width", "1536");
        m.put("screen_height", "864");
        m.put("browser_language", "zh-CN");
        m.put("browser_platform", "Win32");
        m.put("browser_name", "Chrome");
        m.put("browser_version", "131.0.0.0");
        m.put("browser_online", "true");
        m.put("engine_name", "Blink");
        m.put("engine_version", "131.0.0.0");
        m.put("os_name", "Windows");
        m.put("os_version", "10");
        m.put("cpu_core_num", "8");
        m.put("device_memory", "8");
        m.put("platform", "PC");
        m.put("downlink", "10");
        m.put("effective_type", "4g");
        m.put("round_trip_time", "50");
        return m;
    }

    /** 全部收藏（POST，但参数都在 query；body 空）。 */
    public static String collectionUrl(long cursor, int count) {
        Map<String, String> m = commonParams();
        m.put("cursor", String.valueOf(cursor));
        m.put("count", String.valueOf(count));
        return SITE + "/aweme/v1/web/aweme/listcollection/?" + qs(m);
    }

    /** 我创建的收藏夹列表。 */
    public static String collectsUrl(long cursor, int count) {
        Map<String, String> m = commonParams();
        m.put("cursor", String.valueOf(cursor));
        m.put("count", String.valueOf(count));
        return SITE + "/aweme/v1/web/collects/list/?" + qs(m);
    }

    /** 某个收藏夹里的条目。 */
    public static String collectsVideoUrl(String collectsId, long cursor, int count) {
        Map<String, String> m = commonParams();
        m.put("collects_id", collectsId);
        m.put("cursor", String.valueOf(cursor));
        m.put("count", String.valueOf(count));
        return SITE + "/aweme/v1/web/collects/video/list/?" + qs(m);
    }

    /** 单条作品详情（取播放地址）。 */
    public static String detailUrl(String awemeId) {
        Map<String, String> m = commonParams();
        m.put("aweme_id", awemeId);
        return SITE + "/aweme/v1/web/aweme/detail/?" + qs(m);
    }

    /** 我收藏的合集列表（收藏页「合集」那一栏，返回 mix_infos）。 */
    public static String mixListUrl(long cursor, int count) {
        Map<String, String> m = commonParams();
        m.put("cursor", String.valueOf(cursor));
        m.put("count", String.valueOf(count));
        return SITE + "/aweme/v1/web/mix/listcollection/?" + qs(m);
    }

    /** 某个合集里的作品（返回 aweme_list + mix_info）。 */
    public static String mixAwemeUrl(String mixId, long cursor, int count) {
        Map<String, String> m = commonParams();
        m.put("mix_id", mixId);
        m.put("cursor", String.valueOf(cursor));
        m.put("count", String.valueOf(count));
        return SITE + "/aweme/v1/web/mix/aweme/?" + qs(m);
    }

    /** 登录自检：拿得到自己的 uid 才算登录着。 */
    public static String profileUrl() {
        return SITE + "/aweme/v1/web/user/profile/self/?" + qs(commonParams());
    }

    /* ==================== 纯解析（回归打这里） ==================== */

    private static void put(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (Exception e) { /* 缺省即可 */ }
    }

    /**
     * 响应体 → 根对象。三类失败分开说（处置动作不同）：
     * HTML/非 JSON → 登录态失效或风控；status_code!=0 → 上游业务错误；空 → 风控。
     * 抖音成功响应的数据就在根上（aweme_list / collects / user 等），故返回根对象。
     */
    public static JSONObject dataOf(String raw) throws ApiError {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) throw new ApiError(-1, "抖音回了个空响应，可能被风控拦了，过一会儿再试");
        if (s.charAt(0) == '<') {
            throw new ApiError(-1, "抖音返回的是网页而不是接口数据 —— 登录态多半失效，请重新绑定");
        }
        JSONObject j;
        try { j = new JSONObject(s); }
        catch (Exception e) {
            /* 风控网关会回纯文本，比如 "Blocked by ArgusSecurityPlugin Uifid Not Found"、
               "Signature Not Found"、"Unsupported path(Janus)"。这类要原样端出去，
               吞成「没看懂抖音的返回」只会让人无从下手。 */
            if (s.length() <= 90 && s.indexOf('{') < 0 && s.indexOf('[') < 0) {
                throw new ApiError(-1, "抖音风控拦截：" + s);
            }
            throw new ApiError(-1, "没看懂抖音的返回（不是 JSON）");
        }
        int code = j.optInt("status_code", -1);
        if (code == 0) return j;
        String msg = j.optString("status_msg", "");
        if (msg.isEmpty()) msg = j.optString("message", "");
        /* 8 / 2154 等是未登录/登录失效一类；其余把上游原话端出去。 */
        if (code == 8 || code == 2154 || code == 2190) {
            throw new ApiError(code, "登录态已经失效，请重新绑定抖音");
        }
        throw new ApiError(code, msg.isEmpty() ? "抖音拒绝了这次请求（" + code + "）"
                : msg + "（" + code + "）");
    }

    /** 收藏条目页 → {list:[…], hasMore, cursor}。 */
    public static JSONObject itemsOf(JSONObject root) {
        JSONArray out = new JSONArray();
        JSONArray arr = root.optJSONArray("aweme_list");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (a != null) out.put(itemOf(a));
            }
        }
        JSONObject o = new JSONObject();
        put(o, "list", out);
        put(o, "hasMore", root.optInt("has_more", 0) == 1);
        put(o, "cursor", root.optLong("cursor", 0));
        return o;
    }

    /** 单条作品 → 页面形状（对齐 bili itemOf 口径）。 */
    public static JSONObject itemOf(JSONObject a) {
        JSONObject o = new JSONObject();
        put(o, "id", a.optString("aweme_id"));
        put(o, "title", a.optString("desc"));
        JSONObject author = a.optJSONObject("author");
        put(o, "upper", author == null ? "" : author.optString("nickname"));
        put(o, "favTime", a.optLong("create_time", 0));
        JSONObject video = a.optJSONObject("video");
        String cover = "";
        long duration = 0;
        if (video != null) {
            cover = firstUrl(video.optJSONObject("cover"));
            if (cover.isEmpty()) cover = firstUrl(video.optJSONObject("origin_cover"));
            duration = video.optLong("duration", 0) / 1000L;   // 上游毫秒 → 秒
        }
        put(o, "cover", https(cover));
        put(o, "duration", duration);
        boolean imagePost = a.optJSONArray("images") != null && a.optJSONArray("images").length() > 0;
        put(o, "playable", !imagePost && video != null);
        if (imagePost) put(o, "note", "暂不支持图文作品");
        else if (video == null) put(o, "note", "这条没有可播视频");
        return o;
    }

    /** 收藏夹列表 → [{id,title,count}]。 */
    public static JSONObject collectsOf(JSONObject root) {
        JSONArray out = new JSONArray();
        JSONArray arr = root.optJSONArray("collects");
        if (arr == null) arr = root.optJSONArray("collects_list");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.optJSONObject(i);
                if (c == null) continue;
                JSONObject o = new JSONObject();
                put(o, "id", c.optString("collects_id"));
                put(o, "title", c.optString("collects_name"));
                put(o, "count", c.optInt("total_number", c.optInt("collects_count", 0)));
                out.put(o);
            }
        }
        JSONObject o = new JSONObject();
        put(o, "folders", out);
        put(o, "hasMore", root.optInt("has_more", 0) == 1);
        put(o, "cursor", root.optLong("cursor", 0));
        return o;
    }

    /**
     * 收藏合集列表 → {mixes:[{id,title,count,cover,upper}], hasMore, cursor}。
     *
     * <p>上游把合集的字段摊在 {@code mix_infos} 的每一项里（也有版本叫 {@code mix_list}），
     * 作品数在不同返回里落在不同键上，所以这里按若干个候选键依次取，取不到就记 0——
     * 少一个数字不影响点开看，字段猜错导致整页报错才真的糟。
     */
    public static JSONObject mixesOf(JSONObject root) {
        JSONArray out = new JSONArray();
        JSONArray arr = root.optJSONArray("mix_infos");
        if (arr == null) arr = root.optJSONArray("mix_list");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.optJSONObject(i);
                if (c == null) continue;
                /* 有的版本把真正的合集对象嵌在 mix_info 里 */
                JSONObject inner = c.optJSONObject("mix_info");
                JSONObject base = inner != null ? inner : c;
                String id = base.optString("mix_id", c.optString("mix_id", ""));
                if (id.isEmpty()) continue;
                JSONObject o = new JSONObject();
                put(o, "id", id);
                put(o, "title", base.optString("mix_name", c.optString("mix_name", "合集")));
                JSONObject author = base.optJSONObject("author");
                if (author == null) author = c.optJSONObject("author");
                put(o, "upper", author == null ? "" : author.optString("nickname"));
                String cover = firstUrl(base.optJSONObject("cover_url"));
                if (cover.isEmpty()) cover = firstUrl(c.optJSONObject("cover_url"));
                if (cover.isEmpty()) cover = firstUrl(base.optJSONObject("mix_pic"));
                put(o, "cover", https(cover));
                put(o, "count", mixCount(base, c));
                out.put(o);
            }
        }
        JSONObject o = new JSONObject();
        put(o, "mixes", out);
        put(o, "hasMore", root.optInt("has_more", 0) == 1);
        put(o, "cursor", root.optLong("cursor", 0));
        return o;
    }

    /** 合集集数：只认「合集里有多少集」，不能拿作者作品数/播放量/收藏数冒充。
        实测 listcollection 的 statis 里是：
          updated_to_episode=30 / has_updated_episode=30（这个合集已更新到第 30 集）
          collect_vv=27618（收藏数）、play_vv=2825499（播放量）——这两个绝不能当集数，
        之前按它们回填，才把 30 集显示成了 27616 集。 */
    static int mixCount(JSONObject base, JSONObject raw) {
        JSONObject statis = base.optJSONObject("statis");
        if (statis == null) statis = raw.optJSONObject("statis");
        if (statis != null) {
            int n = statis.optInt("updated_to_episode", 0);
            if (n <= 0) n = statis.optInt("total_episodes", 0);
            if (n <= 0) n = statis.optInt("episode_count", 0);
            if (n <= 0) n = statis.optInt("has_updated_episode", 0);
            if (n > 0) return n;
        }
        int n = base.optInt("mix_total", 0);
        if (n <= 0) n = base.optInt("video_count", 0);
        if (n <= 0) n = base.optInt("item_count", 0);
        return Math.max(n, 0);
    }

    /**
     * 作品详情 → 播放地址。url 不回页面，只回给原生代理。
     * playwm → play 去水印；优先 play_addr（h264，兼容性最好）。
     */
    public static JSONObject playOf(JSONObject aweme) {
        JSONObject o = new JSONObject();
        JSONObject video = aweme == null ? null : aweme.optJSONObject("video");
        String url = "";
        /* 主地址 + 全部备用 CDN：某些节点会对个别作品回 403/404（失效或受限），
           只拿 url_list[0] 就没有退路。这里把同族备用地址一并收齐，交给代理层逐個退避。 */
        JSONArray urls = new JSONArray();
        if (video != null) {
            appendUrls(urls, video.optJSONObject("play_addr"));
            appendUrls(urls, video.optJSONObject("play_addr_265"));
            JSONArray bitRate = video.optJSONArray("bit_rate");
            if (bitRate != null) {
                for (int i = 0; i < bitRate.length(); i++) {
                    JSONObject br = bitRate.optJSONObject(i);
                    if (br != null) appendUrls(urls, br.optJSONObject("play_addr"));
                }
            }
        }
        if (urls.length() > 0) url = urls.optString(0, "");
        put(o, "url", url);
        put(o, "urls", urls);
        put(o, "title", aweme == null ? "" : aweme.optString("desc"));
        put(o, "duration", video == null ? 0 : video.optLong("duration", 0) / 1000L);
        /* 视频帧的真实宽高：播放器在 metadata 到达前拿它排版，避免「先进一个 16:9
           框、元数据到了再塌成竖屏/横屏」的跳变（封面比例常被裁剪，不可靠）。 */
        put(o, "width", video == null ? 0 : video.optInt("width", 0));
        put(o, "height", video == null ? 0 : video.optInt("height", 0));
        JSONObject author = aweme == null ? null : aweme.optJSONObject("author");
        put(o, "upper", author == null ? "" : author.optString("nickname"));
        put(o, "cover", https(video == null ? "" : firstUrl(video.optJSONObject("cover"))));
        return o;
    }

    /** 把一个 play_addr 的 url_list 全部去水印后追加进 urls（去重）。 */
    private static void appendUrls(JSONArray urls, JSONObject addr) {
        if (addr == null) return;
        JSONArray arr = addr.optJSONArray("url_list");
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            String u = deWatermark(arr.optString(i, ""));
            if (u.isEmpty()) continue;
            boolean dup = false;
            for (int j = 0; j < urls.length(); j++) {
                if (u.equals(urls.optString(j))) { dup = true; break; }
            }
            if (!dup) urls.put(u);
        }
    }

    /** 详情响应里的作品对象（detail 接口包一层 aweme_detail）。 */
    public static JSONObject awemeOfDetail(JSONObject root) {
        JSONObject a = root.optJSONObject("aweme_detail");
        if (a != null) return a;
        return root.optJSONObject("aweme");
    }

    /** 登录自检 → {uid,nickname,avatar}；uid>0 才算登录。 */
    public static JSONObject profileOf(JSONObject root) {
        JSONObject user = root.optJSONObject("user");
        JSONObject o = new JSONObject();
        long uid = 0;
        String nick = "", avatar = "";
        if (user != null) {
            uid = user.optLong("uid", 0);
            if (uid == 0) uid = parseLong(user.optString("uid"));
            nick = user.optString("nickname");
            avatar = firstUrl(user.optJSONObject("avatar_thumb"));
            if (avatar.isEmpty()) avatar = user.optString("avatar_url", "");
        }
        put(o, "uid", uid);
        put(o, "nickname", nick);
        put(o, "avatar", https(avatar));
        return o;
    }

    /** url_list 取第一个非空。 */
    static String firstUrl(JSONObject addr) {
        if (addr == null) return "";
        JSONArray arr = addr.optJSONArray("url_list");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String u = arr.optString(i, "");
                if (!u.isEmpty()) return u;
            }
        }
        return addr.optString("uri", "");
    }

    /** playwm → play（去水印）。只替换路径段里的 playwm，不动 query。 */
    static String deWatermark(String url) {
        if (url == null) return "";
        return url.replace("/playwm/", "/play/").replace("/playwm?", "/play?");
    }

    /** 封面/头像一律升 https（net_sec 只对回环放行明文）。 */
    public static String https(String url) {
        if (url == null) return "";
        String u = url.trim();
        if (u.startsWith("http://")) return "https://" + u.substring("http://".length());
        return u;
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; }
    }

    /* ==================== query 编码 ==================== */

    static String qs(Map<String, String> q) {
        if (q == null || q.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : q.entrySet()) {
            if (b.length() > 0) b.append('&');
            b.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return b.toString();
    }

    static String enc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        byte[] by = s.getBytes(StandardCharsets.UTF_8);
        for (byte x : by) {
            int c = x & 0xFF;
            boolean unreserved = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~';
            if (unreserved) b.append((char) c);
            else { b.append('%'); b.append(Integer.toHexString(c | 0x100).substring(1).toUpperCase()); }
        }
        return b.toString();
    }
}