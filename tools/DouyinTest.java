package com.fan.shuatiku;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * DouyinWeb 桌面回归：响应解析 / 字段映射 / 去水印 / 失败三分法 / URL 装配。
 * 零 Android 依赖，fixture 照抖音真实响应形状捏。
 */
public final class DouyinTest {
    private static int passed = 0, failed = 0;
    private static void ok(String name, boolean cond) {
        if (cond) passed++; else { failed++; System.out.println("  [FAIL] " + name); }
    }

    public static void main(String[] args) throws Exception {
        /* ---- 收藏列表解析 ---- */
        String listRaw = "{\"status_code\":0,\"has_more\":1,\"cursor\":10,\"aweme_list\":["
                + "{\"aweme_id\":\"7300000000000000001\",\"desc\":\"第一条\",\"create_time\":1700000000,"
                + "\"author\":{\"nickname\":\"作者A\"},\"video\":{\"duration\":15500,"
                + "\"cover\":{\"url_list\":[\"http://p3.douyinpic.com/a.jpeg\"]},"
                + "\"play_addr\":{\"url_list\":[\"https://www.douyin.com/aweme/v1/playwm/?video_id=v0d00&line=0\"]}}},"
                + "{\"aweme_id\":\"7300000000000000002\",\"desc\":\"图文帖\",\"images\":[{\"url_list\":[\"x\"]}],"
                + "\"author\":{\"nickname\":\"作者B\"}}]}";
        JSONObject items = DouyinWeb.itemsOf(DouyinWeb.dataOf(listRaw));
        JSONArray list = items.getJSONArray("list");
        ok("list size", list.length() == 2);
        ok("hasMore", items.getBoolean("hasMore"));
        ok("cursor", items.getLong("cursor") == 10);
        JSONObject it0 = list.getJSONObject(0);
        ok("id", it0.getString("id").equals("7300000000000000001"));
        ok("title", it0.getString("title").equals("第一条"));
        ok("upper", it0.getString("upper").equals("作者A"));
        ok("duration ms->s", it0.getLong("duration") == 15);
        ok("cover https", it0.getString("cover").startsWith("https://"));
        ok("video playable", it0.getBoolean("playable"));
        JSONObject it1 = list.getJSONObject(1);
        ok("image not playable", !it1.getBoolean("playable"));
        ok("image note", it1.getString("note").contains("图文"));

        /* ---- 收藏夹解析 ---- */
        String collectsRaw = "{\"status_code\":0,\"has_more\":0,\"collects\":["
                + "{\"collects_id\":\"7400000000000000001\",\"collects_name\":\"学习\",\"total_number\":12}]}";
        JSONObject folders = DouyinWeb.collectsOf(DouyinWeb.dataOf(collectsRaw));
        JSONArray fs = folders.getJSONArray("folders");
        ok("collects size", fs.length() == 1);
        ok("collects id", fs.getJSONObject(0).getString("id").equals("7400000000000000001"));
        ok("collects title", fs.getJSONObject(0).getString("title").equals("学习"));
        ok("collects count", fs.getJSONObject(0).getInt("count") == 12);

        /* ---- 收藏的合集解析（mix_infos；集数只认 episode 字段，收藏数/播放量不算集数） ---- */
        String mixesRaw = "{\"status_code\":0,\"has_more\":0,\"cursor\":0,\"mix_infos\":["
                + "{\"mix_id\":\"7500000000000000001\",\"mix_name\":\"高数冲刺\","
                + "\"cover_url\":{\"url_list\":[\"http://p3.douyinpic.com/mix.jpeg\"]},"
                + "\"author\":{\"nickname\":\"UP主B\"},"
                + "\"statis\":{\"updated_to_episode\":30,\"total_episodes\":18}},"
                + "{\"mix_id\":\"7500000000000000002\",\"mix_name\":\"英语听力\","
                + "\"statis\":{\"collect_vv\":7,\"play_vv\":9999}}]}";
        JSONObject mixes = DouyinWeb.mixesOf(DouyinWeb.dataOf(mixesRaw));
        JSONArray ms = mixes.getJSONArray("mixes");
        ok("mix size", ms.length() == 2);
        ok("mix id", ms.getJSONObject(0).getString("id").equals("7500000000000000001"));
        ok("mix title", ms.getJSONObject(0).getString("title").equals("高数冲刺"));
        ok("mix count prefers updated_to_episode", ms.getJSONObject(0).getInt("count") == 30);
        ok("mix count ignores collect_vv/play_vv", ms.getJSONObject(1).getInt("count") == 0);
        ok("mix upper", ms.getJSONObject(0).getString("upper").equals("UP主B"));
        ok("mix cover https", ms.getJSONObject(0).getString("cover").startsWith("https://"));
        ok("mix missing cover = empty", ms.getJSONObject(1).getString("cover").isEmpty());

        /* ---- 详情 → 播放地址（去水印） ---- */
        String detailRaw = "{\"status_code\":0,\"aweme_detail\":{\"aweme_id\":\"7300000000000000001\","
                + "\"desc\":\"第一条\",\"author\":{\"nickname\":\"作者A\"},\"video\":{\"duration\":15500,"
                + "\"cover\":{\"url_list\":[\"https://p3.douyinpic.com/a.jpeg\"]},"
                + "\"play_addr\":{\"url_list\":[\"https://www.douyin.com/aweme/v1/playwm/?video_id=v0d00&line=0\"]}}}}";
        JSONObject aweme = DouyinWeb.awemeOfDetail(DouyinWeb.dataOf(detailRaw));
        JSONObject play = DouyinWeb.playOf(aweme);
        ok("play url present", !play.getString("url").isEmpty());
        ok("playwm->play", play.getString("url").contains("/play/") && !play.getString("url").contains("/playwm/"));
        ok("play title", play.getString("title").equals("第一条"));

        /* ---- 登录自检 ---- */
        String profileRaw = "{\"status_code\":0,\"user\":{\"uid\":\"123456789\",\"nickname\":\"我\","
                + "\"avatar_thumb\":{\"url_list\":[\"http://p3.douyinpic.com/me.jpeg\"]}}}";
        JSONObject prof = DouyinWeb.profileOf(DouyinWeb.dataOf(profileRaw));
        ok("profile uid", prof.getLong("uid") == 123456789L);
        ok("profile nick", prof.getString("nickname").equals("我"));
        ok("profile avatar https", prof.getString("avatar").startsWith("https://"));

        /* ---- 失败三分法 ---- */
        boolean html = false;
        try { DouyinWeb.dataOf("<html>verify</html>"); } catch (DouyinWeb.ApiError e) { html = e.getMessage().contains("网页"); }
        ok("html -> rebind", html);
        boolean empty = false;
        try { DouyinWeb.dataOf(""); } catch (DouyinWeb.ApiError e) { empty = e.getMessage().contains("空"); }
        ok("empty -> risk", empty);
        boolean biz = false;
        try { DouyinWeb.dataOf("{\"status_code\":8,\"status_msg\":\"\"}"); } catch (DouyinWeb.ApiError e) { biz = e.code == 8; }
        ok("status 8 -> rebind", biz);
        boolean biz2 = false;
        try { DouyinWeb.dataOf("{\"status_code\":5,\"status_msg\":\"系统繁忙\"}"); } catch (DouyinWeb.ApiError e) { biz2 = e.getMessage().contains("系统繁忙"); }
        ok("biz msg passthrough", biz2);

        /* ---- URL 装配 ---- */
        String cu = DouyinWeb.collectionUrl(0, 10);
        ok("collection path", cu.contains("/aweme/v1/web/aweme/listcollection/"));
        ok("collection aid", cu.contains("aid=6383"));
        ok("collection cursor", cu.contains("cursor=0"));
        ok("no a_bogus in url", !cu.contains("a_bogus"));
        ok("detail path", DouyinWeb.detailUrl("7300000000000000001").contains("aweme_id=7300000000000000001"));
        ok("collects video id", DouyinWeb.collectsVideoUrl("7400000000000000001", 0, 10).contains("collects_id=7400000000000000001"));
        ok("mix list path", DouyinWeb.mixListUrl(0, 20).contains("/aweme/v1/web/mix/listcollection/"));
        ok("mix aweme path", DouyinWeb.mixAwemeUrl("7500000000000000001", 0, 20).contains("/aweme/v1/web/mix/aweme/"));
        ok("mix aweme param", DouyinWeb.mixAwemeUrl("7500000000000000001", 0, 20).contains("mix_id=7500000000000000001"));

        /* ---- 去水印边界 ---- */
        ok("dewm query", DouyinWeb.deWatermark("https://x/aweme/v1/playwm?a=1").equals("https://x/aweme/v1/play?a=1"));
        ok("dewm path", DouyinWeb.deWatermark("https://x/playwm/y").equals("https://x/play/y"));
        ok("dewm noop", DouyinWeb.deWatermark("https://x/play/y").equals("https://x/play/y"));

        System.out.println("DouyinTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}