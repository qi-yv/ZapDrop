package com.actctl.installer;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;

/**
 * v13.80：无法接管 / 读取不了的安装（例如第三方 App 私有 content:// 更新包）直接放行交给 vivo 系统安装器。
 * 放行后系统安装器窗口带 HIDE_NON_SYSTEM_OVERLAY_WINDOWS，普通悬浮窗会被压住，所以这里用真实 Activity 窗口画一张
 * 和旧版灵动岛「无法接管安装」提示卡一样的小卡片：贴顶、只有卡片区域大小、2 秒后自动缩回消失，不需要用户确认。
 * 卡片以外的触摸直接落到下面的系统安装器；点「知道了」可提前收起。
 */
public class OfferPromptActivity extends Activity {
    private static final long AUTO_DISMISS_MS = 2000L;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean closing = false;
    private boolean barHidden = false;
    private String token;
    private Island.Card card;
    private TextView titleView;
    private TextView bodyView;
    private Runnable autoDismiss;

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            Window w = getWindow();
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            // 旧提示卡宽度 = 屏幕宽 - 18dp，贴顶 y=6dp；窗口本身也只有卡片大小，卡片外触摸落到系统安装器
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int cardW = screenW - dp(18);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = cardW;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = dp(6);
            lp.dimAmount = 0f;
            try { lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS; } catch (Throwable t) { }
            w.setAttributes(lp);
            w.setLayout(cardW, ViewGroup.LayoutParams.WRAP_CONTENT);
        } catch (Throwable t) { }

        Intent it = getIntent();
        token = it != null ? it.getStringExtra("tok") : null;
        String label = it != null ? it.getStringExtra("l") : null;
        if (label == null || label.trim().length() == 0) label = "无法接管安装";
        String body = it != null ? it.getStringExtra("b") : null;
        if (body == null || body.trim().length() == 0) body = "无法直接读取，已交给系统安装器";
        setContentView(buildContent(label, body));
        writeState("active");
        // 与旧版灵动岛小提示一致：卡片贴顶盖住状态栏区域，期间隐藏状态栏时间/电池图标，收起时恢复
        try { BarHider.hideAsync(this); barHidden = true; } catch (Throwable t) { }
        // popIn 580ms，旧版提示卡也是显示后 2 秒自动收起
        autoDismiss = new Runnable() {
            public void run() {
                dismissNow(false);
            }
        };
        ui.postDelayed(autoDismiss, AUTO_DISMISS_MS);
        Island.popIn(card);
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
            closing = false;
            if (card != null) { card.setAlpha(1f); card.setScaleX(1f); card.setScaleY(1f); }
            Island.popIn(card);
            ui.removeCallbacks(autoDismiss);
            ui.postDelayed(autoDismiss, AUTO_DISMISS_MS);
        }
        String label = it != null ? it.getStringExtra("l") : null;
        if (label != null && label.trim().length() > 0 && titleView != null) titleView.setText(label);
        String body = it != null ? it.getStringExtra("b") : null;
        if (body != null && body.trim().length() > 0 && bodyView != null) bodyView.setText(body);
    }

    @Override
    protected void onDestroy() {
        try { ui.removeCallbacks(autoDismiss); } catch (Throwable t) { }
        try {
            if (token != null && token.length() > 0) {
                writeState("done");
                new File(CtlUtil.ctlDir(this), "offer_" + token + ".active").delete();
            }
        } catch (Throwable t) { }
        try {
            if (barHidden) {
                barHidden = false;
                BarHider.restoreAsync(getApplicationContext());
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

    /** 与 IslandOverlay.showError 的小提示卡同款结构：标题 + 副标题 + 蓝色「知道了」 */
    private View buildContent(String label, String body) {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.TRANSPARENT);
        root.setClipChildren(false);
        root.setClipToPadding(false);

        card = new Island.Card(this);
        card.setEdgeAccent(Island.ACCENT);
        card.setClipChildren(false);
        card.setClipToPadding(false);
        root.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(15), dp(9), dp(15), dp(9));
        box.setClipChildren(false);
        box.setClipToPadding(false);
        card.addView(box, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        titleView = new TextView(this);
        titleView.setText(label);
        titleView.setTextColor(Island.INK);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        box.addView(titleView);

        bodyView = new TextView(this);
        bodyView.setText(body);
        bodyView.setTextColor(Island.SUB);
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        bodyView.setLineSpacing(dp(1.5f), 1f);
        bodyView.setSingleLine(true);
        bodyView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(1);
        box.addView(bodyView, blp);

        TextView ok = new TextView(this);
        ok.setText("知道了");
        ok.setTextColor(Island.INK);
        ok.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        ok.setTypeface(Typeface.DEFAULT_BOLD);
        ok.setGravity(Gravity.CENTER);
        GradientDrawable g = Ui.round(this, Island.BTN_PRIMARY, 20);
        ok.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33FFFFFF), g, null));
        ok.setClickable(true);
        ok.setFocusable(true);
        ok.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                dismissNow(false);
            }
        });
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
        okLp.topMargin = dp(7);
        box.addView(ok, okLp);
        return root;
    }

    private void dismissNow(boolean immediate) {
        if (closing) return;
        closing = true;
        try { ui.removeCallbacks(autoDismiss); } catch (Throwable t) { }
        if (immediate || card == null || card.getWidth() <= 0) {
            finishNow();
            return;
        }
        Island.popOut(card, new Runnable() {
            public void run() { finishNow(); }
        });
    }

    private void finishNow() {
        try {
            finish();
            overridePendingTransition(0, 0);
        } catch (Throwable t) { }
    }

    @Override
    public void onBackPressed() {
        dismissNow(false);
    }
}
