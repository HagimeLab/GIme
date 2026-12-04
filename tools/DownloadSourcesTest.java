package com.fan.shuatiku;

import java.util.List;

/**
 * 下载源列表的回归测试。
 *
 * 钉住两件事：一是多个 CDN 入口都在（少一个就少一条活路），
 * 二是路径必须稳定（每次发版都换路径的话，老版本里写死的地址会 404）。
 */
public class DownloadSourcesTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        List<String> urls = DownloadSources.forVersion("HagimeLab/GIme", "1.0.2");

        checkBool("安装包只给两个发布资产入口", urls.size() == 2);
        /* 双源口径（v1.1.8）：安装包不再进仓库（66MB 过不了 Git Data API 的 blob 上限），
           所以只剩两个发布资产源——Gitee 首源，GitHub Release 兜底。 */
        checkBool("首选是 Gitee Release 附件（国内直连）",
                  urls.get(0).startsWith("https://gitee.com/hagemilab/gi/releases/download/v"));
        checkBool("Gitee 源与版本号同 tag", urls.get(0).contains("/download/v1.0.2/"));
        checkBool("其次才是 GitHub Release 资产",
                  urls.get(1).startsWith("https://github.com/HagimeLab/GIme/releases/download/v1.0.2/"));
        boolean anyJsdelivr = false;
        for (String u : urls) if (u.contains("jsdelivr")) anyJsdelivr = true;
        checkBool("安装包不再列 jsDelivr（仓库里没有对象）", !anyJsdelivr);

        // 路径稳定：不论版本号是多少，两个源都必须以 /GIme-v<版本>.apk 结尾
        boolean allFixed = true;
        for (String u : urls) {
            if (!u.endsWith("/GIme-v1.0.2.apk")) { allFixed = false; break; }
        }
        checkBool("所有源都指向带版本号的路径", allFixed);

        List<String> other = DownloadSources.forVersion("HagimeLab/GIme", "9.9.9");
        checkBool("换版本号会改变下载路径（避开 CDN 强缓存）", !other.get(0).equals(urls.get(0)));

        /* 清单类文本文件走 jsDelivr 四入口 + GitHub raw / raw.githubusercontent，CDN 引用固定 main。
           Gitee raw 已刻意移除：仓库只放发布资产不含源码（本体 404），且 raw 会 302 到附件域名
           实测 11.5s 才回第一跳，放最前会让检查更新每次白等十几秒。首源改为 fastly（实测 1.2s）。 */
        List<String> man = DownloadSources.forFile("HagimeLab/GIme", "main", "latest.json");
        checkBool("清单走 fastly 首源与 CDN 多入口", man.size() >= 6
                  && man.get(0).startsWith("https://fastly.jsdelivr.net/gh/"));
        boolean noGiteeRaw = true;
        for (String u : man) if (u.contains("gitee.com") && u.contains("/raw/")) noGiteeRaw = false;
        checkBool("清单不再含 Gitee raw（404 + 慢首跳）", noGiteeRaw);
        boolean manMain = false;
        for (String u : man) if (u.contains("@main/")) manMain = true;
        checkBool("CDN 引用固定为 main（缓存靠版本化路径规避）", manMain);

        checkStr("发布页按版本号生成",
                 DownloadSources.releasePage("HagimeLab/GIme", "1.0.2"),
                 "https://github.com/HagimeLab/GIme/releases/tag/v1.0.2");

        /* 内容指纹进文件名：同一个版本号重新构建时，路径必须跟着变，
           否则 jsDelivr 的 7 天强缓存会一直下发旧包。 */
        checkStr("文件名带内容指纹", DownloadSources.apkName("1.0.2", "a4b73111"),
                 "GIme-v1.0.2-a4b73111.apk");
        checkStr("没给指纹时退回纯版本名", DownloadSources.apkName("1.0.2", ""),
                 "GIme-v1.0.2.apk");
        checkStr("指纹为 null 也不炸", DownloadSources.apkName("1.0.2", null),
                 "GIme-v1.0.2.apk");
        checkBool("不同指纹给出不同地址",
                  !DownloadSources.forFile("r/x", "main", DownloadSources.apkName("1.0.2", "aaaaaaaa"))
                   .get(0).equals(
                   DownloadSources.forFile("r/x", "main", DownloadSources.apkName("1.0.2", "bbbbbbbb"))
                   .get(0)));

        /* 落地文件名必须跟着版本走。写死 GIme-latest.apk 时，第二次升级会撞上
           DownloadManager 的同名文件错误（reason 488），用户只看到“下载失败”。 */
        checkStr("落地名取发布资产名（带版本+指纹）",
                 DownloadSources.fileNameOf(
                    "https://gitee.com/hagemilab/gi/releases/download/v1.2.0/GIme-v1.2.0-a4b73111.apk"),
                 "GIme-v1.2.0-a4b73111.apk");
        checkStr("换版本就换落地名（不再覆盖同名文件）",
                 DownloadSources.fileNameOf(
                    "https://github.com/HagimeLab/GIme/releases/download/v1.3.0/GIme-v1.3.0-bb22cc33.apk"),
                 "GIme-v1.3.0-bb22cc33.apk");
        checkStr("带查询串也不影响取名",
                 DownloadSources.fileNameOf("https://x/y/GIme-v1.2.0-a4b73111.apk?token=1"),
                 "GIme-v1.2.0-a4b73111.apk");
        checkStr("不是 apk 就退回老名字",
                 DownloadSources.fileNameOf("https://x/y/latest.json"), "GIme-latest.apk");
        checkStr("名字里带怪字符不放到本地路径上",
                 DownloadSources.fileNameOf("https://x/y/GIme%20v1.2.apk"), "GIme-latest.apk");
        checkStr("null 不炸", DownloadSources.fileNameOf(null), "GIme-latest.apk");

        System.out.println();
        if (fail > 0) {
            System.out.println("失败 " + fail + " 项");
            System.exit(1);
        }
        System.out.println("全部通过：" + pass + " 项");
    }

    private static boolean hasPrefix(List<String> urls, String prefix) {
        for (String u : urls) if (u.startsWith(prefix)) return true;
        return false;
    }

    private static void checkBool(String name, boolean actual) {
        if (actual) { pass++; System.out.println("  [PASS] " + name); }
        else { fail++; System.out.println("  [FAIL] " + name); }
    }

    private static void checkStr(String name, String actual, String expect) {
        if (expect.equals(actual)) { pass++; System.out.println("  [PASS] " + name); }
        else { fail++; System.out.println("  [FAIL] " + name + "（期望 " + expect + "，实际 " + actual + "）"); }
    }
}




