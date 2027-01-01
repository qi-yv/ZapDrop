package com.actctl.installer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;

import java.util.ArrayList;
import java.util.List;

/**
 * 灵动岛弹窗的定稿风小组件：转圈、波浪进度条（L3）、百分比逆时针环、完成钩子徽章、叠片图标。
 */
final class IslandWidgets {
    private IslandWidgets() { }

    static float dp(View v, float v2) {
        return v2 * v.getResources().getDisplayMetrics().density;
    }

    static int argb(float alpha, int color) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (a << 24) | (color & 0x00FFFFFF);
    }

    /** v13.30：圆润胖感叹号（高风险红 / 中风险黄），供检测动画与风险图标共用 */
    static void drawExclaimGlyph(Canvas cv, float cx, float cy, float d, float scale,
                                 int tone, boolean yellow, int alpha, Paint fillP) {
        cv.save();
        cv.translate(cx, cy);
        cv.scale(scale, scale);
        int top = yellow ? 0xFFFFEDB0 : 0xFFFFA89C;
        int bot = yellow ? 0xFFF2A92C : 0xFFE5484D;
        fillP.setStyle(Paint.Style.FILL);
        fillP.setShader(new LinearGradient(0f, -8.6f * d, 0f, 9.6f * d,
                new int[]{top, tone, bot}, new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP));
        fillP.setAlpha(alpha);
        float bw = 4.6f * d;
        RectF r = new RectF(-bw / 2f, -8.5f * d, bw / 2f, 3.3f * d);
        cv.drawRoundRect(r, bw / 2f, bw / 2f, fillP);
        cv.drawCircle(0f, 6.95f * d, 2.5f * d, fillP);
        fillP.setShader(null);
        fillP.setColor(0xFFFFFFFF);
        fillP.setAlpha(Math.round(alpha * 0.40f));
        r.set(-bw / 2f + 1.0f * d, -6.9f * d, -bw / 2f + 1.7f * d, 1.7f * d);
        cv.drawRoundRect(r, 0.35f * d, 0.35f * d, fillP);
        fillP.setAlpha(Math.round(alpha * 0.34f));
        cv.drawCircle(-0.75f * d, 6.15f * d, 0.55f * d, fillP);
        cv.restore();
        fillP.setShader(null);
        fillP.setAlpha(255);
    }

    /** 风险确认卡上的静态圆润感叹号（红=高风险，黄=中风险） */
    static final class RiskExclaimView extends View {
        private final int tone;
        private final boolean yellow;
        private final Paint fillP = new Paint(Paint.ANTI_ALIAS_FLAG);

        RiskExclaimView(Context c, int tone) {
            super(c);
            this.tone = tone;
            this.yellow = tone == Island.WARN_YELLOW;
        }

        @Override
        protected void onDraw(Canvas cv) {
            float d = getResources().getDisplayMetrics().density;
            drawExclaimGlyph(cv, getWidth() / 2f, getHeight() / 2f, d, 1.15f, tone, yellow, 255, fillP);
        }
    }

    /**
     * 二阶临界阻尼跟随器（x ∈ 0..100，v 单位 %/s）。
     * 一阶指数缓动（disp += diff*(1-exp(-dt/τ))）在目标阶跃的瞬间速度突跳，每个 tick 来一次会让进度看着「一顿一顿」；
     * 这里用弹簧模型：速度连续，目标变化先加速再缓停，tick 台阶被抹成一条顺滑的加速度曲线。
     */
    static final class Follower {
        // v12.23：修小包瞬移 / 批量回退 —— ①解析解临界阻尼（任意掉帧 dt 都不再积分过冲回退）
        // ②显示进度单调不回退 ③限最大速度：就算 100ms 就装完的小包，波浪也要顺滑走满（约 0.55s），不会瞬移
        static final float OMEGA = 18f;        // rad/s：约 0.25s 响应，跟得上 100ms tick
        static final float MAX_SPEED = 180f;   // %/s：整条 0→100 至少约 0.55s
        float x = 0f, v = 0f;

        void set(float val) {
            x = Math.max(0f, Math.min(100f, val));
            v = 0f;
        }

        /** 推进 dt 秒把显示值拉向 target，返回是否还在动（true = 需要继续逐帧刷新） */
        boolean stepTo(float target, float dtSec) {
            float tgt = Math.max(0f, Math.min(100f, target));
            if (dtSec > 0f) {
                float dt = Math.min(0.1f, dtSec);   // 掉帧/后台恢复时最多按 100ms 推进，避免瞬移
                // 临界阻尼二阶系统的解析解：x(t) = tgt + (y0 + (v0 + ω y0)t)·e^(-ωt)
                float y0 = x - tgt;
                float c = v + OMEGA * y0;
                float e = (float) Math.exp(-OMEGA * dt);
                float nx = tgt + (y0 + c * dt) * e;
                float nv = (v - OMEGA * c * dt) * e;
                // 进度只进不退
                if (nx < x) {
                    nx = x;
                    if (nv < 0f) nv = 0f;
                }
                if (nv > MAX_SPEED) nv = MAX_SPEED;
                if (nv < -MAX_SPEED) nv = -MAX_SPEED;
                float maxStep = MAX_SPEED * dt;
                if (nx - x > maxStep) nx = x + maxStep;
                if (x - nx > maxStep) nx = x - maxStep;
                if (nx > 100f) { nx = 100f; if (nv > 0f) nv = 0f; }
                if (nx < 0f) { nx = 0f; if (nv < 0f) nv = 0f; }
                if (nx >= tgt - 0.005f && nv > 0f) nv = 0f;
                x = nx;
                v = nv;
            }
            return tgt > x + 0.02f || Math.abs(v) > 0.05f;
        }
    }

    // =====================================================================
    // 转圈：19dp，底环 16% + 亮蓝 180° 弧，1.9s/圈
    // =====================================================================

    static final class SpinnerView extends View {
        // v13.31：A 方案——02 珠光盾体 + 04 光环扩散/呼吸辉光，扫描卡槽位放大到 30dp
        static final long SHRINK_MS = 150L;
        static final long SHIELD_DELAY_MS = 100L;
        static final long POP_MS = 330L;
        static final long SUCCESS_TOTAL_MS = 1000L;
        static final long RISK_TOTAL_MS = 900L;

        private static final int MODE_SPIN = 0;
        private static final int MODE_SHIELD = 1;
        private static final int MODE_RISK_RED = 2;
        private static final int MODE_RISK_YELLOW = 3;

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokeP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();
        private final Path shieldPath = new Path();
        private final Path checkPath = new Path();
        private final Path checkDst = new Path();
        private final Path bandPath = new Path();
        private final PathMeasure pm = new PathMeasure();
        private final float[] popTmp = new float[2];
        private final ValueAnimator va;
        private float angle = 0f;
        private int mode = MODE_SPIN;
        private long modeStart = 0L;
        private ValueAnimator modeVa;

        SpinnerView(Context c) {
            super(c);
            va = ValueAnimator.ofFloat(0f, 360f);
            va.setDuration(1900);
            va.setRepeatCount(ValueAnimator.INFINITE);
            va.setInterpolator(new LinearInterpolator());
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                public void onAnimationUpdate(ValueAnimator a) {
                    angle = (Float) a.getAnimatedValue();
                    invalidate();
                }
            });
        }

        void start() {
            if (!va.isStarted()) va.start();
        }

        /** 检测通过：停止转圈，原地播放「蓝圈缩小 → 02×04 珠光光环盾弹出（v13.31） */
        void playSuccess() {
            startFinish(MODE_SHIELD, SUCCESS_TOTAL_MS);
        }

        /** 检测出风险：高风险红色感叹号，中风险黄色感叹号 */
        void playRisk(boolean medium) {
            startFinish(medium ? MODE_RISK_YELLOW : MODE_RISK_RED, RISK_TOTAL_MS);
        }

        private void startFinish(int m, long dur) {
            if (mode != MODE_SPIN) return;
            mode = m;
            try { va.cancel(); } catch (Throwable t) { }
            modeStart = SystemClock.uptimeMillis();
            modeVa = ValueAnimator.ofFloat(0f, 1f);
            modeVa.setDuration(dur);
            modeVa.setInterpolator(new LinearInterpolator());
            modeVa.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                public void onAnimationUpdate(ValueAnimator a) {
                    invalidate();
                }
            });
            modeVa.start();
            invalidate();
        }

        void stop() {
            try { va.cancel(); } catch (Throwable t) { }
            if (modeVa != null) {
                try { modeVa.cancel(); } catch (Throwable t) { }
                modeVa = null;
            }
        }

        private void drawRing(Canvas cv, float cx, float cy, float d, float scale, int alpha) {
            float sw = 2.2f * d;
            // 槽位放大到 30dp 后，转圈仍保持 22dp 视觉大小并居中
            float outer = Math.min(22f * d, Math.min(getWidth(), getHeight()));
            float r = outer / 2f - sw / 2f;
            cv.save();
            cv.translate(cx, cy);
            cv.scale(scale, scale);
            cv.translate(-cx, -cy);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.BUTT);
            p.setStrokeWidth(sw);
            p.setShader(null);
            p.setColor(0x29FFFFFF);
            p.setAlpha(alpha);
            cv.drawCircle(cx, cy, r, p);
            p.setColor(Island.ACCENT);
            p.setAlpha(alpha);
            rf.set(cx - r, cy - r, cx + r, cy + r);
            cv.drawArc(rf, -90f + angle, 180f, false, p);
            cv.restore();
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float d = getResources().getDisplayMetrics().density;
            float cx = w / 2f, cy = h / 2f;
            if (mode == MODE_SPIN) {
                drawRing(cv, cx, cy, d, 1f, 255);
                return;
            }
            long elapsed = Math.max(0L, SystemClock.uptimeMillis() - modeStart);
            // 1) 蓝圈马上缩小并淡出
            if (elapsed < SHRINK_MS) {
                float k = clamp01(elapsed / (float) SHRINK_MS);
                float e = 1f - (1f - k) * (1f - k) * (1f - k);
                float sc = 1f - 0.86f * e;
                int alpha = Math.round(255f * (1f - 0.55f * e));
                drawRing(cv, cx, cy, d, sc, alpha);
            }
            // 2) 结果小图标回弹冒出（按槽位实际大小等比放大：30dp 槽位 = 22dp 设计的 1.36 倍）
            long st = elapsed - SHIELD_DELAY_MS;
            if (st < 0L) return;
            float slotK = Math.min(w, h) / 22f;
            if (mode == MODE_SHIELD) drawGlassShield(cv, cx, cy, slotK, st);
            else drawRiskMark(cv, cx, cy, slotK, st, mode == MODE_RISK_YELLOW);
        }

        /** 回弹缩放 + 轻微摆动：0→峰值（带一点过冲）→回落→稳定 */
        private void popTransform(float p, float peak) {
            if (p < 0.56f) {
                float q = p / 0.56f;
                float e = 1f - (1f - q) * (1f - q) * (1f - q);
                popTmp[0] = 0.20f + (peak - 0.20f) * e;
                popTmp[1] = -12f + 15f * e;
            } else if (p < 0.80f) {
                float q = (p - 0.56f) / 0.24f;
                popTmp[0] = peak + (0.93f - peak) * q;
                popTmp[1] = 3f - 4.5f * q;
            } else {
                float q = (p - 0.80f) / 0.20f;
                popTmp[0] = 0.93f + 0.07f * q;
                popTmp[1] = -1.5f + 1.5f * q;
            }
        }

        private static float lerp(float a, float b, float t) {
            return a + (b - a) * clamp01(t);
        }

        /** CSS 04 auraBreath：弹出时亮起，停留期间缓慢呼吸，尾段淡出 */
        private static float shieldAura(float p) {
            if (p < 0.12f) return lerp(0f, 0.70f, p / 0.12f);
            if (p < 0.37f) return lerp(0.70f, 0.34f, (p - 0.12f) / 0.25f);
            if (p < 0.65f) return lerp(0.34f, 0.58f, (p - 0.37f) / 0.28f);
            if (p < 0.91f) return lerp(0.58f, 0.32f, (p - 0.65f) / 0.26f);
            return lerp(0.32f, 0f, (p - 0.91f) / 0.09f);
        }

        private static float px(float x, float u) {
            return (x - 24f) * u;
        }

        private static float py(float y, float u) {
            return (y - 24f) * u;
        }

        /** 圆胖盾牌轮廓（48×48 viewBox，按槽位等比映射；A 方案沿用 02 的圆胖盾形） */
        private void buildShieldPath(float u) {
            shieldPath.reset();
            shieldPath.moveTo(px(24f, u), py(5.8f, u));
            shieldPath.cubicTo(px(27.2f, u), py(8.3f, u), px(30.8f, u), py(9.4f, u), px(35.2f, u), py(10f, u));
            shieldPath.cubicTo(px(38.8f, u), py(10.5f, u), px(41f, u), py(12.9f, u), px(41f, u), py(16.4f, u));
            shieldPath.lineTo(px(41f, u), py(22.2f, u));
            shieldPath.cubicTo(px(41f, u), py(30.2f, u), px(36.2f, u), py(36.6f, u), px(26f, u), py(41.4f, u));
            shieldPath.cubicTo(px(24.8f, u), py(42f, u), px(23.2f, u), py(42f, u), px(22f, u), py(41.4f, u));
            shieldPath.cubicTo(px(11.8f, u), py(36.6f, u), px(7f, u), py(30.2f, u), px(7f, u), py(22.2f, u));
            shieldPath.lineTo(px(7f, u), py(16.4f, u));
            shieldPath.cubicTo(px(7f, u), py(12.9f, u), px(9.2f, u), py(10.5f, u), px(12.8f, u), py(10f, u));
            shieldPath.cubicTo(px(17.2f, u), py(9.4f, u), px(20.8f, u), py(8.3f, u), px(24f, u), py(5.8f, u));
            shieldPath.close();
        }

        /**
         * v13.31 A 方案「珠光光环盾」：
         * 02 珠光绿盾（斜向实心渐变 + 顶部斜椭圆高光 + 内圈细线 + 斜向扫光 + 白描边）
         * + 04 外扩光环 / 呼吸辉光；对勾在峰值后描出，尺寸随 30dp 槽位整体放大。
         */
        private void drawGlassShield(Canvas cv, float cx, float cy, float k, long st) {
            float u = k * 22f / 48f;
            float p = clamp01(st / (float) POP_MS);
            popTransform(p, 1.11f);
            float scale = popTmp[0], rot = popTmp[1];
            int alpha = Math.round(255f * clamp01(st / 80f));

            // 呼吸辉光（radial 模拟 CSS blur aura，随槽位等比放大）
            float af = shieldAura(clamp01(st / 900f));
            if (af > 0.01f) {
                float gr = 10.8f * k;
                glowP.setStyle(Paint.Style.FILL);
                glowP.setShader(new RadialGradient(cx, cy, gr,
                        new int[]{argb(af * 0.88f, Island.OK), argb(af * 0.42f, Island.OK), argb(0f, Island.OK)},
                        new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP));
                glowP.setAlpha(255);
                cv.drawCircle(cx, cy, gr, glowP);
                glowP.setShader(null);
            }

            // 04 外扩光环（随槽位放大，仍收在 30dp View 内避免裁切）
            if (st < 560L) {
                float hq = clamp01(st / 560f);
                float he = 1f - (1f - hq) * (1f - hq) * (1f - hq);
                float hr = k * (8.85f + 1.45f * he);
                strokeP.setStyle(Paint.Style.STROKE);
                strokeP.setStrokeCap(Paint.Cap.ROUND);
                strokeP.setShader(new LinearGradient(cx - 9f * k, cy - 9f * k, cx + 9f * k, cy + 9f * k,
                        new int[]{0xFFF2FFF9, 0xFF8AF4C8, 0xFF2BC990},
                        new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
                strokeP.setStrokeWidth(k * (1.0f - 0.42f * hq));
                strokeP.setAlpha(Math.round(245f * (1f - hq) * (1f - hq)));
                cv.drawCircle(cx, cy, hr, strokeP);
                strokeP.setShader(null);
            }

            buildShieldPath(u);
            cv.save();
            cv.translate(cx, cy);
            cv.rotate(rot);
            cv.scale(scale, scale);

            // 底部轻投影，增加厚度感
            fillP.setStyle(Paint.Style.FILL);
            fillP.setShader(null);
            fillP.setColor(0xFF023324);
            fillP.setAlpha(Math.round(alpha * 0.28f));
            cv.save();
            cv.translate(0f, 1.2f * u);
            cv.drawPath(shieldPath, fillP);
            cv.restore();

            // 02 珠光盾体：左上浅绿 → 右下深翠的实心斜向渐变
            fillP.setStyle(Paint.Style.FILL);
            fillP.setShader(new LinearGradient(px(13f, u), py(4f, u), px(35f, u), py(44f, u),
                    new int[]{0xFFE2FFF2, 0xFF73EEBB, 0xFF28C58C, 0xFF0D8C64},
                    new float[]{0f, 0.34f, 0.68f, 1f}, Shader.TileMode.CLAMP));
            fillP.setAlpha(alpha);
            cv.drawPath(shieldPath, fillP);
            fillP.setShader(null);

            // 盾内高光、内圈、扫光，裁切在盾体内
            cv.save();
            cv.clipPath(shieldPath);

            // 顶部斜椭圆高光（02 珠光感）
            cv.save();
            float hcx = px(19.5f, u), hcy = py(12.8f, u);
            cv.rotate(-16f, hcx, hcy);
            rf.set(hcx - 11.2f * u, hcy - 4.6f * u, hcx + 11.2f * u, hcy + 4.6f * u);
            fillP.setStyle(Paint.Style.FILL);
            fillP.setColor(0xFFFFFFFF);
            fillP.setAlpha(Math.round(alpha * 0.38f));
            cv.drawOval(rf, fillP);
            cv.restore();

            // 内圈细线（玻璃厚度感）
            cv.save();
            cv.scale(0.84f, 0.84f);
            strokeP.setStyle(Paint.Style.STROKE);
            strokeP.setShader(null);
            strokeP.setStrokeWidth(1.0f * u / 0.84f);
            strokeP.setColor(0xFFFFFFFF);
            strokeP.setAlpha(Math.round(alpha * 0.20f));
            cv.drawPath(shieldPath, strokeP);
            cv.restore();

            // 02 斜向扫光：st 260~680ms 自左向右扫过
            float sq = (st - 260f) / 420f;
            if (sq > 0f && sq < 1f) {
                float se = sq * sq * (3f - 2f * sq);
                float bx = lerp(-34f, 28f, se);
                bandPath.reset();
                bandPath.moveTo(px(bx - 8f, u), py(0f, u));
                bandPath.lineTo(px(bx - 2f, u), py(0f, u));
                bandPath.lineTo(px(bx - 14f, u), py(54f, u));
                bandPath.lineTo(px(bx - 20f, u), py(54f, u));
                bandPath.close();
                fillP.setStyle(Paint.Style.FILL);
                fillP.setShader(null);
                fillP.setColor(0xFFFFFFFF);
                fillP.setAlpha(Math.round(alpha * 0.42f * (float) Math.sin(Math.PI * sq)));
                cv.drawPath(bandPath, fillP);
            }
            cv.restore();

            // 02 外白描边
            strokeP.setStyle(Paint.Style.STROKE);
            strokeP.setStrokeJoin(Paint.Join.ROUND);
            strokeP.setStrokeCap(Paint.Cap.ROUND);
            strokeP.setShader(null);
            strokeP.setStrokeWidth(1.5f * u);
            strokeP.setColor(0xFFF4FFF9);
            strokeP.setAlpha(Math.round(alpha * 0.72f));
            cv.drawPath(shieldPath, strokeP);

            // 白色圆头对勾（从峰值后描出）+ 深绿投影
            float ck = clamp01((st - 110f) / 260f);
            if (ck > 0f) {
                float ce = 1f - (1f - ck) * (1f - ck);
                checkPath.reset();
                checkPath.moveTo(px(16.4f, u), py(24f, u));
                checkPath.lineTo(px(21.6f, u), py(29.2f, u));
                checkPath.lineTo(px(31.8f, u), py(18.4f, u));
                Path drawPath = checkPath;
                if (ce < 0.999f) {
                    pm.setPath(checkPath, false);
                    checkDst.reset();
                    pm.getSegment(0f, pm.getLength() * ce, checkDst, true);
                    drawPath = checkDst;
                }
                // 深绿投影
                cv.save();
                cv.translate(0f, 0.9f * u);
                strokeP.setStrokeCap(Paint.Cap.ROUND);
                strokeP.setStrokeJoin(Paint.Join.ROUND);
                strokeP.setColor(0xFF04402C);
                strokeP.setStrokeWidth(5.0f * u);
                strokeP.setAlpha(Math.round(alpha * 0.50f));
                cv.drawPath(drawPath, strokeP);
                cv.restore();
                // 白色对勾
                strokeP.setColor(0xFFFFFFFF);
                strokeP.setStrokeWidth(4.5f * u);
                strokeP.setAlpha(alpha);
                cv.drawPath(drawPath, strokeP);
            }

            cv.restore();
            strokeP.setAlpha(255);
            fillP.setAlpha(255);
        }

        /** 风险感叹号：圆润粗感叹号（红色=高风险，黄色=中风险），带柔光爆发 + 扩散环 */
        private void drawRiskMark(Canvas cv, float cx, float cy, float d, long st, boolean yellow) {
            float p = clamp01(st / (float) POP_MS);
            popTransform(p, 1.11f);
            float scale = popTmp[0], rot = popTmp[1];
            int alpha = Math.round(255f * clamp01(st / 70f));
            int main = yellow ? Island.WARN_YELLOW : Island.ERR;

            // 柔光爆发
            if (st < 520L) {
                float gq = clamp01(st / 520f);
                float ge = 1f - (1f - gq) * (1f - gq);
                float gr = d * (6.8f + 3.7f * ge);
                float fade = 1f - gq;
                glowP.setStyle(Paint.Style.FILL);
                glowP.setShader(new RadialGradient(cx, cy, gr,
                        new int[]{argb(fade * 0.72f, main), argb(fade * 0.28f, main), argb(0f, main)},
                        new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
                glowP.setAlpha(255);
                cv.drawCircle(cx, cy, gr, glowP);
                glowP.setShader(null);
            }

            // 外扩冲击环
            if (st < 480L) {
                float hq = clamp01(st / 480f);
                float he = 1f - (1f - hq) * (1f - hq) * (1f - hq);
                float hr = d * (8.3f + 2.1f * he);
                strokeP.setStyle(Paint.Style.STROKE);
                strokeP.setShader(null);
                strokeP.setColor(main);
                strokeP.setStrokeWidth(d * (1.2f - 0.55f * hq));
                strokeP.setAlpha(Math.round(225f * (1f - hq) * (1f - hq)));
                cv.drawCircle(cx, cy, hr, strokeP);
            }

            cv.save();
            cv.translate(cx, cy);
            cv.rotate(rot);
            drawExclaimGlyph(cv, 0f, 0f, d, scale, main, yellow, alpha, fillP);
            cv.restore();
            strokeP.setAlpha(255);
        }

        private static float clamp01(float v) {
            return v < 0f ? 0f : (v > 1f ? 1f : v);
        }
    }

    // =====================================================================
    // 波浪进度条（定稿 L3）：
    //   4.0s / 波长 40dp / 振幅 4.2dp / 线粗 4.4dp 等宽
    //   单条波浪 + 渐变尾（左 35% → 100% 蓝 → 右浅蓝）；白点贴波头起伏并呼吸
    //   未完成段才有直线轨道；走到 100% 完成时冻结当前相位、变绿、白点保留绿光
    // =====================================================================

    static final class WaveBarView extends View {
        private static final long PERIOD_MS = 2200L;
        private static final long PULSE_MS = 2000L;

        private float pct = 0f;      // 目标进度
        private final Follower f = new Follower();   // 显示进度：二阶临界阻尼跟随目标
        private long lastFrameMs = 0L;
        private boolean done = false;
        private int stateColor = Island.ACCENT;
        private long t0 = SystemClock.uptimeMillis();
        private float frozenShift = 0f;

        private final Paint waveP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint endP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final float d;
        private final float wl, amp, stroke, k, glowR;
        private LinearGradient waveShader;
        private float shaderW = -1f;
        private RadialGradient glowShader;
        private int glowColor = 0;

        WaveBarView(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            wl = 42f * d;
            amp = 3.2f * d;
            stroke = 4.2f * d;
            k = amp * 1.33f;
            glowR = 11f * d;
            waveP.setStyle(Paint.Style.STROKE);
            waveP.setStrokeCap(Paint.Cap.ROUND);
            waveP.setStrokeJoin(Paint.Join.ROUND);
            trackP.setStyle(Paint.Style.STROKE);
            trackP.setStrokeCap(Paint.Cap.ROUND);
            trackP.setColor(0x1FFFFFFF);
            dotP.setStyle(Paint.Style.FILL);
            dotP.setColor(0xFFFFFFFF);
            glowP.setStyle(Paint.Style.FILL);
            endP.setStyle(Paint.Style.FILL);
            endP.setColor(0x42FFFFFF);
        }

        void reset() {
            pct = 0f;
            f.set(0f);
            lastFrameMs = 0L;
            done = false;
            stateColor = Island.ACCENT;
            t0 = SystemClock.uptimeMillis();
            frozenShift = 0f;
            invalidate();
        }

        void setPct(float p) {
            if (done) return;
            float q = Math.max(0f, Math.min(100f, p));
            if (q <= pct) return;   // 安装中目标只升不降，避免批量安装回退
            pct = q;
            postInvalidateOnAnimation();
        }

        /** v12.23：完成层不是从 0 重新长出来 —— 继承安装层当前波头位置/相位/速度，原地变绿继续走完 */
        void seed(float p, float shift, float vel) {
            float q = Math.max(0f, Math.min(100f, p));
            pct = q;
            f.set(q);
            f.v = Math.max(0f, Math.min(Follower.MAX_SPEED, vel));
            long now = SystemClock.uptimeMillis();
            long back = (long) (Math.max(0f, shift) / Math.max(0.01f, wl) * PERIOD_MS);
            t0 = now - back;
            frozenShift = shift;
            done = false;
            lastFrameMs = 0L;
            postInvalidateOnAnimation();
        }

        float displayPct() {
            return Math.max(0f, Math.min(100f, f.x));
        }

        float displayShift() {
            return curShift();
        }

        float velocity() {
            return f.v;
        }

        /** 进入完成态：冻结当前相位、目标设 100、换状态色（绿/红/琥珀）；波头由 Follower 顺滑填满到终点后停住 */
        void setDone(int color) {
            if (!done) frozenShift = curShift();
            done = true;
            stateColor = color;
            pct = 100f;
            invalidate();
        }

        private long elapsed() {
            long el = (SystemClock.uptimeMillis() - t0) % PERIOD_MS;
            if (el < 0) el += PERIOD_MS;
            return el;
        }

        private float curShift() {
            if (done) return frozenShift;
            return elapsed() / (float) PERIOD_MS * wl;
        }

        private boolean bumpUp(int n) {
            int m = ((n % 2) + 2) % 2;
            return m == 0;
        }

        /** 组装波浪路径：每半波长一段三次贝塞尔（控制点拉 1.33×振幅，近似正弦） */
        private void buildPath(Path dst, float px, float shift, float cy,
                               float wlLocal, float kLocal) {
            dst.reset();
            float h = wlLocal / 2f;
            int n = (int) Math.floor(shift / h) - 1;
            float xb = n * h - shift;
            dst.moveTo(xb, cy);
            int guard = 0;
            while (xb < px + wlLocal && guard++ < 160) {
                float s = bumpUp(n) ? -1f : 1f;
                dst.cubicTo(xb + 0.364f * h, cy + s * kLocal,
                        xb + 0.636f * h, cy + s * kLocal,
                        xb + h, cy);
                xb += h;
                n++;
            }
        }

        /** 曲线在 x 处的 y（与 buildPath 同一几何） */
        private float waveY(float x, float shift, float cy) {
            float h = wl / 2f;
            int n = (int) Math.floor((x + shift) / h);
            float s = bumpUp(n) ? -1f : 1f;
            float t = (x + shift) / h - n;
            return cy + s * 3f * t * (1f - t) * k;
        }

        private void ensureGlowShader(int color) {
            if (glowShader != null && glowColor == color) return;
            glowColor = color;
            glowShader = new RadialGradient(0f, 0f, Math.max(1f, glowR),
                    new int[]{argb(0.62f, color), argb(0.20f, color), color & 0x00FFFFFF},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        }

        private static int lighten(int color, float f) {
            int r = (color >> 16) & 0xFF, g = (color >> 8) & 0xFF, b = color & 0xFF;
            r = r + Math.round((255 - r) * f);
            g = g + Math.round((255 - g) * f);
            b = b + Math.round((255 - b) * f);
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }

        @Override
        protected void onDraw(Canvas cv) {
            float W = getWidth(), H = getHeight();
            if (W <= 0 || H <= 0) return;
            float cy = H / 2f;
            long now = SystemClock.uptimeMillis();
            if (lastFrameMs == 0L) lastFrameMs = now;
            float dt = Math.max(0f, Math.min(100f, (float) (now - lastFrameMs)));
            lastFrameMs = now;
            boolean moving = f.stepTo(pct, dt / 1000f);
            float p = Math.max(0f, Math.min(100f, f.x));
            float px = W * p / 100f;
            float shift = curShift();
            int color = done ? stateColor : Island.ACCENT;

            // ① 完整底轨 + 末端小点：0% 时也有完整轨道，起点不会空一块
            trackP.setStrokeWidth(2.0f * d);
            cv.drawLine(0f, cy, W, cy, trackP);
            if (!done) {
                float r2 = 1.9f * d;
                cv.drawCircle(W - r2, cy, r2, endP);
                endP.setColor(0x42FFFFFF);
            }

            if (px > 0.3f) {
                cv.save();
                cv.clipRect(0f, 0f, px, H);

                // 单层主波浪：先画一层宽而淡的外发光，再画蓝白渐变主线
                buildPath(path, px, shift, cy, wl, k);
                waveP.setStrokeWidth(8.4f * d);
                waveP.setShader(null);
                waveP.setColor(argb(done ? 0.26f : 0.19f, color));
                cv.drawPath(path, waveP);
                waveP.setStrokeWidth(stroke);
                waveP.setAlpha(255);
                if (done) {
                    waveP.setShader(null);
                    waveP.setColor(stateColor);
                } else {
                    if (waveShader == null || shaderW != W) {
                        shaderW = W;
                        waveShader = new LinearGradient(0, 0, W, 0,
                                new int[]{0x526DB5FF, 0xFF6DB5FF, 0xFFA7D8FF},
                                new float[]{0f, 0.30f, 1f}, Shader.TileMode.CLAMP);
                    }
                    waveP.setShader(waveShader);
                }
                cv.drawPath(path, waveP);
                waveP.setShader(null);
                cv.restore();
            }

            // ⑤ 波头：柔和光晕 + 彩色光珠 + 呼吸白芯（盖住裁剪硬边，收口更圆润）
            float hx = px;
            float hy = waveY(hx, shift, cy);
            long pt = (now - t0) % PULSE_MS;
            if (pt < 0) pt += PULSE_MS;
            float pulse = 1f + 0.14f * (0.5f - 0.5f * (float) Math.cos(2d * Math.PI * pt / PULSE_MS));
            ensureGlowShader(color);
            glowP.setShader(glowShader);
            cv.save();
            cv.translate(hx, hy);
            cv.scale(pulse, pulse);
            cv.drawCircle(0f, 0f, glowR, glowP);
            cv.restore();
            glowP.setShader(null);
            if (px > 0.3f || done) {
                dotP.setColor(lighten(color, 0.38f));
                cv.drawCircle(hx, hy, 4.3f * d, dotP);
                dotP.setColor(0xFFFFFFFF);
                cv.drawCircle(hx, hy, 2.8f * d * pulse, dotP);
            }

            if (!done || moving) postInvalidateOnAnimation();
        }
    }

    // =====================================================================
    // 百分比逆时针进度环（32dp，外圈包住百分号）
    // =====================================================================

    static final class PctRingView extends View {
        private final Paint trackP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint haloP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arcP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();
        private float target = 0f;
        private final Follower f = new Follower();   // 与波浪条同一套二阶跟随
        private long lastFrameMs = 0L;
        private LinearGradient arcShader;
        private float shaderDx = -1f, shaderDy = -1f;

        PctRingView(Context c) {
            super(c);
            trackP.setStyle(Paint.Style.STROKE);
            trackP.setColor(0x24FFFFFF);
            // 光晕用「底层加粗半透明圆弧」实现（硬件加速友好），不再用软件层 + shadowLayer
            glowP.setStyle(Paint.Style.STROKE);
            glowP.setStrokeCap(Paint.Cap.ROUND);
            glowP.setColor(IslandWidgets.argb(0.10f, Island.ACCENT));
            haloP.setStyle(Paint.Style.STROKE);
            haloP.setStrokeCap(Paint.Cap.ROUND);
            haloP.setColor(IslandWidgets.argb(0.24f, Island.ACCENT));
            arcP.setStyle(Paint.Style.STROKE);
            arcP.setColor(Island.ACCENT);
            arcP.setStrokeCap(Paint.Cap.ROUND);
            tipP.setStyle(Paint.Style.FILL);
            textP.setColor(0xFFB7DFFF);
            textP.setTypeface(Typeface.DEFAULT_BOLD);
            textP.setTextAlign(Paint.Align.CENTER);
            textP.setTextSize(9.6f * c.getResources().getDisplayMetrics().scaledDensity);
        }

        void setPct(float p) {
            float q = Math.max(0f, Math.min(100f, p));
            if (q <= target) return;   // 进度环目标同样只升不降
            target = q;
            postInvalidateOnAnimation();   // 启动逐帧缓动（onDraw 里会自己续帧直到稳定）
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f, cy = h / 2f;
            float scale = Math.min(w, h) / 36f;       // 设计稿 viewBox 36
            float r = 14.8f * scale;                  // 略收半径，给外圈柔光留出 0.5–1dp 空间
            float sw = 3.0f * scale;

            // 显示值二阶临界阻尼跟随目标（与波浪条同款，数字/弧线/光晕一起顺滑走）
            long now = SystemClock.uptimeMillis();
            if (lastFrameMs == 0L) lastFrameMs = now;
            float dt = Math.max(0f, Math.min(100f, (float) (now - lastFrameMs)));
            lastFrameMs = now;
            boolean moving = f.stepTo(target, dt / 1000f);
            float disp = Math.max(0f, Math.min(100f, f.x));
            if (moving) postInvalidateOnAnimation();

            trackP.setStrokeWidth(sw);
            cv.drawCircle(cx, cy, r, trackP);
            rf.set(cx - r, cy - r, cx + r, cy + r);
            // 12 点开始，负 sweep = 逆时针
            float sweep = -360f * disp / 100f;
            if (Math.abs(sweep) > 0.5f) {
                glowP.setStrokeWidth(sw + 2.8f * scale);
                cv.drawArc(rf, 270f, sweep, false, glowP);
                haloP.setStrokeWidth(sw + 1.2f * scale);
                cv.drawArc(rf, 270f, sweep, false, haloP);
                if (arcShader == null || shaderDx != w || shaderDy != h) {
                    shaderDx = w;
                    shaderDy = h;
                    arcShader = new LinearGradient(cx - r, cy + r, cx + r, cy - r,
                            new int[]{0xFF4F9FFF, 0xFF74BDFF, 0xFFB6E4FF},
                            new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
                }
                arcP.setStrokeWidth(sw);
                arcP.setShader(arcShader);
                cv.drawArc(rf, 270f, sweep, false, arcP);
                arcP.setShader(null);
                // 弧尖一颗小光点：进度推进到哪，亮点就跟到哪
                double ang = Math.toRadians(270.0d + sweep);
                float tx = cx + (float) (Math.cos(ang) * r);
                float ty = cy + (float) (Math.sin(ang) * r);
                tipP.setColor(IslandWidgets.argb(0.35f, Island.ACCENT));
                cv.drawCircle(tx, ty, 3.0f * scale, tipP);
                tipP.setColor(0xF2FFFFFF);
                cv.drawCircle(tx, ty, 1.45f * scale, tipP);
            }
            String s = Math.round(disp) + "%";
            float inner = Math.max(1f, 2f * r - sw);
            float baseSize = 9.6f * getResources().getDisplayMetrics().scaledDensity;
            textP.setTextSize(baseSize);
            float tw = textP.measureText(s);
            if (tw > inner * 0.96f && tw > 0f) {
                textP.setTextSize(baseSize * (inner * 0.96f / tw));
            }
            float ty = cy - (textP.descent() + textP.ascent()) / 2f;
            cv.drawText(s, cx, ty, textP);
        }
    }

    // =====================================================================
    // 完成钩子徽章（32dp）：回弹弹出 + 打勾自绘 + 扩散光环
    //   kind: 0 成功(✓) / 1 失败(✕) / 2 部分失败(!)
    // =====================================================================

    static final class DoneBadgeView extends View {
        static final int KIND_OK = 0;
        static final int KIND_FAIL = 1;
        static final int KIND_PART = 2;

        private static final PathInterpolator POP_IP = new PathInterpolator(0.2f, 1.7f, 0.4f, 1f);

        private final Paint bgP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokeP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path checkPath = new Path();
        private final Path partial = new Path();
        private final PathMeasure pm = new PathMeasure();

        private int kind = KIND_OK;
        private int color = Island.OK;
        private ValueAnimator anim;
        private float ms = 0f;
        /** 24 单位盒换算成像素后的半宽：12u = 10.5dp（之前误用 12dp，导致钩子整体偏左上 1.5dp） */
        private final float boxOff;

        DoneBadgeView(Context c) {
            super(c);
            bgP.setStyle(Paint.Style.FILL);
            strokeP.setStyle(Paint.Style.STROKE);
            strokeP.setStrokeCap(Paint.Cap.ROUND);
            strokeP.setStrokeJoin(Paint.Join.ROUND);
            ringP.setStyle(Paint.Style.STROKE);
            textP.setTypeface(Typeface.DEFAULT_BOLD);
            textP.setTextAlign(Paint.Align.CENTER);
            float d = c.getResources().getDisplayMetrics().density;
            float u = 21f * d / 24f;   // 21dp 图标盒，viewBox 24
            boxOff = 12f * u;
            checkPath.moveTo(6.2f * u, 12.4f * u);
            checkPath.lineTo(9.8f * u, 16.0f * u);
            checkPath.lineTo(17.8f * u, 7.4f * u);
            partial.moveTo(7.2f * u, 8.6f * u);
            partial.lineTo(16.8f * u, 15.4f * u);
            partial.moveTo(16.8f * u, 8.6f * u);
            partial.lineTo(7.2f * u, 15.4f * u);
            strokeP.setStrokeWidth(3.2f * d * (21f / 24f));
            ringP.setStrokeWidth(2f * d);
            textP.setTextSize(15f * c.getResources().getDisplayMetrics().scaledDensity);
        }

        void start(int kind, int color) {
            this.kind = kind;
            this.color = color;
            bgP.setColor(argb(0.22f, color));
            strokeP.setColor(color);
            ringP.setColor(color);
            textP.setColor(color);
            if (anim != null) {
                try { anim.cancel(); } catch (Throwable t) { }
            }
            ms = 0f;
            anim = ValueAnimator.ofFloat(0f, 1200f);
            anim.setDuration(1200);
            anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                public void onAnimationUpdate(ValueAnimator a) {
                    ms = (Float) a.getAnimatedValue();
                    invalidate();
                }
            });
            anim.start();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas cv) {
            if (anim == null) return;
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float d = getResources().getDisplayMetrics().density;
            float cx = w / 2f, cy = h / 2f;
            float radius = 16f * d;

            // ① 扩散光环：60ms 起 700ms，scale .55→1.9，alpha .75→0
            if (ms > 60f) {
                float u = Math.min(1f, (ms - 60f) / 700f);
                float rs = 0.55f + (1.9f - 0.55f) * u;
                ringP.setAlpha(Math.round(0.75f * (1f - u) * 255f));
                cv.drawCircle(cx, cy, radius * rs, ringP);
            }

            // ② 徽章本体：0–550ms 回弹弹出（.2→1，带过冲）
            float popT = Math.min(1f, ms / 550f);
            float s = POP_IP.getInterpolation(popT);
            if (s <= 0.01f) {
                if (ms < 1200f) postInvalidateOnAnimation();
                return;
            }
            cv.save();
            cv.translate(cx, cy);
            cv.scale(s, s);
            cv.translate(-cx, -cy);
            cv.drawCircle(cx, cy, radius, bgP);

            if (kind == KIND_OK) {
                // ③ 打勾自绘：120ms 起 320ms；checkPath 在 24 单位盒里，盒心偏移取 12u（=10.5dp）
                if (ms > 120f) {
                    float frac = Math.max(0f, Math.min(1f, (ms - 120f) / 320f));
                    pm.setPath(checkPath, false);
                    float len = pm.getLength();
                    partial.reset();
                    if (frac > 0f) pm.getSegment(0f, len * frac, partial, true);
                    if (frac < 1f) postInvalidateOnAnimation();
                    strokeP.setAlpha(255);
                    cv.save();
                    cv.translate(cx - boxOff, cy - boxOff);
                    cv.drawPath(partial, strokeP);
                    cv.restore();
                }
            } else if (kind == KIND_FAIL) {
                float frac = Math.max(0f, Math.min(1f, (ms - 120f) / 280f));
                if (frac > 0f) {
                    strokeP.setAlpha(Math.round(255f * frac));
                    cv.save();
                    cv.translate(cx - boxOff, cy - boxOff);
                    cv.drawPath(partial, strokeP);
                    cv.restore();
                    strokeP.setAlpha(255);
                }
            } else {
                float frac = Math.max(0f, Math.min(1f, (ms - 120f) / 280f));
                if (frac > 0f) {
                    textP.setAlpha(Math.round(255f * frac));
                    float ty = cy - (textP.descent() + textP.ascent()) / 2f;
                    cv.drawText("!", cx, ty, textP);
                    textP.setAlpha(255);
                }
            }
            cv.restore();

            if (ms < 1200f) postInvalidateOnAnimation();
        }
    }

    // =====================================================================
    // 叠片图标（批量确认卡）：最多 5 格
    //   扇形错开：角度按位置均分（中间 0°，左右最大 ±9°），竖向中间上抬
    //   >5 个：只画前 4 个图标，第 5 格 = 白底黑字「+N」倒角方片（同 44dp / 13dp 圆角 / 黑环）
    // =====================================================================

    static final class StackIconsView extends View {
        private final List<Drawable> icons = new ArrayList<Drawable>();
        private String overflowText;
        private int slotCount;
        private boolean risky;
        private int riskColor = Island.ERR;
        private final Paint bgP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint markP = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final RectF rf = new RectF();

        StackIconsView(Context c, List<Drawable> icons, String overflowText) {
            this(c, icons, overflowText, false);
        }

        StackIconsView(Context c, List<Drawable> icons, String overflowText, boolean risky) {
            this(c, icons, overflowText, risky, Island.ERR);
        }

        StackIconsView(Context c, List<Drawable> icons, String overflowText, boolean risky, int riskColor) {
            super(c);
            if (icons != null) this.icons.addAll(icons);
            this.overflowText = overflowText;
            this.risky = risky;
            int rc = risky ? riskColor : Island.ERR;
            this.riskColor = rc;
            slotCount = this.icons.size() + (overflowText != null ? 1 : 0);
            if (slotCount <= 0) slotCount = 1;
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            bgP.setStyle(Paint.Style.FILL);
            textP.setColor(0xFF16171B);
            textP.setTypeface(Typeface.DEFAULT_BOLD);
            textP.setTextAlign(Paint.Align.CENTER);
            textP.setTextSize(13f * c.getResources().getDisplayMetrics().scaledDensity);
            borderP.setStyle(Paint.Style.STROKE);
            borderP.setStrokeWidth(Math.max(2f, 2f * c.getResources().getDisplayMetrics().density));
            borderP.setColor(rc);
            markP.setColor(rc);
            markP.setTypeface(Typeface.DEFAULT_BOLD);
            markP.setTextAlign(Paint.Align.CENTER);
            markP.setTextSize(24f * c.getResources().getDisplayMetrics().scaledDensity);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            float d = getResources().getDisplayMetrics().density;
            int slots = Math.max(1, slotCount);
            // v13.28：与经典单应用卡图标同尺寸同起点（44dp，首个图标贴左，不再有 4dp 内缩和 52dp 行高）
            int w = (int) (d * (44f + 31f * (slots - 1)) + 0.5f);
            int h = (int) (d * 44f + 0.5f);
            setMeasuredDimension(resolveSize(w, wSpec), resolveSize(h, hSpec));
        }

        @Override
        protected void onDraw(Canvas cv) {
            float d = getResources().getDisplayMetrics().density;
            float icon = 44f * d;
            float half = icon / 2f;
            float step = 31f * d;
            // v13.35：图标区铺满整行时，右侧预留「N 个应用」文字空间；槽位多时自动收紧叠距，保证 9 图标 + 「+N」不挤出卡片
            if (slotCount > 1 && getWidth() > 0) {
                float fit = (getWidth() - 66f * d - icon) / (slotCount - 1);
                if (fit < step) step = Math.max(20f * d, fit);
            }
            float cy = getHeight() / 2f;
            // 首个图标左上角 = (0,0)，与经典单应用卡的 iconView(44dp, 左15dp/上13dp) 完全重合；后续图标只向右叠放
            float x0 = half;

            for (int i = 0; i < slotCount; i++) {
                float cx = x0 + i * step;
                boolean isMore = overflowText != null && i == slotCount - 1;
                cv.save();
                cv.translate(cx, cy);
                rf.set(-half, -half, half, half);
                if (isMore) {
                    bgP.setColor(0xFFFFFFFF);
                    cv.drawRoundRect(rf, 12f * d, 12f * d, bgP);
                    float tw = textP.measureText(overflowText);
                    if (tw > icon * 0.78f) {
                        textP.setTextSize(textP.getTextSize() * (icon * 0.78f / tw));
                    }
                    float tyy = -(textP.descent() + textP.ascent()) / 2f;
                    cv.drawText(overflowText, 0f, tyy, textP);
                } else {
                    Drawable dr = i < icons.size() ? icons.get(i) : null;
                    clip.reset();
                    clip.addRoundRect(rf, 12f * d, 12f * d, Path.Direction.CW);
                    cv.save();
                    cv.clipPath(clip);
                    // 与经典单应用卡一致：先垫白色圆角底，透明背景图标透出白底
                    bgP.setColor(0xFFFFFFFF);
                    cv.drawRect(rf, bgP);
                    if (dr != null) {
                        dr.setBounds((int) -half, (int) -half, (int) half, (int) half);
                        dr.draw(cv);
                    } else {
                        bgP.setColor(0xFF3B82F6);
                        cv.drawRect(rf, bgP);
                    }
                    cv.restore();
                    if (risky) {
                        // v13.30：风险应用的叠片图标：暗色蒙层 + 圆角描边 + 圆润感叹号（高风险红，中风险黄）
                        bgP.setShader(null);
                        bgP.setAlpha(255);
                        bgP.setColor(0x99000000);
                        cv.drawRoundRect(rf, 12f * d, 12f * d, bgP);
                        float inset = Math.max(1f * d, borderP.getStrokeWidth() / 2f);
                        rf.set(-half + inset, -half + inset, half - inset, half - inset);
                        cv.drawRoundRect(rf, 11f * d, 11f * d, borderP);
                        drawExclaimGlyph(cv, 0f, 0f, d, 1.15f, riskColor,
                                riskColor == Island.WARN_YELLOW, 255, bgP);
                        rf.set(-half, -half, half, half);
                    }
                }
                cv.restore();
            }
        }
    }
}