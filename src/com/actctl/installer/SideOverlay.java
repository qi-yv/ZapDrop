package com.actctl.installer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * v12.30：第二弹窗 —— 贴在机身右侧音量键旁边的「取消 / 安装」侧边小窗（60×140dp 竖条，纯文字）。
 *
 * 位置：vivo / iQOO 音量键在机身右侧偏上，按本机 V2352A 官方侧视图量得中心 ≈ 高度 28.8%，
 *      取 {@link #ANCHOR_RATIO}=0.29 按屏幕高度比例锚定，贴右缘留 6dp，兼容不同 vivo 机型。
 * 样式：经典 / 描边 / 分体 / 玻璃 / 黑白 / 极简，主界面「侧边按键」可选，默认经典。
 * 按键：短时 focusable 悬浮窗，dispatchKeyEvent 消费 VOLUME_UP(取消) / VOLUME_DOWN(安装) 的 down/up，
 *      不落给系统 → 不改音量、不弹系统音量 UI；侧窗自身两行也可点击。
 * 触摸：FLAG_NOT_TOUCH_MODAL + OnComputeInternalInsets 只把卡片本体设为触摸区，余量/窗外穿透。
 */
final class SideOverlay {
    private SideOverlay() { }

    private static final Handler ui = new Handler(Looper.getMainLooper());

    /** 音量键中心相对整机高度：V2352A 官方侧视图量得约 0.288，取 0.29 */
    private static final float ANCHOR_RATIO = 0.29f;
    /** 窄长竖版：宽 60dp、高 140dp（HTML 定稿 60×140） */
    private static final int CARD_W_DP = 60;
    private static final int CARD_H_DP = 140;
    /** 窗口透明余量：左 11dp 给弹入过冲留位置，右 6dp 是静止时离屏幕右边距离 */
    private static final int PAD_L_DP = 11;
    private static final int PAD_R_DP = 6;
    private static final int PAD_TB_DP = 6;

    private static WindowManager wm;
    private static Context appCtx;
    private static FrameLayout root;
    private static LinearLayout card;
    private static ValueAnimator anim;
    private static boolean showing = false;
    private static boolean exiting = false;

    private static Runnable onCancel;
    private static Runnable onInstall;
    private static Object touchRegionKeeper;
    /** 0 = 不自动退出（确认/提示卡）；>0 = 无操作这么久后自动缩回（安装完成后的关闭/打开卡 3 秒） */
    private static long currentTimeoutMs = 0L;
    private static final long POST_TIMEOUT_MS = 3000L;

    private static final Runnable timeoutRun = new Runnable() {
        public void run() {
            if (!showing || root == null || exiting) return;
            IslandOverlay.note(appCtx, "side timeout hidden");
            exiting = true;
            playOut();
        }
    };

    private static int dp(float v) {
        return Ui.dp(appCtx, v);
    }

    static boolean isShowing() {
        return showing && root != null;
    }

    /**
     * 同时弹出（若已显示只刷新回调，不重复播入场动画 —— 批量追加 APK 时原地保留）。
     * @param cancel 取消（音量 + / 点「取消」）
     * @param install 安装（音量 − / 点「安装」）
     */
    static boolean show(Context c, final Runnable cancel, final Runnable install) {
        return showAction(c, "取消", "安装", 0L, cancel, install);
    }

    /**
     * v12.31：单个应用安装成功后的第二次侧窗 —— 上「关闭」、下「打开」；打开即启动刚装好的应用。
     * 音量 + = 关闭，音量 − = 打开；3 秒无操作自动缩回。
     */
    static boolean showPostInstall(Context c, final Runnable onClose, final Runnable onOpen) {
        return showAction(c, "关闭", "打开", POST_TIMEOUT_MS, onClose, onOpen);
    }

    private static boolean showAction(Context c, final String topLabel, final String bottomLabel,
                                      final long timeoutMs, final Runnable topAction, final Runnable bottomAction) {
        if (showing && root != null) {
            if (!exiting && timeoutMs == 0L && currentTimeoutMs == 0L) {
                onCancel = topAction;    // 已显示（批量追加确认）：只刷新回调，不重播动画
                onInstall = bottomAction;
                return true;
            }
            removeNow();                 // 正在缩回 / 模式切换：直接清掉重弹
        }
        onCancel = topAction;
        onInstall = bottomAction;
        try {
            if (!IslandOverlay.available(c)) {
                IslandOverlay.note(c, "side show: no overlay permission");
                return false;
            }
            appCtx = c.getApplicationContext();
            wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return false;
            String style = InstallStore.sideStyle(appCtx);

            int screenW, screenH;
            try {
                Rect b = wm.getCurrentWindowMetrics().getBounds();
                screenW = b.width();
                screenH = b.height();
            } catch (Throwable t) {
                screenW = appCtx.getResources().getDisplayMetrics().widthPixels;
                screenH = appCtx.getResources().getDisplayMetrics().heightPixels;
            }
            final int cardW = dp(CARD_W_DP), cardH = dp(CARD_H_DP);
            final int padL = dp(PAD_L_DP), padR = dp(PAD_R_DP), padTB = dp(PAD_TB_DP);
            final int winW = cardW + padL + padR;
            final int winH = cardH + padTB * 2;
            int anchorY = Math.round(screenH * ANCHOR_RATIO);
            // 夹在安全范围内（别压到顶部灵动岛、别掉出底部）
            anchorY = Math.max(dp(120) + winH / 2, Math.min(screenH - dp(40) - winH / 2, anchorY));
            int winY = anchorY - winH / 2;

            // 根部拦截音量键：只消费 +/−，其他键仍交回系统/窗口默认处理
            root = new FrameLayout(appCtx) {
                @Override
                public boolean dispatchKeyEvent(KeyEvent event) {
                    int kc = event.getKeyCode();
                    if (kc == KeyEvent.KEYCODE_VOLUME_UP || kc == KeyEvent.KEYCODE_VOLUME_DOWN) {
                        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                            choose(kc == KeyEvent.KEYCODE_VOLUME_DOWN, "key");
                        }
                        // down / repeat / up 全部吞掉：系统收不到音量键 → 不调音量、不弹音量 UI
                        return true;
                    }
                    return super.dispatchKeyEvent(event);
                }
            };
            root.setPadding(padL, padTB, padR, padTB);
            root.setClipChildren(false);
            root.setClipToPadding(false);
            root.setFocusable(true);
            root.setFocusableInTouchMode(true);
            root.setClickable(false);

            card = buildCard(appCtx, style, CARD_W_DP, CARD_H_DP, true, topLabel, bottomLabel);
            // 在 addView 前就设好入场初始态（透明 + 右缘缩起），避免窗口首帧闪出整卡
            card.setPivotX(cardW);
            card.setPivotY(cardH / 2f);
            card.setAlpha(0f);
            card.setTranslationX(dp(26));
            card.setScaleX(0.25f);
            card.setScaleY(0.82f);
            root.addView(card, new FrameLayout.LayoutParams(cardW, cardH));

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
            lp.width = winW;
            lp.height = winH;
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            // 关键：不加 FLAG_NOT_FOCUSABLE，窗口才能接到音量键；NOT_TOUCH_MODAL 保证窗外触摸正常穿透
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
            lp.format = PixelFormat.TRANSLUCENT;
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.x = 0;
            lp.y = winY;
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
            lp.setTitle("ZapDrop · 侧边键选");
            lp.alpha = 1.0f;
            wm.addView(root, lp);
            installTouchRegion(padL, padTB, padR, padTB);
            root.requestFocus();

            showing = true;
            exiting = false;
            currentTimeoutMs = timeoutMs;
            playIn(cardW, cardH);
            if (timeoutMs > 0L) ui.postDelayed(timeoutRun, timeoutMs);
            IslandOverlay.note(appCtx, "side show style=" + style + " labels=" + topLabel + "/" + bottomLabel
                    + " timeout=" + timeoutMs + " win=" + winW + "x" + winH
                    + " y=" + winY + " anchorY=" + anchorY + " ratio=" + ANCHOR_RATIO);
            return true;
        } catch (Throwable t) {
            IslandOverlay.note(c, "side show FAIL " + t);
            removeNow();
            return false;
        }
    }

    // =====================================================================
    // 侧窗绘制：同一套构造逻辑用于真机侧窗（60×140）和主界面小预览（24×56）
    // =====================================================================

    /** 主界面「侧边按键」样式选择用的小预览，直接复用真机侧窗的配色与结构 */
    static View buildPreview(Context c, String style) {
        LinearLayout v = buildCard(c, style, 24, 56, false, "", "");
        v.setLayoutParams(new FrameLayout.LayoutParams(Ui.dp(c, 24), Ui.dp(c, 56)));
        return v;
    }

    private static LinearLayout buildCard(final Context c, String style, int wDp, int hDp,
                                          final boolean live, String topLabel, String bottomLabel) {
        if (!InstallStore.isSideStyle(style)) style = InstallStore.SIDE_CLASSIC;
        final String st = style;
        final float k = wDp / (float) CARD_W_DP;   // 预览按 60dp 等比缩放，真机 k=1
        boolean split = InstallStore.SIDE_SPLIT.equals(st);
        boolean minimal = InstallStore.SIDE_MINIMAL.equals(st);

        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setClipToPadding(false);

        int padH, padV, gap;
        if (split) { padH = 0; padV = 0; gap = 6; }
        else if (minimal) { padH = 4; padV = 4; gap = 0; }
        else { padH = 4; padV = 5; gap = 5; }
        card.setPadding(Ui.dp(c, padH * k), Ui.dp(c, padV * k), Ui.dp(c, padH * k), Ui.dp(c, padV * k));
        if (!split) card.setBackground(outerBg(c, st, k));

        boolean preview = wDp < CARD_W_DP;
        TextView cancel = makeRow(c, false, st, k, live, preview, topLabel);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        card.addView(cancel, clp);

        if (minimal) {
            View div = new View(c);
            div.setBackgroundColor(0x1AFFFFFF);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(c, 1f * k)));
            card.addView(div, dlp);
        }

        TextView install = makeRow(c, true, st, k, live, preview, bottomLabel);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        ilp.topMargin = Ui.dp(c, gap * k);
        card.addView(install, ilp);
        return card;
    }

    private static GradientDrawable outerBg(Context c, String st, float k) {
        if (InstallStore.SIDE_OUTLINE.equals(st)) {
            return grad(c, 20f * k, 0x24FFFFFF, 1f * k, 0xF016181D, 0xF20A0B0E);
        }
        if (InstallStore.SIDE_GLASS.equals(st)) {
            return grad(c, 22f * k, 0x66FFFFFF, 1f * k, 0xA3464A56, 0x991C1F26, 0xA80B0D11);
        }
        if (InstallStore.SIDE_MONO.equals(st)) {
            return grad(c, 20f * k, 0x17FFFFFF, 1f * k, 0xFF191A1D, 0xFF0B0C0E);
        }
        if (InstallStore.SIDE_MINIMAL.equals(st)) {
            return grad(c, 18f * k, 0x1AFFFFFF, 1f * k, 0xF2141519, 0xF5090A0D);
        }
        // classic
        return grad(c, 20f * k, 0x16FFFFFF, 1f * k, 0xFF1B1D21, 0xFF0B0C0F);
    }

    private static TextView makeRow(final Context c, final boolean install, String st,
                                    float k, final boolean live, boolean preview, String label) {
        TextView tv = new TextView(c);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setIncludeFontPadding(false);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f * k);
        tv.setLetterSpacing(0.05f);
        if (!preview) tv.setText(label == null ? (install ? "安装" : "取消") : label);

        GradientDrawable bg;
        int textColor = 0xFFFFFFFF;
        int rippleColor = 0x33FFFFFF;

        if (InstallStore.SIDE_SPLIT.equals(st)) {
            if (!install) {
                bg = grad(c, 34f * k, 0x17FFFFFF, 1f * k, 0xF5373940, 0xF01C1E23);
            } else {
                bg = grad(c, 34f * k, 0x1FFFFFFF, 1f * k, 0xFF4B96FF, 0xFF276DF2, 0xFF1F62E8);
            }
        } else if (InstallStore.SIDE_OUTLINE.equals(st)) {
            if (!install) {
                bg = grad(c, 14f * k, 0x33FFFFFF, 1f * k, 0x0BFFFFFF, 0x0BFFFFFF);
                textColor = 0xE0FFFFFF;
            } else {
                bg = grad(c, 14f * k, 0xEB5898FF, 1.2f * k, 0x333C8AFF, 0x1C2468EE);
                textColor = 0xFFF2F8FF;
            }
        } else if (InstallStore.SIDE_GLASS.equals(st)) {
            if (!install) {
                bg = grad(c, 14f * k, 0x3DFFFFFF, 1f * k, 0x33FFFFFF, 0x17FFFFFF);
            } else {
                bg = grad(c, 14f * k, 0x3DFFFFFF, 1f * k, 0xF260A2FF, 0xEB2C74F6);
            }
        } else if (InstallStore.SIDE_MONO.equals(st)) {
            if (!install) {
                bg = grad(c, 14f * k, 0x1AFFFFFF, 1f * k, 0x05FFFFFF, 0x05FFFFFF);
                textColor = 0x9EFFFFFF;
            } else {
                bg = grad(c, 14f * k, 0x00FFFFFF, 0f, 0xFFFFFFFF, 0xFFE7EAEF);
                textColor = 0xFF0A0B0D;
                rippleColor = 0x22000000;
            }
        } else if (InstallStore.SIDE_MINIMAL.equals(st)) {
            if (!install) {
                bg = grad(c, 14f * k, 0x00FFFFFF, 0f, 0x00000000, 0x00000000);
                textColor = 0xB3FFFFFF;
                rippleColor = 0x2EFFFFFF;
            } else {
                bg = grad(c, 14f * k, 0x00FFFFFF, 0f, 0x002E78FF, 0x4D2E78FF);
                textColor = 0xFF79B0FF;
                rippleColor = 0x402E78FF;
            }
        } else {
            // classic
            if (!install) {
                bg = grad(c, 14f * k, 0x18FFFFFF, 1f * k, 0xFF33343A, 0xFF25262A);
            } else {
                bg = grad(c, 14f * k, 0x21FFFFFF, 1f * k, 0xFF3C8BFF, 0xFF2468EE);
            }
        }
        tv.setTextColor(textColor);

        if (live) {
            tv.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), bg, null));
            tv.setClickable(true);
            tv.setFocusable(false);
            final boolean doInstall = install;
            tv.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { choose(doInstall, "tap"); }
            });
        } else {
            tv.setBackground(bg);
            tv.setClickable(false);
        }
        return tv;
    }

    private static GradientDrawable grad(Context c, float radiusDp, int strokeColor, float strokeDp, int... colors) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors);
        g.setCornerRadius(Ui.dp(c, radiusDp));
        if (strokeColor != 0 && strokeDp > 0f) {
            g.setStroke(Math.max(1, Ui.dp(c, strokeDp)), strokeColor);
        }
        return g;
    }

    // =====================================================================
    // 选择 / 收起 / 动画 / 移除
    // =====================================================================

    /**
     * 用户选择：音量 + / 点上行 → onCancel（取消/关闭）；音量 − / 点下行 → onInstall（安装/打开）。
     * 先缩回侧窗，再回调顶部流程。
     */
    private static void choose(boolean bottom, String how) {
        if (!showing || root == null || exiting) return;
        final Runnable cb = bottom ? onInstall : onCancel;
        IslandOverlay.note(appCtx, "side pick " + (bottom ? "bottom(-)" : "top(+)") + " via " + how);
        exiting = true;
        cancelTimeout();
        playOut();
        if (cb != null) {
            try { cb.run(); } catch (Throwable t) { IslandOverlay.note(appCtx, "side cb err " + t); }
        }
    }

    /** 顶部流程收起/变形时同步收起侧窗（正在收起则不重复） */
    static void hidePop() {
        if (!showing || root == null) return;
        if (exiting) return;
        exiting = true;
        cancelTimeout();
        playOut();
    }

    private static void cancelTimeout() {
        try { ui.removeCallbacks(timeoutRun); } catch (Throwable t) { }
    }

    /** 立即移除（硬收尾/异常时用） */
    static void hideNow() {
        removeNow();
    }

    private static void playIn(final int cardW, final int cardH) {
        final View v = card;
        if (v == null) return;
        final float off = dp(26);
        // 已知固定尺寸，不用等布局完成；post 一帧只是为了让窗口首帧先按 alpha=0 渲染，绝不闪整卡
        v.post(new Runnable() {
            public void run() {
                if (card == null || root == null) return;
                final float pw = Math.max(1, cardW);
                final float ph = Math.max(1, cardH);
                v.setPivotX(pw);          // 右缘中点 = 音量键一侧
                v.setPivotY(ph / 2f);
                v.setAlpha(0f);
                v.setTranslationX(off);
                v.setScaleX(0.25f);
                v.setScaleY(0.82f);
                cancelAnim();
                ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
                a.setDuration(480);
                a.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                    public void onAnimationUpdate(ValueAnimator va) {
                        float t = (Float) va.getAnimatedValue();
                        float sx, sy, tx;
                        float d = v.getResources().getDisplayMetrics().density;
                        if (t < 0.46f) {
                            float u = t / 0.46f;
                            float e = 1f - (float) Math.pow(1f - u, 3f); // 快速弹出 + 过冲
                            sx = 0.25f + (1.075f - 0.25f) * e;
                            sy = 0.82f + (1.03f - 0.82f) * e;
                            tx = off + (-4f * d - off) * e;
                        } else if (t < 0.72f) {
                            float u = (t - 0.46f) / 0.26f;
                            float e = u * u * (3f - 2f * u);
                            sx = 1.075f + (0.982f - 1.075f) * e;
                            sy = 1.03f + (0.992f - 1.03f) * e;
                            tx = -4f * d + (1.2f * d + 4f * d) * e;
                        } else {
                            float u = (t - 0.72f) / 0.28f;
                            float e = u * u * (3f - 2f * u);
                            sx = 0.982f + (1f - 0.982f) * e;
                            sy = 0.992f + (1f - 0.992f) * e;
                            tx = 1.2f * d * (1f - e);
                        }
                        v.setScaleX(sx);
                        v.setScaleY(sy);
                        v.setTranslationX(tx);
                        v.setAlpha(Math.min(1f, t / 0.10f));
                    }
                });
                a.start();
                anim = a;
            }
        });
    }

    private static void playOut() {
        final View v = card;
        if (v == null) {
            removeNow();
            return;
        }
        cancelAnim();
        final float off = dp(28);
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
        a.setDuration(190);
        a.setInterpolator(new AccelerateInterpolator(1.25f));
        a.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            public void onAnimationUpdate(ValueAnimator va) {
                float t = (Float) va.getAnimatedValue();
                v.setScaleX(1f + (0.30f - 1f) * t);
                v.setScaleY(1f + (0.86f - 1f) * t);
                v.setTranslationX(t * off);
                v.setAlpha(t > 0.55f ? Math.max(0f, 1f - (t - 0.55f) / 0.45f) : 1f);
            }
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean done;
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (done) return;
                done = true;
                if (anim == animation) {
                    anim = null;
                    removeNow();
                }
            }
        });
        a.start();
        anim = a;
    }

    private static void cancelAnim() {
        if (anim != null) {
            try { anim.cancel(); } catch (Throwable t) { }
            anim = null;
        }
    }

    private static void removeNow() {
        cancelTimeout();
        cancelAnim();
        if (root != null && wm != null) {
            try { wm.removeViewImmediate(root); } catch (Throwable t) { }
        }
        root = null;
        card = null;
        wm = null;
        showing = false;
        exiting = false;
        currentTimeoutMs = 0L;
        onCancel = null;
        onInstall = null;
        touchRegionKeeper = null;
    }

    /**
     * 只让卡片实际矩形吃触摸：窗口四周透明余量（左 11dp / 右 6dp / 上下 6dp）不拦截下方 App 的触摸。
     * 与 IslandOverlay 同款做法：反射挂 OnComputeInternalInsetsListener，Android 16 用
     * contentInsets + TOUCHABLE_INSETS_CONTENT(1)。
     */
    private static void installTouchRegion(final int l, final int t, final int r, final int b) {
        try {
            final Class<?> lCls = Class.forName("android.view.ViewTreeObserver$OnComputeInternalInsetsListener");
            final Class<?> infoCls = Class.forName("android.view.ViewTreeObserver$InternalInsetsInfo");
            final java.lang.reflect.Method setTouchable = infoCls.getMethod("setTouchableInsets", int.class);
            final java.lang.reflect.Field contentField = infoCls.getDeclaredField("contentInsets");
            Object listener = java.lang.reflect.Proxy.newProxyInstance(
                    lCls.getClassLoader(), new Class<?>[]{lCls},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                            if (args != null && args.length == 1 && args[0] != null) {
                                try {
                                    Rect ci = (Rect) contentField.get(args[0]);
                                    if (ci != null) ci.set(l, t, r, b);
                                    setTouchable.invoke(args[0], 1); // TOUCHABLE_INSETS_CONTENT
                                } catch (Throwable th) { }
                            }
                            return null;
                        }
                    });
            Object vto = root.getViewTreeObserver();
            java.lang.reflect.Method add = vto.getClass().getMethod("addOnComputeInternalInsetsListener", lCls);
            add.invoke(vto, listener);
            touchRegionKeeper = listener;
        } catch (Throwable th) {
            IslandOverlay.note(appCtx, "side touchRegion err " + th);
        }
    }
}