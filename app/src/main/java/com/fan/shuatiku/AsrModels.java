package com.fan.shuatiku;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * X-ASR 字幕模型的下载与安装。模型不再打进 APK，而是挂在仓库 v1.1.8 测试标记的
 * Release 资产上；APP 通过 GitHub 的 release asset 端点按 Range 分块下载
 * （设备直连 github.com / raw / jsdelivr 均被重置，只有 api.github.com 可用，
 * 它 302 到 release-assets CDN 且支持 206）。
 *
 * <p>下载目录固定为 files/asr/&lt;id&gt;/，识别器用绝对路径从那里加载，
 * 不写外部存储、不申请权限。分块文件放在 files/asr/&lt;id&gt;.parts/，
 * 中断后重下会跳过已完成的块。
 */
public final class AsrModels {

    /* 复用 AsrEngine.Host：MainActivity 里的 asrHost 就是它，避免两个同签名接口
       在 Java 名义类型下互不兼容。 */
    private static final String REPO = "HagimeLab/GIme";
    private static final String PREF = "gime.asr.v1";
    private static final String KEY_SELECTED = "selected";
    /** 4MB 一块：167MB 约 40 次 API 请求，低于匿名配额 60 次/小时。 */
    private static final long CHUNK = 4L * 1024 * 1024;
    private static final int WORKERS = 6;
    /** 模型包是否先试 Gitee 镜像。实测 Gitee Release 附件 >15MB 会随机断流、且不支持 Range（断了不能续传），
     *  167MB 模型基本下不完，故默认关闭 —— 模型一律走 GitHub 分块续传；Gitee 只服务 APK。 */
    private static final boolean USE_GITEE_MODELS = false;

    /** 项目唯一的本地字幕模型。 */
    public static final String MODEL_ID = "xasr";
    /** X-ASR 是 icefall 新导出的 zipformer2；写错会让 native 走旧类并 SIGABRT。 */
    public static final String MODEL_TYPE = "zipformer2";

    private static final ExecutorService EX = Executors.newSingleThreadExecutor();

    private static final class Model {
        final String id, label, desc, sha256, zip;
        final long assetId, size;
        final String[] files;

        Model(String id, String label, String desc, long assetId, long size,
              String sha256, String zip, String... files) {
            this.id = id;
            this.label = label;
            this.desc = desc;
            this.assetId = assetId;
            this.size = size;
            this.sha256 = sha256;
            this.zip = zip;
            this.files = files;
        }
    }

    /* 只保留 X-ASR 一套：它是加速推理框架跑的那个模型，也是本地字幕的唯一来源。
       设置页里把它叫作「本地字幕模型」，说明里点明底层是 X-ASR。 */
    private static final Model[] MODELS = {
            new Model(MODEL_ID, "本地字幕模型", "X-ASR 中英大模型（480ms）· 160 MB · 带标点、延迟更低",
                    723187192L, 167043993L,
                    "4d7e22bc534175fe8f2723901e11ed7a9dd6af2afe9c1cb6b8389be538220935",
                    "gime-asr-xasr-480ms-int8.zip",
                    "encoder-epoch-99-avg-1.int8.onnx",
                    "decoder-epoch-99-avg-1.onnx",
                    "joiner-epoch-99-avg-1.int8.onnx",
                    "tokens.txt")
    };

    private AsrModels() { }

    private static Model find(String id) {
        for (Model m : MODELS) if (m.id.equals(id)) return m;
        return null;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String selectedId(Context c) {
        String s = prefs(c).getString(KEY_SELECTED, "");
        if (s != null && find(s) != null) return s;
        /* 旧版本可能把 selected 留成 ctc/bilingual/sensevoice；只保留 xasr，
           否则升级后模型明明已安装，start() 仍会提示未下载。 */
        String fallback = installed(c, MODEL_ID) ? MODEL_ID : "";
        String old = s == null ? "" : s;
        if (!old.equals(fallback)) {
            prefs(c).edit().putString(KEY_SELECTED, fallback).apply();
        }
        return fallback;
    }

    public static File modelDir(Context c, String id) {
        return new File(c.getFilesDir(), "asr/" + id);
    }

    private static File asrRoot(Context c) {
        return new File(c.getFilesDir(), "asr");
    }

    public static boolean installed(Context c, String id) {
        Model m = find(id);
        if (m == null) return false;
        File d = modelDir(c, id);
        for (String f : m.files) {
            File x = new File(d, f);
            if (!x.isFile() || x.length() <= 0) return false;
        }
        return true;
    }

    /** 设置页同步读取的清单。 */
    public static String listJson(Context c) {
        JSONArray a = new JSONArray();
        String sel = selectedId(c);
        for (Model m : MODELS) {
            try {
                a.put(new JSONObject()
                        .put("id", m.id)
                        .put("label", m.label)
                        .put("desc", m.desc)
                        .put("size", m.size)
                        .put("installed", installed(c, m.id))
                        .put("selected", m.id.equals(sel)));
            } catch (Exception ignored) { }
        }
        return a.toString();
    }

    /** 下载 + 校验 + 解压；断点续传靠 .parts/ 里已完成的块。 */
    public static void download(final Context ctx, final AsrEngine.Host host, final String id) {
        final Model m = find(id);
        if (m == null) return;
        EX.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (installed(ctx, m.id)) {
                        emit(host, m.id, "installed", 100, "已安装", true);
                        return;
                    }
                    asrRoot(ctx).mkdirs();
                    final File pdir = new File(asrRoot(ctx), m.id + ".parts");
                    if (!pdir.isDirectory() && !pdir.mkdirs()) {
                        throw new IllegalStateException("无法创建下载目录");
                    }
                    final int parts = (int) ((m.size + CHUNK - 1) / CHUNK);
                    final AtomicLong done = new AtomicLong(0);
                    final AtomicReference<String> err = new AtomicReference<String>(null);
                    emit(host, m.id, "downloading", 0, "连接仓库…", false);

                    /* 方案 A（用户选定）：模型包一律走 GitHub 分块（4MB + Range 续传）。
                       实测 Gitee 附件 >15MB 随机断流且不支持 Range，167MB 模型基本下不完，
                       故不再先试 Gitee；Gitee 仅保留给 APK。如需回退把 USE_GITEE_MODELS 改 true。 */
                    if (USE_GITEE_MODELS && giteeSingle(ctx, host, m)) return;

                    ExecutorService pool = Executors.newFixedThreadPool(WORKERS);
                    for (int i = 0; i < parts; i++) {
                        final int idx = i;
                        pool.execute(new Runnable() {
                            @Override public void run() {
                                if (err.get() != null) return;
                                long start = (long) idx * CHUNK;
                                long end = Math.min(m.size - 1, start + CHUNK - 1);
                                long expect = end - start + 1;
                                File f = new File(pdir, idx + ".bin");
                                if (f.isFile() && f.length() == expect) {
                                    bump(host, m, done, expect);
                                    return;
                                }
                                for (int a = 0; a < 4; a++) {
                                    HttpURLConnection c = null;
                                    try {
                                        c = openRange(m.assetId, start, end);
                                        int code = c.getResponseCode();
                                        if (code != 206) throw new IllegalStateException("HTTP " + code);
                                        InputStream in = c.getInputStream();
                                        FileOutputStream out = new FileOutputStream(f);
                                        byte[] buf = new byte[64 * 1024];
                                        int n;
                                        long got = 0;
                                        while ((n = in.read(buf)) > 0) {
                                            out.write(buf, 0, n);
                                            got += n;
                                        }
                                        out.close();
                                        in.close();
                                        if (got != expect) throw new IllegalStateException("分块长度不符");
                                        bump(host, m, done, expect);
                                        return;
                                    } catch (Throwable t) {
                                        if (f.exists()) f.delete();
                                        if (a == 3) {
                                            err.compareAndSet(null, t.getMessage() == null
                                                    ? "网络失败" : t.getMessage());
                                        }
                                    } finally {
                                        if (c != null) c.disconnect();
                                    }
                                }
                            }
                        });
                    }
                    pool.shutdown();
                    pool.awaitTermination(30, TimeUnit.MINUTES);
                    if (err.get() != null) {
                        /* 已完成的块保留在 .parts/，再点一次下载即可续传。 */
                        emit(host, m.id, "error", 0,
                                "下载中断：" + err.get() + "（再点一次可续传）", false);
                        return;
                    }

                    File part = new File(asrRoot(ctx), m.id + ".zip.part");
                    FileOutputStream out = new FileOutputStream(part);
                    for (int i = 0; i < parts; i++) {
                        File f = new File(pdir, i + ".bin");
                        if (!f.isFile()) throw new IllegalStateException("缺少分块 " + i);
                        FileInputStream in = new FileInputStream(f);
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        in.close();
                    }
                    out.close();
                    if (part.length() != m.size) throw new IllegalStateException("文件大小不符，请重试");
                    emit(host, m.id, "unzipping", 100, "校验并解压…", false);
                    if (!sha256(part).equalsIgnoreCase(m.sha256)) {
                        part.delete();
                        throw new IllegalStateException("校验失败，请重试");
                    }
                    unzip(ctx, m, part);
                    part.delete();
                    deleteRec(pdir);
                    /* 第一次下载完直接设为当前，省掉用户再点一次「设为当前」。 */
                    if (selectedId(ctx).isEmpty()) {
                        prefs(ctx).edit().putString(KEY_SELECTED, m.id).apply();
                    }
                    emit(host, m.id, "installed", 100, "已安装，可开 CC 使用", true);
                } catch (Throwable t) {
                    emit(host, m.id, "error", 0,
                            t.getMessage() == null ? "安装失败" : t.getMessage(), false);
                }
            }
        });
    }

    public static void select(final Context ctx, final AsrEngine.Host host, final String id) {
        if (!installed(ctx, id)) {
            emit(host, id, "error", 0, "请先下载该模型", false);
            return;
        }
        prefs(ctx).edit().putString(KEY_SELECTED, id).apply();
        /* 重新启用：彻底释放常驻的 native 识别器，下次 start 重建。 */
        AsrEngine.release();
        TrackBuilder.releaseShared();
        emit(host, id, "installed", 100, "已设为当前模型", true);
    }

    public static void delete(final Context ctx, final AsrEngine.Host host, final String id) {
        final Model m = find(id);
        if (m == null) return;
        EX.execute(new Runnable() {
            @Override public void run() {
                boolean was = m.id.equals(selectedId(ctx));
                deleteRec(modelDir(ctx, m.id));
                deleteRec(new File(asrRoot(ctx), m.id + ".tmp"));
                deleteRec(new File(asrRoot(ctx), m.id + ".parts"));
                new File(asrRoot(ctx), m.id + ".zip.part").delete();
                new File(asrRoot(ctx), m.id + ".zip").delete();
                if (was) {
                    prefs(ctx).edit().remove(KEY_SELECTED).apply();
                    /* 删掉的正是当前模型：释放 native 识别器，避免残留指向已删文件。 */
                    AsrEngine.release();
                    TrackBuilder.releaseShared();
                }
                emit(host, m.id, "idle", 0, "已删除", true);
            }
        });
    }

    /** Gitee Release 里的模型包地址（国内中转，二进制只能走 Release 附件）。 */
    private static String giteeUrl(Model m, String suffix) {
        return "https://gitee.com/hagemilab/gi/releases/download/v1.1.8-models/" + m.zip + suffix;
    }

    /** 超过 Gitee 单附件 100MB 上限的包拆成多卷；返回 null 表示单包。
     *  Gitee 附件下载不支持 Range、且单连接约 36MB 会提前断流，故按 20MB 一卷切成 8 卷。 */
    private static String[] giteeParts(Model m) {
        if ("xasr".equals(m.id)) return new String[]{".p1", ".p2", ".p3", ".p4", ".p5", ".p6", ".p7", ".p8"};
        return null;
    }

    /**
     * 从 Gitee 单流整包下载（该入口不支持 Range）。
     * 成功（长度 + SHA-256 校验通过并解压）返回 true；任何失败返回 false，由调用方降级。
     */
    private static boolean giteeSingle(Context ctx, AsrEngine.Host host, Model m) {
        HttpURLConnection c = null;
        FileOutputStream out = null;
        File part = new File(asrRoot(ctx), m.id + ".zip.part");
        try {
            String[] parts = giteeParts(m);
            if (parts == null) parts = new String[]{""};
            out = new FileOutputStream(part);
            byte[] buf = new byte[64 * 1024];
            long got = 0;
            long lastEmit = 0;
            for (String suf : parts) {
                c = (HttpURLConnection) new URL(giteeUrl(m, suf)).openConnection();
                c.setConnectTimeout(20000);
                c.setReadTimeout(60000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", "GIme/" + BuildConfig.VERSION_NAME);
                if (c.getResponseCode() != 200) { out.close(); out = null; part.delete(); return false; }
                long len = c.getContentLength();
                InputStream in = c.getInputStream();
                long seg = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    got += n;
                    seg += n;
                    if (got - lastEmit > 512 * 1024) {
                        lastEmit = got;
                        int pct = (int) (got * 100 / m.size);
                        emit(host, m.id, "downloading", pct, "下载中 " + pct + "%（镜像）", false);
                    }
                }
                in.close();
                c.disconnect();
                c = null;
                if (len > 0 && seg != len) { out.close(); out = null; part.delete(); return false; }
            }
            out.close();
            out = null;
            if (got != m.size) { part.delete(); return false; }
            emit(host, m.id, "unzipping", 100, "校验并解压…", false);
            if (!sha256(part).equalsIgnoreCase(m.sha256)) {
                part.delete();
                return false;
            }
            unzip(ctx, m, part);
            part.delete();
            if (selectedId(ctx).isEmpty()) {
                prefs(ctx).edit().putString(KEY_SELECTED, m.id).apply();
            }
            emit(host, m.id, "installed", 100, "已安装，可开 CC 使用", true);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignored) {}
            if (c != null) c.disconnect();
            /* 半截文件留着没用（下面改走分块），清掉免得下次误判。 */
            if (part.exists() && part.length() != m.size) part.delete();
        }
    }

    private static HttpURLConnection openRange(long assetId, long start, long end) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://api.github.com/repos/" + REPO + "/releases/assets/" + assetId)
                .openConnection();
        c.setInstanceFollowRedirects(true);   /* 302 到 release-assets CDN，Range 会一起带过去 */
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setRequestProperty("Accept", "application/octet-stream");
        c.setRequestProperty("User-Agent", "GIme-ASR/1.0");
        c.setRequestProperty("Range", "bytes=" + start + "-" + end);
        return c;
    }

    private static void bump(AsrEngine.Host host, Model m, AtomicLong done, long add) {
        long d = done.addAndGet(add);
        int pct = (int) (d * 100 / m.size);
        if (pct > 100) pct = 100;
        emit(host, m.id, "downloading", pct, "下载中 " + pct + "%", false);
    }

    private static void unzip(Context ctx, Model m, File zip) throws Exception {
        File target = modelDir(ctx, m.id);
        File tmp = new File(asrRoot(ctx), m.id + ".tmp");
        deleteRec(tmp);
        if (!tmp.mkdirs()) throw new IllegalStateException("无法创建解压目录");
        ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)));
        try {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (!e.isDirectory()) {
                    /* 只取文件名，挡掉 ../ 这类 Zip Slip。 */
                    String name = new File(e.getName()).getName();
                    if (name.length() > 0) {
                        FileOutputStream fo = new FileOutputStream(new File(tmp, name));
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = zis.read(buf)) > 0) fo.write(buf, 0, n);
                        fo.close();
                    }
                }
                zis.closeEntry();
            }
        } finally {
            zis.close();
        }
        for (String f : m.files) {
            File x = new File(tmp, f);
            if (!x.isFile() || x.length() <= 0) throw new IllegalStateException("模型文件缺失：" + f);
        }
        deleteRec(target);
        if (!tmp.renameTo(target)) throw new IllegalStateException("无法保存模型");
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        InputStream in = new BufferedInputStream(new FileInputStream(f));
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        in.close();
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] ks = f.listFiles();
            if (ks != null) for (File k : ks) deleteRec(k);
        }
        f.delete();
    }

    private static void emit(AsrEngine.Host host, String id, String state, int pct, String msg, boolean refresh) {
        try {
            host.js("window.giModelStatus&&giModelStatus(" + new JSONObject()
                    .put("id", id).put("state", state).put("pct", pct)
                    .put("msg", msg).put("refresh", refresh).toString() + ")");
        } catch (Exception ignored) { }
    }
}
