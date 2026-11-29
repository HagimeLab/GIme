package com.fan.shuatiku;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * 识别期自动停渲染（两档）：
 *
 * <p>第一档（卫生档）：熄屏 / App 退后台时挂起 WebView 与全局 JS 定时器，
 * 把 Chromium 沙盒里熄屏后仍在跑的 timer 停掉；亮屏回前台恢复。
 * 识别本体在 {@link SubsJobService} 的前台服务里，不受影响。
 *
 * <p>第二档（伪熄屏档）：亮屏但连续 {@link #IDLE_MS} 无触摸、且字幕任务在跑时，
 * 盖一层纯黑原生页（集名 + 百分比 + 进度条，1Hz 刷新），WebView onPause +
 * pauseTimers，亮度压到最低。任何触摸立即撤页恢复——第一下触摸只唤醒、
 * 不透传，避免误触底下的页面。任务跑完自动撤页。
 *
 * <p>依据：EXPERIMENTS_FULL 23.7 亮屏 rtf 0.298 vs 熄屏 0.168（1.77×），
 * 差异来自 WebView 沙盒 / RenderThread / mali，不是 cpuset。
 *
 * <p>线程约定：除 {@link SubsJobService} 的静态快照（volatile 只读）外，
 * 本类全部状态只在主线程读写。
 */
final class RenderGuard {

    private static final String TAG = "GIME_RENDER";
    /** 无触摸多久后进入伪熄屏。2 分钟：比系统熄屏超时长的场景才轮得到它。 */
    private static final long IDLE_MS = 120_000;
    /** 伪熄屏时的窗口亮度（0..1）。不用 0：个别 ROM 全黑会被当成熄屏杀前台。 */
    private static final float DIM_BRIGHTNESS = 0.02f;

    /* ---- 进程级前台计数：pauseTimers 是全局的，登录页等其它 Activity
       的 WebView 不能被 MainActivity 一家误伤，只有整个 App 都没人前台才停。 ---- */
    private static int sStarted = 0;
    private static boolean sLifecycleHooked = false;

    private static void hookLifecycle(Application app) {
        if (sLifecycleHooked) return;
        sLifecycleHooked = true;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityStarted(Activity a) { sStarted++; }
            @Override public void onActivityStopped(Activity a) { sStarted = Math.max(0, sStarted - 1); }
            @Override public void onActivityCreated(Activity a, Bundle b) { }
            @Override public void onActivityResumed(Activity a) { }
            @Override public void onActivityPaused(Activity a) { }
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) { }
            @Override public void onActivityDestroyed(Activity a) { }
        });
    }

    private final MainActivity act;
    private final WebView web;
    private final Handler h = new Handler(Looper.getMainLooper());

    private boolean screenOn = true;
    private boolean resumed = false;      /* MainActivity 是否 resumed */
    private boolean started = false;      /* MainActivity 是否 started */
    private boolean webPaused = false;
    private boolean timersPaused = false;

    private long lastTouch = SystemClock.elapsedRealtime();
    private boolean overlayShown = false;
    /** 唤醒手势整段吞掉：DOWN 撤页后，同一次手势的 MOVE/UP 也不给页面。 */
    private boolean swallowGesture = false;
    private float savedBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;

    private FrameLayout overlay;
    private TextView ovHead, ovPct;
    private ProgressBar ovBar;

    RenderGuard(MainActivity act, WebView web) {
        this.act = act;
        this.web = web;
    }

    /* ==================== 生命周期钩子 ==================== */

    void attach() {
        hookLifecycle(act.getApplication());
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        act.registerReceiver(screenReceiver, f);
        /* 注册时屏幕可能已经是灭的（Activity 在锁屏上重建）：以 PowerManager 为准 */
        android.os.PowerManager pm = (android.os.PowerManager) act.getSystemService(Context.POWER_SERVICE);
        screenOn = pm == null || pm.isInteractive();
        h.removeCallbacks(tick);
        h.postDelayed(tick, 1000);
        log("attach screenOn=" + screenOn);
    }

    void detach() {
        h.removeCallbacks(tick);
        try { act.unregisterReceiver(screenReceiver); } catch (Throwable ignored) { }
        dismissOverlay("detach");
        /* Activity 销毁后 WebView 跟着走，这里只把全局定时器恢复，别留给下一个页面 */
        resumeTimersIfNeeded();
        log("detach");
    }

    void onActivityStart() { started = true; applyWebPause(); }
    void onActivityStop() { started = false; dismissOverlay("stop"); applyWebPause(); }
    void onActivityResume() { resumed = true; lastTouch = SystemClock.elapsedRealtime(); applyWebPause(); }
    void onActivityPause() { resumed = false; dismissOverlay("pause"); applyWebPause(); }

    /** @return true 表示事件已被极速页消费（唤醒手势），不再下发。 */
    boolean onTouch(MotionEvent ev) {
        int a = ev.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            lastTouch = SystemClock.elapsedRealtime();
            if (overlayShown) {
                swallowGesture = true;
                dismissOverlay("touch");
                return true;
            }
        }
        if (overlayShown) return true;
        if (swallowGesture) {
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) swallowGesture = false;
            return true;
        }
        return false;
    }

    void onKey(KeyEvent ev) {
        if (ev.getAction() == KeyEvent.ACTION_DOWN) lastTouch = SystemClock.elapsedRealtime();
    }

    /* ==================== 屏幕开关 ==================== */

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                screenOn = false;
                log("screen off");
            } else if (Intent.ACTION_SCREEN_ON.equals(i.getAction())) {
                screenOn = true;
                lastTouch = SystemClock.elapsedRealtime();
                log("screen on");
            }
            applyWebPause();
        }
    };

    /* ==================== 暂停策略 ==================== */

    /**
     * web.onPause：本 Activity 不可见 / 熄屏 / 极速页盖住时停绘制。
     * pauseTimers：全局，只有熄屏或整个 App 无前台 Activity 才停。
     */
    private void applyWebPause() {
        boolean wantWebPause = !screenOn || !started || overlayShown;
        if (wantWebPause != webPaused) {
            webPaused = wantWebPause;
            try {
                if (webPaused) web.onPause(); else web.onResume();
            } catch (Throwable ignored) { }
            log("web " + (webPaused ? "pause" : "resume")
                    + " screenOn=" + screenOn + " started=" + started + " overlay=" + overlayShown);
        }
        /* 伪熄屏时 MainActivity 必然是唯一前台 Activity（showOverlay 的前提），
           此时停全局 timer 不会伤到别的 WebView */
        boolean wantTimersPause = !screenOn || sStarted == 0 || overlayShown;
        if (wantTimersPause != timersPaused) {
            timersPaused = wantTimersPause;
            try {
                if (timersPaused) web.pauseTimers(); else web.resumeTimers();
            } catch (Throwable ignored) { }
            log("timers " + (timersPaused ? "pause" : "resume") + " startedActivities=" + sStarted);
        }
    }

    private void resumeTimersIfNeeded() {
        if (timersPaused && screenOn && sStarted > 0) {
            timersPaused = false;
            try { web.resumeTimers(); } catch (Throwable ignored) { }
        }
    }

    /* ==================== 伪熄屏 ==================== */

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try {
                if (overlayShown) {
                    if (!SubsJobService.sBusy) {
                        dismissOverlay("job done");
                    } else {
                        refreshOverlay();
                    }
                } else if (resumed && screenOn && SubsJobService.sBusy
                        && SystemClock.elapsedRealtime() - lastTouch >= IDLE_MS) {
                    showOverlay();
                }
            } catch (Throwable t) {
                log("tick error " + t);
            } finally {
                h.postDelayed(this, 1000);
            }
        }
    };

    private void showOverlay() {
        if (overlayShown) return;
        overlayShown = true;

        /* 亮度：页面可能自己调过（MainActivity 2550 行），存原值精确还原 */
        WindowManager.LayoutParams lp = act.getWindow().getAttributes();
        savedBrightness = lp.screenBrightness;
        lp.screenBrightness = DIM_BRIGHTNESS;
        act.getWindow().setAttributes(lp);

        overlay = buildOverlay();
        act.addContentView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        refreshOverlay();
        applyWebPause();
        log("overlay show idleMs=" + (SystemClock.elapsedRealtime() - lastTouch));
    }

    private void dismissOverlay(String why) {
        if (!overlayShown) return;
        overlayShown = false;
        swallowGesture = false;
        if (overlay != null) {
            ViewGroup root = (ViewGroup) act.findViewById(android.R.id.content);
            if (root != null) root.removeView(overlay);
            overlay = null;
        }
        WindowManager.LayoutParams lp = act.getWindow().getAttributes();
        lp.screenBrightness = savedBrightness;
        act.getWindow().setAttributes(lp);
        lastTouch = SystemClock.elapsedRealtime();
        applyWebPause();
        log("overlay dismiss why=" + why);
    }

    private void refreshOverlay() {
        if (overlay == null) return;
        String head = SubsJobService.sUiHead;
        double pct = SubsJobService.sUiPct;
        ovHead.setText(head == null || head.isEmpty() ? "字幕君正在后台生成" : head);
        if (pct >= 0) {
            ovPct.setText(String.format(java.util.Locale.US, "%.1f%%", pct));
            ovBar.setIndeterminate(false);
            ovBar.setProgress((int) Math.round(pct * 10));
        } else {
            ovPct.setText("…");
            ovBar.setIndeterminate(true);
        }
    }

    /** 纯黑、无动画：这一页存在的意义就是让 RenderThread/mali 归零。 */
    private FrameLayout buildOverlay() {
        FrameLayout fl = new FrameLayout(act);
        fl.setBackgroundColor(Color.BLACK);
        fl.setClickable(true);   /* 兜底吃掉点击，正常路径在 dispatchTouchEvent 已拦 */

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(28);
        box.setPadding(pad, pad, pad, pad);

        TextView tag = new TextView(act);
        tag.setText("极速识别中");
        tag.setTextColor(0xFF6C8CFF);
        tag.setTextSize(13);
        tag.setLetterSpacing(0.2f);
        tag.setGravity(Gravity.CENTER);
        box.addView(tag, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ovPct = new TextView(act);
        ovPct.setTextColor(0xFFF2F2F2);
        ovPct.setTextSize(44);
        ovPct.setTypeface(android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL));
        LinearLayout.LayoutParams pctLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pctLp.topMargin = dp(18);
        box.addView(ovPct, pctLp);

        ovBar = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        ovBar.setMax(1000);
        ovBar.setProgressDrawable(act.getDrawable(android.R.drawable.progress_horizontal));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(220), dp(3));
        barLp.topMargin = dp(18);
        box.addView(ovBar, barLp);

        ovHead = new TextView(act);
        ovHead.setTextColor(0xFF9A9A9A);
        ovHead.setTextSize(13);
        ovHead.setGravity(Gravity.CENTER);
        ovHead.setMaxLines(2);
        ovHead.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams headLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headLp.topMargin = dp(16);
        box.addView(ovHead, headLp);

        TextView hint = new TextView(act);
        hint.setText("轻触屏幕返回 · 识别在后台全速运行");
        hint.setTextColor(0xFF5A5A5A);
        hint.setTextSize(12);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(34);
        box.addView(hint, hintLp);

        FrameLayout.LayoutParams boxLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        boxLp.gravity = Gravity.CENTER;
        fl.addView(box, boxLp);
        return fl;
    }

    private int dp(int v) {
        return Math.round(act.getResources().getDisplayMetrics().density * v);
    }

    private static void log(String s) {
        android.util.Log.i(TAG, s);
    }
}
