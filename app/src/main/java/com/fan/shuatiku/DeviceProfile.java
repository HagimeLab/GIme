package com.fan.shuatiku;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/**
 * 按设备配置选离线识别的并行档位：核数少/内存小就少开线程、缩小 joiner 批。
 *
 * high 档线程数改为「在线核数 / 2，上限 6、下限 3」（2026-11-22 实测）：
 * - M600 Pro（12 逻辑核，6×A55 cap=544 + 6×A75 cap=1024）：6T 比 4T 墙钟更快，
 *   CPU 时间 40.96→49.29 CPU-秒（+20%），电池温度 10 连跑 <1℃，6 为最优档。
 * - 8 核机（4×A78 + 4×A55）按本规则落 4，只吃大核，避免把 GEMM 喂给弱 A55。
 * 温度降档：电池 ≥38℃ 压到 4 线程，≥42℃ 压到 3，避免继续加热。
 */
final class DeviceProfile {

    final int cores;
    final long ramMb;
    final int threads;
    final int batch;
    final boolean spin;
    final String tier;

    private static volatile DeviceProfile cached;

    private DeviceProfile(int cores, long ramMb, int threads, int batch, boolean spin, String tier) {
        this.cores = cores;
        this.ramMb = ramMb;
        this.threads = threads;
        this.batch = batch;
        this.spin = spin;
        this.tier = tier;
    }

    static DeviceProfile of(Context c) {
        DeviceProfile p = cached;
        if (p != null) return p;
        synchronized (DeviceProfile.class) {
            if (cached == null) cached = detect(c);
            return cached;
        }
    }

    private static DeviceProfile detect(Context c) {
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        long ramMb = 4096;
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                if (mi.totalMem > 0) ramMb = mi.totalMem / 1048576L;
            }
        } catch (Throwable ignored) { }

        String tier;
        int threads, batch;
        boolean spin;
        if (cores <= 4 || ramMb < 3000) {
            tier = "low";
            threads = Math.min(2, cores);
            batch = 4;
            spin = false;
        } else if (cores <= 6 || ramMb < 6000) {
            tier = "mid";
            threads = 3;
            batch = 6;
            spin = true;
        } else {
            /* 核数一半、上限 4：CLI 独占时 6 线程略优，但 APP 内识别与解码/WebView/渲染
               同挤 top-app 的 cpu0-7，6 线程实测 0.45-0.55、4 线程 0.36（同进程 A/B）→ 取 4。 */
            tier = "high";
            threads = Math.max(3, Math.min(4, cores / 2));
            batch = 8;
            spin = true;
        }

        String forced = BuildConfig.DEBUG ? forcedTier(c) : "";
        if ("low".equals(forced) || "mid".equals(forced) || "high".equals(forced)) {
            tier = forced;
            if ("low".equals(tier)) { threads = Math.min(2, cores); batch = 4; spin = false; }
            else if ("mid".equals(tier)) { threads = Math.min(3, cores); batch = 6; spin = true; }
            else { threads = Math.max(3, Math.min(4, cores / 2)); batch = 8; spin = true; }
        }
        threads = applyTemp(threads, batteryTempC(c));
        if (BuildConfig.DEBUG) {
            android.util.Log.i("GIME_ASR", "profile tier=" + tier + " cores=" + cores
                    + " ram=" + ramMb + "MB threads=" + threads + " batch=" + batch
                    + " spin=" + spin + (forced.isEmpty() ? "" : " (forced)"));
        }
        return new DeviceProfile(cores, ramMb, threads, batch, spin, tier);
    }

    /** 电池温度（℃）；读不到返回 0（不降档）。EXTRA_TEMPERATURE 单位 0.1℃。 */
    private static float batteryTempC(Context c) {
        try {
            Intent it = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (it == null) return 0f;
            int t10 = it.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            if (t10 == Integer.MIN_VALUE || t10 < -300 || t10 > 1000) return 0f;
            return t10 / 10f;
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    /** 热了就把线程压下来：≥38℃ → 4，≥42℃ → 3。 */
    private static int applyTemp(int threads, float tempC) {
        if (tempC >= 42f) return Math.min(3, threads);
        if (tempC >= 38f) return Math.min(4, threads);
        return threads;
    }

    /** 仅 debug：files/asr/.profile 写 low|mid|high，用来在同一台机上验档位。 */
    private static String forcedTier(Context c) {
        File f = new File(new File(c.getFilesDir(), "asr"), ".profile");
        if (!f.isFile()) return "";
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader(f));
            String s = br.readLine();
            return s == null ? "" : s.trim().toLowerCase();
        } catch (Throwable ignored) {
            return "";
        } finally {
            try { if (br != null) br.close(); } catch (Throwable ignored) { }
        }
    }
}