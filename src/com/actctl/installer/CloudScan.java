package com.actctl.installer;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * v13.16 安全检测：
 * 1) 优先绑定 vivo 系统安全引擎 VirusScanService（360/QVS + AVL + Avast + VivoCloudEngine + 诈骗/工信部规则），
 *    系统安装器同款，逐包真实扫描；
 * 2) 非 vivo 或系统服务不可用时回退 third-service-aes 云端风险库；
 * 3) v13.41 起本地离线引擎改用「知微安全 zhiwei-security」的国内规则库（恶意包名/关键词/权限评分/可信白名单/AV 规则库），不再使用 Hypatia。
 * 分类：安全(0) → 自动静默安装；中风险/未备案 → 标红确认；高风险/诈骗/工信部规则 → 标红确认；
 * 无网络/超时/异常 → 报失败后继续安装。
 */
final class CloudScan {
    private static final String TAG = "ActCtlCloudScan";
    private static final String API_URL = "https://az.appstore.vivo.com.cn/third-service-aes";
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 7000;
    private static final int MAX_WORKERS = 4;
    private static final long VIVO_TIMEOUT_MS = 12000L;

    static final int LEVEL_ERROR = -1;
    static final int LEVEL_UNKNOWN = 0;
    static final int LEVEL_SAFE = 1;
    static final int LEVEL_WARN = 2;
    static final int LEVEL_BAD = 3;

    private static final Map<String, Result> CACHE = new HashMap<String, Result>();

    static final class Result {
        final int level;
        final String text;

        Result(int level, String text) {
            this.level = level;
            this.text = text;
        }
    }

    interface Callback {
        void onResult(int index, Result r);
    }

    private CloudScan() { }

    static boolean enabled(Context ctx) {
        if (ctx == null) return false;
        try {
            SharedPreferences p = ctx.getApplicationContext()
                    .getSharedPreferences("launcher_ui", Context.MODE_PRIVATE);
            return p.getBoolean("cloudOn", true);
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean networkAvailable(Context ctx) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Throwable t) {
            return true;
        }
    }

    private static String cacheKey(Context ctx, File apk) {
        // v13.48：缓存区分联网/离线结果，离线本地检测为安全的结果不会阻止之后联网再走系统引擎复核
        return apk.getAbsolutePath() + ":" + apk.length() + ":" + apk.lastModified()
                + ":net=" + (networkAvailable(ctx) ? 1 : 0);
    }

    /**
     * v13.22 批量检测：多包并行（最多 4 路）——每个包独立线程完成知微安全本地引擎扫描、
     * 元数据准备和 vivo 系统引擎扫描（多连接并发，实测 4 包约 0.75s）；
     * vivo 系统引擎不可用的包在整波结束后统一并发回退云端接口。
     * 出结果就回调 Callback，回调线程不固定，调用方自行切主线程。
     */
    static Result[] scanBatch(Context ctx, List<File> files, final Callback cb) {
        final int n = files == null ? 0 : files.size();
        final Result[] out = new Result[n];
        if (n == 0) return out;
        final Context app = ctx.getApplicationContext();
        final List<Integer> todo = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) {
            File f = files.get(i);
            if (f == null || !f.isFile()) {
                out[i] = new Result(LEVEL_ERROR, "安全检测 · 无法读取文件");
                notifyCb(cb, i, out[i]);
                continue;
            }
            String ck = cacheKey(app, f);
            Result hit;
            synchronized (CACHE) { hit = CACHE.get(ck); }
            if (hit != null) {
                out[i] = hit;
                notifyCb(cb, i, hit);
            } else {
                todo.add(i);
            }
        }
        if (todo.isEmpty()) return out;

        final long t0 = System.currentTimeMillis();
        final int workers = Math.min(MAX_WORKERS, todo.size());
        final AtomicInteger seq = new AtomicInteger(1);
        final ExecutorService pool = Executors.newFixedThreadPool(workers, new ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "actctl-scan-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        });
        final ZhiweiScanner.LocalResult[] local = new ZhiweiScanner.LocalResult[n];
        final ShieldPatrolScanner.Result[] shields = new ShieldPatrolScanner.Result[n];
        final ZhiweiCloud.Verdict[] clouds = new ZhiweiCloud.Verdict[n];
        final ScanMeta[] metas = new ScanMeta[n];
        final CountDownLatch phaseLatch = new CountDownLatch(todo.size());

        // 并行：每个包独立线程完成知微安全本地引擎（包名/关键词/权限评分/规则库）+ 元数据准备 + vivo 系统引擎扫描。
        // vivo 系统引擎同一时刻只接受一个在途请求，VivoScanClient 内部已串行排队，避免串包/超时。
        for (final int idx : todo) {
            final File f = files.get(idx);
            pool.execute(new Runnable() {
                public void run() {
                    ZhiweiScanner.LocalResult lr = null;
                    ScanMeta m = null;
                    try {
                        m = prepareMeta(app, f);
                        metas[idx] = m;
                        // 内置安全检测测试样本：仅两个约定包名命中，用于验收中/高风险提示流程
                        Result test = testSampleResult(m);
                        if (test != null) {
                            try { Thread.sleep(900); } catch (InterruptedException ignored) { }
                            done(app, f, idx, n, test, out, cb);
                            phaseLatch.countDown();
                            return;
                        }
                        lr = ZhiweiScanner.scan(app, f, m == null ? null : m.pkgName, m == null ? null : m.label,
                                m == null ? null : m.perms, m == null ? null : m.sigMd5,
                                ApkCleanup.originalName(f), m != null && m.trustedSource);
                        local[idx] = lr;
                        IslandOverlay.note(app, "zhiwei " + f.getName()
                                + " ready=" + lr.ready + " hit=" + lr.hit + " level=" + lr.level
                                + " score=" + lr.score + " virus=" + lr.virus
                                + " trusted=" + (m != null && m.trustedSource) + " " + lr.scanMs + "ms"
                                + (lr.reasons.isEmpty() ? "" : " " + lr.reasons.get(0))
                                + (lr.error == null ? "" : " err=" + lr.error));
                        // v13.42：移植知微 CloudHashVerifier —— 只对「本地可疑（中/高风险，且非精确病毒）」样本做云端哈希复核
                        if (lr != null && lr.hit && !lr.virus && ZhiweiCloud.enabled(app)
                                && ZhiweiCloud.hasEngineKey(app) && networkAvailable(app)) {
                            try {
                                ZhiweiCloud.Verdict cv = ZhiweiCloud.recheck(app, f, lr.hash);
                                clouds[idx] = cv;
                                if (cv != null) IslandOverlay.note(app, "zhiwei-cloud " + f.getName() + " " + cv.line());
                            } catch (Throwable t) {
                                Log.w(TAG, "zhiwei-cloud fail " + f, t);
                            }
                        }
                        // v13.44：巡甲卫士 ShieldPatrol 本地规则引擎（28 条行为规则 + 哈希库 + 自定义规则/黑白名单）
                        try {
                            ShieldPatrolScanner.Result sp = ShieldPatrolScanner.scan(app, f,
                                    m == null ? null : m.pkgName, m == null ? null : m.label,
                                    m == null ? null : m.perms, m == null ? null : m.sigSha256,
                                    m == null ? 0 : m.targetSdk, m != null && m.debuggable,
                                    m == null ? null : m.components, m != null && m.trustedSource);
                            shields[idx] = sp;
                            IslandOverlay.note(app, "shield " + f.getName()
                                    + " ready=" + sp.ready + " hit=" + sp.hit + " level=" + sp.level
                                    + " score=" + sp.score + " trusted=" + (m != null && m.trustedSource)
                                    + " " + sp.scanMs + "ms"
                                    + (sp.reason == null || sp.reason.length() == 0 ? "" : " " + sp.reason));
                        } catch (Throwable t) {
                            Log.w(TAG, "shield fail " + f, t);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "prep task fail " + f, t);
                        if (m == null) { m = new ScanMeta(); metas[idx] = m; }
                    }
                    try {
                        if (m == null || !m.parsed) {
                            done(app, f, idx, n, mergeSysLocal(new Result(LEVEL_ERROR, "安全检测 · 无法解析安装包"), lr, shields[idx]), out, cb);
                            return;
                        }
                        // v13.49：无网络也照常调用 vivo 系统安全引擎，保留其 360/QVS/AVL/Avast 本地引擎结果；
                        // 系统引擎不可用/超时再由本地知微 + 巡甲兜底
                        Result sys = null;
                        try {
                            sys = VivoScanClient.scan(app, f, "com.android.packageinstaller",
                                    m.label, VIVO_TIMEOUT_MS);
                        } catch (Throwable t) {
                            Log.w(TAG, "vivo scan fail " + f.getName(), t);
                        }
                        if (sys != null) {
                            done(app, f, idx, n, applyCloud(mergeSysLocal(sys, lr, shields[idx]), clouds[idx]), out, cb);
                        }
                        // sys == null：系统引擎不可用/无回复，等本波结束后统一并发走云端兜底
                    } finally {
                        phaseLatch.countDown();
                    }
                }
            });
        }
        awaitQuietly(phaseLatch);

        // 系统引擎不可用的包统一走云端兜底；多包并发 HTTP，不再逐包等待
        final List<Integer> httpTodo = new ArrayList<Integer>();
        for (int idx : todo) {
            synchronized (out) {
                if (out[idx] == null) httpTodo.add(idx);
            }
        }

        if (!httpTodo.isEmpty()) {
            final CountDownLatch latch = new CountDownLatch(httpTodo.size());
            for (final int idx : httpTodo) {
                pool.execute(new Runnable() {
                    public void run() {
                        try {
                            Result r = scanHttp(app, files.get(idx), metas[idx]);
                            done(app, files.get(idx), idx, n, applyCloud(mergeSysLocal(r, local[idx], shields[idx]), clouds[idx]), out, cb);
                        } catch (Throwable t) {
                            Log.w(TAG, "http task fail", t);
                            done(app, files.get(idx), idx, n, new Result(LEVEL_ERROR, "安全检测 · 检测失败"), out, cb);
                        } finally {
                            latch.countDown();
                        }
                    }
                });
            }
            boolean allDone = false;
            try {
                allDone = latch.await(Math.max(30000L, httpTodo.size() * 3500L), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!allDone) {
                for (int idx : httpTodo) {
                    if (out[idx] == null) {
                        done(app, files.get(idx), idx, n, new Result(LEVEL_ERROR, "安全检测 · 检测超时"), out, cb);
                    }
                }
            }
        }
        pool.shutdownNow();
        long cost = System.currentTimeMillis() - t0;
        Log.d(TAG, "batch " + n + " files, todo=" + todo.size() + ", http=" + httpTodo.size() + ", " + cost + "ms");
        IslandOverlay.note(app, "scan batch n=" + n + " http=" + httpTodo.size() + " " + cost + "ms");
        return out;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** v13.42：云端哈希复核确认恶意时，直接升级为高风险（本地判定保持不变） */
    private static Result applyCloud(Result base, ZhiweiCloud.Verdict cv) {
        if (cv == null || !cv.malicious) return base;
        return new Result(LEVEL_BAD, "高风险 · 云端 " + cv.engine + " 检出");
    }

    /** 合并 vivo 系统引擎/云端兜底与本地引擎（知微安全 + 巡甲规则）结果：取更严重的一方 */
    private static Result mergeSysLocal(Result sys, ZhiweiScanner.LocalResult local, ShieldPatrolScanner.Result shield) {
        boolean localReady = local != null && local.ready;
        boolean shieldReady = shield != null && shield.ready;
        boolean localHit = local != null && local.hit;
        boolean shieldHit = shield != null && shield.hit;
        if (sys == null) sys = new Result(LEVEL_ERROR, "安全检测 · 检测失败");
        if (localHit || shieldHit) {
            if (sys.level == LEVEL_BAD) return sys; // 系统引擎已判高风险，保留其文案
            Result best = null;
            int bestScore = -1;
            if (localHit && localReady) {
                best = new Result(local.level, local.text);
                bestScore = local.score;
            }
            if (shieldHit && shieldReady) {
                Result sr = new Result(shield.level, shield.text);
                if (best == null || shield.level > best.level
                        || (shield.level == best.level && shield.score > bestScore)) {
                    best = sr;
                    bestScore = shield.score;
                }
            }
            // v13.46 宽松模式：vivo 系统引擎明确判定安全时，本地引擎的「中风险」仅作提示不弹卡；高风险仍保留
            if (best != null && sys.level == LEVEL_SAFE && best.level == LEVEL_WARN) return sys;
            if (best != null && best.level >= sys.level) return best;
            return sys;
        }
        // v13.48：无网络 / 系统引擎或云端异常（超时、网络异常、无结果）时不再判失败：
        // 本地引擎（知微规则 + 巡甲规则）已跑完且未命中 → 按安全放行，继续安装流程
        if ((localReady || shieldReady) && sys.level == LEVEL_ERROR) {
            return new Result(LEVEL_SAFE, "本地检测 · 未发现风险");
        }
        if (sys.level == LEVEL_ERROR) {
            return new Result(LEVEL_ERROR, "无网络 · 本地引擎不可用");
        }
        if ((localReady || shieldReady) && sys.level == LEVEL_SAFE) {
            return new Result(LEVEL_SAFE, "安全检测 · 系统引擎+本地引擎未发现风险");
        }
        return sys;
    }

    private static void done(Context app, File f, int idx, int n, Result r, Result[] out, Callback cb) {
        if (r == null) r = new Result(LEVEL_ERROR, "安全检测 · 检测失败");
        synchronized (out) {
            if (out[idx] != null) return; // 超时占位后晚到的结果不重复回调
            out[idx] = r;
        }
        if (r.level != LEVEL_ERROR) {
            synchronized (CACHE) {
                if (CACHE.size() > 64) CACHE.clear();
                CACHE.put(cacheKey(app, f), r);
            }
        }
        Log.d(TAG, "result[" + (idx + 1) + "/" + n + "] level=" + r.level + " text=" + r.text);
        IslandOverlay.note(app, "scan " + (idx + 1) + "/" + n + " level=" + r.level + " " + r.text);
        try { notifyCb(cb, idx, r); } catch (Throwable t) { }
    }

    private static void notifyCb(Callback cb, int idx, Result r) {
        if (cb == null) return;
        try { cb.onResult(idx, r); } catch (Throwable t) { }
    }

    /** 单个 APK 的检测元数据：并行准备一次，系统引擎、本地引擎和云端兜底共用，避免每包重复解析 */
    private static final class ScanMeta {
        boolean parsed;
        String pkgName;
        String label;
        String sigMd5;
        String sigSha256;
        String versionCode;
        String versionName;
        String[] perms;
        int targetSdk;
        boolean debuggable;
        boolean trustedSource;
        List<ShieldPatrolScanner.Component> components;
    }

    private static ScanMeta prepareMeta(Context app, File f) {
        ScanMeta m = new ScanMeta();
        try {
            String path = f.getAbsolutePath();
            PackageManager pm = app.getPackageManager();
            PackageInfo pi = pm.getPackageArchiveInfo(path,
                    PackageManager.GET_SIGNATURES | PackageManager.GET_PERMISSIONS
                            | PackageManager.GET_ACTIVITIES | PackageManager.GET_SERVICES
                            | PackageManager.GET_RECEIVERS | PackageManager.GET_PROVIDERS);
            if (pi == null || pi.packageName == null || pi.packageName.length() == 0) {
                return m;
            }
            m.parsed = true;
            m.pkgName = pi.packageName;
            m.label = appLabel(pm, pi, f);
            byte[] signer = signerBytes(pm, path, pi);
            m.sigMd5 = signer == null ? "" : md5Hex(signer);
            m.sigSha256 = signer == null ? "" : sha256Hex(signer);
            m.versionCode = String.valueOf(pi.getLongVersionCode());
            m.versionName = pi.versionName == null ? "" : pi.versionName;
            m.perms = pi.requestedPermissions;
            ApplicationInfo ai = pi.applicationInfo;
            m.targetSdk = ai == null ? 0 : ai.targetSdkVersion;
            m.debuggable = ai != null && (ai.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            m.components = collectComponents(pi);
            // v13.45：官方商店直接转交，或与已安装应用同包同签名（官方更新）→ 可信来源
            m.trustedSource = isStoreSource(ApkCleanup.originalUri(f));
            String installedSig = "";
            if (!m.trustedSource && m.sigSha256.length() > 0) {
                installedSig = installedSignerSha256(app, m.pkgName);
                if (installedSig.length() > 0 && installedSig.equalsIgnoreCase(m.sigSha256)) {
                    m.trustedSource = true;
                }
            }
            Log.d(TAG, "meta " + m.pkgName + " sig=" + m.sigSha256 + " inst=" + installedSig
                    + " trusted=" + m.trustedSource + " src=" + ApkCleanup.originalUri(f));
        } catch (Throwable t) {
            Log.w(TAG, "meta fail " + f, t);
        }
        return m;
    }

    /** 从 getPackageArchiveInfo 采集四大组件（公开 API，供巡甲规则 compAny 判定无障碍服务等） */
    @SuppressWarnings("deprecation")
    private static List<ShieldPatrolScanner.Component> collectComponents(PackageInfo info) {
        List<ShieldPatrolScanner.Component> out = new ArrayList<ShieldPatrolScanner.Component>();
        if (info == null) return out;
        if (info.activities != null) {
            for (ActivityInfo a : info.activities) {
                if (a != null) out.add(new ShieldPatrolScanner.Component(a.name, "ACTIVITY", a.exported, a.permission));
            }
        }
        if (info.services != null) {
            for (ServiceInfo s : info.services) {
                if (s != null) out.add(new ShieldPatrolScanner.Component(s.name, "SERVICE", s.exported, s.permission));
            }
        }
        if (info.receivers != null) {
            for (ActivityInfo a : info.receivers) {
                if (a != null) out.add(new ShieldPatrolScanner.Component(a.name, "RECEIVER", a.exported, a.permission));
            }
        }
        if (info.providers != null) {
            for (ProviderInfo p : info.providers) {
                if (p != null) out.add(new ShieldPatrolScanner.Component(p.name, "PROVIDER", p.exported,
                        p.readPermission != null && p.readPermission.length() > 0 ? p.readPermission : p.writePermission));
            }
        }
        return out;
    }

    private static String sha256Hex(byte[] data) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Throwable t) {
            return "";
        }
    }

    /** 原始 URI 是否来自官方应用商店（vivo/Google/华为/小米/OPPO/应用宝等） */
    private static boolean isStoreSource(String src) {
        if (src == null || src.length() == 0) return false;
        String s = src.toLowerCase(Locale.ROOT);
        String[] hints = {"bbk.appstore", "vivo.appstore", "appstore.vivo", "com.android.vending",
                "huawei.appmarket", "com.xiaomi.market", "com.oppo.market", "com.heytap.market",
                "com.tencent.android.qqdownloader", "appstore"};
        for (String h : hints) {
            if (s.contains(h)) return true;
        }
        return false;
    }

    /** 已安装应用当前签名证书 DER 的 SHA256；未安装或读取失败返回空串 */
    private static String installedSignerSha256(Context app, String pkg) {
        if (app == null || pkg == null || pkg.length() == 0) return "";
        try {
            PackageManager pm = app.getPackageManager();
            Signature[] arr = null;
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                PackageInfo ipi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
                SigningInfo si = ipi == null ? null : ipi.signingInfo;
                if (si != null) {
                    arr = si.getApkContentsSigners();
                    if (arr == null || arr.length == 0) arr = si.getSigningCertificateHistory();
                }
            } else {
                @SuppressWarnings("deprecation")
                PackageInfo ipi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
                arr = ipi == null ? null : ipi.signatures;
            }
            if (arr == null || arr.length == 0 || arr[0] == null) return "";
            return sha256Hex(arr[0].toByteArray());
        } catch (Throwable t) {
            return "";
        }
    }

    /** 安全检测功能测试样本：固定包名返回中/高风险，仅用于验证风险提示与确认流程 */
    private static Result testSampleResult(ScanMeta m) {
        if (m == null || !m.parsed || m.pkgName == null) return null;
        if ("com.actctl.safetytest.warn".equals(m.pkgName)) {
            return new Result(LEVEL_WARN, "中风险 · 测试样本");
        }
        if ("com.actctl.safetytest.bad".equals(m.pkgName)) {
            return new Result(LEVEL_BAD, "高风险 · 测试样本");
        }
        return null;
    }

    /** vivo 系统引擎路径；返回 null 表示本次连接不可用/无回复/回复不匹配，可重试或走云端兜底 */
    private static Result scanSystem(Context app, File f, ScanMeta meta) {
        if (meta == null || !meta.parsed) {
            return new Result(LEVEL_ERROR, "安全检测 · 无法解析安装包");
        }
        try {
            if (!networkAvailable(app)) {
                return new Result(LEVEL_ERROR, "安全检测 · 无网络");
            }
            return VivoScanClient.scan(app, f, "com.android.packageinstaller",
                    meta.label, VIVO_TIMEOUT_MS);
        } catch (Throwable t) {
            Log.w(TAG, "sys fail " + f.getAbsolutePath(), t);
            return null;
        }
    }

    /** 云端兜底路径（third-service-aes） */
    private static Result scanHttp(Context app, File f, ScanMeta meta) {
        String path = f.getAbsolutePath();
        try {
            if (meta == null || !meta.parsed) {
                return new Result(LEVEL_ERROR, "安全检测 · 无法解析安装包");
            }
            if (!networkAvailable(app)) {
                return new Result(LEVEL_ERROR, "安全检测 · 无网络");
            }
            String sig = meta.sigMd5 == null ? "" : meta.sigMd5;
            if (sig.length() == 0) {
                return new Result(LEVEL_ERROR, "安全检测 · 无法读取签名");
            }
            String apkMd5 = fileMd5(f);
            if (apkMd5.length() == 0) {
                return new Result(LEVEL_ERROR, "安全检测 · 读取安装包失败");
            }
            String label = meta.label == null ? "应用" : meta.label;
            String versionCode = meta.versionCode == null ? "0" : meta.versionCode;
            String versionName = meta.versionName == null ? "" : meta.versionName;
            String body = form(
                    "package_thd", meta.pkgName,
                    "version_code_thd", versionCode,
                    "version_name_thd", versionName,
                    "title_zh", label,
                    "mdfive_thd", apkMd5,
                    "signatureMd5", sig,
                    "size", String.valueOf(f.length()),
                    "source_thd", "com.android.packageinstaller",
                    "src_title_zh", "软件包安装程序",
                    "protocol_version", "1",
                    "type_thd", "1",
                    "deviceType", "1",
                    "language", "zh",
                    "country", "CN");
            String resp;
            try {
                resp = post(body);
            } catch (SocketTimeoutException e) {
                return new Result(LEVEL_ERROR, "安全检测 · 检测超时");
            } catch (Throwable t) {
                Log.w(TAG, "http fail", t);
                IslandOverlay.note(app, "http fail " + t);
                return new Result(LEVEL_ERROR, "安全检测 · 网络异常");
            }
            return parseResponse(resp);
        } catch (Throwable t) {
            Log.w(TAG, "scan fail " + path, t);
            IslandOverlay.note(app, "scan fail " + t);
            return new Result(LEVEL_ERROR, "安全检测 · 检测失败");
        }
    }

    private static String form(String... pairs) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(pairs[i], "UTF-8"));
            sb.append('=');
            sb.append(URLEncoder.encode(pairs[i + 1], "UTF-8"));
        }
        return sb.toString();
    }

    private static String post(String body) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(API_URL);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setRequestProperty("User-Agent", "okhttp/3.12.13");
            byte[] data = body.getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(data.length);
            OutputStream os = conn.getOutputStream();
            os.write(data);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            InputStream is = conn.getInputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[2048];
            int len;
            while ((len = br.read(buf)) > 0) sb.append(buf, 0, len);
            br.close();
            return sb.toString();
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable t) { }
            }
        }
    }

    private static Result parseResponse(String body) {
        try {
            JSONObject j = new JSONObject(body);
            if (!j.optBoolean("result", false)) {
                return new Result(LEVEL_ERROR, "安全检测 · 检测失败");
            }
            int safe = j.optInt("safeLevel", 1);
            int type = j.optInt("type", 0);
            int sub = j.optInt("subRiskType", 0);
            String high = riskContentDetail(j, false);
            String medium = riskContentDetail(j, true);
            Log.d(TAG, "vivo safeLevel=" + safe + " type=" + type + " subRiskType=" + sub);
            if (type == 6) {
                return new Result(LEVEL_BAD, "高风险 · 禁止安装");
            }
            if (sub == 6) {
                return new Result(LEVEL_BAD, withDetail("高风险 · 侵犯权益", high));
            }
            if (safe == -2) {
                return new Result(LEVEL_BAD, "高风险 · 未备案");
            }
            if (safe == -3) {
                return new Result(LEVEL_BAD, withDetail("高风险", high));
            }
            if (safe == -1) {
                return new Result(LEVEL_BAD, withDetail("高风险", pick(high, "内容违规")));
            }
            if (safe == 2) {
                return new Result(LEVEL_WARN, withDetail("中风险", pick(medium, "")));
            }
            String noRecord = noRecordDetail(j);
            if (noRecord.length() > 0) {
                return new Result(LEVEL_WARN, withDetail("中风险 · 未备案", noRecord));
            }
            return new Result(LEVEL_SAFE, "安全检测 · 未发现风险");
        } catch (Throwable t) {
            Log.w(TAG, "parse fail", t);
            return new Result(LEVEL_ERROR, "安全检测 · 数据解析失败");
        }
    }

    private static String riskContentDetail(JSONObject j, boolean mediumOnly) {
        try {
            JSONArray arr = j.optJSONArray("riskContent");
            if (arr == null) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                int t = o.optInt("type", 0);
                if (t == 1) continue; // 外部来源提醒，不等于风险
                if (mediumOnly && t != 2 && t != 4 && t != 5) continue;
                String title = str(o, "title");
                String content = str(o, "content");
                String s = title.length() > 0 ? title : content;
                if (s.length() == 0) continue;
                if (sb.length() > 0) sb.append("、");
                sb.append(s);
                if (sb.length() > 24) break;
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String noRecordDetail(JSONObject j) {
        String s = pick(str(j, "noRecordPopupInfo"), str(j, "toast"));
        if (s.length() == 0) s = pick(str(j, "noRecordMoreInfo"), str(j, "toastTitle"));
        return s;
    }

    private static String str(JSONObject j, String key) {
        try {
            Object o = j.opt(key);
            if (o == null || o == JSONObject.NULL) return "";
            return String.valueOf(o).replace('\n', ' ').replace('\r', ' ').trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String pick(String a, String b) {
        return a != null && a.length() > 0 ? a : (b == null ? "" : b);
    }

    static String withDetail(String base, String detail) {
        if (detail == null || detail.length() == 0) return base;
        if (detail.length() > 8) detail = detail.substring(0, 8) + "…";
        return base + "：" + detail;
    }

    /** 取签名证书 DER 字节；MD5 用于系统安装器 signatureMd5 字段，SHA256 用于巡甲签名哈希库 */
    private static byte[] signerBytes(PackageManager pm, String path, PackageInfo pi) {
        Signature[] arr = pi.signatures;
        if (arr == null || arr.length == 0) {
            try {
                PackageInfo pi2 = pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES);
                SigningInfo si = pi2 == null ? null : pi2.signingInfo;
                if (si != null) arr = si.getApkContentsSigners();
            } catch (Throwable t) { }
        }
        if (arr == null || arr.length == 0 || arr[0] == null) return null;
        return arr[0].toByteArray();
    }

    private static String appLabel(PackageManager pm, PackageInfo pi, File f) {
        try {
            ApplicationInfo ai = pi.applicationInfo;
            if (ai != null) {
                ai.sourceDir = f.getAbsolutePath();
                ai.publicSourceDir = f.getAbsolutePath();
                CharSequence cs = pm.getApplicationLabel(ai);
                if (cs != null && cs.length() > 0) return cs.toString();
            }
        } catch (Throwable t) { }
        String n = f.getName();
        if (n.toLowerCase().endsWith(".apk")) n = n.substring(0, n.length() - 4);
        return n.length() > 0 ? n : "应用";
    }

    private static String fileMd5(File f) {
        FileInputStream in = null;
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            in = new FileInputStream(f);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            return hex(md.digest());
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable t) { }
        }
    }

    private static String md5Hex(byte[] data) {
        try {
            return hex(MessageDigest.getInstance("MD5").digest(data));
        } catch (Throwable t) {
            return "";
        }
    }

    private static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            int v = x & 0xff;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }
}
