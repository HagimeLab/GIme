package com.fan.shuatiku;

import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 内置 DeepSeek 通道的「停止」在三段等待里都必须生效：
 * 还在单线程池里排队、卡在限流窗口里、已经进入流式读取。
 *
 * <p>这三段以前各有漏洞：队列里的任务没登记句柄、节流睡眠不看取消位、
 * 建会话/重试前没有统一检查。这里用 BridgeReq + SendThrottle 的真实实现
 * 复现三段时序，不做只读源码的假断言。
 */
public class DeepSeekBridgeStopTest {

    private static int pass = 0, fail = 0;

    private static void ok(String name, boolean cond) { ok(name, cond, ""); }

    private static void ok(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + (detail.isEmpty() ? "" : " → " + detail));
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== DeepSeekBridge 停止链路（排队 / 限流 / 流式）===");
        queueStop();
        throttleStop();
        streamStop();
        System.out.println("--- " + pass + " passed, " + fail + " failed ---");
        if (fail > 0) System.exit(1);
    }

    /** 排队中停止：请求已入队但还没轮到，取消后出队必须一步都不跑。 */
    private static void queueStop() throws Exception {
        ExecutorService one = Executors.newSingleThreadExecutor();
        CountDownLatch blockerRunning = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        Future<?> blocker = one.submit(new Runnable() {
            @Override public void run() {
                blockerRunning.countDown();
                try { releaseBlocker.await(); } catch (InterruptedException ignored) { }
            }
        });
        ok("前一轮已占住单线程池", blockerRunning.await(2, TimeUnit.SECONDS));

        final BridgeReq queued = new BridgeReq();
        final AtomicBoolean bodyRan = new AtomicBoolean(false);
        final AtomicBoolean sawCancel = new AtomicBoolean(false);
        Future<?> second = one.submit(new Runnable() {
            @Override public void run() {
                try {
                    queued.check();          /* ask 出队后的第一道检查 */
                    bodyRan.set(true);       /* 这里代表 openWeb / createSession */
                } catch (BridgeReq.Cancelled e) {
                    sawCancel.set(true);
                }
            }
        });
        Thread.sleep(120);                    /* 确保第二件事真的还在队列里 */
        queued.cancel();                      /* 用户此时点停止 */
        releaseBlocker.countDown();
        second.get(3, TimeUnit.SECONDS);
        blocker.get(3, TimeUnit.SECONDS);
        one.shutdownNow();

        ok("排队中停止后业务体不执行", !bodyRan.get());
        ok("排队中停止被识别为取消", sawCancel.get());
        ok("取消位可重复读", queued.isCancelled() && queued.isCancelled());
    }

    /** 限流中停止：节流睡眠最多 100ms 就要看到取消位，不能睡满整段间隔。 */
    private static void throttleStop() throws Exception {
        SendThrottle throttle = new SendThrottle(1200, 0, 12, new Random(7), null);
        throttle.restore(System.currentTimeMillis(), "");
        final AtomicBoolean aborted = new AtomicBoolean(false);
        Thread canceller = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(80); } catch (InterruptedException ignored) { }
                aborted.set(true);
            }
        });
        long t0 = System.currentTimeMillis();
        canceller.start();
        boolean got = throttle.acquire(null, aborted::get);
        long elapsed = System.currentTimeMillis() - t0;
        canceller.join(1000);
        ok("限流等待可被取消", !got, "got=" + got);
        ok("取消不用等到 1.2s 间隔结束", elapsed < 700, elapsed + "ms");
        ok("取消不白占一次发送额度", throttle.windowCsv().isEmpty(), throttle.windowCsv());
        ok("取消没有推进 last", throttle.lastAt() <= t0 + 20, throttle.lastAt() + " vs " + t0);
    }

    /** 流式中停止：取消要立刻掐底层连接，读循环下一步就退出。 */
    private static void streamStop() throws Exception {
        BridgeReq req = new BridgeReq();
        final AtomicInteger aborts = new AtomicInteger(0);
        req.attach(new Runnable() {
            @Override public void run() { aborts.incrementAndGet(); }
        });
        final AtomicBoolean loopDone = new AtomicBoolean(false);
        Thread stream = new Thread(new Runnable() {
            @Override public void run() {
                while (!req.isCancelled()) {
                    try { Thread.sleep(20); } catch (InterruptedException ignored) { }
                }
                loopDone.set(true);
            }
        });
        stream.start();
        Thread.sleep(100);
        req.cancel();
        stream.join(1500);

        ok("流式中停止会掐底层连接", aborts.get() == 1, "aborts=" + aborts.get());
        ok("流式循环随即退出", loopDone.get());
        ok("流式停止后 check 抛取消", throwsCancelled(req));

        /* 取消落在 openWeb 与 attach 之间：attach 必须补一刀，否则就漏了。 */
        BridgeReq early = new BridgeReq();
        early.cancel();
        final AtomicInteger lateAbort = new AtomicInteger(0);
        early.attach(new Runnable() {
            @Override public void run() { lateAbort.incrementAndGet(); }
        });
        ok("先取消后 attach 也会补掐连接", lateAbort.get() == 1, "aborts=" + lateAbort.get());
    }

    private static boolean throwsCancelled(BridgeReq r) {
        try { r.check(); return false; } catch (BridgeReq.Cancelled e) { return true; }
    }
}
