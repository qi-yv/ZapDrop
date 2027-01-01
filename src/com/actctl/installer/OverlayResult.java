package com.actctl.installer;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * 安装结果卡片 + 全屏悬浮层（仿 AEGIS InstallResultUi）
 * 背景 rgba(0,0,0,.70)；卡片 #F4F0FA 圆角 26，54dp 圆徽（成功 #E2F4EE/✓、失败 #FDE7E4/!），
 * 标题 19sp 粗、副标 13.5sp、行 ✓/✕ 12sp 粗 + 名称 12.5sp + 失败原因 10.5sp #B9382C，按钮「知道了」50dp。
 */
final class OverlayResult {
    private static View overlayRoot;
    private static WindowManager overlayWm;

    private OverlayResult() { }

    static View makeRow(Context c, String glyph, int color, String name, String reason) {
        LinearLayout wrap = new LinearLayout(c);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(0, Ui.dp(c, 4), 0, Ui.dp(c, 4));

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);

        TextView g = Ui.bold(c, glyph, 12f, color);
        g.setGravity(Gravity.CENTER);
        row.addView(g, new LinearLayout.LayoutParams(Ui.dp(c, 20), Ui.dp(c, 20)));

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView nm = Ui.text(c, name == null ? "" : name, 12.5f, Ui.RES_TITLE);
        nm.setSingleLine(true);
        nm.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(nm);
        if (reason != null && reason.trim().length() > 0) {
            TextView rs = Ui.text(c, reason.trim(), 10.5f, Ui.DANGER);
            rs.setLineSpacing(Ui.dp(c, 1), 1f);
            rs.setPadding(0, Ui.dp(c, 2), 0, 0);
            col.addView(rs);
        }
        row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        wrap.addView(row);
        return wrap;
    }

    /**
     * @param okNames   成功的应用名
     * @param failLines 失败的「应用名：原因」
     * @param onDismiss 点「知道了」后的回调（用来取消通知）
     */
    static View buildCard(Context c, List<String> okNames, List<String> failLines, final Runnable onDismiss) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(c, Ui.RES_CARD, 26));
        card.setElevation(Ui.dp(c, 14));
        card.setPadding(Ui.dp(c, 20), Ui.dp(c, 24), Ui.dp(c, 20), Ui.dp(c, 18));
        card.setClickable(true);

        boolean allOk = failLines == null || failLines.isEmpty();
        boolean allFail = okNames == null || okNames.isEmpty();
        int okN = okNames == null ? 0 : okNames.size();
        int failN = failLines == null ? 0 : failLines.size();

        TextView badge = Ui.bold(c, allOk ? "✓" : "!", 26f, allOk ? Ui.MINT : Ui.DANGER);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(Ui.oval(c, allOk ? Ui.RES_OK_BG : Ui.RES_FAIL_BG));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(Ui.dp(c, 54), Ui.dp(c, 54));
        blp.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(badge, blp);

        String title = allOk ? "静默安装完成" : (allFail ? "静默安装失败" : "安装完成 · 部分失败");
        TextView tvTitle = Ui.bold(c, title, 19f, Ui.RES_TITLE);
        tvTitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Ui.dp(c, 13);
        card.addView(tvTitle, tlp);

        String sub = allOk ? ("已安装 " + okN + " 个应用")
                : (allFail ? (failN + " 个应用未安装") : ("成功 " + okN + " 个 · 失败 " + failN + " 个"));
        TextView tvSub = Ui.text(c, sub, 13.5f, Ui.RES_SUB);
        tvSub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.dp(c, 7);
        card.addView(tvSub, slp);

        LinearLayout rows = new LinearLayout(c);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0, Ui.dp(c, 4), 0, 0);
        int count = 0;
        if (okNames != null) {
            for (String n : okNames) {
                rows.addView(makeRow(c, "✓", Ui.MINT, n, null));
                count++;
            }
        }
        if (failLines != null) {
            for (String s : failLines) {
                String name = s;
                String reason = null;
                int idx = s.indexOf('：');
                if (idx > 0 && idx < s.length() - 1) {
                    name = s.substring(0, idx);
                    reason = s.substring(idx + 1);
                }
                rows.addView(makeRow(c, "✕", Ui.DANGER, name, reason));
                count++;
            }
        }
        ScrollView sc = new ScrollView(c);
        sc.setVerticalScrollBarEnabled(false);
        sc.addView(rows, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        scl.topMargin = Ui.dp(c, 12);
        if (count > 3) scl.height = Ui.dp(c, 196);
        card.addView(sc, scl);

        TextView btn = Ui.dlgButton(c, "知道了", new View.OnClickListener() {
            public void onClick(View v) {
                if (onDismiss != null) onDismiss.run();
            }
        });
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(c, 50));
        btnLp.topMargin = Ui.dp(c, 18);
        card.addView(btn, btnLp);
        return card;
    }

    /** 用 TYPE_APPLICATION_OVERLAY 全屏悬浮层弹结果卡；没权限返回 false */
    static boolean showOverlay(Context context, List<String> okNames, List<String> failLines, final Runnable afterDismiss) {
        try {
            if (!Settings.canDrawOverlays(context)) return false;
            final Context app = context.getApplicationContext();
            final WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return false;
            removeOverlay();

            FrameLayout root = new FrameLayout(app);
            root.setBackgroundColor(Color.argb(178, 0, 0, 0));
            root.setPadding(Ui.dp(app, 22), Ui.dp(app, 34), Ui.dp(app, 22), Ui.dp(app, 34));
            root.setClickable(true);
            root.setFocusable(true);

            final Runnable dismiss = new Runnable() {
                public void run() {
                    removeOverlay();
                    if (afterDismiss != null) afterDismiss.run();
                }
            };
            View card = buildCard(app, okNames, failLines, dismiss);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER;
            root.addView(card, lp);
            root.setOnKeyListener(new View.OnKeyListener() {
                public boolean onKey(View v, int keyCode, KeyEvent e) {
                    if (keyCode == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP) {
                        dismiss.run();
                        return true;
                    }
                    return false;
                }
            });

            WindowManager.LayoutParams wlp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                    PixelFormat.TRANSLUCENT);
            wlp.gravity = Gravity.CENTER;
            wlp.setTitle("ZapDrop · 安装结果");
            wm.addView(root, wlp);
            overlayRoot = root;
            overlayWm = wm;
            root.requestFocus();
            return true;
        } catch (Throwable t) {
            removeOverlay();
            return false;
        }
    }

    static synchronized void removeOverlay() {
        if (overlayRoot != null && overlayWm != null) {
            try { overlayWm.removeViewImmediate(overlayRoot); } catch (Throwable t) { }
        }
        overlayRoot = null;
        overlayWm = null;
    }
}