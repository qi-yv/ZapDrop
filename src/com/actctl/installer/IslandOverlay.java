package com.actctl.installer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 灵动岛弹窗总控（v11）：单个系统悬浮窗（TYPE_APPLICATION_OVERLAY）承载全部状态
 *   读取中 → 确认（单个 / 批量叠片 ≤5 个 + 超出「+N」白底黑字方片）→ 安装中（L3 波浪 + 逆时针百分比环）
 *   → 完成（波浪变绿停住 + 32px 钩子 + 上方「完成」）→ 停留 2s 缩回胶囊消失。
 * 窗口行为：
 *   · 贴屏幕最顶部（y=6dp，FLAG_LAYOUT_IN_SCREEN + 刘海 ALWAYS）：能盖住状态栏时间/电池图标区域；
 *   · FLAG_NOT_TOUCH_MODAL + 窗口紧贴卡片大小：弹窗以外区域触摸完全不拦截，正常落到下方 App；
 *   · 弹窗只有被卡片覆盖的区域吃触摸（卡片/按钮自身）。
 * 状态切换在同一张卡片内原地变形（高度 + 圆角 28↔23dp 过渡 + 内容交叉淡入）。
 */
final class IslandOverlay {
    static final class ConfirmItem {
        String label;
        Drawable icon;
        /** 精确去重键：包名|versionCode|大小（复制+解析完才拿得到） */
        String key;
        /** 预检去重键：文件名|大小（还没复制解析前就能判重，重复点击同一个 APK 不用再复制一遍） */
        String srcKey;
        /** v13.12：安全检测结果（未开启时为 null） */
        String cloudText;
        int cloudLevel;
        /** v13.81：追加应用时先占位显示、后台复制解析中（显示优先） */
        boolean pending;
    }

    private static final Handler ui = new Handler(Looper.getMainLooper());

    private static WindowManager wm;
    private static FrameLayout windowRoot;
    private static Island.Card card;
    private static FrameLayout stack;
    private static View curLayer;
    private static Context appCtx;
    private static int windowW;
    private static ValueAnimator heightAnim;
    private static ValueAnimator shakeAnim;
    /** v12.27：窗口左右永久预留 6dp 透明余量，震动只动 card.translationX，不再在震动时临时改窗口宽高 */
    private static final int SHAKE_ROOM_DP = 6;

    private static String state;          // loading / confirm / inactive / error / installing / done / closing
    private static String sessionTitle = "";
    private static int sessionTotal = 0;

    private static IslandWidgets.WaveBarView wave;
    private static IslandWidgets.PctRingView ring;
    private static StackCardView stackView;
    /** v13.36：最近一次叠片确认卡的应用列表；安全检测期间卡片临时缩成检测卡，检测完成后用它还原叠片卡（安装/风险确认） */
    private static List<ConfirmItem> lastStackItems;
    private static IslandWidgets.SpinnerView spin;
    private static IslandWidgets.SpinnerView scanSpin;
    private static TextView scanTitleView;
    private static TextView scanSubView;
    private static TextView nameView;
    private static String lastProgressName = "";
    /** v12.23：小包安装很快完成时，安装层至少完整展示这么久再切完成层，避免两层变形动画叠在一起显得卡顿/瞬移 */
    private static final long MIN_INSTALL_SHOW_MS = 480L;
    private static long installLayerAt = 0L;
    private static Runnable delayedDone;

    private static Runnable afterHide;

    private IslandOverlay() { }

    // =====================================================================
    // 基础
    // =====================================================================

    static boolean available(Context c) {
        try { return Settings.canDrawOverlays(c); } catch (Throwable t) { return false; }
    }

    static boolean isShowing() {
        return windowRoot != null;
    }

    static void note(Context c, String s) {
        if (appCtx == null) {
            try { appCtx = c.getApplicationContext(); } catch (Throwable t) { }
        }
        log(s);
    }

    private static void log(String s) {
        try { android.util.Log.i("actctl_island", s); } catch (Throwable t) { }
        try {
            Context c = appCtx;
            if (c == null) return;
            File f = new File(CtlUtil.ctlDir(c), "top.log");
            FileOutputStream fo = new FileOutputStream(f, true);
            fo.write((new SimpleDateFormat("HH:mm:ss.SSS").format(new Date()) + " " + s + "\n").getBytes("UTF-8"));
            fo.close();
            try { android.system.Os.chmod(f.getAbsolutePath(), 0666); } catch (Throwable t) { }
        } catch (Throwable t) { }
    }

    private static int dp(float v) {
        return Ui.dp(appCtx, v);
    }

    // =====================================================================
    // 窗口
    // =====================================================================

    static volatile String lastFail = "";

    private static boolean ensureWindow(Context c) {
        if (windowRoot != null) return true;
        try {
            if (!available(c)) {
                lastFail = "no overlay permission";
                log("ensureWindow: no overlay permission");
                return false;
            }
            android.content.Context app = c.getApplicationContext();
            if (app == null) app = c;
            appCtx = app;
            wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return false;
            int screenW = appCtx.getResources().getDisplayMetrics().widthPixels;
            windowW = screenW - Ui.dp(appCtx, 18);
            final int shakePad = Ui.dp(appCtx, SHAKE_ROOM_DP);
            windowRoot = new FrameLayout(appCtx);
            windowRoot.setClipChildren(false);
            windowRoot.setClipToPadding(false);
            // v12.27：窗口创建时就永久左右各留 shakePad 透明余量；卡片仍为 windowW 宽。
            // 震动只改 card.translationX，不再临时 updateViewLayout（避免窗口重排带来停顿/跳动）。
            windowRoot.setPadding(shakePad, 0, shakePad, 0);
            card = new Island.Card(appCtx);
            windowRoot.addView(card, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            stack = new FrameLayout(appCtx);
            stack.setClipChildren(false);
            stack.setClipToPadding(false);
            card.addView(stack, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
            lp.width = windowW + shakePad * 2;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            // 不能加 FLAG_NOT_TOUCHABLE（vivo 会把不可触摸悬浮窗 alpha 压到 0.8 发灰）；
            // NOT_TOUCH_MODAL + 窗口只有卡片大小 → 卡片外触摸照常落到下方 App
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
            lp.format = PixelFormat.TRANSLUCENT;
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = Ui.dp(appCtx, 6);   // 贴顶：盖住状态栏时间/电池图标
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setTitle("ZapDrop · 灵动岛");
            lp.alpha = 1.0f;
            wm.addView(windowRoot, lp);
            // 只让 card 实际覆盖的矩形接收触摸；左右透明余量不拦触摸，照常落到下方 App。
            installTouchRegion(shakePad);
            state = null;
            curLayer = null;
            log("window added w=" + (windowW + shakePad * 2) + " cardW=" + windowW + " y=" + lp.y);
            return true;
        } catch (Throwable t) {
            lastFail = String.valueOf(t) + " | " + android.util.Log.getStackTraceString(t);
            log("ensureWindow FAIL " + t);
            removeNow();
            return false;
        }
    }

    /** 防 GC：VTO 内部可能弱引用监听器 */
    private static Object touchRegionKeeper;

    /**
     * v12.27：把窗口可触摸区域限制为 card 实际矩形（左右各留 6dp 透明余量只负责显示，不拦截触摸）。
     * Android 16 的 InternalInsetsInfo 只保留 contentInsets/visibleInsets，没有 touchableRegion；
     * 用 TOUCHABLE_INSETS_CONTENT(1) + contentInsets 左右各 pad 实现同样的内容区触摸区域。
     * OnComputeInternalInsetsListener 不在公开 SDK stub，用反射挂到运行时的 ViewTreeObserver 上。
     */
    private static void installTouchRegion(final int pad) {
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
                                    if (ci != null) ci.set(pad, 0, pad, 0);
                                    setTouchable.invoke(args[0], 1); // TOUCHABLE_INSETS_CONTENT
                                } catch (Throwable t) { }
                            }
                            return null;
                        }
                    });
            Object vto = windowRoot.getViewTreeObserver();
            java.lang.reflect.Method add = vto.getClass().getMethod("addOnComputeInternalInsetsListener", lCls);
            add.invoke(vto, listener);
            touchRegionKeeper = listener;
            log("touchRegion installed pad=" + pad);
        } catch (Throwable t) {
            log("touchRegion err " + t);
        }
    }

    private static void removeNow() {
        SideOverlay.hideNow();
        cancelHold();
        if (delayedDone != null) {
            try { ui.removeCallbacks(delayedDone); } catch (Throwable t) { }
            delayedDone = null;
        }
        installLayerAt = 0L;
        if (heightAnim != null) {
            try { heightAnim.cancel(); } catch (Throwable t) { }
            heightAnim = null;
        }
        if (shakeAnim != null) {
            try { shakeAnim.cancel(); } catch (Throwable t) { }
            shakeAnim = null;
        }
        try { if (spin != null) spin.stop(); } catch (Throwable t) { }
        stopScanSpin();
        if (windowRoot != null && wm != null) {
            try { wm.removeViewImmediate(windowRoot); } catch (Throwable t) { }
        }
        windowRoot = null;
        card = null;
        stack = null;
        curLayer = null;
        wm = null;
        wave = null;
        ring = null;
        stackView = null;
        lastStackItems = null;
        spin = null;
        nameView = null;
        lastProgressName = "";
        state = null;
        sessionTitle = "";
        sessionTotal = 0;
    }

    private static void stopScanSpin() {
        try { if (scanSpin != null) scanSpin.stop(); } catch (Throwable t) { }
        scanSpin = null;
        scanTitleView = null;
        scanSubView = null;
    }

    static void hideNow() {
        SideOverlay.hideNow();
        cancelHold();
        afterHide = null;
        removeNow();
    }

    static void hidePop(final Runnable after) {
        cancelHold();
        SideOverlay.hidePop();   // 顶部收起时侧边窗同步缩回
        afterHide = null;
        if (!isShowing() || card == null) {
            removeNow();
            if (after != null) after.run();
            return;
        }
        state = "closing";
        Island.popOut(card, new Runnable() {
            public void run() {
                removeNow();
                if (after != null) after.run();
            }
        });
    }

    private static void cancelHold() {
        try { ui.removeCallbacks(holdRun); } catch (Throwable t) { }
    }

    /**
     * 「已经在待安装列表里了」的提示：微震（恢复 v12.23 原版手感：6dp / 320ms / 2.5 个来回）。
     * v12.24：震动期间临时扩窗口透明边距避免被 surface 裁边。
     * v12.25~v12.27：先后试过 2 个来回 / 1 个完整来回 / 单峰轻顶，用户反馈都不对。
     * v12.28：轨迹完全恢复 v12.23：sin(5πt) × (1-t)，±6dp，320ms；
     *         窗口仍用 v12.27 的固定左右 6dp 透明余量 + 卡片矩形触摸区，
     *         震动全程只动 translationX，不改窗口尺寸、不重排、不裁边、不挡卡片外触摸。
     * 只动 translationX，不影响 popIn/popOut 的 scale/alpha。
     */
    static void shake() {
        if (card == null) return;
        log("shake");
        if (shakeAnim != null) {
            try { shakeAnim.cancel(); } catch (Throwable t) { }
            shakeAnim = null;
        }
        final View v = card;
        final float amp = dp(6);
        shakeAnim = ValueAnimator.ofFloat(0f, 1f);
        shakeAnim.setDuration(320);
        shakeAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            public void onAnimationUpdate(ValueAnimator a) {
                float t = (Float) a.getAnimatedValue();
                // v12.23 原版轨迹：2.5 个来回，越摆越小 sin(5πt) × (1-t)
                float tx = (float) (Math.sin(t * Math.PI * 5.0) * (1f - t) * amp);
                v.setTranslationX(tx);
            }
        });
        shakeAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                try { v.setTranslationX(0f); } catch (Throwable t) { }
                if (shakeAnim == animation) shakeAnim = null;
            }
        });
        shakeAnim.start();
    }

    private static void runAfterHide() {
        Runnable r = afterHide;
        afterHide = null;
        if (r != null) {
            try { r.run(); } catch (Throwable t) { }
        }
    }

    // =====================================================================
    // 层切换（同一张卡里原地变形）
    // =====================================================================

    private static void applyLayer(final View next, final float radiusDp, final boolean popFirst) {
        if (stack == null || next == null) return;
        if (curLayer == null) {
            stack.addView(next, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            curLayer = next;
            card.setRadiusDp(radiusDp);
            next.setAlpha(0f);
            next.animate().alpha(1f).setStartDelay(140).setDuration(260)
                    .setInterpolator(new DecelerateInterpolator()).start();
            // 第一层一律从顶部摄像头位置 Q 弹展开（v12.4 去掉了「读取中」胶囊，确认卡/错误卡就是第一层）；
            // popIn 同时把 card 的 pivot 钉在 (w/2, 0)，之后 popOut 才会缩回摄像头同一点。
            card.setAlpha(0f);
            Island.popIn(card);
            return;
        }
        if (next == curLayer) return;
        final View old = curLayer;
        int width = card.getWidth();
        if (width <= 0) width = windowW;
        next.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        final int newH = next.getMeasuredHeight();
        // v13.32：确认卡原地追加应用（单应用→批量、批量→更多）时，新旧两层画着同一批旧图标；
        // 若走下面的交叉淡入，两层图标/文字位置略有差异，会在切换瞬间叠出重影（尤其单应用加第 2 个）。
        // 叠片层自带追加动画，直接撤掉旧层即可无缝衔接；
        // 经典确认卡（LinearLayout）同样直接换层，首个图标与单应用卡完全同位置，不能交叉淡入。
        boolean classicConfirm = "classicConfirm".equals(old.getTag()) && "classicConfirm".equals(next.getTag());
        if ((old instanceof StackCardView && next instanceof StackCardView
                && !((StackCardView) old).isProgress()) || classicConfirm) {
            if (stack.getLayoutParams().height != FrameLayout.LayoutParams.WRAP_CONTENT) {
                ViewGroup.LayoutParams hlp = stack.getLayoutParams();
                hlp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                stack.setLayoutParams(hlp);
            }
            if (heightAnim != null) {
                try { heightAnim.cancel(); } catch (Throwable t) { }
                heightAnim = null;
            }
            if (old.getParent() == stack) stack.removeView(old);
            // v13.34：保留 v13.31 的整层 Q 弹入场（下移 7dp / 0.985 → 1 / 淡入 320ms），
            // 但旧层已立即移除，不再与新层交叉重叠，所以既有 Q 弹又不会出现白色残影。
            next.setScaleX(0.985f);
            next.setScaleY(0.985f);
            next.setTranslationY(dp(7));
            next.setAlpha(0f);
            stack.addView(next, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            curLayer = next;
            card.setRadiusDp(radiusDp);
            next.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                    .setDuration(320).setInterpolator(new DecelerateInterpolator(1.4f)).start();
            return;
        }
        final int oldH = stack.getHeight() > 0 ? stack.getHeight() : old.getHeight();
        // 先把高度钉在旧高度，再过渡到新高度（窗口是 WRAP_CONTENT，布局变化会自动重排窗口）
        ViewGroup.LayoutParams slp = stack.getLayoutParams();
        if (slp.height != oldH) {
            slp.height = oldH;
            stack.setLayoutParams(slp);
        }
        stack.addView(next, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        next.setAlpha(0f);
        next.setTranslationY(dp(7));
        next.setScaleX(0.985f);
        next.setScaleY(0.985f);
        curLayer = next;
        next.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(320).setInterpolator(new DecelerateInterpolator(1.4f)).start();
        old.animate().alpha(0f).setDuration(200).withEndAction(new Runnable() {
            public void run() {
                if (stack != null && old.getParent() == stack) stack.removeView(old);
            }
        }).start();

        final float fromR = card.getRadiusDp();
        if (heightAnim != null) {
            try { heightAnim.cancel(); } catch (Throwable t) { }
        }
        heightAnim = ValueAnimator.ofFloat(0f, 1f);
        heightAnim.setDuration(360);
        heightAnim.setInterpolator(new PathInterpolator(0.25f, 0.9f, 0.3f, 1f));
        heightAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            public void onAnimationUpdate(ValueAnimator a) {
                if (stack == null || card == null) return;
                float t = (Float) a.getAnimatedValue();
                int h = Math.round(oldH + (newH - oldH) * t);
                ViewGroup.LayoutParams lp = stack.getLayoutParams();
                if (lp.height != h) {
                    lp.height = h;
                    stack.setLayoutParams(lp);
                }
                card.setRadiusDp(fromR + (radiusDp - fromR) * t);
            }
        });
        heightAnim.start();
    }

    // =====================================================================
    // 小工具
    // =====================================================================

    private static LinearLayout layerBox(float l, float t, float r, float b) {
        LinearLayout ll = new LinearLayout(appCtx);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(dp(l), dp(t), dp(r), dp(b));
        ll.setClipChildren(false);
        ll.setClipToPadding(false);
        return ll;
    }

    private static TextView actionButton(String label, boolean primary, View.OnClickListener l) {
        TextView t = Ui.bold(appCtx, label, 15f, Island.INK);
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = Ui.round(appCtx, primary ? Island.BTN_PRIMARY : Island.BTN_CANCEL, 20);
        t.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), g, null));
        t.setClickable(true);
        t.setFocusable(true);
        t.setOnClickListener(l);
        return t;
    }

    private static LinearLayout twoButtons(String leftLabel, final Runnable onLeft, String rightLabel, final Runnable onRight) {
        return twoButtons(leftLabel, onLeft, rightLabel, onRight, false);
    }

    private static LinearLayout twoButtons(String leftLabel, final Runnable onLeft, String rightLabel,
                                           final Runnable onRight, boolean rightDanger) {
        LinearLayout btns = new LinearLayout(appCtx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        TextView left = actionButton(leftLabel, false, new View.OnClickListener() {
            public void onClick(View v) {
                if (onLeft != null) onLeft.run();
            }
        });
        TextView right = Ui.bold(appCtx, rightLabel, 15f, 0xFFFFFFFF);
        right.setGravity(Gravity.CENTER);
        GradientDrawable g = Ui.round(appCtx, rightDanger ? Island.ERR : Island.BTN_PRIMARY, 20);
        right.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), g, null));
        right.setClickable(true);
        right.setFocusable(true);
        right.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (onRight != null) onRight.run();
            }
        });
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(0, dp(40), 1f);
        c1.rightMargin = dp(5);
        btns.addView(left, c1);
        LinearLayout.LayoutParams c2 = new LinearLayout.LayoutParams(0, dp(40), 1f);
        c2.leftMargin = dp(5);
        btns.addView(right, c2);
        return btns;
    }

    private static LinearLayout.LayoutParams btnsLp() {
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);
        return blp;
    }

    private static View iconView(ConfirmItem item, float sizeDp, float radiusDp) {
        if (item != null && item.icon != null) {
            ImageView iv = new ImageView(appCtx);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackground(Ui.round(appCtx, 0xFFFFFFFF, radiusDp));
            iv.setImageDrawable(item.icon);
            iv.setClipToOutline(true);
            final float r = Ui.dp(appCtx, radiusDp);
            iv.setOutlineProvider(new ViewOutlineProvider() {
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
                }
            });
            return iv;
        }
        String label = item == null || item.label == null ? "?" : item.label;
        TextView tv = Ui.bold(appCtx, Ui.initial(label), sizeDp * 0.4f, 0xFFFFFFFF);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(Ui.round(appCtx, Ui.iconColor(label), radiusDp));
        return tv;
    }

    /** v13.30：风险确认卡的软件图标：原图标 + 暗色蒙层 + 圆角描边 + 感叹号（高风险红，中风险黄） */
    private static View riskIconView(ConfirmItem item, float sizeDp, float radiusDp) {
        int tone = (item != null && item.cloudLevel == CloudScan.LEVEL_WARN)
                ? Island.WARN_YELLOW : Island.ERR;
        FrameLayout wrap = new FrameLayout(appCtx);
        View base = iconView(item, sizeDp, radiusDp);
        wrap.addView(base, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View scrim = new View(appCtx);
        scrim.setBackground(Ui.round(appCtx, 0x99000000, radiusDp));
        wrap.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        GradientDrawable border = new GradientDrawable();
        border.setShape(GradientDrawable.RECTANGLE);
        border.setCornerRadius(Ui.dp(appCtx, radiusDp));
        border.setColor(0x00000000);
        border.setStroke(Math.max(2, Math.round(Ui.dp(appCtx, 2f))), tone);
        View frame = new View(appCtx);
        frame.setBackground(border);
        wrap.addView(frame, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View mark = new IslandWidgets.RiskExclaimView(appCtx, tone);
        wrap.addView(mark, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return wrap;
    }

    private static void animateDoneLabel(final TextView tv) {
        tv.setAlpha(0f);
        tv.setTranslationY(dp(5));
        tv.setScaleX(0.82f);
        tv.setScaleY(0.82f);
        tv.postDelayed(new Runnable() {
            public void run() {
                tv.setPivotX(tv.getWidth() / 2f);
                tv.setPivotY(tv.getHeight());
                tv.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                        .setStartDelay(100).setDuration(420)
                        .setInterpolator(new PathInterpolator(0.2f, 1.6f, 0.4f, 1f)).start();
            }
        }, 30);
    }

    // =====================================================================
    // 各状态界面
    // =====================================================================

    static boolean showLoading(Context c) {
        if (!ensureWindow(c)) return false;
        stopScanSpin();
        cancelHold();
        afterHide = null;
        SideOverlay.hideNow();
        state = "loading";
        if (card != null) card.setEdgeAccent(Island.ACCENT);
        LinearLayout box = layerBox(15, 15, 15, 16);
        LinearLayout row = new LinearLayout(appCtx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        IslandWidgets.SpinnerView sp = new IslandWidgets.SpinnerView(appCtx);
        sp.start();
        row.addView(sp, new LinearLayout.LayoutParams(dp(19), dp(19)));
        TextView tv = Ui.bold(appCtx, "正在读取安装包…", 14.5f, Island.INK);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(10);
        row.addView(tv, tlp);
        box.addView(row);
        applyLayer(box, 23f, true);
        return true;
    }

    /** v13.36：只要选了叠片动效就走叠片卡（安全检测开启时也生效）；检测等待/完成小动画仍沿用原有小尺寸检测卡 */
    private static boolean useStackAnim() {
        try {
            return appCtx != null && InstallStore.stackAnim(appCtx);
        } catch (Throwable t) {
            return false;
        }
    }

    private static StackCardView.Host stackHost(final Runnable onCancel, final Runnable onInstall) {
        return new StackCardView.Host() {
            public void onCancel() {
                if (onCancel != null) onCancel.run();
            }
            public void onInstall() {
                if (onInstall != null) onInstall.run();
            }
        };
    }

    static boolean showConfirmSingle(Context c, ConfirmItem item, final Runnable onCancel, final Runnable onInstall) {
        if (!ensureWindow(c)) return false;
        stopScanSpin();
        cancelHold();
        afterHide = null;
        state = "confirm";
        boolean pending = item != null && item.pending;
        boolean hasCloud = item != null && !pending && item.cloudText != null && item.cloudText.length() > 0;
        boolean risky = hasCloud && isRiskLevel(item.cloudLevel);
        // v13.19：风险弹窗不再描红边框，软件名保持正常白色；只保留风险提示文字标红
        int accent = Island.ACCENT;
        if (card != null) card.setEdgeAccent(accent);
        sessionTitle = item == null || item.label == null ? "" : item.label;
        sessionTotal = 1;
        if (useStackAnim()) {
            List<ConfirmItem> one = new ArrayList<ConfirmItem>();
            one.add(item);
            lastStackItems = one;
            StackCardView v = new StackCardView(appCtx, one, stackHost(onCancel, onInstall));
            stackView = v;
            applyLayer(v, 28f, false);
            showSideIfEnabled(onCancel, onInstall);
            return true;
        }
        lastStackItems = null;
        LinearLayout box = layerBox(15, 13, 15, 14);

        LinearLayout row = new LinearLayout(appCtx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        {
            View ic = risky ? riskIconView(item, 44f, 12f) : iconView(item, 44f, 12f);
            row.addView(ic, new LinearLayout.LayoutParams(dp(44), dp(44)));
        }
        LinearLayout col = new LinearLayout(appCtx);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = dp(12);
        TextView title = Ui.bold(appCtx, item == null || item.label == null ? "未知应用" : item.label, 17f, Island.INK);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(title);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(3);
        String subText = "你确定要安装吗？";
        int subColor = Island.SUB;
        if (pending) {
            subText = "正在准备安装包…";
            subColor = Island.SUB;
        } else if (hasCloud) {
            subText = item.cloudText;
            subColor = cloudColor(item.cloudLevel);
        }
        TextView sub = risky ? Ui.bold(appCtx, subText, 13f, subColor) : Ui.text(appCtx, subText, 13f, subColor);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(sub, slp);
        row.addView(col, clp);
        box.addView(row);

        String rightLabel = risky ? "仍然安装" : (hasCloud ? "继续安装" : "安装");
        // v13.18：风险只标红弹窗描边，按钮保持默认蓝/深灰
        box.addView(twoButtons("取消", onCancel, rightLabel, onInstall), btnsLp());
        box.setTag("classicConfirm");
        applyLayer(box, 28f, false);
        // v12.29：第二个弹窗 —— 右侧音量键旁「取消 / 安装」，与顶部确认卡同时弹出（可在弹窗设置里关闭）
        showSideIfEnabled(onCancel, onInstall);
        return true;
    }

    // =====================================================================
    // v13.14：点「安装」后的安全检测等待卡（转圈 + 检测进度）
    // =====================================================================

    private static String scanSubText(int idx, int total, String name) {
        String n = name == null ? "" : name;
        if (total > 1) return "检测 " + idx + "/" + total + " · vivo+本地库 · " + n;
        return "vivo 系统引擎 + 本地病毒库 · " + n;
    }

    static boolean showScanning(Context c, int idx, int total, String name) {
        if (!ensureWindow(c)) return false;
        stopScanSpin();
        cancelHold();
        afterHide = null;
        SideOverlay.hidePop();
        state = "scanning";
        if (card != null) card.setEdgeAccent(Island.ACCENT);
        LinearLayout box = layerBox(15, 14, 15, 15);
        LinearLayout row = new LinearLayout(appCtx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        scanSpin = new IslandWidgets.SpinnerView(appCtx);
        scanSpin.start();
        // v13.31：槽位 22dp → 30dp，完成后的盾牌/感叹号随槽位等比放大一档
        row.addView(scanSpin, new LinearLayout.LayoutParams(dp(30), dp(30)));
        LinearLayout col = new LinearLayout(appCtx);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = dp(10);
        scanTitleView = Ui.bold(appCtx, "正在安全检测…", 15.5f, Island.INK);
        scanTitleView.setSingleLine(true);
        col.addView(scanTitleView);
        scanSubView = Ui.text(appCtx, scanSubText(idx, total, name), 13f, Island.SUB);
        scanSubView.setSingleLine(true);
        scanSubView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(2);
        col.addView(scanSubView, slp);
        row.addView(col, clp);
        box.addView(row);
        applyLayer(box, 23f, false);
        return true;
    }

    static void updateScanProgress(int idx, int total, String name) {
        if (!isShowing() || !"scanning".equals(state) || scanSubView == null) return;
        String s = scanSubText(idx, total, name);
        if (!s.equals(scanSubView.getText().toString())) scanSubView.setText(s);
    }

    /** 检测通过：左侧蓝圈缩小 → 弹 02×04 珠光光环盾（v13.31），播完再进入安装 */
    static boolean showScanSuccess(String subText, final Runnable next) {
        if (!isShowing() || !"scanning".equals(state) || scanSubView == null) {
            if (next != null) next.run();
            return false;
        }
        if (scanTitleView != null) {
            scanTitleView.setText("安全检测完成");
            scanTitleView.setTextColor(Island.INK);
        }
        if (scanSubView != null) {
            if (subText != null && subText.length() > 0) scanSubView.setText(subText);
            scanSubView.setTextColor(Island.SUB);
        }
        if (scanSpin != null) scanSpin.playSuccess();
        ui.postDelayed(new Runnable() {
            public void run() {
                if ("scanning".equals(state) && next != null) next.run();
            }
        }, IslandWidgets.SpinnerView.SUCCESS_TOTAL_MS + 20L);
        return true;
    }

    /** 检测出风险：左侧蓝圈缩小 → 弹感叹号（高风险红 / 中风险黄），播完进入风险确认卡（v13.30） */
    static boolean showScanRisk(String title, String subText, boolean medium, final Runnable next) {
        if (!isShowing() || !"scanning".equals(state) || scanSubView == null) {
            if (next != null) next.run();
            return false;
        }
        int tone = medium ? Island.WARN_YELLOW : Island.ERR;
        if (scanTitleView != null) {
            scanTitleView.setText(title == null || title.length() == 0 ? "发现风险" : title);
            scanTitleView.setTextColor(Island.INK);
        }
        if (scanSubView != null) {
            if (subText != null && subText.length() > 0) scanSubView.setText(subText);
            scanSubView.setTextColor(tone);
        }
        if (scanSpin != null) scanSpin.playRisk(medium);
        ui.postDelayed(new Runnable() {
            public void run() {
                if ("scanning".equals(state) && next != null) next.run();
            }
        }, IslandWidgets.SpinnerView.RISK_TOTAL_MS + 20L);
        return true;
    }

    /** 安全检测失败/无网络时短暂提示，随后自动进入安装 */
    static void showScanFailed(final String msg, final Runnable next) {
        if (!isShowing() || !"scanning".equals(state) || scanSubView == null) {
            if (next != null) next.run();
            return;
        }
        try { if (scanSpin != null) scanSpin.stop(); } catch (Throwable t) { }
        if (scanTitleView != null) {
            scanTitleView.setText("安全检测失败");
            scanTitleView.setTextColor(Island.ERR);
        }
        if (scanSubView != null) {
            scanSubView.setTextColor(Island.ERR);
            scanSubView.setText(msg == null ? "继续安装…" : msg);
        }
        ui.postDelayed(new Runnable() {
            public void run() {
                if ("scanning".equals(state) && next != null) next.run();
            }
        }, 700L);
    }

    private static boolean isRiskLevel(int level) {
        return level == CloudScan.LEVEL_WARN || level == CloudScan.LEVEL_BAD;
    }

    private static void showSideIfEnabled(Runnable onCancel, Runnable onConfirm) {
        if (InstallStore.sideEnabled(appCtx)) SideOverlay.show(appCtx, onCancel, onConfirm);
        else SideOverlay.hideNow();
    }

    private static int cloudColor(int level) {
        if (level == CloudScan.LEVEL_SAFE) return Island.OK;
        // v13.30：高风险红，中风险黄
        if (level == CloudScan.LEVEL_BAD) return Island.ERR;
        if (level == CloudScan.LEVEL_WARN) return Island.WARN_YELLOW;
        return Island.WARN;
    }

    private static void addBatchCloudLine(LinearLayout box, List<ConfirmItem> items) {
        int bad = 0, warn = 0, safe = 0, other = 0;
        for (ConfirmItem it : items) {
            if (it == null || it.pending || it.cloudText == null || it.cloudText.length() == 0) continue;
            if (it.cloudLevel == CloudScan.LEVEL_BAD) bad++;
            else if (it.cloudLevel == CloudScan.LEVEL_WARN) warn++;
            else if (it.cloudLevel == CloudScan.LEVEL_SAFE) safe++;
            else other++;
        }
        if (bad + warn + safe + other == 0) return;
        String s;
        int color;
        if (bad > 0) {
            s = "安全检测 · 发现 " + (bad + warn) + " 个风险";
            color = Island.ERR;
        } else if (warn > 0) {
            s = "安全检测 · 发现 " + warn + " 个中风险";
            color = Island.WARN_YELLOW;
        } else if (safe > 0 && other == 0) {
            s = "安全检测 · " + safe + " 个未发现风险";
            color = Island.OK;
        } else if (safe > 0) {
            s = "安全检测 · " + safe + " 个未发现风险，" + other + " 个未确认";
            color = Island.SUB;
        } else {
            s = "安全检测 · 暂未确认安全";
            color = Island.WARN;
        }
        TextView tv = Ui.bold(appCtx, s, 12f, color);
        tv.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(7);
        box.addView(tv, lp);
    }

    static boolean showConfirmBatch(Context c, List<ConfirmItem> items, final Runnable onCancel, final Runnable onInstall) {
        return showConfirmBatch(c, items, onCancel, onInstall, 0);
    }

    static boolean showConfirmBatch(Context c, List<ConfirmItem> items, final Runnable onCancel, final Runnable onInstall, int appended) {
        if (!ensureWindow(c) || items == null || items.isEmpty()) return false;
        stopScanSpin();
        cancelHold();
        afterHide = null;
        state = "confirm";
        boolean anyRisk = false, anyBad = false, anyCloud = false;
        for (ConfirmItem it : items) {
            if (it == null || it.pending || it.cloudText == null || it.cloudText.length() == 0) continue;
            anyCloud = true;
            if (isRiskLevel(it.cloudLevel)) {
                anyRisk = true;
                if (it.cloudLevel == CloudScan.LEVEL_BAD) anyBad = true;
            }
        }
        int riskTone = anyBad ? Island.ERR : Island.WARN_YELLOW;
        if (card != null) card.setEdgeAccent(Island.ACCENT);
        sessionTitle = items.size() + " 个应用";
        sessionTotal = items.size();
        if (useStackAnim()) {
            lastStackItems = new ArrayList<ConfirmItem>(items);
            StackCardView v = new StackCardView(appCtx, items, stackHost(onCancel, onInstall), appended);
            stackView = v;
            applyLayer(v, 28f, false);
            showSideIfEnabled(onCancel, onInstall);
            return true;
        }
        lastStackItems = null;
        LinearLayout box = layerBox(15, 13, 15, 14);
        int n = items.size();
        // v13.22：风险批量卡和普通批量安装卡同一套横排布局：
        // 左边叠片图标（风险应用图标加红描边+红色感叹号），右边“N 个应用”，下面只留一句风险提示
        // v13.35：经典批量卡与叠片动效采用同一上限规则——最多展示 9 个真实图标，第 11 个起第 10 格变为「+N」（11 个即 +2）
        int show = n >= 11 ? 9 : n;
        List<Drawable> icons = new ArrayList<Drawable>();
        for (int i = 0; i < show; i++) icons.add(items.get(i).icon);
        String more = n >= 11 ? ("+" + (n - 9)) : null;
        IslandWidgets.StackIconsView sv = new IslandWidgets.StackIconsView(appCtx, icons, more, anyRisk, riskTone);
        // 图标区与右侧数量文字同处一行：图标贴左（首个图标位置固定），数量贴右；11 个以上时图标自动压缩叠距以完整容纳 9+1 格
        FrameLayout row = new FrameLayout(appCtx);
        FrameLayout.LayoutParams svlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        row.addView(sv, svlp);
        TextView qty = Ui.text(appCtx, n + " 个应用", 12.5f, Island.SUB);
        qty.setSingleLine(true);
        FrameLayout.LayoutParams qlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        row.addView(qty, qlp);
        box.addView(row);
        if (anyRisk) {
            TextView warn = Ui.bold(appCtx, anyBad ? "检测到风险，确认后才会安装" : "检测到中风险，确认后才会安装",
                    12.5f, riskTone);
            warn.setSingleLine(true);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            wlp.topMargin = dp(7);
            box.addView(warn, wlp);
        } else {
            addBatchCloudLine(box, items);
        }
        String rightLabel = anyRisk ? "仍然安装" : (anyCloud ? "继续安装" : "安装");
        box.addView(twoButtons("取消", onCancel, rightLabel, onInstall), btnsLp());
        box.setTag("classicConfirm");
        applyLayer(box, 28f, false);
        // v12.29：批量卡原地变形时侧窗保持不动（已显示则只刷新回调，不重播弹出动画）；可在弹窗设置里关闭
        showSideIfEnabled(onCancel, onInstall);
        return true;
    }

    /**
     * v12.15：私有 content:// 安装包接管不了 → 顶部灵动岛提示卡（真实悬浮窗盖在原 App 上，不是截图）
     * 「取消」→ 关掉背后的系统安装器；「去安装」→ 把已经准备好的系统安装器任务调到前台。
     */
    static boolean showOffer(Context c, String label, Drawable icon, String sub, final Runnable onCancel, final Runnable onGo) {
        if (!ensureWindow(c)) return false;
        cancelHold();
        afterHide = null;
        state = "offer";
        if (card != null) card.setEdgeAccent(Island.ACCENT);
        sessionTitle = label == null ? "" : label;
        sessionTotal = 1;
        LinearLayout box = layerBox(15, 13, 15, 14);
        ConfirmItem item = new ConfirmItem();
        item.label = label == null ? "该应用" : label;
        item.icon = icon;
        LinearLayout row = new LinearLayout(appCtx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(iconView(item, 44f, 12f), new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout col = new LinearLayout(appCtx);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = dp(12);
        TextView title = Ui.bold(appCtx, item.label, 17f, Island.INK);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(title);
        TextView subv = Ui.text(appCtx, sub == null ? "无法直接安装，需交给系统安装器" : sub, 13f, Island.SUB);
        subv.setSingleLine(true);
        subv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(3);
        col.addView(subv, slp);
        row.addView(col, clp);
        box.addView(row);
        box.addView(twoButtons("取消", onCancel, "去安装", onGo), btnsLp());
        applyLayer(box, 28f, false);
        // v12.29：提示卡同样带侧窗：音量 + 取消，音量 − 等同点「去安装」；可在弹窗设置里关闭
        showSideIfEnabled(onCancel, onGo);
        return true;
    }

    static boolean showInactive(Context c, final Runnable onCancel, final Runnable onGo) {
        if (!ensureWindow(c)) return false;
        cancelHold();
        afterHide = null;
        SideOverlay.hideNow();
        state = "inactive";
        if (card != null) card.setEdgeAccent(Island.ACCENT);
        LinearLayout box = layerBox(15, 13, 15, 14);
        TextView t = Ui.bold(appCtx, "ZapDrop未激活", 17f, Island.INK);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(t);
        TextView b = Ui.text(appCtx, "请先在「ZapDrop」中激活控制器，再安装 APK。", 13f, Island.SUB);
        b.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(3);
        box.addView(b, blp);
        box.addView(twoButtons("取消", onCancel, "去激活", onGo), btnsLp());
        applyLayer(box, 28f, false);
        return true;
    }

    private static int errorSeq = 0;
    private static Runnable errorAutoDismiss;

    static boolean showError(Context c, String title, String body, final Runnable onOk) {
        if (!ensureWindow(c)) return false;
        cancelHold();
        afterHide = null;
        SideOverlay.hideNow();
        state = "error";
        if (errorAutoDismiss != null) {
            try { ui.removeCallbacks(errorAutoDismiss); } catch (Throwable t) { }
            errorAutoDismiss = null;
        }
        final int mySeq = ++errorSeq;
        // v13.52：提示卡弹出 2 秒后自动收起（手动点「知道了」也会立即收起）
        errorAutoDismiss = new Runnable() {
            public void run() {
                if (mySeq != errorSeq || !"error".equals(state)) return;
                if (onOk != null) onOk.run();
                else hidePop(null);
            }
        };
        ui.postDelayed(errorAutoDismiss, 2000L);
        if (card != null) card.setEdgeAccent(Island.ACCENT);
        LinearLayout box = layerBox(15, 9, 15, 9);
        TextView t = Ui.bold(appCtx, title == null ? "出错了" : title, 16f, Island.INK);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(t);
        TextView b = Ui.text(appCtx, body == null ? "" : body, 12.5f, Island.SUB);
        b.setLineSpacing(dp(1.5f), 1f);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(1);
        box.addView(b, blp);
        TextView ok = actionButton("知道了", true, new View.OnClickListener() {
            public void onClick(View v) {
                if (errorAutoDismiss != null) {
                    try { ui.removeCallbacks(errorAutoDismiss); } catch (Throwable t) { }
                    errorAutoDismiss = null;
                }
                if (onOk != null) onOk.run();
            }
        });
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
        okLp.topMargin = dp(7);
        box.addView(ok, okLp);
        applyLayer(box, 28f, false);
        return true;
    }

    private static View buildInstallingLayer() {
        LinearLayout box = layerBox(15, 11, 15, 12);
        LinearLayout top = new LinearLayout(appCtx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        spin = new IslandWidgets.SpinnerView(appCtx);
        spin.start();
        top.addView(spin, new LinearLayout.LayoutParams(dp(19), dp(19)));
        nameView = Ui.bold(appCtx, "", 14.5f, Island.INK);
        lastProgressName = "";
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nlp.leftMargin = dp(10);
        top.addView(nameView, nlp);
        box.addView(top);

        LinearLayout barrow = new LinearLayout(appCtx);
        barrow.setOrientation(LinearLayout.HORIZONTAL);
        barrow.setGravity(Gravity.CENTER_VERTICAL);
        barrow.setClipChildren(false);
        barrow.setClipToPadding(false);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(32));
        blp.topMargin = dp(7);
        wave = new IslandWidgets.WaveBarView(appCtx);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(0, dp(16), 1f);
        wlp.gravity = Gravity.CENTER_VERTICAL;
        barrow.addView(wave, wlp);
        FrameLayout cell = new FrameLayout(appCtx);
        cell.setClipChildren(false);
        ring = new IslandWidgets.PctRingView(appCtx);
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(dp(32), dp(32));
        rlp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        cell.addView(ring, rlp);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(42), LinearLayout.LayoutParams.MATCH_PARENT);
        clp.leftMargin = dp(10);
        barrow.addView(cell, clp);
        box.addView(barrow, blp);
        return box;
    }

    private static View buildDoneLayer(String title, int kind, int color, String label,
                                      float prevPct, float prevShift, float prevVel) {
        LinearLayout box = layerBox(15, 11, 15, 12);
        LinearLayout top = new LinearLayout(appCtx);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView nm = Ui.bold(appCtx, title == null ? "" : title, 14.5f, Island.INK);
        nm.setSingleLine(true);
        nm.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(nm, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView lab = Ui.bold(appCtx, label, 13f, color);
        lab.setGravity(Gravity.CENTER);
        lab.setSingleLine(true);
        lab.setLetterSpacing(0.08f);
        lab.setShadowLayer(Math.max(1f, dp(4)), 0f, 0f, IslandWidgets.argb(0.45f, color));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(dp(32), ViewGroup.LayoutParams.WRAP_CONTENT);
        top.addView(lab, llp);
        box.addView(top);
        animateDoneLabel(lab);

        LinearLayout barrow = new LinearLayout(appCtx);
        barrow.setOrientation(LinearLayout.HORIZONTAL);
        barrow.setGravity(Gravity.CENTER_VERTICAL);
        barrow.setClipChildren(false);
        barrow.setClipToPadding(false);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(32));
        blp.topMargin = dp(7);
        IslandWidgets.WaveBarView w = new IslandWidgets.WaveBarView(appCtx);
        // v12.23：从安装态当前波头位置无缝续走，不再从 0 重新长出来（否则看起来进度先回退再冲到底）
        w.seed(prevPct, prevShift, prevVel);
        w.setDone(color);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(0, dp(16), 1f);
        wlp.gravity = Gravity.CENTER_VERTICAL;
        barrow.addView(w, wlp);
        FrameLayout cell = new FrameLayout(appCtx);
        cell.setClipChildren(false);
        IslandWidgets.DoneBadgeView badge = new IslandWidgets.DoneBadgeView(appCtx);
        badge.start(kind, color);
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(dp(32), dp(32));
        rlp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        cell.addView(badge, rlp);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(42), LinearLayout.LayoutParams.MATCH_PARENT);
        clp.leftMargin = dp(10);
        barrow.addView(cell, clp);
        box.addView(barrow, blp);
        return box;
    }

    // =====================================================================
    // 安装流程：确认 → 安装中 → 完成
    // =====================================================================

    /** v13.36：检测完成后按本次真正要安装的应用名，从叠片确认卡列表里取出对应图标（混合安全/风险时只取安全项） */
    private static List<ConfirmItem> pickStackInstallItems(List<ConfirmItem> src, List<String> labels) {
        if (src == null) return new ArrayList<ConfirmItem>();
        if (labels == null) return new ArrayList<ConfirmItem>(src);
        List<ConfirmItem> pool = new ArrayList<ConfirmItem>(src);
        List<ConfirmItem> out = new ArrayList<ConfirmItem>();
        for (String name : labels) {
            ConfirmItem hit = null;
            for (ConfirmItem it : pool) {
                if (it != null && it.label != null && it.label.equals(name)) {
                    hit = it;
                    break;
                }
            }
            if (hit != null) {
                pool.remove(hit);
                out.add(hit);
            }
        }
        if (out.size() == labels.size()) return out;
        List<ConfirmItem> safe = new ArrayList<ConfirmItem>();
        for (ConfirmItem it : src) {
            if (it != null && !isRiskLevel(it.cloudLevel)) safe.add(it);
        }
        if (safe.size() == labels.size()) return safe;
        return new ArrayList<ConfirmItem>(src);
    }

    /** 点「安装」/ 服务启动时：原地变成 L3 安装态（传 labels 可同时记下完成态标题） */
    static boolean beginInstall(Context c, List<String> labels) {
        if (!ensureWindow(c)) return false;
        if (labels != null && !labels.isEmpty()) {
            sessionTotal = labels.size();
            sessionTitle = labels.size() > 1 ? (labels.size() + " 个应用")
                    : (labels.get(0) == null ? "" : labels.get(0));
        }
        if ("installing".equals(state)) {
            log("beginInstall: already installing");
            return true;
        }
        cancelHold();
        stopScanSpin();
        // v12.29：进入安装态 → 侧边窗缩回，顶部从确认卡原地变成进度卡
        SideOverlay.hidePop();
        if (delayedDone != null) {
            try { ui.removeCallbacks(delayedDone); } catch (Throwable t) { }
            delayedDone = null;
        }
        afterHide = null;
        state = "installing";
        if (card != null) card.setEdgeAccent(Island.ACCENT);
        installLayerAt = SystemClock.uptimeMillis();
        // v13.23：叠片确认卡原地变成进度态（按钮下退 → 进度条滑入 → 图标逐个炸开补位）
        if (curLayer instanceof StackCardView) {
            StackCardView sv = (StackCardView) curLayer;
            if (sv.canContinueInstall()) {
                sv.startProgressFromExternal();
                stackView = sv;
                return true;
            }
        }
        // v13.36：安全检测期间卡片临时缩成小尺寸检测卡，检测通过后从检测卡自动还原为叠片进度卡（尺寸平滑放大）
        if (useStackAnim() && lastStackItems != null && !lastStackItems.isEmpty()) {
            List<ConfirmItem> use = pickStackInstallItems(lastStackItems, labels);
            if (!use.isEmpty()) {
                StackCardView sv = new StackCardView(appCtx, use, stackHost(null, null));
                sv.startProgressFromExternal();
                stackView = sv;
                lastStackItems = use;
                applyLayer(sv, 28f, false);
                return true;
            }
        }
        View layer = buildInstallingLayer();
        if (curLayer == null) applyLayer(layer, 23f, true);
        else applyLayer(layer, 23f, false);
        return true;
    }

    static void updateProgress(int idx, int total, String name, float pct) {
        if (!isShowing() || !"installing".equals(state)) return;
        if (total > 0 && (sessionTotal != total || sessionTitle == null || sessionTitle.isEmpty())) {
            sessionTotal = total;
            sessionTitle = total > 1 ? (total + " 个应用") : (name == null ? "" : name);
        }
        if (curLayer instanceof StackCardView) {
            ((StackCardView) curLayer).updateProgress(idx, total, name, pct);
            return;
        }
        if (wave != null) wave.setPct(pct);
        if (ring != null) ring.setPct(pct);
        // 应用名没变就不 setText：TextView 重新排版会触发整个悬浮窗 relayout（每 tick 一次会顿）
        if (nameView != null && name != null && !name.equals(lastProgressName)) {
            lastProgressName = name;
            nameView.setText(name);
        }
    }

    static boolean done(Context c, int okN, int failN, String failReason, Runnable onHidden, long holdMs) {
        if (!isShowing()) {
            if (!ensureWindow(c)) return false;
            state = "installing";
            installLayerAt = SystemClock.uptimeMillis() - MIN_INSTALL_SHOW_MS;
            applyLayer(buildInstallingLayer(), 23f, true);
        }
        if ("done".equals(state) || "closing".equals(state)) return true;
        // v12.23：小包往往在安装层 300ms 变形动画还没播完就装完了，直接切完成层会两层动画重叠 → 卡顿/瞬移。
        // 让安装层至少展示 480ms 再切完成态；期间波浪继续顺滑走。
        long elapsed = SystemClock.uptimeMillis() - installLayerAt;
        if ("installing".equals(state) && installLayerAt > 0L && elapsed < MIN_INSTALL_SHOW_MS) {
            final Context fc = c;
            final int fOk = okN, fFail = failN;
            final String fReason = failReason;
            final Runnable fHidden = onHidden;
            final long fHold = holdMs;
            if (delayedDone != null) {
                try { ui.removeCallbacks(delayedDone); } catch (Throwable t) { }
            }
            delayedDone = new Runnable() {
                public void run() {
                    delayedDone = null;
                    done(fc, fOk, fFail, fReason, fHidden, fHold);
                }
            };
            ui.postDelayed(delayedDone, MIN_INSTALL_SHOW_MS - elapsed);
            return true;
        }
        cancelHold();
        // v13.23：全部成功且当前是叠片动效卡：原地掉 O / K + 进度条同色打勾方块
        if (failN == 0 && okN > 0 && curLayer instanceof StackCardView) {
            StackCardView sv = (StackCardView) curLayer;
            if (sv.canContinueInstall() && sv.isProgress()) {
                state = "done";
                if (card != null) card.setEdgeAccent(Island.OK);
                afterHide = onHidden;
                sv.finishSuccess();
                long now = SystemClock.uptimeMillis();
                long extra = Math.max(0L, sv.finishTilesStart() - now);
                long hold = holdMs > 0L ? holdMs : 2000L;
                if (hold < extra + 1500L) hold = extra + 1500L;
                ui.postDelayed(holdRun, hold);
                return true;
            }
        }
        int kind = failN == 0 ? IslandWidgets.DoneBadgeView.KIND_OK
                : (okN == 0 ? IslandWidgets.DoneBadgeView.KIND_FAIL : IslandWidgets.DoneBadgeView.KIND_PART);
        int color = kind == IslandWidgets.DoneBadgeView.KIND_OK ? Island.OK
                : (kind == IslandWidgets.DoneBadgeView.KIND_FAIL ? Island.ERR : Island.WARN);
        String label = kind == IslandWidgets.DoneBadgeView.KIND_FAIL ? "失败" : "完成";
        String title = sessionTitle == null ? "" : sessionTitle;
        if (title.length() == 0) title = kind == IslandWidgets.DoneBadgeView.KIND_FAIL ? "安装失败" : "完成";
        // 完成层继承安装层波浪的当前位置/相位/速度，原地变绿续走，避免回退/跳变
        float prevPct = wave != null ? wave.displayPct() : 0f;
        float prevShift = wave != null ? wave.displayShift() : 0f;
        float prevVel = wave != null ? wave.velocity() : 0f;
        state = "done";
        if (card != null) card.setEdgeAccent(color);
        afterHide = onHidden;
        applyLayer(buildDoneLayer(title, kind, color, label, prevPct, prevShift, prevVel), 23f, false);
        ui.postDelayed(holdRun, holdMs > 0L ? holdMs : 2000L);
        return true;
    }

    private static final Runnable holdRun = new Runnable() {
        public void run() {
            if (!isShowing() || !"done".equals(state)) return;
            state = "closing";
            Island.popOut(card, new Runnable() {
                public void run() {
                    removeNow();
                    runAfterHide();
                }
            });
        }
    };
}