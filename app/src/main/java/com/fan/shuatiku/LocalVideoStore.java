package com.fan.shuatiku;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * 本地视频库：用户从系统文件选择器、或微信 / QQ「用其他应用打开」送进来的视频，
 * 统一复制进应用私有目录（{@code filesDir/localvideos/}），与哔哩哔哩 / 抖音两条
 * 在线来源完全独立——不依赖任何账号，也不受上游直链过期影响。
 *
 * <p>为什么复制而不是记住 SAF URI：微信 / QQ 给的 content URI 是一次性临时授权，
 * 进程重启就失效；持久授权（takePersistableUriPermission）只对 ACTION_OPEN_DOCUMENT
 * 有效，外部分享进来的拿不到。复制一份私有副本，播放 / 缩略图 / 删除都只碰自己的文件，
 * 行为与 B 站缓存一致，也符合「页面只拿回环编号」的纪律。
 *
 * <p>索引落在 {@code index.json}（synchronized 读写）；每条一个媒体文件 + 一张缩略图。
 * 播放走 {@link BiliStream} 的 {@code /local/} 路由（本地文件 Range 服务），页面拿到的
 * 仍然只有 {@code http://127.0.0.1:8766/local/<hex>.mp4}。
 */
public final class LocalVideoStore {

    private LocalVideoStore() { }

    /** id 形状：lv + 16 位小写 hex（与 BiliStream 的 token 同宽，BridgeGuard.lvId 钉死）。 */
    static boolean idOk(String id) {
        if (id == null || id.length() != 18) return false;
        if (id.charAt(0) != 'l' || id.charAt(1) != 'v') return false;
        for (int i = 2; i < 18; i++) {
            char c = id.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    private static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "localvideos");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    private static File indexFile(Context ctx) { return new File(dir(ctx), "index.json"); }

    /** 视频扩展名白名单：SAF / 外部分享给的 MIME 偶尔是 octet-stream，靠扩展名兜底。 */
    private static final String[] VIDEO_EXT = {
            ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".3gp", ".ts", ".flv", ".wmv", ".mpg", ".mpeg"
    };

    static boolean looksVideo(String name, String mime) {
        if (mime != null && mime.toLowerCase(Locale.ROOT).startsWith("video/")) return true;
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String e : VIDEO_EXT) if (lower.endsWith(e)) return true;
        return false;
    }

    private static String extOf(String name) {
        if (name != null) {
            String lower = name.toLowerCase(Locale.ROOT);
            for (String e : VIDEO_EXT) if (lower.endsWith(e)) return e;
        }
        return ".mp4";
    }

    private static String titleOf(String name) {
        if (name == null || name.trim().isEmpty()) return "本地视频";
        String t = name.trim();
        int dot = t.lastIndexOf('.');
        if (dot > 0) t = t.substring(0, dot);
        return t.isEmpty() ? "本地视频" : t;
    }

    private static final Object LOCK = new Object();

    /* ---------------- 索引读写（同一把锁串行化） ----------------
       写索引必须是「原子替换 + 留一份上一版」：先落 tmp 并 fsync，再把旧 index 改名为
       index.bak.json，最后 tmp 改名成 index.json。任何一步崩了，loadIndex 都能从 .bak 回退，
       不会出现「视频文件都在、列表却是空的」。saveIndex 返回真实写盘结果，导入据此回执。 */

    private static final String BAK_NAME = "index.bak.json";

    private static JSONArray readIndex(File f) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        InputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        } finally { in.close(); }
        return new JSONArray(bos.toString("UTF-8"));
    }

    private static JSONArray loadIndex(Context ctx) {
        synchronized (LOCK) {
            File main = indexFile(ctx);
            File bak = new File(dir(ctx), BAK_NAME);
            if (main.isFile()) {
                try { return readIndex(main); }
                catch (Exception e) {
                    android.util.Log.w("GIME_LV", "index.json 读坏，试备份: " + e);
                }
            }
            if (bak.isFile()) {
                try {
                    JSONArray arr = readIndex(bak);
                    /* 备份可用就把它扶正，下次读不用再走异常分支 */
                    try { saveIndexLocked(ctx, arr); } catch (Throwable ignored) { }
                    return arr;
                } catch (Exception e) {
                    android.util.Log.w("GIME_LV", "备份也读不了: " + e);
                }
            }
            return new JSONArray();
        }
    }

    /** @return true 表示已确认落盘（含旧版已备份）；false 表示写失败，调用方不能当成功。 */
    private static boolean saveIndex(Context ctx, JSONArray arr) {
        synchronized (LOCK) { return saveIndexLocked(ctx, arr); }
    }

    private static boolean saveIndexLocked(Context ctx, JSONArray arr) {
        File d = dir(ctx);
        File tmp = new File(d, "index.tmp");
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(arr.toString().getBytes("UTF-8"));
                out.flush();
                try { out.getFD().sync(); } catch (Throwable ignored) { }
            } finally { out.close(); }
        } catch (Exception e) {
            android.util.Log.w("GIME_LV", "写 tmp 失败: " + e);
            tmp.delete();
            return false;
        }
        File dst = indexFile(ctx);
        File bak = new File(d, BAK_NAME);
        try {
            if (dst.isFile()) {
                bak.delete();
                if (!dst.renameTo(bak)) {
                    /* 有些文件系统 rename 会失败：退化成先复制再删 */
                    java.nio.file.Files.copy(dst.toPath(), bak.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    if (!dst.delete()) throw new java.io.IOException("旧索引删不掉");
                }
            }
            if (!tmp.renameTo(dst)) throw new java.io.IOException("tmp 改名失败");
            return true;
        } catch (Exception e) {
            android.util.Log.w("GIME_LV", "替换索引失败: " + e);
            try {
                if (!dst.isFile() && bak.isFile()) bak.renameTo(dst);   /* 尽力把旧版放回去 */
            } catch (Throwable ignored) { }
            return false;
        }
    }

    /* ---------------- 导入 ---------------- */

    /**
     * 把一个 content / file URI 复制进私有库并登记元数据。耗时操作（IO + 解码），
     * 调用方必须在后台线程跑。失败抛异常，由调用方转成人话回执。
     *
     * @return 该条的元数据 JSON（不含缩略图，列表接口才带）
     */
    static JSONObject importVideo(Context ctx, Uri uri, String name) throws Exception {
        File d = dir(ctx);
        String id = "lv" + McpServer.randomHex(8);
        File media = new File(d, id + extOf(name));
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new IllegalStateException("读不到这个文件（可能已失效）");
        long size = 0;
        try {
            OutputStream out = new FileOutputStream(media);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); size += n; }
            } finally { out.close(); }
        } finally { in.close(); }
        if (size <= 0) { media.delete(); throw new IllegalStateException("文件是空的"); }

        /* 容器/编码先验一遍：WebView 只稳定解 H.264 / H.265 / VP8 / VP9 / AV1。
           拿来一个 avi/flv/wmv 直接登记成「可播」，点开就是黑屏——这里把结论写进条目。 */
        String codecNote = "";
        boolean playable = true;
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            ex.setDataSource(media.getAbsolutePath());
            String vmime = "";
            int tracks = ex.getTrackCount();
            for (int i = 0; i < tracks; i++) {
                String m = ex.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) { vmime = m.toLowerCase(Locale.ROOT); break; }
            }
            if (vmime.isEmpty()) {
                playable = false;
                codecNote = "这个文件里没有视频轨道";
            } else if (!(vmime.equals("video/avc") || vmime.equals("video/hevc")
                    || vmime.equals("video/x-vnd.on2.vp8") || vmime.equals("video/x-vnd.on2.vp9")
                    || vmime.equals("video/av01") || vmime.equals("video/mp4v-es"))) {
                playable = false;
                codecNote = "编码 " + vmime.replace("video/", "") + " 播放器可能不支持";
            }
        } catch (Exception e) {
            /* 容器都解析不出来（老 avi/flv 常见）：文件照样留着，但标成不可播，别骗用户 */
            playable = false;
            codecNote = "这个容器播放器解不了（" + (name == null ? "" : name) + "）";
        } finally {
            try { ex.release(); } catch (Throwable ignored) { }
        }

        long durationMs = 0;
        int w = 0, h = 0;
        Bitmap frame = null;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(media.getAbsolutePath());
            String dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (dur != null) durationMs = Long.parseLong(dur);
            String ws = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (ws != null) w = Integer.parseInt(ws);
            if (hs != null) h = Integer.parseInt(hs);
            String rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (rot != null && (Integer.parseInt(rot) == 90 || Integer.parseInt(rot) == 270)) {
                int t = w; w = h; h = t;
            }
            long atUs = Math.min(1_000_000L, Math.max(0, durationMs * 1000L / 2));
            frame = mmr.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
        } catch (Exception ignored) {
            /* 解码失败不致命：时长记 0、缩略图缺省，文件仍可播（WebView 自己解） */
        } finally {
            try { mmr.release(); } catch (Exception ignored) { }
        }
        if (frame != null) {
            try {
                int max = 240;
                int fw = frame.getWidth(), fh = frame.getHeight();
                float k = Math.min(1f, max / (float) Math.max(fw, fh));
                Bitmap small = (k < 1f)
                        ? Bitmap.createScaledBitmap(frame, Math.max(1, Math.round(fw * k)), Math.max(1, Math.round(fh * k)), true)
                        : frame;
                OutputStream jo = new FileOutputStream(new File(d, id + ".jpg"));
                try { small.compress(Bitmap.CompressFormat.JPEG, 62, jo); } finally { jo.close(); }
                if (small != frame) small.recycle();
            } catch (Exception ignored) {
            } finally { frame.recycle(); }
        }

        JSONObject meta = new JSONObject();
        meta.put("id", id);
        meta.put("title", titleOf(name));
        meta.put("file", media.getName());
        meta.put("size", size);
        meta.put("duration", Math.round(durationMs / 1000.0));
        meta.put("width", w);
        meta.put("height", h);
        meta.put("addedAt", System.currentTimeMillis());
        meta.put("playable", playable);
        if (!codecNote.isEmpty()) meta.put("note", codecNote);

        synchronized (LOCK) {
            JSONArray arr = loadIndex(ctx);
            arr.put(meta);
            if (!saveIndexLocked(ctx, arr)) {
                /* 文件和索引必须同生共死：索引没写进去就当场回滚媒体，别留一个看不见的孤儿 */
                media.delete();
                new File(d, id + ".jpg").delete();
                throw new IllegalStateException("索引写入失败，这次导入没有生效");
            }
        }
        return meta;
    }

    /* ---------------- 列表 / 删除 / 取文件 ---------------- */

    /** 列表（按导入时间倒序），每条带缩略图 data URL；文件已不存在的条目顺手清掉。 */
    static JSONArray list(Context ctx) {
        JSONArray arr = loadIndex(ctx);
        JSONArray out = new JSONArray();
        boolean dirty = false;
        File d = dir(ctx);
        for (int i = arr.length() - 1; i >= 0; i--) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) { dirty = true; continue; }
            File media = new File(d, o.optString("file"));
            if (!media.isFile()) {
                new File(d, o.optString("id") + ".jpg").delete();
                dirty = true;
                continue;
            }
            try {
                JSONObject item = new JSONObject(o.toString());
                item.put("size", media.length());
                item.put("thumb", thumbDataUrl(new File(d, o.optString("id") + ".jpg")));
                out.put(item);
            } catch (Exception ignored) { }
        }
        if (dirty) {
            /* 重建索引：只保留文件还在的条目 */
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && new File(d, o.optString("file")).isFile()) keep.put(o);
            }
            saveIndex(ctx, keep);
        }
        return out;
    }

    private static String thumbDataUrl(File jpg) {
        if (!jpg.isFile()) return "";
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            InputStream in = new java.io.FileInputStream(jpg);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            } finally { in.close(); }
            return "data:image/jpeg;base64,"
                    + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    /** 删除一条：媒体 + 缩略图 + 索引。返回被删媒体文件的绝对路径（供撤销播放票），没删到返回 null。 */
    static String delete(Context ctx, String id) {
        if (!idOk(id)) return null;
        File d = dir(ctx);
        String path = null;
        synchronized (LOCK) {
            JSONArray arr = loadIndex(ctx);
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (id.equals(o.optString("id"))) {
                    File media = new File(d, o.optString("file"));
                    path = media.getAbsolutePath();
                    media.delete();
                    new File(d, id + ".jpg").delete();
                } else {
                    keep.put(o);
                }
            }
            saveIndex(ctx, keep);
        }
        return path;
    }

    /** 取媒体文件（播放票用）；id 非法或文件不在返回 null。 */
    static File fileOf(Context ctx, String id) {
        if (!idOk(id)) return null;
        JSONArray arr = loadIndex(ctx);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) {
                File f = new File(dir(ctx), o.optString("file"));
                return f.isFile() ? f : null;
            }
        }
        return null;
    }

    static JSONObject metaOf(Context ctx, String id) {
        JSONArray arr = loadIndex(ctx);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) return o;
        }
        return null;
    }

    /** 单条缩略图 data URL（播放页 poster 用）；没有返回空串。 */
    static String thumbOf(Context ctx, String id) {
        if (!idOk(id)) return "";
        return thumbDataUrl(new File(dir(ctx), id + ".jpg"));
    }
}