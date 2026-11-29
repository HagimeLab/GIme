package com.fan.shuatiku;

import java.util.ArrayDeque;
import java.util.Random;
import java.util.function.BooleanSupplier;

/**
 * 出站节流：串行化 + 抖动间隔 + 每分钟上限。
 *
 * <p>封号的直接诱因就是「短时间内连续打上游」。真人在网页上打字有间隔，而且
 * <b>间隔不等长</b>——固定 1.2 秒一次的节奏本身就是机器特征。所以这里两发之间取
 * {@code minGap}+随机 {@code 0~jitterMs}，任意 60 秒窗口内不超过
 * {@code maxPerMinute} 发。
 *
 * <p>等待期间必须能被「停止」打断：用户在限流提示里点停止后，不能等睡完再继续
 * 建会话。{@link #acquire} 每 100ms 看一眼取消位，取消就返回 false，且不占额度。
 *
 * <p>窗口与「上次发送时刻」由调用方落盘，杀 App 重开仍守同一份额度。
 */
final class SendThrottle {

    interface Wait { void waiting(long ms); }

    private final ArrayDeque<Long> window = new ArrayDeque<Long>();
    private final Random rnd;
    private final Runnable onChange;
    private final long minGap;
    private final long jitterMs;
    private final int maxPerMinute;
    private long last = 0;
    /** 下一次要等多久：每次成功发送后重新掷一次，别让间隔成为常量。 */
    private long nextGap;

    SendThrottle(long minGap, long jitterMs, int maxPerMinute, Random rnd, Runnable onChange) {
        this.minGap = Math.max(0, minGap);
        this.jitterMs = Math.max(0, jitterMs);
        this.maxPerMinute = Math.max(1, maxPerMinute);
        this.rnd = rnd == null ? new Random() : rnd;
        this.onChange = onChange;
        this.nextGap = this.minGap;
    }

    /**
     * 取一个发送许可；不够就等够，等待中可取消。
     *
     * @param waitHint 第一次需要等待时回调，把「要等多久」告诉页面
     * @param aborted  取消位；返回 true 立即放弃，且不消耗额度
     * @return true 表示已拿到许可；false 表示等待期间被取消
     */
    synchronized boolean acquire(Wait waitHint, BooleanSupplier aborted) throws InterruptedException {
        boolean hinted = false;
        while (true) {
            if (aborted != null && aborted.getAsBoolean()) return false;
            long now = System.currentTimeMillis();
            trim(now);
            long wait = 0;
            if (last > 0 && now - last < nextGap) wait = nextGap - (now - last);
            if (window.size() >= maxPerMinute) {
                long oldest = window.peekFirst();
                long until = oldest + 60_000L - now;
                if (until > wait) wait = until;
            }
            if (wait <= 0) {
                window.addLast(now);
                last = now;
                nextGap = minGap + rnd.nextInt((int) jitterMs + 1);
                fire();
                return true;
            }
            if (!hinted && waitHint != null && wait >= 1000) {
                hinted = true;
                waitHint.waiting(wait);
            }
            Thread.sleep(Math.min(wait, 100L));
        }
    }

    private void trim(long now) {
        while (!window.isEmpty() && now - window.peekFirst() > 60_000L) window.pollFirst();
    }

    synchronized long lastAt() { return last; }

    /** 60 秒窗口的快照（逗号分隔的时间戳），调用方拿去落盘。 */
    synchronized String windowCsv() {
        StringBuilder b = new StringBuilder();
        for (Long t : window) {
            if (b.length() > 0) b.append(',');
            b.append(t);
        }
        return b.toString();
    }

    /** 重启后把窗口接上：跨重启也要守同一分钟额度。 */
    synchronized void restore(long lastAt, String csv) {
        last = Math.max(0, lastAt);
        window.clear();
        if (csv != null && !csv.isEmpty()) {
            for (String one : csv.split(",")) {
                try {
                    long t = Long.parseLong(one.trim());
                    if (t > 0) window.addLast(t);
                } catch (NumberFormatException ignored) { }
            }
        }
        trim(System.currentTimeMillis());
    }

    /** 状态变了就让调用方落一次盘（apply()，不挡问答线程）。 */
    private void fire() {
        if (onChange == null) return;
        try { onChange.run(); } catch (Exception ignored) { }
    }
}
