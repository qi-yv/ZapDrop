package com.actctl.installer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DrawFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * v13.23 叠片动效（个性化主题 · 新版默认）：
 * 按演示页「叠片图标动画.html」1:1 移植到原生 View，逻辑画布 428×142，按实际卡片宽度整体缩放。
 *   确认：叠片图标（>10 个时第 10 位变 +N 磨砂方块）+ 单个标题/批量计数 + 取消/安装；
 *   点安装：按钮下退 → 同一行滑入波浪进度条 + 右侧百分比圆环 → 延迟 460ms 后才回调真正开始安装；
 *   安装中：最左图标原地炸开（粒子 + 柔光），右侧图标保持笔直仅水平压缩 Q 弹补位；
 *          有 +N 时在掉落中从磨砂方块吐出图标补到最右并 -1，归零则消失；
 *   完成：从上方快速笔直掉下 O / K 两个浅绿方块，OK 落地后再掉一个进度条同色的蓝色打勾方块盖住圆环。
 */
final class StackCardView extends View {

    interface Host {
        void onCancel();
        void onInstall();
    }

    // ===== 逻辑设计尺寸（与 HTML 一致）=====
    private static final float CARD_W = 428f;
    private static final float CARD_H = 142f;
    private static final float PAD_X = 16f;
    private static final float ICON = 55f;
    private static final float STEP = 30f;
    private static final float ICON_TOP = 14f;       // 卡片 y：内容顶 12 + 槽 top 2
    private static final float ACT_TOP = 84f;        // 按钮/进度行顶
    private static final float ACT_H = 46f;
    private static final float WAVE_X = 16f;
    private static final float WAVE_Y = 92.5f;
    private static final float WAVE_W = 333f;
    private static final float WAVE_H = 16f;
    private static final float RING_CX = 384.5f;
    private static final float RING_CY = 100.5f;
    private static final float RING_SIZE = 44f;
    private static final int MAX_REAL = 10;
    private static final int OVERFLOW_SLOT = 9;

    static final long INSTALL_DELAY_MS = 460L;
    private static final long FALL_MS = 520L;
    private static final long FALL_STAGGER = 18L;
    private static final long SPIT_DELAY = 130L;
    private static final long EXPLODE_MS = 420L;
    private static final long EJECT_MS = 500L;
    private static final long BURST_MS = 640L;
    private static final long TILE_MS = 360L;
    private static final long TILE_K_DELAY = 55L;
    private static final long TILE_CHECK_DELAY = 430L;
    private static final long FINISH_SETTLE_MS = 450L;
    // v13.26：确认卡累加新应用时，新图标从右往左滑入 + 旧图标被撞 Q 弹
    private static final long RUSH_MS = 720L;
    private static final long RUSH_STAGGER = 130L;
    private static final long HIT_STAGGER = 16L;

    private static final int[] ACCENTS = {
            0xFFB8E59A, 0xFF2B8CFF, 0xFFFFA32E, 0xFF9A7CFF, 0xFF2BD1BF, 0xFFFF7482,
            0xFF36C2FF, 0xFFFFDC58, 0xFF6374FF, 0xFF596273, 0xFFFF70AD, 0xFF2AD0B3
    };
    private static final int[] BURST_COLORS = {0, 0xFFFFFFFF, 0xFF9ED2FF, 0, 0xFFFFFFFF};

    private final Host host;
    private final List<Drawable> icons = new ArrayList<Drawable>();
    private final List<String> labels = new ArrayList<String>();
    private final List<Integer> levels = new ArrayList<Integer>();
    private final List<Slot> reals = new ArrayList<Slot>();
    private final List<Slot> exploding = new ArrayList<Slot>();
    private final List<Burst> bursts = new ArrayList<Burst>();

    private float scale = 1f;
    private boolean single;
    private String title;
    private String subtitle;
    private int subtitleColor = 0xFF959CA7;
    private String rightLabel = "安装";
    private String batchRiskText;
    private int batchRiskColor = Island.ERR;
    private int totalApps;
    private int multiCount;
    private int overflowCount;
    private int overflowShown;
    private boolean overflowVisible;
    private long overflowAnimStart;
    private int overflowAnimMode; // 0 none, 1 spit, 2 vanish
    private long overflowHideAt;
    private int hiddenNext;
    private long appendStart;
    private long ringStart;
    private int ringSlot = -1;
    private long overflowInStart;
    private float overflowInFrom;
    private float[] flyTmp = new float[4];
    private float[] hitTmp = new float[3];

    private boolean progress;
    private boolean finishing;
    private long progressStart;
    private long tilesStart;
    private long lastBurstAt;
    private int lastIdx;
    private int burstTarget;
    private int burstDone;
    private long pendingSpitAt;
    private float targetPct;
    private float dispPct;
    private float dispVel;
    private long lastFrameAt;
    private int pressed; // 0 none, 1 cancel, 2 install

    private Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Paint tpBold = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Path clipPath = new Path();
    private Path workPath = new Path();
    private RectF rf = new RectF();
    private Random rnd = new Random(20261231L);

    private static final class Slot {
        Drawable icon;
        String label;
        int colorIdx;
        int slot;
        long explodeStart;
        long ejectStart;
        long fallStart;
        long fallDelay;
        long inStart;      // 新增应用：从右往左滑入开始时间（0 表示无）
        float inFrom;      // 起始横向偏移（逻辑 px）
        long hitStart;     // 被新图标撞到的 Q 弹开始时间（0 表示无）
        long hitDelay;
        int riskLevel;    // v13.36：高风险红感叹号 / 中风险黄感叹号（画在图标上，风险确认卡用）
    }

    private static final class Burst {
        float cx, cy;
        int accent;
        long start;
        float[] dx = new float[10];
        float[] dy = new float[10];
        float[] sz = new float[10];
        int[] col = new int[10];
        long[] delay = new long[10];
    }

    StackCardView(Context c, List<IslandOverlay.ConfirmItem> items, Host host) {
        this(c, items, host, 0);
    }

    StackCardView(Context c, List<IslandOverlay.ConfirmItem> items, Host host, int appendedCount) {
        super(c);
        this.host = host;
        setWillNotDraw(false);
        setClickable(true);
        setFocusable(true);
        tp.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        tpBold.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        buildModel(items);
        setupAppendAnim(appendedCount);
    }

    private float inFromForSlot(int slotIndex) {
        // 与 HTML fromDist = STAGE_W - slotIndex * STEP + 8 一致，起点在卡片右缘外
        return CARD_W - PAD_X * 2f - slotIndex * STEP + 8f;
    }

    /** 追加新应用：旧图标原地被撞 Q 弹；新图标从卡片右侧外冲入（右→左），第 11 个起由磨砂 +N 方块冲入融合 */
    private void setupAppendAnim(int added) {
        if (added <= 0) return;
        int n = totalApps;
        if (single || n <= 1) return;
        int prev = Math.max(1, n - added);
        long now = SystemClock.uptimeMillis() + 40L;
        appendStart = now;
        ringStart = now + Math.round(RUSH_MS * 0.64f) - 14L;
        if (n >= 11) {
            ringSlot = OVERFLOW_SLOT;
            for (int i = 0; i < reals.size(); i++) {
                Slot s = reals.get(i);
                s.hitStart = now;
                s.hitDelay = Math.min(i, 8) * HIT_STAGGER;
            }
            overflowInStart = now;
            overflowInFrom = inFromForSlot(OVERFLOW_SLOT);
            overflowAnimMode = 0;
            overflowHideAt = 0L;
        } else {
            ringSlot = Math.max(0, prev - 1);
            for (int i = 0; i < reals.size(); i++) {
                Slot s = reals.get(i);
                if (i < prev) {
                    s.hitStart = now;
                    s.hitDelay = Math.min(i, 8) * HIT_STAGGER;
                } else {
                    int k = i - prev;
                    s.inStart = now + k * RUSH_STAGGER;
                    s.inFrom = inFromForSlot(i);
                }
            }
        }
        invalidate();
    }

    private void buildModel(List<IslandOverlay.ConfirmItem> items) {
        int n = items == null ? 0 : items.size();
        if (n <= 0) n = 1;
        totalApps = n;
        single = n == 1;
        boolean anyRisk = false, anyBad = false, anyCloud = false;
        boolean singlePending = false;
        String singleCloudText = null;
        int singleCloudLevel = 0;
        for (int i = 0; i < n; i++) {
            IslandOverlay.ConfirmItem it = items != null && i < items.size() ? items.get(i) : null;
            icons.add(it == null ? null : it.icon);
            labels.add(it == null || it.label == null ? "应用" : it.label);
            int lvl = it == null ? 0 : it.cloudLevel;
            levels.add(lvl);
            boolean pending = it != null && it.pending;
            if (pending && i == 0) singlePending = true;
            boolean hasCloud = !pending && it != null && it.cloudText != null && it.cloudText.length() > 0;
            if (hasCloud) {
                anyCloud = true;
                if (lvl == CloudScan.LEVEL_BAD || lvl == CloudScan.LEVEL_WARN) {
                    anyRisk = true;
                    if (lvl == CloudScan.LEVEL_BAD) anyBad = true;
                }
                if (i == 0) {
                    singleCloudText = it.cloudText;
                    singleCloudLevel = lvl;
                }
            }
        }
        if (single) {
            title = labels.get(0);
            subtitle = singlePending ? "正在准备安装包…" : "你确定要安装吗？";
            if (singleCloudText != null && singleCloudText.length() > 0) {
                subtitle = singleCloudText;
                if (singleCloudLevel == CloudScan.LEVEL_BAD) subtitleColor = Island.ERR;
                else if (singleCloudLevel == CloudScan.LEVEL_WARN) subtitleColor = Island.WARN_YELLOW;
                else if (singleCloudLevel == CloudScan.LEVEL_SAFE) subtitleColor = Island.OK;
            }
            multiCount = 1;
        } else {
            multiCount = n;
            if (anyRisk) {
                batchRiskText = anyBad ? "有风险" : "有中风险";
                batchRiskColor = anyBad ? Island.ERR : Island.WARN_YELLOW;
            }
        }
        rightLabel = anyRisk ? "仍然安装" : (anyCloud ? "继续安装" : "安装");
        if (n >= 11) {
            for (int i = 0; i < 9; i++) reals.add(makeSlot(i, i));
            overflowVisible = true;
            overflowCount = n - 9;
            overflowShown = overflowCount;
            hiddenNext = 9;
        } else {
            for (int i = 0; i < n; i++) reals.add(makeSlot(i, i));
            overflowVisible = false;
            overflowCount = 0;
            hiddenNext = n;
        }
    }

    private Slot makeSlot(int slotIndex, int iconIndex) {
        Slot s = new Slot();
        s.slot = slotIndex;
        s.colorIdx = iconIndex;
        if (iconIndex >= 0 && iconIndex < levels.size()) s.riskLevel = levels.get(iconIndex);
        if (iconIndex >= 0 && iconIndex < icons.size()) {
            s.icon = icons.get(iconIndex);
            s.label = labels.get(iconIndex);
        } else {
            s.label = "应用";
        }
        return s;
    }

    void setSubtitle(String s) {
        if (s != null && s.length() > 0) subtitle = s;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        if (w <= 0) w = Math.round(CARD_W * getResources().getDisplayMetrics().density);
        scale = w / CARD_W;
        int h = Math.round(CARD_H * scale);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0) scale = w / CARD_W;
    }

    boolean canContinueInstall() {
        return !finishing;
    }

    boolean isProgress() {
        return progress;
    }

    long finishTilesStart() {
        return tilesStart;
    }

    /** 确认卡点「安装」：按钮下退、进度条滑入，延迟 460ms 后才真正回调 onInstall 开始安装 */
    private void beginClickInstall() {
        if (progress) return;
        long now = SystemClock.uptimeMillis();
        progressStart = now;
        progress = true;
        lastFrameAt = 0L;
        dispPct = 0f;
        dispVel = 0f;
        targetPct = 0f;
        invalidate();
        if (host != null) {
            postDelayed(new Runnable() {
                public void run() {
                    if (host != null) host.onInstall();
                }
            }, INSTALL_DELAY_MS);
        }
    }

    /** 服务侧直接进入安装态（例如侧边音量键确认）时也要把确认卡过渡到进度态 */
    void startProgressFromExternal() {
        if (progress) return;
        progressStart = SystemClock.uptimeMillis();
        progress = true;
        lastFrameAt = 0L;
        dispPct = 0f;
        dispVel = 0f;
        targetPct = 0f;
        invalidate();
    }

    void updateProgress(int idx, int total, String name, float pct) {
        if (finishing) return;
        if (!progress) startProgressFromExternal();
        if (pct < 0f) pct = 0f;
        if (pct > 100f) pct = 100f;
        targetPct = pct;
        if (idx > lastIdx) {
            lastIdx = idx;
            int t = total > 0 ? total : totalApps;
            if (idx > t) t = idx;
            // idx 是「当前正在装的第几个应用」（1 起）：只有前面的 idx-1 个真正装完才炸开
            int completed = Math.max(0, idx - 1);
            burstTarget = Math.min(t, Math.max(burstTarget, completed));
        }
        invalidate();
    }

    /** 全部成功：等最后一个图标炸开 450ms 后掉下 O / K，OK 落地后再掉蓝色打勾方块 */
    void finishSuccess() {
        if (finishing) return;
        if (!progress) startProgressFromExternal();
        long now = SystemClock.uptimeMillis();
        // 全部装完：把最后一个应用也算进炸开目标，保证每个应用都对应一次炸开
        burstTarget = Math.max(burstTarget, totalApps);
        // 保证最后一步的炸开/吐出已经发生
        while (burstDone < burstTarget) {
            burstNext(now);
            burstDone++;
        }
        finishing = true;
        targetPct = 100f;
        tilesStart = Math.max(now, lastBurstAt + FINISH_SETTLE_MS);
        invalidate();
    }

    // =====================================================================
    // 触摸：确认态只认底部两个按钮
    // =====================================================================
    private boolean appendBusy() {
        if (overflowInStart > 0L) return true;
        for (int i = 0; i < reals.size(); i++) {
            if (reals.get(i).inStart > 0L) return true;
        }
        return false;
    }

    private boolean inCancel(float x, float y) {
        return x >= PAD_X && x <= PAD_X + 193f && y >= ACT_TOP && y <= ACT_TOP + ACT_H;
    }

    private boolean inInstall(float x, float y) {
        return x >= PAD_X + 203f && x <= CARD_W - PAD_X && y >= ACT_TOP && y <= ACT_TOP + ACT_H;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX() / scale;
        float y = e.getY() / scale;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (progress) return true;
                if (inCancel(x, y)) pressed = 1;
                else if (inInstall(x, y)) pressed = 2;
                else pressed = 0;
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (pressed == 1 && !inCancel(x, y)) pressed = 0;
                if (pressed == 2 && !inInstall(x, y)) pressed = 0;
                return true;
            case MotionEvent.ACTION_UP:
                int act = pressed;
                pressed = 0;
                invalidate();
                if (act == 1 && !progress) {
                    performClick();
                    if (host != null) host.onCancel();
                } else if (act == 2 && !progress) {
                    performClick();
                    // 新图标还在右→左滑入时先等它落稳（与 HTML queueInstall 一致），避免安装动画和滑入叠在一起
                    if (!appendBusy()) beginClickInstall();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressed = 0;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    // =====================================================================
    // 动画时间线
    // =====================================================================
    private void processTime(long now) {
        if (overflowHideAt > 0L && now >= overflowHideAt) {
            overflowHideAt = 0L;
            overflowVisible = false;
        }
        if (pendingSpitAt > 0L && now >= pendingSpitAt) {
            pendingSpitAt = 0L;
            spitFromTile(now);
        }
        if (progress && burstDone < burstTarget && now >= progressStart + INSTALL_DELAY_MS) {
            burstNext(now);
            burstDone++;
        }
        for (int i = exploding.size() - 1; i >= 0; i--) {
            Slot s = exploding.get(i);
            if (now - s.explodeStart > EXPLODE_MS + 60L) exploding.remove(i);
        }
        for (int i = bursts.size() - 1; i >= 0; i--) {
            if (now - bursts.get(i).start > BURST_MS + 40L) bursts.remove(i);
        }
        for (int i = reals.size() - 1; i >= 0; i--) {
            Slot s = reals.get(i);
            if (s.fallStart > 0L && now - s.fallStart > FALL_MS + s.fallDelay + 60L) {
                s.fallStart = 0L;
                s.fallDelay = 0L;
            }
            if (s.ejectStart > 0L && now - s.ejectStart > EJECT_MS + 40L) {
                s.ejectStart = 0L;
            }
            if (s.inStart > 0L && now - s.inStart > RUSH_MS + 90L) {
                s.inStart = 0L;
                s.inFrom = 0f;
            }
            if (s.hitStart > 0L && now - s.hitStart - s.hitDelay > RUSH_MS + 90L) {
                s.hitStart = 0L;
                s.hitDelay = 0L;
            }
        }
        if (overflowInStart > 0L && now - overflowInStart > RUSH_MS + 90L) {
            overflowInStart = 0L;
            overflowInFrom = 0f;
        }
        if (ringStart > 0L && now - ringStart > 520L) {
            ringStart = 0L;
            ringSlot = -1;
        }
    }

    private void burstNext(long now) {
        if (reals.isEmpty()) return;
        lastBurstAt = now;
        Slot victim = reals.remove(0);
        victim.slot = 0;
        victim.explodeStart = now;
        exploding.add(victim);
        Burst b = new Burst();
        b.cx = 16f + ICON / 2f;
        b.cy = ICON_TOP + ICON / 2f;
        b.accent = ACCENTS[((victim.colorIdx % ACCENTS.length) + ACCENTS.length) % ACCENTS.length];
        b.start = now;
        for (int i = 0; i < 10; i++) {
            double ang = Math.toRadians(i * 36 + (rnd.nextDouble() * 20 - 10));
            float dist = 18f + rnd.nextFloat() * 15f;
            b.dx[i] = (float) (Math.cos(ang) * dist);
            b.dy[i] = (float) (Math.sin(ang) * dist * 0.82 - 2f);
            b.sz[i] = 2.4f + rnd.nextFloat() * 2.4f;
            int c = BURST_COLORS[i % BURST_COLORS.length];
            b.col[i] = c == 0 ? b.accent : c;
            b.delay[i] = Math.round(i * 9L);
        }
        bursts.add(b);

        // 右侧图标受重力掉落补位：从右往左逐个错峰 18ms，始终保持笔直
        for (int i = 0; i < reals.size(); i++) {
            Slot s = reals.get(i);
            s.slot = i;
            s.ejectStart = 0L;
            s.fallStart = now;
            s.fallDelay = Math.min(i, 8) * FALL_STAGGER;
        }
        // 有磨砂 +N 方块时，掉落过程中吐出一个图标补到最右
        if (overflowCount > 0 && overflowVisible) {
            pendingSpitAt = now + SPIT_DELAY;
        }
        invalidate();
    }

    private void spitFromTile(long now) {
        if (overflowCount <= 0 || !overflowVisible) return;
        int iconIdx = hiddenNext;
        hiddenNext++;
        overflowCount--;
        Slot s = makeSlot(reals.size(), iconIdx);
        s.ejectStart = now;
        reals.add(s);
        if (overflowCount > 0) {
            overflowShown = overflowCount;
            overflowAnimMode = 1;
            overflowAnimStart = now;
        } else {
            // 归零：保留 +1 的样子缩小淡出
            overflowAnimMode = 2;
            overflowAnimStart = now;
            overflowHideAt = now + 280L;
        }
        invalidate();
    }

    // =====================================================================
    // 绘制
    // =====================================================================
    @Override
    protected void onDraw(Canvas canvas) {
        long now = SystemClock.uptimeMillis();
        processTime(now);
        float sc = scale > 0f ? scale : 1f;
        canvas.save();
        canvas.scale(sc, sc);
        drawStage(canvas, now);
        drawTopTexts(canvas, now);
        drawActions(canvas, now);
        drawFinishTiles(canvas, now);
        canvas.restore();
        if (attached && shouldAnimate(now)) postInvalidateOnAnimation();
    }

    private boolean attached = false;

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        super.onDetachedFromWindow();
    }

    private boolean shouldAnimate(long now) {
        if (progress) {
            if (finishing && now > tilesStart + 1300L && bursts.isEmpty() && exploding.isEmpty()) return false;
            return true;
        }
        // 确认态：累加新应用时的滑入 / 碰撞 Q 弹 / 柔光环还在播放就继续逐帧刷新
        if (ringStart > 0L || overflowInStart > 0L) return true;
        for (int i = 0; i < reals.size(); i++) {
            Slot s = reals.get(i);
            if (s.inStart > 0L || s.hitStart > 0L) return true;
        }
        return false;
    }

    private static float clamp(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }

    private static float bezier(float t, float x1, float y1, float x2, float y2) {
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        float lo = 0f, hi = 1f;
        for (int i = 0; i < 14; i++) {
            float s = (lo + hi) * 0.5f;
            float x = 3f * (1f - s) * (1f - s) * s * x1 + 3f * (1f - s) * s * s * x2 + s * s * s;
            if (x < t) lo = s;
            else hi = s;
        }
        float s = (lo + hi) * 0.5f;
        return 3f * (1f - s) * (1f - s) * s * y1 + 3f * (1f - s) * s * s * y2 + s * s * s;
    }

    /**
     * 新应用右→左滑入（对应 HTML flyInRight 0.72s）：
     * out[0]=横向偏移 ox，out[1]/out[2]=缩放 sx/sy，out[3]=拖影强度（0~1，仅高速段）
     */
    private static void flyInFrame(float t, float from, float[] out) {
        if (t < 0.64f) {
            float k = t / 0.64f;
            float e = bezier(k, 0.5f, 0.02f, 0.86f, 0.36f);
            out[0] = from * (1f - e);
            out[1] = 1.07f + (1.03f - 1.07f) * e;
            out[2] = 0.94f + (0.97f - 0.94f) * e;
            out[3] = 1f - e;
        } else if (t < 0.71f) {
            float q = (t - 0.64f) / 0.07f;
            out[0] = 5f * q;
            out[1] = 1.03f + (1.07f - 1.03f) * q;
            out[2] = 0.97f + (0.93f - 0.97f) * q;
            out[3] = 0f;
        } else if (t < 0.81f) {
            float q = (t - 0.71f) / 0.10f;
            out[0] = 5f + (-2f - 5f) * q;
            out[1] = 1.07f + (0.97f - 1.07f) * q;
            out[2] = 0.93f + (1.03f - 0.93f) * q;
            out[3] = 0f;
        } else if (t < 0.90f) {
            float q = (t - 0.81f) / 0.09f;
            out[0] = -2f + (1.5f + 2f) * q;
            out[1] = 0.97f + (1.02f - 0.97f) * q;
            out[2] = 1.03f + (0.98f - 1.03f) * q;
            out[3] = 0f;
        } else {
            float q = clamp((t - 0.90f) / 0.10f);
            out[0] = 1.5f * (1f - q);
            out[1] = 1.02f + (1f - 1.02f) * q;
            out[2] = 0.98f + (1f - 0.98f) * q;
            out[3] = 0f;
        }
    }

    /** 旧图标被撞后的 Q 弹（对应 HTML qBounce：0~59% 静止，之后压缩→过冲→回正） */
    private static void hitFrame(float t, float[] out) {
        if (t < 0.59f) {
            out[0] = 0f; out[1] = 1f; out[2] = 1f;
        } else if (t < 0.67f) {
            float q = (t - 0.59f) / 0.08f;
            out[0] = -4f * q;
            out[1] = 1f + (0.92f - 1f) * q;
            out[2] = 1f + (1.09f - 1f) * q;
        } else if (t < 0.76f) {
            float q = (t - 0.67f) / 0.09f;
            out[0] = -4f + (2f + 4f) * q;
            out[1] = 0.92f + (1.06f - 0.92f) * q;
            out[2] = 1.09f + (0.94f - 1.09f) * q;
        } else if (t < 0.84f) {
            float q = (t - 0.76f) / 0.08f;
            out[0] = 2f + (-1.5f - 2f) * q;
            out[1] = 1.06f + (0.98f - 1.06f) * q;
            out[2] = 0.94f + (1.02f - 0.94f) * q;
        } else if (t < 0.92f) {
            float q = (t - 0.84f) / 0.08f;
            out[0] = -1.5f + (1f + 1.5f) * q;
            out[1] = 0.98f + (1.02f - 0.98f) * q;
            out[2] = 1.02f + (0.98f - 1.02f) * q;
        } else {
            float q = clamp((t - 0.92f) / 0.08f);
            out[0] = 1f * (1f - q);
            out[1] = 1.02f + (1f - 1.02f) * q;
            out[2] = 0.98f + (1f - 0.98f) * q;
        }
    }

    private void drawImpactRing(Canvas cv, long now) {
        if (ringStart <= 0L || ringSlot < 0) return;
        float t = (now - ringStart) / 460f;
        if (t < 0f || t > 1f) return;
        float e = 1f - (1f - t) * (1f - t);
        float sc = 0.9f + 0.9f * e;
        float alpha = t < 0.25f ? t / 0.25f : 1f - (t - 0.25f) / 0.75f;
        float cx = PAD_X + ringSlot * STEP + ICON / 2f;
        float cy = ICON_TOP + ICON / 2f;
        float half = ICON / 2f * sc;
        p.setStyle(Paint.Style.STROKE);
        p.setShader(null);
        p.setStrokeWidth(2f);
        p.setColor((Math.round(clamp(alpha) * 0.38f * 255f) << 24) | 0x00FFFFFF);
        cv.drawRoundRect(rfOf(cx - half, cy - half, cx + half, cy + half), 15f * sc, 15f * sc, p);
        p.setStyle(Paint.Style.FILL);
    }

    private void drawStage(Canvas cv, long now) {
        // 1) 真实叠片（左→右，后画的压在右边）
        for (int i = 0; i < reals.size(); i++) {
            Slot s = reals.get(i);
            float cx = PAD_X + i * STEP + ICON / 2f;
            float cy = ICON_TOP + ICON / 2f;
            float sx = 1f, sy = 1f, alpha = 1f, bright = 1f;
            if (s.inStart > 0L) {
                // v13.26 新增应用：从卡片右侧外高速滑入（右→左），带拖影；落位后过冲 Q 弹
                long local = now - s.inStart;
                if (local < 0L) continue;
                float t = clamp(local / (float) RUSH_MS);
                flyInFrame(t, s.inFrom, flyTmp);
                float ox = flyTmp[0], fsx = flyTmp[1], fsy = flyTmp[2], trail = flyTmp[3];
                if (trail > 0.02f) {
                    // 运动拖影：主图标右后方 3 层渐隐残影，模拟高速滑动模糊
                    drawAppTile(cv, s.icon, s.label, s.colorIdx, s.riskLevel,
                            cx + ox + 42f * trail, cy, fsx, fsy, 0.06f * trail, 1.12f);
                    drawAppTile(cv, s.icon, s.label, s.colorIdx, s.riskLevel,
                            cx + ox + 25f * trail, cy, fsx, fsy, 0.12f * trail, 1.12f);
                    drawAppTile(cv, s.icon, s.label, s.colorIdx, s.riskLevel,
                            cx + ox + 12f * trail, cy, fsx, fsy, 0.20f * trail, 1.12f);
                }
                cx += ox;
                sx *= fsx;
                sy *= fsy;
            } else if (s.fallStart > 0L) {
                float raw = (now - s.fallStart - s.fallDelay) / (float) FALL_MS;
                float t = clamp(raw);
                float k = clamp(t / 0.66f);
                float et = bezier(k, 0.45f, 0.05f, 0.85f, 0.5f);
                cx += 30f * (1f - et);
                if (t < 0.66f) {
                    sx = 1f + 0.075f * et;
                    sy = 1f - 0.075f * et;
                } else if (t < 0.80f) {
                    float q = bezier((t - 0.66f) / 0.14f, 0.2f, 0.7f, 0.3f, 1f);
                    sx = 1.075f + (0.955f - 1.075f) * q;
                    sy = 0.925f + (1.05f - 0.925f) * q;
                } else if (t < 0.91f) {
                    float q = (t - 0.80f) / 0.11f;
                    sx = 0.955f + (1.025f - 0.955f) * q;
                    sy = 1.05f + (0.98f - 1.05f) * q;
                } else if (t < 1f) {
                    float q = (t - 0.91f) / 0.09f;
                    sx = 1.025f + (1f - 1.025f) * q;
                    sy = 0.98f + (1f - 0.98f) * q;
                }
            } else if (s.ejectStart > 0L) {
                float t = clamp((now - s.ejectStart) / (float) EJECT_MS);
                float e = bezier(t, 0.25f, 0.6f, 0.3f, 1f);
                float ox;
                if (e < 0.40f) {
                    float q = e / 0.40f;
                    ox = 30f - 23f * q;
                    sx = 0.32f + (0.9f - 0.32f) * q;
                    sy = 0.32f + (1.04f - 0.32f) * q;
                    alpha = 0.25f + 0.75f * q;
                    bright = 1.55f - 0.35f * q;
                } else if (e < 0.66f) {
                    float q = (e - 0.40f) / 0.26f;
                    ox = 7f - 7f * q;
                    sx = 0.9f + (1.075f - 0.9f) * q;
                    sy = 1.04f + (0.925f - 1.04f) * q;
                    bright = 1.2f - 0.2f * q;
                } else if (e < 0.81f) {
                    float q = (e - 0.66f) / 0.15f;
                    ox = 0f;
                    sx = 1.075f + (0.955f - 1.075f) * q;
                    sy = 0.925f + (1.05f - 0.925f) * q;
                } else if (e < 0.92f) {
                    float q = (e - 0.81f) / 0.11f;
                    ox = 0f;
                    sx = 0.955f + (1.025f - 0.955f) * q;
                    sy = 1.05f + (0.98f - 1.05f) * q;
                } else {
                    float q = (e - 0.92f) / 0.08f;
                    ox = 0f;
                    sx = 1.025f + (1f - 1.025f) * q;
                    sy = 0.98f + (1f - 0.98f) * q;
                }
                cx += ox;
            } else if (s.hitStart > 0L) {
                long local = now - s.hitStart - s.hitDelay;
                if (local > 0L) {
                    float t = clamp(local / (float) RUSH_MS);
                    hitFrame(t, hitTmp);
                    cx += hitTmp[0];
                    sx *= hitTmp[1];
                    sy *= hitTmp[2];
                }
            }
            drawAppTile(cv, s.icon, s.label, s.colorIdx, s.riskLevel, cx, cy, sx, sy, alpha, bright);
        }

        // 2) 磨砂 +N 方块（第 10 位 / 之后补位时仍在最右）
        if (overflowVisible) drawOverflowTile(cv, now);

        // 2.5) 新图标撞到旧图标瞬间的柔光环
        drawImpactRing(cv, now);

        // 3) 炸开粒子
        for (int i = 0; i < bursts.size(); i++) drawBurst(cv, bursts.get(i), now);

        // 4) 原地炸开的图标本体（在粒子之上）
        for (int i = 0; i < exploding.size(); i++) {
            Slot s = exploding.get(i);
            float t = clamp((now - s.explodeStart) / (float) EXPLODE_MS);
            float e = bezier(t, 0.2f, 0.65f, 0.3f, 1f);
            float sc;
            if (e < 0.28f) sc = 1f + 0.14f * (e / 0.28f);
            else sc = 1.14f - 0.72f * ((e - 0.28f) / 0.72f);
            float alpha = e < 0.28f ? 1f : 1f - (e - 0.28f) / 0.72f;
            float bright = e < 0.28f ? 1f + 0.45f * (e / 0.28f)
                    : 1.45f + 0.40f * ((e - 0.28f) / 0.72f);
            drawAppTile(cv, s.icon, s.label, s.colorIdx, s.riskLevel,
                    PAD_X + ICON / 2f, ICON_TOP + ICON / 2f, sc, sc, clamp(alpha), bright);
        }
    }

    private void drawAppTile(Canvas cv, Drawable d, String label, int colorIdx, int riskLevel,
                             float cx, float cy, float sx, float sy, float alpha, float bright) {
        if (alpha <= 0.004f) return;
        cv.save();
        cv.translate(cx, cy);
        cv.scale(sx, sy);
        cv.translate(-ICON / 2f, -ICON / 2f);
        boolean layer = alpha < 0.996f;
        if (layer) cv.saveLayerAlpha(0f, -6f, ICON, ICON + 8f, Math.round(clamp(alpha) * 255));
        // 柔和投影（近似 0 3px 8px rgba(0,0,0,.35)）
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setColor(0x33000000);
        cv.drawRoundRect(rfOf(-0.8f, 2.2f, ICON + 0.8f, ICON + 3.0f), 16f, 16f, p);
        p.setColor(0x4D000000);
        cv.drawRoundRect(rfOf(0f, 1.2f, ICON, ICON + 2.0f), 15f, 15f, p);

        clipPath.reset();
        clipPath.addRoundRect(rfOf(0f, 0f, ICON, ICON), 15f, 15f, Path.Direction.CW);
        cv.clipPath(clipPath);
        // 透明背景图标（如白底蓝色 logo）与经典确认卡/文件管理器一致垫白底，避免透出卡片暗底变黑
        p.setColor(0xFFFFFFFF);
        cv.drawRect(0f, 0f, ICON, ICON, p);
        if (d != null) {
            try {
                d.setBounds(0, 0, Math.round(ICON), Math.round(ICON));
                d.draw(cv);
            } catch (Throwable t) { }
        } else {
            p.setColor(ACCENTS[((colorIdx % ACCENTS.length) + ACCENTS.length) % ACCENTS.length]);
            cv.drawRect(0f, 0f, ICON, ICON, p);
            String ch = (label == null || label.length() == 0) ? "A" : label.substring(0, 1);
            tpBold.setColor(0xFFFFFFFF);
            tpBold.setTextSize(24f);
            tpBold.setTextAlign(Paint.Align.CENTER);
            cv.drawText(ch, ICON / 2f, ICON / 2f - (tpBold.ascent() + tpBold.descent()) / 2f, tpBold);
        }
        if (bright > 1.001f) {
            int a = Math.round(clamp((bright - 1f) * 0.62f) * 255f);
            p.setColor((a << 24) | 0x00FFFFFF);
            cv.drawRect(0f, 0f, ICON, ICON, p);
        }
        // v13.36：风险应用在叠片图标上同样保留“暗色蒙层 + 红/黄描边 + 圆润胖感叹号”
        if (riskLevel == CloudScan.LEVEL_BAD || riskLevel == CloudScan.LEVEL_WARN) {
            boolean yellow = riskLevel == CloudScan.LEVEL_WARN;
            int tone = yellow ? Island.WARN_YELLOW : Island.ERR;
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x99000000);
            cv.drawRect(0f, 0f, ICON, ICON, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(3.2f);
            p.setColor(tone);
            cv.drawRoundRect(rfOf(1.6f, 1.6f, ICON - 1.6f, ICON - 1.6f), 14f, 14f, p);
            p.setStyle(Paint.Style.FILL);
            IslandWidgets.drawExclaimGlyph(cv, ICON / 2f, ICON / 2f, 1.9f, 1f, tone, yellow, 255, p);
        }
        if (layer) cv.restore();
        cv.restore();
    }

    private RectF rfOf(float l, float t, float r, float b) {
        rf.set(l, t, r, b);
        return rf;
    }

    private void drawOverflowTile(Canvas cv, long now) {
        float cx = PAD_X + OVERFLOW_SLOT * STEP + ICON / 2f;
        float cy = ICON_TOP + ICON / 2f;
        float sx = 1f, sy = 1f, alpha = 1f, ox = 0f, trail = 0f;
        if (overflowInStart > 0L) {
            // v13.26：第 11 个及以后新增应用 → 新图标从卡片右缘外冲入，落位融合成新的 +N 磨砂方块
            long local = now - overflowInStart;
            if (local < 0L) return;
            float t = clamp(local / (float) RUSH_MS);
            flyInFrame(t, overflowInFrom, flyTmp);
            ox = flyTmp[0];
            sx *= flyTmp[1];
            sy *= flyTmp[2];
            trail = flyTmp[3];
        } else if (overflowAnimMode == 1) {
            float t = clamp((now - overflowAnimStart) / 380f);
            float e = bezier(t, 0.22f, 1.4f, 0.35f, 1f);
            if (e < 0.38f) {
                float q = e / 0.38f;
                sx = 1f - 0.10f * q;
                sy = 1f + 0.08f * q;
            } else if (e < 0.70f) {
                float q = (e - 0.38f) / 0.32f;
                sx = 0.90f + 0.155f * q;
                sy = 1.08f - 0.125f * q;
            } else {
                float q = (e - 0.70f) / 0.30f;
                sx = 1.055f - 0.055f * q;
                sy = 0.955f + 0.045f * q;
            }
        } else if (overflowAnimMode == 2) {
            float t = clamp((now - overflowAnimStart) / 280f);
            sx = 0.94f + (0.55f - 0.94f) * t;
            sy = 1.04f + (0.55f - 1.04f) * t;
            alpha = 1f - t;
        }
        if (alpha <= 0.004f) return;
        int n = overflowShown;
        if (overflowCount > 0 && overflowAnimMode != 2) n = overflowShown;
        String txt = "+" + Math.min(99, Math.max(1, n));
        if (trail > 0.02f) {
            drawOverflowBody(cv, cx + ox + 42f * trail, cy, sx, sy, 0.06f * trail, txt);
            drawOverflowBody(cv, cx + ox + 25f * trail, cy, sx, sy, 0.12f * trail, txt);
            drawOverflowBody(cv, cx + ox + 12f * trail, cy, sx, sy, 0.20f * trail, txt);
        }
        drawOverflowBody(cv, cx + ox, cy, sx, sy, alpha, txt);
    }

    private void drawOverflowBody(Canvas cv, float cx, float cy, float sx, float sy, float alpha, String txt) {
        cv.save();
        cv.translate(cx, cy);
        cv.scale(sx, sy);
        cv.translate(-ICON / 2f, -ICON / 2f);
        boolean layer = alpha < 0.996f;
        if (layer) cv.saveLayerAlpha(-6f, -6f, ICON + 6f, ICON + 10f, Math.round(alpha * 255f));
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setColor(0x3A000000);
        cv.drawRoundRect(rfOf(-0.8f, 2.6f, ICON + 0.8f, ICON + 3.4f), 16f, 16f, p);

        clipPath.reset();
        clipPath.addRoundRect(rfOf(0f, 0f, ICON, ICON), 15f, 15f, Path.Direction.CW);
        cv.save();
        cv.clipPath(clipPath);
        p.setAlpha(255);
        p.setShader(new LinearGradient(0f, 0f, ICON, ICON,
                new int[]{0xD9FCFDFF, 0xA8E0E7F1, 0x94BCC7D8},
                new float[]{0f, 0.46f, 1f}, Shader.TileMode.CLAMP));
        cv.drawRect(0f, 0f, ICON, ICON, p);
        p.setShader(null);
        // 磨砂颗粒
        for (int i = 0; i < 46; i++) {
            float gx = ((i * 37) % 100) / 100f * ICON;
            float gy = ((i * 61 + 17) % 100) / 100f * ICON;
            boolean light = (i & 1) == 0;
            p.setColor(light ? 0x55FFFFFF : 0x24141A26);
            cv.drawCircle(gx, gy, light ? 0.55f : 0.5f, p);
        }
        // 内高光 / 内底边
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.2f);
        p.setColor(0x99FFFFFF);
        cv.drawLine(13f, 1.3f, ICON - 13f, 1.3f, p);
        p.setColor(0x33FFFFFF);
        cv.drawLine(13f, ICON - 1.3f, ICON - 13f, ICON - 1.3f, p);
        p.setStyle(Paint.Style.FILL);
        cv.restore();

        tpBold.setColor(0xFF1A1E25);
        tpBold.setTextSize(19f);
        tpBold.setTextAlign(Paint.Align.CENTER);
        cv.drawText(txt, ICON / 2f, ICON / 2f - (tpBold.ascent() + tpBold.descent()) / 2f + 0.6f, tpBold);
        if (layer) cv.restore();
        cv.restore();
    }

    private void drawBurst(Canvas cv, Burst b, long now) {
        long age = now - b.start;
        // 柔光闪框
        if (age <= 380L) {
            float t = clamp(age / 380f);
            float e = bezier(t, 0f, 0f, 0.58f, 1f);
            float size = ICON * (0.78f + 0.87f * e);
            float cx = b.cx, cy = b.cy;
            int alpha = Math.round((1f - e) * 255f);
            // 对应 HTML .burst .flash：仅白色细描边 + accent 外发光，不填充底色
            p.setStyle(Paint.Style.STROKE);
            p.setShader(null);
            p.setStrokeJoin(Paint.Join.ROUND);
            float rr = size * 0.30f;
            p.setStrokeWidth(10f);
            p.setColor((Math.round(alpha * 0.10f) << 24) | (b.accent & 0x00FFFFFF));
            cv.drawRoundRect(rfOf(cx - size / 2f - 5f, cy - size / 2f - 5f,
                    cx + size / 2f + 5f, cy + size / 2f + 5f), rr + 5f, rr + 5f, p);
            p.setStrokeWidth(4f);
            p.setColor((Math.round(alpha * 0.24f) << 24) | (b.accent & 0x00FFFFFF));
            cv.drawRoundRect(rfOf(cx - size / 2f - 2f, cy - size / 2f - 2f,
                    cx + size / 2f + 2f, cy + size / 2f + 2f), rr + 2f, rr + 2f, p);
            p.setStrokeWidth(1.2f);
            p.setColor((Math.round(alpha * 0.55f) << 24) | 0x00FFFFFF);
            cv.drawRoundRect(rfOf(cx - size / 2f, cy - size / 2f,
                    cx + size / 2f, cy + size / 2f), rr, rr, p);
            p.setStyle(Paint.Style.FILL);
        }
        // 10 颗粒子
        for (int i = 0; i < 10; i++) {
            long local = age - b.delay[i];
            if (local < 0L || local > 500L) continue;
            float t = clamp(local / 500f);
            float e = bezier(t, 0.14f, 0.62f, 0.28f, 1f);
            float x = b.cx + b.dx[i] * e;
            float y = b.cy + b.dy[i] * e;
            float sc = 0.5f + (0.2f - 0.5f) * e;
            float a = t < 0.62f ? 1f : (1f - t) / 0.38f;
            p.setColor((Math.round(clamp(a) * 255f) << 24) | (b.col[i] & 0x00FFFFFF));
            cv.drawCircle(x, y, b.sz[i] * 0.5f * sc, p);
        }
    }

    private void drawTopTexts(Canvas cv, long now) {
        float topAlpha = 1f;
        if (progressStart > 0L) topAlpha = 1f - clamp((now - progressStart) / 160f);
        if (topAlpha <= 0.004f) return;
        if (single) {
            float left = PAD_X + 67f;
            float top = 12f;
            float groupH = 25f + 3f + 18f;
            float y0 = top + (58f - groupH) / 2f;
            tpBold.setColor(0xFFF6F7F9);
            tpBold.setTextSize(20f);
            tpBold.setTextAlign(Paint.Align.LEFT);
            String t = fitText(title == null ? "" : title, tpBold, CARD_W - 16f - 2f - left - 8f);
            cv.drawText(t, left, y0 - tpBold.ascent(), tpBold);
            tp.setColor(subtitleColor);
            tp.setTextSize(14f);
            tp.setTextAlign(Paint.Align.LEFT);
            String s = fitText(subtitle == null ? "" : subtitle, tp, CARD_W - 16f - 2f - left - 8f);
            cv.drawText(s, left, y0 + 25f + 3f - tp.ascent(), tp);
        } else {
            float rightX = CARD_W - PAD_X - 2f;
            int visSlots = reals.size() + (overflowVisible ? 1 : 0);
            float iconRight = PAD_X + Math.max(0, visSlots - 1) * STEP + ICON;
            float maxW = Math.max(20f, rightX - iconRight - 6f);
            tp.setColor(0xFF9AA1AB);
            tp.setTextSize(14f);
            tp.setTextAlign(Paint.Align.RIGHT);
            String c = multiCount + " 个应用";
            if (batchRiskText != null) {
                // 批量风险确认：计数在上，风险提示用红/黄小字贴身显示在图标右侧
                cv.drawText(fitText(c, tp, maxW), rightX, 12f + 21f - (tp.ascent() + tp.descent()) / 2f, tp);
                tp.setColor(batchRiskColor);
                tp.setTextSize(12.5f);
                cv.drawText(fitText(batchRiskText, tp, maxW), rightX, 12f + 46f - (tp.ascent() + tp.descent()) / 2f, tp);
            } else {
                cv.drawText(fitText(c, tp, maxW), rightX, 12f + 58f / 2f - (tp.ascent() + tp.descent()) / 2f, tp);
            }
        }
    }

    private String fitText(String s, Paint paint, float maxW) {
        if (s == null) return "";
        if (paint.measureText(s) <= maxW) return s;
        String ell = "…";
        float ew = paint.measureText(ell);
        int n = s.length();
        while (n > 0) {
            String sub = s.substring(0, n);
            if (paint.measureText(sub) + ew <= maxW) return sub + ell;
            n--;
        }
        return ell;
    }

    private void drawActions(Canvas cv, long now) {
        // 按钮（确认态 → 下退 64px 淡出）
        float btnAlpha = 1f, btnTy = 0f;
        if (progressStart > 0L) {
            long age = now - progressStart;
            float tt = clamp(age / 340f);
            btnTy = 64f * bezier(tt, 0.4f, 0.05f, 0.25f, 1f);
            btnAlpha = 1f - clamp(age / 260f);
        }
        if (btnAlpha > 0.004f) {
            cv.save();
            cv.translate(0f, btnTy);
            int saveA = cv.saveLayerAlpha(0f, ACT_TOP - 2f, CARD_W, ACT_TOP + ACT_H + btnTy + 2f,
                    Math.round(clamp(btnAlpha) * 255f));
            drawButton(cv, PAD_X, ACT_TOP, 193f, ACT_H, "取消", false, pressed == 1);
            drawButton(cv, PAD_X + 203f, ACT_TOP, CARD_W - PAD_X - (PAD_X + 203f), ACT_H,
                    rightLabel, true, pressed == 2);
            cv.restoreToCount(saveA);
            cv.restore();
        }
        // 进度行：延迟 170ms 滑入
        if (progressStart > 0L) {
            long age = now - progressStart - 170L;
            if (age > 0) {
                float tt = clamp(age / 320f);
                float rowTy = -26f * (1f - bezier(tt, 0.2f, 0.8f, 0.2f, 1f));
                float rowAlpha = clamp(age / 220f);
                int save = cv.saveLayerAlpha(-4f, 60f, CARD_W + 4f, CARD_H, Math.round(clamp(rowAlpha) * 255f));
                cv.save();
                cv.translate(0f, rowTy);
                drawWave(cv, now);
                drawRing(cv);
                cv.restore();
                cv.restoreToCount(save);
            }
        }
    }

    private void drawButton(Canvas cv, float x, float y, float w, float h, String label, boolean primary, boolean isPressed) {
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        if (primary) {
            LinearGradient g = new LinearGradient(x, y, x, y + h,
                    0xFF3388FF, 0xFF2474F2, Shader.TileMode.CLAMP);
            p.setAlpha(255);
            p.setShader(g);
        } else {
            p.setShader(null);
            p.setColor(0xFF292C33);
        }
        cv.drawRoundRect(rfOf(x, y, x + w, y + h), h / 2f, h / 2f, p);
        p.setShader(null);
        if (primary) {
            // 底部柔蓝投影
            p.setColor(0x472474F2);
            cv.drawRoundRect(rfOf(x + 10f, y + h - 1f, x + w - 10f, y + h + 5f), 4f, 4f, p);
        }
        if (isPressed) {
            p.setColor(0x33FFFFFF);
            cv.drawRoundRect(rfOf(x, y, x + w, y + h), h / 2f, h / 2f, p);
        }
        tpBold.setColor(primary ? 0xFFFFFFFF : 0xFFF1F2F4);
        tpBold.setTextSize(17f);
        tpBold.setTextAlign(Paint.Align.CENTER);
        cv.drawText(label, x + w / 2f, y + h / 2f - (tpBold.ascent() + tpBold.descent()) / 2f, tpBold);
    }

    private void drawWave(Canvas cv, long now) {
        // 逻辑波浪画布 333×16，位于卡片 (16, 92.5)，中心 y=100.5 与圆环/打勾方块同轴
        float W = WAVE_W, H = WAVE_H;
        if (lastFrameAt <= 0L) lastFrameAt = now;
        float dt = Math.min(0.05f, Math.max(0.001f, (now - lastFrameAt) / 1000f));
        lastFrameAt = now;
        // 临界阻尼弹簧平滑：InstallService 每 100ms 推一个目标值，显示值带速度连续逼近，
        // 不会在目标跳变的那一帧出现折线/顿挫，冲过 90% 后也能自然减速收尾
        float diff = targetPct - dispPct;
        if (Math.abs(diff) > 0.004f || Math.abs(dispVel) > 0.05f) {
            float acc = diff * 130f - dispVel * 22.6f;
            dispVel += acc * dt;
            dispPct += dispVel * dt;
            if (dispPct >= targetPct) { dispPct = targetPct; dispVel = 0f; }
            if (dispPct < 0f) { dispPct = 0f; dispVel = 0f; }
            if (Math.abs(targetPct - dispPct) < 0.02f && Math.abs(dispVel) < 0.2f) {
                dispPct = targetPct; dispVel = 0f;
            }
        } else {
            dispVel = 0f;
        }
        float pct = clamp(dispPct / 100f);

        cv.save();
        cv.translate(WAVE_X, WAVE_Y);
        float cy = H / 2f;
        float endPad = 5f;
        float usableW = Math.max(1f, W - endPad);
        float px = usableW * pct;

        // 完整底轨 + 末端小点（进度为 0 时也有完整轨道，不会突然从无到有）
        p.setStyle(Paint.Style.STROKE);
        p.setShader(null);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(2.1f);
        p.setColor(0x1FFFFFFF);
        cv.drawLine(2f, cy, W - 2f, cy, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x3DFFFFFF);
        cv.drawCircle(W - 2f, cy, 1.9f, p);

        // 单层蓝波：振幅更克制、波长 42；流速约 21 逻辑 px/s（旧版约 10px/s，慢得几乎看不出在流）
        float wl = 42f, h = wl / 2f, amp = 3.25f, k = amp * 1.33f;
        float shift = ((now % 2000L) / 2000f) * wl;

        if (px > 0.3f) {
            int sc = cv.save();
            cv.clipRect(0f, 0f, px, H);

            // 主波：柔和外发光 + 蓝白渐变主线
            workPath.reset();
            int n1 = (int) Math.floor(shift / h) - 1;
            float xb1 = n1 * h - shift;
            workPath.moveTo(xb1, cy);
            int g2 = 0;
            float xx = xb1;
            int nn = n1;
            while (xx < px + wl && g2++ < 120) {
                boolean up = (((nn % 2) + 2) % 2) == 0;
                float s = up ? -1f : 1f;
                workPath.cubicTo(xx + 0.364f * h, cy + s * k,
                        xx + 0.636f * h, cy + s * k, xx + h, cy);
                xx += h;
                nn++;
            }
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(8.5f);
            p.setShader(null);
            p.setColor(0x266DB5FF);
            cv.drawPath(workPath, p);
            p.setStrokeWidth(4.2f);
            p.setAlpha(255);
            p.setShader(new LinearGradient(0f, 0f, W, 0f,
                    new int[]{0x526DB5FF, 0xFF6DB5FF, 0xFFA7D8FF},
                    new float[]{0f, 0.30f, 1f}, Shader.TileMode.CLAMP));
            cv.drawPath(workPath, p);
            p.setShader(null);
            cv.restoreToCount(sc);
        }

        // 波头：柔和蓝光晕 + 蓝光珠 + 呼吸白芯（贴在波浪线末端，把裁切边自然收圆）
        if (px > 0.3f) {
            int hn = (int) Math.floor((px + shift) / h);
            boolean upH = (((hn % 2) + 2) % 2) == 0;
            float sn = upH ? -1f : 1f;
            float nt = (px + shift) / h - hn;
            float hy = cy + sn * 3f * nt * (1f - nt) * k;
            float pulse = 1f + 0.16f * (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * ((now % 2200) / 2200f)));
            p.setStyle(Paint.Style.FILL);
            p.setShader(null);
            p.setAlpha(255);
            p.setShader(new RadialGradient(px, hy, 12f,
                    new int[]{0x996DB5FF, 0x336DB5FF, 0x006DB5FF},
                    new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
            cv.drawCircle(px, hy, 12f, p);
            p.setShader(null);
            p.setColor(0xFF7EC2FF);
            cv.drawCircle(px, hy, 4.3f, p);
            p.setColor(0xFFFFFFFF);
            cv.drawCircle(px, hy, 2.7f * pulse, p);
        }
        cv.restore();
    }

    private void drawRing(Canvas cv) {
        float size = RING_SIZE;
        float cx = RING_CX, cy = RING_CY;
        float k = size / 36f;
        float r = 15.6f * k;
        float sw = 3.2f * k;
        float pct = clamp(dispPct / 100f);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.BUTT);
        p.setStrokeWidth(sw);
        p.setColor(0x24FFFFFF);
        cv.drawCircle(cx, cy, r, p);

        float sweep = 360f * pct;
        if (sweep > 0.3f) {
            rf.set(cx - r, cy - r, cx + r, cy + r);
            p.setStrokeCap(Paint.Cap.ROUND);
            // 外层柔光 + 内层高光 + 蓝白渐变主弧，百分比推进时更像有光的进度环
            p.setShader(null);
            p.setStrokeWidth(sw + 6.2f * k);
            p.setColor(0x246DB5FF);
            cv.drawArc(rf, -90f, -sweep, false, p);
            p.setStrokeWidth(sw + 2.2f * k);
            p.setColor(0x406DB5FF);
            cv.drawArc(rf, -90f, -sweep, false, p);
            p.setStrokeWidth(sw);
            p.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                    new int[]{0xFF62ACFF, 0xFF9ED6FF}, null, Shader.TileMode.CLAMP));
            cv.drawArc(rf, -90f, -sweep, false, p);
            p.setShader(null);
            // 弧尖一颗小光点，转到顶部/底部时更灵动
            double ang = Math.toRadians(-90.0d + sweep);
            float tx = cx + (float) (Math.cos(ang) * r);
            float ty = cy + (float) (Math.sin(ang) * r);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xD9FFFFFF);
            cv.drawCircle(tx, ty, 1.35f * k, p);
            p.setStyle(Paint.Style.STROKE);
        }
        tpBold.setShader(null);
        tpBold.setStyle(Paint.Style.FILL);
        tpBold.setColor(0xFFAEDCFF);
        tpBold.setTextSize(10.4f * k);
        tpBold.setTextAlign(Paint.Align.CENTER);
        String t = Math.round(pct * 100f) + "%";
        cv.drawText(t, cx, cy - (tpBold.ascent() + tpBold.descent()) / 2f + 0.5f, tpBold);
    }

    private void drawFinishTiles(Canvas cv, long now) {
        if (!finishing) return;
        // O（浅绿底深绿 O）、K（浅绿底深绿 K）从上方快速笔直掉落
        drawOkTile(cv, now, PAD_X, ICON_TOP, 0L, -58f, 0);
        drawOkTile(cv, now, PAD_X + 63f, ICON_TOP, TILE_K_DELAY, -58f, 1);
        // OK 落地后再掉进度条同色蓝色打勾方块，最终完全盖住百分比圆环
        drawOkTile(cv, now, 357f, 73f, TILE_CHECK_DELAY, -117f, 2);
    }

    private void drawOkTile(Canvas cv, long now, float x, float y, long delay, float fromY, int type) {
        float raw = (now - tilesStart - delay) / (float) TILE_MS;
        if (raw <= 0f) return;
        float t = clamp(raw);
        float ty;
        float sx, sy;
        float alpha = t < 0.12f ? t / 0.12f : 1f;
        if (t < 0.62f) {
            float q = bezier(t / 0.62f, 0.5f, 0.02f, 0.85f, 0.45f);
            ty = fromY * (1f - q);
            sx = 1.03f + 0.06f * q;
            sy = 0.96f - 0.05f * q;
        } else if (t < 0.78f) {
            float q = bezier((t - 0.62f) / 0.16f, 0.2f, 0.7f, 0.3f, 1f);
            ty = 0f;
            sx = 1.09f + (0.95f - 1.09f) * q;
            sy = 0.91f + (1.055f - 0.91f) * q;
        } else if (t < 0.90f) {
            float q = (t - 0.78f) / 0.12f;
            ty = 0f;
            sx = 0.95f + (1.03f - 0.95f) * q;
            sy = 1.055f + (0.98f - 1.055f) * q;
        } else if (t < 1f) {
            float q = (t - 0.90f) / 0.10f;
            ty = 0f;
            sx = 1.03f + (1f - 1.03f) * q;
            sy = 0.98f + (1f - 0.98f) * q;
        } else {
            ty = 0f;
            sx = 1f;
            sy = 1f;
        }
        if (alpha <= 0.004f) return;

        cv.save();
        cv.translate(x + ICON / 2f, y + ICON / 2f + ty);
        cv.scale(sx, sy);
        cv.translate(-ICON / 2f, -ICON / 2f);
        boolean layer = alpha < 0.996f;
        if (layer) cv.saveLayerAlpha(-6f, -6f, ICON + 6f, ICON + 10f, Math.round(clamp(alpha) * 255f));
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setColor(0x52000000);
        cv.drawRoundRect(rfOf(0f, 2f, ICON, ICON + 2.6f), 15f, 15f, p);

        clipPath.reset();
        clipPath.addRoundRect(rfOf(0f, 0f, ICON, ICON), 15f, 15f, Path.Direction.CW);
        cv.save();
        cv.clipPath(clipPath);
        p.setAlpha(255);
        if (type == 2) {
            p.setShader(new LinearGradient(0f, 0f, ICON * 0.86f, ICON,
                    new int[]{0xFF8AC8FF, 0xFF6DB5FF, 0xFF519FF2},
                    new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP));
        } else {
            p.setShader(new LinearGradient(0f, 0f, ICON * 0.86f, ICON,
                    new int[]{0xFFC8EFB3, 0xFFB8E59A, 0xFFA7DC87},
                    new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP));
        }
        cv.drawRect(0f, 0f, ICON, ICON, p);
        p.setShader(null);
        // 内高光 / 内底边
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(1.1f);
        p.setColor(type == 2 ? 0x80FFFFFF : 0x8CFFFFFF);
        cv.drawLine(14f, 1.3f, ICON - 14f, 1.3f, p);
        p.setColor(type == 2 ? 0x1F000000 : 0x1A000000);
        cv.drawLine(14f, ICON - 1.3f, ICON - 14f, ICON - 1.3f, p);
        cv.restore();

        // 字形（SVG viewBox 48 → 55）
        cv.save();
        cv.scale(ICON / 48f, ICON / 48f);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        if (type == 0) {
            p.setColor(0xFF255A20);
            p.setStrokeWidth(6.5f);
            rf.set(11.5f, 11.5f, 36.5f, 36.5f);
            cv.drawRoundRect(rf, 9.2f, 9.2f, p);
        } else if (type == 1) {
            p.setColor(0xFF255A20);
            p.setStrokeWidth(6.6f);
            workPath.reset();
            workPath.moveTo(14.3f, 12.2f);
            workPath.lineTo(14.3f, 35.8f);
            cv.drawPath(workPath, p);
            workPath.reset();
            workPath.moveTo(35.6f, 12.2f);
            workPath.lineTo(17.6f, 24f);
            workPath.lineTo(36.2f, 35.8f);
            cv.drawPath(workPath, p);
        } else {
            p.setColor(0xFFFFFFFF);
            p.setStrokeWidth(6.6f);
            workPath.reset();
            workPath.moveTo(13.2f, 24.8f);
            workPath.lineTo(20.6f, 32.2f);
            workPath.lineTo(35.6f, 15.6f);
            cv.drawPath(workPath, p);
        }
        cv.restore();
        if (layer) cv.restore();
        cv.restore();
    }
}
