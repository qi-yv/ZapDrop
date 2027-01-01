package com.actctl.installer;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 安装确认入口（v12）：本 Activity 只负责收 Intent / 暂存 APK / 解析元数据（1×1 透明窗口），
 * 解析完把会话数据交给 InstallService 后立刻 finish() —— 顶层不再有 Activity，
 * 确认弹窗/进度/完成全部由前台服务用系统悬浮窗显示（弹窗外触摸可直接落到下方 App）。
 */
public class InstallActivity extends Activity {
    /** 控制器接管失败（如私有 content:// 只授给系统安装器）时发来的提示卡请求 */
    static final String ACTION_NOTICE = "com.actctl.installer.action.TAKEOVER_FAILED";
    /** v12.15：私有 content:// 安装包接管不了 → 顶部灵动岛提示卡「取消 / 去安装」（真实悬浮窗，不是截图） */
    static final String ACTION_OFFER_FLOAT = "com.actctl.installer.action.SHOW_OFFER_FLOAT";
    /** v12.16：挂起超时后让提示卡自己收起 */
    static final String ACTION_OFFER_DISMISS = "com.actctl.installer.action.DISMISS_OFFER";
    private BroadcastReceiver offerDismissReceiver;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean handedOff = false;
    private boolean overlaySettingsRequested = false;
    private final List<Item> items = new ArrayList<Item>();
    private final List<File> mineStaged = new ArrayList<File>();
    /** Activity 自己弹的卡（读取中/未激活/读取失败）期间是否已隐藏状态栏图标；交给服务后由服务负责恢复 */
    private boolean barHidden = false;
    /** v12.3：已有确认弹窗时再点 APK → 不弹「正在读取」，静默解析后追加进原来的确认卡（单 → 批量叠片） */
    private boolean appendMode = false;
    /** 本次解析的产物已交给服务端确认会话（弹窗归服务管，Activity 结束时不能 hideNow） */
    private boolean sessionKept = false;
    /** Intent 代数：singleTask 下连点两次会走 onNewIntent，旧的解析线程发现代数变了就丢弃自己的产地 */
    private int gen = 0;

    private static final class Item {
        String appLabel;
        String displayName;
        String packageName;
        String versionName;
        long versionCode;
        long size;
        File file;
        Drawable icon;
        String token;
        /** 精确去重键：包名|versionCode|大小 */
        String dupKey;
        /** 预检去重键：文件名|大小 */
        String srcKey;
    }

    // =====================================================================
    // 生命周期
    // =====================================================================

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setupWindow();
        Intent it = getIntent();
        boolean fromCtl = it != null && (it.hasExtra("ixc") || ACTION_NOTICE.equals(it.getAction())
                || ACTION_OFFER_FLOAT.equals(it.getAction()));
        if (!InstallStore.silent(this) && !fromCtl) {
            Toast.makeText(this, "静默安装已关闭，可在「ZapDrop」中开启", Toast.LENGTH_SHORT).show();
            finishNoAnim();
            return;
        }
        handleIncoming(it);
    }

    @Override
    protected void onNewIntent(Intent it) {
        super.onNewIntent(it);
        setIntent(it);
        // 确认会话的弹窗归服务管：onNewIntent 时不能把它 hideNow 掉（否则正在等的确认卡被自己关掉）
        boolean keepSession = InstallService.confirmActive();
        if (!handedOff && !sessionKept && !keepSession) {
            IslandOverlay.hideNow();
        }
        if (!handedOff) cleanupStaged();
        handedOff = false;
        sessionKept = false;
        appendMode = false;
        items.clear();
        boolean fromCtl = it != null && (it.hasExtra("ixc") || ACTION_NOTICE.equals(it.getAction())
                || ACTION_OFFER_FLOAT.equals(it.getAction()));
        if (!InstallStore.silent(this) && !fromCtl) {
            Toast.makeText(this, "静默安装已关闭，可在「ZapDrop」中开启", Toast.LENGTH_SHORT).show();
            finishNoAnim();
            return;
        }
        handleIncoming(it);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (overlaySettingsRequested) {
            overlaySettingsRequested = false;
            boolean ok = IslandOverlay.available(this);
            if (!items.isEmpty() && !isFinishing()) {
                if (ok) handOffConfirm();
                else {
                    Toast.makeText(this, "未开启「显示在其他应用上层」，无法显示弹窗", Toast.LENGTH_SHORT).show();
                    restoreBarIfHidden();
                    finishNoAnim();
                }
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterOfferDismiss();
        if (!handedOff && !sessionKept) {
            // 服务端的确认弹窗不能被正在收尾的 Activity 关掉（追加/重复提示结束后服务还在等确认）
            if (!InstallService.confirmActive()) IslandOverlay.hideNow();
            cleanupStaged();
            restoreBarIfHidden();
        }
    }

    @Override
    public void onBackPressed() {
        cancelFlow();
    }

    private void setupWindow() {
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(0));
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        // 1×1 透明、不可触摸、不抢焦点：只用来收 Intent / 拿 URI 授权，不挡任何触摸
        w.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
        try {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = 1;
            lp.height = 1;
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        } catch (Throwable t) { }
        w.setStatusBarColor(0);
        w.setNavigationBarColor(0);
    }

    private void finishNoAnim() {
        unregisterOfferDismiss();
        finish();
        overridePendingTransition(0, 0);
    }

    private void unregisterOfferDismiss() {
        if (offerDismissReceiver != null) {
            try { unregisterReceiver(offerDismissReceiver); } catch (Throwable t) { }
            offerDismissReceiver = null;
        }
    }

    private void dismissOfferUi() {
        unregisterOfferDismiss();
        IslandOverlay.hidePop(new Runnable() {
            public void run() {
                restoreBarIfHidden();
                finishNoAnim();
            }
        });
    }

    /** Activity 阶段弹卡前隐藏状态栏图标（vivo 状态栏图层高于悬浮窗，否则时间/电池会叠在卡上） */
    private void hideBarForOverlay() {
        if (barHidden) return;
        try { if (!IslandOverlay.available(this)) return; } catch (Throwable t) { return; }
        barHidden = true;
        BarHider.hideAsync(this);
    }

    /** Activity 阶段弹卡收起后恢复状态栏（交给服务后不要调用，由服务负责） */
    private void restoreBarIfHidden() {
        if (!barHidden) return;
        barHidden = false;
        BarHider.restoreAsync(this);
    }

    /** 取消/关闭弹窗：缩回胶囊后收起本入口 */
    private void cancelFlow() {
        IslandOverlay.hidePop(new Runnable() {
            public void run() {
                restoreBarIfHidden();
                finishNoAnim();
            }
        });
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    // =====================================================================
    // 收 Intent → 暂存 → 解析
    // =====================================================================

    private void handleIncoming(Intent it) {
        if (it != null && ACTION_OFFER_FLOAT.equals(it.getAction())) {
            showOfferCard(it);
            return;
        }
        if (it != null && ACTION_NOTICE.equals(it.getAction())) {
            String t = it.getStringExtra("t");
            String b = it.getStringExtra("b");
            showErrorCard(t == null ? "无法接管安装" : t, b == null ? "" : b);
            return;
        }
        List<Uri> uris = collectIncomingApkUris(it);
        if (uris.isEmpty()) {
            Toast.makeText(this, "未发现可安装的 APK 文件", Toast.LENGTH_SHORT).show();
            finishNoAnim();
            return;
        }
        final int myGen = ++gen;
        // 确认弹窗已经开着（还没点安装/取消）：再点 APK 静默解析后追加进同一张确认卡
        appendMode = InstallService.confirmActive();
        // 读取/解析全程静默：不弹「正在读取安装包…」胶囊，解析完直接出确认卡（确认卡由服务端弹）
        String ixc = it != null ? it.getStringExtra("ixc") : null;
        // v13.66：控制器转存的包会带上原始安装包来源，用于安装成功后清理原路径
        String srcUri = it != null ? it.getStringExtra("srcUri") : null;
        String srcPath = it != null ? it.getStringExtra("srcPath") : null;
        // v13.76：从 Android/data 选择的安装包，按文件逐个带上原始路径和显示名
        ArrayList<String> srcPaths = it != null ? it.getStringArrayListExtra("srcPaths") : null;
        ArrayList<String> srcNames = it != null ? it.getStringArrayListExtra("srcNames") : null;
        String srcName = it != null ? it.getStringExtra("srcName") : null;
        if (srcNames == null && srcName != null && srcName.length() > 0) {
            srcNames = new ArrayList<String>();
            srcNames.add(srcName);
        }
        prepare(uris, ixc, myGen, srcUri, srcPath, srcNames, srcPaths);
    }

    /** uri 的大小提示（文件大小，拿不到返回 -1）：用来在复制前预检重复点击的同一个 APK */
    private long queryUriSize(Uri uri) {
        if (uri == null) return -1;
        if ("file".equals(uri.getScheme())) {
            String p = uri.getPath();
            return p == null ? -1 : new File(p).length();
        }
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{android.provider.OpenableColumns.SIZE}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Throwable t) {
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable t) { }
            }
        }
        return -1;
    }

    /** 收集分享 / 打开 / 批量分享进来的 APK Uri（仿 AEGIS collectIncomingApkUris） */
    private List<Uri> collectIncomingApkUris(Intent intent) {
        List<Uri> raw = new ArrayList<Uri>();
        if (intent == null) return raw;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) raw.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) raw.addAll(list);
        } else if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            raw.add(intent.getData());
        }
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) raw.add(u);
            }
        }
        boolean typeIsApk = PackageBundles.isSupportedMime(intent.getType());
        boolean singleView = Intent.ACTION_VIEW.equals(action) && raw.size() == 1;
        List<Uri> out = new ArrayList<Uri>();
        HashSet<String> seen = new HashSet<String>();
        for (Uri u : raw) {
            if (u == null) continue;
            if (!seen.add(u.toString())) continue;
            String name = queryApkDisplayName(u);
            String type = null;
            try { type = getContentResolver().getType(u); } catch (Throwable t) { }
            boolean nameOk = PackageBundles.isSupportedName(name);
            boolean typeOk = PackageBundles.isSupportedMime(type);
            if (nameOk || typeOk || typeIsApk || singleView) out.add(u);
        }
        return out;
    }

    private void prepare(final List<Uri> uris, final String ixc, final int myGen,
                         final String srcUriExtra, final String srcPathExtra,
                         final List<String> srcNamesExtra, final List<String> srcPathsExtra) {
        final boolean fAppend = appendMode;
        final int totalPre = uris.size();
        final String[] preTokens = new String[totalPre];
        final String[] preNames = new String[totalPre];
        final String[] preSrcKeys = new String[totalPre];
        final boolean[] preDup = new boolean[totalPre];
        boolean reserveOk = false;
        if (fAppend) {
            File preInDir = null;
            try { preInDir = new File(CtlUtil.inDir(this)); } catch (Throwable t) { }
            ArrayList<String> rtok = new ArrayList<String>();
            ArrayList<String> rname = new ArrayList<String>();
            ArrayList<String> rsrc = new ArrayList<String>();
            int dupCnt = 0;
            for (int i = 0; i < totalPre; i++) {
                Uri u = uris.get(i);
                String tok = (i == 0 && ixc != null && ixc.length() > 0) ? ixc : CtlUtil.mkToken();
                if (u != null && "file".equals(u.getScheme()) && u.getPath() != null) {
                    File ua = new File(u.getPath()).getAbsoluteFile();
                    if (ua.getParentFile() != null && preInDir != null
                            && ua.getParentFile().getAbsolutePath().equals(preInDir.getAbsolutePath())) {
                        tok = stripExt(ua.getName());
                    }
                }
                preTokens[i] = tok;
                String nm = (srcNamesExtra != null && i < srcNamesExtra.size()) ? srcNamesExtra.get(i) : null;
                if (nm == null || nm.isEmpty()) {
                    try { nm = queryApkDisplayName(u); } catch (Throwable t) { nm = null; }
                }
                if (nm == null || nm.isEmpty()) nm = "安装包_" + (i + 1);
                preNames[i] = nm;
                long sh = -1;
                try { sh = queryUriSize(u); } catch (Throwable t) { }
                String sk = sh >= 0 ? (nm + "|" + sh) : null;
                preSrcKeys[i] = sk;
                if (sk != null && InstallService.confirmHasDupKey(sk)) {
                    preDup[i] = true;
                    dupCnt++;
                    continue;
                }
                rtok.add(tok);
                rname.add(nm);
                rsrc.add(sk);
            }
            if (totalPre > 0 && dupCnt >= totalPre) {
                IslandOverlay.shake();
                finishNoAnim();
                return;
            }
            if (!rtok.isEmpty()) {
                int res = InstallService.confirmAppendReserve(rtok, rname, rsrc);
                if (res > 0) {
                    reserveOk = true;
                    final ArrayList<String> revealTokens = new ArrayList<String>(rtok);
                    ui.postDelayed(new Runnable() {
                        public void run() {
                            if (myGen == gen) InstallService.confirmAppendReveal(revealTokens);
                        }
                    }, 120L);
                } else if (res == 0) {
                    IslandOverlay.shake();
                    finishNoAnim();
                    return;
                } else {
                    appendMode = false;
                }
            }
        }
        final boolean fAppendReserve = reserveOk;
        new Thread(new Runnable() {
            public void run() {
                final File inDir = new File(CtlUtil.inDir(InstallActivity.this));
                File ctlDir = new File(CtlUtil.ctlDir(InstallActivity.this));
                try { ctlDir.mkdirs(); inDir.mkdirs(); } catch (Throwable t) { }
                try { android.system.Os.chmod(ctlDir.getAbsolutePath(), 0777); } catch (Throwable t) { }
                try { android.system.Os.chmod(inDir.getAbsolutePath(), 0777); } catch (Throwable t) { }
                CtlUtil.openChainPerms();
                final PackageManager pm = getPackageManager();
                final int total = uris.size();
                // v13.22：多包准备并行化（最多 4 路）：复制暂存、查文件名/大小、解析包名/图标/版本同时进行
                final String[] tokens = new String[total];
                for (int i = 0; i < total; i++) {
                    tokens[i] = (fAppendReserve && preTokens[i] != null) ? preTokens[i]
                            : ((i == 0 && ixc != null && ixc.length() > 0) ? ixc : CtlUtil.mkToken());
                }
                final Item[] stagedArr = new Item[total];
                final String[] errs = new String[total];
                final List<File> localMine = Collections.synchronizedList(new ArrayList<File>());
                final AtomicInteger dupSkipped = new AtomicInteger(0);
                final int workers = Math.max(1, Math.min(4, total));
                final AtomicInteger pseq = new AtomicInteger(1);
                ExecutorService prepPool = Executors.newFixedThreadPool(workers, new ThreadFactory() {
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "actctl-prep-" + pseq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });
                final CountDownLatch latch = new CountDownLatch(total);
                for (int i = 0; i < total; i++) {
                    final int idx = i;
                    prepPool.execute(new Runnable() {
                        public void run() {
                            String name = "安装包_" + (idx + 1);
                            final List<File> made = new ArrayList<File>();
                            String token = fAppendReserve ? preTokens[idx] : tokens[idx];
                            boolean completed = false;
                            try {
                                if (fAppendReserve && preDup[idx]) return;
                                Uri uri = uris.get(idx);
                                if (fAppendReserve && preNames[idx] != null && !preNames[idx].isEmpty()) {
                                    name = preNames[idx];
                                } else {
                                    String extraName = (srcNamesExtra != null && idx < srcNamesExtra.size())
                                            ? srcNamesExtra.get(idx) : null;
                                    if (extraName != null && !extraName.isEmpty()) {
                                        name = extraName;
                                    } else {
                                        String qn = queryApkDisplayName(uri);
                                        if (qn != null && !qn.isEmpty()) name = qn;
                                    }
                                }
                                long sizeHint = fAppendReserve ? -1 : queryUriSize(uri);
                                String srcKey = fAppendReserve ? preSrcKeys[idx]
                                        : (sizeHint >= 0 ? (name + "|" + sizeHint) : null);
                                // 预检：已在确认列表里的同一个安装包（文件名+大小）→ 不复制不解析
                                if (!fAppendReserve && fAppend && srcKey != null && InstallService.confirmHasDupKey(srcKey)) {
                                    dupSkipped.incrementAndGet();
                                    return;
                                }
                                File file = null;
                                File bundleFile = null;
                                // 控制器转交过来的：控制器已把安装包搬到 in/<token>.apk 或 in/<token>.bundle，直接复用
                                if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                                    File ua = new File(uri.getPath()).getAbsoluteFile();
                                    if (ua.isFile() && ua.getParentFile() != null
                                            && ua.getParentFile().getAbsolutePath().equals(inDir.getAbsolutePath())) {
                                        String fn = ua.getName();
                                        if (!fAppendReserve) token = stripExt(fn);
                                        if (fn.toLowerCase(Locale.US).endsWith(PackageBundles.BUNDLE_EXT)
                                                || PackageBundles.isBundleFile(ua)) {
                                            bundleFile = new File(inDir, token + PackageBundles.BUNDLE_EXT);
                                            if (!ua.getAbsolutePath().equals(bundleFile.getAbsolutePath())) {
                                                moveOrCopy(ua, bundleFile);
                                            }
                                            if (!bundleFile.isFile() || bundleFile.length() <= 0)
                                                throw new IOException("分包合集暂存失败");
                                            made.add(bundleFile);
                                            file = new File(inDir, token + ".apk");
                                            PackageBundles.extractBase(bundleFile, file);
                                            made.add(file);
                                        } else {
                                            file = ua;
                                        }
                                    }
                                }
                                if (file == null) {
                                    File tmp = new File(inDir, token + ".tmp");
                                    long copied = 0;
                                    InputStream is = null;
                                    FileOutputStream fo = null;
                                    try {
                                        is = openApkInput(uri);
                                        fo = new FileOutputStream(tmp);
                                        byte[] buf = new byte[65536];
                                        int n;
                                        while ((n = is.read(buf)) > 0) {
                                            fo.write(buf, 0, n);
                                            copied += n;
                                        }
                                        fo.flush();
                                    } catch (Throwable e) {
                                        closeQuietly(is);
                                        closeQuietly(fo);
                                        try { tmp.delete(); } catch (Throwable t) { }
                                        errs[idx] = "读取「" + name + "」失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                                        return;
                                    } finally {
                                        closeQuietly(is);
                                        closeQuietly(fo);
                                    }
                                    if (copied <= 0) {
                                        try { tmp.delete(); } catch (Throwable t) { }
                                        errs[idx] = "「" + name + "」为空文件或无法读取";
                                        return;
                                    }
                                    if (PackageBundles.isBundleFile(tmp)) {
                                        // APKS / XAPK / APKM / 含 APK 的 ZIP：原合集保留为 <token>.bundle 交给控制器拆包安装，
                                        // 同时解压出 base.apk 作为主文件给确认卡、安全检测与元数据解析使用
                                        bundleFile = new File(inDir, token + PackageBundles.BUNDLE_EXT);
                                        moveOrCopy(tmp, bundleFile);
                                        try { tmp.delete(); } catch (Throwable t) { }
                                        try {
                                            file = new File(inDir, token + ".apk");
                                            PackageBundles.extractBase(bundleFile, file);
                                        } catch (Throwable e) {
                                            try { bundleFile.delete(); } catch (Throwable t) { }
                                            try { if (file != null) file.delete(); } catch (Throwable t) { }
                                            errs[idx] = "解析「" + name + "」失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                                            return;
                                        }
                                        made.add(bundleFile);
                                        made.add(file);
                                    } else {
                                        file = new File(inDir, token + ".apk");
                                        moveOrCopy(tmp, file);
                                        try { tmp.delete(); } catch (Throwable t) { }
                                        made.add(file);
                                    }
                                    ApkCleanup.remember(InstallActivity.this, file, uri);
                                    try { android.system.Os.chmod(file.getAbsolutePath(), 0666); } catch (Throwable t) { }
                                    if (bundleFile != null) {
                                        try { android.system.Os.chmod(bundleFile.getAbsolutePath(), 0666); } catch (Throwable t) { }
                                    }
                                }
                                ApkCleanup.rememberName(file, name);
                                if (srcUriExtra != null && srcUriExtra.length() > 0) {
                                    try {
                                        ApkCleanup.remember(InstallActivity.this, file, Uri.parse(srcUriExtra));
                                    } catch (Throwable t) { }
                                }
                                if (srcPathExtra != null && srcPathExtra.length() > 0) {
                                    try { ApkCleanup.rememberPath(file, srcPathExtra); } catch (Throwable t) { }
                                }
                                if (srcPathsExtra != null && idx < srcPathsExtra.size()) {
                                    String ep = srcPathsExtra.get(idx);
                                    if (ep != null && ep.length() > 0) {
                                        try { ApkCleanup.rememberPath(file, ep); } catch (Throwable t) { }
                                    }
                                }
                                if (!fAppendReserve) localMine.addAll(made);
                                Item it = new Item();
                                it.displayName = name;
                                it.file = file;
                                it.token = token;
                                it.size = (bundleFile != null && bundleFile.length() > 0) ? bundleFile.length() : file.length();
                                it.srcKey = srcKey;
                                fillMeta(it, pm);
                                it.dupKey = (it.packageName == null || it.packageName.isEmpty() ? it.appLabel : it.packageName)
                                        + "|" + it.versionCode + "|" + it.size;
                                if (fAppendReserve) {
                                    // v13.81：占位项已在确认卡里，这里原地补全图标/应用名/元数据
                                    IslandOverlay.ConfirmItem ci = toConfirm(it);
                                    String finalName = it.appLabel == null ? it.displayName : it.appLabel;
                                    String finalMeta = (it.packageName == null ? "" : it.packageName) + "\t" + formatVersion(it);
                                    boolean kept = InstallService.confirmFinalizeAppend(token,
                                            it.file.getAbsolutePath(), finalName, finalMeta, ci, it.file, srcKey);
                                    if (kept) {
                                        completed = true;
                                    } else {
                                        for (File f : made) {
                                            ApkCleanup.forget(f);
                                            try { f.delete(); } catch (Throwable t) { }
                                        }
                                    }
                                } else {
                                    stagedArr[idx] = it;
                                }
                            } catch (Throwable e) {
                                for (File f : made) {
                                    ApkCleanup.forget(f);
                                    try { f.delete(); } catch (Throwable t) { }
                                }
                                errs[idx] = "读取「" + name + "」失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                            } finally {
                                if (fAppendReserve && !completed && !preDup[idx]) {
                                    InstallService.confirmRemovePlaceholder(token);
                                    for (File f : made) {
                                        ApkCleanup.forget(f);
                                        try { f.delete(); } catch (Throwable t) { }
                                    }
                                }
                                latch.countDown();
                            }
                        }
                    });
                }
                boolean finished = false;
                try {
                    finished = latch.await(120000L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                prepPool.shutdownNow();
                String firstErr = null;
                for (int i = 0; i < total; i++) {
                    if (errs[i] != null) { firstErr = errs[i]; break; }
                }
                if (!finished && firstErr == null) firstErr = "读取安装包超时";
                if (firstErr != null) {
                    if (fAppendReserve) {
                        for (int i = 0; i < total; i++) {
                            if (!preDup[i] && preTokens[i] != null) InstallService.confirmRemovePlaceholder(preTokens[i]);
                        }
                    }
                    for (File f : localMine) { ApkCleanup.forget(f); try { f.delete(); } catch (Throwable t) { } }
                    postShowError("无法读取安装包", firstErr);
                    return;
                }
                if (fAppendReserve) {
                    // v13.81：追加占位已完成落地，收起本次透明 Activity 即可（确认卡由服务刷新图标）
                    for (File f : localMine) { ApkCleanup.forget(f); try { f.delete(); } catch (Throwable t) { } }
                    ui.post(new Runnable() {
                        public void run() {
                            if (myGen == gen) finishNoAnim();
                        }
                    });
                    return;
                }
                List<Item> staged = new ArrayList<Item>();
                for (int i = 0; i < total; i++) {
                    if (stagedArr[i] != null) staged.add(stagedArr[i]);
                }

                boolean active;
                try {
                    active = CtlUtil.probe(InstallActivity.this).kindActive();
                } catch (Throwable t) {
                    active = false;
                }
                // 弹窗现在是系统悬浮窗：用 uid 2000 的 appops 顺手把「显示在其他应用上层」打开（AEGIS 同款）
                if (!IslandOverlay.available(InstallActivity.this)) {
                    try { CtlUtil.sh("appops set " + getPackageName() + " SYSTEM_ALERT_WINDOW allow", 5000); } catch (Throwable t) { }
                }
                final boolean factive = active;
                final int fdup = dupSkipped.get();
                ui.post(new Runnable() {
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (myGen != gen) {
                            // 解析期间又被点了新 APK（onNewIntent 已重新开始）：丢弃这批旧产物
                            for (File f : localMine) { ApkCleanup.forget(f); try { f.delete(); } catch (Throwable t) { } }
                            return;
                        }
                        mineStaged.addAll(localMine);
                        items.clear();
                        items.addAll(staged);
                        if (fAppend) {
                            if (!items.isEmpty()) {
                                // 已有确认会话：追加进去（文件所有权交给会话）→ 确认卡原地变形为批量叠片
                                int added = InstallService.confirmAppend(buildPaths(items), buildNames(items), buildTokens(items),
                                        buildMetas(items), toConfirmList(), buildFiles(items));
                                if (added > 0) {
                                    sessionKept = true;
                                    mineStaged.clear();
                                    items.clear();
                                    finishNoAnim();
                                    return;
                                }
                                if (added == 0) {
                                    // 全是被重复点的 APK：不重复添加，弹窗微微震一下表示「已在列表里」
                                    IslandOverlay.shake();
                                    cleanupStaged();
                                    finishNoAnim();
                                    return;
                                }
                                // added < 0：确认会话刚被取消/已开始安装 → 按全新会话继续往下走
                                appendMode = false;
                            } else {
                                // 预检就判掉了：全是重复点击
                                if (fdup > 0) IslandOverlay.shake();
                                finishNoAnim();
                                return;
                            }
                        }
                        if (items.isEmpty()) {
                            finishNoAnim();
                            return;
                        }
                        if (!factive) {
                            showInactiveCard();
                        } else if (!IslandOverlay.available(InstallActivity.this)) {
                            requestOverlayPermission();
                        } else {
                            // 交给前台服务显示确认弹窗，本 Activity 立刻退出（顶层无 Activity，弹窗外触摸才能穿透）
                            handOffConfirm();
                        }
                    }
                });
            }
        }, "actctl-install-prepare").start();
    }

    private void fillMeta(Item item, PackageManager pm) {
        String label = item.displayName;
        if (label != null) label = label.replaceAll("(?i)\\.(apks|xapk|apkm|apk|zip)$", "");
        if (label == null || label.isEmpty()) label = "未知应用";
        item.appLabel = label;
        try {
            PackageInfo pi = pm.getPackageArchiveInfo(item.file.getAbsolutePath(), 0);
            if (pi != null) {
                ApplicationInfo ai = pi.applicationInfo;
                if (ai != null) {
                    ai.sourceDir = item.file.getAbsolutePath();
                    ai.publicSourceDir = item.file.getAbsolutePath();
                    try {
                        CharSequence cs = pm.getApplicationLabel(ai);
                        if (cs != null && cs.length() > 0) item.appLabel = cs.toString();
                    } catch (Throwable t) { }
                    try {
                        item.icon = ai.loadIcon(pm);
                    } catch (Throwable t) { }
                }
                item.packageName = pi.packageName;
                item.versionName = pi.versionName;
                item.versionCode = pi.getLongVersionCode();
            }
        } catch (Throwable t) { }
    }

    private String formatVersion(Item item) {
        String v = item.versionName == null ? "" : item.versionName.trim();
        if (item.versionCode > 0) {
            v = v.isEmpty() ? String.valueOf(item.versionCode) : v + " (" + item.versionCode + ")";
        }
        return v.isEmpty() ? "未知" : v;
    }

    private String queryApkDisplayName(Uri uri) {
        if (uri == null) return null;
        if ("file".equals(uri.getScheme())) {
            String p = uri.getPath();
            return p == null ? null : new File(p).getName();
        }
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{"_display_name"}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex("_display_name");
                if (idx >= 0 && !c.isNull(idx)) {
                    String s = c.getString(idx);
                    if (s != null && !s.isEmpty()) return s;
                }
            }
        } catch (Throwable t) {
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable t) { }
            }
        }
        return uri.getLastPathSegment();
    }

    private InputStream openApkInput(Uri uri) throws IOException {
        if ("file".equals(uri.getScheme())) {
            String p = uri.getPath();
            if (p == null) throw new IOException("无效文件路径");
            return new FileInputStream(p);
        }
        InputStream is = getContentResolver().openInputStream(uri);
        if (is == null) throw new IOException("无法读取文件");
        return is;
    }

    static String stripExt(String fn) {
        if (fn == null) return "";
        int i = fn.lastIndexOf('.');
        return i > 0 ? fn.substring(0, i) : fn;
    }

    static void moveOrCopy(File src, File dst) throws IOException {
        if (src == null || dst == null) throw new IOException("无效文件路径");
        if (dst.exists()) try { dst.delete(); } catch (Throwable t) { }
        if (src.renameTo(dst)) return;
        InputStream in = null;
        FileOutputStream fo = null;
        try {
            in = new FileInputStream(src);
            fo = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
            fo.flush();
        } finally {
            closeQuietly(in);
            closeQuietly(fo);
        }
        if (!dst.isFile() || dst.length() <= 0) throw new IOException("写入暂存文件失败");
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try { c.close(); } catch (Throwable t) { }
        }
    }

    private void cleanupStaged() {
        for (File f : mineStaged) {
            ApkCleanup.forget(f);
            try { f.delete(); } catch (Throwable t) { }
        }
        mineStaged.clear();
        for (Item it : items) {
            try { if (it.file != null) { ApkCleanup.forget(it.file); it.file.delete(); } } catch (Throwable t) { }
        }
        items.clear();
    }

    private void postShowError(final String title, final String body) {
        ui.post(new Runnable() {
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                if (appendMode) {
                    // 已经在确认弹窗里追加：不能把确认卡顶掉，用 Toast 提示这个文件读不了
                    Toast.makeText(InstallActivity.this, title + "：" + body, Toast.LENGTH_LONG).show();
                    finishNoAnim();
                } else {
                    showErrorCard(title, body);
                }
            }
        });
    }

    private static void deleteFilesQuietly(List<File> fs) {
        if (fs == null) return;
        for (File f : fs) {
            try { if (f != null) f.delete(); } catch (Throwable t) { }
        }
    }

    // =====================================================================
    // 状态卡片（全部走 IslandOverlay 悬浮窗）
    // =====================================================================

    private IslandOverlay.ConfirmItem toConfirm(Item it) {
        IslandOverlay.ConfirmItem ci = new IslandOverlay.ConfirmItem();
        ci.label = it.appLabel == null ? it.displayName : it.appLabel;
        ci.icon = it.icon;
        ci.key = it.dupKey;
        ci.srcKey = it.srcKey;
        return ci;
    }

    private ArrayList<IslandOverlay.ConfirmItem> toConfirmList() {
        ArrayList<IslandOverlay.ConfirmItem> out = new ArrayList<IslandOverlay.ConfirmItem>();
        for (Item it : items) out.add(toConfirm(it));
        return out;
    }

    private ArrayList<String> buildPaths(List<Item> list) {
        ArrayList<String> out = new ArrayList<String>();
        for (Item it : list) out.add(it.file.getAbsolutePath());
        return out;
    }

    private ArrayList<String> buildNames(List<Item> list) {
        ArrayList<String> out = new ArrayList<String>();
        for (Item it : list) out.add(it.appLabel == null ? it.displayName : it.appLabel);
        return out;
    }

    private ArrayList<String> buildTokens(List<Item> list) {
        ArrayList<String> out = new ArrayList<String>();
        for (Item it : list) out.add(it.token);
        return out;
    }

    private ArrayList<String> buildMetas(List<Item> list) {
        ArrayList<String> out = new ArrayList<String>();
        for (Item it : list) out.add((it.packageName == null ? "" : it.packageName) + "\t" + formatVersion(it));
        return out;
    }

    private ArrayList<File> buildFiles(List<Item> list) {
        ArrayList<File> out = new ArrayList<File>();
        for (Item it : list) out.add(it.file);
        return out;
    }

    private void requestOverlayPermission() {
        if (overlaySettingsRequested) return;
        overlaySettingsRequested = true;
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            Toast.makeText(this, "需要开启「显示在其他应用上层」才能显示安装弹窗", Toast.LENGTH_LONG).show();
            restoreBarIfHidden();
            finishNoAnim();
        }
    }

    private void showInactiveCard() {
        if (!IslandOverlay.available(this)) {
            // 未激活 + 没悬浮窗权限：直接跳主界面去激活（主界面才有权限引导）
            Toast.makeText(this, "ZapDrop未激活，请先在本应用中激活", Toast.LENGTH_SHORT).show();
            IslandOverlay.hideNow();
            restoreBarIfHidden();
            try {
                Intent i = new Intent(this, LauncherActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable t) { }
            finishNoAnim();
            return;
        }
        hideBarForOverlay();
        boolean ok = IslandOverlay.showInactive(this,
                new Runnable() {
                    public void run() {
                        cancelFlow();
                    }
                },
                new Runnable() {
                    public void run() {
                        IslandOverlay.hidePop(new Runnable() {
                            public void run() {
                                restoreBarIfHidden();
                                Intent i = new Intent(InstallActivity.this, LauncherActivity.class);
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                try { startActivity(i); } catch (Throwable t) { }
                                finishNoAnim();
                            }
                        });
                    }
                });
        if (!ok) requestOverlayPermission();
    }

    private void showErrorCard(String title, String body) {
        if (!IslandOverlay.available(this)) {
            Toast.makeText(this, title + "：" + body, Toast.LENGTH_LONG).show();
            restoreBarIfHidden();
            finishNoAnim();
            return;
        }
        hideBarForOverlay();
        boolean ok = IslandOverlay.showError(this, title, body, new Runnable() {
            public void run() {
                cancelFlow();
            }
        });
        if (!ok) {
            Toast.makeText(this, title + "：" + body, Toast.LENGTH_LONG).show();
            finishNoAnim();
        }
    }

    // =====================================================================
    // v12.15：私有 content:// 接管不了 → 顶部灵动岛提示卡「取消 / 去安装」
    // 背后系统安装器已被控制器放行并悄悄起好了（授权只在它手里），这里用真实悬浮窗盖在原 App 上；
    // 点「去安装」把系统安装器的任务调到前台；点「取消」让控制器把它 force-stop 掉。
    // =====================================================================

    private void showOfferCard(final Intent it) {
        String l = it.getStringExtra("l");
        if (l == null || l.length() == 0) l = "该应用";
        final String label = l;
        final int instTask = it.getIntExtra("inst", -1);
        final boolean hold = it.getBooleanExtra("hold", false);
        final boolean vd = it.getBooleanExtra("vd", false);
        Drawable icon = null;
        try {
            String auth = it.getStringExtra("a");
            if (auth != null && auth.length() > 0) {
                android.content.pm.ProviderInfo pi = getPackageManager().resolveContentProvider(auth, 0);
                if (pi != null && pi.applicationInfo != null) {
                    icon = getPackageManager().getApplicationIcon(pi.applicationInfo);
                }
            }
        } catch (Throwable t) { }
        if (!IslandOverlay.available(this)) {
            // 没悬浮窗权限：没法弹卡。挂起模式直接放行（不能把安装卡死）；旧模式把系统安装器调出来
            if (hold) {
                writeCtlCmd("cmd=showinstaller\nhold=1\n");
            } else if (vd) {
                // v12.18：安装器任务在虚拟显示里，App 无权跨屏挪任务，必须让控制器挪回主屏
                writeCtlCmd("cmd=showinstaller\ntask=" + instTask + "\nvd=1\n");
            } else {
                moveInstallerTask(instTask);
            }
            finishNoAnim();
            return;
        }
        if (hold) {
            try {
                unregisterOfferDismiss();
                offerDismissReceiver = new BroadcastReceiver() {
                    public void onReceive(Context c, Intent i) {
                        dismissOfferUi();
                    }
                };
                IntentFilter f = new IntentFilter(ACTION_OFFER_DISMISS);
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(offerDismissReceiver, f, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiver(offerDismissReceiver, f);
                }
            } catch (Throwable t) {
                offerDismissReceiver = null;
            }
        }
        hideBarForOverlay();
        boolean ok = IslandOverlay.showOffer(this, label, icon, "无法直接安装，需交给系统安装器",
                new Runnable() {
                    public void run() { cancelOffer(hold, vd); }
                },
                new Runnable() {
                    public void run() { goInstall(instTask, hold, vd); }
                });
        if (!ok) {
            if (hold) {
                writeCtlCmd("cmd=showinstaller\nhold=1\n");
            } else if (vd) {
                writeCtlCmd("cmd=showinstaller\ntask=" + instTask + "\nvd=1\n");
            } else {
                moveInstallerTask(instTask);
            }
            unregisterOfferDismiss();
            restoreBarIfHidden();
            finishNoAnim();
        }
    }

    /** 「去安装」：hold 模式 = 通知控制器放行原始 intent（此刻系统安装器才第一次启动）；旧模式 = 把已准备好的系统安装器任务调到前台 */
    private void goInstall(int taskId, boolean hold, boolean vd) {
        unregisterOfferDismiss();
        if (hold) {
            writeCtlCmd("cmd=showinstaller\nhold=1\n");
            try { IslandOverlay.note(this, "offer go HOLD"); } catch (Throwable t) { }
            IslandOverlay.hideNow();
            restoreBarIfHidden();
            finishNoAnim();
            return;
        }
        if (vd) {
            // v12.18：安装器在虚拟显示里，由控制器 moveRootTaskToDisplay(task,0)+moveTaskToFront
            writeCtlCmd("cmd=showinstaller\ntask=" + taskId + "\nvd=1\n");
            try { IslandOverlay.note(this, "offer go VD task=" + taskId); } catch (Throwable t) { }
            IslandOverlay.hideNow();
            restoreBarIfHidden();
            finishNoAnim();
            return;
        }
        boolean moved = moveInstallerTask(taskId);
        try { IslandOverlay.note(this, "offer go task=" + taskId + " moved=" + moved); } catch (Throwable t) { }
        if (!moved) {
            writeCtlCmd("cmd=showinstaller\ntask=" + taskId + "\n");
        }
        IslandOverlay.hideNow();
        restoreBarIfHidden();
        finishNoAnim();
    }

    /** 「取消」：hold 模式 = 通知控制器拒绝原始启动（系统安装器从未启动）；旧模式 = 同时 force-stop 背后的系统安装器 */
    private void cancelOffer(boolean hold, boolean vd) {
        unregisterOfferDismiss();
        if (hold) {
            writeCtlCmd("cmd=closeinstaller\nhold=1\n");
        } else if (vd) {
            writeCtlCmd("cmd=closeinstaller\nvd=1\n");
        } else {
            writeCtlCmd("cmd=closeinstaller\n");
        }
        IslandOverlay.hidePop(new Runnable() {
            public void run() {
                restoreBarIfHidden();
                finishNoAnim();
            }
        });
    }

    private boolean moveInstallerTask(int taskId) {
        if (taskId <= 0) return false;
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return false;
            android.app.ActivityOptions opts = android.app.ActivityOptions.makeCustomAnimation(this, 0, 0);
            am.moveTaskToFront(taskId, 0, opts.toBundle());
            return true;
        } catch (Throwable t) {
            try {
                ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
                if (am == null) return false;
                am.moveTaskToFront(taskId, 0);
                return true;
            } catch (Throwable t2) {
                return false;
            }
        }
    }

    private File writeCtlCmd(String content) {
        try {
            File dir = new File(CtlUtil.ctlDir(this));
            dir.mkdirs();
            String token = Long.toHexString(System.currentTimeMillis())
                    + Integer.toHexString(new java.util.Random().nextInt(0xffff));
            File cf = new File(dir, token + ".cmd");
            FileOutputStream fo = new FileOutputStream(cf);
            fo.write(content.getBytes("UTF-8"));
            fo.flush();
            fo.close();
            try { android.system.Os.chmod(cf.getAbsolutePath(), 0666); } catch (Throwable t) { }
            return cf;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 交接给 InstallService（前台服务）：确认弹窗 / 安装进度 / 完成态全在服务里跑，
     * 本 Activity 立刻 finish() 消失 —— 这样顶层只有悬浮窗没有 Activity，
     * 弹窗外的触摸才能穿透到下方 App（Android 13 的 ActivityRecordInputSink 会拦截 Activity 穿透）。
     */
    private void handOffConfirm() {
        if (items.isEmpty() || handedOff) {
            if (items.isEmpty()) finishNoAnim();
            return;
        }
        if (!IslandOverlay.available(this)) {
            requestOverlayPermission();
            return;
        }
        ArrayList<String> paths = new ArrayList<String>();
        ArrayList<String> names = new ArrayList<String>();
        ArrayList<String> tokens = new ArrayList<String>();
        ArrayList<String> metas = new ArrayList<String>();
        ArrayList<File> files = new ArrayList<File>();
        for (Item it : items) {
            paths.add(it.file.getAbsolutePath());
            names.add(it.appLabel == null ? it.displayName : it.appLabel);
            tokens.add(it.token);
            metas.add((it.packageName == null ? "" : it.packageName) + "\t" + formatVersion(it));
            files.add(it.file);
        }
        PendingInstall.deleteFiles();   // 上一份还没弹卡就被新点击顶掉：先清它的暂存再覆盖
        PendingInstall.set(paths, names, tokens, metas, toConfirmList(), files);
        handedOff = true;
        Intent svc = new Intent(this, InstallService.class);
        svc.setAction(InstallService.ACTION_CONFIRM);
        try {
            startForegroundService(svc);
        } catch (Throwable t) {
            handedOff = false;
            PendingInstall.clear();
            showErrorCard("无法启动安装服务", String.valueOf(t));
            return;
        }
        mineStaged.clear();
        items.clear();
        barHidden = false; // 会话交给服务：状态栏由服务负责隐藏/恢复，本 Activity 不再插手
        finishNoAnim();
    }
}