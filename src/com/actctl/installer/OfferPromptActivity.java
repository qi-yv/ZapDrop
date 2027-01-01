package com.actctl.installer;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;

/**
 * v13.75：无法接管的安装（例如第三方 App 私有 content:// 更新包）放行给 vivo 系统安装器后，
 * 系统安装器的窗口带 PRIVATE_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS，会把 ZapDrop 的悬浮窗提示卡压住，
 * 导致用户根本看不清提示。这里不再用悬浮窗，而是放行后在系统安装器上面盖一个真正的 Activity：
 * 全屏深色背景 + 与 ZapDrop 确认卡一致的「取消 / 去安装」卡片。
 * 点「去安装」→ 结束本页，露出下面早已准备好（且已拿到原始 URI 授权）的系统安装器；
 * 点「取消」→ 通知控制器 force-stop 系统安装器并恢复原 App。
 */
public class OfferPromptActivity extends Activity {
    private static final String OFFER_BODY = "无法直接安装，需交给系统安装器";
    private boolean decided = false;
    private String token;
    private TextView titleView;

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            Window w = getWindow();
            w.setBackgroundDrawable(new ColorDrawable(Color.parseColor("#0D1318")));
            w.setStatusBarColor(Color.parseColor("#0D1318"));
            w.setNavigationBarColor(Color.parseColor("#090B0E"));
            w.getDecorView().setSystemUiVisibility(0);
        } catch (Throwable t) { }
        Intent it = getIntent();
        token = it != null ? it.getStringExtra("tok") : null;
        String label = it != null ? it.getStringExtra("l") : null;
        if (label == null || label.trim().length() == 0) label = "该应用";
        String auth = it != null ? it.getStringExtra("a") : null;
        setContentView(buildContent(label, auth));
        writeState("active");
    }

    @Override
    protected void onNewIntent(Intent it) {
        super.onNewIntent(it);
        setIntent(it);
        String t = it != null ? it.getStringExtra("tok") : null;
        if (t != null && t.length() > 0 && token != null && !t.equals(token)) {
            clearState(token);
            token = t;
            writeState("active");
        }
        String label = it != null ? it.getStringExtra("l") : null;
        if (label != null && label.trim().length() > 0 && titleView != null) {
            titleView.setText(label);
        }
    }

    @Override
    protected void onDestroy() {
        try {
            if (token != null && token.length() > 0) {
                writeState("done");
                new File(CtlUtil.ctlDir(this), "offer_" + token + ".active").delete();
            }
        } catch (Throwable t) { }
        super.onDestroy();
    }

    private void clearState(String tok) {
        try {
            new File(CtlUtil.ctlDir(this), "offer_" + tok + ".active").delete();
            new File(CtlUtil.ctlDir(this), "offer_" + tok + ".done").delete();
        } catch (Throwable t) { }
    }

    private void writeState(String suffix) {
        try {
            if (token == null || token.length() == 0) return;
            File dir = new File(CtlUtil.ctlDir(this));
            dir.mkdirs();
            File f = new File(dir, "offer_" + token + "." + suffix);
            FileOutputStream fo = new FileOutputStream(f);
            fo.write("1".getBytes("UTF-8"));
            fo.flush();
            fo.close();
            try { android.system.Os.chmod(f.getAbsolutePath(), 0666); } catch (Throwable t) { }
        } catch (Throwable t) { }
    }

    private View buildContent(String label, String auth) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#0D1318"), Color.parseColor("#090B0E")});
        root.setBackground(bg);
        root.setPadding(dp(10), dp(12), dp(10), dp(12));
        root.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#15181D"));
        cardBg.setCornerRadius(dp(26));
        cardBg.setStroke(dp(1), Color.parseColor("#2B3038"));
        card.setBackground(cardBg);
        card.setPadding(dp(16), dp(16), dp(16), dp(14));
        card.setElevation(dp(8));

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        card.setLayoutParams(cardLp);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout iconBox = new FrameLayout(this);
        GradientDrawable iconBg = new GradientDrawable();
        iconBg.setColor(Color.parseColor("#232830"));
        iconBg.setCornerRadius(dp(15));
        iconBox.setBackground(iconBg);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(54), dp(54));
        iconBox.setLayoutParams(iconLp);

        ImageView icon = new ImageView(this);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        Drawable d = null;
        try {
            if (auth != null && auth.length() > 0) {
                ProviderInfo pi = getPackageManager().resolveContentProvider(auth, 0);
                if (pi != null && pi.applicationInfo != null) {
                    d = getPackageManager().getApplicationIcon(pi.applicationInfo);
                }
            }
        } catch (Throwable t) { }
        if (d == null) {
            try { d = getPackageManager().getApplicationIcon(getPackageName()); } catch (Throwable t) { }
        }
        if (d != null) icon.setImageDrawable(d);
        FrameLayout.LayoutParams iconInner = new FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER);
        iconBox.addView(icon, iconInner);
        header.addView(iconBox);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textLp.leftMargin = dp(14);
        texts.setLayoutParams(textLp);

        TextView title = new TextView(this);
        titleView = title;
        title.setText(label);
        title.setTextColor(Color.parseColor("#FFFFFF"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setMaxLines(1);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(title);

        TextView sub = new TextView(this);
        sub.setText(OFFER_BODY);
        sub.setTextColor(Color.parseColor("#9AA0AA"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(3);
        sub.setLayoutParams(subLp);
        texts.addView(sub);

        header.addView(texts);
        card.addView(header);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(16);
        actions.setLayoutParams(actLp);

        Button cancel = makeButton("取消", false);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        cancel.setLayoutParams(cancelLp);
        cancel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { doCancel(); }
        });

        Button go = makeButton("去安装", true);
        LinearLayout.LayoutParams goLp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        goLp.leftMargin = dp(12);
        go.setLayoutParams(goLp);
        go.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { doGoInstall(); }
        });

        actions.addView(cancel);
        actions.addView(go);
        card.addView(actions);

        root.addView(card);
        return root;
    }

    private Button makeButton(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        b.setTypeface(Typeface.DEFAULT_BOLD, primary ? Typeface.BOLD : Typeface.NORMAL);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, 0, 0, 0);
        b.setMinHeight(0);
        b.setMinWidth(0);
        b.setStateListAnimator(null);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(primary ? "#2E6BFF" : "#2A2D33"));
        bg.setCornerRadius(dp(26));
        b.setBackground(bg);
        return b;
    }

    private void doGoInstall() {
        if (decided) return;
        decided = true;
        finishNoAnim();
    }

    private void doCancel() {
        if (decided) return;
        decided = true;
        writeCtlCmd("cmd=closeinstaller\n");
        // 等控制器 100ms 轮询把系统安装器 force-stop 掉再收本页，避免下面安装器闪一下
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            public void run() {
                finishNoAnim();
            }
        }, 170L);
    }

    @Override
    public void onBackPressed() {
        doCancel();
    }

    private void finishNoAnim() {
        finish();
        overridePendingTransition(0, 0);
    }

    private void writeCtlCmd(String content) {
        try {
            File dir = new File(CtlUtil.ctlDir(this));
            dir.mkdirs();
            String token = Long.toHexString(System.currentTimeMillis())
                    + Integer.toHexString(new java.util.Random().nextInt(0xffff));
            File cf = new File(dir, token + ".cmd");
            FileOutputStream fo = new FileOutputStream(cf);
            fo.write(content.getBytes("UTF-8"));
            fo.flush();
            fo.close();
            try { android.system.Os.chmod(cf.getAbsolutePath(), 0666); } catch (Throwable t) { }
        } catch (Throwable t) { }
    }
}
