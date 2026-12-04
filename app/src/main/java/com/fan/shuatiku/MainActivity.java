package com.fan.shuatiku;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONArray;
import org.json.JSONObject;

import android.app.Activity;
import android.animation.ValueAnimator;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.PixelCopy;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebViewClient;

/**
 * WebView 外壳 + 导入通道。
 * 选文件、读文件、存题库文件都在这一层；把正文切成题目在页面 JS 里做。
 */
public class MainActivity extends Activity {

    private static final int PICK = 4711;
    /** 大肥鱼的附件：同一个选择器、同一条抽取路径，只是结果交给对话而不是直接入库。 */
    private static final int PICK_CHAT = 4712;
    /** 通知权限（Android 13+ 运行时申请）。 */
    private static final int REQ_NOTIFY = 4713;
    /** 大肥鱼的图片附件：相册多选，只回缩略图（图片内容不上行）。 */
    private static final int PICK_IMAGES = 4714;
    /** 绑定哔哩哔哩：网页登录页回来只告诉我们成功或取消。 */
    private static final int REQ_BILI = 4715;
    /** 绑定抖音：网页登录页回来只告诉我们成功或取消。 */
    private static final int REQ_DY = 4716;
    /** 本地视频导入：系统文件选择器多选视频，复制进私有视频库。 */
    private static final int REQ_LV_PICK = 4717;
    /** 上一次从相册选的图：上传拿 file id 时要回来读原图（页面只有缩略图）。 */
    private final java.util.ArrayList<Uri> pickedImageUris = new java.util.ArrayList<Uri>();
    /** 导入格式举例：assets 里那一份是唯一来源，页面看的和下载的都是它。 */
    private static final String SAMPLE_ASSET = "import-sample.md";
    private static final String SAMPLE_NAME = "GIme导入格式举例.md";
    private WebView web;
    /** 识别期自动停渲染：熄屏/后台挂起 WebView + 空闲伪熄屏（见 RenderGuard）。 */
    private RenderGuard renderGuard;
    /** 抖音收藏的页内 fetch 传输层（惰性创建，没看抖音的人不会多这一个 WebView）。 */
    private DouyinWorker dyWorker;
    /** 补账号信息（uid/昵称/头像）是否有一单在飞，避免 dyStatus 被连点刷屏时重复请求。 */
    private volatile boolean dyProfileAsking;
    private File bankDir;
    private Updater updater;
    /* 换肤扩散：盖在 WebView 上的旧界面位图（见 Bridge.themeWave） */
    private View waveView;
    private boolean waveRunning;
    private volatile boolean wavePendingRun;
    /** 抓帧轮次：连点时只有最后一轮允许落屏，旧的抓完直接丢 */
    private int waveGen;
    /** files 目录的静态引用：Bridge 里的静态缓存（抖音播放地址）写盘时要用。 */
    private static File filesRoot;

    /** 一条待处理文件：直接导入 / 交给大肥鱼当附件 / 外部打开（由页面先问用户走哪条）/ 本地视频。 */
    private static final class PendingFile {
        static final int KIND_IMPORT = 0, KIND_CHAT = 1, KIND_ASK = 2, KIND_VIDEO = 3;
        final Uri uri;
        final int kind;
        PendingFile(Uri uri, int kind) { this.uri = uri; this.kind = kind; }
    }

    /** 页面报告 ready 之前收到的文件请求排队等它，ready 后按序消费，每条只消费一次。 */
    private final ArrayDeque<PendingFile> pendingImports = new ArrayDeque<PendingFile>();
    private volatile boolean pageReady;
    private boolean importing;
    /* 最后一次量到的系统栏高度（物理像素）。页面重载时 document 连同 window.__insets
       一起没掉，而 Activity 不会重新走一遍 onApplyWindowInsets——不在 pageReady 时
       补灌一次，整页安全区就归零：底部 tab 被导航栏盖住，整屏层的头部压进状态栏。 */
    private int insetTopPx, insetBottomPx;
    /** 用户刚去系统里改过通知权限，回来时通知页面刷新一次状态。 */
    private boolean remindCheckPending;

    private static final String PREFS = "ui";
    private static final String PREF_LIGHT = "light";
    private static final String PREFS_MCP = "mcp";
    /* WebView 从 file:///android_asset 改为 https://appassets.androidplatform.net 提供服务：
       只有安全源下 AudioWorklet 才能 addModule（file:// 下必报 The user aborted a request）。
       资产由 AssetClient 拦截这个虚拟域后从 assets/ 直读，不联网、不依赖 androidx.webkit。 */
    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String ASSET_BASE = "https://appassets.androidplatform.net/assets/";
    private static final String PREF_LS_MIGRATED = "ls_migrated";
    private static final String PREF_MCP_TOKEN = "token";

    private volatile McpServer mcp;
    private volatile String mcpError = "";
    private long mcpSeq;
    private final java.util.concurrent.ConcurrentHashMap<String, McpWait> mcpWait =
            new java.util.concurrent.ConcurrentHashMap<String, McpWait>();
    /* MCP 操作账本（全部受 mcpOpLock 保护）：
       - mcpOps：操作键 → 正在跑的那一个 wait（同一操作重入挂同一个 wait，不重复执行）；
       - mcpOpOf：请求 id → 操作键（回包晚到时仍能把结果落缓存）；
       - mcpDone：操作键 → 已经完成的结果（客户端超时重试可直接拿，不再写第二遍）。 */
    private final Object mcpOpLock = new Object();
    private final java.util.Map<String, String> mcpOpOf = new java.util.HashMap<String, String>();
    private final java.util.Map<String, McpWait> mcpOps = new java.util.HashMap<String, McpWait>();
    private final java.util.Map<String, Boolean> mcpOpFlag = new java.util.HashMap<String, Boolean>();
    private final java.util.LinkedHashMap<String, String[]> mcpDone =
            new java.util.LinkedHashMap<String, String[]>();
    private static final int MCP_DONE_MAX = 24;
    private static final long MCP_DONE_TTL_MS = 10 * 60 * 1000L;
    /** 会落盘 / 发通知的 MCP 工具：只有它们的重试需要幂等缓存（读操作不缓存，免得看旧数据）。 */
    private static final java.util.Set<String> MCP_MUTATING = new java.util.HashSet<String>(
            java.util.Arrays.asList(com.fan.shuatiku.agent.AgentLoop.MUTATING_TOOLS));

    /** 大肥鱼的后端：走 App 内置的 DeepSeek 反代，不需要 API Key。 */
    private DeepSeekBridge dsBridge;

    /** 流式增量的合并出口；一次性回调不走它，仍然直接 js()。 */
    private ChatEmitter chatEmit;

    /**
     * 外部 API 正在跑的请求：页面 id → 中止器。
     *
     * <p>用户点「停止」时必须真断 socket。只停事件分发的话，界面显示已停止，
     * 后台 thread 仍在读流、照花流量与模型额度，迟到的 onChatApi 还可能把
     * 半截回答补进会话。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, OpenAiStream.Cancel> chatCancels =
            new java.util.concurrent.ConcurrentHashMap<String, OpenAiStream.Cancel>();

    /** 方案库。提醒、MCP 计划工具、页面方案页读的都是这一份。 */
    private com.fan.shuatiku.agent.PlanStore planStore;

    /** 记忆库：长期画像 + 会话摘要。 */
    private com.fan.shuatiku.agent.MemoryStore memoryStore;

    private static final class McpWait {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        volatile String response;
        /** 真正把请求交给页面的那个 id；别名请求共用这个 wait，但不重复下发。 */
        String ownerId = "";
        /** 操作键（方法 + 工具名 + 规范化参数）；写操作的幂等缓存按它索引。 */
        String opKey = "";
        /** 只有会落盘的工具才缓存结果。 */
        boolean cacheable;
        /** 创建时刻：超时后账本项先留 5 分钟等迟到回包/撤回信号，之后清掉免得攒爆。 */
        long created = System.currentTimeMillis();
    }

    /**
     * 关掉整棵子树的触摸反馈。setHapticFeedbackEnabled 不是继承属性，
     * 而 Chrome 的内部视图是延迟挂上来的，所以 onCreate 里还要再 post 一次。
     */
    private static void killTouchHaptics(View v) {
        v.setHapticFeedbackEnabled(false);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) killTouchHaptics(g.getChildAt(i));
        }
    }

    /**
     * 关掉整棵子树的原生焦点环。触屏点一下 WebView 就会拿到焦点，框架随即贴着它的
     * 边界画一圈琥珀色 defaultFocusHighlight（API 26 起默认开启）。页面侧 style.css
     * 只管得住 HTML 元素的 outline，这一层是原生 View 画的，必须在这里关。
     * 和触摸反馈一样，Chrome 的内部视图是延迟挂上来的，onCreate 之后还要再 post 一次。
     */
    private static void killFocusHighlight(View v) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) v.setDefaultFocusHighlightEnabled(false);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) killFocusHighlight(g.getChildAt(i));
        }
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LIVE = new java.lang.ref.WeakReference<>(this);
        filesRoot = getFilesDir();
        /* 整页固定竖屏：全屏视频的横屏由页面把播放器层旋转实现，Activity 不再跟着转 */
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        CronetNet.install(this);
        DeepSeekWeb.setDevice(android.os.Build.MODEL, android.os.Build.VERSION.RELEASE);
        bankDir = new File(getFilesDir(), "banks");
        if (!bankDir.isDirectory()) bankDir.mkdirs();
        BankStore.cleanup(bankDir);      // 清掉上次被打断留下的 .tmp/.bak

        /* 方案库跟题库一样是纯文件，桌面单测能直接跑。放在 onCreate 最前面：
           提醒广播可能在 Activity 还没起来时就到（闹钟唤醒），那时也要读得到。 */
        File planDir = new File(getFilesDir(), "plans");
        if (!planDir.isDirectory()) planDir.mkdirs();
        planStore = new com.fan.shuatiku.agent.PlanStore(planDir);
        File memDir = new File(getFilesDir(), "memory");
        if (!memDir.isDirectory()) memDir.mkdirs();
        memoryStore = new com.fan.shuatiku.agent.MemoryStore(memDir);
        /* T6/A-5：历史明文凭据在启动时就地升级成 AES-GCM 密文，不再等下一次登录。 */
        SecurePrefs.migrate(getSharedPreferences("ds", MODE_PRIVATE),
                new String[]{"token", "mobile", "cookie", "device_id"});
        /* MCP 口令同样是凭据：历史明文一次性升级成密文。 */
        SecurePrefs.migrate(getSharedPreferences(PREFS_MCP, MODE_PRIVATE),
                new String[]{PREF_MCP_TOKEN});
        /* 哔哩哔哩整串 cookie 同样是凭据：历史明文一次性升级成密文。 */
        SecurePrefs.migrate(getSharedPreferences(BiliLoginActivity.PREFS, MODE_PRIVATE),
                new String[]{BiliLoginActivity.PREF_COOKIE,
                        BiliLoginActivity.PREF_UNAME, BiliLoginActivity.PREF_FACE});
        /* 回环流代理随时要 cookie；这个口子只读本机存的那一份，页面碰不到。 */
        BiliStream.setCookieSource(new BiliStream.CookieSource() {
            @Override public String cookie() { return biliCookie(); }
        });
        /* 抖音整串 cookie 同样是凭据：历史明文一次性升级成密文。 */
        SecurePrefs.migrate(getSharedPreferences(DouyinLoginActivity.PREFS, MODE_PRIVATE),
                new String[]{DouyinLoginActivity.PREF_COOKIE,
                        DouyinLoginActivity.PREF_NICK, DouyinLoginActivity.PREF_AVATAR});
        /* 抖音播放票的上游请求头按 host 带 cookie；这个口子只读本机存的那一份。 */
        BiliStream.setDyCookieSource(new BiliStream.CookieSource() {
            @Override public String cookie() { return dyCookie(); }
        });
        /* Agent trace 同时进 logcat（GImeAgent）与私有环形缓冲；导出入口在「我的」。 */
        com.fan.shuatiku.agent.RunTrace.setSink(new com.fan.shuatiku.agent.RunTrace.Sink() {
            @Override public void log(String line) {
                android.util.Log.i("GImeAgent", line);
            }
        });
        /* 每次启动重挂一遍闹钟：用户可能在系统设置里清过、或者被 ROM 省电策略杀了，
           这里补上比依赖「上次挂的那次还在」可靠。重复挂是幂等的。 */
        com.fan.shuatiku.agent.Reminder.arm(this);

        web = new WebView(this);
        // 只在 debug 构建里开调试口。Release 开着它等于把整个 WebView 连同
        // localStorage 里的题库交出去——用 adb 连上就能读写。
        if (BuildConfig.DEBUG) {
            try { WebView.setWebContentsDebuggingEnabled(true); } catch (Exception ignored) {}
        }
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        /* 允许程序化自动播放：上一集播完要自动接下一集，不能因为没有用户手势被策略拦下 */
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setDomStorageEnabled(true);
        s.setTextZoom(100);
        /* 首帧之前 WebView 自己会刷一层底色。写死浅色等于深色主题用户每次冷启动
           都先被闪一下浅纸底——启动页「不出现白屏」的要求在原生这一侧同样成立才算数。
           上一次运行用的是哪套主题，themeHint 会存下来，这里照它取。 */
        boolean lastLight = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_LIGHT, true);
        web.setBackgroundColor(lastLight ? 0xFFEDEEF1 : 0xFF17181B);
        /* 「设置」里翻开关时那一下震动不是 App 发的：页面侧 navigator.vibrate 一次都没被调用，
           它是框架替应用发的触摸反馈（dumpsys vibrator 里是 Usage=TOUCH / Virtual Key - Press）。
           只能逐个 View 关掉，见 killTouchHaptics。 */
        web.setHapticFeedbackEnabled(false);
        killTouchHaptics(web);
        web.post(new Runnable() {
            @Override public void run() { killTouchHaptics(web); }
        });
        /* 点哪都冒出来的那圈橙框是框架的焦点环：页面侧只关了 HTML 的 outline，
           WebView 自己拿到焦点时原生 View 还会再描一圈，见 killFocusHighlight。 */
        killFocusHighlight(web);
        web.post(new Runnable() {
            @Override public void run() { killFocusHighlight(web); }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        chatEmit = new ChatEmitter();
        /* 这台 ROM 的 WebView 在没挂 WebViewClient 时，页面内导航会退化成
           startActivity(file:///android_asset/index.html)，被 StrictMode 判成
           FileUriExposed 直接崩掉进程（10-19 用 CDP 触发一次 location.reload() 就复现）。
           页面里没有任何 <a href>，挂一个默认 client 只关这条崩溃路径，不改变现有行为。 */
        web.setWebViewClient(new AssetClient());
        updater = new Updater(new Updater.Sink() {
            @Override public void toJs(String script) { js(script); }
            @Override public Activity activity() { return MainActivity.this; }
        });
        /* 大肥鱼改走 App 内置通道：页面发请求 → 这里直连 DeepSeek 网页协议。
           用户只需要用官方手机号登录一次，不再需要 API Key 或外部反代服务。
           注意：内置通道的增量不经过 ChatEmitter。DeepSeekBridge 里的 Streamer
           已经按「40ms 或够 24 字」自己合并过了，而且 P0 明确不碰 DeepSeek*；
           在这里把它的脚本字符串再拆一次，等于用「解析 + 重新转义」换一点点
           调用次数，转义一错就会吃掉正文，不值得。 */
        dsBridge = new DeepSeekBridge(this, new DeepSeekBridge.Sink() {
            @Override public void toJs(String script) { js(script); }
        });
        /* 首次升级（file:// 旧数据还没搬过）先用 file:// 起一次，让页面把 localStorage
           经 Android.legacyStorage() 交出来并跳转到 https 源；搬完 markMigrated() 后
           后续冷启就直接用 https 源，AudioWorklet 才可用。 */
        boolean lsMigrated = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_LS_MIGRATED, false);
        web.loadUrl(lsMigrated ? ASSET_BASE + "index.html" : "file:///android_asset/index.html");
        setContentView(web);
        edgeToEdge();
        renderGuard = new RenderGuard(this, web);
        renderGuard.attach();

        /* 冷启动就带着文件时不能马上读：WebView 还没把 index.html 跑起来，
           evaluateJavascript 会落在 document 上，onImportText 根本不存在，文件就丢了。
           先入队，等页面 ready 再消费。 */
        enqueueImport(intentOf(getIntent()));
    }

    /**
     * 让 WebView 铺满整块屏幕：不这么做时导航栏是一块不透明的白条，
     * 页面底部会被它盖住一截（.tabs 正好落在那条带子上）。
     * 系统栏改成透明，实际高度再通过 onApplyWindowInsets 回灌给页面用。
     */
    private void edgeToEdge() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(0x00000000);
        window.setNavigationBarColor(0x00000000);
        View decor = window.getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        decor.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                sendInsets(insets);
                return insets;
            }
        });
        web.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                sendInsets(insets);
                return insets;
            }
        });
        decor.post(new Runnable() {
            @Override public void run() { decor.requestApplyInsets(); }
        });
    }

    private void sendInsets(WindowInsets insets) {
        if (insets == null || web == null) return;
        insetTopPx = insets.getSystemWindowInsetTop();
        insetBottomPx = insets.getSystemWindowInsetBottom();
        pushInsets();
    }

    /** 把量到的高度灌给页面；页面还没跑起来时 window.__insets 不存在，那一次就白丢，靠 pageReady 补。 */
    private void pushInsets() {
        final int top = insetTopPx, bottom = insetBottomPx;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                js("window.__insets&&window.__insets(" + top + "," + bottom + ")");
            }
        });
    }

    /** 浅色主题要把系统栏图标改成深色，否则透明状态栏压在浅灰底上看不清。 */
    private void applyBarAppearance(final boolean light) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                View decor = getWindow().getDecorView();
                int vis = decor.getSystemUiVisibility();
                int bits = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
                if (light) bits |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= 27) {
                    bits |= light ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0;
                }
                decor.setSystemUiVisibility(bits);
                web.setBackgroundColor(light ? 0xFFEDEEF1 : 0xFF17181B);
            }
        });
    }

    /**
     * 返回键先交给页面：弹层 > 全屏页 > 答题页，都没得收才退出 App。
     * 不能直接 super，否则弹层开着时一次返回就把整个应用退掉了。
     */
    @Override
    public void onBackPressed() {
        if (web == null) { finish(); return; }
        web.evaluateJavascript("window.onBack?window.onBack():null", new ValueCallback<String>() {
            @Override public void onReceiveValue(String value) {
                if ("true".equals(value)) return;
                finish();
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        takeIn(intent);
    }

    /** 微信里「用其他应用打开 → 刷题」会把文件以 VIEW/SEND 递过来。 */
    private void takeIn(final Intent intent) {
        Uri uri = intentOf(intent);
        if (uri == null) return;
        /* 视频（微信 / QQ 分享或「用其他应用打开」）直接进本地视频库，不走题库问询；
           MIME 是 octet-stream 时由 startImport 按扩展名兜底分流。 */
        String type = intent.getType();
        if (type != null && type.toLowerCase(java.util.Locale.ROOT).startsWith("video/")) {
            enqueueFile(uri, PendingFile.KIND_VIDEO);
        } else {
            enqueueImport(uri);
        }
        /* 同一条 intent 只处理一次：旋转屏幕会重新走到这里，重复读会把同一个题库导两遍 */
        intent.setAction(null);
        setIntent(intent);
    }

    /** 从 VIEW/SEND 的 intent 里取出文件 URI；不是这两类就返回 null。 */
    private static Uri intentOf(Intent intent) {
        if (intent == null) return null;
        String act = intent.getAction();
        if (!Intent.ACTION_VIEW.equals(act) && !Intent.ACTION_SEND.equals(act)) return null;
        Uri uri = intent.getData();
        if (uri == null) uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        return uri;
    }

    /* 微信/文件管理器「用其他应用打开」递进来的文件：先让页面问一句怎么导。 */
    private void enqueueImport(final Uri uri) { enqueueFile(uri, PendingFile.KIND_ASK); }

    private void enqueueFile(final Uri uri, final int kind) {
        /* 从桌面图标启动时没有文件，intentOf 会返回 null；ArrayDeque 拒绝 null，
           直接 add 会在 onCreate 里把 App 炸掉。 */
        if (uri == null) return;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                pendingImports.add(new PendingFile(uri, kind));
                pumpImports();
            }
        });
    }

    /** 页面 ready 且没有正在跑的文件读取时才取下一条。 */
    private void pumpImports() {
        if (!pageReady || importing || pendingImports.isEmpty()) return;
        final PendingFile next = pendingImports.poll();
        if (next == null) return;
        importing = true;
        startImport(next);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        /* 绑定哔哩哔哩只回一个结果：成功或取消。真正的登录判据在 BiliLoginActivity 里
           问过上游了（mid>0 才算数），这里不重复判断，也不信本地 cookie 变没变。 */
        if (req == REQ_BILI) {
            if (res == RESULT_OK) {
                js("window.onBiliLogin&&window.onBiliLogin(true," + quote("绑定成功") + ")");
            } else {
                js("window.onBiliLogin&&window.onBiliLogin(false," + quote("已取消") + ")");
            }
            return;
        }
        if (req == REQ_DY) {
            if (res == RESULT_OK) {
                /* 登录成功后让传输层带上会话态重载（cookie 已在 CookieManager 里）。 */
                if (dyWorker != null) dyWorker.reload();
                prewarmDyWorker();
                js("window.onDyLogin&&window.onDyLogin(true," + quote("绑定成功") + ")");
            } else {
                js("window.onDyLogin&&window.onDyLogin(false," + quote("已取消") + ")");
            }
            return;
        }
        if (req == PICK_IMAGES) {
            if (res == RESULT_OK && data != null) collectPickedImages(data);
            return;
        }
        if (req == REQ_LV_PICK) {
            if (res == RESULT_OK && data != null) {
                java.util.ArrayList<Uri> uris = new java.util.ArrayList<Uri>();
                android.content.ClipData clip = data.getClipData();
                if (clip != null) {
                    for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
                } else if (data.getData() != null) {
                    uris.add(data.getData());
                }
                /* 多选逐条排队：importing 标志串行化，大文件不会并发抢 IO。
                   不申请持久授权——复制进私有库后原 URI 就不再需要。 */
                for (Uri u : uris) enqueueFile(u, PendingFile.KIND_VIDEO);
            }
            return;
        }
        if ((req != PICK && req != PICK_CHAT) || res != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        /* 附件是读一次就交给对话的临时文件，不申请持久授权，免得把授权列表越堆越长。 */
        if (req == PICK) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
                // 有些提供器不给持久授权，本次读取仍然可用
            }
        }
        enqueueFile(uri, req == PICK_CHAT ? PendingFile.KIND_CHAT : PendingFile.KIND_IMPORT);
    }

    private void startImport(final PendingFile file) {
        final Uri uri = file.uri;
        final int kind = file.kind;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String name = displayName(uri);
                String mime = null;
                try { mime = getContentResolver().getType(uri); } catch (Exception ignored) { }
                /* 视频分流：自家选择器来的恒为视频；外部打开 / 库内导入按 MIME + 扩展名认。
                   大肥鱼附件（KIND_CHAT）不分流——视频当附件没有意义，仍走原文抽取报错。 */
                final boolean video = kind == PendingFile.KIND_VIDEO
                        || (kind != PendingFile.KIND_CHAT && LocalVideoStore.looksVideo(name, mime));
                try {
                    if (video) {
                        js("window.toast&&window.toast(\"正在导入视频…\")");
                        JSONObject meta = LocalVideoStore.importVideo(MainActivity.this, uri, name);
                        js("window.onLvImported&&window.onLvImported(" + quote(meta.toString()) + ")");
                        return;   /* finally 里复位 importing 并续跑队列 */
                    }
                    /* 只有库内导入有进度卡（读文件/抽文字/存盘）。附件与外部打开都只提示一下，
                       因为这时面板还没打开，硬调 importStage 会去改看不见的元素。 */
                    if (kind == PendingFile.KIND_IMPORT) {
                        js("window.importStage&&window.importStage(\"read\",0)");
                    } else if (kind == PendingFile.KIND_CHAT) {
                        js("window.toast&&window.toast(\"正在读取附件…\")");
                    } else {
                        js("window.toast&&window.toast(\"正在读取文件…\")");
                    }
                    InputStream in;
                    try {
                        in = getContentResolver().openInputStream(uri);
                    } catch (SecurityException se) {
                        /* 文件提供方把权限收回去了（常见于微信/网盘的临时授权过期）。
                           原来会把 "com.fan.shuatiku has no access to content://..." 直接甩给用户，
                           那是给开发者看的，不是给人看的。 */
                        throw new Exception("没有读取这个文件的权限，请重新选择一次该文件");
                    }
                    if (in == null) throw new Exception("打不开这个文件");
                    /* 能拿到文件大小的话，读文件这一段的进度就是真的读了多少字节；
                       拿不到（少数内容提供方不给 SIZE）就只报阶段，不报假百分比。 */
                    final long size = fileSize(uri);
                    final ImportProgress cb = kind == PendingFile.KIND_IMPORT ? new ImportProgress() : null;
                    String text;
                    try {
                        if (kind == PendingFile.KIND_IMPORT) js("window.importStage&&window.importStage(\"extract\",0)");
                        text = TextExtract.extract(MainActivity.this, in, name, cb, size);
                    } finally {
                        in.close();
                    }
                    if (text.trim().isEmpty()) throw new Exception("没读到文字内容");
                    if (kind == PendingFile.KIND_CHAT) {
                        js("window.onChatFile&&window.onChatFile(" + quote(name) + "," + quote(text) + ")");
                    } else if (kind == PendingFile.KIND_ASK) {
                        js("window.onExternalFile&&window.onExternalFile(" + quote(name) + "," + quote(text) + ")");
                    } else {
                        js("window.onImportText&&window.onImportText(" + quote(name) + "," + quote(text) + ")");
                    }
                } catch (final Exception e) {
                    if (video) js("window.onLvImportError&&window.onLvImportError(" + quote(readable(e)) + ")");
                    else if (kind == PendingFile.KIND_CHAT) js("window.onChatFileError&&window.onChatFileError(" + quote(readable(e)) + ")");
                    else js("window.onImportError&&window.onImportError(" + quote(readable(e)) + ")");
                } finally {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            importing = false;
                            pumpImports();
                        }
                    });
                }
            }
        }).start();
    }

    /** 内容提供方登记的字节数；查不到就返回 0——宁可不报百分比，也不拿假数字糊进度条。 */
    private long fileSize(Uri uri) {
        android.database.Cursor c = null;
        try {
            c = getContentResolver().query(uri,
                    new String[]{android.provider.OpenableColumns.SIZE}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(android.provider.OpenableColumns.SIZE);
                if (i >= 0 && !c.isNull(i)) return c.getLong(i);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) { }
        }
        return 0;
    }

    /** 抽正文的进度回传：百分比 + 一句「第 N / M 页」。节流到每 3% 一次，别把 JS 刷爆。 */
    private final class ImportProgress implements TextExtract.Progress {
        private int last = -100;
        @Override public void on(int pct, String note) {
            if (pct < last + 3 && pct < 100) return;
            last = pct;
            js("window.importProgress&&window.importProgress(\"extract\"," + pct + ","
                    + quote(note == null ? "" : note) + ")");
        }
    }

    /** 把异常翻成用户能看懂的一句话；认得的类型才翻译，其余保留原文以免丢失线索。 */
    private static String readable(Exception e) {        if (e instanceof TextExtract.Reject) return String.valueOf(e.getMessage());
        if (e instanceof java.io.FileNotFoundException) return "找不到这个文件，可能已被移动或删除";
        String msg = e.getMessage();
        if (msg == null || msg.isEmpty() || msg.startsWith("java.") || msg.contains("content://")) {
            return "读取文件失败，请重试或换一个文件";
        }
        return msg;
    }

    /* 相册多选的结果统一成一份缩略图清单交给页面：最长边 160px、JPEG 60，
       一张几 KB。页面拿它摆着看、随消息记录下来；原图按 content uri 存着，
       点大图和上传都从这条 uri 走（所以要申请持久授权，聊天记录活到下次开机还要能打开）。 */
    private void collectPickedImages(Intent data) {
        final java.util.ArrayList<Uri> list = new java.util.ArrayList<Uri>();
        ClipData clip = data.getClipData();
        if (clip != null && clip.getItemCount() > 1) {
            for (int i = 0; i < clip.getItemCount() && list.size() < 6; i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) list.add(u);
            }
        } else {
            Uri one = data.getData();
            if (one == null && clip != null && clip.getItemCount() > 0) one = clip.getItemAt(0).getUri();
            if (one != null) list.add(one);
        }
        if (list.isEmpty()) return;
        /* idx 是全局序号，不每批清零：连着选两次图时，前一张还挂在输入区，
           清零会让它的 idx 指到新一批上（传错图）。 */
        final int base = pickedImageUris.size();
        synchronized (pickedImageUris) {
            pickedImageUris.addAll(list);
        }
        for (int k = 0; k < list.size(); k++) {
            try {
                getContentResolver().takePersistableUriPermission(list.get(k), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
                // 有些提供器不给持久授权：本次上传照用，点大图会退回缩略图
            }
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                JSONArray out = new JSONArray();
                for (int k = 0; k < list.size(); k++) {
                    JSONObject o = thumbOf(list.get(k));
                    if (o == null) continue;
                    /* idx 是这张图在 pickedImageUris 里的位置：页面之后按它来要上传 */
                    try {
                        o.put("idx", base + k);
                        o.put("src", String.valueOf(list.get(k)));
                    } catch (Exception ignored) { }
                    out.put(o);
                }
                js("window.onChatImages&&window.onChatImages(" + quote(out.toString()) + ")");
            }
        }).start();
    }

    /* 上传用的是压缩后的图（最长边 1600、JPEG 85）：网页版移动端自己也会压，
       原图动辄几 MB，不值得整张搬。文件名必须带图片扩展名——上游按扩展名判类型。 */
    private JSONObject uploadOne(Uri uri, final int idx) throws Exception {
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        InputStream in0 = getContentResolver().openInputStream(uri);
        if (in0 == null) throw new Exception("读不到这张图");
        try {
            BitmapFactory.decodeStream(in0, null, probe);
        } finally {
            in0.close();
        }
        int side = Math.max(probe.outWidth, probe.outHeight);
        int sample = 1;
        while (side / sample > 1600) sample *= 2;
        BitmapFactory.Options opt = new BitmapFactory.Options();
        opt.inSampleSize = sample;
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("读不到这张图");
        Bitmap bm;
        try {
            bm = BitmapFactory.decodeStream(in, null, opt);
        } finally {
            in.close();
        }
        if (bm == null) throw new Exception("这张图解不出来");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bm.compress(Bitmap.CompressFormat.JPEG, 85, bos);
        bm.recycle();
        String nm = displayName(uri);
        if (nm == null || nm.isEmpty()) nm = "图片";
        String lower = nm.toLowerCase();
        if (!(lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".webp") || lower.endsWith(".bmp") || lower.endsWith(".gif"))) {
            nm = nm + ".jpg";
        }
        if (dsBridge == null) throw new Exception("登录通道还没准备好");
        /* 上传进度往页面报：最多 99%，100% 由「解析完成」那条回调给（图从上到下变清晰） */
        final long[] lastPct = { -10 };
        final long[] lastAt = { 0 };
        HttpNet.Progress prog = new HttpNet.Progress() {
            @Override
            public void onProgress(long done, long total) {
                if (total <= 0) return;
                int pct = (int) Math.min(99, Math.max(1, done * 100 / total));
                long now = System.currentTimeMillis();
                if (pct < 100 && pct - lastPct[0] < 4 && now - lastAt[0] < 150) return;
                lastPct[0] = pct;
                lastAt[0] = now;
                js("window.onChatImageProg&&window.onChatImageProg(" + idx + "," + pct + ")");
            }
        };
        String id = dsBridge.uploadImage(bos.toByteArray(), nm, "image/jpeg", prog);
        JSONObject o = new JSONObject();
        o.put("name", nm);
        o.put("id", id);
        return o;
    }

    /** 按需缩放解码一张 content 图：先探尺寸定 inSampleSize，再精缩到 maxEdge。解不出来给 null。 */
    private Bitmap decodeScaled(Uri uri, int maxEdge) throws Exception {
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        InputStream in0 = getContentResolver().openInputStream(uri);
        if (in0 == null) return null;
        try {
            BitmapFactory.decodeStream(in0, null, probe);
        } finally {
            in0.close();
        }
        int side = Math.max(probe.outWidth, probe.outHeight);
        int sample = 1;
        while (side / sample > maxEdge * 2) sample *= 2;
        BitmapFactory.Options opt = new BitmapFactory.Options();
        opt.inSampleSize = sample;
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) return null;
        Bitmap bm;
        try {
            bm = BitmapFactory.decodeStream(in, null, opt);
        } finally {
            in.close();
        }
        if (bm == null) return null;
        int w = bm.getWidth(), h = bm.getHeight();
        float scale = (float) maxEdge / Math.max(w, h);
        if (scale < 1f) {
            Bitmap small = Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(w * scale)),
                    Math.max(1, Math.round(h * scale)), true);
            if (small != bm) bm.recycle();
            bm = small;
        }
        return bm;
    }

    private JSONObject thumbOf(Uri uri) {
        try {
            Bitmap bm = decodeScaled(uri, 160);
            if (bm == null) return null;
            int w = bm.getWidth(), h = bm.getHeight();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bm.compress(Bitmap.CompressFormat.JPEG, 60, bos);
            bm.recycle();
            String nm = displayName(uri);
            if (nm == null || nm.isEmpty()) nm = "图片";
            if (nm.length() > 40) nm = nm.substring(0, 40);
            JSONObject o = new JSONObject();
            o.put("name", nm);
            o.put("w", w);
            o.put("h", h);
            o.put("thumb", "data:image/jpeg;base64,"
                    + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP));
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    private String displayName(Uri uri) {
        try {
            Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) return c.getString(0);
                } finally {
                    c.close();
                }
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "未命名文件" : last;
    }

    private void js(String script) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null) web.evaluateJavascript(script, null);
            }
        });
    }

    /* ---------------- 后台服务的 WebView 出口 ----------------
       模型下载跑在 AsrModelService 里，页面可能已经退回后台甚至被回收。
       服务只拿到一个 Application Context，所以留一个弱引用入口：
       Activity 活着就把进度喂给页面，Activity 没了就静默丢弃（服务自己更新通知）。 */
    private static java.lang.ref.WeakReference<MainActivity> LIVE =
            new java.lang.ref.WeakReference<>(null);

    /** 服务线程调用：把一段 JS 送到当前页面前台（没有 Activity 就什么也不做）。 */
    public static void pushJs(final String script) {
        final MainActivity a = LIVE.get();
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override public void run() {
                try { if (a.web != null) a.web.evaluateJavascript(script, null); } catch (Throwable ignored) { }
            }
        });
    }

    /* ---------------- 流式批量上屏 ----------------
       上游一个 token 一帧地吐，逐帧 evaluateJavascript 会把 WebView 主线程
       打满：页面卡、字反而冒得更慢。这里把增量先攒在 StringBuilder 里，
       120ms 合并成一次 js()。120 是 agent 版实测值（MainActivity 的 Emitter）：
       再短省不下调用次数，再长肉眼就能看出成块。
       只接流式高频回调（chatApi 的 content/reasoning 增量）；pageReady、
       更新弹窗这类一次性 js() 不走这里，早发一帧晚发一帧无所谓。
       内置通道（DeepSeekBridge）有自己的 Streamer 按 40ms/24 字合并，
       属「不碰 DeepSeek*」的既有实现，这里不重复接管。 */
    private static final long EMIT_MS = 120;

    private final class ChatEmitter implements Runnable {
        private final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        /* 同一个 (id, kind) 合并成一段：正文和思维链分开攒，别混在一起 */
        private final java.util.LinkedHashMap<String, StringBuilder> bufs =
                new java.util.LinkedHashMap<String, StringBuilder>();
        /* 被用户停止的 id：之后任何增量、收尾回包都不再往页面推（id 一次一用，不必撤销） */
        private final java.util.LinkedHashSet<String> muted = new java.util.LinkedHashSet<String>();
        private boolean scheduled;

        void push(final String id, final String kind, final String delta) {
            if (delta == null || delta.isEmpty()) return;
            String key = id + "\u0000" + kind;
            synchronized (bufs) {
                /* 已经点过停止：缓冲里不该再进新字，否则收尾 flush 会把后半句补上屏 */
                if (muted.contains(id)) return;
                StringBuilder b = bufs.get(key);
                if (b == null) { b = new StringBuilder(); bufs.put(key, b); }
                b.append(delta);
            }
            if (!scheduled) {
                scheduled = true;
                h.postDelayed(this, EMIT_MS);
            }
        }

        /** 静音一个 id：丢弃未发出的增量，并挡住之后所有 push / flush。 */
        void mute(final String id) {
            synchronized (bufs) {
                muted.add(id);
                if (muted.size() > 256) {
                    java.util.Iterator<String> it = muted.iterator();
                    for (int i = 0; i < 128 && it.hasNext(); i++) { it.next(); it.remove(); }
                }
            }
            drop(id);
        }

        boolean isMuted(final String id) {
            synchronized (bufs) { return muted.contains(id); }
        }

        /** 丢掉这个 id 还没发出去的增量（取消时用：别让半句话挂在屏幕上）。 */
        void drop(final String id) {
            synchronized (bufs) {
                java.util.Iterator<String> it = bufs.keySet().iterator();
                while (it.hasNext()) {
                    if (it.next().startsWith(id + "\u0000")) it.remove();
                }
            }
        }

        /** 收尾前必须调，否则缓冲里的尾巴会丢。 */
        void flush() {
            h.removeCallbacks(this);
            scheduled = false;
            java.util.LinkedHashMap<String, StringBuilder> copy;
            synchronized (bufs) {
                if (bufs.isEmpty()) return;
                copy = new java.util.LinkedHashMap<String, StringBuilder>(bufs);
                bufs.clear();
            }
            for (java.util.Map.Entry<String, StringBuilder> e : copy.entrySet()) {
                String key = e.getKey();
                int cut = key.indexOf('\u0000');
                String id = key.substring(0, cut);
                String chunk = e.getValue().toString();
                if (chunk.isEmpty() || isMuted(id)) continue;
                js("window.onChatStream(" + quote(id) + ","
                        + quote(key.substring(cut + 1)) + "," + quote(chunk) + ")");
            }
        }

        @Override public void run() {
            scheduled = false;
            flush();
        }
    }

    private static String quote(String s) {
        try {
            return JSONObject.quote(s);
        } catch (Exception e) {
            return "\"\"";
        }
    }

    /* ---------------- MCP 服务 ----------------
       HTTP 只绑 127.0.0.1；口令存在 SharedPreferences 里。
       服务跟着进程走：页面就绪就开，Activity 销毁（应用关掉）就关，
       没有开关也不落「开/关」状态——后台常驻一个没人管的监听端口没有意义。
       工具分发在页面 JS（mcpDispatch），这里把请求推进 WebView、等它回包。 */

    private synchronized void mcpStart() {
        if (mcp != null && mcp.isRunning()) return;
        if (web == null || !pageReady) return;
        android.content.SharedPreferences p = getSharedPreferences(PREFS_MCP, MODE_PRIVATE);
        /* 口令落盘走 SecurePrefs（AES-256-GCM）；历史明文在 onCreate 里已就地升级。 */
        String token = SecurePrefs.dec(p.getString(PREF_MCP_TOKEN, ""));
        if (token == null || token.isEmpty()) {
            token = McpServer.randomHex(24);
            p.edit().putString(PREF_MCP_TOKEN, SecurePrefs.enc(token)).apply();
        }
        McpServer s = new McpServer(McpServer.PORT, token, new McpServer.Handler() {
            @Override public String handle(String requestJson) { return mcpHandle(requestJson); }
        });
        if (s.start()) {
            mcp = s;
            mcpError = "";
            /* 口令绝不能进 logcat：诊断包/日志会被导出、转发、贴到工单里。
               这行只留地址；要口令请在「我的」页复制（外部 tools/gime-mcp.mjs 用）。 */
            android.util.Log.i("GImeMCP", "http://127.0.0.1:" + McpServer.PORT
                    + "/mcp 已就绪（口令不在日志里，请在设置页复制）");
        } else {
            mcp = null;
            mcpError = s.error();
        }
    }

    /** 换一把新口令：旧的立即失效。设置页调用，返回新口令供复制。 */
    public String mcpResetToken() {
        try {
            String fresh = McpServer.randomHex(24);
            getSharedPreferences(PREFS_MCP, MODE_PRIVATE)
                    .edit().putString(PREF_MCP_TOKEN, SecurePrefs.enc(fresh)).apply();
            McpServer s = mcp;
            if (s != null) s.setToken(fresh);
            android.util.Log.i("GImeMCP", "口令已重置（旧口令立即失效）");
            return fresh;
        } catch (Throwable t) {
            android.util.Log.w("GImeMCP", "口令重置失败：" + t.getClass().getSimpleName());
            return "";
        }
    }

    private synchronized String mcpStatusJson() {
        mcpStart();
        String token = SecurePrefs.dec(getSharedPreferences(PREFS_MCP, MODE_PRIVATE)
                .getString(PREF_MCP_TOKEN, ""));
        boolean running = mcp != null && mcp.isRunning();
        try {
            return new JSONObject()
                    .put("enabled", true)
                    .put("running", running)
                    .put("port", McpServer.PORT)
                    .put("token", token == null ? "" : token)
                    .put("error", running ? "" : (mcpError == null ? "" : mcpError))
                    .toString();
        } catch (Exception e) {
            return "{\"enabled\":true,\"running\":false,\"port\":" + McpServer.PORT
                    + ",\"token\":\"\",\"error\":\"status failed\"}";
        }
    }

    /** HTTP 线程调用；把请求塞给页面并等回包，页面通过 Android.mcpReply 交回。 */
    private String mcpHandle(String json) {
        if (web == null || !pageReady) {
            return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32002,\"message\":\"page not ready\"}}";
        }
        String opKey = mcpOpKey(json);
        boolean cacheable = mcpCacheable(json);

        String cached;
        McpWait w;
        String id;
        boolean owner;
        synchronized (mcpOpLock) {
            cached = cacheable ? mcpDoneGet(opKey, System.currentTimeMillis()) : null;
            if (cached != null) return mcpRewriteId(cached, json);
            mcpPrune(System.currentTimeMillis());
            id = "mcp" + (++mcpSeq);
            w = mcpOps.get(opKey);
            owner = w == null;
            if (owner) {
                w = new McpWait();
                w.ownerId = id;
                w.opKey = opKey;
                w.cacheable = cacheable;
                mcpOps.put(opKey, w);
            }
            /* 别名请求挂同一个 wait：页面上只跑一次，客户端两次调用拿同一份结果。 */
            mcpWait.put(id, w);
            mcpOpOf.put(id, opKey);
            mcpOpFlag.put(id, cacheable);
            if (mcpOpOf.size() > 256) {
                java.util.Iterator<String> it = mcpOpOf.keySet().iterator();
                for (int i = 0; i < 128 && it.hasNext(); i++) { it.next(); it.remove(); }
            }
        }

        if (owner) {
            js("window.__mcpHandle(" + quote(id) + "," + quote(json) + ")");
        }
        boolean done = false;
        try {
            /* 等 20s 就返回：不能把 HTTP 线程永远占着（McpServer 的连接线程是有限的）。 */
            done = w.latch.await(20, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        /* 超时就撤回：页面执行前会调 Android.mcpAlive，发现没人等了就调 mcpSkip，
           不再落盘。这样「超时后晚到的写」不会发生，客户端重试也就不会写第二遍。
           账本项先不删：万一页面已经在执行，晚到的回包还能落进幂等缓存，
           同一操作的重试直接拿结果；页面明确说「没跑」时由 mcpSkip 立刻清账。 */
        mcpWait.remove(id);
        String resp = done ? w.response : null;
        if (resp == null) return mcpErrId(json, -32603, "no response within 20s");
        return mcpRewriteId(resp, json);
    }

    /** 清理超时后 5 分钟还没回音/没撤回的账本项（正常路径由 mcpReply / mcpSkip 清）。 */
    private void mcpPrune(long now) {
        java.util.Iterator<java.util.Map.Entry<String, McpWait>> it = mcpOps.entrySet().iterator();
        while (it.hasNext()) {
            McpWait w = it.next().getValue();
            if (now - w.created > 5 * 60 * 1000L && w.response == null) it.remove();
        }
    }

    /* 操作键：方法 + 工具名 + 规范化参数 + MRTR 状态/用户答案（实现在 McpIdem，桌面可测）。
       「请选择题库」的首轮和带答案的续跑必须算两个操作，否则续跑会拿到首轮的中间态缓存。 */
    private static String mcpOpKey(String json) {
        return McpIdem.opKey(json);
    }

    /** 只有真成功的写结果才进缓存：input_required、isError、非 complete 都不算。 */
    private static boolean mcpReplyCacheable(String json) {
        return McpIdem.replyCacheable(json);
    }

    /** 只有「会落盘的工具调用」才需要结果缓存；读工具重试应该看最新数据。 */
    private static boolean mcpCacheable(String json) {
        try {
            JSONObject q = new JSONObject(json);
            if (!"tools/call".equals(q.optString("method", ""))) return false;
            JSONObject p = q.optJSONObject("params");
            return p != null && MCP_MUTATING.contains(p.optString("name", ""));
        } catch (Exception e) {
            return false;
        }
    }

    /** 已完成结果（10 分钟内有效）；调用方已持有 mcpOpLock。 */
    private String mcpDoneGet(String key, long now) {
        String[] e = mcpDone.get(key);
        if (e == null) return null;
        if (now - Long.parseLong(e[1]) > MCP_DONE_TTL_MS) { mcpDone.remove(key); return null; }
        return e[0];
    }

    /** 记下已完成的写操作结果（有界，防长跑进程攒爆）。调用方已持有 mcpOpLock。 */
    private void mcpDonePut(String key, String resp, long now) {
        if (key == null || resp == null || resp.isEmpty()) return;
        mcpDone.put(key, new String[]{resp, String.valueOf(now)});
        while (mcpDone.size() > MCP_DONE_MAX) {
            java.util.Iterator<String> it = mcpDone.keySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); } else break;
        }
    }

    /** 把回包里的 JSON-RPC id 换成这次请求自己的 id（别名请求复用同一份结果时用）。 */
    private static String mcpRewriteId(String resp, String reqJson) {
        if (resp == null || resp.isEmpty()) return resp;
        try {
            JSONObject r = new JSONObject(resp);
            JSONObject q = new JSONObject(reqJson);
            if (q.has("id")) r.put("id", q.opt("id"));
            return r.toString();
        } catch (Exception e) {
            return resp;
        }
    }

    /** 错误回包也要带请求自己的 id（-32603 之类的方法级错误）。 */
    private static String mcpErrId(String reqJson, int code, String msg) {
        String idText = "null";
        try {
            JSONObject q = new JSONObject(reqJson);
            if (q.has("id")) {
                Object v = q.opt("id");
                idText = (v instanceof Number || v instanceof Boolean) ? String.valueOf(v) : quote(String.valueOf(v));
            }
        } catch (Exception ignored) { }
        return "{\"jsonrpc\":\"2.0\",\"id\":" + idText + ",\"error\":{\"code\":" + code
                + ",\"message\":" + quote(msg) + "}}";
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (renderGuard != null) renderGuard.onActivityPause();
        // 退到后台（HOME / 锁屏 / 切到别的 App）：让正在播放的视频默认暂停，回来继续
        if (pageReady) {
            try { js("window.gimeHostPause&&window.gimeHostPause();"); } catch (Exception ignored) {}
        }
        /* 签名通道跟着宿主睡：退后台不再渲染/预取，回来也只睡到下一次 fetch。 */
        if (dyWorker != null) dyWorker.hostPause();
    }

    /** 字幕后台生成前申请一次省电豁免：Freeme 等 ROM 熄屏后会直接 force-stop 进程，
        没有豁免前台服务和 wake lock 都撑不住。只问一次，用户拒绝后可从「我的」再进。 */
    private void askBatteryExemptOnce() {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            android.content.SharedPreferences sp = getSharedPreferences("ds", MODE_PRIVATE);
            if (sp.getBoolean("subs_battery_asked", false)) return;
            sp.edit().putBoolean("subs_battery_asked", true).apply();
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                        i.setData(android.net.Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Throwable t) {
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                        } catch (Throwable ignored) { }
                    }
                }
            });
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (renderGuard != null) renderGuard.onActivityResume();
        /* 进程被杀会留下 running/queued 记录，回前台时把字幕队列接上，进度才不会停住 */
        try { SubsJobService.resumeIfPending(getApplicationContext()); } catch (Throwable ignored) { }
        /* 上次退 APP 时还在下的更新包：系统下载器没停，这里把进度和「去安装」接回来 */
        try { if (pageReady) updater.resumePending(); } catch (Throwable ignored) { }
        if (remindCheckPending && pageReady) {
            remindCheckPending = false;
            js("window.onRemindPerm&&window.onRemindPerm();");
        }
        if (dyWorker != null) dyWorker.hostResume();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_NOTIFY) {
            remindCheckPending = false;
            if (pageReady) js("window.onRemindPerm&&window.onRemindPerm();");
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (renderGuard != null) renderGuard.onActivityStart();
    }

    @Override
    protected void onStop() {
        if (renderGuard != null) renderGuard.onActivityStop();
        super.onStop();
    }

    /** 极速页盖住时第一下触摸只唤醒不透传（整段手势吞掉），其余时候只记空闲时间。 */
    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (renderGuard != null && renderGuard.onTouch(ev)) return true;
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent ev) {
        if (renderGuard != null) renderGuard.onKey(ev);
        return super.dispatchKeyEvent(ev);
    }

    @Override
    protected void onDestroy() {
        if (renderGuard != null) { renderGuard.detach(); renderGuard = null; }
        synchronized (this) {
            if (mcp != null) { mcp.stop(); mcp = null; }
        }
        /* 页面马上就没了，缓冲里的增量再攒着也没人收；先推完再拆桥。 */
        if (chatEmit != null) chatEmit.flush();
        if (dsBridge != null) { dsBridge.shutdown(); dsBridge = null; }
        if (dyWorker != null) { dyWorker.destroy(); dyWorker = null; }
        /* 收藏流是回环服务：页面一走就没有观众了，先回收发出去的编号再停服务。 */
        BiliStream.revokeAll();
        BiliStream.stop();
        LIVE = new java.lang.ref.WeakReference<>(null);
        super.onDestroy();
    }

    /* ==================== 哔哩哔哩：本地会话与错误包装 ==================== */
    /* 三条底线（与 BiliWeb / BiliStream 的注释一致）：
       ① 页面永远拿不到 cookie，也拿不到 B 站直链；② 收藏夹只读；
       ③ 播放地址只有 127.0.0.1:8766 的回环串。失败统一回 {"ok":false,"error":"人话"}，
       页面不用猜异常类型。 */

    /** 读本机存的 B 站整串 cookie；没绑定时是空串。 */
    private String biliCookie() {
        SharedPreferences p = getSharedPreferences(BiliLoginActivity.PREFS, MODE_PRIVATE);
        try {
            return SecurePrefs.dec(p.getString(BiliLoginActivity.PREF_COOKIE, ""));
        } catch (Exception e) {
            return "";
        }
    }

    private long biliMid() {
        return getSharedPreferences(BiliLoginActivity.PREFS, MODE_PRIVATE)
                .getLong(BiliLoginActivity.PREF_MID, 0L);
    }

    /** 读本机存的抖音整串 cookie；没绑定时是空串。 */
    private String dyCookie() {
        SharedPreferences p = getSharedPreferences(DouyinLoginActivity.PREFS, MODE_PRIVATE);
        try {
            return SecurePrefs.dec(p.getString(DouyinLoginActivity.PREF_COOKIE, ""));
        } catch (Exception e) {
            return "";
        }
    }

    private long dyUid() {
        return getSharedPreferences(DouyinLoginActivity.PREFS, MODE_PRIVATE)
                .getLong(DouyinLoginActivity.PREF_UID, 0L);
    }

    private void prewarmDyWorker() {
        if (web == null || isFinishing() || isDestroyed() || dyWorker != null || dyCookie().isEmpty()) return;
        web.postDelayed(new Runnable() {
            @Override public void run() {
                if (isDestroyed() || isFinishing() || dyCookie().isEmpty()) return;
                try { dyWorker().ensure(); } catch (Throwable ignored) { }
            }
        }, 1500L);
    }

    /** 惰性建传输层；把本机存的会话 cookie 注回 CookieManager（重启后 WebView 可能丢了）。 */
    private DouyinWorker dyWorker() {
        if (dyWorker == null) {
            dyWorker = new DouyinWorker(this);
            String c = dyCookie();
            if (!c.isEmpty()) {
                try {
                    android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                    cm.setAcceptCookie(true);
                    for (String part : c.split(";")) {
                        String s = part.trim();
                        if (!s.isEmpty()) cm.setCookie(DouyinWeb.SITE, s);
                    }
                    cm.flush();
                } catch (Exception ignored) { }
            }
        }
        return dyWorker;
    }

    /** 桥上的失败统一成一句话，页面直接展示。 */
    private static String biliErr(String msg) {
        try {
            return new JSONObject().put("ok", false)
                    .put("error", msg == null || msg.isEmpty() ? "未知错误" : msg).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"未知错误\"}";
        }
    }

    /**
     * 把 https://appassets.androidplatform.net/assets/… 映射到 APK 内的 assets/。
     * 这样页面仍是本地资产、不联网，但 origin 是安全源（https），AudioWorklet 可用。
     * 不引入 androidx.webkit，避免多一个离线拿不到的依赖。
     */
    private class AssetClient extends WebViewClient {
        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (u != null && ASSET_HOST.equals(u.getHost())) {
                String path = u.getPath();
                if (path != null && path.startsWith("/assets/")) {
                    String name = path.substring("/assets/".length());
                    try {
                        InputStream is = getAssets().open(name);
                        String mime = URLConnection.guessContentTypeFromName(name);
                        if (mime == null) {
                            if (name.endsWith(".js") || name.endsWith(".mjs")) mime = "text/javascript";
                            else if (name.endsWith(".css")) mime = "text/css";
                            else if (name.endsWith(".html")) mime = "text/html";
                            else if (name.endsWith(".json")) mime = "application/json";
                            else if (name.endsWith(".wasm")) mime = "application/wasm";
                            else mime = "application/octet-stream";
                        }
                        WebResourceResponse r = new WebResourceResponse(mime, "utf-8", is);
                        Map<String, String> h = new HashMap<>();
                        h.put("Access-Control-Allow-Origin", "*");
                        h.put("Cache-Control", "no-store");
                        r.setResponseHeaders(h);
                        return r;
                    } catch (IOException e) {
                        return null;
                    }
                }
            }
            return null;
        }
    }

    /** 字幕服务取抖音播放地址：读列表/详情落下的短缓存（直链只留在原生侧）。 */
    public static JSONObject dySubsPlay(String id) {
        JSONObject hit = Bridge.dyPlayGet(id);
        if (hit != null && !hit.optString("url", "").isEmpty()) return hit;
        /* 队列里排久了短缓存早就过期了（TTL 10 分钟），这里同步补一次详情：
           否则「排队两小时后开始跑」的抖音任务会在取址这一步直接判失败，
           表现就是字幕一直 0%、然后变红，看不出是地址过期。 */
        MainActivity a = LIVE.get();
        if (a == null) return null;
        return a.dyPlayBlocking(id, 25000L);
    }

    /** 服务线程调用：主线程重取一次详情拿 play，最多等 waitMs。拿不到返回 null。 */
    JSONObject dyPlayBlocking(final String id, long waitMs) {
        final JSONObject[] box = new JSONObject[] { null };
        final java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    dyWorker().fetch("SUBS-" + id, DouyinWeb.detailUrl(id), "GET", null,
                            new DouyinWorker.Callback() {
                        @Override public void onResult(String tok, String raw) {
                            try {
                                JSONObject aweme = DouyinWeb.awemeOfDetail(DouyinWeb.dataOf(raw));
                                JSONObject play = aweme == null ? null : DouyinWeb.playOf(aweme);
                                if (play != null && !play.optString("url", "").isEmpty()) {
                                    Bridge.dyPlayPut(id, play);
                                    box[0] = play;
                                }
                            } catch (Throwable e) {
                                android.util.Log.w("GIME_SUBS", "dy-play refresh: " + e);
                            } finally {
                                gate.countDown();
                            }
                        }
                    });
                } catch (Throwable e) {
                    android.util.Log.w("GIME_SUBS", "dy-play refresh: " + e);
                    gate.countDown();
                }
            }
        });
        try { gate.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (InterruptedException ignored) { }
        return box[0];
    }

    /* ---------------- 换肤扩散：原生位图版 ----------------
       页面侧原本自己克隆 DOM 当"新界面快照"再逐帧 clip-path。真机（Chrome 80、软件光栅）
       逐帧量过：单帧 83~217ms，420ms 的波只出 11 帧；换色前还要克隆(10ms)+强制布局(85ms)
       才起步，整段约 1 秒的走走停停。CSS 层面救不回来（去阴影、铺合成层、外层裁内层都试过），
       所以把"携带新界面的那层图"换成位图：贴图 + 圆形裁切走 GPU，每帧几毫秒。

       流程：
       1) 页面点开关 → themeWave()：PixelCopy 抓一帧旧界面（此时画面还不能变）；
       2) 位图作为盖板贴在 WebView 上，画面静止不变；抓到就回调页面 __themeWaveGo；
       3) 页面在盖板下面换色（看不见），换完调 themeWaveRun()；
       4) 原生把盖板挖一个圆洞（洞外仍是旧帧），圆从触点扩到最远角后移除盖板。
       任何一步失败都回调页面 __themeWaveFail，走"一帧换色 + 扩散描边"的兜底。 */
    private void startThemeWave(float cssX, float cssY, int durCss) {
        if (Build.VERSION.SDK_INT < 26 || web == null || isFinishing()) { themeWaveFail(); return; }
        int w = web.getWidth(), h = web.getHeight();
        if (w <= 0 || h <= 0) { themeWaveFail(); return; }
        final ViewGroup root = findViewById(android.R.id.content);
        if (root == null) { themeWaveFail(); return; }
        /* 抓帧前先把可能还挂着的盖板撤掉：不撤的话抓到的就是上一层盖板本身，
           那张图里已经有上一轮的圆，再拿它当"旧界面"就是两套主题拼在一起。
           撤完等一帧再抓，否则移除还没反映到这一帧的画面里。 */
        final boolean hadCover = waveView != null;
        if (hadCover) detachWave(false);
        final int gen = ++waveGen;
        final int[] loc = new int[2];
        web.getLocationInWindow(loc);
        final Rect src = new Rect(loc[0], loc[1], loc[0] + w, loc[1] + h);
        Runnable grab = new Runnable() {
            @Override public void run() {
                /* 连点会连着发几条请求：只有最后一条算数，旧的直接丢掉（不回调失败，
                   否则会把新一轮的页面状态也拽去走兜底） */
                if (gen != waveGen) return;
                final Bitmap bmp = Bitmap.createBitmap(src.width(), src.height(), Bitmap.Config.ARGB_8888);
                try {
                    PixelCopy.request(getWindow(), src, bmp, new PixelCopy.OnPixelCopyFinishedListener() {
                        @Override public void onPixelCopyFinished(int result) {
                            if (gen != waveGen) { bmp.recycle(); return; }
                            if (result != PixelCopy.SUCCESS) { bmp.recycle(); themeWaveFail(); return; }
                            attachWave(root, bmp, cssX, cssY, durCss);
                        }
                    }, new Handler(Looper.getMainLooper()));
                } catch (Exception e) {
                    bmp.recycle();
                    themeWaveFail();
                }
            }
        };
        if (hadCover) web.postOnAnimationDelayed(grab, 32); else web.postOnAnimation(grab);
    }

    private void attachWave(ViewGroup root, Bitmap bmp, float cssX, float cssY, int durCss) {
        detachWave(false);                  /* 上一轮还挂着的先撤掉：两张盖板叠着会各画各的 */
        float d = getResources().getDisplayMetrics().density;
        float cx = cssX * d, cy = cssY * d;
        float maxR = (float) Math.hypot(Math.max(cx, bmp.getWidth() - cx), Math.max(cy, bmp.getHeight() - cy));
        WaveView v = new WaveView(this, bmp);
        v.prepare(cx, cy, maxR, Math.max(120, durCss));
        root.addView(v, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                                                   ViewGroup.LayoutParams.MATCH_PARENT));
        waveView = v;
        waveRunning = false;
        wavePendingRun = true;
        /* 盖板已经生效，页面可以换色了。给它一条时限：页面没回话也会自己开洞，
           最差的结果是"洞外旧帧 → 洞里也还是旧帧"，只是一次没有变化的波，不会卡死界面。 */
        js("window.__themeWaveGo&&window.__themeWaveGo()");
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { if (!waveRunning && waveView != null) runWaveAnimation(); }
        }, 260);
    }

    /** 撤盖板 + 回收它自己的位图。位图是每个盖板各一份，回收谁的由谁负责——
        早先按字段回收，第二轮开启时会把第一轮还在画的那张回收掉，直接崩在 onDraw。
        notifyPage=true 才回调页面"波结束了"；开新一波前的例行清理不能调，
        那条回调是异步的，会晚一步落到页面上，把刚设好的"波进行中"计时抹掉。 */
    private void detachWave() { detachWave(true); }

    private void detachWave(boolean notifyPage) {
        WaveView v = (WaveView) waveView;
        waveView = null;
        waveRunning = false;
        wavePendingRun = false;
        if (v == null) return;
        if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
        v.release();
        /* 告诉页面波结束了：它据此放开"波期间不抓帧"，下一次点按才重新抓一帧干净的旧界面 */
        if (notifyPage) js("window.__themeWaveDone&&window.__themeWaveDone()");
    }

    private void runWaveAnimation() {
        if (waveRunning || !(waveView instanceof WaveView)) return;
        waveRunning = true;
        wavePendingRun = false;
        final WaveView wv = (WaveView) waveView;
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
        a.setDuration(wv.dur);
        /* 和页面那条路同一条曲线：cubic-bezier(.4, 0, .2, 1) */
        Interpolator ease = new PathInterpolator(0.4f, 0f, 0.2f, 1f);
        a.setInterpolator(ease);
        a.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator anim) {
                wv.setProgress((Float) anim.getAnimatedValue());
            }
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (waveView == wv) {
                    detachWave();
                } else {
                    if (wv.getParent() instanceof ViewGroup) ((ViewGroup) wv.getParent()).removeView(wv);
                    wv.release();
                }
            }
        });
        a.start();
    }

    /** 抓不到帧：撤掉盖板，让页面自己走兜底。 */
    private void themeWaveFail() {
        detachWave();
        js("window.__themeWaveFail&&window.__themeWaveFail()");
    }

    /** 盖板：整屏贴旧界面，圆洞之外保留，洞里露出下面已经换好色的真界面。 */
    private static class WaveView extends View {
        private final Bitmap bmp;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Path hole = new Path();
        private float cx, cy, maxR;
        private float progress = -1f;
        int dur = 420;

        WaveView(Context c, Bitmap b) { super(c); bmp = b; setClickable(false); setFocusable(false); }

        void prepare(float x, float y, float r, int durMs) { cx = x; cy = y; maxR = r; dur = durMs; }

        void setProgress(float p) { progress = p; invalidate(); }

        void release() { if (!bmp.isRecycled()) bmp.recycle(); }

        @Override protected void onDraw(Canvas canvas) {
            if (bmp.isRecycled()) return;
            float r = progress < 0f ? 0f : maxR * progress;
            if (r <= 0.5f) { canvas.drawBitmap(bmp, 0, 0, paint); return; }
            hole.reset();
            hole.addCircle(cx, cy, r, Path.Direction.CW);
            int sc = canvas.save();
            if (Build.VERSION.SDK_INT >= 26) canvas.clipOutPath(hole);
            canvas.drawBitmap(bmp, 0, 0, paint);
            canvas.restoreToCount(sc);
        }
    }

    private class Bridge {

        /** 字幕引擎回 JS 的出口：统一回主线程执行，识别线程不直接碰 WebView。 */
        private final AsrEngine.Host asrHost = new AsrEngine.Host() {
            @Override public void js(final String code) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try { web.evaluateJavascript(code, null); } catch (Exception ignored) { }
                    }
                });
            }
        };

        /**
         * 页面的触感反馈：大肥鱼面板拖到某一档（1/2 · 2/3 · 全屏）时震一下。
         *
         * <p>长度由页面给（8~40ms），这里再夹一次：桥对页面全开，页面传个 5000 就会把
         * 马达当成闹钟。框架自带的那套触摸震动在 {@link #killTouchHaptics} 里已经关掉了，
         * 这条是显式调用，跟它不冲突。
         */
        @JavascriptInterface
        public void haptic(final int ms) {
            final int d = ms < 8 ? 8 : (ms > 40 ? 40 : ms);
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                        if (v == null || !v.hasVibrator()) return;
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            v.vibrate(VibrationEffect.createOneShot(d, VibrationEffect.DEFAULT_AMPLITUDE));
                        } else {
                            v.vibrate(d);
                        }
                    } catch (Throwable ignored) { }
                }
            });
        }

        @JavascriptInterface
        public void asrStart() { AsrEngine.start(getApplicationContext(), asrHost); }

        @JavascriptInterface
        public void asrPcm(final String b64) { AsrEngine.feed(b64, asrHost); }

        @JavascriptInterface
        public void asrStop() { AsrEngine.stop(asrHost); }

        /** 仅 debug：不依赖视频播放，直接跑一遍 Rust 引擎自检（用内置 20s 测试音频的 PCM）。
         *  结果写 logcat 的 XASR_SELFTEST 与 asrHost 的 JS 回调。 */
        @JavascriptInterface
        public void asrBenchTrack(final String pcmName) {
            if (!BuildConfig.DEBUG) return;
            new Thread(new Runnable() {
                @Override public void run() {
                    AsrEngine.benchTrack(getApplicationContext(), asrHost,
                            pcmName == null || pcmName.isEmpty() ? "test600.pcm" : pcmName);
                }
            }, "asr-bench-track").start();
        }

        @JavascriptInterface
        public void asrSelfTestTrack() {
            if (!BuildConfig.DEBUG) return;
            new Thread(new Runnable() {
                @Override public void run() {
                    AsrEngine.selfTestTrack(getApplicationContext(), asrHost);
                }
            }, "asr-track-test").start();
        }

        /** 仅 debug：自检探针——回报构建变体、模型文件在位情况，避免盲猜线程有没有起来。 */
        @JavascriptInterface
        public String asrProbe() {
            if (!BuildConfig.DEBUG) return "release";
            java.io.File dir = AsrModels.modelDir(getApplicationContext(), AsrModels.MODEL_ID);
            java.io.File pcm = new java.io.File(getApplicationContext().getFilesDir(),
                    "asr/test60.pcm");
            java.io.File dbg = new java.io.File(getApplicationContext().getFilesDir(),
                    "asr/.track_debug");
            return "debug|enc=" + new java.io.File(dir, "encoder.onnx").isFile()
                    + "|slow=" + new java.io.File(dir, "encoder-epoch-99-avg-1.int8.onnx").isFile()
                    + "|pcm=" + pcm.isFile() + "|dbg=" + dbg.isFile()
                    + "|size=" + dbg.length() + "|ver=" + BuildConfig.VERSION_NAME;
        }

        @JavascriptInterface
        public void asrSelfTest(final String engine) {
            if (!BuildConfig.DEBUG) return;
            new Thread(new Runnable() {
                @Override public void run() {
                    AsrEngine.selfTest(getApplicationContext(), asrHost, engine == null ? "rust" : engine);
                }
            }, "asr-selftest").start();
        }

        /* 首次升级把旧 file:// 域的 localStorage 经原生 SharedPreferences 中转搬到新 https 域 */
        @JavascriptInterface
        public void legacyStorage(String json) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("legacy_ls", json == null ? "" : json).apply();
        }

        @JavascriptInterface
        public String takeLegacyStorage() {
            return getSharedPreferences(PREFS, MODE_PRIVATE).getString("legacy_ls", "");
        }

        @JavascriptInterface
        public void markMigrated() {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_LS_MIGRATED, true).remove("legacy_ls").apply();
        }

        /* 设置页「字幕模型」：清单 / 下载 / 切换 / 删除，都走 AsrModels。 */
        @JavascriptInterface
        public String asrModels() { return AsrModels.listJson(getApplicationContext()); }

        @JavascriptInterface
        public void asrModelDownload(final String id) {
            /* 交给前台服务：退后台/熄屏继续下，通知栏有进度，进程被杀也能续 */
            AsrModelService.start(getApplicationContext(), id);
        }

        /**
         * 上游更新：先删本地模型包再整包重下。
         *
         * <p>上游发新包时会删掉旧包，本地这份既不能续传也没法回滚，
         * 所以只能是「删干净 → 按新清单重下」，删和下载都挂在同一个前台服务里。
         */
        @JavascriptInterface
        public void asrModelUpgrade(final String id) {
            AsrModelService.start(getApplicationContext(), id, true);
        }

        /** 上游模型 / 框架的版本状态（给更新页和字幕设置读）。 */
        @JavascriptInterface
        public String asrUpstream() { return AsrModels.upstreamJson(getApplicationContext()); }

        @JavascriptInterface
        public void asrModelSelect(final String id) {
            AsrModels.select(getApplicationContext(), asrHost, id);
        }

        @JavascriptInterface
        public void asrModelDelete(final String id) {
            AsrModels.delete(getApplicationContext(), asrHost, id);
        }

        /** 页面把脚本跑完、事件函数都挂上之后调这里，之后才开始放行排队的导入。 */
        @JavascriptInterface
        public void pageReady() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    pageReady = true;
                    pushInsets();          /* 页面（含重载后的）刚把 __insets 挂上，补灌一次安全区 */
                    pumpImports();
                    mcpStart();
                    /* 抖音传输层不再无条件预热：只有上次用抖音渠道的人（页面调 dyPrewarm）
                       或刚绑定成功才预热，B 站用户不白背一个抖音首页。 */
                    /* 页面这次才真的能收 JS：把上次没下完的更新包状态推过去 */
                    try { updater.resumePending(); } catch (Throwable ignored) { }
                }
            });
        }

        /**
         * 仅 debug：用当前传输层（Cronet 或兜底）拉一次指纹体检页，
         * 把原始 JSON 塞进 window.__fp。发布包里不联网、直接返回。
         */
        @JavascriptInterface
        public void fpProbe(final String url) {
            if (!BuildConfig.DEBUG) return;
            /* 这个方法会照页面给的地址真发一次请求（还带 App 的 UA），
               不设闸等于给页面留了个任意 GET 的口子。发布包本来就 return 了，
               debug 包也别让它打非 http(s) 的东西。 */
            final String bad = BridgeGuard.probeUrl(url);
            if (bad != null) {
                android.util.Log.w("GImeBridge", "fpProbe 拒绝：" + bad + " url=" + url);
                return;
            }
            new Thread(new Runnable() {
                @Override public void run() {
                    String out;
                    try {
                        java.util.Map<String, String> h = new java.util.HashMap<String, String>();
                        h.put("User-Agent", DeepSeekWeb.UA);
                        h.put("Accept", "*/*");
                        HttpNet.Conn c = HttpNet.open(new HttpNet.Request(
                                url == null || url.isEmpty() ? "https://tls.peet.ws/api/all" : url,
                                "GET", h, null, 10000, 30000));
                        out = HttpNet.readAll(c.body());
                        c.close();
                    } catch (Exception e) {
                        out = "ERR " + e;
                    }
                    js("window.__fp = " + quote(out));
                }
            }, "fp-probe").start();
        }

        /** MCP 服务的运行状态（没有开关：服务跟着进程生命周期走）。 */
        @JavascriptInterface
        public String mcpStatus() {
            return mcpStatusJson();
        }

        /** 换一把新口令：旧的立即失效；返回新口令供设置页复制。 */
        @JavascriptInterface
        public String mcpResetToken() {
            return MainActivity.this.mcpResetToken();
        }

        /** 页面把工具执行结果交回 HTTP 线程。 */
        @JavascriptInterface
        public void mcpReply(String id, String json) {
            /* 三个前提：id 长得像自己发出去的（防伪造注入）、确实在等、
               回包没超长。不满足就丢，并且留一行日志——静默丢弃最难查。 */
            if (!BridgeGuard.okId(id)) {
                android.util.Log.w("GImeBridge", "mcpReply 拒绝：id 非法 " + id);
                return;
            }
            String bad = BridgeGuard.reply(json);
            if (bad != null) {
                android.util.Log.w("GImeBridge", "mcpReply 拒绝：" + bad + " id=" + id);
                return;
            }
            String resp = json == null ? "" : json;
            McpWait w = mcpWait.get(id);
            if (w == null) {
                /* 等的人已经超时走了：结果仍要收口——唤醒还挂在同一操作上的别名请求，
                   写成功才留幂等缓存（失败/input_required 不缓存，客户端能重试）。
                   以前这里只写缓存、不清 mcpOps、不 countDown：读工具重试会一直挂到
                   旧 wait 上再等 20s，直到 5 分钟后被 mcpPrune 清掉。 */
                String key = null;
                Boolean cacheable = null;
                McpWait byKey = null;
                synchronized (mcpOpLock) {
                    key = mcpOpOf.remove(id);
                    cacheable = mcpOpFlag.remove(id);
                    byKey = key == null ? null : mcpOps.get(key);
                    if (byKey != null) {
                        byKey.response = resp;
                        mcpOps.remove(key);
                    }
                    if (key != null && Boolean.TRUE.equals(cacheable) && mcpReplyCacheable(resp)) {
                        mcpDonePut(key, resp, System.currentTimeMillis());
                    }
                }
                if (byKey != null) byKey.latch.countDown();
                android.util.Log.w("GImeBridge", "mcpReply 迟到：请求已超时，已收口"
                        + (byKey != null ? "并唤醒别名" : "") + " id=" + id);
                return;
            }
            w.response = resp;
            synchronized (mcpOpLock) {
                String key = mcpOpOf.remove(id);
                mcpOpFlag.remove(id);
                if (key != null && mcpOps.get(key) == w) mcpOps.remove(key);
                if (key != null && Boolean.TRUE.equals(w.cacheable) && mcpReplyCacheable(w.response)) {
                    mcpDonePut(key, w.response, System.currentTimeMillis());
                }
            }
            w.latch.countDown();
        }

        /**
         * 页面执行 MCP 操作前问一句「还有人等吗」。
         *
         * <p>超时已经从 mcpWait 摘掉的请求，不该在 WebView 排到它时再落盘：客户端
         * 收到 20s 超时后重试，就会出现两次写入。返回 false 时页面直接丢弃这次调用。
         */
        @JavascriptInterface
        public boolean mcpAlive(String id) {
            if (id == null || !BridgeGuard.okId(id)) return false;
            return mcpWait.containsKey(id);
        }

        /**
         * 页面确认「这次不执行」（原生已经超时撤回）。
         *
         * <p>立刻清账：否则操作键一直占着一个永远不会回包的 wait，客户端重试只会
         * 干等 20s 再报错。清掉之后下一次重试就能正常执行一次。
         */
        @JavascriptInterface
        public void mcpSkip(String id) {
            if (id == null || !BridgeGuard.okId(id)) return;
            /* 超时已经把这个 id 从 mcpWait 摘掉了，但它对应的操作账本还在 mcpOps 里：
               必须按 id→操作键找到那一项，否则重试会一直挂在一个永远不会回包的 wait 上。 */
            McpWait direct = mcpWait.remove(id);
            McpWait w = direct;
            synchronized (mcpOpLock) {
                String key = mcpOpOf.remove(id);
                mcpOpFlag.remove(id);
                if (key != null) {
                    McpWait byKey = mcpOps.get(key);
                    if (byKey != null && byKey == w) mcpOps.remove(key);
                    else if (byKey != null && w == null) { mcpOps.remove(key); w = byKey; }
                }
            }
            /* 唤醒挂在这个操作上的别名请求：它们拿不到结果，让客户端重试。 */
            if (w != null) w.latch.countDown();
        }

        /** 设置页复制地址 / 口令。 */
        @JavascriptInterface
        public boolean copyText(String text) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm == null) return false;
                cm.setPrimaryClip(ClipData.newPlainText("GIme", text == null ? "" : text));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        /**
         * 大肥鱼对话的 HTTP 出口。
         * 页面是 file:// 源，WebView 里直接 fetch 外部 API 会被 CORS 拦；
         * 这里用原生 HTTP，结果异步回抛给页面（window.onChatApi）。
         */
        @JavascriptInterface
        public void chatApi(final String id, final String url, final String body, final String key) {
            /* 这是桥里权限最大的一个口子：body 原样发出去，key 也可能跟着走。
               id 必须是自己发出去的那种形状（页面靠它把增量对回气泡，
               伪造的 id 只会让 onChatApi 打到一条不存在的消息上），
               地址与体长也得先过闸，别让一次拼接失误变成对外发请求。 */
            if (!BridgeGuard.okId(id)) {
                android.util.Log.w("GImeBridge", "chatApi 拒绝：id 非法 " + id);
                return;
            }
            String badUrl = BridgeGuard.chatUrl(url);
            if (badUrl != null) {
                android.util.Log.w("GImeBridge", "chatApi 拒绝：" + badUrl + " url=" + url);
                js("window.onChatApi(" + quote(id) + ",400," + quote(
                        "{\"error\":{\"message\":" + quote("接口地址不合法：" + badUrl) + "}}") + ")");
                return;
            }
            String badBody = BridgeGuard.body(body);
            if (badBody != null) {
                android.util.Log.w("GImeBridge", "chatApi 拒绝：" + badBody + " id=" + id);
                js("window.onChatApi(" + quote(id) + ",400," + quote(
                        "{\"error\":{\"message\":" + quote(badBody) + "}}") + ")");
                return;
            }
            /* 内置通道：页面把接口地址填成 builtin://deepseek 就走到这里。
               这条路不需要 API Key —— 用的是 App 里存的 DeepSeek 登录态。 */
            if (url != null && url.startsWith("builtin://")) {
                if (dsBridge == null) {
                    js("window.onChatApi(" + quote(id) + ",502,"
                            + quote("{\"error\":{\"message\":\"内置通道未就绪\"}}") + ")");
                    return;
                }
                dsBridge.ask(id, body);
                return;
            }
            new Thread(new Runnable() {
                @Override public void run() {
                    int code = 0;
                    String text = "";
                    try {
                        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
                            throw new IllegalArgumentException("接口地址要以 http(s):// 开头");
                        }
                        /* 外部 OpenAI 兼容接口也走流式：边收边把增量推给页面，
                           不再是「转圈半天、然后蹦出一大坨」。 */
                        final String[] finish = {"stop"};
                        final StringBuilder content = new StringBuilder();
                        final StringBuilder reasoning = new StringBuilder();
                        /* 真实用量（prompt / completion tokens）：上游带回来就透传给页面，
                           否则预算、费用与诊断只能按字符数估。 */
                        final JSONObject[] usage = {null};
                        /* 工具调用按 index 合并：上游把 arguments 拆成一截一截发，
                           不收口的话页面拿不到完整参数，只能看到「模型没回答」。 */
                        final OpenAiStream.ToolCalls calls = new OpenAiStream.ToolCalls();
                        try {
                            finish[0] = OpenAiStream.run(url, key, body, new OpenAiStream.Listener() {
                                @Override public void onContent(String d) {
                                    content.append(d);
                                    chatEmit.push(id, "text", d);
                                }
                                @Override public void onReasoning(String d) {
                                    reasoning.append(d);
                                    chatEmit.push(id, "think", d);
                                }
                                @Override public void onToolCall(int index, String cid, String name, String argsChunk) {
                                    calls.add(index, cid, name, argsChunk);
                                }
                                @Override public void onUsage(JSONObject u) { usage[0] = u; }
                                @Override public void onFinish(String reason) { finish[0] = reason; }
                            }, new OpenAiStream.ConnBinder() {
                                @Override public void bind(java.net.HttpURLConnection conn, OpenAiStream.Cancel cancel) {
                                    /* 连接一建好就登记：dsCancel 拿得到中止器才能真断输入流。
                                       用户可能在建连之前就点了停止，那就立刻中止。 */
                                    chatCancels.put(id, cancel);
                                    if (chatEmit.isMuted(id)) abortChat(id);
                                }
                            });
                        } catch (OpenAiStream.ApiException ae) {
                            /* 上游明确报错：按它的状态码回，页面能显示可读原因。
                               先把缓冲推出去，别让最后半句卡在 Java 侧。 */
                            chatEmit.flush();
                            code = ae.code > 0 ? ae.code : 502;
                            text = ae.getMessage();
                            if (!chatEmit.isMuted(id)) {
                                js("window.onChatApi(" + quote(id) + "," + code + "," + quote(
                                        "{\"error\":{\"message\":" + quote(text) + "}}") + ")");
                            }
                            return;
                        }

                        // 收完拼成标准 OpenAI 非流式回包交给页面（页面两条路径都能吃）
                        JSONObject msg = new JSONObject();
                        msg.put("role", "assistant");
                        msg.put("content", content.toString());
                        if (reasoning.length() > 0) msg.put("reasoning_content", reasoning.toString());
                        if (!calls.isEmpty()) msg.put("tool_calls", calls.toArray());
                        JSONObject choice = new JSONObject();
                        choice.put("index", 0);
                        choice.put("message", msg);
                        choice.put("finish_reason", finish[0]);
                        JSONObject resp = new JSONObject();
                        resp.put("id", "chatcmpl-" + Long.toHexString(System.nanoTime()));
                        resp.put("object", "chat.completion");
                        resp.put("created", System.currentTimeMillis() / 1000);
                        resp.put("model", "external");
                        resp.put("choices", new JSONArray().put(choice));
                        if (usage[0] != null) resp.put("usage", usage[0]);
                        text = resp.toString();
                        code = 200;
                    } catch (Exception e) {
                        code = 0;
                        text = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    } finally {
                        chatCancels.remove(id);
                        /* 必须在 onChatApi 之前把这批增量推完：页面收到「结束」
                            就不会再往气泡里追加了，留在缓冲里等于丢字。 */
                        chatEmit.flush();
                    }
                    final int fc = code;
                    final String ft = text;
                    /* 已经点过停止：迟到的回包不能再写回会话（页面也已丢掉 chatWait） */
                    if (!chatEmit.isMuted(id)) {
                        js("window.onChatApi(" + quote(id) + "," + fc + "," + quote(ft) + ")");
                    }
                }
            }, "gime-chat").start();
        }

        /** 掐断一个还在跑的外部 API 请求：关掉输入流让阻塞读立刻抛异常收场。 */
        private void abortChat(String id) {
            OpenAiStream.Cancel c = chatCancels.remove(id);
            if (c != null) {
                try { c.cancel(); } catch (Throwable ignored) { }
            }
        }

        /** 大肥鱼的登录态：页面据此决定显示「登录」还是「已登录」。 */
        @JavascriptInterface
        public String dsStatus() {
            return DeepSeekBridge.statusJson(MainActivity.this);
        }

        /** 打开手机号登录页。 */
        @JavascriptInterface
        public void dsLogin() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (dsBridge != null) dsBridge.openLogin();
                }
            });
        }

        /** 页面新开对话：让上游也立刻新开一个会话，保证两边一一对应。 */
        @JavascriptInterface
        public void dsNewChat(String convKey) {
            if (dsBridge != null) dsBridge.newChat(convKey);
        }

        /** 页面删除对话：把网页侧对应的会话也删掉。 */
        @JavascriptInterface
        public void dsDeleteChat(String convKey) {
            if (dsBridge != null) dsBridge.deleteChat(convKey);
        }

        /** 退出登录：清掉本地 token。 */
        @JavascriptInterface
        public void dsLogout() {
            DeepSeekBridge.clear(MainActivity.this);
            if (dsBridge != null) dsBridge.clearTurns();
        }

        /**
         * 取消一个还在跑的大肥鱼请求（真正掐断连接，不用等到超时）。
         *
         * <p>两条接入都要停：内置通道由 dsBridge.cancel 掐它自己的连接；API Key
         * 模式走 ExternalChat 的 HttpURLConnection，必须由这里 abort。只停页面分发
         * 的老实现会让后台继续读到结束，流量和额度照花。
         */
        @JavascriptInterface
        public void dsCancel(String id) {
            /* id 必须是页面自己发出去的那种形状；乱填的 id 只会在
               chatEmit 的桶里乱删，或者去 cancel 一个不存在的会话。 */
            String bad = BridgeGuard.okId(id) ? null : "id 非法";
            if (bad != null) {
                android.util.Log.w("GImeBridge", "dsCancel 拒绝：" + bad + " id=" + id);
                return;
            }
            /* 先静音：用户点了停止，屏幕上不该再多冒半句（之后迟到的回包也不发）。 */
            chatEmit.mute(id);
            /* 顺序不能反——先 cancel 的话，收尾的 flush 可能把缓冲又推上去。 */
            chatEmit.drop(id);
            abortChat(id);
            if (dsBridge != null) dsBridge.cancel(id);
        }

        /* ==================== 哔哩哔哩收藏（v1.1.7 P5） ==================== */

        /** 绑定状态：页面据此决定显示「绑定」还是「已绑定 · 昵称」。 */
        /** 调试用：把一段 MP4 解成 16k PCM，量时长/峰值/耗时。结果回 window.onAudioProbe。 */
        @JavascriptInterface
        public void audioProbe(final String url) {
            new Thread(new Runnable() {
                @Override public void run() {
                    String json;
                    try {
                        java.io.File dir = new java.io.File(getCacheDir(), "probe");
                        if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("建目录失败");
                        java.io.File f = new java.io.File(dir, "probe.mp4");
                        long dl = AudioPcm.download(url, f);
                        AudioPcm.Result r = AudioPcm.decode(f);
                        long bytes = f.length();
                        f.delete();
                        json = new JSONObject().put("ok", true)
                                .put("downloadMs", dl).put("decodeMs", r.decodeMs)
                                .put("srcRate", r.srcRate).put("ch", r.channels)
                                .put("samples", r.samples).put("sec", Math.round(r.samples * 10.0 / 16000) / 10.0)
                                .put("peak", Math.round(r.peak * 1000) / 1000.0)
                                .put("rms", Math.round(r.rms * 1000) / 1000.0)
                                .put("bytes", bytes).toString();
                    } catch (Throwable t) {
                        try {
                            json = new JSONObject().put("ok", false).put("err", String.valueOf(t)).toString();
                        } catch (Throwable e) { json = "{\"ok\":false}"; }
                    }
                    js("window.onAudioProbe&&onAudioProbe(" + json + ")");
                }
            }, "gime-audio-probe").start();
        }

        /** 入队生成某集字幕（同时会由服务自动补下一集）。 */
        @JavascriptInterface
        public void subsStart(String bvid, String pageStr, String title) {
            askBatteryExemptOnce();
            try { SubsJobService.enqueue(MainActivity.this, bvid, Integer.parseInt(pageStr.trim()), title); } catch (Throwable ignored) { }
        }

        /** 带视频标题的入队：缓存目录按视频分组，需要知道这一集属于哪部视频。 */
        @JavascriptInterface
        public void subsStartV(String bvid, String pageStr, String title, String vtitle) {
            askBatteryExemptOnce();
            try {
                SubsJobService.enqueue(MainActivity.this, bvid, Integer.parseInt(pageStr.trim()), title, vtitle);
            } catch (Throwable ignored) { }
        }

        /**
         * 批量入队「缓存全集」：一次调用把这一部视频缺的集全部写进队列。
         *
         * @param pagesCsv   逗号分隔的分P号，例如 "3,4,5"
         * @param titlesJson 分P标题的 JSON 数组，和 pagesCsv 顺序对应；可为空
         * @return 真正新入队的集数；失败返回 -1（前端据此决定是否退回逐集入队）
         */
        @JavascriptInterface
        public String subsQueueAll(String bvid, String pagesCsv, String titlesJson, String vtitle) {
            try {
                if (bvid == null || pagesCsv == null) return "-1";
                String[] ps = pagesCsv.split(",");
                int[] pages = new int[ps.length];
                int n = 0;
                for (int i = 0; i < ps.length; i++) {
                    String s = ps[i].trim();
                    if (s.isEmpty()) continue;
                    try { pages[n++] = Integer.parseInt(s); } catch (Throwable ignored) { }
                }
                if (n == 0) return "0";
                int[] realPages = new int[n];
                System.arraycopy(pages, 0, realPages, 0, n);
                String[] titles = new String[n];
                if (titlesJson != null && !titlesJson.isEmpty()) {
                    JSONArray a = new JSONArray(titlesJson);
                    for (int i = 0; i < n && i < a.length(); i++) titles[i] = a.optString(i, "");
                }
                return String.valueOf(SubsJobService.enqueueBatch(MainActivity.this, bvid, realPages, titles, vtitle));
            } catch (Throwable t) {
                return "-1";
            }
        }

        @JavascriptInterface
        public void subsCancel(String bvid, String pageStr) {
            try { SubsJobService.cancel(MainActivity.this, bvid, Integer.parseInt(pageStr.trim())); } catch (Throwable ignored) { }
        }

        /** 暂停字幕识别：跑到段边界就停，队列与断点都留着。 */
        @JavascriptInterface
        public void subsPause() {
            try { SubsJobService.pause(MainActivity.this); } catch (Throwable ignored) { }
        }

        /** 继续字幕识别：从断点接着跑。 */
        @JavascriptInterface
        public void subsResume() {
            try { SubsJobService.resume(MainActivity.this); } catch (Throwable ignored) { }
        }

        @JavascriptInterface
        public String subsPaused() {
            try { return SubsStore.paused(MainActivity.this) ? "1" : "0"; } catch (Throwable t) { return "0"; }
        }

        /** 插队识别：当前这一集在段边界收尾让位，立刻改跑这一集。 */
        @JavascriptInterface
        public void subsJump(String bvid, String pageStr) {
            try { SubsJobService.jump(MainActivity.this, bvid, Integer.parseInt(pageStr.trim())); } catch (Throwable ignored) { }
        }

        /** 官方字幕：异步取上游 AI 字幕，完成后回调 window.onOfficialSubs({ok,segs})。 */
        @JavascriptInterface
        public void biliOfficialSubs(final String bvid, final String pageStr) {
            new Thread(new Runnable() {
                @Override public void run() {
                    JSONObject out = new JSONObject();
                    try {
                        int page = Integer.parseInt(pageStr == null || pageStr.trim().isEmpty() ? "1" : pageStr.trim());
                        File dir = new File(getFilesDir(), "subs");
                        if (!dir.isDirectory()) dir.mkdirs();
                        File f = new File(dir, bvid + "-" + page + "-official.json");
                        String body = null;
                        if (f.isFile() && f.length() > 2) {
                            try {
                                java.io.FileInputStream in = new java.io.FileInputStream(f);
                                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                                in.close();
                                body = new String(bos.toByteArray(), "UTF-8");
                            } catch (Throwable ignored) { body = null; }
                        }
                        if (body == null) {
                            String ck = biliCookie();
                            if (ck.isEmpty()) throw new IllegalStateException("还没绑定哔哩哔哩");
                            JSONObject v = BiliWeb.view(ck, bvid);
                            JSONArray pages = v.optJSONArray("pages");
                            if (pages == null || page > pages.length()) throw new IllegalStateException("没有这一集");
                            long cid = pages.getJSONObject(page - 1).getLong("cid");
                            body = BiliWeb.officialSubs(ck, bvid, cid);
                            File tmp = new File(f.getPath() + ".tmp");
                            java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp);
                            fos.write(body.getBytes("UTF-8"));
                            fos.close();
                            if (f.exists()) f.delete();
                            if (!tmp.renameTo(f)) tmp.delete();
                        }
                        out.put("ok", true).put("segs", new JSONArray(body));
                    } catch (Throwable t) {
                        try {
                            out.put("ok", false).put("error",
                                    readable(t instanceof Exception ? (Exception) t : new Exception(t)));
                        } catch (Throwable ignored) { }
                    }
                    final String s = out.toString();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            try {
                                web.evaluateJavascript("window.onOfficialSubs&&onOfficialSubs(" + s + ")", null);
                            } catch (Throwable ignored) { }
                        }
                    });
                }
            }).start();
        }

        /** 全库正在加载字幕的视频（最多两个）：[{b,p,t,s,c}]，给收藏页顶部状态条用。 */
        @JavascriptInterface
        public String subsPending() {
            JSONArray out = new JSONArray();
            try {
                JSONArray q = SubsStore.queue(MainActivity.this);
                for (int i = 0; i < q.length(); i++) {
                    JSONObject o = q.optJSONObject(i);
                    if (o == null) continue;
                    String st = o.optString("status");
                    if (!"running".equals(st) && !"queued".equals(st)) continue;
                    int done = o.optInt("done"), total = o.optInt("total");
                    double pct = total > 0 ? Math.min(99.99, 100.0 * done / total) : 0;
                    JSONObject e = new JSONObject();
                    e.put("b", o.optString("bvid"));
                    e.put("p", o.optInt("page"));
                    e.put("t", o.optString("title"));
                    e.put("vt", o.optString("vt", ""));
                    e.put("s", st);
                    e.put("c", pct);
                    out.put(e);
                }
            } catch (Throwable ignored) { }
            return out.toString();
        }

        /**
         * 缓存目录：一次取回全库「正在跑 + 排队中」的清单和计数。
         *
         * <p>原来的 subsPending 只服务于顶部的 4 张小卡，够看不够管——用户要的是能看到
         * 所有在排队的集、能逐条或整部取消。这里把状态、视频标题、进度一并给出，
         * 分组交给页面做（同一个视频的集在队列里本来就是连续的，但页面按 bvid 分组更稳）。
         */
        @JavascriptInterface
        public String subsCatalog() {
            JSONObject out = new JSONObject();
            JSONArray items = new JSONArray();
            int running = 0, queued = 0, ready = 0;
            try {
                JSONArray q = SubsStore.queue(MainActivity.this);
                for (int i = 0; i < q.length(); i++) {
                    JSONObject o = q.optJSONObject(i);
                    if (o == null) continue;
                    String st = o.optString("status");
                    if ("ready".equals(st)) { ready++; continue; }
                    if (!"running".equals(st) && !"queued".equals(st)) continue;
                    if ("running".equals(st)) running++; else queued++;
                    int done = o.optInt("done"), total = o.optInt("total");
                    double pct = total > 0 ? Math.min(99.99, 100.0 * done / total) : 0;
                    JSONObject e = new JSONObject();
                    e.put("b", o.optString("bvid"));
                    e.put("p", o.optInt("page"));
                    e.put("t", o.optString("title"));
                    e.put("vt", o.optString("vt", ""));
                    e.put("s", st);
                    e.put("c", pct);
                    e.put("g", o.optString("stage", ""));
                    /* 这一轮进度的起点：cache=音频已在本地（没有下载这一段）/ resume=接着断点跑。
                       页面据此在运行卡上标一句，解释百分比为什么不是从 0 起。 */
                    e.put("f", o.optString("src", ""));
                    items.put(e);
                }
                out.put("running", running).put("queued", queued).put("ready", ready);
                out.put("tracks", SubsStore.trackCount(MainActivity.this));
                out.put("paused", SubsStore.paused(MainActivity.this));
                out.put("items", items);
            } catch (Throwable ignored) { }
            return out.toString();
        }
        /** 这个视频所有分P的生成状态：[{p:1,s:"running",c:43}]，给分P按钮挂进度徽标用。 */
        @JavascriptInterface
        public String subsQueue(String bvid) {
            JSONArray out = new JSONArray();
            try {
                java.util.HashSet<Integer> seen = new java.util.HashSet<>();
                JSONArray q = SubsStore.queue(MainActivity.this);
                for (int i = 0; i < q.length(); i++) {
                    JSONObject o = q.optJSONObject(i);
                    if (o == null || bvid == null || !bvid.equals(o.optString("bvid"))) continue;
                    int done = o.optInt("done"), total = o.optInt("total");
                    String st0 = o.optString("status");
                    double pct = "ready".equals(st0) ? 100.0
                            : (total > 0 ? Math.min(99.99, 100.0 * done / total) : 0);
                    JSONObject e = new JSONObject();
                    int pg = o.optInt("page");
                    e.put("p", pg);
                    e.put("s", st0);
                    e.put("c", pct);
                    out.put(e);
                    seen.add(pg);
                }
                /* 队列里没有、但轨文件已经存在的集，直接算「100% 已完成」 */
                for (Integer p : SubsStore.trackPages(MainActivity.this, bvid)) {
                    if (seen.contains(p)) continue;
                    JSONObject e = new JSONObject();
                    e.put("p", p).put("s", "ready").put("c", 100);
                    out.put(e);
                }
            } catch (Throwable ignored) { }
            return out.toString();
        }

        /** 全库队列快照（一次桥调用）：[{b,p,s,c}]，页面自己按行建 map。
            原来心跳每 0.4 秒按行调 subsQueue：30 行 = 30 次磁盘读 + 30 次目录扫描，
            还和识别线程的写盘抢锁，播放/字幕/滑动全被拖住。这里一次取全量，
            语义与 subsQueue 对齐：有轨文件但队列没记录的集也算 ready。 */
        @JavascriptInterface
        public String subsQueueSnap() {
            JSONArray out = new JSONArray();
            try {
                java.util.HashSet<String> seen = new java.util.HashSet<>();
                JSONArray q = SubsStore.queue(MainActivity.this);
                for (int i = 0; i < q.length(); i++) {
                    JSONObject o = q.optJSONObject(i);
                    if (o == null) continue;
                    String b = o.optString("bvid");
                    int pg = o.optInt("page");
                    int done = o.optInt("done"), total = o.optInt("total");
                    String st0 = o.optString("status");
                    double pct = "ready".equals(st0) ? 100.0
                            : (total > 0 ? Math.min(99.99, 100.0 * done / total) : 0);
                    JSONObject e = new JSONObject();
                    e.put("b", b).put("p", pg).put("s", st0).put("c", pct);
                    out.put(e);
                    seen.add(b + "-" + pg);
                }
                File[] fs = SubsStore.dir(MainActivity.this).listFiles();
                if (fs != null) {
                    for (File f : fs) {
                        String n = f.getName();
                        if (!n.endsWith(".json") || n.endsWith(".part.json") || n.endsWith("-official.json")) continue;
                        String key = n.substring(0, n.length() - ".json".length());
                        if (seen.contains(key)) continue;
                        int dash = key.lastIndexOf('-');
                        if (dash <= 0) continue;
                        try {
                            JSONObject e = new JSONObject();
                            e.put("b", key.substring(0, dash)).put("p", Integer.parseInt(key.substring(dash + 1)))
                             .put("s", "ready").put("c", 100);
                            out.put(e);
                            seen.add(key);
                        } catch (Throwable ignored) { }
                    }
                }
            } catch (Throwable ignored) { }
            return out.toString();
        }

        /** none | queued | running | ready | failed，外加进度百分比和队列长度。 */
        @JavascriptInterface
        public String subsState(String bvid, String pageStr) {
            JSONObject o = new JSONObject();
            try {
                int page = Integer.parseInt(pageStr.trim());
                boolean ready = SubsStore.hasTrack(MainActivity.this, bvid, page);
                JSONObject e = SubsStore.entry(MainActivity.this, bvid, page);
                String st = ready ? "ready" : (e == null ? "none" : e.optString("status", "none"));
                o.put("ok", true).put("state", st).put("pending", SubsStore.pendingCount(MainActivity.this));
                if (e != null) {
                    int done = e.optInt("done"), total = e.optInt("total");
                    o.put("done", done).put("total", total);
                    double pct = "ready".equals(st) ? 100.0
                            : (total > 0 ? Math.min(99.99, 100.0 * done / total) : 0);
                    o.put("pct", pct);
                    o.put("title", e.optString("title"));
                }
            } catch (Throwable t) {
                try { o.put("ok", false).put("err", String.valueOf(t)); } catch (Throwable ignored) { }
            }
            return o.toString();
        }

        /** 调试/迁移：把已有轨道按整句重新编排一遍（碎片合并 + 按宽度分行）。 */
        @JavascriptInterface
        public String subsRepost(String bvid, String pageStr) {
            try {
                int page = Integer.parseInt(pageStr.trim());
                String raw = SubsStore.readTrack(MainActivity.this, bvid, page);
                if (raw == null) return "{\"ok\":false,\"err\":\"no track\"}";
                JSONObject o = new JSONObject(raw);
                JSONArray segs = TrackPost.refine(o.optJSONArray("segs"));
                SubsStore.saveTrack(MainActivity.this, bvid, page, segs);
                return new JSONObject().put("ok", true).put("segs", segs.length()).toString();
            } catch (Throwable t) {
                try { return new JSONObject().put("ok", false).put("err", String.valueOf(t)).toString(); }
                catch (Throwable e) { return "{\"ok\":false}"; }
            }
        }

        /** 整条字幕轨（JSON 字符串）；没有就返回空串。 */
        @JavascriptInterface
        public String subsTrack(String bvid, String pageStr) {
            try {
                return SubsStore.readTrack(MainActivity.this, bvid, Integer.parseInt(pageStr.trim()));
            } catch (Throwable t) {
                return null;
            }
        }

        @JavascriptInterface
        public String biliStatus() {
            try {
                SharedPreferences p = getSharedPreferences(BiliLoginActivity.PREFS, MODE_PRIVATE);
                String cookie = biliCookie();
                long mid = biliMid();
                JSONObject o = new JSONObject().put("ok", true)
                        .put("bound", !cookie.isEmpty() && mid > 0)
                        .put("mid", mid)
                        .put("uname", SecurePrefs.dec(p.getString(BiliLoginActivity.PREF_UNAME, "")))
                        .put("face", SecurePrefs.dec(p.getString(BiliLoginActivity.PREF_FACE, "")))
                        .put("loginAt", p.getLong(BiliLoginActivity.PREF_LOGIN_AT, 0L));
                return o.toString();
            } catch (Exception e) {
                return biliErr(readable(e));
            }
        }

        /** 打开 B 站网页登录页；结果在 onActivityResult 里回填页面。 */
        @JavascriptInterface
        public void biliLogin() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    startActivityForResult(new Intent(MainActivity.this, BiliLoginSheetActivity.class), REQ_BILI);
                }
            });
        }

        /** 退出绑定：清会话 + 立即回收所有播放编号，页面随后会拿到空状态。 */
        @JavascriptInterface
        public void biliLogout() {
            getSharedPreferences(BiliLoginActivity.PREFS, MODE_PRIVATE).edit().clear().apply();
            BiliStream.revokeAll();
            BiliStream.stop();
            /* prepare 缓存里的 src 票刚被 revokeAll 回收，且键不含账号维度：
               不清的话换号后 5min 内会命中旧缓存 → 播放器 404 / 拿到上一账号的清晰度。 */
            synchronized (PREPARE_CACHE) {
                PREPARE_CACHE.clear();
                PREPARING.clear();
            }
            js("window.onBiliLogout&&window.onBiliLogout()");
        }

        /** 列收藏夹（只读）。 */
        @JavascriptInterface
        public String biliFolders() {
            String cookie = biliCookie();
            if (cookie.isEmpty()) return biliErr("还没绑定哔哩哔哩");
            try {
                JSONArray arr = BiliWeb.folders(cookie, biliMid());
                return new JSONObject().put("ok", true).put("folders", arr).toString();
            } catch (BiliWeb.ApiError e) {
                return biliErr(e.getMessage());
            } catch (Exception e) {
                return biliErr(readable(e));
            }
        }

        /** 异步版 biliFolders：网络在后台线程跑，结果用 biliFoldersCb 回给页面。
            同步版会让 JS 线程在进收藏页时整整阻塞一个网络往返，骨架屏冻住、返回键按不动。 */
        @JavascriptInterface
        public void biliFoldersAsync(String token) {
            final String t0 = token == null ? "" : token.trim();
            if (t0.isEmpty() || t0.length() > 40) return;
            final String cookie = biliCookie();
            if (cookie.isEmpty()) { sendFolders(t0, biliErr("还没绑定哔哩哔哩")); return; }
            final long mid = biliMid();
            new Thread(new Runnable() {
                @Override public void run() {
                    String out;
                    try {
                        JSONArray arr = BiliWeb.folders(cookie, mid);
                        out = new JSONObject().put("ok", true).put("folders", arr).toString();
                    } catch (BiliWeb.ApiError e) {
                        out = biliErr(e.getMessage());
                    } catch (Exception e) {
                        out = biliErr(readable(e));
                    } catch (Throwable e) {
                        out = biliErr(e.toString());
                    }
                    sendFolders(t0, out);
                }
            }, "bili-folders").start();
        }

        private void sendFolders(String token, String json) {
            try {
                MainActivity.pushJs("window.biliFoldersCb&&biliFoldersCb("
                        + JSONObject.quote(token) + "," + JSONObject.quote(json) + ")");
            } catch (Throwable ignored) { }
        }

        /** 列某个收藏夹里的视频（只读分页）。 */
        @JavascriptInterface
        public String biliItems(String fid, String pn) {
            String bad = BridgeGuard.biliFid(fid);
            if (bad != null) return biliErr(bad);
            int page;
            try {
                page = Integer.parseInt(pn == null ? "" : pn.trim());
            } catch (Exception e) {
                return biliErr("页码不是数字");
            }
            bad = BridgeGuard.biliPn(page);
            if (bad != null) return biliErr(bad);
            String cookie = biliCookie();
            if (cookie.isEmpty()) return biliErr("还没绑定哔哩哔哩");
            try {
                JSONObject r = BiliWeb.items(cookie, Long.parseLong(fid.trim()), page);
                return new JSONObject().put("ok", true)
                        .put("list", r.getJSONArray("list"))
                        .put("hasMore", r.getBoolean("hasMore")).toString();
            } catch (BiliWeb.ApiError e) {
                return biliErr(e.getMessage());
            } catch (Exception e) {
                return biliErr(readable(e));
            }
        }

        /** 异步版 biliItems：网络在后台线程跑，结果用 evaluateJavascript 回调给页面。
            同步桥会让 WebView 的 JS 线程在「打开收藏夹」「下拉加载更多」时整整阻塞
            一个网络往返，表现就是点进去没反应、要等一下列表才出来。 */
        @JavascriptInterface
        public void biliItemsAsync(String fid, String pn, String token) {
            final String f0 = fid == null ? "" : fid.trim();
            final String p0 = pn == null ? "" : pn.trim();
            final String t0 = token == null ? "" : token.trim();
            if (t0.isEmpty() || t0.length() > 40) return;
            if (BridgeGuard.biliFid(f0) != null) { sendItems(t0, biliErr("收藏夹参数不对")); return; }
            final int page;
            try {
                page = Integer.parseInt(p0);
            } catch (Exception e) {
                sendItems(t0, biliErr("页码不是数字"));
                return;
            }
            if (BridgeGuard.biliPn(page) != null) { sendItems(t0, biliErr("页码超出范围")); return; }
            final String cookie = biliCookie();
            if (cookie.isEmpty()) { sendItems(t0, biliErr("还没绑定哔哩哔哩")); return; }
            new Thread(new Runnable() {
                @Override public void run() {
                    String out;
                    try {
                        JSONObject r = BiliWeb.items(cookie, Long.parseLong(f0), page);
                        out = new JSONObject().put("ok", true)
                                .put("list", r.getJSONArray("list"))
                                .put("hasMore", r.getBoolean("hasMore")).toString();
                    } catch (BiliWeb.ApiError e) {
                        out = biliErr(e.getMessage());
                    } catch (Exception e) {
                        out = biliErr(readable(e));
                    } catch (Throwable e) {
                        out = biliErr(e.toString());
                    }
                    sendItems(t0, out);
                }
            }, "bili-items").start();
        }

        private void sendItems(String token, String json) {
            try {
                MainActivity.pushJs("window.biliItemsCb&&biliItemsCb("
                        + JSONObject.quote(token) + "," + JSONObject.quote(json) + ")");
            } catch (Throwable ignored) { }
        }

        /* ==================== 抖音收藏（页内 fetch 传输） ==================== */

        @JavascriptInterface
        public String dyStatus() {
            try {
                SharedPreferences p = getSharedPreferences(DouyinLoginActivity.PREFS, MODE_PRIVATE);
                String cookie = dyCookie();
                long uid = dyUid();
                /* 绑定只认会话：收藏请求要的是 sessionid，uid/昵称只用于展示。
                   以前要求 uid>0，profile 接口一抖动就会「明明登录了却显示未绑定」。 */
                if (!cookie.isEmpty() && uid <= 0) dyFillProfile();
                return new JSONObject().put("ok", true)
                        .put("bound", !cookie.isEmpty())
                        .put("uid", uid)
                        .put("nick", SecurePrefs.dec(p.getString(DouyinLoginActivity.PREF_NICK, "")))
                        .put("avatar", SecurePrefs.dec(p.getString(DouyinLoginActivity.PREF_AVATAR, "")))
                        .put("loginAt", p.getLong(DouyinLoginActivity.PREF_LOGIN_AT, 0L)).toString();
            } catch (Exception e) {
                return biliErr(readable(e));
            }
        }

        /** 页面按上次来源（gime.video.src==="dy"）主动要预热才预热，见 app-chat.js 末尾。 */
        @JavascriptInterface
        public void dyPrewarm() {
            runOnUiThread(new Runnable() {
                @Override public void run() { prewarmDyWorker(); }
            });
        }

        /**
         * 绑定后账号信息缺失时补一次：uid 为 0 / 昵称空时用 Worker（签名齐全）问 profile/self。
         *
         * <p>为什么要在原生补：登录浮层里的 {@code probe()} 跑在 passport 登录页上下文中，
         * profile 请求偶尔拿不到回执（2026-11-27 真机：登录成功但 uid=0，卡片显示成「抖音账号」）。
         * Worker 停在 douyin.com 首页，签名链完整，同一个 cookie 问一次基本必成。
         * 补到之后推 {@code onDyLogin} 让页面重读 dyStatus，昵称头像就位。
         */
        private void dyFillProfile() {
            if (dyProfileAsking) return;
            dyProfileAsking = true;
            String tok = "PF" + SystemClock.uptimeMillis();
            dyWorker().fetch(tok, DouyinWeb.profileUrl(), "GET", null, new DouyinWorker.Callback() {
                @Override public void onResult(String t, String raw) {
                    dyProfileAsking = false;
                    try {
                        JSONObject prof = DouyinWeb.profileOf(DouyinWeb.dataOf(raw));
                        long uid = prof.optLong("uid");
                        String nick = prof.optString("nickname");
                        String av = prof.optString("avatar");
                        SharedPreferences.Editor e =
                                getSharedPreferences(DouyinLoginActivity.PREFS, MODE_PRIVATE).edit();
                        if (uid > 0) e.putLong("uid", uid);
                        if (nick != null && !nick.isEmpty()) {
                            e.putString(DouyinLoginActivity.PREF_NICK, SecurePrefs.enc(nick));
                        }
                        if (av != null && !av.isEmpty()) {
                            e.putString(DouyinLoginActivity.PREF_AVATAR, SecurePrefs.enc(av));
                        }
                        e.apply();
                        android.util.Log.i("DyWorker", "profile filled uid=" + uid + " nick=" + nick);
                        js("window.onDyLogin&&window.onDyLogin(true," + quote("已绑定") + ")");
                    } catch (Throwable ignored) { }
                }
            });
        }

        @JavascriptInterface
        public void dyLogin() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    startActivityForResult(new Intent(MainActivity.this, DouyinLoginActivity.class), REQ_DY);
                }
            });
        }

        @JavascriptInterface
        public void dyLogout() {
            getSharedPreferences(DouyinLoginActivity.PREFS, MODE_PRIVATE).edit().clear().apply();
            if (dyWorker != null) { dyWorker.destroy(); dyWorker = null; }
            BiliStream.revokeDy();
            clearDyWebCookies();
            js("window.onDyLogout&&window.onDyLogout()");
        }

        /** 退绑只清「登录态」，保留「设备指纹」。
         *
         * <p>为什么不能全清（2026-11-27 真机反馈）：之前这里把所有 douyin cookie 逐名过期，
         * 结果每次解绑后重登，抖音都当成一台全新设备，必然再走一遍人机验证。设备识别靠的
         * 是 ttwid / s_v_web_id / UIFID / msToken / __ac_nonce / odin_tt 这一组，它们与账号
         * 无关、跨会话沿用才是「这台手机登录过」的证据；清掉它们等于自废设备信任。
         *
         * <p>但登录态必须真清：留着 sessionid 的话，登录浮层会把 cookie 轮换误判成
         * 「新登录」自动绑回旧账号，登录页根本摆不出来。所以白名单保留设备指纹，
         * 其余（sessionid / sid_* / uid_tt* / passport_* / sso_* 等）一律过期，
         * host-only 与 .douyin.com 域两种都覆盖；不动 B 站的 cookie。名单见
         * {@link DyCookiePolicy}（纯 Java，桌面侧有单测）。 */
        private void clearDyWebCookies() {
            try {
                android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                String c = cm.getCookie(DouyinWeb.SITE);
                if (c != null) {
                    for (String part : c.split(";")) {
                        String s = part.trim();
                        int eq = s.indexOf('=');
                        String name = eq > 0 ? s.substring(0, eq) : s;
                        if (name.isEmpty() || DyCookiePolicy.keep(name)) continue;
                        String dead = name + "=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/";
                        cm.setCookie("https://www.douyin.com", dead);
                        cm.setCookie("https://douyin.com", dead);
                        cm.setCookie("https://www.douyin.com", dead + "; Domain=.douyin.com");
                        cm.setCookie("https://passport.douyin.com", dead);
                    }
                }
                cm.flush();
                android.util.Log.i("DyWorker", "logout: 清登录态，保留设备指纹");
            } catch (Throwable ignored) { }
        }

        /** 收藏夹列表（异步）。 */
        @JavascriptInterface
        public void dyCollectsAsync(String cursorStr, String token) {
            final String t0 = token == null ? "" : token.trim();
            if (!BridgeGuard.okId(t0)) return;
            final long cursor = parseCursor(cursorStr);
            if (BridgeGuard.dyCursor(cursor) != null) { dySend(t0, "dyCollectsCb", biliErr("游标不对")); return; }
            if (dyCookie().isEmpty()) { dySend(t0, "dyCollectsCb", biliErr("还没绑定抖音")); return; }
            dyFetchSwap(t0, DouyinWeb.collectsUrl(cursor, DouyinWeb.COUNT), "GET", "dyCollectsCb", new DyParse() {
                @Override public String parse(String raw) throws Exception {
                    JSONObject r = DouyinWeb.collectsOf(DouyinWeb.dataOf(raw));
                    android.util.Log.i("DyWorker", "folders=" + r.optJSONArray("folders"));
                    return new JSONObject().put("ok", true)
                            .put("folders", r.getJSONArray("folders"))
                            .put("hasMore", r.getBoolean("hasMore"))
                            .put("cursor", r.getLong("cursor")).toString();
                }
            });
        }

        /** 收藏条目（异步）。folderId="all" 走全部收藏，否则走指定收藏夹。 */
        @JavascriptInterface
        public void dyItemsAsync(String folderId, String cursorStr, String token) {            final String t0 = token == null ? "" : token.trim();
            if (!BridgeGuard.okId(t0)) return;
            final String f0 = folderId == null ? "" : folderId.trim();
            final long cursor = parseCursor(cursorStr);
            if (BridgeGuard.dyCursor(cursor) != null) { dySend(t0, "dyItemsCb", biliErr("游标不对")); return; }
            String url, method;
            if ("all".equals(f0) || f0.isEmpty()) {
                url = DouyinWeb.collectionUrl(cursor, DouyinWeb.COUNT);
                method = "POST";
            } else {
                if (BridgeGuard.dyId(f0) != null) { dySend(t0, "dyItemsCb", biliErr("收藏夹参数不对")); return; }
                url = DouyinWeb.collectsVideoUrl(f0, cursor, DouyinWeb.COUNT);
                /* 收藏夹内容只认 GET：POST 会被网关回 "Unsupported path(Janus)"。 */
                method = "GET";
            }
            if (dyCookie().isEmpty()) { dySend(t0, "dyItemsCb", biliErr("还没绑定抖音")); return; }
            dyFetchSwap(t0, url, method, "dyItemsCb", new DyParse() {
                @Override public String parse(String raw) throws Exception {
                    JSONObject root = DouyinWeb.dataOf(raw);
                    JSONObject r = DouyinWeb.itemsOf(root);
                    /* 列表返回里本来就带每条的 play_addr：顺手存进原生短缓存，
                       点这条作品时就不用再发一次详情接口（省 0.7~2.4 秒）。
                       直链只留在原生侧，页面拿到的还是只有回环编号。 */
                    JSONArray arr = root.optJSONArray("aweme_list");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject a = arr.optJSONObject(i);
                            if (a == null) continue;
                            String id = a.optString("aweme_id");
                            if (id.isEmpty()) continue;
                            JSONObject play = DouyinWeb.playOf(a);
                            if (!play.optString("url", "").isEmpty()) dyPlayPut(id, play);
                        }
                    }
                    return new JSONObject().put("ok", true)
                            .put("list", r.getJSONArray("list"))
                            .put("hasMore", r.getBoolean("hasMore"))
                            .put("cursor", r.getLong("cursor")).toString();
                }
            });
        }

        /** 我收藏的合集（异步）。 */
        @JavascriptInterface
        public void dyMixesAsync(String cursorStr, String token) {
            final String t0 = token == null ? "" : token.trim();
            if (!BridgeGuard.okId(t0)) return;
            final long cursor = parseCursor(cursorStr);
            if (BridgeGuard.dyCursor(cursor) != null) { dySend(t0, "dyMixesCb", biliErr("游标不对")); return; }
            if (dyCookie().isEmpty()) { dySend(t0, "dyMixesCb", biliErr("还没绑定抖音")); return; }
            dyFetchEither(t0, DouyinWeb.mixListUrl(cursor, DouyinWeb.COUNT), "dyMixesCb", new DyParse() {
                @Override public String parse(String raw) throws Exception {
                    JSONObject r = DouyinWeb.mixesOf(DouyinWeb.dataOf(raw));
                    return new JSONObject().put("ok", true)
                            .put("mixes", r.getJSONArray("mixes"))
                            .put("hasMore", r.getBoolean("hasMore"))
                            .put("cursor", r.getLong("cursor")).toString();
                }
            });
        }

        /** 页面离开合集 / 换来源：把 Worker 里还没回来的取页请求取消掉（一页 1.4MB，走了就别再下）。 */
        @JavascriptInterface
        public void dyCancelMix() {
            DouyinWorker w = dyWorker;
            if (w != null) w.abortAll();
        }

        /** 合集里的作品（异步）：形状与收藏条目一致，页面复用同一套列表与连播。 */
        @JavascriptInterface
        public void dyMixItemsAsync(String mixId, String cursorStr, String token) {
            final String t0 = token == null ? "" : token.trim();
            if (!BridgeGuard.okId(t0)) return;
            final String id0 = mixId == null ? "" : mixId.trim();
            if (BridgeGuard.mixId(id0) != null) { dySend(t0, "dyMixItemsCb", biliErr("合集参数不对")); return; }
            final long cursor = parseCursor(cursorStr);
            if (BridgeGuard.dyCursor(cursor) != null) { dySend(t0, "dyMixItemsCb", biliErr("游标不对")); return; }
            if (dyCookie().isEmpty()) { dySend(t0, "dyMixItemsCb", biliErr("还没绑定抖音")); return; }
            dyFetchEither(t0, DouyinWeb.mixAwemeUrl(id0, cursor, DouyinWeb.MIX_PAGE), "dyMixItemsCb", new DyParse() {
                @Override public String parse(String raw) throws Exception {
                    JSONObject root = DouyinWeb.dataOf(raw);
                    JSONObject r = DouyinWeb.itemsOf(root);
                    /* 合集返回里也带 play_addr：顺手入短缓存，点开即可秒播 */
                    JSONArray arr = root.optJSONArray("aweme_list");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject a = arr.optJSONObject(i);
                            if (a == null) continue;
                            String id = a.optString("aweme_id");
                            if (id.isEmpty()) continue;
                            JSONObject play = DouyinWeb.playOf(a);
                            if (!play.optString("url", "").isEmpty()) dyPlayPut(id, play);
                        }
                    }
                    return new JSONObject().put("ok", true)
                            .put("list", r.getJSONArray("list"))
                            .put("hasMore", r.getBoolean("hasMore"))
                            .put("cursor", r.getLong("cursor")).toString();
                }
            });
        }

        /**
         * 先用 GET 发，失败时换 POST 再试一次。
         *
         * <p>两类失败都值得换：① 方法不对——{@code listcollection} 这一族路由的方法在抖音不同
         * 版本上不一致（全部收藏是 POST，收藏的合集按 GET），上游会回「Unsupported path」/405；
         * ② 签名不够——「合集内作品」{@code mix/aweme} 的校验比列表更严，GET 不带 secsdk 的
         * csrf 头会直接回 {@code Blocked by ArgusSecurityPlugin Sign Invalid}（2026-11-27 真机实测），
         * 而 POST 会带上 {@code x-secsdk-csrf-token}（见 {@link DyFetchScript}）。
         *
         * <p>只在第一次失败时换一次，不做无限重试：连续被风控时继续补发只会让触发率更高。
         */
        private void dyFetchEither(final String token, final String url, final String cbName,
                                   final DyParse parser) {
            dyFetchAs(token, url, "GET", cbName, parser, 0);
        }

        /** 已知首选方法的接口（全部收藏走 POST、收藏夹内容走 GET）：失败后按同一套阶梯重试。 */
        private void dyFetchSwap(final String token, final String url, final String method,
                                 final String cbName, final DyParse parser) {
            dyFetchAs(token, url, method, cbName, parser, 0);
        }

        /**
         * 发一次请求；失败按 {@code stage} 阶梯重试，最多三次。
         *
         * <p>阶梯的由来（2026-11-27 真机连测）：风控签名是<b>偶发</b>的，不是方法不对——
         * 同一请求失败后立刻换方法也照样被拒，隔 1 秒原方法重发却直接成功。所以顺序是：
         * <ol>
         *   <li>stage 0 失败（方法类 / 签名类错误）→ 等 1.2 秒，<b>同一方法</b>再发一次
         *       （页内钩子会重新算 a_bogus / csrf）；</li>
         *   <li>stage 1 仍失败 → 换另一个方法发一次（POST 带 {@code x-secsdk-csrf-token}）；</li>
         *   <li>stage 2 仍失败 → 老实把错误交给页面，不再补发。连续被拒时继续硬刷只会抬高触发率。</li>
         * </ol>
         */
        private void dyFetchAs(final String token, final String url, final String method,
                               final String cbName, final DyParse parser, final int stage) {
            dyFetchStage(token, url, method, null, cbName, parser, stage);
        }

        /** 失败判据：这一单是「方法/签名」类还是「网络抖了一下」类。 */
        private static boolean dyMethodish(String msg) {
            return msg.contains("Unsupported path") || msg.contains("Method Not Allowed")
                    || msg.contains("405") || msg.contains("Sign Invalid")
                    || msg.contains("Signature");
        }

        /** 超时（25s 看门狗）、空回包、连接被掐：都是「重发一次就好了」的偶发。 */
        private static boolean dyTransientErr(String raw, String msg) {
            String r = raw == null ? "" : raw;
            if (r.isEmpty()) return true;
            if (r.contains("\"status_code\":-1") || r.contains("fetch timeout")) return true;
            return msg.contains("timeout") || msg.contains("Timeout")
                    || msg.contains("网络") || msg.contains("连接")
                    || msg.contains("End of input") || msg.contains("空");
        }

        /**
         * 抖音链路失败留证。这一档必须有：偶发报错如果只进了一次 toast，
         * 用户复现不出来、我们也永远查不到是哪一次、被谁拦的。
         * 追加到 {@code files/dy-err.txt}（只留最近 12KB），含时间、接口、方法、
         * 阶梯、错误原文、目标（去掉 query 只留路径，直链参数可能含签名不外泄）。
         */
        private void dyDiag(String cb, String method, int stage, String msg, String url) {
            try {
                String p = url == null ? "" : url;
                int q = p.indexOf('?');
                p = q > 0 ? p.substring(0, q) : p;
                if (p.length() > 100) p = p.substring(0, 100);
                String line = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                        java.util.Locale.US).format(new java.util.Date())
                        + " cb=" + cb + " m=" + method + " st=" + stage
                        + " err=" + (msg == null ? "(null)" : msg.replace('\n', ' '))
                        + " url=" + p + "\n";
                final String text = line;
                dyIo.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            File f = new File(getFilesDir(), "dy-err.txt");
                            long sz = f.length();
                            if (sz > 12 * 1024) {   /* 超了就从尾巴重建，别让它无限长 */
                                String all = new String(dyReadAll(f), "UTF-8");
                                int cut = all.length() > 2048 ? all.length() - 2048 : 0;
                                int nl = all.indexOf('\n', cut);
                                all = nl >= 0 ? all.substring(nl + 1) : all;
                                FileOutputStream fo = new FileOutputStream(f, false);
                                fo.write(all.getBytes("UTF-8"));
                                fo.close();
                            }
                            FileOutputStream fo = new FileOutputStream(f, true);
                            fo.write(text.getBytes("UTF-8"));
                            fo.close();
                        } catch (Throwable ignored) { }
                    }
                });
            } catch (Throwable ignored) { }
        }

        /**
         * 抖音请求的最终入口。阶梯与判据：
         * <ol>
         *   <li>方法/签名类（Sign Invalid、405、Unsupported path）→ 等 1.2s 原方法重发
         *       （页内钩子会重算 a_bogus）；仍失败换另一个方法（POST 带 csrf）；</li>
         *   <li><b>网络类</b>（25s 看门狗超时、空回包、连接被掐）以前<b>一次都不重试</b>，
         *       直接把「读取失败」甩给页面 —— 这就是「偶尔报一次错」的最大来源。
         *       现在同样按 1.2s → 2.4s 退避原方法重发，最多两轮；</li>
         *   <li>三次都失败才把错误交给页面，并留证。</li>
         * </ol>
         */
        private void dyFetchStage(final String token, final String url, final String method,
                                  final String body, final String cbName,
                                  final DyParse parser, final int stage) {
            android.util.Log.i("DyWorker", "req " + cbName + " " + method + " stage=" + stage + " " + url);
            dyWorker().fetch(token, url, method, body, new DouyinWorker.Callback() {
                @Override public void onResult(String tok, String raw) {
                    String out = null;
                    Exception err = null;
                    try { out = parser.parse(raw); } catch (Exception e) { err = e; }
                    String msg = err == null || err.getMessage() == null ? "" : err.getMessage();
                    if (err != null) {
                        boolean meth = dyMethodish(msg);
                        boolean trans = dyTransientErr(raw, msg);
                        if (stage < 2 && (meth || trans)) {
                            /* 方法类第二轮才换方法；网络类重发同一方法就够（换方法解决不了断连） */
                            final String nextMethod = (stage == 1 && meth)
                                    ? ("GET".equals(method) ? "POST" : "GET") : method;
                            final long delay = stage == 0 ? 1200L : 2400L;
                            dyDiag(cbName, method, stage, msg, url);
                            android.util.Log.i("DyWorker", "retry " + nextMethod + " " + cbName
                                    + " stage=" + (stage + 1) + " after=" + delay + "ms: " + msg);
                            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                                    new Runnable() {
                                        @Override public void run() {
                                            dyFetchStage(tok, url, nextMethod, body, cbName, parser, stage + 1);
                                        }
                                    }, delay);
                            return;
                        }
                    }
                    if (out == null) {
                        dyDiag(cbName, method, stage, msg.isEmpty() ? "final-fail" : msg, url);
                        if (err instanceof DouyinWeb.ApiError) {
                            out = biliErr(dyReadable(err));
                        } else if (err != null) {
                            android.util.Log.e("DyWorker", "parse-fail " + cbName + " ex=" + err
                                    + " raw=" + (raw == null ? "null"
                                    : raw.length() > 240 ? raw.substring(0, 240) : raw));
                            out = biliErr(dyReadable(err));
                        } else {
                            out = biliErr("抖音没给出数据");
                        }
                    }
                    dySend(tok, cbName, out);
                }
            });
        }

        /**
         * 把抖音这一路的原始异常翻成人话。原来直接 {@link #readable} 兜底，
         * 页面上就会出现「TypeError: Failed to fetch (-1)」这种谁也不想看的字。
         */
        private static String dyReadable(Exception e) {
            String m = e == null ? "" : String.valueOf(e.getMessage());
            if (m.contains("Failed to fetch") || m.contains("net::") || m.contains("Network")
                    || m.contains("ECONN")) {
                return "连不上抖音（网络断了或请求被掐断）";
            }
            if (m.contains("fetch timeout")) return "抖音 25 秒没回应";
            if (m.contains("End of input") || m.contains("Unexpected end")) {
                return "抖音返回了空数据";
            }
            if (m.contains("Failed to fetch") || m.contains("Unable to resolve host")) {
                return "连不上抖音，检查一下网络";
            }
            return readable(e);
        }

        private static byte[] dyReadAll(File f) throws IOException {
            FileInputStream in = new FileInputStream(f);
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return bos.toByteArray();
            } finally {
                try { in.close(); } catch (IOException ignored) { }
            }
        }

        /* —— 抖音播放地址短缓存（对齐 B 站 PREPARE_CACHE 的思路）——
           列表页刚取回的 play_addr 最新鲜；TTL 收在 10 分钟，远小于直链自身的
           有效期，过期就回落详情接口，不会拿旧地址硬播。
           落一份到 files/dy-play.json：进程被系统杀掉重开后，10 分钟内的片子
           仍然秒开，不用再走一遍签名 + 详情的 300~500ms。 */
        private static final int DY_PLAY_MAX = 32;
        private static final long DY_PLAY_TTL_MS = 10 * 60 * 1000L;
        private static final String DY_PLAY_FILE = "dy-play.json";
        private static volatile boolean dyPlayLoaded = false;
        /** 抖音失败留证与播放地址落盘共用的单线程：不占主线程，也不跟识别线程抢盘。 */
        private static final ExecutorService dyIo = Executors.newSingleThreadExecutor();
        private static final LinkedHashMap<String, String[]> DY_PLAY =
                new LinkedHashMap<String, String[]>(16, 0.75f, true) {
                    @Override protected boolean removeEldestEntry(Map.Entry<String, String[]> e) {
                        return size() > DY_PLAY_MAX;
                    }
                };

        /** 首次用到缓存时把上次进程留下的那份读进来（只读一次，损坏就整份丢弃）。 */
        private static void dyPlayLoadOnce() {
            if (dyPlayLoaded) return;
            synchronized (DY_PLAY) {
                if (dyPlayLoaded) return;
                dyPlayLoaded = true;
            }
            File dir = filesRoot;
            if (dir == null) return;
            try {
                File f = new File(dir, DY_PLAY_FILE);
                if (!f.isFile() || f.length() <= 0 || f.length() > 256 * 1024) return;
                String text = new String(dyReadAll(f), "UTF-8");
                JSONArray arr = new JSONArray(text);
                long now = System.currentTimeMillis();
                synchronized (DY_PLAY) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String id = o.optString("id", "");
                        String play = o.optString("play", "");
                        long ts = o.optLong("ts", 0);
                        if (id.isEmpty() || play.isEmpty()) continue;
                        if (now - ts > DY_PLAY_TTL_MS || ts > now) continue;
                        DY_PLAY.put(id, new String[]{ play, String.valueOf(ts) });
                    }
                }
            } catch (Throwable ignored) { }
        }

        /** 整表覆盖写（表最多 32 条，一次几 KB，摊到单线程写盘没压力）。 */
        private static void dyPlayFlush() {
            final File dir = filesRoot;
            if (dir == null) return;
            final String text;
            synchronized (DY_PLAY) {
                JSONArray arr = new JSONArray();
                for (Map.Entry<String, String[]> e : DY_PLAY.entrySet()) {
                    try {
                        JSONObject o = new JSONObject();
                        o.put("id", e.getKey());
                        o.put("ts", Long.parseLong(e.getValue()[1]));
                        o.put("play", e.getValue()[0]);
                        arr.put(o);
                    } catch (Throwable ignored) { }
                }
                text = arr.toString();
            }
            dyIo.execute(new Runnable() {
                @Override public void run() {
                    File tmp = new File(dir, DY_PLAY_FILE + ".tmp");
                    File dst = new File(dir, DY_PLAY_FILE);
                    try {
                        FileOutputStream fo = new FileOutputStream(tmp, false);
                        try { fo.write(text.getBytes("UTF-8")); } finally { fo.close(); }
                        if (!tmp.renameTo(dst)) {
                            /* 少数机型 rename 覆盖会失败：退回删旧再改名 */
                            dst.delete();
                            tmp.renameTo(dst);
                        }
                    } catch (Throwable ignored) {
                        try { tmp.delete(); } catch (Throwable ignored2) { }
                    }
                }
            });
        }

        private static void dyPlayPut(String id, JSONObject play) {
            if (id == null || id.isEmpty() || play == null) return;
            dyPlayLoadOnce();
            synchronized (DY_PLAY) {
                DY_PLAY.put(id, new String[]{ play.toString(), String.valueOf(System.currentTimeMillis()) });
            }
            dyPlayFlush();
        }

        private static JSONObject dyPlayGet(String id) {
            dyPlayLoadOnce();
            synchronized (DY_PLAY) {
                String[] v = DY_PLAY.get(id);
                if (v == null) return null;
                try {
                    if (System.currentTimeMillis() - Long.parseLong(v[1]) > DY_PLAY_TTL_MS) {
                        DY_PLAY.remove(id);
                        return null;
                    }
                    return new JSONObject(v[0]);
                } catch (Exception e) {
                    DY_PLAY.remove(id);
                    return null;
                }
            }
        }

        /** play 里的备用 CDN 列表（url_list 全量），交给回环代理做节点退避。 */
        private static String[] dyAlts(JSONObject play) {
            if (play == null) return null;
            JSONArray arr = play.optJSONArray("urls");
            if (arr == null || arr.length() == 0) return null;
            String[] out = new String[arr.length()];
            for (int i = 0; i < arr.length(); i++) out[i] = arr.optString(i, "");
            return out;
        }

        /** 准备播放（异步）：详情 → play_addr → 回环编号。页面只拿到 src。 */
        @JavascriptInterface
        public void dyPrepareAsync(String awemeId, String token) {
            dyPrepare(awemeId, token, false);
        }

        /**
         * 强制重新取址：跳过 list 短缓存。
         *
         * <p>暂停久了再播、或拖回旧位置时，短缓存里那个直链可能已经到期（CDN 回 403），
         * 页面重试如果还走 {@link #dyPrepareAsync} 就会一直拿到同一个失效地址 ——
         * 表现就是「点了重试还是转圈 / 播放失败」。这条口子只给失败重试用。
         */
        @JavascriptInterface
        public void dyPrepareAsyncForce(String awemeId, String token) {
            dyPrepare(awemeId, token, true);
        }

        private void dyPrepare(String awemeId, String token, boolean force) {
            final String t0 = token == null ? "" : token.trim();
            if (!BridgeGuard.okId(t0)) return;
            final String id0 = awemeId == null ? "" : awemeId.trim();
            if (BridgeGuard.dyId(id0) != null) { dySend(t0, "dyPrepareCb", biliErr("作品 id 不对")); return; }
            if (dyCookie().isEmpty()) { dySend(t0, "dyPrepareCb", biliErr("还没绑定抖音")); return; }
            /* 列表短缓存命中：直接换回环票，免一次详情接口（点作品秒开）。
               force（失败重试）时跳过：缓存里那份很可能就是刚失败的那个过期直链。 */
            JSONObject hit = force ? null : dyPlayGet(id0);
            if (hit != null && !hit.optString("url", "").isEmpty()) {
                try {
                    String src = BiliStream.issue(hit.optString("url"), "dy", dyAlts(hit));
                    android.util.Log.i("DyWorker", "prep-hit " + id0);
                    dySend(t0, "dyPrepareCb", new JSONObject().put("ok", true)
                            .put("src", src)
                            .put("id", id0)
                            .put("title", hit.optString("title"))
                            .put("duration", hit.optLong("duration"))
                            .put("width", hit.optInt("width"))
                            .put("height", hit.optInt("height"))
                            .put("cover", hit.optString("cover"))
                            .put("upper", hit.optString("upper")).toString());
                    return;
                } catch (Exception ignored) { /* 换票失败就回落详情接口 */ }
            }
            if (force) android.util.Log.i("DyWorker", "prep-force " + id0);
            dyFetch(t0, DouyinWeb.detailUrl(id0), "GET", null, "dyPrepareCb", new DyParse() {
                @Override public String parse(String raw) throws Exception {
                    JSONObject aweme = DouyinWeb.awemeOfDetail(DouyinWeb.dataOf(raw));
                    if (aweme == null) throw new DouyinWeb.ApiError(-1, "没拿到这条作品的详情");
                    JSONObject play = DouyinWeb.playOf(aweme);
                    String url = play.optString("url", "");
                    if (url.isEmpty()) throw new DouyinWeb.ApiError(-1, "这条没有可播地址（可能是图文 / 付费 / 地区限制）");
                    dyPlayPut(id0, play);
                    String src = BiliStream.issue(url, "dy", dyAlts(play));
                    return new JSONObject().put("ok", true)
                            .put("src", src)
                            .put("id", aweme.optString("aweme_id"))
                            .put("title", play.optString("title"))
                            .put("duration", play.optLong("duration"))
                            .put("width", play.optInt("width"))
                            .put("height", play.optInt("height"))
                            .put("cover", play.optString("cover"))
                            .put("upper", play.optString("upper")).toString();
                }
            });
        }

        private long parseCursor(String s) {
            try { return Long.parseLong(s == null || s.trim().isEmpty() ? "0" : s.trim()); }
            catch (Exception e) { return -1; }
        }

        private interface DyParse { String parse(String raw) throws Exception; }

        private void dyFetch(final String token, final String url, String method, String body,
                             final String cbName, final DyParse parser) {
            /* 播放取址、详情这类「一次只发一单」的请求以前完全没有重试：
               25s 看门狗超时或连接被掐 → 直接把错误甩到页面上，用户看到的就是
               「偶尔一次取播放地址失败」。走同一套阶梯，失败同样留证。 */
            dyFetchStage(token, url, method, body, cbName, parser, 0);
        }

        private void dySend(String token, String cbName, String json) {
            try {
                MainActivity.pushJs("window." + cbName + "&&" + cbName + "("
                        + JSONObject.quote(token) + "," + JSONObject.quote(json) + ")");
            } catch (Throwable ignored) { }
        }


        /* ==================== 本地视频库（独立于 B 站 / 抖音） ==================== */

        /** 列表（同步）：私有目录小 JSON + 缩略图，读盘即回，不必异步。 */
        @JavascriptInterface
        public String lvList() {
            try {
                return new JSONObject().put("ok", true)
                        .put("list", LocalVideoStore.list(MainActivity.this)).toString();
            } catch (Exception e) {
                return biliErr(readable(e));
            }
        }

        /** 打开系统文件选择器多选视频；结果经 onActivityResult → 逐条复制入库。 */
        @JavascriptInterface
        public void lvPick() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("video/*");
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        startActivityForResult(i, REQ_LV_PICK);
                    } catch (Exception e) {
                        js("window.toast&&window.toast(" + quote("打不开文件选择器") + ")");
                    }
                }
            });
        }

        /** 删除一条（同步）：媒体 + 缩略图 + 索引，并撤掉指向它的播放票。 */
        @JavascriptInterface
        public String lvDelete(String id) {
            final String id0 = id == null ? "" : id.trim();
            if (BridgeGuard.lvId(id0) != null) return biliErr("视频 id 不对");
            try {
                String path = LocalVideoStore.delete(MainActivity.this, id0);
                if (path == null) return biliErr("这条视频已经不在了");
                BiliStream.revokeLocalPath(path);
                return new JSONObject().put("ok", true).toString();
            } catch (Exception e) {
                return biliErr(readable(e));
            }
        }

        /** 准备播放（异步）：私有文件 → 回环编号。页面只拿到 src，与 B 站 / 抖音同纪律。 */
        @JavascriptInterface
        public void lvPrepareAsync(String id, String token) {
            final String t0 = token == null ? "" : token.trim();
            if (!BridgeGuard.okId(t0)) return;
            final String id0 = id == null ? "" : id.trim();
            if (BridgeGuard.lvId(id0) != null) { dySend(t0, "lvPrepareCb", biliErr("视频 id 不对")); return; }
            new Thread(new Runnable() {
                @Override public void run() {
                    String out;
                    try {
                        java.io.File f = LocalVideoStore.fileOf(MainActivity.this, id0);
                        if (f == null) throw new Exception("这条视频已经不在了");
                        JSONObject meta = LocalVideoStore.metaOf(MainActivity.this, id0);
                        String src = BiliStream.issueLocal(f.getAbsolutePath());
                        out = new JSONObject().put("ok", true)
                                .put("src", src)
                                .put("id", id0)
                                .put("title", meta == null ? "本地视频" : meta.optString("title", "本地视频"))
                                .put("duration", meta == null ? 0 : meta.optLong("duration", 0))
                                .put("cover", LocalVideoStore.thumbOf(MainActivity.this, id0))
                                .put("upper", "本地视频").toString();
                    } catch (Exception e) {
                        out = biliErr(readable(e));
                    } catch (Throwable e) {
                        out = biliErr(e.toString());
                    }
                    dySend(t0, "lvPrepareCb", out);
                }
            }).start();
        }

        /**
         * 准备播放：取分 P 的 cid → 取 playurl 直链 → 立刻换成回环编号。
         *
         * <p>返回里只有 {@code src}（{@code http://127.0.0.1:8766/bili/<hex>.mp4}），
         * 没有上游直链，也没有 cookie。页面把 src 塞进 {@code <video>} 即可，
         * 拖进度条的 Range 由 BiliStream 透传。
         */
        /* —— 播放准备结果的短缓存：切集与相邻集预取共用 ——
           同一个 bvid|page 在 10 分钟内再问，直接回上次的 JSON，省掉 view+playurl 两次 API。
           票本身 2 小时，所以缓存过期只影响「要不要重新取地址」，不影响已在播的流。
           容量 24：覆盖「列表预热前几条 + 最近播过的几条 + 相邻集预取」，互不挤掉。 */
        private static final int PREPARE_CACHE_MAX = 24;
        private static final long PREPARE_CACHE_TTL_MS = 10 * 60 * 1000L;
        private static final LinkedHashMap<String, String[]> PREPARE_CACHE =
                new LinkedHashMap<String, String[]>(PREPARE_CACHE_MAX, 0.75f, true) {
                    @Override protected boolean removeEldestEntry(Map.Entry<String, String[]> e) {
                        return size() > PREPARE_CACHE_MAX;
                    }
                };
        /** 正在预取的键：防抖，同一集被连续触发两次也只发一份请求。 */
        private static final Set<String> PREPARING = new HashSet<String>();
        /** 预取线程：单线程、低优先级、守护线程，不去抢播放和字幕的 CPU。 */
        private static ExecutorService PREFETCH;

        private static String prepareKey(String bvid, int page) { return bvid + "|" + page; }

        private static String cacheGet(String key) {
            synchronized (PREPARE_CACHE) {
                String[] v = PREPARE_CACHE.get(key);
                if (v == null) return null;
                long at = 0L;
                try { at = Long.parseLong(v[1]); } catch (Throwable ignored) { }
                if (System.currentTimeMillis() - at > PREPARE_CACHE_TTL_MS) {
                    PREPARE_CACHE.remove(key);
                    return null;
                }
                return v[0];
            }
        }

        private static void cachePut(String key, String json) {
            synchronized (PREPARE_CACHE) {
                PREPARE_CACHE.put(key, new String[]{json, Long.toString(System.currentTimeMillis())});
            }
        }

        /**
         * 预取下一集：用户在播放器里停留一下就提前把地址备好，切集时省掉两趟 API。
         * 只预取「下一集」，不预取上一集，省接口配额。
         */
        private void prefetchNext(final String bvid, int page) {
            String json = cacheGet(prepareKey(bvid, page));
            if (json == null) return;
            int pages = 0;
            try { pages = new JSONObject(json).optInt("pages", 0); } catch (Throwable ignored) { }
            if (pages > 0 && page >= pages) return;      // 已经是最后一集
            enqueuePrefetch(bvid, page + 1);
        }

        private void enqueuePrefetch(final String bvid, final int page) {
            final String key = prepareKey(bvid, page);
            if (cacheGet(key) != null) return;
            synchronized (PREPARE_CACHE) {
                if (!PREPARING.add(key)) return;          // 已在排队或正在做
            }
            if (PREFETCH == null) {
                PREFETCH = Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                    @Override public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "bili-prefetch");
                        t.setPriority(Thread.MIN_PRIORITY);
                        t.setDaemon(true);
                        return t;
                    }
                });
            }
            try {
                PREFETCH.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            String cookie = biliCookie();
                            if (cookie.isEmpty()) return;
                            /* chain=false：预取不再往下链，避免一次播放把整季都请求一遍 */
                            prepareJson(bvid, page, cookie, key, false);
                        } catch (Throwable ignored) {
                        } finally {
                            synchronized (PREPARE_CACHE) { PREPARING.remove(key); }
                        }
                    }
                });
            } catch (Throwable e) {
                synchronized (PREPARE_CACHE) { PREPARING.remove(key); }
            }
        }

        @JavascriptInterface
        public String biliPrepare(String bvid, String pageStr) {
            String bad = BridgeGuard.biliBvid(bvid);
            if (bad != null) return biliErr(bad);
            int page;
            try {
                page = Integer.parseInt(pageStr == null || pageStr.trim().isEmpty() ? "1" : pageStr.trim());
            } catch (Exception e) {
                return biliErr("分 P 不是数字");
            }
            bad = BridgeGuard.biliPage(page);
            if (bad != null) return biliErr(bad);
            String cookie = biliCookie();
            if (cookie.isEmpty()) return biliErr("还没绑定哔哩哔哩");
            String key = prepareKey(bvid, page);
            String hit = cacheGet(key);
            if (hit != null) {
                prefetchNext(bvid, page);
                return hit;
            }
            return prepareJson(bvid, page, cookie, key, true);
        }

        /** 异步版 biliPrepare：缓存命中立刻回执；未命中把 view+playurl 挪去后台线程，
            JS 线程不再被取地址冻住。同一集若正在预取，等它的结果（最多 5 秒），不重复发请求。 */
        @JavascriptInterface
        public void biliPrepareAsync(String bvid, String pageStr, String token) {
            final String t0 = token == null ? "" : token.trim();
            if (t0.isEmpty() || t0.length() > 40) return;
            String bad = BridgeGuard.biliBvid(bvid);
            if (bad != null) { sendPrepare(t0, biliErr(bad)); return; }
            final String bv0 = bvid == null ? "" : bvid.trim();
            final int page;
            try {
                page = Integer.parseInt(pageStr == null || pageStr.trim().isEmpty() ? "1" : pageStr.trim());
            } catch (Exception e) {
                sendPrepare(t0, biliErr("分 P 不是数字"));
                return;
            }
            bad = BridgeGuard.biliPage(page);
            if (bad != null) { sendPrepare(t0, biliErr(bad)); return; }
            final String key = prepareKey(bv0, page);
            String hit = cacheGet(key);
            if (hit != null) {
                android.util.Log.d("BILI_PREP", "prep-hit " + bv0 + " P" + page);
                prefetchNext(bv0, page);
                sendPrepare(t0, hit);
                return;
            }
            new Thread(new Runnable() {
                @Override public void run() {
                    String out = null;
                    boolean waiting;
                    synchronized (PREPARE_CACHE) { waiting = PREPARING.contains(key); }
                    long deadline = System.currentTimeMillis() + 5000L;
                    while (waiting && System.currentTimeMillis() < deadline) {
                        try { Thread.sleep(60L); } catch (InterruptedException ie) { break; }
                        out = cacheGet(key);
                        if (out != null) break;
                        synchronized (PREPARE_CACHE) { waiting = PREPARING.contains(key); }
                    }
                    if (out != null) {
                        android.util.Log.d("BILI_PREP", "prep-hit(wait) " + bv0 + " P" + page);
                        prefetchNext(bv0, page);
                    } else {
                        String cookie = biliCookie();
                        if (cookie.isEmpty()) out = biliErr("还没绑定哔哩哔哩");
                        else out = prepareJson(bv0, page, cookie, key, true);
                    }
                    sendPrepare(t0, out);
                }
            }, "bili-prepare").start();
        }

        private void sendPrepare(String token, String json) {
            try {
                MainActivity.pushJs("window.biliPrepareCb&&biliPrepareCb("
                        + JSONObject.quote(token) + "," + JSONObject.quote(json) + ")");
            } catch (Throwable ignored) { }
        }

        /** 页面显式请求预取（进入播放器后调用）；不阻塞 JS，失败静默。 */
        @JavascriptInterface
        public void biliPrefetch(String bvid, String pageStr) {
            if (BridgeGuard.biliBvid(bvid) != null) return;
            int page;
            try {
                page = Integer.parseInt(pageStr == null || pageStr.trim().isEmpty() ? "1" : pageStr.trim());
            } catch (Exception e) {
                return;
            }
            if (BridgeGuard.biliPage(page) != null) return;
            enqueuePrefetch(bvid, page);
        }

        /** 当前网络类型：WiFi 才让 <video preload="auto"> 提前囤，蜂窝只取元数据省流量。 */
        @JavascriptInterface
        public String netKind() {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm == null) return "unknown";
                NetworkInfo ni = cm.getActiveNetworkInfo();
                if (ni == null || !ni.isConnected()) return "none";
                int t = ni.getType();
                if (t == ConnectivityManager.TYPE_WIFI || t == ConnectivityManager.TYPE_ETHERNET) {
                    return "wifi";
                }
                return "mobile";
            } catch (Throwable e) {
                return "unknown";
            }
        }

        private String prepareJson(String bvid, int page, String cookie, String key, boolean chain) {
            try {
                long tView0 = System.currentTimeMillis();
                JSONObject v = BiliWeb.view(cookie, bvid);
                long tView1 = System.currentTimeMillis();
                JSONArray pages = v.optJSONArray("pages");
                if (pages == null || pages.length() == 0) return biliErr("这条视频没有可播的分 P");
                if (page > pages.length()) return biliErr("没有第 " + page + " P");
                JSONObject pg = pages.getJSONObject(page - 1);
                long cid = pg.getLong("cid");
                /* 先按 720P 要（qn=64），拿不到上游会自动降到账号/接口允许的最高档；
                   html5 直链通常封顶 480P 以下，这个值是「尽量好」，不是保证。 */
                JSONObject play = BiliWeb.play(cookie, bvid, cid, 64);
                long tPlay1 = System.currentTimeMillis();
                android.util.Log.d("BILI_PREP", "bvid=" + bvid + " P" + page
                        + " view=" + (tView1 - tView0) + "ms play=" + (tPlay1 - tView1) + "ms");
                String url = play.optString("url", "");
                if (url.isEmpty()) return biliErr("这条视频没有可播地址（可能是付费 / 番剧 / 地区限制）");
                String src = BiliStream.issue(url);
                /* 多段 durl：每段各签一张票，页面按顺序连播。只签第 1 段的话，
                   长视频播到第一段末尾就停了，用户会以为片子坏了。 */
                JSONArray segs = new JSONArray();
                JSONArray urls = play.optJSONArray("urls");
                JSONArray segSizes = play.optJSONArray("segSizes");
                if (urls != null && urls.length() > 1) {
                    for (int i = 0; i < urls.length() && i < 12; i++) {
                        String u = urls.optString(i, "");
                        if (u.isEmpty()) continue;
                        JSONObject s = new JSONObject();
                        s.put("src", BiliStream.issue(u));
                        s.put("size", segSizes == null ? 0L : segSizes.optLong(i));
                        segs.put(s);
                    }
                }
                /* 分P标题清单：选集列表要显示每集题目（长条选集用），一次带回去省一次网络请求 */
                JSONArray parts = new JSONArray();
                for (int i = 0; i < pages.length(); i++) {
                    JSONObject pp = pages.optJSONObject(i);
                    if (pp == null) continue;
                    JSONObject x = new JSONObject();
                    x.put("p", pp.optInt("page", i + 1));
                    x.put("t", pp.optString("part", ""));
                    x.put("d", pp.optInt("duration", 0));
                    parts.put(x);
                }
                String json = new JSONObject().put("ok", true)
                        .put("title", v.optString("title", ""))
                        .put("part", pg.optString("part", ""))
                        .put("page", page)
                        .put("pages", pages.length())
                        .put("parts", parts)
                        .put("quality", play.optInt("quality", 0))
                        .put("qualityName", play.optString("qualityName", ""))
                        .put("size", play.optLong("size", 0L))
                        .put("duration", pg.optLong("duration", 0L))
                        .put("segs", segs)
                        .put("src", src).toString();
                cachePut(key, json);
                if (chain) prefetchNext(bvid, page);
                return json;
            } catch (BiliWeb.ApiError e) {
                return biliErr(e.getMessage());
            } catch (Exception e) {
                return biliErr(readable(e));
            }
        }

        /** 哔哩哔哩播放进/退全屏：页面始终锁竖屏，横屏画面由页面把播放器层旋转 90° 实现，
            所以这里进全屏也只锁竖屏、只收起系统栏。 */
        @JavascriptInterface
        public void biliFullscreen(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    /* 永远竖屏：进全屏若锁 SENSOR_LANDSCAPE，整页（tab/列表）都会跟着横过来，
                       连点退出还会排多个回调导致偶发卡横屏。横屏只由页面内播放器层旋转承担。 */
                    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                    View decor = getWindow().getDecorView();
                    if (on) {
                        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
                    } else {
                        applyBarAppearance(getSharedPreferences(PREFS, MODE_PRIVATE)
                                .getBoolean(PREF_LIGHT, false));
                    }
                }
            });
        }

        /** 播放器音量：读取设备媒体音量（STREAM_MUSIC），让 App 内音量与系统音量一致。
            同步返回 JSON：{"ok":true,"max":15,"cur":7}。 */
        @JavascriptInterface
        public String biliVolume() {
            try {
                android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
                if (am == null) return "{\"ok\":false,\"error\":\"no_audio\"}";
                int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                return "{\"ok\":true,\"max\":" + max + ",\"cur\":" + cur + "}";
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":\"err\"}";
            }
        }

        /** 设置设备媒体音量（STREAM_MUSIC）。flag=0 不弹系统音量条，UI 由页面自绘。 */
        @JavascriptInterface
        public void biliSetVolume(final int cur) {
            try {
                android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
                if (am == null) return;
                int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                int val = cur < 0 ? 0 : (cur > max ? max : cur);
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, val, 0);
            } catch (Exception e) { /* 静默降级 */ }
        }

        /** 播放器亮度：读取当前窗口亮度（未单独覆盖时回落到系统亮度百分比）。
            同步返回 JSON：{"ok":true,"cur":0-100}。 */
        @JavascriptInterface
        public String biliBrightness() {
            try {
                float b = getWindow().getAttributes().screenBrightness;
                int cur;
                if (b < 0) {
                    int sys = android.provider.Settings.System.getInt(getContentResolver(),
                            android.provider.Settings.System.SCREEN_BRIGHTNESS, 128);
                    cur = Math.round(sys * 100f / 255f);
                } else {
                    cur = Math.round(b * 100f);
                }
                if (cur < 0) cur = 0;
                if (cur > 100) cur = 100;
                return "{\"ok\":true,\"cur\":" + cur + "}";
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":\"err\"}";
            }
        }

        /** 设置窗口亮度（0-100）：直接改变本窗口的显示亮度，与设备屏幕亮度同步可见；
            不写系统设置、免权限。退出 App 后该覆盖自动失效，回到系统亮度。 */
        @JavascriptInterface
        public void biliSetBrightness(final int pct) {
            try {
                final int p = pct < 1 ? 1 : (pct > 100 ? 100 : pct);
                runOnUiThread(new Runnable() {
                    public void run() {
                        try {
                            WindowManager.LayoutParams lp = getWindow().getAttributes();
                            lp.screenBrightness = p / 100f;
                            getWindow().setAttributes(lp);
                        } catch (Exception e) { }
                    }
                });
            } catch (Exception e) { /* 静默降级 */ }
        }

        /** 页面换肤时同步系统栏图标深浅和窗口底色。 */
        @JavascriptInterface
        public void themeHint(final boolean light) {
            applyBarAppearance(light);
            /* 只多存一份：底色本身 applyBarAppearance 里已经在 UI 线程上设过了。
               这份存的目的是下次冷启动——首帧之前 WebView 得知道用哪套纸色。 */
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_LIGHT, light).apply();
        }

        /* ============ 换肤扩散（原生位图版） ============
           页面自己克隆一份 DOM 当"新界面快照"再逐帧裁切，在 Chrome 80 的软件光栅下
           实测单帧 83~217ms（420ms 的波只出 11 帧）。所以这一段挪到原生：
           1) themeWave()：PixelCopy 抓一帧**旧**界面盖在 WebView 上（画面不变）；
           2) 页面在盖板下面换色，换完调 themeWaveRun()；
           3) 原生用一个位图挖洞（clipOutPath，圆外保留旧帧）把新界面放出来 ——
              每帧只是贴一张纹理 + 一个圆形裁切，走 GPU。
           抓帧失败（<API26、窗口不可读等）就回调页面走兜底：一帧换色 + 一圈描边。 */
        @JavascriptInterface
        public void themeWave(final float cssX, final float cssY, final int durCss) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try { startThemeWave(cssX, cssY, durCss); }
                    catch (Exception e) { themeWaveFail(); }
                }
            });
        }

        /** 页面换完色了：可以开始挖洞。 */
        @JavascriptInterface
        public void themeWaveRun() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (waveView != null && !waveRunning && wavePendingRun) runWaveAnimation();
                }
            });
        }

        /** OpenUI 卡片上的按钮点了：P0 只留痕，不猜业务语义；动作路由留到 P1。
            页面的 console 进不了 logcat（没装 WebChromeClient），所以借这一口打一行便于现场验收。 */
        @JavascriptInterface
        public void ouiAction(String action, String payloadJson) {
            android.util.Log.i("GImeOui", "onOuiAction action=" + action + " payload=" + payloadJson);
        }

        /* ============ 方案库（P1） ============
           页面与 MCP 计划工具走同一份 plans.json。四个方法都是「同步返回 JSON 字符串」，
           不抛异常也不回 null —— 页面侧拿到的一定是能 JSON.parse 的串，
           错误也包成 {"error":"..."}，省得页面到处 try。 */

        /** 读全部方案：{rev, plans:[...]}。 */
        @JavascriptInterface
        public String planSnapshot() {
            try {
                return planStore == null ? "{\"rev\":0,\"plans\":[]}" : planStore.snapshot();
            } catch (Throwable t) {
                return "{\"rev\":0,\"plans\":[],\"error\":" + quote(String.valueOf(t.getMessage())) + "}";
            }
        }

        /** 新建方案。返回 {rev, plan} 或 {error}；rev 冲突时 rev = -1。 */
        @JavascriptInterface
        public String planCreate(String goal, int days, String title, String daysJson, int clientRev) {
            if (planStore == null) return "{\"error\":\"方案库还没准备好\"}";
            try {
                org.json.JSONArray dayList = null;
                if (daysJson != null && daysJson.length() > 0) dayList = new org.json.JSONArray(daysJson);
                com.fan.shuatiku.agent.PlanStore.Out out =
                        planStore.create(goal, days, title, dayList, clientRev);
                return planOutJson(out);
            } catch (Throwable t) {
                return "{\"error\":" + quote(String.valueOf(t.getMessage())) + "}";
            }
        }

        /** 改方案。action 见 PlanStore.ACTIONS；argsJson 是给该 action 的参数。 */
        @JavascriptInterface
        public String planUpdate(String id, String action, String argsJson, int clientRev) {
            if (planStore == null) return "{\"error\":\"方案库还没准备好\"}";
            try {
                org.json.JSONObject args = null;
                if (argsJson != null && argsJson.length() > 0) args = new org.json.JSONObject(argsJson);
                com.fan.shuatiku.agent.PlanStore.Out out =
                        planStore.update(id, action, args, clientRev);
                return planOutJson(out);
            } catch (Throwable t) {
                return "{\"error\":" + quote(String.valueOf(t.getMessage())) + "}";
            }
        }

        /** 删方案。 */
        @JavascriptInterface
        public String planDelete(String id, int clientRev) {
            if (planStore == null) return "{\"error\":\"方案库还没准备好\"}";
            try {
                return planOutJson(planStore.delete(id, clientRev));
            } catch (Throwable t) {
                return "{\"error\":" + quote(String.valueOf(t.getMessage())) + "}";
            }
        }

        /** 12 个工具的 schema（Java ToolRegistry 唯一真源）；MCP 与 AgentLoop 共用。 */
        @JavascriptInterface
        public String toolSchemas() {
            return com.fan.shuatiku.agent.ToolRegistry.schemasJson();
        }

        /** 记忆库：snapshot / save / clear。画像与会话摘要都由页面生成，这里只存取。 */
        @JavascriptInterface
        public String memoryCall(String op, String json) {
            if (memoryStore == null) return "{\"error\":\"记忆库还没准备好\"}";
            try {
                if ("snapshot".equals(op)) return memoryStore.snapshot();
                if ("clear".equals(op)) { memoryStore.clear(); return memoryStore.snapshot(); }
                if ("save".equals(op)) {
                    org.json.JSONObject o = new org.json.JSONObject(json == null ? "{}" : json);
                    boolean ok = memoryStore.save(o.optJSONObject("profile"), o.optJSONObject("session"));
                    return ok ? memoryStore.snapshot() : "{\"error\":\"记忆写盘失败\"}";
                }
                return "{\"error\":\"未知 op\"}";
            } catch (Throwable t) {
                return "{\"error\":" + quote(String.valueOf(t.getMessage())) + "}";
            }
        }

        /** Agent 护栏：begin / tick / check / toolResult / approve / deny / finish / trace。 */
        @JavascriptInterface
        public String agentCall(String op, String json) {
            return com.fan.shuatiku.agent.AgentLoop.handle(op, json);
        }

        /** 导出脱敏诊断包到系统「下载」目录；返回给用户看的文件名说明。 */
        @JavascriptInterface
        public String exportTrace() {
            try {
                byte[] data = com.fan.shuatiku.agent.RunTrace.exportJson().getBytes("UTF-8");
                String name = "GIme诊断包-"
                        + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                        .format(new java.util.Date()) + ".json";
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    v.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) return "";
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) return "";
                    try { os.write(data); } finally { os.close(); }
                    String shown = name;
                    Cursor c = getContentResolver().query(uri,
                            new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null);
                    if (c != null) {
                        try { if (c.moveToFirst() && !c.isNull(0)) shown = c.getString(0); }
                        finally { c.close(); }
                    }
                    return "系统「下载」目录里的 " + shown;
                }
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) return "";
                File f = new File(dir, name);
                FileOutputStream out = new FileOutputStream(f);
                try { out.write(data); } finally { out.close(); }
                return f.getAbsolutePath();
            } catch (Throwable t) {
                return "";
            }
        }

        /** MCP notify_phone / 建方案后的即时通知。返回 false 表示没发出去。 */
        @JavascriptInterface
        public boolean notifyPhone(String title, String body) {
            if (body == null || body.trim().isEmpty()) return false;
            return com.fan.shuatiku.agent.Notify.show(MainActivity.this, 200, title, body);
        }

        /** 读一份完整方案（详情页要逐日内容）。 */
        @JavascriptInterface
        public String planGet(String id) {
            if (planStore == null) return "{\"error\":\"方案库还没准备好\"}";
            try {
                org.json.JSONObject p = planStore.find(id);
                if (p == null) return "{\"error\":\"方案不存在\"}";
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("plan", p);
                return o.toString();
            } catch (Throwable t) {
                return "{\"error\":" + quote(String.valueOf(t.getMessage())) + "}";
            }
        }

        private String planOutJson(com.fan.shuatiku.agent.PlanStore.Out out) {
            if (out == null) return "{\"error\":\"方案库没有返回\"}";
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("rev", out.rev);
                if (out.plan != null) o.put("plan", out.plan);
                if (!out.ok()) o.put("error", "rev 冲突：方案已被别处改过，请刷新后再试");
                return o.toString();
            } catch (Throwable t) {
                return "{\"rev\":-1,\"error\":" + quote(String.valueOf(t.getMessage())) + "}";
            }
        }

        /* ---- 提醒的系统门槛 ----
           提醒不是代码挂了就一定响：Android 13+ 要运行时通知权限，
           国产 ROM 的省电策略还会把重复闹钟压掉。页面「我的」里给两个入口，
           这里只负责读现状与把用户送到该去的地方。 */

        /** {granted, battery, sdk}：通知是否放行、是否已豁免省电、系统版本。 */
        @JavascriptInterface
        public String planRemindState() {
            boolean granted = true, battery = false;
            try {
                android.app.NotificationManager nm = (android.app.NotificationManager)
                        getSystemService(NOTIFICATION_SERVICE);
                granted = nm != null && nm.areNotificationsEnabled();
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                battery = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            } catch (Throwable ignored) {
            }
            return "{\"granted\":" + granted + ",\"battery\":" + battery
                    + ",\"sdk\":" + Build.VERSION.SDK_INT + "}";
        }

        /** 申请通知权限；系统里已经关掉（或拒绝过）就送去设置页。 */
        @JavascriptInterface
        public void planRemindAsk() {
            remindCheckPending = true;
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIFY);
                return;
            }
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName());
                startActivity(i);
            } catch (Throwable t) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:" + getPackageName())));
                } catch (Throwable ignored) {
                    remindCheckPending = false;
                }
            }
        }

        /**
         * 仅 debug：在进程内投递一次提醒，用来验收「receiver → PlanStore → 通知」
         * 这条链。闹钟本身是否挂上由 dumpsys alarm 另验——非导出的 receiver
         * 收不到 adb 的广播，没有 root 又改不了系统时间，只能走这一口。
         *
         * <p>slot：1/2 投递早/晚提醒；0 模拟开机广播；-1 只取消闹钟（给测试做对照）。
         */
        @JavascriptInterface
        public void planRemindTest(int slot) {
            if (!BuildConfig.DEBUG) return;
            com.fan.shuatiku.agent.ReminderReceiver r =
                    new com.fan.shuatiku.agent.ReminderReceiver();
            if (slot < 0) {
                com.fan.shuatiku.agent.Reminder.disarm(MainActivity.this);
                return;
            }
            Intent i = slot == 0
                    ? new Intent(com.fan.shuatiku.agent.ReminderReceiver.ACTION_BOOT)
                    : new Intent();
            if (slot > 0) {
                i.putExtra(com.fan.shuatiku.agent.ReminderReceiver.EXTRA_SLOT, slot);
            }
            r.onReceive(MainActivity.this, i);
        }

        /** 把用户送到系统的省电豁免列表；不是每台 ROM 都有这一页，找不到就退到应用详情。 */
        @JavascriptInterface
        public void planBatteryAsk() {
            remindCheckPending = true;
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable t) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:" + getPackageName())));
                } catch (Throwable ignored) {
                    remindCheckPending = false;
                }
            }
        }

        /** 当前版本号，页面拿来显示，也拿来和 Release 的 tag 比对。 */
        @JavascriptInterface
        public String appVersion() {
            return Updater.versionOf(MainActivity.this);
        }

        @JavascriptInterface
        public void checkUpdate() {
            updater.check(Updater.versionOf(MainActivity.this));
        }

        /**
         * 页面让下载某个地址的更新包。
         *
         * <p>进的是系统下载器，下完直接拉安装页——所以这个入口必须锁死来源：
         * https、发布源白名单、本仓库 release 目录下的 .apk。页面正常只会传
         * {@code onUpdateInfo.urls} 里那几条（由 {@link DownloadSources} 生成），
         * 这里拒掉的一律留日志，方便发现「谁在拼别的地址」。
         */
        @JavascriptInterface
        public void downloadUpdate(String url) {
            String bad = BridgeGuard.downloadUrl(url);
            if (bad != null) {
                android.util.Log.w("GImeBridge", "downloadUpdate 拒绝：" + bad + " url=" + url);
                js("window.onUpdateError&&window.onUpdateError("
                        + quote("更新包地址不可信，已拒绝。可以点「打开发布页」手动下载") + ")");
                return;
            }
            updater.download(url);
        }

        /** 上次已经下好的更新包：页面点「立即安装」走这里。 */
        @JavascriptInterface
        public void installPendingUpdate() {
            updater.installPending();
        }

        /** 页面传多个下载源时走这里；逐个试，第一个通的就是它。 */
        @JavascriptInterface
        public void downloadUpdateFrom(String urlsJson) {            java.util.List<String> list = new java.util.ArrayList<String>();
            try {
                JSONArray arr = new JSONArray(urlsJson);
                for (int i = 0; i < arr.length(); i++) {
                    String u = arr.optString(i, "");
                    if (u.isEmpty()) continue;
                    String bad = BridgeGuard.downloadUrl(u);
                    if (bad != null) {
                        android.util.Log.w("GImeBridge", "downloadUpdateFrom 跳过：" + bad + " url=" + u);
                        continue;
                    }
                    list.add(u);
                }
            } catch (Exception ignored) {
            }
            if (list.isEmpty()) {
                android.util.Log.w("GImeBridge", "downloadUpdateFrom 拒绝：没有一个可用源");
                js("window.onUpdateError&&window.onUpdateError("
                        + quote("更新包地址不可信，已拒绝。可以点「打开发布页」手动下载") + ")");
                return;
            }
            updater.download(list);
        }

        /** 没给「安装未知应用」授权时，页面点「去设置」走这里。 */
        @JavascriptInterface
        public void openInstallPermission() {
            final Activity act = MainActivity.this;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + act.getPackageName())));
                    } catch (Exception e) {
                        try { act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)); }
                        catch (Exception ignored) { }
                    }
                }
            });
        }

        /** 下载域名连不上时，页面让用户去发布页手动取安装包。 */
        @JavascriptInterface
        public void openUrl(final String url) {
            if (url == null || url.isEmpty()) return;
            /* 这个地址会原样进 Intent.ACTION_VIEW。放行前必须确认是 http(s)：
               javascript:/file:/intent: 之类送进去，轻则被系统解析成别的动作，
               重则借已安装的 App 做一次非预期的跳转。 */
            final String bad = BridgeGuard.navUrl(url);
            if (bad != null) {
                android.util.Log.w("GImeBridge", "openUrl 拒绝：" + bad + " url=" + url);
                js("window.toast&&window.toast(" + quote("这个链接不是网页地址，已拦下") + ")");
                return;
            }
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim()));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Exception e) {
                        js("window.toast&&window.toast(\"这台机器上没有可用的浏览器\")");
                    }
                }
            });
        }

        @JavascriptInterface
        public void pickFile() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                            "application/pdf",
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                            "text/plain", "text/markdown"});
                    try {
                        startActivityForResult(i, PICK);
                    } catch (Exception e) {
                        js("window.onImportError&&window.onImportError(\"这台机器上没有可用的文件选择器\")");
                    }
                }
            });
        }

        /** 大肥鱼的附件：同一个选择器，读出来先交给对话，由用户决定要不要入库。 */
        @JavascriptInterface
        public void pickChatFile() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    /* text/plain 也放进来：.md 在很多文件管理器里报的就是它。
                       收不收由页面按扩展名判，这里只负责让文件在选择器里可见。 */
                    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                            "application/pdf",
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                            "text/markdown", "text/plain"});
                    try {
                        startActivityForResult(i, PICK_CHAT);
                    } catch (Exception e) {
                        js("window.onChatFileError&&window.onChatFileError(\"这台机器上没有可用的文件选择器\")");
                    }
                }
            });
        }

        /** 大肥鱼的图片附件：相册多选。先回缩略图（界面摆着看），原图在页面按张要上传时才读、才压。 */
        @JavascriptInterface
        public void pickChatImages() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("image/*");
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    try {
                        startActivityForResult(i, PICK_IMAGES);
                    } catch (Exception e) {
                        js("window.onChatImagesError&&window.onChatImagesError(\"这台机器上没有可用的相册\")");
                    }
                }
            });
        }

        /** 页面按 idx 一张一张来要：传完回 onChatImageUp(idx, id, err)。一张一回调才能显示每张的进度。 */
        @JavascriptInterface
        public void uploadChatImage(final int idx) {
            final Uri uri;
            synchronized (pickedImageUris) {
                uri = (idx >= 0 && idx < pickedImageUris.size()) ? pickedImageUris.get(idx) : null;
            }
            if (uri == null) {
                js("window.onChatImageUp&&window.onChatImageUp(" + idx + ",\"\",\"这张图不在了，重选一次\")");
                return;
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String id = "", err = "";
                    try {
                        JSONObject o = uploadOne(uri, idx);
                        id = o.optString("id", "");
                    } catch (Exception e) {
                        err = readable(e);
                    }
                    js("window.onChatImageUp&&window.onChatImageUp(" + idx + ","
                            + quote(id) + "," + quote(err) + ")");
                }
            }).start();
        }

        /** 点开聊天里发出去的图片要看大图：只认 content://，最长边 1280、JPEG 75 缩出来回给页面。
            原图打不开（被删了、当初没拿到持久授权）就回一句错，页面接着用它那条缩略图。 */
        @JavascriptInterface
        public void viewChatImage(final String uriStr, final int req) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String data = "", err = "";
                    try {
                        if (uriStr == null || !uriStr.startsWith("content://")) {
                            throw new Exception("这张图没留下能打开的地址");
                        }
                        Bitmap bm = decodeScaled(Uri.parse(uriStr), 1280);
                        if (bm == null) throw new Exception("原图打不开了，只能看小图");
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        bm.compress(Bitmap.CompressFormat.JPEG, 75, bos);
                        bm.recycle();
                        data = "data:image/jpeg;base64,"
                                + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
                    } catch (Exception e) {
                        err = readable(e);
                    }
                    js("window.onChatImageView&&window.onChatImageView(" + req + ","
                            + quote(data) + "," + quote(err) + ")");
                }
            }).start();
        }

        /** 仅 debug：把指定的图片文件按图片附件上传一次，回报 file id —— 用来验网页版上传链路。 */
        @JavascriptInterface
        public void dsUploadProbe(final String path) {
            if (!BuildConfig.DEBUG) return;
            /* 只认这两个调试目录：别让它变成任意文件读取的口子 */
            String p = path == null ? "" : path.trim();
            if (!p.startsWith("/sdcard/") && !p.startsWith("/data/local/tmp/")) {
                android.util.Log.w("GImeBridge", "dsUploadProbe 拒绝：" + path);
                return;
            }
            final String file = p;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String out;
                    try {
                        JSONObject o = uploadOne(Uri.fromFile(new File(file)), 0);
                        out = o.toString();
                    } catch (Exception e) {
                        out = "{\"error\":\"" + readable(e).replace("\"", "'") + "\"}";
                    }
                    js("window.onDsUploadProbe&&window.onDsUploadProbe(" + quote(out) + ")");
                }
            }).start();
        }

        /** 已导入的题库原文，启动时一次性读回。 */
        @JavascriptInterface
        public String loadBanks() {
            JSONArray out = new JSONArray();
            File[] files = bankDir.listFiles();
            if (files == null) return out.toString();
            for (File f : files) {
                if (!f.getName().endsWith(".json")) continue;
                try {
                    byte[] raw = new byte[(int) f.length()];
                    int off = 0;
                    FileInputStream in = new FileInputStream(f);
                    try {
                        while (off < raw.length) {
                            int n = in.read(raw, off, raw.length - off);
                            if (n <= 0) break;
                            off += n;
                        }
                    } finally {
                        in.close();
                    }
                    out.put(new JSONObject(new String(raw, 0, off, "UTF-8")));
                } catch (Exception ignored) {
                    // 坏文件跳过，别让它连累整个 App 启动
                }
            }
            return out.toString();
        }

        @JavascriptInterface
        public boolean saveBank(String id, String json) {
            try {
                return BankStore.save(bankDir, id, json.getBytes("UTF-8"));
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean deleteBank(String id) {
            File target = new File(bankDir, BankStore.safe(id) + ".json");
            return !target.exists() || target.delete();
        }

        /** 导入格式举例：读随包带的那份示例文件。页面展示它，也用它写下载件，两边同一来源。 */
        private byte[] sampleBytes() throws Exception {
            InputStream in = getAssets().open(SAMPLE_ASSET);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toByteArray();
            } finally {
                in.close();
            }
        }

        @JavascriptInterface
        public String importSample() {
            try {
                return new String(sampleBytes(), "UTF-8");
            } catch (Exception e) {
                return "";
            }
        }

        /**
         * 把举例文件存成用户能打开、能改、再导回来的 .md。返回能给用户看的位置，失败返回空串。
         * Android 10 以上走 MediaStore 的下载集合（不需要任何权限）；8、9 写到 App 自己的
         * 外部下载目录——那里同样不用申请权限，文件管理器也进得去。
         */
        @JavascriptInterface
        public String saveImportSample() {
            try {
                byte[] data = sampleBytes();
                if (data.length == 0) return "";
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.DISPLAY_NAME, SAMPLE_NAME);
                    v.put(MediaStore.Downloads.MIME_TYPE, "text/markdown");
                    Uri uri = getContentResolver()
                            .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) return "";
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) return "";
                    try {
                        os.write(data);
                    } finally {
                        os.close();
                    }
                    /* 同名第二次保存时系统会自动加「(1)」，回读真实文件名再报给用户，
                       否则提示会说一个下载列表里根本不存在的名字。 */
                    String shown = SAMPLE_NAME;
                    Cursor c = getContentResolver().query(uri,
                            new String[] { MediaStore.MediaColumns.DISPLAY_NAME }, null, null, null);
                    if (c != null) {
                        try {
                            if (c.moveToFirst() && !c.isNull(0)) shown = c.getString(0);
                        } finally {
                            c.close();
                        }
                    }
                    return "系统「下载」目录里的 " + shown;
                }
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) return "";
                File f = new File(dir, SAMPLE_NAME);
                FileOutputStream out = new FileOutputStream(f);
                try {
                    out.write(data);
                } finally {
                    out.close();
                }
                return f.getAbsolutePath();
            } catch (Exception e) {
                return "";
            }
        }
    }
}

