package com.actctl.installer;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;

import java.io.File;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * v13.16：调用 vivo 系统安全引擎（com.iqoo.secure / VirusScanService）。
 * 系统安装器同款：360/QVS + AVL + Avast 本地引擎 + VivoCloudEngine + 诈骗/工信部规则。
 * 绑定后发 what=1（filePath/sourcePkgName/originalName），服务回 what=2：
 * virusType、virusRiskType、virusDes、fraudLevel、fraudTip、fraudSource、fraudType。
 */
final class VivoScanClient {
    private static final String TAG = "ActCtlVivoScan";
    private static final String PKG = "com.iqoo.secure";
    private static final String CLS = "com.iqoo.secure.service.VirusScanService";
    private static final String ACTION = "com.iqoo.secure.server.virus_scan";

    private static final Object SERVICE_LOCK = new Object();

    private VivoScanClient() { }

    /**
     * 串行化调用：VirusScanService 同一时刻只接受一个在途请求，并发 bind 会出现串包/无回复。
     * 这里统一排队，保证批量检测里每个包都真正拿到系统引擎结果，而不是悄悄落到云端兜底。
     */
    static CloudScan.Result scan(Context ctx, File file, String sourcePkg, String sourceLabel, long timeoutMs) {
        synchronized (SERVICE_LOCK) {
            return scanLocked(ctx, file, sourcePkg, sourceLabel, timeoutMs);
        }
    }

    /**
     * 阻塞等待系统引擎结果；服务不可用/超时/无回复/回复包名不匹配返回 null（调用方可重试或回退云接口）。
     */
    private static CloudScan.Result scanLocked(Context ctx, File file, String sourcePkg, String sourceLabel, long timeoutMs) {
        if (ctx == null || file == null || !file.isFile()) return null;
        {
            final Context app = ctx.getApplicationContext();
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Bundle> reply = new AtomicReference<Bundle>();
            final AtomicBoolean bindOk = new AtomicBoolean(false);
            final Handler main = new Handler(Looper.getMainLooper());
            final String path = file.getAbsolutePath();
            final long t0 = System.currentTimeMillis();

            final ServiceConnection[] connRef = new ServiceConnection[1];
            final Messenger[] replyMessenger = new Messenger[1];
            final Messenger[] serviceMessenger = new Messenger[1];

            final Runnable unbind = new Runnable() {
                public void run() {
                    try {
                        if (connRef[0] != null && bindOk.get()) {
                            app.unbindService(connRef[0]);
                        }
                    } catch (Throwable t) { }
                    connRef[0] = null;
                }
            };

            final Handler replyHandler = new Handler(Looper.getMainLooper()) {
                public void handleMessage(Message msg) {
                    if (msg.what == 2) {
                        try {
                            reply.set(msg.getData());
                            main.removeCallbacks(unbind);
                            unbind.run();
                        } finally {
                            latch.countDown();
                        }
                    }
                }
            };

            connRef[0] = new ServiceConnection() {
                public void onServiceConnected(ComponentName name, IBinder service) {
                    try {
                        serviceMessenger[0] = new Messenger(service);
                        replyMessenger[0] = new Messenger(replyHandler);
                        Message m = Message.obtain(null, 1);
                        Bundle b = new Bundle();
                        b.putString("filePath", path);
                        b.putString("sourcePkgName", sourcePkg == null ? "com.android.packageinstaller" : sourcePkg);
                        b.putString("originalName", sourceLabel == null ? "" : sourceLabel);
                        m.setData(b);
                        m.replyTo = replyMessenger[0];
                        serviceMessenger[0].send(m);
                        Log.i(TAG, "sent scan request " + path);
                        IslandOverlay.note(app, "vivo scan sent " + file.getName());
                    } catch (Throwable t) {
                        Log.w(TAG, "send fail", t);
                        IslandOverlay.note(app, "vivo scan send fail " + t);
                        main.removeCallbacks(unbind);
                        unbind.run();
                        latch.countDown();
                    }
                }

                public void onServiceDisconnected(ComponentName name) {
                    Log.w(TAG, "service disconnected");
                    main.removeCallbacks(unbind);
                    unbind.run();
                    latch.countDown();
                }

                public void onBindingDied(ComponentName name) {
                    Log.w(TAG, "binding died");
                    main.removeCallbacks(unbind);
                    unbind.run();
                    latch.countDown();
                }
            };

            main.post(new Runnable() {
                public void run() {
                    try {
                        Intent it = new Intent(ACTION);
                        it.setClassName(PKG, CLS);
                        boolean ok = app.bindService(it, connRef[0], Context.BIND_AUTO_CREATE);
                        bindOk.set(ok);
                        Log.i(TAG, "bindService=" + ok);
                        IslandOverlay.note(app, "vivo bind=" + ok);
                        if (!ok) {
                            latch.countDown();
                            return;
                        }
                        main.postDelayed(unbind, timeoutMs + 2000L);
                    } catch (Throwable t) {
                        Log.w(TAG, "bind fail", t);
                        IslandOverlay.note(app, "vivo bind fail " + t);
                        latch.countDown();
                    }
                }
            });

            boolean done;
            try {
                done = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                done = false;
            }
            main.post(unbind);
            long cost = System.currentTimeMillis() - t0;
            Bundle b = reply.get();
            if (!done || b == null) {
                Log.w(TAG, "no reply " + cost + "ms bind=" + bindOk.get());
                IslandOverlay.note(app, "vivo scan no reply " + cost + "ms bind=" + bindOk.get());
                // v13.49：系统查杀服务不可用/超时时，补查 i管家本地病毒缓存与隔离记录（只读 ContentProvider）
                CloudScan.Result cached = localCache(app, file);
                if (cached != null) {
                    IslandOverlay.note(app, "vivo local cache hit " + cached.text);
                    return cached;
                }
                return null;
            }
            // 并发多连接时防止系统服务把 A 包回复发给 B 连接：回复包名与本地解析不一致则丢弃，交给串行重试
            String wantPkg = null;
            try {
                PackageInfo pi = app.getPackageManager().getPackageArchiveInfo(file.getAbsolutePath(), 0);
                if (pi != null) wantPkg = pi.packageName;
            } catch (Throwable t) { }
            String gotPkg = b.getString("pkgName");
            if (wantPkg != null && gotPkg != null && gotPkg.length() > 0 && !wantPkg.equals(gotPkg)) {
                Log.w(TAG, "reply pkg mismatch want=" + wantPkg + " got=" + gotPkg + " " + cost + "ms");
                IslandOverlay.note(app, "vivo reply mismatch want=" + wantPkg + " got=" + gotPkg);
                return null;
            }
            CloudScan.Result r = map(b, file);
            if (r.level == CloudScan.LEVEL_ERROR) {
                CloudScan.Result cached = localCache(app, file);
                if (cached != null) {
                    IslandOverlay.note(app, "vivo local cache hit " + cached.text);
                    return cached;
                }
            }
            Log.i(TAG, "reply " + file.getName() + " " + cost + "ms -> " + r.level + " " + r.text);
            IslandOverlay.note(app, "vivo reply " + file.getName() + " " + cost + "ms level=" + r.level + " " + r.text
                    + " raw=" + raw(b));
            return r;
        }
    }

    /**
     * v13.49：vivo 系统安全引擎本地缓存补充检测。
     * 只读 i管家 SecureProvider 的 virus_cache_table（本地查杀缓存）与 app_isolation_table（应用隔离记录），
     * 仅在系统查杀服务无回复/无结果时兜底；按包名 + 签名 MD5 校验，避免同名不同签名误报。
     */
    private static CloudScan.Result localCache(Context ctx, File file) {
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = pm.getPackageArchiveInfo(file.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            if (pi == null || pi.packageName == null) return null;
            String pkg = pi.packageName;
            String certMd5 = "";
            try {
                if (pi.signatures != null && pi.signatures.length > 0 && pi.signatures[0] != null) {
                    MessageDigest md = MessageDigest.getInstance("MD5");
                    byte[] d = md.digest(pi.signatures[0].toByteArray());
                    StringBuilder sb = new StringBuilder();
                    for (byte x : d) sb.append(String.format(Locale.ROOT, "%02X", x & 0xFF));
                    certMd5 = sb.toString();
                }
            } catch (Throwable t) { }
            CloudScan.Result r = queryVirusCache(ctx, pkg, certMd5);
            if (r != null) return r;
            return queryIsolation(ctx, pkg);
        } catch (Throwable t) {
            return null;
        }
    }

    private static CloudScan.Result queryVirusCache(Context ctx, String pkg, String certMd5) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    Uri.parse("content://com.iqoo.secure.provider.secureprovider/virus_cache_table"),
                    new String[]{"packagename", "certmd5", "safetype", "virusname", "vivo_risk_type"},
                    "packagename=?", new String[]{pkg}, null);
            if (c == null) return null;
            CloudScan.Result warn = null;
            while (c.moveToNext()) {
                String rowPkg = c.isNull(0) ? "" : c.getString(0);
                if (!pkg.equals(rowPkg)) continue;
                String rowCert = c.isNull(1) ? "" : c.getString(1);
                if (certMd5.length() > 0 && rowCert != null && rowCert.length() > 0
                        && !certMd5.equalsIgnoreCase(rowCert)) continue;
                int safe = c.isNull(2) ? -1 : c.getInt(2);
                String virusName = c.isNull(3) ? "" : c.getString(3);
                String riskType = c.isNull(4) ? "" : c.getString(4);
                if ((virusName != null && virusName.trim().length() > 0) || safe >= 3) {
                    return new CloudScan.Result(CloudScan.LEVEL_BAD, "高风险 · vivo本地病毒库");
                }
                if (safe == 1 || safe == 2
                        || (riskType != null && riskType.trim().length() > 0 && !"0".equals(riskType.trim()))) {
                    warn = new CloudScan.Result(CloudScan.LEVEL_WARN, "中风险 · vivo本地库标记");
                }
            }
            return warn;
        } catch (Throwable t) {
            Log.w(TAG, "query virus_cache_table fail", t);
            return null;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable t) { }
        }
    }

    private static CloudScan.Result queryIsolation(Context ctx, String pkg) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    Uri.parse("content://com.iqoo.secure.provider.secureprovider/app_isolation_table"),
                    new String[]{"package_name", "risk_level", "virus_name", "virus_description"},
                    "package_name=?", new String[]{pkg}, null);
            if (c == null) return null;
            CloudScan.Result risk = null;
            while (c.moveToNext()) {
                String rowPkg = c.isNull(0) ? "" : c.getString(0);
                if (!pkg.equals(rowPkg)) continue;
                int level = c.isNull(1) ? 0 : c.getInt(1);
                String virusName = c.isNull(2) ? "" : c.getString(2);
                String desc = c.isNull(3) ? "" : c.getString(3);
                boolean named = (virusName != null && virusName.trim().length() > 0)
                        || (desc != null && desc.trim().length() > 0);
                if (level >= 2 || named) {
                    return new CloudScan.Result(CloudScan.LEVEL_BAD, "高风险 · vivo本地隔离库");
                }
                if (level == 1) risk = new CloudScan.Result(CloudScan.LEVEL_WARN, "中风险 · vivo本地库标记");
            }
            return risk;
        } catch (Throwable t) {
            Log.w(TAG, "query app_isolation_table fail", t);
            return null;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable t) { }
        }
    }

    private static String raw(Bundle b) {
        return "virusType=" + b.getInt("virusType", -99)
                + " riskType=" + b.getString("virusRiskType")
                + " des=" + b.getString("virusDes")
                + " fraudLevel=" + b.getString("fraudLevel")
                + " fraudTip=" + b.getString("fraudTip")
                + " fraudSource=" + b.getInt("fraudSource", 0)
                + " fraudType=" + b.getInt("fraudType", 0)
                + " pkg=" + b.getString("pkgName");
    }

    private static CloudScan.Result map(Bundle b, File file) {
        int virusType = b.getInt("virusType", -99);
        String des = clean(b.getString("virusDes"));
        String fraudLevel = clean(b.getString("fraudLevel"));
        String fraudTip = clean(b.getString("fraudTip"));
        int fraudSource = b.getInt("fraudSource", 0);
        int fraudType = b.getInt("fraudType", 0);

        if ("3".equals(fraudLevel) || fraudType == 1) {
            String base = fraudSource == 2 ? "高风险 · 涉诈" : "高风险 · 诈骗";
            String tip = fraudTip.length() > 0 ? fraudTip : (fraudType == 1 ? "疑似诈骗应用" : "");
            return new CloudScan.Result(CloudScan.LEVEL_BAD, CloudScan.withDetail(base, tip));
        }
        if (virusType >= 3) {
            return new CloudScan.Result(CloudScan.LEVEL_BAD,
                    CloudScan.withDetail("高风险", des.length() > 0 ? des : "系统安全引擎检出风险"));
        }
        if (virusType == 1 || virusType == 2) {
            return new CloudScan.Result(CloudScan.LEVEL_WARN,
                    CloudScan.withDetail("中风险", des.length() > 0 ? des : "系统安全引擎检出风险"));
        }
        if (virusType == 0) {
            return new CloudScan.Result(CloudScan.LEVEL_SAFE, "安全检测 · 未发现风险");
        }
        return new CloudScan.Result(CloudScan.LEVEL_ERROR, "安全检测 · 系统引擎无结果");
    }

    private static String clean(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ').trim();
        return s;
    }
}
