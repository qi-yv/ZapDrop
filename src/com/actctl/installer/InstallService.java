package com.actctl.installer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 静默安装前台服务（仿 AEGIS InstallService）
 * 流程：InstallActivity 点「安装」→ 把暂存 APK 的路径/名称/token 交给本服务 → finish 弹窗 →
 *      服务挂前台通知（「正在静默安装」+ 进度）→ 逐个写 <token>.cmd 给 uid 2000 的 actctl 控制器（pm 会话静默装）→
 *      完成后弹结果通知 + TYPE_APPLICATION_OVERLAY 结果浮层（无权限则退 ResultActivity 弹窗）。
 */
public class InstallService extends Service {
    static final String CHANNEL_ID = "actctl_silent_install";
    static final String ACTION_CONFIRM = "com.actctl.installer.action.CONFIRM";
    static final String EXTRA_PATHS = "paths";
    static final String EXTRA_NAMES = "names";
    static final String EXTRA_TOKENS = "tokens";
    static final String EXTRA_METAS = "metas"; // "pkg\t版本"
    static final int NOTIF_ID = 2101;
    static final long TICK_MS = 100L;
    static final long TIMEOUT_MS = 180000L;
    /** v13.63：批量安装并行管道数。PackageInstaller 同时活跃会话上限约 10，留 2 个余量避免建会话报 Too many active sessions */
    static final int MAX_PARALLEL_INSTALLS = 8;

    private NotificationManager nm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();

    private volatile boolean running = false;
    private volatile int total = 0;
    private volatile int done = 0;
    private volatile long curSize = 1L;
    private volatile long curStartMs = 0L;
    private volatile String curName = "";
    /** 并行安装进行中的任务：idx -> 开始时间 / 应用名（都由 lock 保护） */
    private final HashMap<Integer, Long> activeStarts = new HashMap<Integer, Long>();
    private final HashMap<Integer, String> activeNames = new HashMap<Integer, String>();
    private int activeCount = 0;
    /** 当前 APK 预计耗时（EMA，按真实安装耗时自适应）：假进度曲线的时间常数 = 0.55×estSec */
    private double estSec = 0.55d;
    private int lastPct = -1;
    private String lastDetail = "";
    private long lastNotifMs = 0L;
    private boolean topEnabled = false;
    private float lastTopOverall = -1f;
    private int lastTopIdx = -1;
    private String lastTopName = "";

    private final Runnable tick = new Runnable() {
        public void run() {
            if (running) {
                publishProgress(false);
                ui.postDelayed(this, TICK_MS);
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        ensureChannel();
    }

    private void ensureChannel() {
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "静默安装", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("静默安装进度与结果通知");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            if (!running && !confirmPhase && !PendingInstall.hasItems()) stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_CONFIRM.equals(intent.getAction())) {
            startConfirmSession();
            return START_NOT_STICKY;
        }
        final ArrayList<String> paths = intent.getStringArrayListExtra(EXTRA_PATHS);
        final ArrayList<String> names = intent.getStringArrayListExtra(EXTRA_NAMES);
        final ArrayList<String> tokens = intent.getStringArrayListExtra(EXTRA_TOKENS);
        final ArrayList<String> metas = intent.getStringArrayListExtra(EXTRA_METAS);
        if (paths == null || paths.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running || confirmPhase) {
            return START_NOT_STICKY;
        }
        beginInstallWork(paths, names, tokens, metas, null);
        return START_NOT_STICKY;
    }

    // =====================================================================
    // 确认会话（v12.3）：确认卡显示期间再点其他 APK → 静默解析后追加进同一张确认卡
    //   （1 个 → 2 个 → 叠片批量卡，点多少加多少）；重复点同一个 APK → 弹窗震一下不重复添加。
    // 会话列表放静态字段：InstallActivity 与本服务同进程，追加时直接读/改同一份列表。
    // =====================================================================
    private static InstallService instance;
    private static final Object cLock = new Object();
    private static volatile boolean confirmPhase = false;
    private static ArrayList<String> cPaths = new ArrayList<String>();
    private static ArrayList<String> cNames = new ArrayList<String>();
    private static ArrayList<String> cTokens = new ArrayList<String>();
    private static ArrayList<String> cMetas = new ArrayList<String>();
    private static ArrayList<File> cFiles = new ArrayList<File>();
    private static ArrayList<IslandOverlay.ConfirmItem> cItems = new ArrayList<IslandOverlay.ConfirmItem>();
    /** v13.81：显示优先——已先占位显示、后台仍在复制解析的 token 集合 */
    private static final java.util.HashSet<String> cPending = new java.util.HashSet<String>();
    /** v13.81：占位项尚未完成时用户就点了安装 → 等全部准备完自动开始 */
    private static volatile boolean pendingInstallRequested = false;
    /** v13.81：占位已先入列表但还没刷新到确认卡（界面延迟显现，避免小包闪现） */
    private static volatile boolean reserveShown = true;
    private static volatile boolean refreshPosted = false;
    /** v13.15：点「安装」后安全检测阶段；scanDone=已扫描并停在风险确认卡（再点安装不再重复检测） */
    private static volatile boolean scanning = false;
    private static volatile boolean scanDone = false;
    private static volatile int scanGen = 0;
    /** v13.26：本次重画确认卡时需要在叠片动效里播放「从右往左滑入」的新增应用数量 */
    private static volatile int pendingAppendCount = 0;

    private static boolean hasCloudText(IslandOverlay.ConfirmItem it) {
        return it != null && it.cloudText != null && it.cloudText.length() > 0;
    }

    private static void clearSessionLocked() {
        cPaths.clear();
        cNames.clear();
        cTokens.clear();
        cMetas.clear();
        cFiles.clear();
        cItems.clear();
        cPending.clear();
        pendingAppendCount = 0;
        pendingInstallRequested = false;
        reserveShown = true;
    }

    private static boolean hasPendingLocked() {
        return !cPending.isEmpty();
    }

    /** 当前是否有「待确认」会话（确认弹窗显示中） */
    static boolean confirmActive() {
        return confirmPhase && instance != null;
    }

    /** 预检：这个（文件名|大小）是否已在确认列表里——重复点同一 APK 时连复制都省了，直接震一下 */
    static boolean confirmHasDupKey(String srcKey) {
        if (srcKey == null) return false;
        synchronized (cLock) {
            for (IslandOverlay.ConfirmItem ci : cItems) {
                if (srcKey.equals(ci.srcKey)) return true;
            }
        }
        return false;
    }

    private static boolean isDupLocked(IslandOverlay.ConfirmItem ci) {
        if (ci == null) return false;
        for (IslandOverlay.ConfirmItem x : cItems) {
            if (ci.key != null && ci.key.equals(x.key)) return true;
            if (ci.srcKey != null && ci.srcKey.equals(x.srcKey)) return true;
        }
        return false;
    }

    /**
     * 已有确认会话时把新解析好的 APK 追加进去（主线程调用）。
     * 返回：>0 实际追加数量（已原地刷新确认卡）；0 全是重复（调用方让弹窗震一下）；-1 会话已结束（走新会话流程）。
     */
    static int confirmAppend(ArrayList<String> paths, ArrayList<String> names, ArrayList<String> tokens,
                             ArrayList<String> metas, ArrayList<IslandOverlay.ConfirmItem> items, ArrayList<File> files) {
        InstallService svc = instance;
        if (svc == null || !confirmPhase || paths == null || paths.isEmpty()) return -1;
        int added = 0;
        synchronized (cLock) {
            for (int i = 0; i < paths.size(); i++) {
                IslandOverlay.ConfirmItem ci = (items != null && i < items.size()) ? items.get(i) : null;
                if (isDupLocked(ci)) continue;
                cPaths.add(paths.get(i));
                if (names != null && i < names.size()) cNames.add(names.get(i));
                if (tokens != null && i < tokens.size()) cTokens.add(tokens.get(i));
                if (metas != null && i < metas.size()) cMetas.add(metas.get(i));
                if (ci != null) cItems.add(ci);
                if (files != null && i < files.size()) cFiles.add(files.get(i));
                added++;
            }
        }
        if (added > 0) {
            svc.scanDone = false;
            svc.pendingAppendCount = added;
            reserveShown = true;
            if (!scanning) svc.showSessionConfirmCard();
        }
        return added;
    }

    // =====================================================================
    // v13.81：追加确认项「显示优先」
    //   InstallActivity 选完 APK 先在主线程占位入列（立即让确认卡能列出名称），
    //   大包复制/解析/图标放后台；完成后原地补全该占位项并刷新图标，不再等全部干完才弹卡。
    // =====================================================================
    private static String placeholderLabel(String name) {
        String s = name == null ? "" : name.trim();
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0) s = s.substring(slash + 1);
        s = s.replaceAll("(?i)\\.(apks|xapk|apkm|apk|zip)$", "").trim();
        if (s.length() == 0) s = "安装包";
        return s;
    }

    private static void collapseArraysLocked(int idx) {
        if (idx >= 0 && idx < cPaths.size()) cPaths.remove(idx);
        if (idx >= 0 && idx < cNames.size()) cNames.remove(idx);
        if (idx >= 0 && idx < cTokens.size()) cTokens.remove(idx);
        if (idx >= 0 && idx < cMetas.size()) cMetas.remove(idx);
        if (idx >= 0 && idx < cItems.size()) cItems.remove(idx);
        if (idx >= 0 && idx < cFiles.size()) cFiles.remove(idx);
    }

    /** 主线程调用：占位入列，先不刷新确认卡（由 120ms 延迟显现或首个解析完成触发，小文件不闪） */
    static int confirmAppendReserve(ArrayList<String> tokens, ArrayList<String> names, ArrayList<String> srcKeys) {
        InstallService svc = instance;
        if (svc == null || !confirmPhase || tokens == null || tokens.isEmpty()) return -1;
        int added = 0;
        synchronized (cLock) {
            if (!confirmPhase) return -1;
            for (int i = 0; i < tokens.size(); i++) {
                String token = i < tokens.size() ? tokens.get(i) : null;
                if (token == null || token.length() == 0) continue;
                String srcKey = srcKeys != null && i < srcKeys.size() ? srcKeys.get(i) : null;
                boolean dup = cTokens.contains(token);
                if (!dup && srcKey != null) {
                    for (IslandOverlay.ConfirmItem x : cItems) {
                        if (x != null && srcKey.equals(x.srcKey)) { dup = true; break; }
                    }
                }
                if (dup) continue;
                String raw = names != null && i < names.size() ? names.get(i) : null;
                String label = placeholderLabel(raw);
                IslandOverlay.ConfirmItem ci = new IslandOverlay.ConfirmItem();
                ci.label = label;
                ci.srcKey = srcKey;
                ci.pending = true;
                ci.key = "pending:" + token;
                cPaths.add(null);
                cNames.add(label);
                cTokens.add(token);
                cMetas.add("");
                cItems.add(ci);
                cFiles.add(null);
                cPending.add(token);
                added++;
            }
            if (added > 0) {
                pendingAppendCount += added;
                reserveShown = false;
            }
        }
        if (added > 0) svc.scanDone = false;
        return added;
    }

    /** 主线程延迟调用：把已占位但还没显示出来的项刷新到确认卡（若已先完成刷新则跳过） */
    static void confirmAppendReveal(ArrayList<String> tokens) {
        InstallService svc = instance;
        if (svc == null || !confirmPhase || scanning || reserveShown) return;
        boolean any = false;
        synchronized (cLock) {
            for (String t : tokens) {
                if (t != null && cPending.contains(t)) { any = true; break; }
            }
        }
        if (any) svc.showSessionConfirmCard();
    }

    /** 后台线程调用：把某个占位项补全成真实解析结果；返回 true 表示已接收入列（文件所有权归 cFiles），false 时调用方自行清理文件 */
    static boolean confirmFinalizeAppend(String token, String path, String name, String meta,
                                         IslandOverlay.ConfirmItem ci, File file, String srcKey) {
        InstallService svc = instance;
        if (svc == null || token == null) return false;
        boolean ok = false;
        boolean removedDup = false;
        synchronized (cLock) {
            if (!confirmPhase || !cPending.contains(token)) return false;
            int idx = cTokens.indexOf(token);
            if (idx < 0) { cPending.remove(token); return false; }
            if (ci == null) ci = new IslandOverlay.ConfirmItem();
            if (ci.srcKey == null) ci.srcKey = srcKey;
            if (ci.label == null || ci.label.length() == 0) ci.label = placeholderLabel(name);
            if (ci.key == null) ci.key = ci.label + "|0|0";
            boolean dup = false;
            for (int j = 0; j < cItems.size(); j++) {
                if (j == idx) continue;
                IslandOverlay.ConfirmItem x = cItems.get(j);
                if (x == null) continue;
                if (ci.key.equals(x.key)) { dup = true; break; }
                if (ci.srcKey != null && ci.srcKey.equals(x.srcKey)) { dup = true; break; }
            }
            if (dup) {
                cPending.remove(token);
                collapseArraysLocked(idx);
                removedDup = true;
            } else {
                ci.pending = false;
                ci.cloudText = null;
                ci.cloudLevel = 0;
                if (idx < cPaths.size()) cPaths.set(idx, path);
                if (idx < cNames.size()) cNames.set(idx, name);
                if (idx < cMetas.size()) cMetas.set(idx, meta);
                cItems.set(idx, ci);
                if (idx < cFiles.size()) cFiles.set(idx, file);
                cPending.remove(token);
                ok = true;
            }
            if (ok) {
                scanDone = false;
                reserveShown = false; // 允许随后 refresh 把整张卡刷新出来
            }
        }
        if (removedDup) {
            svc.postRefreshConfirm();
        } else if (ok) {
            svc.postRefreshConfirm();
        }
        return ok;
    }

    /** 后台准备失败：把还没完成的占位项摘掉 */
    static void confirmRemovePlaceholder(String token) {
        InstallService svc = instance;
        if (svc == null || token == null) return;
        boolean changed = false;
        synchronized (cLock) {
            if (!confirmPhase || !cPending.contains(token)) return;
            int idx = cTokens.indexOf(token);
            cPending.remove(token);
            if (idx >= 0) { collapseArraysLocked(idx); changed = true; }
        }
        if (changed) svc.postRefreshConfirm();
    }

    private void postRefreshConfirm() {
        if (refreshPosted) return;
        refreshPosted = true;
        ui.post(new Runnable() {
            public void run() {
                refreshPosted = false;
                if (instance != InstallService.this || !confirmPhase) return;
                if (scanning) return;
                if (!cItems.isEmpty()) showSessionConfirmCard();
                maybeRunPendingInstall();
            }
        });
    }

    private void maybeRunPendingInstall() {
        if (!pendingInstallRequested || instance != this || !confirmPhase || running || scanning) return;
        boolean pending;
        synchronized (cLock) { pending = hasPendingLocked(); }
        if (pending) return;
        pendingInstallRequested = false;
        requestInstallFromConfirm();
    }

    /** 用户点「安装」：若还有占位项在准备，先记住请求并提示，等准备完自动继续 */
    private void requestInstallFromConfirm() {
        if (!confirmPhase || running || scanning) return;
        boolean pending;
        synchronized (cLock) { pending = hasPendingLocked(); }
        if (pending) {
            pendingInstallRequested = true;
            Toast.makeText(InstallService.this, "安装包正在准备，完成后自动开始安装", Toast.LENGTH_SHORT).show();
            return;
        }
        // v13.15：用户点「安装」后才开始安全检测；检测失败/异常直接放行安装
        if (!scanDone && CloudScan.enabled(InstallService.this)) {
            boolean needScan = false;
            synchronized (cLock) {
                for (IslandOverlay.ConfirmItem ci : cItems) {
                    if (ci != null && !ci.pending && !hasCloudText(ci)) { needScan = true; break; }
                }
            }
            if (needScan) {
                startCloudVerify();
                return;
            }
        }
        confirmPhase = false;
        scanning = false;
        scanDone = false;
        ArrayList<String> p, n, t, m;
        ArrayList<Integer> r = new ArrayList<Integer>();
        synchronized (cLock) {
            p = new ArrayList<String>(cPaths);
            n = new ArrayList<String>(cNames);
            t = new ArrayList<String>(cTokens);
            m = new ArrayList<String>(cMetas);
            // v13.65：记录本次确认安装的每一项风险级别（用于安装记录卡片的简洁风险标记）
            for (IslandOverlay.ConfirmItem ci : cItems) {
                int lv = 0;
                if (ci != null && hasCloudText(ci)
                        && (ci.cloudLevel == CloudScan.LEVEL_WARN || ci.cloudLevel == CloudScan.LEVEL_BAD)) {
                    lv = ci.cloudLevel;
                }
                r.add(lv);
            }
            clearSessionLocked();
        }
        beginInstallWork(p, n, t, m, r);
    }

    /**
     * 确认阶段（由 InstallActivity 交接后启动）：顶层没有 Activity，弹窗由前台服务用系统悬浮窗显示，
     * 状态栏用 Shizuku 临时隐藏；弹窗外触摸直接落到下方 App。
     */
    private void startConfirmSession() {
        ArrayList<String> paths, names, tokens, metas;
        ArrayList<IslandOverlay.ConfirmItem> items;
        ArrayList<File> files;
        synchronized (PendingInstall.class) {
            paths = new ArrayList<String>(PendingInstall.paths);
            names = new ArrayList<String>(PendingInstall.names);
            tokens = new ArrayList<String>(PendingInstall.tokens);
            metas = new ArrayList<String>(PendingInstall.metas);
            items = new ArrayList<IslandOverlay.ConfirmItem>(PendingInstall.confirmItems);
            files = new ArrayList<File>(PendingInstall.files);
        }
        if (paths.isEmpty() || items.isEmpty()) {
            PendingInstall.clear();
            if (!running && !confirmPhase) stopSelf();
            return;
        }
        if (confirmPhase) {
            return;
        }
        if (running) {
            // 正在安装上一批：这份交接先留在 PendingInstall 里，等 finishInstall 的完成态缩回后再弹确认卡
            return;
        }
        confirmPhase = true;
        scanning = false;
        scanDone = false;
        scanGen++;
        synchronized (cLock) {
            cPaths = new ArrayList<String>(paths);
            cNames = new ArrayList<String>(names);
            cTokens = new ArrayList<String>(tokens);
            cMetas = new ArrayList<String>(metas);
            cItems = new ArrayList<IslandOverlay.ConfirmItem>(items);
            cFiles = new ArrayList<File>(files);
        }
        PendingInstall.clear();   // 数据已搬进会话列表（文件所有权归 cFiles，不在这里删）
        try {
            startForeground(NOTIF_ID, buildProgress("准备安装", "等待确认…", 0));
        } catch (Throwable t) { }
        BarHider.hideAsync(this);
        ui.post(new Runnable() {
            public void run() {
                if (instance == null || !confirmPhase) return;
                boolean ok = showSessionConfirmCard();
                if (!ok) {
                    confirmPhase = false;
                    Toast.makeText(InstallService.this, "无法显示安装弹窗（缺少悬浮窗权限）", Toast.LENGTH_LONG).show();
                    cleanupSessionAndStop();
                }
            }
        });
    }

    /** 按会话当前列表重画确认卡：1 个 → 单应用卡；≥2 → 批量叠片卡（同一张卡原地变形） */
    private boolean showSessionConfirmCard() {
        List<IslandOverlay.ConfirmItem> snapshot;
        int appended = pendingAppendCount;
        pendingAppendCount = 0;
        reserveShown = true;
        synchronized (cLock) {
            if (cItems.isEmpty()) return false;
            snapshot = new ArrayList<IslandOverlay.ConfirmItem>(cItems);
        }
        final Runnable onCancel = new Runnable() {
            public void run() {
                if (!confirmPhase) return;
                scanGen++;
                scanning = false;
                scanDone = false;
                confirmPhase = false;
                IslandOverlay.hidePop(new Runnable() {
                    public void run() {
                        cleanupSessionAndStop();
                    }
                });
            }
        };
        final Runnable onInstall = new Runnable() {
            public void run() {
                if (!confirmPhase || running || scanning) return;
                requestInstallFromConfirm();
            }
        };
        if (snapshot.size() == 1) {
            return IslandOverlay.showConfirmSingle(this, snapshot.get(0), onCancel, onInstall);
        }
        return IslandOverlay.showConfirmBatch(this, snapshot, onCancel, onInstall, appended);
    }

    // =====================================================================
    // v13.15：点「安装」→ 安全检测等待动画 → 无已知风险/失败直接静默安装；
    //          中高风险/未备案标红并停在确认卡，等用户再次点「仍然安装」才装。
    //          多个 APK 并发请求 vivo 风控接口，不再逐个等待。
    // =====================================================================

    private void startCloudVerify() {
        if (!confirmPhase) return;
        final ArrayList<Integer> idxs = new ArrayList<Integer>();
        final ArrayList<File> files = new ArrayList<File>();
        final ArrayList<String> names = new ArrayList<String>();
        synchronized (cLock) {
            for (int i = 0; i < cItems.size(); i++) {
                IslandOverlay.ConfirmItem it = cItems.get(i);
                if (it == null || it.pending || hasCloudText(it)) continue;
                idxs.add(i);
                files.add(i < cFiles.size() ? cFiles.get(i) : null);
                String nm = it.label;
                if ((nm == null || nm.isEmpty()) && i < cNames.size()) nm = cNames.get(i);
                names.add(nm == null ? "应用" : nm);
            }
        }
        if (idxs.isEmpty()) {
            boolean pendingNow;
            synchronized (cLock) { pendingNow = hasPendingLocked(); }
            if (pendingNow) {
                scanning = false;
                postRefreshConfirm();
            } else {
                finalizeCloudVerify();
            }
            return;
        }
        // v13.17：无网络也先走 scanBatch，让本地病毒库离线比对；
        // 本地命中仍标红拦下，本地未命中则报「安全检测失败 · 无网络」后静默继续安装。
        final int myGen = ++scanGen;
        scanning = true;
        scanDone = false;
        final int total = files.size();
        IslandOverlay.showScanning(this, 1, total, names.get(0));
        final int[] doneCount = {0};
        new Thread(new Runnable() {
            public void run() {
                try {
                    CloudScan.scanBatch(InstallService.this, files, new CloudScan.Callback() {
                        public void onResult(final int idx, final CloudScan.Result r) {
                            ui.post(new Runnable() {
                                public void run() {
                                    if (myGen != scanGen || !confirmPhase || !scanning) return;
                                    synchronized (cLock) {
                                        int ci = idxs.get(idx);
                                        if (ci >= 0 && ci < cItems.size()) {
                                            IslandOverlay.ConfirmItem it = cItems.get(ci);
                                            if (it != null && !hasCloudText(it)) {
                                                it.cloudText = r == null ? "安全检测 · 暂无结果" : r.text;
                                                it.cloudLevel = r == null ? CloudScan.LEVEL_UNKNOWN : r.level;
                                            }
                                        }
                                    }
                                    doneCount[0]++;
                                    if (doneCount[0] < total) {
                                        IslandOverlay.updateScanProgress(doneCount[0] + 1, total, names.get(doneCount[0]));
                                    }
                                }
                            });
                        }
                    });
                } catch (Throwable t) {
                    android.util.Log.w("ActCtlCloudScan", "batch scan err", t);
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (myGen != scanGen || !confirmPhase) return;
                        scanning = false;
                        boolean more = false;
                        boolean pendingNow;
                        synchronized (cLock) {
                            pendingNow = hasPendingLocked();
                            if (!pendingNow) {
                                for (IslandOverlay.ConfirmItem ci : cItems) {
                                    if (ci != null && !ci.pending && !hasCloudText(ci)) { more = true; break; }
                                }
                            }
                        }
                        if (pendingNow) {
                            // v13.81：检测期间又追加了仍在准备的包，先回确认卡等它完成
                            postRefreshConfirm();
                            return;
                        }
                        if (more) startCloudVerify();
                        else finalizeCloudVerify();
                    }
                });
            }
        }, "actctl-cloud-verify").start();
    }

    private void finalizeCloudVerify() {
        if (!confirmPhase) return;
        final ArrayList<String> aP = new ArrayList<String>(), aN = new ArrayList<String>(),
                aT = new ArrayList<String>(), aM = new ArrayList<String>();
        final ArrayList<String> rP = new ArrayList<String>(), rN = new ArrayList<String>(),
                rT = new ArrayList<String>(), rM = new ArrayList<String>();
        final ArrayList<File> rF = new ArrayList<File>();
        final ArrayList<IslandOverlay.ConfirmItem> rI = new ArrayList<IslandOverlay.ConfirmItem>();
        boolean holdAny = false;
        boolean failAny = false;
        synchronized (cLock) {
            int n = cItems.size();
            if (n == 0) {
                confirmPhase = false;
                scanning = false;
                scanDone = false;
                return;
            }
            for (int i = 0; i < n; i++) {
                IslandOverlay.ConfirmItem it = cItems.get(i);
                boolean risky = it != null && hasCloudText(it)
                        && (it.cloudLevel == CloudScan.LEVEL_WARN || it.cloudLevel == CloudScan.LEVEL_BAD);
                String p = i < cPaths.size() ? cPaths.get(i) : null;
                String nm = i < cNames.size() ? cNames.get(i) : null;
                String tk = i < cTokens.size() ? cTokens.get(i) : null;
                String mt = i < cMetas.size() ? cMetas.get(i) : null;
                if (risky) {
                    holdAny = true;
                    rP.add(p); rN.add(nm); rT.add(tk); rM.add(mt);
                    rI.add(it);
                    rF.add(i < cFiles.size() ? cFiles.get(i) : null);
                } else {
                    if (it != null && hasCloudText(it) && it.cloudLevel != CloudScan.LEVEL_SAFE) failAny = true;
                    aP.add(p); aN.add(nm); aT.add(tk); aM.add(mt);
                }
            }
            if (holdAny) {
                cPaths = rP;
                cNames = rN;
                cTokens = rT;
                cMetas = rM;
                cFiles = rF;
                cItems = rI;
            } else {
                clearSessionLocked();
            }
        }
        final int myGen = scanGen;
        final boolean keepRisk = holdAny;
        if (aP.isEmpty()) {
            // 全部有风险：先播「蓝圈缩小 → 感叹号弹出」小动画（高风险红 / 中风险黄），再停在确认卡等用户决定
            int badCnt = 0, warnCnt = 0;
            for (IslandOverlay.ConfirmItem it : rI) {
                if (it == null) continue;
                if (it.cloudLevel == CloudScan.LEVEL_BAD) badCnt++;
                else if (it.cloudLevel == CloudScan.LEVEL_WARN) warnCnt++;
            }
            final boolean medium = badCnt == 0;
            final String rTitle = medium ? "发现中风险" : "发现风险";
            final String rSub;
            if (rI.size() > 1) {
                rSub = medium
                        ? "共 " + warnCnt + " 个中风险应用，确认后才会安装"
                        : "共 " + rI.size() + " 个风险应用，确认后才会安装";
            } else {
                rSub = medium ? "存在中风险项，确认后才会安装" : "存在高风险项，确认后才会安装";
            }
            scanDone = true;
            scanning = false;
            IslandOverlay.showScanRisk(rTitle, rSub, medium, new Runnable() {
                public void run() {
                    if (myGen != scanGen || instance != InstallService.this || !confirmPhase) return;
                    showSessionConfirmCard();
                }
            });
            return;
        }
        final Runnable go = new Runnable() {
            public void run() {
                if (myGen != scanGen || instance != InstallService.this) return;
                scanning = false;
                confirmPhase = false;
                scanDone = keepRisk;
                beginInstallWork(aP, aN, aT, aM, null);
            }
        };
        if (failAny) {
            // 无网络 / 云检异常：报失败后直接继续静默安装，不让用户二次确认
            IslandOverlay.showScanFailed("继续安装…", go);
        } else {
            // v13.31：检测通过先播「蓝圈缩小 → 02×04 珠光光环盾弹出」小动画，再进入安装
            String okSub = keepRisk ? "其余安全项即将开始安装" : "未发现风险，即将开始安装";
            IslandOverlay.showScanSuccess(okSub, go);
        }
    }

    private static boolean hasRiskRemainder() {
        synchronized (cLock) {
            return !cItems.isEmpty() && !cPaths.isEmpty();
        }
    }

    private void cleanupSessionAndStop() {
        scanGen++;
        scanning = false;
        scanDone = false;
        ArrayList<File> fs;
        synchronized (cLock) {
            fs = new ArrayList<File>(cFiles);
            clearSessionLocked();
        }
        for (File f : fs) {
            try { if (f != null) { ApkCleanup.forget(f); f.delete(); } } catch (Throwable t) { }
        }
        PendingInstall.clear();
        BarHider.restoreAsync(this);
        try { stopForeground(true); } catch (Throwable t) { }
        stopSelf();
    }

    /** 彻底关闭服务：停安装会话、通知与所有浮窗（LauncherActivity 停止服务时调用） */
    static void forceShutdown(Context c) {
        try {
            InstallService svc = instance;
            if (svc != null) {
                svc.running = false;
                confirmPhase = false;
                scanning = false;
                scanDone = false;
                scanGen++;
                try { svc.ui.removeCallbacks(svc.tick); } catch (Throwable t) { }
                try { svc.stopForeground(true); } catch (Throwable t) { }
                try { if (svc.nm != null) svc.nm.cancelAll(); } catch (Throwable t) { }
                try { svc.stopSelf(); } catch (Throwable t) { }
            }
        } catch (Throwable t) { }
        try { PendingInstall.deleteFiles(); } catch (Throwable t) { }
        try { PendingInstall.clear(); } catch (Throwable t) { }
        try { IslandOverlay.hideNow(); } catch (Throwable t) { }
        try { TopProgress.hideNow(); } catch (Throwable t) { }
        try { SideOverlay.hideNow(); } catch (Throwable t) { }
        synchronized (cLock) {
            for (File f : cFiles) {
                try { if (f != null) { ApkCleanup.forget(f); f.delete(); } } catch (Throwable t) { }
            }
            clearSessionLocked();
        }
        confirmPhase = false;
        try { if (c != null) c.stopService(new Intent(c, InstallService.class)); } catch (Throwable t) { }
        try {
            if (c != null) {
                NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancelAll();
            }
        } catch (Throwable t) { }
    }

    private void beginInstallWork(final ArrayList<String> paths, final ArrayList<String> names,
                                  final ArrayList<String> tokens, final ArrayList<String> metas,
                                  final ArrayList<Integer> risks) {
        running = true;
        confirmPhase = false;
        scanning = false;
        total = paths.size();
        done = 0;
        curName = "准备中…";
        curSize = 1L;
        curStartMs = 0L;
        estSec = 0.55d;
        lastPct = -1;
        lastDetail = "";
        lastNotifMs = 0L;
        lastTopOverall = -1f;
        lastTopIdx = -1;
        lastTopName = "";
        synchronized (lock) {
            activeStarts.clear();
            activeNames.clear();
            activeCount = 0;
        }
        try {
            startForeground(NOTIF_ID, buildProgress("正在静默安装", "准备中… · 0%", 0));
        } catch (Throwable t) {
            // 通知权限被关时也尽量继续（服务仍会运行）
        }
        // 顶部灵动岛（系统悬浮窗）：确认弹窗点「安装」后原地变成 L3 进度态；若没有确认弹窗则这里新建
        topEnabled = TopProgress.show(this, names);
        TopProgress.note(this, "service start topEnabled=" + topEnabled);
        if (topEnabled) {
            TopProgress.update(1, total, "准备中…", 0f);
        }
        ui.removeCallbacks(tick);
        ui.postDelayed(tick, TICK_MS);
        new Thread(new Runnable() {
            public void run() {
                runInstall(paths, names, tokens, metas, risks);
            }
        }, "actctl-install-service").start();
    }

    private Notification.Builder baseBuilder(String title, String text) {
        Intent i = new Intent(this, LauncherActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setOnlyAlertOnce(true);
    }

    private Notification buildProgress(String title, String text, int pct) {
        return baseBuilder(title, text).setOngoing(true).setProgress(100, pct, false).build();
    }

    /** 进度曲线：按当前 APK 大小估一个时间常数，最多爬到 99%，真正完成时直接跳 100% */
    private void publishProgress(boolean force) {
        if (!running || nm == null) return;
        int pct;
        float overallF;
        String detail;
        int idx;
        String name;
        synchronized (lock) {
            long now = SystemClock.elapsedRealtime();
            double est = Math.max(0.12d, Math.min(6.0d, estSec));
            double tau = Math.max(0.06d, 0.55d * est);
            double inflight = 0d;
            for (Long st : activeStarts.values()) {
                double sec = st == null ? 0d : Math.max(0d, (now - st.longValue()) / 1000d);
                double raw = 1d - Math.exp(-sec / tau);
                if (raw > 0.999d) raw = 0.999d;
                inflight += raw;
            }
            int act = activeCount;
            idx = Math.min(Math.max(1, total), done + 1);
            if (act > 1) {
                name = "并行安装 " + act + " 个应用";
                detail = "正在并行安装 (" + done + "/" + total + " 已完成 · " + act + " 个进行中)";
            } else if (act == 1) {
                name = activeNames.isEmpty() ? curName : activeNames.values().iterator().next();
                detail = "正在安装 (" + idx + "/" + total + ") · " + name;
            } else {
                name = done >= total ? "收尾中…" : curName;
                detail = "正在安装 (" + done + "/" + total + ") · " + name;
            }
            // 总体进度：已完成数量 + 所有进行中任务的估算进度之和（浮点传给灵动岛，视图二阶缓动）
            double ov = 100d * (done + inflight) / Math.max(1, total);
            overallF = (float) Math.max(0d, Math.min(99.2f, ov));
            if (overallF < lastTopOverall) overallF = lastTopOverall;
            pct = Math.max(0, Math.min(99, Math.round(overallF)));
            if (lastPct > pct) pct = lastPct;
        }
        // 顶部浮条：每次 tick 都推（浮点），由视图端平滑；真正变化才通知
        if (topEnabled && (force || overallF > lastTopOverall + 0.001f || idx != lastTopIdx || !name.equals(lastTopName))) {
            lastTopOverall = overallF;
            lastTopIdx = idx;
            lastTopName = name;
            TopProgress.update(idx, total, name, overallF);
        }
        // 通知栏：整数百分比变化 + 至少间隔 500ms 才 notify（nm.notify 是 IPC，200ms 一次会抢主线程造成掉帧）
        long now = SystemClock.uptimeMillis();
        boolean changed = pct != lastPct || !detail.equals(lastDetail);
        if (!force && (!changed || now - lastNotifMs < 500L)) return;
        lastPct = pct;
        lastDetail = detail;
        lastNotifMs = now;
        try {
            nm.notify(NOTIF_ID, buildProgress("正在静默安装", detail + " · " + pct + "%", pct));
        } catch (Throwable t) { }
    }

    private void runInstall(ArrayList<String> paths, ArrayList<String> names, ArrayList<String> tokens,
                            ArrayList<String> metas, final ArrayList<Integer> risks) {
        File ctlDir = new File(CtlUtil.ctlDir(this));
        File inDir = new File(CtlUtil.inDir(this));
        try { ctlDir.mkdirs(); inDir.mkdirs(); } catch (Throwable t) { }
        try { android.system.Os.chmod(ctlDir.getAbsolutePath(), 0777); } catch (Throwable t) { }
        try { android.system.Os.chmod(inDir.getAbsolutePath(), 0777); } catch (Throwable t) { }
        CtlUtil.openChainPerms();

        final ArrayList<String> okNames = new ArrayList<String>();
        final ArrayList<String> failLines = new ArrayList<String>();
        final String[] okPkgBox = new String[]{null};

        final int n = paths.size();
        final String[] nameArr = new String[n];
        final String[] tokenArr = new String[n];
        final String[] pathArr = new String[n];
        final long[] sizeArr = new long[n];
        final InstallStore.Rec[] recArr = new InstallStore.Rec[n];
        final boolean[] okArr = new boolean[n];
        final String[] outArr = new String[n];
        for (int i = 0; i < n; i++) {
            nameArr[i] = (names != null && i < names.size() && names.get(i) != null && names.get(i).length() > 0)
                    ? names.get(i) : ("安装包 " + (i + 1));
            tokenArr[i] = (tokens != null && i < tokens.size() && tokens.get(i) != null && tokens.get(i).length() > 0)
                    ? tokens.get(i) : "p" + i + "_" + SystemClock.elapsedRealtime();
            pathArr[i] = paths.get(i);
            File stagedForSize = new File(pathArr[i]);
            File bundleForSize = PackageBundles.companionBundle(stagedForSize, tokenArr[i]);
            long rawSize = (bundleForSize != null && bundleForSize.isFile() && bundleForSize.length() > 0)
                    ? bundleForSize.length() : stagedForSize.length();
            sizeArr[i] = Math.max(1L, rawSize);
        }

        // v13.63：批量安装拉满并行管道（最多 MAX_PARALLEL_INSTALLS 路），每个 APK 独立 token 指令/会话/回执文件
        final File fCtlDir = ctlDir;
        final AtomicInteger seq = new AtomicInteger(1);
        int workers = Math.min(MAX_PARALLEL_INSTALLS, Math.max(1, n));
        ExecutorService pool = Executors.newFixedThreadPool(workers, new ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "actctl-install-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        });
        for (int i = 0; i < n; i++) {
            final int idx = i;
            final String name = nameArr[i];
            final String token = tokenArr[i];
            final String path = pathArr[i];
            final long rawSize = sizeArr[i];
            pool.execute(new Runnable() {
                public void run() {
                    long t0 = SystemClock.elapsedRealtime();
                    synchronized (lock) {
                        activeStarts.put(idx, t0);
                        activeNames.put(idx, name);
                        activeCount++;
                        curName = name;
                        curSize = rawSize;
                    }
                    ui.post(new Runnable() {
                        public void run() { publishProgress(true); }
                    });
                    String[] r;
                    try {
                        r = runOne(fCtlDir, token, path);
                    } catch (Throwable t) {
                        r = new String[]{"0", "安装异常：" + t};
                    }
                    boolean ok = r != null && "1".equals(r[0]);
                    String out = r == null ? "" : (r[1] == null ? "" : r[1]);

                    // v13.40：安装成功后按主页开关「自动清理安装包」删除原始 APK（失败不清，保留给用户重试）
                    try {
                        File stagedFile = new File(path);
                        if (ok && ApkCleanup.enabled(InstallService.this)) {
                            ApkCleanup.cleanupOriginal(InstallService.this, stagedFile);
                        } else {
                            ApkCleanup.forget(stagedFile);
                        }
                    } catch (Throwable t) {
                        android.util.Log.w("ActCtlCloudScan", "apk cleanup err " + t);
                    }

                    InstallStore.Rec rec = new InstallStore.Rec();
                    rec.name = name;
                    rec.size = rawSize;
                    rec.time = System.currentTimeMillis();
                    rec.ok = ok;
                    rec.risk = (risks != null && idx < risks.size() && risks.get(idx) != null) ? risks.get(idx) : 0;
                    rec.msg = ok ? "" : shortReason(out);
                    if (metas != null && idx < metas.size() && metas.get(idx) != null) {
                        String[] mv = metas.get(idx).split("\t", -1);
                        if (mv.length > 0) rec.pkg = mv[0];
                        if (mv.length > 1) rec.ver = mv[1];
                    }
                    recArr[idx] = rec;
                    okArr[idx] = ok;
                    outArr[idx] = out;

                    double actual = Math.max(0.05d, (SystemClock.elapsedRealtime() - t0) / 1000d);
                    synchronized (lock) {
                        activeStarts.remove(idx);
                        activeNames.remove(idx);
                        activeCount = Math.max(0, activeCount - 1);
                        done = done + 1;
                        if (!activeStarts.isEmpty()) {
                            curStartMs = activeStarts.values().iterator().next().longValue();
                        } else {
                            curStartMs = 0L;
                        }
                        // 用真实耗时更新 EMA：后续批次的假进度曲线按它定时间常数（快装学快、慢装学慢）
                        estSec = Math.max(0.12d, Math.min(6.0d, estSec * 0.5d + actual * 0.5d));
                    }
                    ui.post(new Runnable() {
                        public void run() { publishProgress(true); }
                    });
                }
            });
        }
        pool.shutdown();
        try {
            pool.awaitTermination(Long.MAX_VALUE, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }

        // 全部管道结束后按原始顺序汇总记录/结果，保证记录顺序和用户选择顺序一致
        for (int i = 0; i < n; i++) {
            InstallStore.Rec rec = recArr[i];
            if (rec == null) continue;
            InstallStore.add(this, rec);
            if (okArr[i]) {
                okNames.add(nameArr[i]);
                if (okPkgBox[0] == null && rec.pkg != null && rec.pkg.length() > 0) okPkgBox[0] = rec.pkg;
            } else {
                failLines.add(nameArr[i] + "：" + shortReason(outArr[i]));
            }
        }
        ui.post(new Runnable() {
            public void run() {
                finishInstall(okNames, failLines, paths, okPkgBox[0]);
            }
        });
    }

    /** 写 <token>.cmd → 等控制器回 <token>.res（ok=1|0 + out=…） */
    static String[] runOne(File ctlDir, String token, String path) {
        File res = new File(ctlDir, token + ".res");
        File cmd = new File(ctlDir, token + ".cmd");
        try { if (res.exists()) res.delete(); } catch (Throwable t) { }
        try {
            File tmp = new File(ctlDir, token + ".cmd.tmp");
            FileOutputStream fo = new FileOutputStream(tmp);
            fo.write(("cmd=install\npath=" + path + "\ntoken=" + token + "\n").getBytes("UTF-8"));
            fo.flush();
            fo.close();
            try { android.system.Os.chmod(tmp.getAbsolutePath(), 0666); } catch (Throwable t) { }
            if (!tmp.renameTo(cmd)) {
                // 个别文件系统 rename 失败时直接写目标
                FileOutputStream fo2 = new FileOutputStream(cmd);
                fo2.write(("cmd=install\npath=" + path + "\ntoken=" + token + "\n").getBytes("UTF-8"));
                fo2.flush();
                fo2.close();
                tmp.delete();
            }
            try { android.system.Os.chmod(cmd.getAbsolutePath(), 0666); } catch (Throwable t) { }
        } catch (Throwable t) {
            return new String[]{"0", "写指令失败：" + t};
        }
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < TIMEOUT_MS) {
            if (res.exists()) {
                String txt = readText(res);
                if (txt.contains("ok=")) {
                    boolean ok = txt.contains("ok=1");
                    String out = "";
                    for (String line : txt.split("\n")) {
                        if (line.startsWith("out=")) out = line.substring(4);
                    }
                    try { res.delete(); } catch (Throwable t) { }
                    try { if (cmd.exists()) cmd.delete(); } catch (Throwable t) { }
                    return new String[]{ok ? "1" : "0", out};
                }
            }
            try { Thread.sleep(150); } catch (Throwable e) { break; }
        }
        return new String[]{"0", "超时：控制器未响应（服务是否已激活？）"};
    }

    static String stripExtName(String fn) {
        if (fn == null) return "";
        int i = fn.lastIndexOf('.');
        return i > 0 ? fn.substring(0, i) : fn;
    }

    static String shortReason(String out) {
        if (out == null) return "未知错误";
        String s = out.trim();
        if (s.length() == 0) return "未知错误";
        if (s.contains("getPackageArchiveInfo null")) return "不是有效的 APK（解析失败）";
        int i = s.indexOf("STATUS_MESSAGE=");
        if (i >= 0) {
            String t = s.substring(i + "STATUS_MESSAGE=".length()).trim();
            int sp = t.indexOf(' ');
            if (sp > 0) t = t.substring(0, sp);
            if (t.startsWith("INSTALL_FAILED_VERSION_DOWNGRADE")) return "版本降级：已装版本更高";
            if (t.startsWith("INSTALL_FAILED_UPDATE_INCOMPATIBLE")) return "签名不一致，需先卸载旧版";
            if (t.startsWith("INSTALL_FAILED_USER_RESTRICTED")) return "被系统限制，请检查“安装未知应用”开关";
            if (t.startsWith("INSTALL_FAILED_INSUFFICIENT_STORAGE")) return "存储空间不足";
            if (t.startsWith("INSTALL_PARSE_FAILED")) return "APK 解析失败";
            if (t.length() > 0) return t;
        }
        if (s.length() > 80) s = s.substring(0, 80) + "…";
        return s;
    }

    private void finishInstall(final List<String> okNames, final List<String> failLines, List<String> paths, String okPkg) {
        running = false;
        ui.removeCallbacks(tick);
        // 清掉暂存安装包（成功的控制器已删，失败的也清，失败信息已进记录）；分包合集的 .bundle 一并清理
        for (String p : paths) {
            try {
                File pf = new File(p);
                File bf = new File(pf.getParentFile(), stripExtName(pf.getName()) + PackageBundles.BUNDLE_EXT);
                if (bf.isFile()) bf.delete();
                pf.delete();
            } catch (Throwable t) { }
        }
        String title;
        String text;
        if (failLines.isEmpty()) {
            title = "静默安装完成";
            text = "已安装 " + okNames.size() + " 个应用";
        } else if (okNames.isEmpty()) {
            title = "静默安装失败";
            text = failLines.get(0);
        } else {
            title = "安装完成 · 部分失败";
            text = "成功 " + okNames.size() + " 个 · 失败 " + failLines.size() + " 个";
        }
        try {
            Notification.Builder nb = baseBuilder(title, text).setOngoing(false).setAutoCancel(true).setProgress(0, 0, false);
            if (!failLines.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                if (!okNames.isEmpty()) sb.append("成功：").append(okNames.size()).append(" 个\n");
                for (String f : failLines) sb.append("• ").append(f).append("\n");
                nb.setStyle(new Notification.BigTextStyle().bigText(sb.toString().trim()));
            }
            nm.notify(NOTIF_ID, nb.build());
        } catch (Throwable t) { }
        try { stopForeground(false); } catch (Throwable t) { }

        final ArrayList<String> okList = new ArrayList<String>(okNames);
        final ArrayList<String> failList = new ArrayList<String>(failLines);
        String reason = null;
        if (!failLines.isEmpty()) {
            String f = failLines.get(0);
            int ci = f.indexOf('：');
            reason = (ci > 0 && ci < f.length() - 1) ? f.substring(ci + 1) : f;
        }
        final boolean hasPending = PendingInstall.hasItems();

        // v12.31：只有「单个 APK 且安装成功」才在完成态后再弹第二次侧窗（关闭 / 打开）。
        // 批量安装、失败、或没有可启动的桌面入口时，保持原来的 2 秒完成态。
        String launchPkg = null;
        if (okNames.size() == 1 && failLines.isEmpty() && paths.size() == 1
                && okPkg != null && okPkg.length() > 0) {
            try {
                if (getPackageManager().getLaunchIntentForPackage(okPkg) != null) launchPkg = okPkg;
            } catch (Throwable t) { }
        }
        final String pkgToOpen = launchPkg;
        final boolean showPost = pkgToOpen != null;

        final Runnable cleanup = new Runnable() {
            public void run() {
                // 全部成功：浮条消失时顺手收掉通知；有失败则保留通知（里面列了失败详情）
                if (failList.isEmpty()) {
                    try { nm.cancel(NOTIF_ID); } catch (Throwable t) { }
                }
                // 完成态缩回时如果已经有新会话接管（安装期间点了新 APK 且确认卡已经弹出），什么都不用做
                if (running || confirmPhase) return;
                // v13.14：先装完安全的；如果有风险项被保留，停在这里弹标红确认卡等用户确认
                if (hasRiskRemainder() && instance != null) {
                    confirmPhase = true;
                    scanning = false;
                    scanDone = true;
                    try {
                        startForeground(NOTIF_ID, buildProgress("准备安装", "等待确认…", 0));
                    } catch (Throwable t) { }
                    if (showSessionConfirmCard()) return;
                    confirmPhase = false;
                }
                // 安装期间点进来的 APK（排队在 PendingInstall 里）：完成态缩回后接着弹它的确认卡
                if (hasPending && instance != null) {
                    startConfirmSession();
                    if (confirmPhase) return;
                }
                // 弹窗缩回后恢复状态栏 + 清会话暂存
                BarHider.restoreAsync(InstallService.this);
                PendingInstall.clear();
                stopSelf();
            }
        };

        // 顶部灵动岛切成完成态（绿波浪 + 32px 钩子 + 「完成」）。
        // 单个安装成功时顶部完成卡多留一点（等侧窗 3 秒自动退出后再收），避免侧窗还亮着顶部先没了。
        boolean shown = TopProgress.done(this, okNames.size(), failLines.size(), reason, cleanup,
                showPost ? 3300L : 2000L);
        if (!shown) {
            if (!running && !confirmPhase) cleanup.run();
            try { Toast.makeText(this, title + " · " + text, Toast.LENGTH_LONG).show(); } catch (Throwable t) { }
            return;
        }
        if (showPost && InstallStore.sideEnabled(this)) {
            // 第二次侧窗：上「关闭」= 音量 +，下「打开」= 音量 −，3 秒无操作自动退出
            SideOverlay.showPostInstall(this, new Runnable() {
                public void run() {   // 关闭
                    TopProgress.hidePop(cleanup);
                }
            }, new Runnable() {
                public void run() {   // 打开：先收起完成卡，再让控制器（shell/root）直接启动刚装好的应用
                    TopProgress.hidePop(new Runnable() {
                        public void run() {
                            launchInstalledApp(pkgToOpen);
                            cleanup.run();
                        }
                    });
                }
            });
        }
    }

    /** 启动刚安装好的应用（带桌面入口的普通 APK） */
    private boolean launchInstalledApp(String pkg) {
        // v12.31：优先写指令让控制器（uid 2000 / root，shell 身份）启动刚装好的应用。
        // 普通 App 从后台/悬浮窗 startActivity 在 vivo 上会被 AppJumpPrompt 拦截成「想要打开 xxx」二次确认；
        // 控制器是 shell 身份，直接启动不弹该确认，点侧窗「打开」就真的进应用。
        try {
            File ctlDir = new File(CtlUtil.ctlDir(this));
            try { ctlDir.mkdirs(); } catch (Throwable t) { }
            try { android.system.Os.chmod(ctlDir.getAbsolutePath(), 0777); } catch (Throwable t) { }
            String token = "open" + System.currentTimeMillis();
            String body = "cmd=launch\npkg=" + pkg + "\ntoken=" + token + "\n";
            File cmd = new File(ctlDir, token + ".cmd");
            File tmp = new File(ctlDir, token + ".cmd.tmp");
            FileOutputStream fo = new FileOutputStream(tmp);
            fo.write(body.getBytes("UTF-8"));
            fo.flush();
            fo.close();
            try { android.system.Os.chmod(tmp.getAbsolutePath(), 0666); } catch (Throwable t) { }
            if (!tmp.renameTo(cmd)) {
                FileOutputStream fo2 = new FileOutputStream(cmd);
                fo2.write(body.getBytes("UTF-8"));
                fo2.flush();
                fo2.close();
                tmp.delete();
            }
            try { android.system.Os.chmod(cmd.getAbsolutePath(), 0666); } catch (Throwable t) { }
            IslandOverlay.note(this, "post-open cmd sent " + pkg);
            return true;
        } catch (Throwable t) {
            IslandOverlay.note(this, "post-open cmd FAIL " + pkg + " " + t);
        }
        // 控制器指令实在写不进去才退回 App 自己 startActivity（部分机型可能弹一次系统跳转确认）
        try {
            Intent li = getPackageManager().getLaunchIntentForPackage(pkg);
            if (li == null) {
                IslandOverlay.note(this, "post-open no launch intent " + pkg);
                return false;
            }
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            IslandOverlay.note(this, "post-open direct launch " + pkg);
            startActivity(li);
            return true;
        } catch (Throwable t) {
            IslandOverlay.note(this, "post-open FAIL " + pkg + " " + t);
            try { Toast.makeText(this, "打开失败，请从桌面手动打开", Toast.LENGTH_SHORT).show(); } catch (Throwable t2) { }
            return false;
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (instance == this) instance = null;
        scanGen++;
        scanning = false;
        scanDone = false;
        // 防御：服务被销毁时确保状态栏一定恢复（正常流程里 onHidden / cancel 已恢复过，重复恢复无副作用）
        if (confirmPhase || running || PendingInstall.hasItems()) {
            BarHider.restoreAsync(this);
            if (PendingInstall.hasItems()) PendingInstall.deleteFiles();   // 排队待确认的暂存别留
            PendingInstall.clear();
        }
        // 服务异常死亡时别把待确认的暂存 APK 留在 ctl/in 里
        synchronized (cLock) {
            for (File f : cFiles) {
                try { if (f != null) { ApkCleanup.forget(f); f.delete(); } } catch (Throwable t) { }
            }
            clearSessionLocked();
        }
        confirmPhase = false;
    }

    static String readText(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[(int) Math.min(f.length(), 4096)];
            int n = in.read(b);
            in.close();
            if (n <= 0) return "";
            return new String(b, 0, n, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }
}