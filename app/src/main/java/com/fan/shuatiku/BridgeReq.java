package com.fan.shuatiku;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一次页面 chatApi 请求的取消状态。
 *
 * <p>以前取消句柄要等任务真正出队、拿到 DeepSeekWeb 才登记；用户在排队或节流
 * 等待时点「停止」，按 id 根本找不到句柄，于是界面已经收手，后台随后仍然建会话、
 * 发请求。现在 ask() 一进队列就先建这个对象并登记，取消只改这里的原子位：
 * 出队、建会话、正式生成、重试退避的每一步都先检查，谁先看到谁停手。
 *
 * <p>另外它同时挂住「怎么掐断底层 socket」：{@link #attach} 时如果已经取消，
 * 立刻把取消转给 web，补上「取消落在 openWeb 与 attach 之间」的窗口。
 */
final class BridgeReq {

    /** 用异常把「用户停止」与网络错误分开，调用方据此不回抛失败。 */
    static final class Cancelled extends Exception {
        Cancelled() { super("已停止"); }
    }

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile Runnable abort;

    /** 用户点了停止。可重复调用；先到的那次生效。 */
    void cancel() {
        if (!cancelled.compareAndSet(false, true)) return;
        Runnable a = abort;
        if (a != null) {
            try { a.run(); } catch (Throwable ignored) { }
        }
    }

    boolean isCancelled() { return cancelled.get(); }

    /** 挂上底层取消动作。挂之前已经取消的，立刻补一次，避免漏掉这个窗口。 */
    void attach(Runnable a) {
        abort = a;
        if (cancelled.get() && a != null) {
            try { a.run(); } catch (Throwable ignored) { }
        }
    }

    /** 在每个会发请求/建会话的关口调用。 */
    void check() throws Cancelled {
        if (cancelled.get()) throw new Cancelled();
    }

    /**
     * 可取消的退避睡眠。
     *
     * <p>整段 Thread.sleep 期间用户点停止也得等睡完，最长 2 秒；切片后
     * 最多 100ms 就能退出，而且不会把线程中断标志当成网络错误。
     */
    void sleep(long ms) throws Cancelled {
        long end = System.currentTimeMillis() + Math.max(0, ms);
        while (true) {
            check();
            long left = end - System.currentTimeMillis();
            if (left <= 0) return;
            try {
                Thread.sleep(Math.min(left, 100L));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new Cancelled();
            }
        }
    }
}
