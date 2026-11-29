package com.fan.shuatiku;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

public class BiliLoginSheetActivity extends Activity {
    private EditText phone;
    private EditText smsCode;
    private TextView sendBtn;
    private TextView loginBtn;
    private TextView status;
    private volatile boolean destroyed;
    private boolean busy;
    private int countdown;
    private BiliSmsLogin.Session session;
    private BiliSmsLogin.Captcha captcha;
    private String captchaKey = "";

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setTitle("绑定哔哩哔哩");
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
        w.setDimAmount(0.55f);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        View gap = new View(this);
        root.addView(gap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(12), dp(22), dp(20));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFF7F8FA);
        float r = dp(22);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        card.setBackground(bg);
        root.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 9f));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("绑定哔哩哔哩");
        title.setTextSize(19);
        title.setTextColor(0xFF14161A);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextSize(20);
        close.setTextColor(0xFF6B7078);
        close.setPadding(dp(12), dp(6), dp(4), dp(6));
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { cancel(); }
        });
        head.addView(close);
        card.addView(head);

        TextView hint = new TextView(this);
        hint.setText("手机号登录 · 不打开网页 · 只读收藏");
        hint.setTextSize(12);
        hint.setTextColor(0xFF6B7078);
        hint.setPadding(0, dp(4), 0, dp(16));
        card.addView(hint);

        phone = edit(InputType.TYPE_CLASS_PHONE, "请输入手机号码");
        phone.setMaxLines(1);
        card.addView(row("+86", phone, null), rowParams());

        smsCode = edit(InputType.TYPE_CLASS_NUMBER, "请输入验证码");
        smsCode.setMaxLines(1);
        sendBtn = action("获取验证码");
        sendBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startSend(); }
        });
        card.addView(row("验证码", smsCode, sendBtn), rowParams());

        loginBtn = new TextView(this);
        loginBtn.setText("登录");
        loginBtn.setTextSize(16);
        loginBtn.setTypeface(Typeface.DEFAULT_BOLD);
        loginBtn.setTextColor(Color.WHITE);
        loginBtn.setGravity(Gravity.CENTER);
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(0xFFFB7299);
        btnBg.setCornerRadius(dp(14));
        loginBtn.setBackground(btnBg);
        loginBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doLogin(); }
        });
        LinearLayout.LayoutParams loginLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        loginLp.topMargin = dp(24);
        card.addView(loginBtn, loginLp);

        status = new TextView(this);
        status.setTextSize(12);
        status.setTextColor(0xFF6B7078);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, dp(14), 0, 0);
        card.addView(status);

        TextView note = new TextView(this);
        note.setText("验证码只用于本次登录，不会保存手机号或验证码");
        note.setTextSize(11);
        note.setTextColor(0xFF9AA0A8);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, dp(18), 0, 0);
        card.addView(note);

        card.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets ins) {
                v.setPadding(dp(22), dp(12), dp(22), dp(20) + ins.getSystemWindowInsetBottom());
                return ins;
            }
        });
        setContentView(root);
    }

    private EditText edit(int inputType, String hint) {
        EditText e = new EditText(this);
        e.setInputType(inputType);
        e.setHint(hint);
        e.setTextSize(16);
        e.setSingleLine(true);
        e.setHintTextColor(0xFFB2B7BF);
        e.setTextColor(0xFF14161A);
        e.setBackground(null);
        e.setPadding(0, dp(6), 0, dp(6));
        return e;
    }

    private LinearLayout row(String label, EditText input, TextView action) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(8), dp(8), dp(8));
        TextView left = new TextView(this);
        left.setText(label);
        left.setTextSize(15);
        left.setTextColor(0xFF14161A);
        row.addView(left, new LinearLayout.LayoutParams(dp(68), ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (action != null) {
            action.setPadding(dp(10), dp(6), dp(10), dp(6));
            row.addView(action);
        }
        GradientDrawable rowBg = new GradientDrawable();
        rowBg.setColor(Color.WHITE);
        rowBg.setCornerRadius(dp(14));
        row.setBackground(rowBg);
        return row;
    }

    private LinearLayout.LayoutParams rowParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        return lp;
    }

    private TextView action(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTextColor(0xFFFB7299);
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private void startSend() {
        if (busy) return;
        final String tel = phone.getText().toString().trim();
        if (!validPhone(tel)) {
            setStatus("请输入正确的手机号码");
            return;
        }
        if (countdown > 0) return;
        if (captchaKey.length() > 0) {
            setStatus("验证码已发送，请直接输入");
            return;
        }
        busy(true, "正在请求安全验证…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (session == null) session = BiliSmsLogin.session(BiliLoginSheetActivity.this);
                    final BiliSmsLogin.Captcha c = BiliSmsLogin.captcha(session);
                    captcha = c;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            busy(false, "");
                            showCaptcha(tel, c);
                        }
                    });
                } catch (final Exception e) {
                    fail(e);
                }
            }
        }, "bili-captcha").start();
    }

    private void showCaptcha(final String tel, BiliSmsLogin.Captcha c) {
        if (destroyed) return;
        if ("geetest".equals(c.type)) {
            if (c.gt == null || c.gt.isEmpty() || c.challenge == null || c.challenge.isEmpty()) {
                setStatus("验证码参数不完整，请重试");
                return;
            }
            new GeetestDialog(c, new CaptchaDone() {
                @Override public void ok(BiliSmsLogin.Verified v) { send(tel, v); }
                @Override public void canceled() { setStatus("已取消安全验证"); }
            }).show();
        } else if ("img".equals(c.type)) {
            showImageCaptcha(tel, c);
        } else if ("geetest4".equals(c.type)) {
            setStatus("B 站当前要求极验 v4，实验版暂未接入");
        } else {
            setStatus("暂不支持验证码类型：" + c.type);
        }
    }

    private void showImageCaptcha(final String tel, final BiliSmsLogin.Captcha c) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), 0);
        final ImageView image = new ImageView(this);
        image.setAdjustViewBounds(true);
        image.setMinimumHeight(dp(60));
        box.addView(image, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(110)));
        final EditText input = edit(InputType.TYPE_CLASS_TEXT, "输入图片验证码");
        input.setSingleLine(true);
        box.addView(input);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("安全验证")
                .setView(box)
                .setPositiveButton("确定", null)
                .setNegativeButton("取消", null)
                .setNeutralButton("换一张", null)
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(DialogInterface d) {
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        String code = input.getText().toString().trim();
                        if (code.length() < 4) { setStatus("请输入图片验证码"); return; }
                        BiliSmsLogin.Verified verified = new BiliSmsLogin.Verified();
                        verified.imageCode = code;
                        dialog.dismiss();
                        send(tel, verified);
                    }
                });
                dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        dialog.dismiss();
                        startSend();
                    }
                });
            }
        });
        dialog.show();
        loadImage(image, c.imageUrl);
    }

    private void loadImage(final ImageView view, final String url) {
        new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(12000);
                    c.setRequestProperty("User-Agent", DeepSeekLoginActivity.loginUa(BiliLoginSheetActivity.this));
                    c.setRequestProperty("Referer", BiliSmsLogin.PASSPORT + "/login");
                    InputStream in = c.getInputStream();
                    final Bitmap bm = BitmapFactory.decodeStream(in);
                    in.close();
                    if (bm != null) runOnUiThread(new Runnable() {
                        @Override public void run() { view.setImageBitmap(bm); }
                    });
                } catch (Exception ignored) {
                } finally {
                    if (c != null) c.disconnect();
                }
            }
        }, "bili-captcha-img").start();
    }

    private void send(final String tel, final BiliSmsLogin.Verified verified) {
        if (busy) return;
        busy(true, "正在发送验证码…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final String key = BiliSmsLogin.sendCode(session, captcha, verified, tel, "86");
                    captchaKey = key;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            busy(false, "验证码已发送");
                            startCountdown();
                        }
                    });
                } catch (final Exception e) {
                    fail(e);
                }
            }
        }, "bili-sms-send").start();
    }

    private void doLogin() {
        if (busy) return;
        final String tel = phone.getText().toString().trim();
        final String code = smsCode.getText().toString().trim();
        if (!validPhone(tel)) { setStatus("请输入正确的手机号码"); return; }
        if (code.length() < 4) { setStatus("请输入短信验证码"); return; }
        if (captchaKey.isEmpty()) { setStatus("请先获取短信验证码"); return; }
        busy(true, "正在登录…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final BiliSmsLogin.Account account = BiliSmsLogin.login(session, tel, "86", code, captchaKey);
                    save(account);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (destroyed) return;
                            try {
                                String[] parts = account.cookie.split(";");
                                for (String p : parts) {
                                    String s = p.trim();
                                    if (s.contains("=")) CookieManager.getInstance().setCookie(BiliSmsLogin.SITE, s);
                                }
                                CookieManager.getInstance().flush();
                            } catch (Exception ignored) {}
                            setResult(RESULT_OK);
                            finish();
                        }
                    });
                } catch (final Exception e) {
                    fail(e);
                }
            }
        }, "bili-sms-login").start();
    }

    private void save(BiliSmsLogin.Account account) {
        SharedPreferences p = getSharedPreferences(BiliLoginActivity.PREFS, MODE_PRIVATE);
        p.edit()
                .putString(BiliLoginActivity.PREF_COOKIE, SecurePrefs.enc(account.cookie))
                .putLong(BiliLoginActivity.PREF_MID, account.mid)
                .putString(BiliLoginActivity.PREF_UNAME, SecurePrefs.enc(account.uname))
                .putString(BiliLoginActivity.PREF_FACE, SecurePrefs.enc(account.face))
                .putLong(BiliLoginActivity.PREF_LOGIN_AT, System.currentTimeMillis())
                .apply();
    }

    private void busy(final boolean b, final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                busy = b;
                loginBtn.setEnabled(!b);
                loginBtn.setAlpha(b ? 0.55f : 1f);
                sendBtn.setEnabled(!b);
                sendBtn.setAlpha(b ? 0.55f : 1f);
                if (msg != null && !msg.isEmpty()) setStatus(msg);
            }
        });
    }

    private void fail(final Exception e) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                busy = false;
                String msg = e.getMessage();
                if (msg == null || msg.isEmpty()) msg = "操作失败，请稍后重试";
                setStatus(msg);
                loginBtn.setEnabled(true);
                loginBtn.setAlpha(1f);
                sendBtn.setEnabled(true);
                sendBtn.setAlpha(1f);
            }
        });
    }

    private void setStatus(String text) {
        status.setText(text);
    }

    private void startCountdown() {
        countdown = 60;
        sendBtn.setEnabled(false);
        sendBtn.setText(countdown + "s");
        sendBtn.postDelayed(new Runnable() {
            @Override public void run() {
                if (destroyed) return;
                countdown--;
                if (countdown <= 0) {
                    sendBtn.setText("重新获取");
                    sendBtn.setEnabled(!busy);
                    captchaKey = "";
                    captcha = null;
                } else {
                    sendBtn.setText(countdown + "s");
                    sendBtn.postDelayed(this, 1000L);
                }
            }
        }, 1000L);
    }

    private boolean validPhone(String tel) {
        return tel != null && tel.matches("^1[3-9][0-9]{9}$");
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private void cancel() {
        setResult(RESULT_CANCELED);
        finish();
    }

    @Override public void onBackPressed() { cancel(); }

    @Override protected void onDestroy() {
        destroyed = true;
        super.onDestroy();
    }

    private interface CaptchaDone {
        void ok(BiliSmsLogin.Verified verified);
        void canceled();
    }

    private final class GeetestDialog extends Dialog {
        private boolean settled;
        private final CaptchaDone done;
        private WebView web;

        GeetestDialog(BiliSmsLogin.Captcha c, CaptchaDone done) {
            super(BiliLoginSheetActivity.this);
            this.done = done;
            requestWindowFeature(Window.FEATURE_NO_TITLE);
            Window w = getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                w.setDimAmount(0.45f);
            }
            LinearLayout box = new LinearLayout(BiliLoginSheetActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(12), dp(12), dp(12), dp(12));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.WHITE);
            bg.setCornerRadius(dp(16));
            box.setBackground(bg);
            TextView title = new TextView(BiliLoginSheetActivity.this);
            title.setText("安全验证");
            title.setTextSize(16);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextColor(0xFF14161A);
            title.setPadding(dp(8), dp(4), dp(8), dp(8));
            box.addView(title);
            web = new WebView(BiliLoginSheetActivity.this);
            WebSettings s = web.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setUserAgentString(DeepSeekLoginActivity.loginUa(BiliLoginSheetActivity.this));
            web.addJavascriptInterface(new CaptchaBridge(), "GiCaptcha");
            web.setWebViewClient(new WebViewClient() {
                @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                    if (req != null && req.getUrl() != null && "passport.bilibili.com".equals(req.getUrl().getHost())
                            && "/bili-native-captcha.html".equals(req.getUrl().getPath())) {
                        try {
                            return new WebResourceResponse("text/html", "utf-8", getAssets().open("bili-captcha.html"));
                        } catch (Exception ignored) {}
                    }
                    return null;
                }
            });
            box.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(400)));
            setContentView(box);
            Window gw = getWindow();
            if (gw != null) {
                gw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                gw.setGravity(Gravity.BOTTOM);
            }
            web.loadUrl("https://passport.bilibili.com/bili-native-captcha.html?gt="
                    + BiliSmsLogin.enc(c.gt) + "&challenge=" + BiliSmsLogin.enc(c.challenge));
            setOnDismissListener(new OnDismissListener() {
                @Override public void onDismiss(DialogInterface dialog) {
                    if (!settled) { settled = true; GeetestDialog.this.done.canceled(); }
                    if (web != null) {
                        web.loadUrl("about:blank");
                        web.destroy();
                        web = null;
                    }
                }
            });
        }

        private final class CaptchaBridge {
            @JavascriptInterface public void debug(String raw) {
                if (BuildConfig.DEBUG) android.util.Log.i("BiliSmsLogin", "geetest result " + raw);
            }

            @JavascriptInterface public void result(final String raw) {
                runOnUiThread(new Runnable() {
                    @Override public void run() { handle(raw); }
                });
            }

            private void handle(String raw) {
                if (settled) return;
                try {
                    JSONObject o = new JSONObject(raw == null ? "{}" : raw);
                    if (!o.optBoolean("ok")) {
                        settled = true;
                        dismiss();
                        done.canceled();
                        return;
                    }
                    BiliSmsLogin.Verified v = new BiliSmsLogin.Verified();
                    v.validate = o.optString("validate");
                    v.seccode = o.optString("seccode");
                    v.challenge = o.optString("challenge");
                    v.lotNumber = o.optString("lot_number");
                    v.captchaOutput = o.optString("captcha_output");
                    v.passToken = o.optString("pass_token");
                    v.genTime = o.optString("gen_time");
                    if (v.validate.isEmpty() || v.seccode.isEmpty()) {
                        settled = true;
                        dismiss();
                        done.canceled();
                        return;
                    }
                    settled = true;
                    dismiss();
                    done.ok(v);
                } catch (Exception e) {
                    settled = true;
                    dismiss();
                    done.canceled();
                }
            }
        }
    }

    }