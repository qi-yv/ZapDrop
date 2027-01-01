package com.actctl.installer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.view.View;
import android.view.animation.AccelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/**
 * 「灵动岛」深色玻璃卡片（定稿版）：深色渐变底 + 1dp 白 10% 细边 + 顶部高光，无霓虹描边。
 * 圆角可动画（确认态 28dp ↔ 细条态 23dp）。入场（从胶囊位置 Q 弹展开）/ 退场（缩回胶囊）动画。
 */
final class Island {
    private Island() { }

    static final int INK = 0xFFFFFFFF;
    static final int SUB = 0xFF9EA3AD;
    static final int BTN_CANCEL = 0xFF2B2B30;
    static final int BTN_PRIMARY = 0xFF3378F6;
    static final int ACCENT = 0xFF6DB5FF;
    static final int OK = 0xFF4ADE9C;
    static final int ERR = 0xFFFF6E6E;
    static final int WARN = 0xFFFFB35C;
    /** v13.30：中风险专用暖黄（红色=高风险，黄色=中风险） */
    static final int WARN_YELLOW = 0xFFFFD15C;
    static final int CARD_TOP = 0xFF1A1B21;
    static final int CARD_BOT = 0xFF0A0B0E;

    static int statusBarH(Context c) {
        int h = 0;
        try {
            int id = c.getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) h = c.getResources().getDimensionPixelSize(id);
        } catch (Throwable t) { }
        return h;
    }

    // =====================================================================
    // 顶部卡片：4 款边缘样式（v12.32）
    //   classic 经典默认 / aurora 流光描边 / glass 玻璃棱镜(静态) / neon 霓虹灯管
    // =====================================================================

    static final class Card extends FrameLayout {
        private final EdgePainter painter = new EdgePainter();
        private String edgeStyle;
        private int edgeAccent = ACCENT;
        private boolean attached;
        private final Runnable edgeTick = new Runnable() {
            public void run() {
                if (!attached) return;
                invalidate();
                if (EdgePainter.isAnimated(edgeStyle)) postOnAnimation(this);
            }
        };
        private float radiusDp = 28f;
        private float radiusPx;

        Card(Context c) {
            super(c);
            radiusPx = 28f * c.getResources().getDisplayMetrics().density;
            edgeStyle = InstallStore.topStyle(c);
            setWillNotDraw(false);
            setClickable(true);
            setClipChildren(false);
            setClipToPadding(false);
        }

        float getRadiusDp() { return radiusDp; }

        void setRadiusDp(float dp) {
            radiusDp = dp;
            radiusPx = dp * getResources().getDisplayMetrics().density;
            invalidate();
        }

        /** 强调色跟随状态：安装/确认蓝，完成绿，失败红，部分成功橙 */
        void setEdgeAccent(int color) {
            if (edgeAccent == color) return;
            edgeAccent = color;
            invalidate();
        }

        void setEdgeStyle(String style) {
            if (!InstallStore.isTopStyle(style)) style = InstallStore.TOP_CLASSIC;
            if (style.equals(edgeStyle)) return;
            edgeStyle = style;
            if (attached) {
                removeCallbacks(edgeTick);
                if (EdgePainter.isAnimated(edgeStyle)) postOnAnimation(edgeTick);
            }
            invalidate();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached = true;
            if (EdgePainter.isAnimated(edgeStyle)) {
                removeCallbacks(edgeTick);
                postOnAnimation(edgeTick);
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            attached = false;
            removeCallbacks(edgeTick);
            super.onDetachedFromWindow();
        }

        @Override
        protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float d = getResources().getDisplayMetrics().density;
            float r = Math.min(radiusPx, Math.min(w, h) / 2f);
            painter.draw(cv, w, h, r, d, 1f, edgeStyle, edgeAccent, SystemClock.uptimeMillis());
        }
    }

    /** 主界面小预览：迷你顶部卡片（只画边缘 + 波浪/完成钩子示意，可按样式动画） */
    static View buildEdgePreview(Context c, String style) {
        return new EdgePreviewView(c, style);
    }

    static final class EdgePreviewView extends View {
        private final EdgePainter painter = new EdgePainter();
        private final String style;
        private final boolean animated;
        private final float density;
        private final Paint waveP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badgeP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint titleP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path wavePath = new Path();
        private final Path checkPath = new Path();
        private boolean attached;
        private final Runnable tick = new Runnable() {
            public void run() {
                if (!attached) return;
                invalidate();
                if (animated) postDelayed(this, 33);
            }
        };

        EdgePreviewView(Context c, String style) {
            super(c);
            this.style = InstallStore.isTopStyle(style) ? style : InstallStore.TOP_CLASSIC;
            this.animated = EdgePainter.isAnimated(this.style);
            this.density = c.getResources().getDisplayMetrics().density;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached = true;
            if (animated) {
                removeCallbacks(tick);
                postDelayed(tick, 33);
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            attached = false;
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = h / 3.1f;
            painter.draw(cv, w, h, r, density, 0.62f, style, OK, SystemClock.uptimeMillis());

            // 小标题占位条
            titleP.setColor(0x88FFFFFF);
            float ty = h * 0.19f, th = Math.max(2f, h * 0.085f);
            cv.drawRoundRect(w * 0.11f, ty, w * 0.36f, ty + th, th, th, titleP);

            // 迷你波浪 + 白点
            float cy = h * 0.61f;
            float x0 = w * 0.11f, x1 = w * 0.69f;
            waveP.setStyle(Paint.Style.STROKE);
            waveP.setStrokeWidth(Math.max(1.6f, density * 0.68f));
            waveP.setStrokeCap(Paint.Cap.ROUND);
            waveP.setStrokeJoin(Paint.Join.ROUND);
            waveP.setColor(OK);
            wavePath.reset();
            int seg = 44;
            for (int i = 0; i <= seg; i++) {
                float u = i / (float) seg;
                float x = x0 + (x1 - x0) * u;
                float y = cy + (float) Math.sin(u * Math.PI * 2.0 * 4.5) * h * 0.115f;
                if (i == 0) wavePath.moveTo(x, y); else wavePath.lineTo(x, y);
            }
            cv.drawPath(wavePath, waveP);
            dotP.setColor(0xFFFFFFFF);
            float dotR = Math.max(1.8f, h * 0.052f);
            cv.drawCircle(x1 + dotR * 0.4f, cy, dotR, dotP);

            // 迷你完成圆 + 对勾
            float bx = w * 0.845f, by = cy;
            float br = h * 0.205f;
            badgeP.setStyle(Paint.Style.FILL);
            badgeP.setColor(IslandWidgets.argb(0.18f, OK));
            cv.drawCircle(bx, by, br, badgeP);
            checkPath.reset();
            checkPath.moveTo(bx - br * 0.44f, by + br * 0.02f);
            checkPath.lineTo(bx - br * 0.10f, by + br * 0.36f);
            checkPath.lineTo(bx + br * 0.48f, by - br * 0.34f);
            badgeP.setStyle(Paint.Style.STROKE);
            badgeP.setStrokeWidth(Math.max(1.6f, density * 0.62f));
            badgeP.setStrokeCap(Paint.Cap.ROUND);
            badgeP.setStrokeJoin(Paint.Join.ROUND);
            badgeP.setColor(OK);
            cv.drawPath(checkPath, badgeP);
        }
    }

    /** 卡片底板 + 边缘样式绘制器（Card 与主界面预览共用同一套绘制，保证所见即所得） */
    static final class EdgePainter {
        private final Paint fillP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokeP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint softP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hiP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();
        private final RectF in = new RectF();
        private final Path clip = new Path();
        private final Matrix mat = new Matrix();

        private float bw = -1, bh = -1, br = -1, bd = -1, bScale = -1;
        private String bStyle;
        private int bAccent;
        private int accentColor = ACCENT;

        private Shader baseGrad, topHi;
        private SweepGradient auroraMain, auroraSoft, neonMain, neonGlow;
        private Shader glassTopGlow, glassLeftRefr, glassRightRefr, glassBottomRefr, glassTopLine;

        static boolean isAnimated(String style) {
            return InstallStore.TOP_AURORA.equals(style) || InstallStore.TOP_NEON.equals(style);
        }

        private static int mixColor(int c1, int c2, float t) {
            int a1 = (c1 >>> 24) & 255, r1 = (c1 >> 16) & 255, g1 = (c1 >> 8) & 255, b1 = c1 & 255;
            int a2 = (c2 >>> 24) & 255, r2 = (c2 >> 16) & 255, g2 = (c2 >> 8) & 255, b2 = c2 & 255;
            int a = Math.round(a1 + (a2 - a1) * t);
            int r = Math.round(r1 + (r2 - r1) * t);
            int g = Math.round(g1 + (g2 - g1) * t);
            int b = Math.round(b1 + (b2 - b1) * t);
            return (a << 24) | (r << 16) | (g << 8) | b;
        }

        private static int fade(int color, float factor) {
            float a = ((color >>> 24) & 255) / 255f * factor;
            return IslandWidgets.argb(a, color);
        }

        private static float smoothWave(long t, float period) {
            double p = (t % (long) period) / period;
            return (float) (0.5 - 0.5 * Math.cos(p * Math.PI * 2.0));
        }

        private void ensure(float w, float h, float r, float density, float scale, String style, int accent) {
            if (w == bw && h == bh && r == br && density == bd && scale == bScale
                    && style.equals(bStyle) && accent == bAccent) return;
            bw = w; bh = h; br = r; bd = density; bScale = scale; bStyle = style; bAccent = accent;
            accentColor = accent;
            float d = density * scale;

            if (InstallStore.TOP_GLASS.equals(style)) {
                baseGrad = new LinearGradient(0, 0, 0, h,
                        new int[]{0xFF2C313D, 0xFF181B23, 0xFF0B0C10, 0xFF07080A},
                        new float[]{0f, 0.28f, 0.78f, 1f}, Shader.TileMode.CLAMP);
            } else if (InstallStore.TOP_NEON.equals(style)) {
                baseGrad = new LinearGradient(0, 0, 0, h,
                        new int[]{0xFF15181E, 0xFF08090C},
                        new float[]{0f, 1f}, Shader.TileMode.CLAMP);
            } else {
                baseGrad = new LinearGradient(0, 0, 0, h,
                        new int[]{CARD_TOP, CARD_BOT},
                        new float[]{0f, 1f}, Shader.TileMode.CLAMP);
            }
            topHi = new LinearGradient(0, 0, w, 0,
                    new int[]{0x00FFFFFF, 0x1FFFFFFF, 0x1FFFFFFF, 0x00FFFFFF},
                    new float[]{0f, 0.18f, 0.82f, 1f}, Shader.TileMode.CLAMP);

            // 流光（02）：主光带顺时针 3.4s + 反向柔光 5.2s
            int accent2 = mixColor(accent, 0xFFFFFFFF, 0.74f);
            SweepGradient[] ar = {
                    new SweepGradient(w / 2f, h / 2f,
                            new int[]{IslandWidgets.argb(0.05f, 0xFFFFFF), IslandWidgets.argb(0.22f, accent), accent, 0xFFFFFFFF,
                                    accent2, accent, IslandWidgets.argb(0.18f, accent), IslandWidgets.argb(0.06f, 0xFFFFFF), IslandWidgets.argb(0.05f, 0xFFFFFF)},
                            new float[]{0f, 0.105f, 0.24f, 0.31f, 0.35f, 0.41f, 0.61f, 0.86f, 1f}),
                    new SweepGradient(w / 2f, h / 2f,
                            new int[]{IslandWidgets.argb(0f, accent), IslandWidgets.argb(0f, accent), IslandWidgets.argb(0.48f, accent),
                                    accent2, IslandWidgets.argb(0.16f, accent), IslandWidgets.argb(0f, accent), IslandWidgets.argb(0f, accent)},
                            new float[]{0f, 0.20f, 0.29f, 0.34f, 0.42f, 0.52f, 1f})
            };
            auroraMain = ar[0]; auroraSoft = ar[1];

            // 霓虹（07）：双热点 3.1s + 双层辉光错峰呼吸
            int[] neonColors = {IslandWidgets.argb(0.14f, 0xFFFFFF), IslandWidgets.argb(0.36f, accent), accent, 0xFFFFFFFF,
                    accent, IslandWidgets.argb(0.16f, accent), IslandWidgets.argb(0.12f, 0xFFFFFF), IslandWidgets.argb(0.35f, accent),
                    accent, accent2, accent, IslandWidgets.argb(0.18f, accent)};
            float[] neonPos = {0f, 0.105f, 0.211f, 0.267f, 0.322f, 0.483f, 0.55f, 0.661f, 0.772f, 0.828f, 0.894f, 1f};
            int[] neonGlowColors = new int[neonColors.length];
            for (int i = 0; i < neonColors.length; i++) neonGlowColors[i] = fade(neonColors[i], 0.42f);
            neonMain = new SweepGradient(w / 2f, h / 2f, neonColors, neonPos);
            neonGlow = new SweepGradient(w / 2f, h / 2f, neonGlowColors, neonPos);

            // 玻璃（04，完全静态）
            glassTopGlow = new LinearGradient(0, 0, 0, h * 0.60f,
                    IslandWidgets.argb(0.24f, 0xFFFFFF), IslandWidgets.argb(0f, 0xFFFFFF), Shader.TileMode.CLAMP);
            glassLeftRefr = new LinearGradient(0, 0, d * 2.4f, 0,
                    IslandWidgets.argb(0.27f, 0xFFFFFF), IslandWidgets.argb(0f, 0xFFFFFF), Shader.TileMode.CLAMP);
            glassRightRefr = new LinearGradient(w - d * 2.4f, 0, w, 0,
                    IslandWidgets.argb(0f, 0xFFFFFF), IslandWidgets.argb(0.19f, 0xFFFFFF), Shader.TileMode.CLAMP);
            glassBottomRefr = new LinearGradient(w * 0.68f, 0, w * 0.92f, 0,
                    new int[]{IslandWidgets.argb(0f, 0xFFFFFF), IslandWidgets.argb(0.28f, 0xFFFFFF), IslandWidgets.argb(0f, 0xFFFFFF)},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
            glassTopLine = new LinearGradient(w * 0.11f, 0, w * 0.45f, 0,
                    new int[]{IslandWidgets.argb(0f, 0xFFFFFF), IslandWidgets.argb(0.90f, 0xFFFFFF), IslandWidgets.argb(0.55f, 0xFFFFFF), IslandWidgets.argb(0f, 0xFFFFFF)},
                    new float[]{0f, 0.35f, 0.65f, 1f}, Shader.TileMode.CLAMP);
        }

        void draw(Canvas cv, float w, float h, float r, float density, float scale,
                  String style, int accent, long t) {
            if (!InstallStore.isTopStyle(style)) style = InstallStore.TOP_CLASSIC;
            ensure(w, h, r, density, scale, style, accent);
            float d = density * scale;
            rf.set(0, 0, w, h);
            clip.reset();
            clip.addRoundRect(rf, r, r, Path.Direction.CW);

            fillP.setStyle(Paint.Style.FILL);
            fillP.setShader(baseGrad);
            fillP.setAlpha(255);
            cv.drawRoundRect(rf, r, r, fillP);

            if (InstallStore.TOP_GLASS.equals(style)) drawGlass(cv, w, h, r, d);
            else if (InstallStore.TOP_NEON.equals(style)) drawNeon(cv, w, h, r, d, t);
            else if (InstallStore.TOP_AURORA.equals(style)) drawAurora(cv, w, h, r, d, t);
            else drawClassic(cv, w, h, r, d);
        }

        private void drawClassic(Canvas cv, float w, float h, float r, float d) {
            cv.save();
            cv.clipPath(clip);
            hiP.setShader(topHi);
            hiP.setStyle(Paint.Style.FILL);
            hiP.setAlpha(255);
            cv.drawRect(0, 0, w, Math.max(1f, d * 1.2f), hiP);
            cv.restore();
            float inset = d * 0.5f;
            in.set(inset, inset, w - inset, h - inset);
            strokeP.setShader(null);
            strokeP.setStyle(Paint.Style.STROKE);
            strokeP.setStrokeWidth(Math.max(1f, d));
            strokeP.setColor(0x1AFFFFFF);
            cv.drawRoundRect(in, Math.max(0f, r - inset), Math.max(0f, r - inset), strokeP);
        }

        private void drawAurora(Canvas cv, float w, float h, float r, float d, long t) {
            // 顶部保留一点内高光
            cv.save();
            cv.clipPath(clip);
            hiP.setShader(topHi);
            hiP.setStyle(Paint.Style.FILL);
            hiP.setAlpha(85);
            cv.drawRect(0, 0, w, Math.max(1f, d * 1.1f), hiP);
            cv.restore();

            float pulse = 0.70f + 0.30f * smoothWave(t, 4200f);
            softP.setStyle(Paint.Style.STROKE);
            softP.setShader(null);
            softP.setStrokeCap(Paint.Cap.ROUND);

            // 贴边内晕（呼吸）
            float w1 = d * 9f;
            softP.setStrokeWidth(w1);
            softP.setColor(IslandWidgets.argb(0.075f * pulse, accentColor));
            in.set(w1 * 0.5f, w1 * 0.5f, w - w1 * 0.5f, h - w1 * 0.5f);
            cv.drawRoundRect(in, Math.max(0f, r - w1 * 0.5f), Math.max(0f, r - w1 * 0.5f), softP);

            float w2 = d * 3.8f;
            softP.setStrokeWidth(w2);
            softP.setColor(IslandWidgets.argb(0.23f * pulse, accentColor));
            in.set(w2 * 0.5f, w2 * 0.5f, w - w2 * 0.5f, h - w2 * 0.5f);
            cv.drawRoundRect(in, Math.max(0f, r - w2 * 0.5f), Math.max(0f, r - w2 * 0.5f), softP);

            // 反向柔光（5.2s）
            mat.setRotate(90f - (t % 5200L) / 5200f * 360f, w * 0.5f, h * 0.5f);
            auroraSoft.setLocalMatrix(mat);
            softP.setShader(auroraSoft);
            softP.setStrokeWidth(d * 2.6f);
            softP.setColor(0xFFFFFFFF);
            float i2 = d * 1.7f;
            in.set(i2, i2, w - i2, h - i2);
            cv.drawRoundRect(in, Math.max(0f, r - i2), Math.max(0f, r - i2), softP);

            // 主光带（3.4s）
            mat.setRotate(-90f + (t % 3400L) / 3400f * 360f, w * 0.5f, h * 0.5f);
            auroraMain.setLocalMatrix(mat);
            strokeP.setStyle(Paint.Style.STROKE);
            strokeP.setShader(auroraMain);
            strokeP.setStrokeWidth(d * 1.8f);
            float inset = d * 0.9f;
            in.set(inset, inset, w - inset, h - inset);
            cv.drawRoundRect(in, Math.max(0f, r - inset), Math.max(0f, r - inset), strokeP);
        }

        private void drawNeon(Canvas cv, float w, float h, float r, float d, long t) {
            // 双层辉光错峰呼吸：外晕 3.6s，内晕 2.8s（相位错开 0.9s）
            float pulseOuter = 0.72f + 0.28f * smoothWave(t, 3600f);
            float pulseInner = 0.68f + 0.32f * smoothWave(t + 900L, 2800f);
            softP.setStyle(Paint.Style.STROKE);
            softP.setShader(null);
            softP.setStrokeCap(Paint.Cap.ROUND);

            float w1 = d * 11f;
            softP.setStrokeWidth(w1);
            softP.setColor(IslandWidgets.argb(0.10f * pulseOuter, accentColor));
            in.set(w1 * 0.5f, w1 * 0.5f, w - w1 * 0.5f, h - w1 * 0.5f);
            cv.drawRoundRect(in, Math.max(0f, r - w1 * 0.5f), Math.max(0f, r - w1 * 0.5f), softP);

            float w2 = d * 5f;
            softP.setStrokeWidth(w2);
            softP.setColor(IslandWidgets.argb(0.25f * pulseInner, accentColor));
            in.set(w2 * 0.5f, w2 * 0.5f, w - w2 * 0.5f, h - w2 * 0.5f);
            cv.drawRoundRect(in, Math.max(0f, r - w2 * 0.5f), Math.max(0f, r - w2 * 0.5f), softP);

            // 双热点沿灯管 3.1s 绕行
            float ang = (t % 3100L) / 3100f * 360f;
            mat.setRotate(-90f + ang, w * 0.5f, h * 0.5f);
            neonMain.setLocalMatrix(mat);
            neonGlow.setLocalMatrix(mat);

            softP.setShader(neonGlow);
            softP.setStrokeWidth(d * 4.4f);
            softP.setColor(0xFFFFFFFF);
            float i2 = d * 2.2f;
            in.set(i2, i2, w - i2, h - i2);
            cv.drawRoundRect(in, Math.max(0f, r - i2), Math.max(0f, r - i2), softP);

            strokeP.setStyle(Paint.Style.STROKE);
            strokeP.setShader(neonMain);
            strokeP.setStrokeWidth(d * 1.8f);
            strokeP.setColor(0xFFFFFFFF);
            float inset = d * 0.9f;
            in.set(inset, inset, w - inset, h - inset);
            cv.drawRoundRect(in, Math.max(0f, r - inset), Math.max(0f, r - inset), strokeP);
        }

        private void drawGlass(Canvas cv, float w, float h, float r, float d) {
            // 全部为静态高光：顶部柔光 + 两侧折射 + 底边反光 + 顶部镜面亮条
            cv.save();
            cv.clipPath(clip);
            hiP.setStyle(Paint.Style.FILL);
            hiP.setAlpha(255);
            hiP.setShader(glassTopGlow);
            cv.drawRect(0, 0, w, h * 0.60f, hiP);
            hiP.setShader(glassLeftRefr);
            cv.drawRect(0, 0, d * 2.4f, h, hiP);
            hiP.setShader(glassRightRefr);
            cv.drawRect(w - d * 2.4f, 0, w, h, hiP);
            hiP.setShader(glassBottomRefr);
            cv.drawRect(w * 0.68f, h - d * 1.6f, w * 0.92f, h, hiP);
            hiP.setShader(glassTopLine);
            cv.drawRect(w * 0.11f, d * 0.6f, w * 0.45f, d * 0.6f + d * 1.8f, hiP);
            cv.restore();

            float inset = d * 0.5f;
            in.set(inset, inset, w - inset, h - inset);
            strokeP.setShader(null);
            strokeP.setStyle(Paint.Style.STROKE);
            strokeP.setStrokeWidth(Math.max(1f, d));
            strokeP.setColor(0x30FFFFFF);
            cv.drawRoundRect(in, Math.max(0f, r - inset), Math.max(0f, r - inset), strokeP);
        }
    }

    /** 竖排内容容器 */
    static LinearLayout content(Context c) {
        LinearLayout ll = new LinearLayout(c);
        ll.setOrientation(LinearLayout.VERTICAL);
        return ll;
    }

    /** 右上角小标记：>_ */
    static final class Glyph extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        Glyph(Context c) {
            super(c);
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float s = Math.min(w, h), ox = (w - s) / 2f, oy = (h - s) / 2f, u = s / 24f;
            p.setStyle(Paint.Style.STROKE);
            p.setColor(0xE6FFFFFF);
            p.setStrokeWidth(2.2f * u);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            path.reset();
            path.moveTo(ox + 5f * u, oy + 8f * u);
            path.lineTo(ox + 11f * u, oy + 13f * u);
            path.lineTo(ox + 5f * u, oy + 18f * u);
            cv.drawPath(path, p);
            path.reset();
            path.moveTo(ox + 14f * u, oy + 18f * u);
            path.lineTo(ox + 21f * u, oy + 18f * u);
            cv.drawPath(path, p);
        }
    }

    // =====================================================================
    // 入场 / 退场动画：胶囊位置 Q 弹展开 ↔ 缩回胶囊
    // =====================================================================

    /** 入场：scale(.16,.13) → 过冲 scaleY 1.075 → 回落 1（.58s） */
    static void popIn(final View v) {
        if (v == null) return;
        v.post(new Runnable() {
            public void run() {
                int w = v.getWidth(), h = v.getHeight();
                if (w <= 0 || h <= 0) {
                    v.setAlpha(1f);
                    return;
                }
                // 过冲 scaleY 最大 1.075（以顶边为轴），绘制会超出卡片底边 ~7.5% 高度；
                // 悬浮窗 surface 只有卡片这么大 → 超出的部分被窗口边界裁掉（截图那一瞬间底角被切平）。
                // 动画期间给窗口底部临时留出余量，动画结束立即收回（触摸区仍只覆盖卡片本体）。
                final android.view.ViewGroup parent =
                        (v.getParent() instanceof android.view.ViewGroup) ? (android.view.ViewGroup) v.getParent() : null;
                if (parent != null) {
                    int head = (int) Math.ceil(h * 0.078f) + 2;
                    parent.setPadding(parent.getPaddingLeft(), parent.getPaddingTop(),
                            parent.getPaddingRight(), head);
                }
                v.setPivotX(w / 2f);
                v.setPivotY(0f);
                v.setAlpha(0f);
                ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
                a.setDuration(580);
                a.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                    public void onAnimationUpdate(ValueAnimator va) {
                        float t = (Float) va.getAnimatedValue();
                        float sx, sy;
                        if (t < 0.55f) {
                            float u = t / 0.55f;
                            float e = 1f - (float) Math.pow(1f - u, 3f);
                            sx = 0.16f + (1f - 0.16f) * e;
                            sy = 0.13f + (1.075f - 0.13f) * e;
                        } else if (t < 0.76f) {
                            float u = (t - 0.55f) / 0.21f;
                            sx = 1f + (0.997f - 1f) * u;
                            sy = 1.075f + (0.982f - 1.075f) * u;
                        } else {
                            float u = (t - 0.76f) / 0.24f;
                            sx = 0.997f + (1f - 0.997f) * u;
                            sy = 0.982f + (1f - 0.982f) * u;
                        }
                        v.setScaleX(sx);
                        v.setScaleY(sy);
                        v.setAlpha(Math.min(1f, t / 0.10f));
                    }
                });
                a.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(android.animation.Animator animation) {
                        if (parent != null && parent == v.getParent()) {
                            parent.setPadding(parent.getPaddingLeft(), parent.getPaddingTop(),
                                    parent.getPaddingRight(), 0);
                        }
                    }
                });
                a.start();
            }
        });
    }

    /** 退场：缩回胶囊（.22s），结束后执行 end */
    static void popOut(final View v, final Runnable end) {
        if (v == null || v.getWidth() <= 0 || v.getHeight() <= 0) {
            if (end != null) end.run();
            return;
        }
        // 退场锚点固定在卡片顶边中点（= 屏幕顶部摄像头处），和 popIn 的展开点一致；不依赖之前是否播过 popIn
        v.setPivotX(v.getWidth() / 2f);
        v.setPivotY(0f);
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
        a.setDuration(220);
        a.setInterpolator(new AccelerateInterpolator(1.3f));
        a.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            public void onAnimationUpdate(ValueAnimator va) {
                float t = (Float) va.getAnimatedValue();
                v.setScaleX(1f + (0.16f - 1f) * t);
                v.setScaleY(1f + (0.13f - 1f) * t);
                v.setAlpha(t > 0.8f ? Math.max(0f, (1f - t) * 5f) : 1f);
            }
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean done;
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (done) return;
                done = true;
                if (end != null) end.run();
            }
        });
        a.start();
    }
}