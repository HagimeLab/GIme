package com.fan.shuatiku;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;

/**
 * 字幕轨与生成队列的落盘。
 *
 * <p>轨：files/subs/&lt;bvid&gt;-&lt;page&gt;.json，形如
 * {"bvid":"BV...","page":1,"model":"xasr-480ms-int8","ver":1,
 *  "segs":[{"s":0.0,"e":5.3,"t":"..."}]}
 * 队列：files/subs/queue.json，每项 {bvid,page,title,status,done,total}
 * status = queued | running | ready | failed
 *
 * <p>轨里带 model 字段：换模型/换参数后旧轨的文本口径就变了，读的时候对不上就当没有。
 */
public final class SubsStore {

    /** 轨格式/模型口径版本。改了识别配置就 +1，旧轨自动失效。 */
    public static final int TRACK_VER = 1;
    public static final String MODEL_TAG = "xasr-480ms-int8";

    private static final Object LOCK = new Object();

    private SubsStore() { }

    public static File dir(Context c) {
        File d = new File(c.getFilesDir(), "subs");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    public static File trackFile(Context c, String bvid, int page) {
        return new File(dir(c), bvid + "-" + page + ".json");
    }

    /** 读到能用的轨才返回，否则 null（缺失 / 解析失败 / 版本或模型对不上）。 */
    public static String readTrack(Context c, String bvid, int page) {
        File f = trackFile(c, bvid, page);
        if (!f.isFile()) return null;
        try {
            String s = readAll(f);
            JSONObject o = new JSONObject(s);
            if (o.optInt("ver", 0) != TRACK_VER) return null;
            if (!MODEL_TAG.equals(o.optString("model", ""))) return null;
            JSONArray segs = o.optJSONArray("segs");
            if (segs == null || segs.length() == 0) return null;
            return s;
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean hasTrack(Context c, String bvid, int page) {
        return readTrack(c, bvid, page) != null;
    }

    /** 这个视频已经落盘的轨对应的分P号（不解析内容，只看文件名），给选集列表标「已完成」。 */
    public static java.util.List<Integer> trackPages(Context c, String bvid) {
        java.util.List<Integer> out = new java.util.ArrayList<>();
        File[] fs = dir(c).listFiles();
        if (fs == null) return out;
        String pre = bvid + "-";
        for (File f : fs) {
            String n = f.getName();
            if (!n.startsWith(pre) || !n.endsWith(".json")) continue;
            String mid = n.substring(pre.length(), n.length() - ".json".length());
            try { out.add(Integer.parseInt(mid)); } catch (Throwable ignored) { }
        }
        return out;
    }

    public static void deleteTrack(Context c, String bvid, int page) {
        File f = trackFile(c, bvid, page);
        if (f.isFile()) f.delete();
    }

    /** 先写 .tmp 再改名，被杀在半路也不会留下半个 JSON。 */
    public static void saveTrack(Context c, String bvid, int page, JSONArray segs) throws Exception {
        JSONObject o = new JSONObject()
                .put("bvid", bvid).put("page", page)
                .put("model", MODEL_TAG).put("ver", TRACK_VER)
                .put("segs", segs);
        File f = trackFile(c, bvid, page);
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream fos = new FileOutputStream(tmp);
        fos.write(o.toString().getBytes("UTF-8"));
        fos.close();
        if (f.exists()) f.delete();
        if (!tmp.renameTo(f)) throw new IllegalStateException("轨写入失败");
    }

    /* ---------------- 队列 ---------------- */

    private static File queueFile(Context c) {
        return new File(dir(c), "queue.json");
    }

    public static JSONArray queue(Context c) {
        synchronized (LOCK) {
            File f = queueFile(c);
            if (!f.isFile()) return new JSONArray();
            try {
                return new JSONArray(readAll(f));
            } catch (Throwable t) {
                return new JSONArray();
            }
        }
    }

    private static void writeQueue(Context c, JSONArray a) {
        synchronized (LOCK) {
            File f = queueFile(c);
            File tmp = new File(f.getPath() + ".tmp");
            try {
                FileOutputStream fos = new FileOutputStream(tmp);
                fos.write(a.toString().getBytes("UTF-8"));
                fos.close();
                if (f.exists()) f.delete();
                tmp.renameTo(f);
            } catch (Throwable ignored) { }
        }
    }

    public static JSONObject entry(Context c, String bvid, int page) {
        JSONArray a = queue(c);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && bvid.equals(o.optString("bvid")) && o.optInt("page") == page) return o;
        }
        return null;
    }

    /** 有就更新、没有就追加。返回合并后的条目。 */
    public static JSONObject put(Context c, String bvid, int page, String title, String status) {
        JSONArray a = queue(c);
        JSONObject found = null;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && bvid.equals(o.optString("bvid")) && o.optInt("page") == page) { found = o; break; }
        }
        if (found == null) {
            found = new JSONObject();
            try {
                found.put("bvid", bvid).put("page", page).put("title", title == null ? "" : title)
                        .put("status", status).put("done", 0).put("total", 0);
                a.put(found);
            } catch (Throwable ignored) { }
        } else {
            try {
                found.put("status", status);
                if (title != null && !title.isEmpty()) found.put("title", title);
            } catch (Throwable ignored) { }
        }
        writeQueue(c, a);
        return found;
    }

    public static void setProgress(Context c, String bvid, int page, int done, int total) {
        JSONArray a = queue(c);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && bvid.equals(o.optString("bvid")) && o.optInt("page") == page) {
                try { o.put("done", done).put("total", total); } catch (Throwable ignored) { }
                break;
            }
        }
        writeQueue(c, a);
    }

    public static void remove(Context c, String bvid, int page) {
        JSONArray a = queue(c);
        JSONArray b = new JSONArray();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            if (bvid.equals(o.optString("bvid")) && o.optInt("page") == page) continue;
            b.put(o);
        }
        writeQueue(c, b);
    }

    /** 进程被杀/服务被停后，running 会变成僵尸状态；服务起来时先回收成 queued。 */
    public static void resetRunning(Context c) {
        JSONArray a = queue(c);
        boolean changed = false;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && "running".equals(o.optString("status"))) {
                try { o.put("status", "queued"); changed = true; } catch (Throwable ignored) { }
            }
        }
        if (changed) writeQueue(c, a);
    }

    /** 下一个待做项（queued 优先）。返回 null 表示队列空。 */
    public static JSONObject nextPending(Context c) {
        JSONArray a = queue(c);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && "queued".equals(o.optString("status"))) return o;
        }
        return null;
    }

    public static int pendingCount(Context c) {
        JSONArray a = queue(c);
        int n = 0;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null) {
                String st = o.optString("status");
                if ("queued".equals(st) || "running".equals(st)) n++;
            }
        }
        return n;
    }

    private static String readAll(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }
}
