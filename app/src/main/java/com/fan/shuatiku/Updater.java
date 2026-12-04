package com.fan.shuatiku;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;

/**
 * 检查 GitHub Releases 上的最新版并下载安装。
 *
 * 只认 Releases（tag 用 vX.Y.Z，资产里放一个 .apk），不再额外维护一份 version.json，
 * 免得两处版本号各说各话。
 */
public class Updater {

    private static final String TAG = "GImeUpdate";
    public static final String REPO = "HagimeLab/GIme";
    private static final String API = "https://api.github.com/repos/" + REPO + "/releases/latest";

    public interface Sink {
        void toJs(String script);
        Activity activity();
    }

    private final Sink sink;
    private long dmId = -1;
    private DownloadManager dm;
    private BroadcastReceiver receiver;
    /** 下载多久没有任何字节增长就判定卡死。20s 与系统的连接超时同量级。 */
    private static final long STALL_MS = 25000;
    /** DownloadManager.STATUS_WAITING_TO_RETRY，框架里是 @hide 常量。 */
    private static final int STATUS_WAITING_TO_RETRY = 194;
    /** 排查下载状态时打开，会逐次打印 poll 读到的 status/reason。 */
    private static final boolean DEBUG_STATUS = false;
    /** 本次下载落地到「下载」目录的文件名，失败时要说清楚该删哪个。 */
    private String destName = "GIme-latest.apk";
    private long lastBytes = -1;
    private long lastProgressAt = 0;

    /* 下载任务号要跨进程存活：APP 退到后台被回收后，系统下载器还在继续下，
       回到 APP 只有把 dmId 找回来，才能看到进度、并在下完后拉起安装页。 */
    private static final String PREF = "updater";
    private static final String KEY_DM = "dmId";
    private static final String KEY_MODEL_INFO = "modelInfo";
    private static final String KEY_MODEL_AT = "modelAt";
    /** 模型段的缓存时长：模型包按版本发布，6 小时内不会变，不值得每次检查都重拉。 */
    private static final long MODEL_TTL = 6L * 60 * 60 * 1000;

    public Updater(Sink sink) {
        this.sink = sink;
    }

    private android.content.SharedPreferences prefs() {
        Activity a = sink.activity();
        if (a == null) return null;
        return a.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private void saveDm(long id) {
        try {
            android.content.SharedPreferences p = prefs();
            if (p != null) p.edit().putLong(KEY_DM, id).apply();
        } catch (Throwable ignored) { }
    }

    private void clearDm() {
        try {
            android.content.SharedPreferences p = prefs();
            if (p != null) p.edit().remove(KEY_DM).apply();
        } catch (Throwable ignored) { }
    }

    /** 后台查一次版本，结果以 JSON 交给页面。 */
    public void check(final String current) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    /* 只问一次：releases/latest 这一个接口同时给出「版本号、正文、真实资产名」，
                       正文与资产名都不需要再读一遍仓库清单。清单只在它失败时兜底，
                       因为清单入口（CDN / raw）在国内多数网络下要么被 reset、要么命中 7 天旧缓存。 */
                    ReleaseManifest.Info m = fetchManifest();
                    emitFromManifest(m, current);
                } catch (Exception e) {
                    Log.w(TAG, "check failed", e);
                    String msg;
                    if (e instanceof NotFound) msg = "仓库还没有发布版本";
                    else if (isTimeout(e)) msg = "更新服务器响应超时，请稍后重试，或点「打开发布页」手动下载";
                    else msg = "连不上更新服务器，检查网络后重试";
                    // catch 里不再碰 JSONObject.put（它抛受检异常），手拼一份就够
                    sink.toJs("window.onUpdateInfo&&window.onUpdateInfo(" + quote(
                            "{\"ok\":false,\"error\":" + quote(msg) + "}") + ")");
                }
            }
        }).start();
    }

    /**
     * 查一次最新版本。
     *
     * **第一站只发一个请求**：`releases/latest` 一次就把版本号、正文、真实资产名一起拿回来。
     * 老实现先读仓库里的 latest.json（GitHub contents API）——它本身是对的，但国内首次握手
     * 实测要 11.7s，而 readTimeout 只有 10s，冷启动第一次检查更新几乎必超时；超时之后还要
     * 逐个试 CDN / Gitee raw / raw 共 8 个兜底源，每个又是 8~10s，串起来就是几十秒的
     * “一直转圈”，最后弹一句“连不上更新服务器”。
     *
     * 现在的口径：先 releases/latest（实测 0.2~0.6s，冷启动握手 12s 上限也放得下），
     * 失败才回落到仓库清单（contents raw → 少数几个快的 CDN 入口）。
     */
    private ReleaseManifest.Info fetchManifest() throws Exception {
        Exception last = null;
        // 1) GitHub API：单请求拿全，且不缓存
        try {
            org.json.JSONObject rel = new org.json.JSONObject(fetch(API, 12000, 18000));
            ReleaseManifest.Info info = infoFromRelease(rel);
            if (info.valid) return info;
        } catch (Exception e) {
            last = e;
        }
        // 2) 仓库清单兜底：可能拿到旧缓存，但总比整个检查失败强
        for (String u : DownloadSources.forFile(REPO, DownloadSources.REF, ReleaseManifest.PATH)) {
            try {
                ReleaseManifest.Info info = ReleaseManifest.parse(fetch(u, 8000, 10000));
                if (info.valid) return info;
            } catch (Exception e) {
                last = e;
            }
        }
        if (last != null) throw last;
        return ReleaseManifest.parse(null);
    }

    /** releases/latest 的 JSON → 清单同构的结果（版本 / 资产名 / 日期 / 逐条说明）。 */
    private static ReleaseManifest.Info infoFromRelease(org.json.JSONObject rel) {
        ReleaseManifest.Info info = new ReleaseManifest.Info();
        String tag = rel.optString("tag_name", "");
        String v = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
        v = v.trim();
        if (v.isEmpty()) return info;
        info.version = v;
        /* 资产里的 apk 名带着内容指纹，必须原样用：自己按版本号拼一个名字，
           目录里没有那个文件，下载一定 404。 */
        org.json.JSONArray assets = rel.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                org.json.JSONObject a = assets.optJSONObject(i);
                String n = a == null ? "" : a.optString("name", "");
                if (n.toLowerCase().endsWith(".apk")) { info.apk = n; break; }
            }
        }
        String pub = rel.optString("published_at", "");
        info.date = pub.length() >= 10 ? pub.substring(0, 10) : "";
        org.json.JSONArray log = splitNotes(rel.optString("body", ""));
        String[] notes = new String[log.length()];
        for (int i = 0; i < log.length(); i++) notes[i] = log.optString(i, "");
        info.notes = notes;
        info.valid = true;
        return info;
    }

    /** 用仓库清单出结果：版本、下载源、日志都来自同一份数据。 */
    private void emitFromManifest(ReleaseManifest.Info m, String current) throws Exception {
        org.json.JSONArray urls = new org.json.JSONArray();
        for (String u : DownloadSources.forFile(REPO, DownloadSources.REF, ReleaseManifest.apkNameFor(m))) {
            urls.put(u);
        }
        org.json.JSONArray log = new org.json.JSONArray();
        for (String s : m.notes) log.put(s);

        /* ---- 字幕模型 / 推理框架的上游判定 ----
           只在真的要更新时才去拉模型段：没更新时多一次请求纯属浪费首屏时间。
           拉不到就退化成「稍后 / 立即更新」两按钮，绝不会因为模型段缺失而让整次检查失败。 */
        boolean modelNew = false, fwNew = false;
        ReleaseManifest.Info up = null;
        String modelVer = "", modelFw = "";
        org.json.JSONArray modelLog = new org.json.JSONArray();
        if (Ver.isNewer(m.version, current)) {
            up = m.modelSha.isEmpty() && m.modelFw.isEmpty() ? modelUpstream() : m;
            if (up == null) up = m;
            Activity act = sink.activity();
            boolean hasModel = act != null && AsrModels.installed(act, AsrModels.MODEL_ID);
            /* 没装模型不算「模型有更新」：那是首次下载，走字幕设置里的「下载模型」。 */
            modelNew = hasModel && !up.modelSha.isEmpty()
                    && !up.modelSha.equalsIgnoreCase(AsrModels.installedSha(act));
            fwNew = !up.modelFw.isEmpty() && !up.modelFw.equals(AsrModels.FW_VER);
            modelVer = up.modelVer;
            modelFw = up.modelFw;
            for (String s : up.modelNotes) modelLog.put(s);
        }

        final String info = new org.json.JSONObject()
                .put("ok", true)
                .put("current", current)
                .put("latest", m.version)
                .put("hasUpdate", Ver.isNewer(m.version, current))
                .put("urls", urls)
                .put("url", urls.length() > 0 ? urls.optString(0, "") : "")
                .put("page", DownloadSources.releasePage(REPO, m.version))
                .put("gitee", DownloadSources.giteeReleasePage(m.version))
                .put("date", m.date)
                .put("notes", m.notes.length > 0 ? m.notes[0] : "")
                .put("log", log)
                .put("modelNew", modelNew)
                .put("fwNew", fwNew)
                .put("modelVer", modelVer)
                .put("modelFw", modelFw)
                .put("modelLog", modelLog)
                .put("prerelease", false)
                .put("source", "manifest")
                .toString();
        sink.toJs("window.onUpdateInfo&&window.onUpdateInfo(" + quote(info) + ")");
    }

    /**
     * 取 latest.json 里的 model 段（本地模型有没有落后、框架要不要一起换都看它）。
     *
     * <p>先吃 6 小时缓存；过期再按下载源顺序试前三个入口（fastly jsDelivr 在前，
     * 国内实测几十毫秒）。全挂就退回旧缓存 —— 有旧数据总比没有强，界面上最多是
     * 晚一个版本才提示模型更新。
     */
    private ReleaseManifest.Info modelUpstream() {
        Activity act = sink.activity();
        if (act == null) return null;
        android.content.SharedPreferences p = act.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String cached = p.getString(KEY_MODEL_INFO, "");
        long at = p.getLong(KEY_MODEL_AT, 0L);
        if (!cached.isEmpty() && System.currentTimeMillis() - at < MODEL_TTL) {
            return ReleaseManifest.parse(cached);
        }
        java.util.List<String> src = DownloadSources.forFile(REPO, DownloadSources.REF, ReleaseManifest.PATH);
        int n = Math.min(3, src.size());
        for (int i = 0; i < n; i++) {
            try {
                String body = fetch(src.get(i), 4000, 6000);
                ReleaseManifest.Info info = ReleaseManifest.parse(body);
                if (!info.modelSha.isEmpty() || !info.modelFw.isEmpty()) {
                    p.edit().putString(KEY_MODEL_INFO, body)
                            .putLong(KEY_MODEL_AT, System.currentTimeMillis()).apply();
                    AsrModels.rememberUpstream(act, info.modelVer, info.modelSha, info.modelFw, info.modelNotes);
                    return info;
                }
            } catch (Exception ignored) { }
        }
        return cached.isEmpty() ? null : ReleaseManifest.parse(cached);
    }

    /** 下载完直接拉起系统安装页。 */
    public void download(final String url) {
        download(java.util.Collections.singletonList(url));
    }

    /**
     * 按顺序尝试多个下载源，第一个连得上的交给系统下载器。
     * 页面传过来的是数组；老版本页面只传一个字符串时走上面的重载。
     */
    public void download(final java.util.List<String> urls) {
        final Activity act = sink.activity();
        if (act == null || urls == null || urls.isEmpty()) return;
        if (dmId > 0) return;      // 已经在下了，连点两次不该开两条下载
        if (Build.VERSION.SDK_INT >= 26 && !act.getPackageManager().canRequestPackageInstalls()) {
            // 没给「安装未知应用」授权，装了也装不上，先把人带到那个开关前
            sink.toJs("window.onUpdateNeedPermission&&window.onUpdateNeedPermission()");
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + act.getPackageName()));
                act.startActivity(i);
            } catch (Exception ignored) {
                try { act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)); } catch (Exception x) { }
            }
            return;
        }
        /* 先把「连不连得上」问清楚，再决定要不要交给 DownloadManager。
           国内网络对 GitHub 的下载域名常常直接不通，而系统的下载器会重试到天荒地老，
           用户只会看到一个不动的 0%。这里逐个源试，第一个通的就开始下。 */
        sink.toJs("window.onUpdateChecking&&window.onUpdateChecking()");
        new Thread(new Runnable() {
            @Override public void run() {
                String picked = null;
                for (String u : urls) {
                    if (u == null || u.isEmpty()) continue;
                    if (probe(u) == null) { picked = u; break; }
                }
                if (picked == null) {
                    sink.toJs("window.onUpdateError&&window.onUpdateError(" +
                            quote("所有下载源都连不上（网络可能屏蔽了这些地址）。可以点「打开发布页」手动下载安装包") + ")");
                    return;
                }
                final String target = picked;
                act.runOnUiThread(new Runnable() {
                    @Override public void run() { enqueueDownload(act, target); }
                });
            }
        }).start();
    }

    /**
     * 探测下载地址是否可达。返回 null 表示可以下，否则返回给用户看的原因。
     *
     * 关键点：**不跟随重定向**。GitHub 的下载地址会 302 到 release-assets 域名，
     * 跟随下去就等于把真正的下载连接建起来了，探测本身会卡住几十秒——
     * 那就失去了"先快速判断"的意义。这里只看第一跳能不能连上。
     */
    static String probe(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("HEAD");
            c.setRequestProperty("User-Agent", "GIme-Android");
            int code = c.getResponseCode();
            /* 2xx 直接能下；3xx 说明第一跳通了（真正的下载由系统下载器跟随重定向）；4xx/5xx 是真错 */
            if (code >= 200 && code < 400) return null;
            return "更新服务器返回 HTTP " + code + "，请稍后重试或点「打开发布页」手动下载";
        } catch (Exception e) {
            Log.w(TAG, "probe failed", e);
            return "连不上更新服务器（网络可能屏蔽了下载地址）。可以点「打开发布页」手动下载安装包";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 真正把任务交给系统下载器。 */
    private void enqueueDownload(final Activity act, final String url) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    dm = (DownloadManager) act.getSystemService(Context.DOWNLOAD_SERVICE);
                    DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                    r.setTitle("GIme 更新");
                    r.setDescription("正在下载新版本");
                    r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    /* 落地名跟着发布资产走（带版本号 + 指纹），不再写死 GIme-latest.apk：
                       写死的话每次升级都落到同一路径，系统下载器遇到同名文件直接回 488，
                       用户第二次点更新只会看到“下载失败”。 */
                    destName = DownloadSources.fileNameOf(url);
                    r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, destName);
                    r.setMimeType("application/vnd.android.package-archive");
                    dmId = dm.enqueue(r);
                    saveDm(dmId);
                    watch();
                    sink.toJs("window.onUpdateDownloading&&window.onUpdateDownloading()");
                } catch (Exception e) {
                    Log.w(TAG, "download failed", e);
                    sink.toJs("window.onUpdateError&&window.onUpdateError(" + quote("下载失败：" + e.getMessage()) + ")");
                }
            }
        });
    }

    /** 轮询下载进度喂给页面，完成后拉起安装。 */
    private void watch() {
        final Activity act = sink.activity();
        if (receiver != null) return;
        lastBytes = -1;
        lastProgressAt = System.currentTimeMillis();
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                poll(act);
            }
        };
        act.registerReceiver(receiver, new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE));
        new Thread(new Runnable() {
            @Override public void run() {
                while (dmId > 0) {
                    try { Thread.sleep(600); } catch (InterruptedException e) { return; }
                    if (!poll(act)) break;
                }
            }
        }).start();
    }

    /**
     * 下载器状态 → 界面该做什么。实现在 DownloadOutcome 里，
     * 那边不依赖 Android，桌面测试可以直接钉住这条规则。
     */
    static String outcomeOf(int status) {
        return DownloadOutcome.of(status);
    }

    /** @return false 表示下载已结束（成功已拉起安装，或失败）。 */
    private boolean poll(final Activity act) {
        if (dm == null || dmId <= 0) return false;
        Cursor cu = null;
        try {
            cu = dm.query(new DownloadManager.Query().setFilterById(dmId));
            if (cu == null || !cu.moveToFirst()) return true;
            int status = cu.getInt(cu.getColumnIndex(DownloadManager.COLUMN_STATUS));
            if (DEBUG_STATUS) {
                int rs = -1;
                try { rs = cu.getInt(cu.getColumnIndex(DownloadManager.COLUMN_REASON)); } catch (Exception ignored) { }
                Log.d(TAG, "poll status=" + status + " reason=" + rs);
            }

            /* 判定规则集中在 outcomeOf()，测试直接钉住那个函数；
               这里只按结论执行，避免两处各写一份判断而慢慢走样。 */
            String outcome = outcomeOf(status);

            /* WAITING_TO_RETRY 是「连不上、过一会儿再试」。原来它落进末尾的 return true
               被当成「还在下」，界面就永远停在 0%——用户看到的正是「点了更新一直转圈」。
               DownloadManager.STATUS_WAITING_TO_RETRY 是 @hide 常量，只能写字面量 194。 */
            if ("error".equals(outcome)) {
                int reason = -1;
                try { reason = cu.getInt(cu.getColumnIndex(DownloadManager.COLUMN_REASON)); } catch (Exception ignored) { }
                fail(DownloadOutcome.isNameConflict(status, reason)
                        /* 同名文件已存在：系统的下载器不会覆盖，必须让人先删掉。
                           落地名现在带版本号，正常升级撞不上；撞上多半是手里已经有一个
                           同一版的包（或上一次下载留下的残件）。 */
                        ? "「下载」目录里已经有同名安装包 " + destName
                        + "，系统不会覆盖。请到「文件管理 → 下载」里删掉它再重试，"
                        + "或点「打开发布页」手动下载安装包"
                        : status == STATUS_WAITING_TO_RETRY
                        ? "连不上更新服务器，下载已停止。请检查网络后重试，或点「打开发布页」手动下载安装包"
                        : status == DownloadManager.STATUS_PAUSED
                        ? "下载已暂停，请到通知栏恢复，或重新点一次更新"
                        : "下载中断，请检查网络后重试，或点「打开发布页」手动下载安装包");
                Log.w(TAG, "download ended with status=" + status + " reason=" + reason);
                return false;
            }

            if ("progress".equals(outcome)) {
                long got = cu.getLong(cu.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                long tot = cu.getLong(cu.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                final int pct = tot > 0 ? (int) (got * 100 / tot) : 0;
                if (got != lastBytes) {
                    lastBytes = got;
                    lastProgressAt = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lastProgressAt > STALL_MS) {
                    /* 状态还是 RUNNING 但一个字节都不再涨：连接被卡死。
                       不设这条闸，用户会盯着一个不动的百分比等到没耐心为止。 */
                    fail("下载长时间没有进展，已停止。请换个网络后重试，" +
                         "或点「打开发布页」手动下载安装包");
                    Log.w(TAG, "download stalled at " + got + "/" + tot);
                    return false;
                }
                sink.toJs("window.onUpdateProgress&&window.onUpdateProgress(" + pct + ")");
                return true;
            }
            if ("install".equals(outcome)) {
            }
            if ("install".equals(outcome)) {
                final Uri local = dm.getUriForDownloadedFile(dmId);
                done();
                act.runOnUiThread(new Runnable() {
                    @Override public void run() { install(local); }
                });
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "poll failed", e);
            return false;
        } finally {
            if (cu != null) cu.close();
        }
    }

    /** 上报失败并彻底收尾：移除系统里的那条下载，免得它在后台一直重试。 */
    private void fail(String msg) {
        final long id = dmId;
        done();
        if (dm != null && id > 0) {
            try { dm.remove(id); } catch (Exception ignored) { }
        }
        sink.toJs("window.onUpdateError&&window.onUpdateError(" + quote(msg) + ")");
    }

    /**
     * APP 重新回到前台时调用：把「上次没下完的更新包」接回来。
     *
     * <p>下载本身归系统 DownloadManager 管，退到后台照样继续；会丢的只是内存里的
     * dmId——页面回来后拿不到进度、下完也不会自动弹安装。这里按持久化的 id 查一次：
     * 还在下就恢复轮询把百分比喂回页面，已下完就提示「立即安装」。
     */
    public void resumePending() {
        final Activity act = sink.activity();
        if (act == null || dmId > 0) return;
        long id = 0;
        try {
            android.content.SharedPreferences p = prefs();
            id = p == null ? 0 : p.getLong(KEY_DM, 0);
        } catch (Throwable ignored) { }
        if (id <= 0) return;
        Cursor cu = null;
        try {
            DownloadManager m = (DownloadManager) act.getSystemService(Context.DOWNLOAD_SERVICE);
            cu = m.query(new DownloadManager.Query().setFilterById(id));
            if (cu == null || !cu.moveToFirst()) { clearDm(); return; }
            int st = cu.getInt(cu.getColumnIndex(DownloadManager.COLUMN_STATUS));
            long got = cu.getLong(cu.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
            long tot = cu.getLong(cu.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
            String outcome = outcomeOf(st);
            /* 这行是给"回来接不上"这类问题留的现场：状态码、已下/总量、以及我们
               判成什么。只靠界面上的一句文案，没法区分"下载器还没收尾"和"我们的
               状态映射判错了"。 */
            Log.i(TAG, "resumePending id=" + id + " status=" + st + " got=" + got
                    + " tot=" + tot + " -> " + outcome);
            if ("install".equals(outcome)) {
                dm = m;
                dmId = id;
                sink.toJs("window.onUpdateResume&&window.onUpdateResume(" +
                        quote("{\"state\":\"done\",\"pct\":100}") + ")");
                return;
            }
            if ("progress".equals(outcome)) {
                dm = m;
                dmId = id;
                lastBytes = -1;
                int pct = tot > 0 ? (int) (got * 100 / tot) : 0;
                sink.toJs("window.onUpdateResume&&window.onUpdateResume(" +
                        quote("{\"state\":\"running\",\"pct\":" + pct + "}") + ")");
                watch();
                return;
            }
            clearDm();
            sink.toJs("window.onUpdateResume&&window.onUpdateResume(" +
                    quote("{\"state\":\"error\"}") + ")");
        } catch (Throwable e) {
            Log.w(TAG, "resumePending failed", e);
            clearDm();
        } finally {
            if (cu != null) cu.close();
        }
    }

    /** 页面点「立即安装」：把上次已经下好的安装包拉起来。 */
    public void installPending() {
        final Activity act = sink.activity();
        if (act == null) return;
        if (dmId <= 0) {
            sink.toJs("window.onUpdateError&&window.onUpdateError(" + quote("没有待安装的更新包") + ")");
            return;
        }
        Cursor cu = null;
        try {
            DownloadManager m = dm != null ? dm
                    : (DownloadManager) act.getSystemService(Context.DOWNLOAD_SERVICE);
            cu = m.query(new DownloadManager.Query().setFilterById(dmId));
            if (cu == null || !cu.moveToFirst()) {
                done();
                sink.toJs("window.onUpdateError&&window.onUpdateError(" + quote("安装包已经不在了，请重新下载") + ")");
                return;
            }
            String outcome = outcomeOf(cu.getInt(cu.getColumnIndex(DownloadManager.COLUMN_STATUS)));
            if (!"install".equals(outcome)) {
                sink.toJs("window.onUpdateError&&window.onUpdateError(" + quote("安装包还没下载完") + ")");
                return;
            }
            final Uri local = m.getUriForDownloadedFile(dmId);
            done();
            act.runOnUiThread(new Runnable() {
                @Override public void run() { install(local); }
            });
        } catch (Throwable e) {
            Log.w(TAG, "installPending failed", e);
            sink.toJs("window.onUpdateError&&window.onUpdateError(" + quote("打不开安装包：" + e.getMessage()) + ")");
        } finally {
            if (cu != null) cu.close();
        }
    }

    private void done() {
        dmId = -1;
        clearDm();
        final Activity act = sink.activity();
        if (receiver != null && act != null) {
            try { act.unregisterReceiver(receiver); } catch (Exception ignored) { }
            receiver = null;
        }
    }

    private void install(Uri apk) {
        Activity act = sink.activity();
        if (act == null || apk == null) return;
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(apk, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            act.startActivity(i);
            sink.toJs("window.onUpdateInstalled&&window.onUpdateInstalled()");
        } catch (Exception e) {
            sink.toJs("window.onUpdateError&&window.onUpdateError(" + quote("打不开安装包：" + e.getMessage()) + ")");
        }
    }

    private static class NotFound extends Exception { }

    /**
     * 把 Release 正文切成逐条日志。GitHub 的 body 是 Markdown，
     * 页面按纯文本渲染，所以这里先摘掉标题、列表符号和行内强调记号，
     * 免得弹窗里出现一堆 "## " 和 "**"。
     */
    static org.json.JSONArray splitNotes(String body) {
        org.json.JSONArray out = new org.json.JSONArray();
        if (body == null || body.trim().isEmpty()) return out;
        String[] lines = body.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (String raw : lines) {
            String s = raw.trim();
            if (s.isEmpty()) continue;
            if (s.startsWith("```") || s.matches("^[-=*_]{3,}$")) continue;   // 分隔线
            s = s.replaceFirst("^#{1,6}\\s*", "");                            // 标题井号
            s = s.replaceFirst("^[-*+]\\s+", "");                             // 列表符号
            s = s.replaceFirst("^\\d+[.)]\\s+", "");                          // 有序列表
            s = s.replaceAll("\\*\\*|__|`", "");                              // 行内强调
            s = s.replaceAll("\\[([^\\]]*)\\]\\([^)]*\\)", "$1");             // 链接只留文字
            s = s.trim();
            if (!s.isEmpty()) out.put(s);
        }
        return out;
    }

    /** 超时是不是这条异常链里的真正原因（界面要按它给不同的提示）。 */
    static boolean isTimeout(Throwable e) {
        for (int i = 0; e != null && i < 4; i++) {
            if (e instanceof java.net.SocketTimeoutException) return true;
            e = e.getCause();
        }
        return false;
    }

    private static String fetch(String spec) throws Exception {
        // 默认预算按国内实测定：首次 TLS 握手常见 8~12s，10s 的读超时会直接掐断正常请求
        return fetch(spec, 12000, 18000);
    }

    private static String fetch(String spec, int connMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(spec).openConnection();
        c.setConnectTimeout(connMs);
        c.setReadTimeout(readMs);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "GIme-Android");     // GitHub 没有 UA 会直接拒
        c.setRequestProperty("Accept", "application/vnd.github+json");
        int code = c.getResponseCode();
        if (code == 404) { c.disconnect(); throw new NotFound(); }
        if (code < 200 || code >= 300) { c.disconnect(); throw new Exception("HTTP " + code); }
        InputStream in = c.getInputStream();
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[4096];
        int n;
        while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
        br.close();
        c.disconnect();
        return sb.toString();
    }

    public static String versionOf(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    private static String quote(String s) {
        try { return org.json.JSONObject.quote(s); } catch (Exception e) { return "\"\""; }
    }
}
