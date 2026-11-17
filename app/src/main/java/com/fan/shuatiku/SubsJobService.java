package com.fan.shuatiku;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/**
 * 字幕生成的前台服务：退到桌面/锁屏也继续跑，通知栏给进度和取消入口。
 *
 * <p>一次只跑一个任务（这台机器同时跑两个识别器会抢内存），队列里排着当前集和下一集。
 * 每完成一集就落一条轨道；用户取消只影响正在跑的那个，已完成的保留。
 */
public class SubsJobService extends Service {

    public static final String ACTION_ENQUEUE = "com.fan.shuatiku.subs.ENQUEUE";
    public static final String ACTION_CANCEL = "com.fan.shuatiku.subs.CANCEL";
    public static final String EXTRA_BVID = "bvid";
    public static final String EXTRA_PAGE = "page";
    public static final String EXTRA_TITLE = "title";

    private static final String CHANNEL = "gime-subs";
    private static final int NOTIF_PROGRESS = 8801;
    private static final int NOTIF_DONE_BASE = 8900;

    private volatile boolean canceled = false;
    private volatile String runningKey = "";
    private Thread worker;

    public static void enqueue(Context c, String bvid, int page, String title) {
        Intent i = new Intent(c, SubsJobService.class);
        i.setAction(ACTION_ENQUEUE);
        i.putExtra(EXTRA_BVID, bvid);
        i.putExtra(EXTRA_PAGE, page);
        i.putExtra(EXTRA_TITLE, title);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    public static void cancel(Context c, String bvid, int page) {
        Intent i = new Intent(c, SubsJobService.class);
        i.setAction(ACTION_CANCEL);
        i.putExtra(EXTRA_BVID, bvid);
        i.putExtra(EXTRA_PAGE, page);
        c.startService(i);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        BiliStream.setCookieSource(new BiliStream.CookieSource() {
            @Override public String cookie() { return SubsJobService.this.cookie(); }
        });
        channel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_CANCEL.equals(action) && intent != null) {
            String bvid = intent.getStringExtra(EXTRA_BVID);
            int page = intent.getIntExtra(EXTRA_PAGE, 0);
            if (bvid != null && bvid.equals(keyBvid(runningKey)) && page == keyPage(runningKey)) canceled = true;
            SubsStore.remove(this, bvid, page);
            SubsStore.deleteTrack(this, bvid, page);
        } else if (ACTION_ENQUEUE.equals(action) && intent != null) {
            String bvid = intent.getStringExtra(EXTRA_BVID);
            int page = intent.getIntExtra(EXTRA_PAGE, 0);
            String title = intent.getStringExtra(EXTRA_TITLE);
            if (bvid != null && page > 0 && !SubsStore.hasTrack(this, bvid, page)) {
                /* 已经在队列里/正在跑就别再插一份：put("queued") 会把 running 降级，
                   跑完那一份之后 worker 可能又把同一集当新任务重跑一遍。 */
                JSONObject e = SubsStore.entry(this, bvid, page);
                String st = e == null ? "" : e.optString("status", "");
                if (!"queued".equals(st) && !"running".equals(st)) {
                    /* 最多同时缓存两个（含正在跑的那个）：再点别的集就不再排了 */
                    if (SubsStore.pendingCount(this) < 2) {
                        SubsStore.put(this, bvid, page, title, "queued");
                    }
                }
            }
        }
        startForeground(NOTIF_PROGRESS, buildProgress("字幕君准备中…", 0, 0));
        ensureWorker();
        return START_NOT_STICKY;
    }

    private void ensureWorker() {
        if (worker != null && worker.isAlive()) return;
        worker = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "gime-subs");
        worker.start();
    }

    private void loop() {
        try {
            /* 只在这个 worker 真正起来时回收僵尸状态：服务还活着的时候不要动 running，
               否则用户再入队一集就会把正在跑的那集降级成 queued。 */
            SubsStore.resetRunning(this);
            while (true) {
                JSONObject job = SubsStore.nextPending(this);
                if (job == null) break;
                String bvid = job.optString("bvid");
                int page = job.optInt("page");
                String title = job.optString("title");
                StringBuilder key = new StringBuilder(bvid).append(':').append(page);
                runningKey = key.toString();
                canceled = false;
                SubsStore.put(this, bvid, page, title, "running");
                boolean ok = runOne(bvid, page, title);
                /* 这一集的所有分段跑完了：会话不再需要，立刻把约 275MB 还回去。
                   （段与段之间是复用的，省掉每段 3.5s 加载。） */
                TrackBuilder.releaseRust();
                if (ok) {
                    SubsStore.put(this, bvid, page, title, "ready");
                    notifyDone(title, page);
                } else if (!canceled) {
                    SubsStore.put(this, bvid, page, title, "failed");
                }
                runningKey = "";
            }
        } catch (Throwable t) {
            android.util.Log.w("GIME_SUBS", "worker: " + t);
        } finally {
            try { TrackBuilder.releaseRust(); } catch (Throwable ignored) { }
            stopForeground(true);
            stopSelf();
        }
    }

    private boolean runOne(String bvid, int page, String title) {
        File mp4 = null;
        try {
            String name = title == null || title.isEmpty() ? ("P" + page) : title;
            notifyProgress("字幕君正在生成 " + name + " · 0%", 0, 100, bvid, page);

            String ck = cookie();
            if (ck.isEmpty()) return false;
            JSONObject v = BiliWeb.view(ck, bvid);
            JSONArray pages = v.optJSONArray("pages");
            if (pages == null || page > pages.length()) return false;
            long cid = pages.getJSONObject(page - 1).getLong("cid");
            JSONObject play = BiliWeb.play(ck, bvid, cid, 64);
            String url = play.optString("url", "");
            if (url.isEmpty()) return false;
            String local = BiliStream.issue(url);

            File dir = new File(getCacheDir(), "subs");
            if (!dir.isDirectory()) dir.mkdirs();
            mp4 = new File(dir, bvid + "-" + page + ".mp4");
            final String fb = bvid;
            final int fp = page;
            final String fname = name;
            /* 网络波动：断流/卡住（20 秒没新字节）都删掉半截文件重下，最多 5 次；
               下载过程也报百分比，避免看起来「卡在 0%」 */
            for (int attempt = 0; ; attempt++) {
                try {
                    AudioPcm.download(local, mp4, new AudioPcm.DlCb() {
                        @Override public void onBytes(long done, long total) {
                            /* 下载阶段占 1–30%：长视频的 mp4 有两三百 MB、要下好几分钟，
                               原来压在 1–8% 这一窄带里，看起来就像「卡在 8%」。 */
                            int pct = total > 0
                                    ? (int) Math.min(30L, 1 + 29L * done / total)
                                    : 3;
                            SubsStore.setProgress(SubsJobService.this, fb, fp, pct, 100);
                            notifyProgress("字幕君正在下载 " + fname + " · " + pct + "%",
                                    pct, 100, fb, fp);
                        }
                    });
                    break;
                } catch (Exception de) {
                    if (mp4.exists()) mp4.delete();
                    if (attempt >= 4) throw de;
                    SubsStore.setProgress(SubsJobService.this, fb, fp, 1, 100);
                    notifyProgress("网络波动，重试下载（" + (attempt + 2) + "/5）", 1, 100, fb, fp);
                }
            }
            if (canceled) return false;

            notifyProgress("字幕君正在生成 " + name + " · 解码音频", 31, 100, bvid, page);
            /* 长视频整条 PCM 会 OOM（92 分钟≈356MB float），按 10 分钟一段解一段识别，
               每段的时间戳加上段起点，最后拼成整条轨。 */
            final long durMs = AudioPcm.durationMs(mp4);
            final JSONArray segs = new JSONArray();
            final long[] lastNotify = {0};
            AudioPcm.decodeSegments(mp4, 600, new AudioPcm.SegCb() {
                @Override public void onSegment(float[] pcm, double startSec) throws Exception {
                    if (canceled) return;
                    final long segMs = Math.round(pcm.length * 1000.0 / AudioPcm.OUT_RATE);
                    JSONArray part = TrackBuilder.build(SubsJobService.this, pcm, new TrackBuilder.Ctl() {
                        @Override public boolean canceled() { return canceled; }
                        @Override public void progress(int done, int total) {
                            if (total <= 0) return;
                            long now = System.currentTimeMillis();
                            boolean finalTick = done >= total;
                            /* 回调约 0.4 秒一次：写盘/通知节流到 ~1 秒，但每段结束一定写一次 */
                            if (!finalTick && now - lastNotify[0] < 900) return;
                            lastNotify[0] = now;
                            long ms = (long) (startSec * 1000) + segMs * done / total;
                            int pct = durMs > 0 ? (int) Math.min(95L, 32 + 63L * ms / durMs) : 50;
                            SubsStore.setProgress(SubsJobService.this, fb, fp,
                                    (int) ms, (int) Math.max(1L, durMs));
                            notifyProgress("字幕君正在生成 " + fname + " · " + pct + "%", pct, 100, fb, fp);
                        }
                    });
                    for (int i = 0; i < part.length(); i++) {
                        JSONObject o = part.optJSONObject(i);
                        if (o == null) continue;
                        double s = o.optDouble("s", 0) + startSec;
                        double e = o.optDouble("e", s) + startSec;
                        JSONObject q = new JSONObject();
                        q.put("s", Math.round(s * 100) / 100.0);
                        q.put("e", Math.round(e * 100) / 100.0);
                        q.put("t", o.optString("t", ""));
                        segs.put(q);
                    }
                }
            });
            if (canceled) return false;
            if (segs.length() == 0) return false;
            SubsStore.saveTrack(this, bvid, page, segs);
            notifyProgress("字幕君生成好啦： " + name, 100, 100, bvid, page);
            autoNext(ck, bvid, pages, page);
            return true;
        } catch (Throwable t) {
            android.util.Log.w("GIME_SUBS", "job " + bvid + ":" + page + " -> " + t);
            return false;
        } finally {
            if (mp4 != null) mp4.delete();
        }
    }

    /** 当前集成功后，把下一集排进队列——用户不用手动点。 */
    private void autoNext(String ck, String bvid, JSONArray pages, int page) {
        try {
            int next = page + 1;
            if (pages == null || next > pages.length()) return;
            if (SubsStore.hasTrack(this, bvid, next)) return;
            if (SubsStore.entry(this, bvid, next) != null) return;
            /* 队列上限同样是 2：已有别的任务在跑/排队时不再往后挂，避免无限滚雪球 */
            if (SubsStore.pendingCount(this) >= 2) return;
            JSONObject pg = pages.getJSONObject(next - 1);
            SubsStore.put(this, bvid, next, pg.optString("part", "P" + next), "queued");
        } catch (Throwable ignored) { }
    }

    private String cookie() {
        SharedPreferences p = getSharedPreferences(BiliLoginActivity.PREFS, MODE_PRIVATE);
        try {
            return SecurePrefs.dec(p.getString(BiliLoginActivity.PREF_COOKIE, ""));
        } catch (Exception e) {
            return "";
        }
    }

    /* ---------------- 通知 ---------------- */

    private void channel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "字幕生成",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("后台生成视频字幕的进度");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification.Builder base(String title, String body) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(body)
                /* 不给展开视图留位置的话，部分 ROM 会把 addAction 的动作行整个吞掉 */
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        return b;
    }

    private Notification buildProgress(String text, int pct, int total) {
        Notification.Builder b = base("字幕君", text);
        if (total > 0) b.setProgress(100, pct, false);
        return b.build();
    }

    private void notifyProgress(String text, int pct, int total, String bvid, int page) {
        Notification.Builder b = base("字幕君", text);
        if (total > 0) b.setProgress(100, pct, false);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        Intent c = new Intent(this, SubsJobService.class);
        c.setAction(ACTION_CANCEL);
        c.putExtra(EXTRA_BVID, bvid);
        c.putExtra(EXTRA_PAGE, page);
        b.addAction(new Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel, "取消",
                PendingIntent.getService(this, 7, c, flags)).build());
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_PROGRESS, b.build());
    }

    /** 完成通知：不自动消失，留一条「已就绪」让用户点进来。 */
    private void notifyDone(String title, int page) {
        String name = title == null || title.isEmpty() ? ("P" + page) : title;
        Notification.Builder b = base("字幕君生成好啦！", "《" + name + "》的字幕已经可以看了");
        b.setOngoing(false).setAutoCancel(true)
                .setSmallIcon(android.R.drawable.stat_notify_sync);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_DONE_BASE + (page % 90), b.build());
    }

    private static String keyBvid(String k) {
        int i = k == null ? -1 : k.indexOf(':');
        return i < 0 ? "" : k.substring(0, i);
    }

    private static int keyPage(String k) {
        int i = k == null ? -1 : k.indexOf(':');
        try { return i < 0 ? 0 : Integer.parseInt(k.substring(i + 1)); } catch (Exception e) { return 0; }
    }
}
