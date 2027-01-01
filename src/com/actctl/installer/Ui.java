package com.actctl.installer;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * 公共 UI 工具：色彩、圆角背景、品牌标记、底部导航图标、开关、弹窗卡片。
 * 主界面配色取自 AEGIS 5.51 的 MainActivity（BG #F2F8F5 / INK #14332C / MINT #0F766E …）；
 * 弹窗配色取自 AEGIS 的 InstallActivity / InstallResultUi（#F4F0F9 / #D5DDFF / #2A3969 …）。
 */
final class Ui {
    private Ui() { }

    // ---------- 主界面配色 ----------
    static final int BG = 0xFFF2F8F5;
    static final int WHITE = 0xFFFFFFFF;
    static final int INK = 0xFF14332C;
    static final int MUTED = 0xFF6F8B83;
    static final int LINE = 0xFFDCEBE5;
    static final int MINT = 0xFF0F766E;
    static final int MINT_LIGHT = 0xFFE6F5EF;
    static final int MINT_SOFT = 0xFFE4F4EE;
    static final int ACTIVE = 0xFF2FAE8A;
    static final int DANGER = 0xFFB9382C;
    static final int DANGER_BG = 0xFFFFF0EE;
    static final int CHIP_OFF_BG = 0xFFF0F4F3;
    static final int CHIP_OFF_TEXT = 0xFF93A8A2;
    static final int CHEV = 0xFFB6CCC5;
    static final int ROW_DIV = 0xFFEDF5F2;
    static final int NOTICE_TEXT = 0xFF8A5A12;
    static final int NOTICE_BG = 0xFFF0F4F3;
    static final int NOTICE_LINE = 0xFFD7E2DF;

    // ---------- 弹窗配色（AEGIS InstallActivity） ----------
    static final int DLG_CARD = 0xFFF4F0F9;
    static final int DLG_INK = 0xFF1B1B1F;
    static final int DLG_SUB = 0xFF3B3B43;
    static final int DLG_BTN_BG = 0xFFD5DDFF;
    static final int DLG_BTN_TEXT = 0xFF2A3969;
    static final int DLG_BADGE_BG = 0xFFD7DEFF;
    static final int DLG_BADGE_TEXT = 0xFF3D4C85;
    static final int DLG_ICON_BG = 0xFFE7ECFF;
    static final int DLG_LOADING = 0xFF5C5C66;
    static final int DLG_OVHINT = 0xFF3A4A7A;

    // ---------- 结果浮层配色（AEGIS InstallResultUi） ----------
    static final int RES_CARD = 0xFFF4F0FA;
    static final int RES_TITLE = 0xFF1C1B20;
    static final int RES_SUB = 0xFF4B4A57;
    static final int RES_OK_BG = 0xFFE2F4EE;
    static final int RES_FAIL_BG = 0xFFFDE7E4;

    static int dp(Context c, float v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    static final int[] ICON_COLORS = {0xFF3B82F6, 0xFF0EA5E9, 0xFF6366F1, 0xFF14B8A6, 0xFFF59E0B, 0xFFEF4444, 0xFF8B5CF6};

    static String initial(String name) {
        if (name == null || name.length() == 0) return "A";
        return name.substring(0, 1).toUpperCase();
    }

    static int iconColor(String key) {
        if (key == null) key = "";
        return ICON_COLORS[(key.hashCode() & 0x7fffffff) % ICON_COLORS.length];
    }

    static GradientDrawable round(Context c, int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    static GradientDrawable roundStroke(Context c, int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable g = round(c, fill, radiusDp);
        g.setStroke(Math.max(1, dp(c, strokeDp)), strokeColor);
        return g;
    }

    static GradientDrawable oval(Context c, int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    static Drawable ripple(Drawable content, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, null);
    }

    /** 带水波纹的圆角底 */
    static Drawable roundRipple(Context c, int color, float radiusDp, int rippleColor) {
        return ripple(round(c, color, radiusDp), rippleColor);
    }

    static TextView text(Context c, CharSequence s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setAutoLinkMask(0);
        t.setIncludeFontPadding(true);
        return t;
    }

    static TextView bold(Context c, CharSequence s, float sp, int color) {
        TextView t = text(c, s, sp, color);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    /** AEGIS 胶囊按钮：粗字 + 999 圆角 + 水波纹 */
    static TextView pill(Context c, String label, int textColor, int bgColor, float sp, float padH, float padV) {
        TextView t = bold(c, label, sp, textColor);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, padH), dp(c, padV), dp(c, padH), dp(c, padV));
        t.setBackground(ripple(round(c, bgColor, 999), 0x2614332C));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    /** 1dp 白卡片：圆角 18 + #DCEBE5 边 */
    static LinearLayout card(Context c) {
        LinearLayout ll = new LinearLayout(c);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackground(roundStroke(c, WHITE, 18, LINE, 1));
        ll.setElevation(dp(c, 1));
        return ll;
    }

    static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(ROW_DIV);
        return v;
    }

    static LinearLayout.LayoutParams lpWC() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams lpWCH(int heightDp, Context c) {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, heightDp));
    }

    static LinearLayout.LayoutParams lpww(int wDp, int hDp, Context c) {
        return new LinearLayout.LayoutParams(dp(c, wDp), dp(c, hDp));
    }

    // =====================================================================
    // 品牌标记：24 单位画布 —— 青绿圆角方块 + 白色 >_< 线描（AEGIS BrandMarkView）
    // =====================================================================
    static final class BrandMark extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rf = new RectF();

        BrandMark(Context c) {
            super(c);
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float s = Math.min(w, h);
            float ox = (w - s) / 2f, oy = (h - s) / 2f, u = s / 24f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(MINT);
            rf.set(ox, oy, ox + s, oy + s);
            cv.drawRoundRect(rf, 5f * u, 5f * u, p);

            p.setStyle(Paint.Style.STROKE);
            p.setColor(Color.WHITE);
            p.setStrokeWidth(Math.max(1f, 1.05f * u));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            // >
            path.reset();
            path.moveTo(ox + 8.5f * u, oy + 10.65f * u);
            path.lineTo(ox + 10.9f * u, oy + 12.55f * u);
            path.lineTo(ox + 8.5f * u, oy + 14.45f * u);
            cv.drawPath(path, p);
            // _
            path.reset();
            path.moveTo(ox + 12.6f * u, oy + 16.3f * u);
            path.lineTo(ox + 15f * u, oy + 16.3f * u);
            cv.drawPath(path, p);
            // <
            path.reset();
            path.moveTo(ox + 17.8f * u, oy + 11.45f * u);
            path.lineTo(ox + 16.45f * u, oy + 12.55f * u);
            path.lineTo(ox + 17.8f * u, oy + 13.65f * u);
            cv.drawPath(path, p);
        }
    }

    // =====================================================================
    // 底部导航图标：0 首页 / 1 记录 / 2 工具 / 3 设置（24 单位线描）
    // =====================================================================
    static final class NavIcon extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rf = new RectF();
        private final int kind;
        private int color = MUTED;

        NavIcon(Context c, int kind) {
            super(c);
            this.kind = kind;
        }

        void setColor(int c) {
            if (color != c) {
                color = c;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float s = Math.min(w, h);
            float ox = (w - s) / 2f, oy = (h - s) / 2f, u = s / 24f;
            p.setStyle(Paint.Style.STROKE);
            p.setColor(color);
            p.setStrokeWidth(1.85f * u);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            path.reset();
            if (kind == 0) {
                path.moveTo(ox + 3.5f * u, oy + 11f * u);
                path.lineTo(ox + 12f * u, oy + 4f * u);
                path.lineTo(ox + 20.5f * u, oy + 11f * u);
                path.lineTo(ox + 20.5f * u, oy + 19.5f * u);
                path.lineTo(ox + 14.2f * u, oy + 19.5f * u);
                path.lineTo(ox + 14.2f * u, oy + 14f * u);
                path.lineTo(ox + 9.8f * u, oy + 14f * u);
                path.lineTo(ox + 9.8f * u, oy + 19.5f * u);
                path.lineTo(ox + 3.5f * u, oy + 19.5f * u);
                path.close();
                cv.drawPath(path, p);
            } else if (kind == 1) {
                path.moveTo(ox + 4f * u, oy + 6.5f * u);
                path.lineTo(ox + 20f * u, oy + 6.5f * u);
                path.moveTo(ox + 4f * u, oy + 12f * u);
                path.lineTo(ox + 20f * u, oy + 12f * u);
                path.moveTo(ox + 4f * u, oy + 17.5f * u);
                path.lineTo(ox + 14f * u, oy + 17.5f * u);
                cv.drawPath(path, p);
            } else if (kind == 2) {
                float r = 1.2f * u;
                rf.set(ox + 4f * u, oy + 4f * u, ox + 10.2f * u, oy + 10.2f * u);
                cv.drawRoundRect(rf, r, r, p);
                rf.set(ox + 13.8f * u, oy + 4f * u, ox + 20f * u, oy + 10.2f * u);
                cv.drawRoundRect(rf, r, r, p);
                rf.set(ox + 4f * u, oy + 13.8f * u, ox + 10.2f * u, oy + 20f * u);
                cv.drawRoundRect(rf, r, r, p);
                rf.set(ox + 13.8f * u, oy + 13.8f * u, ox + 20f * u, oy + 20f * u);
                cv.drawRoundRect(rf, r, r, p);
            } else {
                cv.drawCircle(ox + 12f * u, oy + 12f * u, 3.2f * u, p);
                path.moveTo(ox + 12f * u, oy + 3f * u);
                path.lineTo(ox + 12f * u, oy + 5.2f * u);
                path.moveTo(ox + 12f * u, oy + 18.8f * u);
                path.lineTo(ox + 12f * u, oy + 21f * u);
                path.moveTo(ox + 3f * u, oy + 12f * u);
                path.lineTo(ox + 5.2f * u, oy + 12f * u);
                path.moveTo(ox + 18.8f * u, oy + 12f * u);
                path.lineTo(ox + 21f * u, oy + 12f * u);
                path.moveTo(ox + 5.6f * u, oy + 5.6f * u);
                path.lineTo(ox + 7.2f * u, oy + 7.2f * u);
                path.moveTo(ox + 16.8f * u, oy + 16.8f * u);
                path.lineTo(ox + 18.4f * u, oy + 18.4f * u);
                path.moveTo(ox + 18.4f * u, oy + 5.6f * u);
                path.lineTo(ox + 16.8f * u, oy + 7.2f * u);
                path.moveTo(ox + 7.2f * u, oy + 16.8f * u);
                path.lineTo(ox + 5.6f * u, oy + 18.4f * u);
                cv.drawPath(path, p);
            }
        }
    }

    // =====================================================================
    // 开关（仿 AEGIS AegisSwitch：轨道 46×26dp、拇指 7.5dp、开 MINT / 关灰绿）
    // =====================================================================
    static final class Switch extends View {
        interface OnChange {
            void onChanged(Switch s, boolean checked);
        }

        private static final int TRACK_OFF = 0xFFE3EDE9;
        private static final int THUMB_OFF = 0xFF8FAEA6;

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();
        private boolean checked;
        private float anim;
        private OnChange listener;
        private ValueAnimator va;

        Switch(Context c) {
            super(c);
            setClickable(true);
            setFocusable(true);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        }

        void setOnChange(OnChange l) {
            listener = l;
        }

        boolean isChecked() {
            return checked;
        }

        /** 只改状态不回调 */
        void setChecked(boolean z) {
            checked = z;
            anim = z ? 1f : 0f;
            invalidate();
        }

        @Override
        public boolean performClick() {
            super.performClick();
            if (!isEnabled()) return false;
            checked = !checked;
            animateTo(checked ? 1f : 0f);
            if (listener != null) listener.onChanged(this, checked);
            return true;
        }

        private void animateTo(float to) {
            if (va != null) va.cancel();
            va = ValueAnimator.ofFloat(anim, to);
            va.setDuration(160);
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                public void onAnimationUpdate(ValueAnimator a) {
                    anim = (Float) a.getAnimatedValue();
                    invalidate();
                }
            });
            va.start();
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            return super.onTouchEvent(e);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension(resolveSize(dp(getContext(), 46), wSpec), resolveSize(dp(getContext(), 26), hSpec));
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float d = getResources().getDisplayMetrics().density;
            float tw = 46f * d, th = 26f * d;
            float left = (w - tw) / 2f, top = (h - th) / 2f;
            float r = th / 2f;
            rf.set(left, top, left + tw, top + th);
            p.setStyle(Paint.Style.FILL);
            p.setColor(blend(TRACK_OFF, MINT, anim));
            cv.drawRoundRect(rf, r, r, p);

            float pad = 2.6f * d;
            float tr = r - pad;
            float cx = left + pad + tr + (tw - 2f * pad - 2f * tr) * anim;
            float cy = top + r;
            p.setColor(blend(THUMB_OFF, WHITE, anim));
            cv.drawCircle(cx, cy, tr, p);
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setClassName("android.widget.Switch");
            info.setCheckable(true);
            info.setChecked(checked);
        }

        private static int blend(int a, int b, float f) {
            float t = Math.max(0f, Math.min(1f, f));
            return Color.argb(
                    (int) (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * t),
                    (int) (Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                    (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                    (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
        }
    }

    // =====================================================================
    // 弹窗（AEGIS 风格：淡紫卡片 #F4F0F9 圆角 26 + 淡蓝按钮 #D5DDFF / #2A3969）
    // =====================================================================

    /** 弹窗按钮：52dp 高、圆角 14、15.5sp 粗体 */
    static TextView dlgButton(Context c, String label, View.OnClickListener l) {
        TextView t = bold(c, label, 15.5f, DLG_BTN_TEXT);
        t.setGravity(Gravity.CENTER);
        t.setBackground(ripple(round(c, DLG_BTN_BG, 14), 0x332A3969));
        t.setClickable(true);
        t.setOnClickListener(l);
        t.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 52)));
        return t;
    }

    /** 弹窗卡片容器：淡紫底、圆角 26、padding 20/24/20/20 */
    static LinearLayout dlgCard(Context c) {
        LinearLayout ll = new LinearLayout(c);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackground(round(c, DLG_CARD, 26));
        ll.setElevation(dp(c, 12));
        ll.setPadding(dp(c, 20), dp(c, 24), dp(c, 20), dp(c, 20));
        ll.setClickable(true);
        return ll;
    }

    static void showDialog(Activity a, View card) {
        if (a == null || a.isFinishing()) return;
        FrameLayout wrap = new FrameLayout(a);
        wrap.setPadding(dp(a, 20), dp(a, 24), dp(a, 20), dp(a, 24));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        wrap.addView(card, lp);
        Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(wrap);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams attrs = w.getAttributes();
            attrs.dimAmount = 0.58f;
            attrs.width = WindowManager.LayoutParams.MATCH_PARENT;
            attrs.height = WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(attrs);
        }
        d.show();
    }

    /** 自检 / 关于 类弹窗：标题 + 多行（✓/✕ 或普通文本）+ 一个「好」按钮 */
    static void showInfoDialog(Activity a, String title, List<String[]> rows, final Runnable onDismiss) {
        if (a == null || a.isFinishing()) return;
        final Dialog[] ref = new Dialog[1];
        LinearLayout card = dlgCard(a);
        TextView t = bold(a, title, 18f, DLG_INK);
        t.setGravity(Gravity.CENTER);
        card.addView(t);
        LinearLayout list = new LinearLayout(a);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(a, 10), 0, dp(a, 6));
        if (rows != null) {
            for (String[] r : rows) {
                String mark = r.length > 0 ? r[0] : "";
                String body = r.length > 1 ? r[1] : "";
                LinearLayout line = new LinearLayout(a);
                line.setOrientation(LinearLayout.HORIZONTAL);
                line.setGravity(Gravity.TOP);
                line.setPadding(0, dp(a, 5), 0, dp(a, 5));
                if (mark != null && mark.length() > 0) {
                    int mc = "✓".equals(mark) ? MINT : ("✕".equals(mark) ? DANGER : MUTED);
                    TextView g = bold(a, mark, 12f, mc);
                    g.setGravity(Gravity.CENTER);
                    line.addView(g, new LinearLayout.LayoutParams(dp(a, 20), dp(a, 20)));
                }
                TextView tv = text(a, body, 12.5f, DLG_SUB);
                tv.setLineSpacing(dp(a, 2), 1f);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                blp.leftMargin = dp(a, 4);
                line.addView(tv, blp);
                list.addView(line);
            }
        }
        card.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView btn = dlgButton(a, "好", new View.OnClickListener() {
            public void onClick(View v) {
                if (ref[0] != null) ref[0].dismiss();
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 52));
        blp.topMargin = dp(a, 10);
        card.addView(btn, blp);

        FrameLayout wrap = new FrameLayout(a);
        wrap.setPadding(dp(a, 20), dp(a, 24), dp(a, 20), dp(a, 24));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        wrap.addView(card, lp);
        final Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(wrap);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams attrs = w.getAttributes();
            attrs.dimAmount = 0.58f;
            attrs.width = WindowManager.LayoutParams.MATCH_PARENT;
            attrs.height = WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(attrs);
        }
        d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            public void onDismiss(android.content.DialogInterface di) {
                if (onDismiss != null) onDismiss.run();
            }
        });
        ref[0] = d;
        d.show();
    }
}