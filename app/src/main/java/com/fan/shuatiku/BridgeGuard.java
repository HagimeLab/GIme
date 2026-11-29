package com.fan.shuatiku;

import java.util.Locale;

/**
 * JS 桥的入参闸门。
 *
 * <p>桥方法（{@code Android.xxx}）对页面完全开放：页面里任何一段脚本都能拿任意参数
 * 调它们。页面自己的代码是可信的，但「可信」不等于「不会出错」——一次拼接失误、
 * 一段模型生成的链接、一个被污染的历史消息，都可能把 {@code javascript:} 之类的东西
 * 送到 {@link android.content.Intent} 或下载器里。P0 只做低风险项：
 * 协议白名单、长度上限、下载源白名单，以及带 id 的回调必须配对。
 *
 * <p>刻意不依赖 Android：这些规则要能在桌面 javac 上直接跑单测（见 {@code tools/BridgeTest.java}），
 * 不必起模拟器就能验证「非法入参一定被拒」。origin 校验、按页面分组注入等彻底改造留到 P3。
 *
 * <p>每个方法都返回「人话原因」，通过返回 {@code null}；调用方拿原因打一行日志即可，
 * 不用在桥方法里重复拼字符串。
 */
public final class BridgeGuard {

    /** URL 统一长度上限。正常发布页、接口地址都远小于这个数。 */
    static final int MAX_URL = 2048;

    /** 回调 id 的长度上限。页面生成的是 {@code c12} / {@code mcp3} 这种，很短。 */
    static final int MAX_ID = 64;

    /** 请求体上限。附件长文按 18000 字切段上行，加上系统提示与历史也远用不到 512KB。 */
    static final int MAX_BODY = 512 * 1024;

    /** MCP 回包上限。工具返回整库题目时可能很大，留 4MB。 */
    static final int MAX_REPLY = 4 * 1024 * 1024;

    /**
     * 允许下载安装包的主机。
     *
     * <p>与 {@link DownloadSources#forFile} 生成的六个入口一一对应。下载器会把
     * 拿到的东西直接交给系统安装页，所以这里必须白名单而不是只判协议。
     */
    private static final String[] DOWNLOAD_HOSTS = {
            "cdn.jsdelivr.net",
            "fastly.jsdelivr.net",
            "testingcf.jsdelivr.net",
            "gcore.jsdelivr.net",
            "github.com",
            "raw.githubusercontent.com",
            /* Gitee 是国内镜像：DownloadSources 对 .apk 排的第一位就是它。
               名单里漏掉这条时，点更新会直接被判「地址不可信」——最该走通的
               那条路反而永远走不通。 */
            "gitee.com",
    };

    private BridgeGuard() {
    }

    /** 回调 id：只允许字母数字和 {@code _ -}，长度受限。 */
    static boolean okId(String id) {
        if (id == null) return false;
        int n = id.length();
        if (n == 0 || n > MAX_ID) return false;
        for (int i = 0; i < n; i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    /** 交给系统浏览器打开的地址：只允许 http(s)。 */
    static String navUrl(String url) {
        return webUrl(url, true);
    }

    /**
     * 指纹体检地址：同样只允许 http(s)，但允许空串（空表示用内置默认值）。
     */
    static String probeUrl(String url) {
        if (url == null || url.trim().isEmpty()) return null;
        return webUrl(url, true);
    }

    /** 大肥鱼请求地址：内置通道的 {@code builtin://deepseek} 或 http(s)。 */
    static String chatUrl(String url) {
        if (url == null || url.trim().isEmpty()) return "空地址";
        String u = url.trim();
        if (u.length() > MAX_URL) return "地址太长";
        String lower = u.toLowerCase(Locale.ROOT);
        if (lower.startsWith("builtin://deepseek")) return null;
        return webUrl(u, true);
    }

    /**
     * 更新包下载地址：必须 https、必须落在发布源白名单里、必须是 release 目录下的 apk。
     *
     * <p>这条比 {@link #navUrl} 严得多——它进的是系统下载器，下完直接拉安装页。
     */
    static String downloadUrl(String url) {
        if (url == null || url.trim().isEmpty()) return "空地址";
        String u = url.trim();
        if (u.length() > MAX_URL) return "地址太长";
        String lower = u.toLowerCase(Locale.ROOT);
        /* 下载器不能接受任意协议；明文 http 还允许中间人换包，一律只认 https */
        if (!lower.startsWith("https://")) return "下载地址必须是 https";

        int hostStart = "https://".length();
        int pathStart = u.indexOf('/', hostStart);
        if (pathStart < 0) return "下载地址缺少仓库路径";
        String host = lower.substring(hostStart, pathStart);
        int at = host.indexOf('@');
        if (at >= 0) return "下载地址不允许带用户信息";
        int colon = host.indexOf(':');
        if (colon >= 0) host = host.substring(0, colon);
        if (!inDownloadHosts(host)) return "不在允许的下载源里：" + host;

        String path = u.substring(pathStart);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int hash = path.indexOf('#');
        if (hash >= 0) path = path.substring(0, hash);
        /* 两种仓库路径形状：
           GitHub / jsDelivr → /HagimeLab/GIme/... + release 目录；
           Gitee 镜像        → /hagemilab/gi/releases/download/<tag>/<file>。
           后者是小写仓库名，用前者那套大小写敏感的规则永远匹配不上。 */
        if ("gitee.com".equals(host)) {
            if (path.indexOf("/hagemilab/gi/") < 0) return "路径不在本仓库镜像里";
            if (path.indexOf("/releases/download/") < 0) return "路径不在镜像的发布下载目录下";
        } else {
            if (path.indexOf("/HagimeLab/GIme") < 0) return "路径不在本仓库里";
            if (path.indexOf("/release/") < 0 && path.indexOf("/releases/download/") < 0) {
                return "路径不在 release 目录下";
            }
        }
        if (!path.toLowerCase(Locale.ROOT).endsWith(".apk")) return "不是 apk 文件";
        return null;
    }

    /** 请求体长度上限。 */
    static String body(String s) {
        if (s == null) return "空请求体";
        if (s.length() > MAX_BODY) return "请求体太长（" + s.length() + " 字符）";
        return null;
    }

    /** MCP 回包长度上限；{@code null} 视为空串，与原有语义一致。 */
    static String reply(String json) {
        if (json == null) return null;
        if (json.length() > MAX_REPLY) return "回包太长（" + json.length() + " 字符）";
        return null;
    }

    /* ==================== 哔哩哔哩收藏（v1.1.7 P5） ==================== */

    /**
     * 收藏夹 id：纯数字。
     *
     * <p>这个值来自上游 {@code folders()} 的 {@code mediaId}，本来是 JSON 里的 long，
     * 但经页面绕一圈回来就成了字符串。只认数字，长度卡在 20 位（long 的十进制上限是
     * 19 位，留一位余量）——既能挡住 {@code 1 OR 1=1} 这类拼接，也不会误伤真实 id。
     */
    static String biliFid(String fid) {
        if (fid == null || fid.trim().isEmpty()) return "收藏夹 id 为空";
        String s = fid.trim();
        if (s.length() > 20) return "收藏夹 id 太长";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return "收藏夹 id 只能是数字";
        }
        return null;
    }

    /**
     * 视频 id：{@code BV} 开头 + 10 位字母数字，或 {@code av} + 数字。
     *
     * <p>页面只从列表里拿 {@code bvid} 再传回来，形状是确定的；这里钉死形状，
     * 免得一个被污染的历史字符串进了上游请求路径。
     */
    static String biliBvid(String bvid) {
        if (bvid == null || bvid.trim().isEmpty()) return "视频 id 为空";
        String s = bvid.trim();
        if (s.length() > 20) return "视频 id 太长";
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("av")) {
            String num = s.substring(2);
            if (num.isEmpty()) return "av 号缺少数字";
            for (int i = 0; i < num.length(); i++) {
                char c = num.charAt(i);
                if (c < '0' || c > '9') return "av 号只能是数字";
            }
            return null;
        }
        if (s.length() == 12 && s.charAt(0) == 'B' && s.charAt(1) == 'V') {
            for (int i = 2; i < 12; i++) {
                char c = s.charAt(i);
                boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
                if (!ok) return "bvid 含非法字符";
            }
            return null;
        }
        return "视频 id 形状不对（要 BV 号或 av 号）";
    }

    /** 收藏夹分页：1..100。上游一页 20 条，100 页够翻两千条。 */
    static String biliPn(int pn) {
        if (pn < 1 || pn > 100) return "页码超出范围（1-100）";
        return null;
    }

    /** 视频分 P：1..1000。上游一个稿件不会有比这更多的分 P。 */
    static String biliPage(int page) {
        if (page < 1 || page > 1000) return "分 P 超出范围（1-1000）";
        return null;
    }

    /* ==================== 抖音收藏 ==================== */

    /**
     * 抖音作品 id / 收藏夹 id：纯数字，15..20 位。
     * aweme_id 与 collects_id 都是 19 位左右的雪花 id；只认数字、卡长度，
     * 挡住拼接也免得一个被污染的历史字符串进了上游请求路径。
     */
    static String dyId(String id) {
        if (id == null || id.trim().isEmpty()) return "id 为空";
        String s = id.trim();
        if (s.length() < 1 || s.length() > 20) return "id 长度不对";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return "id 只能是数字";
        }
        return null;
    }

    /** 收藏翻页游标：0..Long.MAX，负数拒。上游 cursor 是毫秒级游标，非页码。 */
    static String dyCursor(long cursor) {
        if (cursor < 0) return "游标不能为负";
        return null;
    }

    /** 合集 id：纯数字，≤ 30 位（mix_id 是雪花号量级；不设小上限以免换号段时误伤）。 */
    static String mixId(String id) {
        if (id == null || id.trim().isEmpty()) return "合集 id 为空";
        String s = id.trim();
        if (s.length() > 30) return "合集 id 太长";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return "合集 id 只能是数字";
        }
        return null;
    }

    /* ==================== 本地视频库 ==================== */

    /**
     * 本地视频 id：{@code lv} + 16 位小写 hex（{@link LocalVideoStore} 发号形状）。
     * 钉死形状，免得被污染的历史字符串拼进文件路径或播放票。
     */
    static String lvId(String id) {
        if (id == null || id.trim().isEmpty()) return "本地视频 id 为空";
        String s = id.trim();
        if (s.length() != 18 || s.charAt(0) != 'l' || s.charAt(1) != 'v') return "本地视频 id 形状不对";
        for (int i = 2; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return "本地视频 id 含非法字符";
        }
        return null;
    }

    /**
     * http(s) 地址的公共判定。
     *
     * <p>只判协议不看主机：浏览器的最终防护在系统那边，而 P0 的目标是
     * 「别把 {@code javascript:} / {@code file:} / {@code intent:} 送进 Intent」。
     */
    private static String webUrl(String url, boolean allowHttp) {
        if (url == null || url.trim().isEmpty()) return "空地址";
        String u = url.trim();
        if (u.length() > MAX_URL) return "地址太长";
        String lower = u.toLowerCase(Locale.ROOT);
        int scheme;
        if (lower.startsWith("https://")) scheme = "https://".length();
        else if (allowHttp && lower.startsWith("http://")) scheme = "http://".length();
        else return "只允许 http(s) 地址";
        /* 光有协议头没有主机（https:// 后面直接是斜杠或结束）也是废地址，
           送进 Intent 只会抛 ActivityNotFound，不如在这里就拒掉。 */
        int hostEnd = u.length();
        for (int i = scheme; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c == '/' || c == '?' || c == '#') { hostEnd = i; break; }
        }
        String host = u.substring(scheme, hostEnd);
        if (host.isEmpty()) return "地址里没有主机";
        if (host.indexOf('@') >= 0) return "地址不允许带用户信息";
        return null;
    }

    private static boolean inDownloadHosts(String host) {
        for (int i = 0; i < DOWNLOAD_HOSTS.length; i++) {
            if (DOWNLOAD_HOSTS[i].equals(host)) return true;
        }
        return false;
    }
}
