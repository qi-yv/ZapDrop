package com.actctl.installer;

import android.content.Intent;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.provider.Settings;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class CtlCore {
    static final String DESC = "android.app.IActivityController";
    static final String IX_PKG = "com.rosan.installer.x.revived";
    // 自带安装界面的安装器 APK
    static final String APP_PKG = "com.actctl.installer";
    static final String APP_ACT = "com.actctl.installer.InstallActivity";
    static final String CTL_DIR = "/storage/emulated/0/Android/data/" + APP_PKG + "/files/ctl";
    static final String IN_DIR = CTL_DIR + "/in";
    static PrintWriter logw;
    static int logLines = 0;
    static final long LOG_MAX = 2L * 1024 * 1024;
    static final LinkedBlockingQueue<Runnable> Q = new LinkedBlockingQueue<Runnable>();
    /** v13.63：批量安装并行管道数（与 App 侧一致，PackageInstaller 活跃会话上限约 10，留 2 个余量） */
    static final int MAX_PARALLEL_INSTALLS = 8;
    static ExecutorService installPool;
    static final AtomicInteger installSeq = new AtomicInteger(1);

    static synchronized void submitInstall(final String token, final String path) {
        if (installPool == null) {
            installPool = Executors.newFixedThreadPool(MAX_PARALLEL_INSTALLS, new ThreadFactory() {
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "actctl-ctl-install-" + installSeq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            });
        }
        try {
            installPool.execute(new Runnable() {
                public void run() {
                    try {
                        runPmInstall(token, path);
                    } catch (Throwable t) {
                        log("runPmInstall async err " + t);
                    }
                }
            });
        } catch (Throwable t) {
            log("submitInstall err " + t);
            runPmInstall(token, path);
        }
    }

    static synchronized void log(String s) {
        try {
            if (logw == null) {
                logw = new PrintWriter(new FileWriter("/data/local/tmp/ac.log", true), true);
            }
            logw.println(new SimpleDateFormat("HH:mm:ss.SSS").format(new Date()) + " " + s);
            if ((++logLines % 200) == 0) {
                File f = new File("/data/local/tmp/ac.log");
                if (f.length() > LOG_MAX) {
                    try { logw.close(); } catch (Throwable t) { }
                    logw = null;
                    File old = new File("/data/local/tmp/ac.log.1");
                    if (old.exists()) old.delete();
                    f.renameTo(old);
                    logw = new PrintWriter(new FileWriter("/data/local/tmp/ac.log", true), true);
                }
            }
        } catch (Throwable t) {
        }
    }

    public static class Ctl extends Binder implements android.app.IActivityController {
        public IBinder asBinder() {
            return this;
        }

        public boolean activityStarting(Intent intent, String pkg) {
            return decide(intent, pkg);
        }

        public boolean activityResuming(String pkg) {
            return true;
        }

        public boolean appCrashed(String processName, int pid, String shortMsg, String longMsg, long timeMillis, String stackTrace) {
            return true;
        }

        public int appEarlyNotResponding(String processName, int pid, String annotation) {
            return 0;
        }

        public int appNotResponding(String processName, int pid, String processStats) {
            return 0;
        }

        public int systemNotResponding(String msg) {
            return 1;
        }

        @Override
        public String getInterfaceDescriptor() {
            return DESC;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            try {
                if (code == 1) {
                    data.enforceInterface(DESC);
                    Intent it = null;
                    if (data.readInt() != 0) {
                        it = Intent.CREATOR.createFromParcel(data);
                    }
                    String pkg = data.readString();
                    boolean allow = decide(it, pkg);
                    reply.writeNoException();
                    reply.writeInt(allow ? 1 : 0);
                    return true;
                } else if (code == 2) {
                    data.enforceInterface(DESC);
                    data.readString();
                    reply.writeNoException();
                    reply.writeInt(1);
                    return true;
                } else if (code == 3) {
                    data.enforceInterface(DESC);
                    reply.writeNoException();
                    reply.writeInt(1);
                    return true;
                } else if (code == 4 || code == 5) {
                    data.enforceInterface(DESC);
                    reply.writeNoException();
                    reply.writeInt(0);
                    return true;
                } else if (code == 6) {
                    data.enforceInterface(DESC);
                    reply.writeNoException();
                    reply.writeInt(1);
                    return true;
                }
            } catch (Throwable t) {
                log("onTransact err code=" + code + " " + t);
                try {
                    reply.writeNoException();
                    reply.writeInt(1);
                } catch (Throwable t2) {
                }
                return true;
            }
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (Throwable t) {
                return false;
            }
        }
    }

    // ---- 可配置的额外拦截包（/data/local/tmp/ix_extra_block，一行一个包名，# 注释），换机型免重编 ----
    static final ArrayList<String> extraBlock = new ArrayList<String>();
    static long extraBlockAt = -1;

    static void loadExtraBlock() {
        try {
            File f = new File("/data/local/tmp/ix_extra_block");
            long m = f.exists() ? f.lastModified() : 0;
            if (m == extraBlockAt) return;
            extraBlockAt = m;
            extraBlock.clear();
            if (m > 0) {
                BufferedReader br = new BufferedReader(new java.io.FileReader(f));
                String l;
                while ((l = br.readLine()) != null) {
                    l = l.trim();
                    if (l.length() > 0 && !l.startsWith("#")) extraBlock.add(l);
                }
                br.close();
            }
            log("extraBlock=" + extraBlock);
        } catch (Throwable t) {
        }
    }

    static boolean isInstallerPkg(String pkg) {
        if (pkg == null) return false;
        if (pkg.equals(APP_PKG) || pkg.equals(IX_PKG)) return false;
        if (pkg.equals("com.android.packageinstaller") || pkg.equals("com.google.android.packageinstaller")
                || pkg.endsWith(".packageinstaller")) {
            return true;
        }
        loadExtraBlock();
        return extraBlock.contains(pkg);
    }

    static boolean isRootController() {
        return android.os.Process.myUid() == 0;
    }

    /**
     * v12.12：预先判断这个安装 intent 我们接不接得下。
     * 接得下 → 拦截改道走我们的灵动岛 + 静默安装；接不下 → 绝不拦，放行让系统安装器原生接管。
     * （免 root 下拦截后原始 App 的 URI 临时授权就丢了，uid2000 和系统安装器都读不到私有 content://，
     *   "先拦再转交"物理上做不到；所以唯一可靠的"交给系统安装器"就是一开始就别拦。）
     * v13.11：root 控制器进程 uid 0 可以跨过 provider 的 exported/授权检查直接读取私有 content://，
     * 因此 root 模式下不再走"猜磁盘路径"判断，统一拦截后由 contentReadTo 以 uid 0 暂存 APK。
     */
    static boolean canTakeOver(Intent it) {
        try {
            Uri d = it.getData();
            if (d == null) return true;
            String sc = d.getScheme() == null ? "" : d.getScheme();
            if ("content".equals(sc)) {
                String auth = d.getAuthority();
                if (auth != null && auth.startsWith(APP_PKG)) return true;
                if (isRootController()) {
                    log("canTakeOver root content -> " + d);
                    return true;
                }
                // 只有能映射到磁盘上真实可读文件（/sdcard、Android/data 等）的才接管；
                // 别的 App 私有 provider 的 content://（pdd.fileProvider 之类）uid2000 读不到 → 交出去
                return guessPath(d) != null;
            }
            if ("file".equals(sc)) {
                String p = d.getPath();
                if (p == null) return false;
                File f = new File(p);
                return f.isFile() && f.canRead() && f.length() > 0;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 放行给系统安装器之后，它内部后续 Activity 跳转的放行截止时间（每次内部跳转顺延 60s） */
    static volatile long passFlowUntil = 0;
    /** v12.21：点「去安装」后由控制器重放 InstallStart(file:// 暂存 APK) 触发系统安装器，
     *  这次重放不能被自己的 decide() 再次接管或抓进虚拟屏，按暂存 APK 路径放行 */
    static volatile String replayApkPath = null;
    static volatile long replayBypassUntil = 0;

    static boolean decide(Intent it, String pkg) {
        StringBuilder sb = new StringBuilder();
        sb.append("pkg=").append(pkg);
        if (it != null) {
            sb.append(" act=").append(it.getAction());
            sb.append(" data=").append(it.getData());
            sb.append(" type=").append(it.getType());
            sb.append(" flags=0x").append(Integer.toHexString(it.getFlags()));
            sb.append(" comp=").append(it.getComponent());
            sb.append(" ipkg=").append(it.getPackage());
        }
        boolean block = isInstallerPkg(pkg);
        boolean isInstallIntent = it != null && it.getData() != null
                && (Intent.ACTION_VIEW.equals(it.getAction())
                        || "android.intent.action.INSTALL_PACKAGE".equals(it.getAction()));
        // v12.21：用户点「去安装」后的重放请求，直接放行给系统安装器（含 InstallStaging/PackageIntercept）
        if (block && it != null && replayApkPath != null && System.currentTimeMillis() < replayBypassUntil) {
            String d = it.getData() == null ? "" : it.getData().toString();
            if (d.contains(replayApkPath)) {
                passFlowUntil = System.currentTimeMillis() + 600000L;
                log("replay allow(去安装重放) " + sb);
                return true;
            }
        }
        // v12.12：系统安装器被放行后的内部页面（确认页/安装中/成功页，不是外部进来的 InstallStart）
        // → 继续放行，不要半路把系统安装器的安装流程截断
        if (block && it != null && System.currentTimeMillis() < passFlowUntil) {
            String cls = it.getComponent() == null ? "" : String.valueOf(it.getComponent().getClassName());
            if (!cls.endsWith(".InstallStart")) {
                passFlowUntil = System.currentTimeMillis() + 600000L;
                if (cls.endsWith(".PackageInterceptActivity") && vdCardPending) {
                    // v12.20：绝对不能放行它——它的窗口带 HIDE_NON_SYSTEM_OVERLAY_WINDOWS，哪怕在虚拟屏里
                    // 也会全局压隐藏主屏的灵动岛卡。先拦住并保存 Intent，等用户点「去安装」再由控制器拉起。
                    pendingInterceptIntent = new Intent(it);
                    StringBuilder exb = new StringBuilder();
                    try {
                        Bundle ex = it.getExtras();
                        if (ex != null) {
                            for (String k : ex.keySet()) {
                                Object v = ex.get(k);
                                exb.append(" ").append(k).append("=").append(v);
                            }
                        }
                    } catch (Throwable t) { }
                    log("vd intercept BLOCKED (defer until go) " + sb + " extras=" + exb);
                    return false;
                }
                log("allow(已交系统安装器流程) " + sb);
                return true;
            }
        }
        boolean isConfirm = block && it != null && "android.content.pm.action.CONFIRM_INSTALL".equals(it.getAction());
        if (isConfirm) {
            sb.append(" sid=").append(it.getIntExtra("android.content.pm.extra.SESSION_ID", -1));
            try {
                android.os.Bundle ex = it.getExtras();
                if (ex != null) {
                    for (String k : ex.keySet()) {
                        Object v = ex.get(k);
                        String vs = String.valueOf(v);
                        if (vs.length() > 80) vs = vs.substring(0, 80) + "…";
                        sb.append(" [").append(k).append("=").append(vs).append("]");
                    }
                }
            } catch (Throwable t) {
            }
        }
        log((block ? "BLOCK " : "allow ") + sb);
        if (block && isInstallIntent) {
            if (!canTakeOver(it)) {
                // v13.80：吃不下（私有 content:// 等）→ 直接放行原始 intent 给 vivo 系统安装器；
                // URI 临时授权只在原始 intent 里，先拦再转交会授权丢失。
                // 放行后等系统安装器到前台，再用真实 Activity 窗口盖一张 2 秒自动收起的小提示卡
                //（系统安装器会压住非系统悬浮窗，Activity 不会被压住；不再需要确认按钮）。
                passFlowUntil = System.currentTimeMillis() + 600000L;
                pendingInterceptIntent = null;
                final Intent copy = new Intent(it);
                log("PASS-THROUGH 直接交给系统安装器 + 2秒小提示 " + sb);
                Q.add(new Runnable() {
                    public void run() {
                        promptPassThrough(copy);
                    }
                });
                return true;
            }
            final Intent copy = it;
            Q.add(new Runnable() {
                public void run() {
                    doRedirect(copy);
                }
            });
        }
        if (isConfirm) {
            final int sid = it.getIntExtra("android.content.pm.extra.SESSION_ID", -1);
            final int use = sid > 0 ? sid : pendingShellSid;
            Q.add(new Runnable() {
                public void run() {
                    autoAccept(use);
                }
            });
        }
        return !block;
    }

    /** 我们自己用 cmd package install-create 建的 session id（CONFIRM_INSTALL 的 extra 里拿不到 sid 时用它） */
    static volatile int pendingShellSid = 0;

    static Object piObj;

    static Object call(Object o, String name, Class<?>[] sig, Object... args) throws Exception {
        Method m = null;
        Class<?> c = o.getClass();
        while (c != null && m == null) {
            try {
                m = c.getDeclaredMethod(name, sig);
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            }
        }
        if (m == null) throw new NoSuchMethodException(name);
        m.setAccessible(true);
        try {
            return m.invoke(o, args);
        } catch (InvocationTargetException e) {
            Throwable t = e.getCause();
            if (t instanceof Exception) throw (Exception) t;
            throw new RuntimeException(t);
        }
    }

    static Object getField(Object o, String name) {
        try {
            Class<?> c = o.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(o);
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable t) {
        }
        return null;
    }

    static Object getPM() throws Exception {
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "package");
        return Class.forName("android.content.pm.IPackageManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, b);
    }

    static synchronized Object getPI() throws Exception {
        if (piObj != null) return piObj;
        Object pm = getPM();
        piObj = call(pm, "getPackageInstaller", new Class<?>[0]);
        return piObj;
    }

    static long fieldLong(Object o, String name) {
        try {
            Class<?> c = o.getClass();
            while (c != null) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.getLong(o);
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable t) {
        }
        return 0L;
    }

    static int[] candidateUsers() {
        ArrayList<Integer> us = new ArrayList<Integer>();
        us.add(0);
        try {
            String[] em = new File("/storage/emulated").list();
            if (em != null) {
                for (String n : em) {
                    if (n.matches("[0-9]+")) {
                        int u = Integer.parseInt(n);
                        if (!us.contains(u)) us.add(u);
                    }
                }
            }
        } catch (Throwable t) {
        }
        if (!us.contains(999)) us.add(999);
        int[] r = new int[us.size()];
        for (int i = 0; i < r.length; i++) r[i] = us.get(i);
        return r;
    }

    static int findPendingIxSession() {
        try {
            int bestId = -1;
            long bestCreated = -1;
            for (int u : candidateUsers()) {
                Object slice;
                try {
                    slice = call(getPI(), "getAllSessions", new Class<?>[]{int.class}, u);
                } catch (Throwable t) {
                    continue;
                }
                List<?> l = (List<?>) call(slice, "getList", new Class<?>[0]);
                if (l == null) continue;
                for (Object si : l) {
                    try {
                        Object instPkg = call(si, "getInstallerPackageName", new Class<?>[0]);
                        Object committed = call(si, "isCommitted", new Class<?>[0]);
                        Object active = call(si, "isActive", new Class<?>[0]);
                        Object sealed = call(si, "isSealed", new Class<?>[0]);
                        Object id0 = call(si, "getSessionId", new Class<?>[0]);
                        long cr0 = fieldLong(si, "createdMillis");
                        log("sess u=" + u + " sid=" + id0 + " inst=" + instPkg + " c=" + committed + " a=" + active + " s=" + sealed + " cr=" + cr0);
                        if (!APP_PKG.equals(instPkg) && Boolean.TRUE.equals(committed)
                                && Boolean.TRUE.equals(active) && Boolean.TRUE.equals(sealed)) {
                            Object id = call(si, "getSessionId", new Class<?>[0]);
                            long created = fieldLong(si, "createdMillis");
                            log("cand u=" + u + " sid=" + id + " inst=" + instPkg + " created=" + created);
                            if (created > bestCreated || (created == bestCreated && ((Integer) id).intValue() > bestId)) {
                                bestCreated = created;
                                bestId = ((Integer) id).intValue();
                            }
                        }
                    } catch (Throwable t) {
                    }
                }
            }
            if (bestId > 0) {
                log("findPendingIxSession -> newest sid=" + bestId + " created=" + bestCreated);
            }
            return bestId;
        } catch (Throwable t) {
            log("findPendingIxSession err " + t);
        }
        return -1;
    }

    static void autoAccept(int sid) {
        try {
            Thread.sleep(250);
            if (sid <= 0) {
                sid = findPendingIxSession();
            }
            log("autoAccept sid=" + sid);
            if (sid <= 0) {
                log("autoAccept: no session id, abort");
                return;
            }
            Object r = call(getPI(), "setPermissionsResult", new Class<?>[]{int.class, boolean.class}, sid, Boolean.TRUE);
            log("autoAccept setPermissionsResult(" + sid + ",true) -> " + r);
        } catch (Throwable t) {
            log("autoAccept err " + t);
        }
    }

    // 缓存 Android/data 目录列表，避免每次安装都 list 一遍
    static long adirsAt = 0;
    static String[] adirsCache = null;

    static String[] androidDataDirs() {
        long now = System.currentTimeMillis();
        if (adirsCache != null && now - adirsAt < 60000) return adirsCache;
        try {
            adirsCache = new File("/storage/emulated/0/Android/data").list();
        } catch (Throwable t) {
            adirsCache = null;
        }
        adirsAt = now;
        return adirsCache;
    }

    static void cleanDir(File dir, long maxAgeMs) {
        try {
            File[] old = dir.listFiles();
            if (old == null) return;
            long now = System.currentTimeMillis();
            for (File o : old) {
                if (now - o.lastModified() > maxAgeMs) o.delete();
            }
        } catch (Throwable t) {
        }
    }

    static String readAllText(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] b = new byte[(int) Math.min(f.length(), 65536)];
            int n = in.read(b);
            in.close();
            return n > 0 ? new String(b, 0, n, "UTF-8") : "";
        } catch (Throwable t) {
            return "";
        }
    }

    static void writeAllText(File f, String s) {
        try {
            FileWriter w = new FileWriter(f, false);
            w.write(s);
            w.flush();
            w.close();
        } catch (Throwable t) {
        }
    }

    static boolean copyFileTo(String src, File dst) {
        try {
            File s = new File(src);
            if (!s.isFile() || !s.canRead() || s.length() <= 0) return false;
            FileInputStream in = new FileInputStream(s);
            FileOutputStream out = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            out.flush();
            out.close();
            in.close();
            if (total <= 0) {
                dst.delete();
                return false;
            }
            return true;
        } catch (Throwable t) {
            log("copyFileTo err " + t);
            try { dst.delete(); } catch (Throwable t2) { }
            return false;
        }
    }

    /** 用 /system/bin/content read 以 uid2000 身份把 content:// 拷到目标文件 */
    static boolean contentReadTo(Uri d, File dst) {
        try {
            File err = new File("/data/local/tmp/ixcp_err.txt");
            ProcessBuilder pb = new ProcessBuilder("/system/bin/content", "read", "--uri", d.toString());
            pb.redirectOutput(dst);
            pb.redirectError(err);
            Process p = pb.start();
            boolean done = p.waitFor(120, TimeUnit.SECONDS);
            if (!done) {
                try { p.destroy(); } catch (Throwable t) { }
                dst.delete();
                log("contentReadTo timeout(120s) for " + d);
                return false;
            }
            long len = dst.length();
            String errTxt = readAllText(err).trim();
            log("contentReadTo rc=" + p.exitValue() + " len=" + len + " err=" + (errTxt.length() > 160 ? errTxt.substring(0, 160) : errTxt));
            if (len > 0 && !errTxt.contains("Exception") && !errTxt.contains("Error while")) {
                return true;
            }
            dst.delete();
            return false;
        } catch (Throwable t) {
            log("contentReadTo err " + t);
            return false;
        }
    }

    /** content://<any provider>/<segs...> -> try to map to a real readable file path (generic, no per-app table) */
    static String guessPath(Uri d) {
        try {
            List<String> segs = d.getPathSegments();
            if (segs == null || segs.isEmpty()) {
                return null;
            }
            ArrayList<String> tails = new ArrayList<String>();
            for (int drop = 0; drop <= 3 && drop < segs.size(); drop++) {
                StringBuilder sb = new StringBuilder();
                for (int i = drop; i < segs.size(); i++) {
                    if (sb.length() > 0) sb.append('/');
                    sb.append(segs.get(i));
                }
                String t = sb.toString();
                int c = t.indexOf(':');
                if (c >= 0) tails.add(t.substring(c + 1)); // documents style: primary:Download/x.apk
                tails.add(t);
            }
            // 多用户/分身：/storage/emulated/<n>/、/data/media/<n>/
            ArrayList<String> userBases = new ArrayList<String>();
            userBases.add("/storage/emulated/0/");
            userBases.add("/sdcard/");
            try {
                String[] em = new File("/storage/emulated").list();
                if (em != null) {
                    for (String n : em) {
                        if (n.matches("[0-9]+") && !n.equals("0")) {
                            String ub = "/storage/emulated/" + n + "/";
                            if (new File(ub).exists()) userBases.add(ub);
                        }
                    }
                }
            } catch (Throwable t) {
            }
            userBases.add("/data/media/0/");
            ArrayList<String> bases = new ArrayList<String>(userBases);
            bases.add("/");
            String auth = d.getAuthority();
            ArrayList<String> prefPkgs = new ArrayList<String>();
            if (auth != null) {
                String[] parts = auth.split("\\.");
                StringBuilder pref = new StringBuilder();
                for (int i = 0; i < parts.length - 1; i++) {
                    if (i > 0) pref.append('.');
                    pref.append(parts[i]);
                    if (pref.length() >= 6) prefPkgs.add(pref.toString());
                }
            }
            for (String ub : userBases) {
                for (String pp : prefPkgs) {
                    bases.add(ub + "Android/data/" + pp + "/");
                    bases.add(ub + "Android/data/" + pp + "/files/");
                    bases.add(ub + "Android/data/" + pp + "/cache/");
                    bases.add(ub + "Android/media/" + pp + "/");
                }
            }
            String[] adirs = androidDataDirs();
            if (adirs != null) {
                for (String ub : userBases) {
                    for (String n : adirs) {
                        bases.add(ub + "Android/data/" + n + "/");
                        bases.add(ub + "Android/data/" + n + "/files/");
                        bases.add(ub + "Android/data/" + n + "/cache/");
                    }
                }
            }
            for (String tail : tails) {
                if (tail.length() == 0 || tail.indexOf("..") >= 0) continue;
                for (String base : bases) {
                    String cand = base + tail; // all bases end with '/'
                    File f = new File(cand);
                    if (f.isFile() && f.canRead() && f.length() > 0) {
                        return cand;
                    }
                }
            }
        } catch (Throwable t) {
            log("guessPath err " + t);
        }
        return null;
    }

    static String mkToken() {
        return Long.toHexString(System.currentTimeMillis()) + Integer.toHexString(new java.util.Random().nextInt(0xffff));
    }

    static String runAm(String uriStr, String type, int flags, String token) {
        return runAm(uriStr, type, flags, token, null, null);
    }

    static String runAm(String uriStr, String type, int flags, String token, String srcUri, String srcPath) {
        return runAm(uriStr, type, flags, token, srcUri, srcPath, null);
    }

    static String runAm(String uriStr, String type, int flags, String token, String srcUri, String srcPath, String srcName) {
        StringBuilder out = new StringBuilder();
        try {
            ArrayList<String> cmd = new ArrayList<String>();
            cmd.add("/system/bin/am");
            cmd.add("start");
            cmd.add("-n");
            cmd.add(APP_PKG + "/" + APP_ACT);
            cmd.add("-a");
            cmd.add(Intent.ACTION_VIEW);
            if (uriStr != null) {
                cmd.add("-d");
                cmd.add(uriStr);
            }
            if (type != null) {
                cmd.add("-t");
                cmd.add(type);
            }
            if (flags != 0) {
                cmd.add("-f");
                cmd.add("0x" + Integer.toHexString(flags));
            }
            if (token != null) {
                cmd.add("--es");
                cmd.add("ixc");
                cmd.add(token);
            }
            if (srcUri != null && srcUri.length() > 0) {
                cmd.add("--es");
                cmd.add("srcUri");
                cmd.add(srcUri);
            }
            if (srcPath != null && srcPath.length() > 0) {
                cmd.add("--es");
                cmd.add("srcPath");
                cmd.add(srcPath);
            }
            if (srcName != null && srcName.length() > 0) {
                cmd.add("--es");
                cmd.add("srcName");
                cmd.add(srcName);
            }
            log("redirect: " + cmd);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) {
                log("am> " + line);
                out.append(line).append('\n');
            }
            log("am rc=" + p.waitFor());
        } catch (Throwable t) {
            log("runAm err " + t);
            out.append("EXC ").append(t).append('\n');
        }
        return out.toString();
    }

    /** 本应用(uid 10xxx)需要能读 shell(uid 2000) 创建的 staged 文件：文件 666、ctl 目录链 777 */
    static void openPerms(File dst) {
        try {
            android.system.Os.chmod(dst.getAbsolutePath(), 0666);
        } catch (Throwable t) {
            try { dst.setReadable(true, false); dst.setWritable(true, false); } catch (Throwable t2) { }
        }
        File dir = dst.getParentFile();
        for (int i = 0; i < 5 && dir != null; i++) {
            try {
                android.system.Os.chmod(dir.getAbsolutePath(), 0777);
            } catch (Throwable t) {
                try { dir.setReadable(true, false); dir.setExecutable(true, false); } catch (Throwable t2) { }
            }
            String p = dir.getAbsolutePath();
            if (p.endsWith("/Android/data/" + APP_PKG) || p.equals("/storage/emulated/0/Android/data")) break;
            dir = dir.getParentFile();
        }
    }

    /** content:// 的 authority → 所属 App 的应用名（不带引号，如「拼多多」），查不到回退「该应用」 */
    static String rawAppLabelOf(Uri d) {
        try {
            android.content.pm.PackageManager pm = getShellCtx().getPackageManager();
            String auth = d == null ? null : d.getAuthority();
            android.content.pm.ProviderInfo pi = auth == null ? null : pm.resolveContentProvider(auth, 0);
            if (pi != null && pi.packageName != null) {
                try {
                    CharSequence cs = pm.getApplicationLabel(pm.getApplicationInfo(pi.packageName, 0));
                    if (cs != null && cs.length() > 0) return String.valueOf(cs);
                } catch (Throwable t) {
                    return pi.packageName;
                }
            }
        } catch (Throwable t) {
        }
        return "该应用";
    }

    /** 带书名号的应用名，如「拼多多」 */
    static String appLabelOf(Uri d) {
        String s = rawAppLabelOf(d);
        return "该应用".equals(s) ? s : "「" + s + "」";
    }

    /** 从 content:// 的 authority 反查所属包名（用来定位原 App 的任务） */
    static String providerPkgOf(Uri d) {
        try {
            String auth = d == null ? null : d.getAuthority();
            if (auth == null) return null;
            android.content.pm.ProviderInfo pi = getShellCtx().getPackageManager().resolveContentProvider(auth, 0);
            return pi == null ? null : pi.packageName;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 把指定任务调到前台（走 activity_task 的 IActivityTaskManager binder；ActivityManager 在 app_process 里没有 ActivityThread 会 NPE） */
    static boolean moveTaskToFront(int taskId, String tag) {
        if (taskId <= 0) return false;
        try {
            Class<?> smc = Class.forName("android.os.ServiceManager");
            java.lang.reflect.Method getService = smc.getDeclaredMethod("getService", String.class);
            Object binder = getService.invoke(null, "activity_task");
            if (binder == null) {
                log("moveTaskToFront " + tag + " no activity_task binder");
                return false;
            }
            Class<?> stub = Class.forName("android.app.IActivityTaskManager$Stub");
            java.lang.reflect.Method asInterface = stub.getDeclaredMethod("asInterface", android.os.IBinder.class);
            Object atm = asInterface.invoke(null, binder);
            java.lang.reflect.Method mv = null;
            for (java.lang.reflect.Method m : atm.getClass().getMethods()) {
                if (!"moveTaskToFront".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                // Android 16：moveTaskToFront(IApplicationThread, String, int taskId, int flags, Bundle)
                if (ps.length == 5 && ps[2] == int.class && ps[3] == int.class) {
                    mv = m;
                    break;
                }
                if (ps.length == 3 && ps[0] == int.class && ps[1] == int.class) {
                    mv = m;
                }
                if (ps.length == 2 && ps[0] == int.class && ps[1] == int.class) {
                    mv = m;
                }
            }
            if (mv == null) {
                log("moveTaskToFront " + tag + " no method");
                return false;
            }
            if (mv.getParameterTypes().length == 5) mv.invoke(atm, null, "com.android.shell", taskId, 0, null);
            else if (mv.getParameterTypes().length == 3) mv.invoke(atm, taskId, 0, null);
            else mv.invoke(atm, taskId, 0);
            log("moveTaskToFront " + tag + " task=" + taskId + " ok");
            return true;
        } catch (Throwable t) {
            log("moveTaskToFront " + tag + " task=" + taskId + " err " + t);
            return false;
        }
    }

    /** 解析 am stack list：返回 [系统安装器 taskId, 原 App taskId, 安装器是否已离开 InstallStaging] */
    static int[] parseOfferTasks(String list, String provPkg) {
        int inst = -1, orig = -1, ready = 0;
        if (list == null) return new int[]{-1, -1, 0};
        for (String line : list.split("\n")) {
            int p = line.indexOf("taskId=");
            if (p < 0) continue;
            String rest = line.substring(p + 7).trim();
            int colon = rest.indexOf(':');
            if (colon <= 0) continue;
            int id;
            try {
                id = Integer.parseInt(rest.substring(0, colon).trim());
            } catch (Throwable t) {
                continue;
            }
            String desc = rest.substring(colon + 1).trim();
            if (desc.startsWith("com.android.packageinstaller/")) {
                if (inst < 0) inst = id;
                // 关键：InstallStaging 一被切到后台就会取消拷贝并报「解析软件包时出现问题」，
                // 所以必须等它把 APK 暂存完、流转到 PackageInterceptActivity / InstallInstalling 后才能把原 App 拉回前台
                String cls = "";
                int tp = desc.indexOf("topActivity=ComponentInfo{");
                if (tp >= 0) {
                    String s = desc.substring(tp);
                    int brace = s.indexOf('{');
                    if (brace >= 0) s = s.substring(brace + 1);
                    int close = s.indexOf('}');
                    if (close >= 0) s = s.substring(0, close);
                    int slash = s.indexOf('/');
                    cls = slash >= 0 ? s.substring(slash + 1) : s;
                }
                if (cls.length() > 0 && !cls.endsWith(".InstallStaging") && !cls.endsWith(".InstallStart")) {
                    ready = 1;
                }
            } else if (provPkg != null && desc.startsWith(provPkg + "/")) {
                if (orig < 0) orig = id;
            }
        }
        return new int[]{inst, orig, ready};
    }

    // ================= v12.16 挂起放行（HOLD）：不启动系统安装器，原界面一帧不动，只弹顶部灵动岛卡 =================

    static final Object holdLock = new Object();
    static int holdDecision = 0; // 0 等待，1 去安装（放行），2 取消（拒绝）
    static volatile long holdAt = 0;
    static final long HOLD_TIMEOUT_MS = 60000L;

    static void resolveHold(boolean allow) {
        synchronized (holdLock) {
            holdDecision = allow ? 1 : 2;
            holdLock.notifyAll();
        }
    }

    static boolean holdActive() {
        synchronized (holdLock) {
            return holdAt > 0;
        }
    }

    /**
     * 在原 App 的 activityStarting 回调里挂住系统安装器启动（不 return true，系统安装器就不会启动、不产生任何界面变化），
     * 同时广播唤起 1x1 透明 InstallActivity 显示顶部灵动岛提示卡（真实悬浮窗，原 App 真实界面在背后）。
     * 返回 1 = 放行原始 intent；0 = 拒绝/超时。
     */
    static int holdOfferAndWait(final Intent it) {
        long t0 = System.currentTimeMillis();
        String label;
        String auth = null;
        try {
            label = rawAppLabelOf(it.getData());
        } catch (Throwable t) {
            label = "该应用";
        }
        try {
            auth = it.getData() == null ? null : it.getData().getAuthority();
        } catch (Throwable t) { }
        final String body = "无法直接安装，需交给系统安装器";
        synchronized (holdLock) {
            holdDecision = 0;
            holdAt = t0;
        }
        boolean sent = false;
        try {
            Intent bi = new Intent("com.actctl.installer.action.SHOW_OFFER_FLOAT");
            bi.setPackage(APP_PKG);
            bi.putExtra("l", label);
            bi.putExtra("b", body);
            if (auth != null) bi.putExtra("a", auth);
            bi.putExtra("hold", true);
            bi.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            getShellCtx().sendBroadcast(bi);
            sent = true;
            log("HOLD offer broadcast sent (" + (System.currentTimeMillis() - t0) + "ms) l=" + label);
        } catch (Throwable t) {
            log("HOLD offer broadcast err " + t);
        }
        if (!sent) {
            synchronized (holdLock) { holdAt = 0; holdDecision = 0; }
            return 1; // 连卡都弹不出来就别卡死安装，直接按原生交给系统安装器
        }
        int d = 0;
        long deadline = t0 + HOLD_TIMEOUT_MS;
        synchronized (holdLock) {
            while (holdDecision == 0) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    holdLock.wait(Math.min(left, 100));
                } catch (Throwable t) {
                    break;
                }
            }
            d = holdDecision;
            holdDecision = 0;
            holdAt = 0;
        }
        if (d == 1) {
            log("HOLD allow (" + (System.currentTimeMillis() - t0) + "ms)");
            return 1;
        }
        log("HOLD " + (d == 2 ? "cancel" : "timeout") + " (" + (System.currentTimeMillis() - t0) + "ms)");
        if (d == 0) {
            try {
                Intent hi = new Intent("com.actctl.installer.action.DISMISS_OFFER");
                hi.setPackage(APP_PKG);
                getShellCtx().sendBroadcast(hi);
            } catch (Throwable t) { }
        }
        return 0;
    }

    // ================= v12.18 虚拟显示中转：系统安装器的 root task 被挪到主屏外的小虚拟屏，主屏一帧不动 =================

    static final Object vdCreateLock = new Object();
    static volatile Object vdObj = null;
    static volatile android.media.ImageReader vdReader = null;
    static volatile int vdDisplayId = -1;
    static volatile int vdInstTask = -1;
    static volatile Object atmProxyObj = null;
    static final Object vdFreezeLock = new Object();
    static volatile boolean vdCardPending = false;
    static volatile boolean vdFrozen = false;
    static volatile Intent pendingInterceptIntent = null;

    static Object getAtmProxy() throws Throwable {
        Object p = atmProxyObj;
        if (p != null) return p;
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "activity_task");
        if (b == null) throw new Exception("no activity_task");
        Class<?> stub = Class.forName("android.app.IActivityTaskManager$Stub");
        p = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
        atmProxyObj = p;
        return p;
    }

    static int ensureVd() {
        if (vdDisplayId > 0 && vdObj != null) return vdDisplayId;
        synchronized (vdCreateLock) {
            if (vdDisplayId > 0 && vdObj != null) return vdDisplayId;
            try {
                android.content.Context ctx = getShellCtx();
                Class<?> dmg = Class.forName("android.hardware.display.DisplayManagerGlobal");
                Object inst = dmg.getMethod("getInstance").invoke(null);
                int vw = 360, vh = 800, vden = 160;
                Class<?> bld = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
                Object b = bld.getConstructor(String.class, int.class, int.class, int.class)
                        .newInstance("actctl_hold", vw, vh, vden);
                int flags = android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                        | android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
                bld.getMethod("setFlags", int.class).invoke(b, flags);
                // 关键：必须给虚拟屏挂一个 Surface（这里用小 ImageReader），否则虚拟屏一直 state OFF、
                // 里面任务 isSleeping=true；挂上后虚拟屏 ON，InstallStaging 在里面是真正 resumed，能正常暂存 APK。
                android.media.ImageReader ir = android.media.ImageReader.newInstance(vw, vh,
                        android.graphics.PixelFormat.RGBA_8888, 2);
                bld.getMethod("setSurface", android.view.Surface.class).invoke(b, ir.getSurface());
                Object cfg = bld.getMethod("build").invoke(b);
                Method create = dmg.getMethod("createVirtualDisplay", android.content.Context.class,
                        android.media.projection.MediaProjection.class,
                        Class.forName("android.hardware.display.VirtualDisplayConfig"),
                        Class.forName("android.hardware.display.VirtualDisplay$Callback"),
                        java.util.concurrent.Executor.class);
                Object vd = create.invoke(inst, ctx, null, cfg, null, null);
                if (vd == null) throw new Exception("createVirtualDisplay null");
                int id = ((android.hardware.display.VirtualDisplay) vd).getDisplay().getDisplayId();
                vdReader = ir;
                vdObj = vd;
                vdDisplayId = id;
                log("vd created id=" + id + " name=actctl_hold " + vw + "x" + vh);
                return id;
            } catch (Throwable t) {
                log("vd create err " + t);
                vdDisplayId = -1;
                vdObj = null;
                vdReader = null;
                return -1;
            }
        }
    }

    static int taskIdOf(Object info) {
        try {
            return info.getClass().getField("taskId").getInt(info);
        } catch (Throwable t) {
            return -1;
        }
    }

    static String taskPkgOf(Object info) {
        try {
            Object c = getField(info, "topActivity");
            if (c == null) c = getField(info, "baseActivity");
            if (c == null) c = getField(info, "origActivity");
            if (c instanceof android.content.ComponentName) {
                String p = ((android.content.ComponentName) c).getPackageName();
                if (p != null) return p;
            }
        } catch (Throwable t) { }
        return null;
    }

    static java.util.List<?> rootTaskInfos() throws Throwable {
        Object atm = getAtmProxy();
        Method m = Class.forName("android.app.IActivityTaskManager").getMethod("getAllRootTaskInfos");
        return (java.util.List<?>) m.invoke(atm);
    }

    static boolean moveRootTaskToDisplay(int taskId, int displayId) {
        try {
            Object atm = getAtmProxy();
            Class.forName("android.app.IActivityTaskManager")
                    .getMethod("moveRootTaskToDisplay", int.class, int.class)
                    .invoke(atm, taskId, displayId);
            return true;
        } catch (Throwable t) {
            log("moveRootTaskToDisplay task=" + taskId + " disp=" + displayId + " err " + t);
            return false;
        }
    }

    static class VdCatch {
        java.util.HashSet<Integer> baseline = new java.util.HashSet<Integer>();
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        volatile int task = -1;
        volatile int displayId = -1;
        volatile long caughtAt = 0;
    }

    /** 放行后立刻在独立线程以 2ms 轮询 getAllRootTaskInfos，抓到新建的系统安装器 root task 立即挪到虚拟显示 */
    static VdCatch beginVdCatch(final long t0) {
        final VdCatch vc = new VdCatch();
        try {
            for (Object info : rootTaskInfos()) {
                if ("com.android.packageinstaller".equals(taskPkgOf(info))) {
                    int id = taskIdOf(info);
                    if (id > 0) vc.baseline.add(id);
                }
            }
        } catch (Throwable t) {
            log("vd baseline err " + t);
        }
        vc.baseline.add(vdInstTask);
        final int disp = ensureVd();
        Thread th = new Thread(new Runnable() {
            public void run() {
                try {
                    if (disp <= 0) {
                        log("vd catch skip: no vd");
                        return;
                    }
                    long deadline = t0 + 1200;
                    int polls = 0;
                    while (System.currentTimeMillis() < deadline) {
                        polls++;
                        java.util.List<?> list = rootTaskInfos();
                        for (Object info : list) {
                            if (info == null) continue;
                            int id = taskIdOf(info);
                            if (id <= 0 || vc.baseline.contains(id)) continue;
                            String pkg = taskPkgOf(info);
                            if ("com.android.packageinstaller".equals(pkg)) {
                                vc.displayId = disp;
                                vc.caughtAt = System.currentTimeMillis();
                                boolean ok = moveRootTaskToDisplay(id, disp);
                                vc.task = ok ? id : -1;
                                if (ok) vdInstTask = id;
                                log("vd catch task=" + id + " disp=" + disp + " ok=" + ok + " polls=" + polls
                                        + " (" + (vc.caughtAt - t0) + "ms)");
                                return;
                            }
                        }
                        try { Thread.sleep(2); } catch (Throwable t) { }
                    }
                    log("vd catch timeout polls=" + polls + " (" + (System.currentTimeMillis() - t0) + "ms)");
                } catch (Throwable t) {
                    log("vd catch err " + t);
                } finally {
                    vc.latch.countDown();
                }
            }
        });
        th.setDaemon(true);
        th.setPriority(Thread.MAX_PRIORITY);
        th.start();
        return vc;
    }

    /**
     * vivo 系统安装器的 PackageInterceptActivity 窗口带 PRIVATE_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS，
     * 它一旦在虚拟屏里建出窗口，WMS 的全局列表会连主屏上的 TYPE_APPLICATION_OVERLAY 灵动岛卡一起压隐藏。
     * 所以在它「刚开始启动、还没建窗口」时，立刻把安装器进程冻结（cmd activity freeze，uid2000 shell 可用），
     * 窗口就建不出来；等用户点「去安装」把任务挪回主屏后再解冻（再建窗口就是在用户点过之后了）。
     */
    static void triggerVdFreeze() {
        if (!vdCardPending || vdInstTask <= 0 || vdFrozen) return;
        Thread th = new Thread(new Runnable() {
            public void run() {
                synchronized (vdFreezeLock) {
                    if (!vdCardPending || vdInstTask <= 0 || vdFrozen) return;
                    long t0 = System.currentTimeMillis();
                    try {
                        File mark = new File(CTL_DIR, "vd_frozen");
                        writeAllText(mark, String.valueOf(vdInstTask));
                        try { android.system.Os.chmod(mark.getAbsolutePath(), 0666); } catch (Throwable t3) { }
                    } catch (Throwable t2) { }
                    String out = execCmd(2000, false, "/system/bin/cmd", "activity", "freeze", "com.android.packageinstaller");
                    vdFrozen = true;
                    log("vd freeze installer (" + (System.currentTimeMillis() - t0) + "ms) out=" + oneLine(out));
                }
            }
        });
        th.setDaemon(true);
        th.setPriority(Thread.MAX_PRIORITY);
        th.start();
    }

    static void restoreStaleVdFreeze() {
        try {
            File mark = new File(CTL_DIR, "vd_frozen");
            if (!mark.exists()) return;
            String out = execCmd(3000, false, "/system/bin/sh", "-c",
                    "/system/bin/cmd activity unfreeze com.android.packageinstaller; /system/bin/am force-stop com.android.packageinstaller");
            mark.delete();
            vdFrozen = false;
            vdCardPending = false;
            vdInstTask = -1;
            log("restored stale vd freeze: " + oneLine(out));
        } catch (Throwable t) {
            log("restoreStaleVdFreeze err " + t);
        }
    }

    /** 「去安装」：v12.21 —— 被拦下的 PackageInterceptActivity 未导出，uid2000 不能直接拉起；
     *  改为用显式 InstallStart + 暂存 file:// APK 重放给系统安装器（已实测进入 vivo 安全守护检测页）。
     *  若旧流程里系统安装器任务仍活在虚拟屏，则先挪回主屏并置前。 */
    static boolean vdRestoreInstaller(int taskId) {
        if (taskId <= 0) taskId = vdInstTask;
        Intent pend = pendingInterceptIntent;
        pendingInterceptIntent = null;
        boolean moved = false, front = false;
        synchronized (vdFreezeLock) {
            vdCardPending = false;
            if (taskId > 0) {
                try { moved = moveRootTaskToDisplay(taskId, 0); } catch (Throwable t) { log("vd moveRoot err " + t); }
                front = moveTaskToFront(taskId, "vd restore");
            }
            if (vdFrozen) {
                long t0 = System.currentTimeMillis();
                String out = execCmd(2000, false, "/system/bin/cmd", "activity", "unfreeze", "com.android.packageinstaller");
                vdFrozen = false;
                try { new File(CTL_DIR, "vd_frozen").delete(); } catch (Throwable t) { }
                log("vd unfreeze installer (" + (System.currentTimeMillis() - t0) + "ms) out=" + oneLine(out));
            }
        }
        vdInstTask = -1;
        boolean launched = false;
        if (pend != null) launched = replayInstall(pend);
        log("vd restore task=" + taskId + " hasPend=" + (pend != null) + " moved=" + moved + " front=" + front + " launched=" + launched);
        return moved || front || launched;
    }

    /** v12.21：把系统安装器暂存的 file:// APK 用显式 InstallStart 重新送进系统安装器流程。
     *  直接 startActivity 未导出的 PackageInterceptActivity 会被 SecurityException 拒绝；
     *  显式 InstallStart 是导出的，实测能进入 vivo「安全守护正在深度检测…」页并继续安装。 */
    static boolean replayInstall(Intent pend) {
        try {
            Uri d = pend.getData();
            if (d == null || !"file".equals(String.valueOf(d.getScheme()))) {
                log("replay skip: data=" + d);
                return false;
            }
            String path = d.getPath();
            if (path == null || !new File(path).exists()) {
                log("replay skip: staged file missing " + path);
                return false;
            }
            String type = pend.getType();
            if (type == null || type.length() == 0) type = "application/vnd.android.package-archive";
            replayApkPath = path;
            replayBypassUntil = System.currentTimeMillis() + 20000L;
            passFlowUntil = System.currentTimeMillis() + 600000L;
            vdCardPending = false;
            ArrayList<String> cmd = new ArrayList<String>();
            cmd.add("/system/bin/am");
            cmd.add("start");
            cmd.add("-n");
            cmd.add("com.android.packageinstaller/.InstallStart");
            cmd.add("-a");
            cmd.add(Intent.ACTION_VIEW);
            cmd.add("-d");
            cmd.add(d.toString());
            cmd.add("-t");
            cmd.add(type);
            cmd.add("-f");
            cmd.add("0x10000000");
            log("replay: " + cmd);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) log("replay am> " + line);
            int rc = p.waitFor();
            log("replay am rc=" + rc + " path=" + path);
            return rc == 0;
        } catch (Throwable t) {
            log("replay err " + t);
            return false;
        }
    }

    /** v12.22：控制器直接 startActivity 唤起顶部灵动岛提示卡（1×1 透明 InstallActivity）。
     *  不走广播，避免 App 后台被 vivo 冻结 / stopped 时广播排队导致弹窗延迟 5 秒甚至不弹。 */
    static boolean launchOfferUi(String label, String body, String auth, int instTask, int origTask,
                                 boolean vdMode, boolean hold) {
        try {
            Intent i = new Intent();
            i.setComponent(new android.content.ComponentName(APP_PKG, APP_ACT));
            i.setAction("com.actctl.installer.action.SHOW_OFFER_FLOAT");
            i.putExtra("l", label);
            i.putExtra("b", body);
            if (auth != null) i.putExtra("a", auth);
            if (instTask > 0) i.putExtra("inst", instTask);
            if (origTask > 0) i.putExtra("orig", origTask);
            if (vdMode) i.putExtra("vd", true);
            if (hold) i.putExtra("hold", true);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            Object atm = getAtmProxy();
            Method m = Class.forName("android.app.IActivityTaskManager").getMethod("startActivity",
                    Class.forName("android.app.IApplicationThread"), String.class, String.class, Intent.class,
                    String.class, IBinder.class, String.class, int.class, int.class,
                    Class.forName("android.app.ProfilerInfo"), Bundle.class);
            int res = (Integer) m.invoke(atm, null, "com.android.shell", null, i, i.getType(),
                    null, null, 0, 0, null, null);
            log("offer direct start res=" + res);
            return res >= 0;
        } catch (Throwable t) {
            log("offer direct start err " + t);
            return false;
        }
    }

    /** v12.31：控制器（uid 2000 / root）直接启动刚装好的应用 —— 避开 vivo 对普通 App 后台/跨应用跳转的
     *  「AppJumpPrompt」安全弹窗，按完侧窗「打开」直接进应用界面。 */
    static boolean launchApp(String pkg) {
        try {
            Intent li = getShellCtx().getPackageManager().getLaunchIntentForPackage(pkg);
            if (li == null) {
                log("launch app no intent pkg=" + pkg);
                return false;
            }
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            Object atm = getAtmProxy();
            Method m = Class.forName("android.app.IActivityTaskManager").getMethod("startActivity",
                    Class.forName("android.app.IApplicationThread"), String.class, String.class, Intent.class,
                    String.class, IBinder.class, String.class, int.class, int.class,
                    Class.forName("android.app.ProfilerInfo"), Bundle.class);
            int res = (Integer) m.invoke(atm, null, "com.android.shell", null, li, li.getType(),
                    null, null, 0, 0, null, null);
            log("launch app pkg=" + pkg + " res=" + res);
            return res >= 0;
        } catch (Throwable t) {
            log("launch app err pkg=" + pkg + " " + t);
            try {
                ProcessBuilder pb = new ProcessBuilder("/system/bin/am", "start", "-n",
                        pkg + "/" + (getShellCtx().getPackageManager().getLaunchIntentForPackage(pkg) == null ? "" :
                                getShellCtx().getPackageManager().getLaunchIntentForPackage(pkg).getComponent().getClassName()));
                pb.redirectErrorStream(true);
                Process p = pb.start();
                p.waitFor();
                log("launch app fallback am pkg=" + pkg);
                return true;
            } catch (Throwable t2) {
                log("launch app fallback err " + t2);
                return false;
            }
        }
    }

    /**
     * v12.15：放行给系统安装器后——
     * 1) 轮询 am stack list 找到系统安装器和原 App 任务（一般 60~150ms 内拿到）；
     * 2) 立刻把原 App 任务拉回前台，系统安装器继续在后台把安装页准备好但界面被盖住；
     * 3) 广播 + am 兜底拉起 InstallActivity 显示顶部灵动岛提示卡（真实悬浮窗，不是截图）；
     * 4) 点「去安装」由 App 侧 moveTaskToFront 把系统安装器任务调到前台（失败写 cmd 让控制器再试）。
     *
     * v12.18：优先走虚拟显示中转（vc.task > 0）：安装器 task 已被挪到屏外虚拟显示，主屏原 App 从未离开；
     * 只有虚拟显示创建/抓取失败才回退到上面的旧流程。
     */
    static void showOfferFlow(final Uri d, final VdCatch vc) {
        long t0 = System.currentTimeMillis();
        String label, auth = null, provPkg = null;
        try {
            label = rawAppLabelOf(d);
        } catch (Throwable t) {
            label = "该应用";
        }
        try {
            auth = d == null ? null : d.getAuthority();
        } catch (Throwable t) { }
        try {
            provPkg = providerPkgOf(d);
        } catch (Throwable t) { }
        final String body = "无法直接安装，需交给系统安装器";
        // 趁 InstallStaging 暂存 APK 的 200~400ms，提前把窗口/转场动画缩放压 0（不影响 Q 弹属性动画）
        final float[] animHold = holdTransitionsEarly();
        int instTask = -1, origTask = -1, ready = 0;
        boolean vdMode = false;
        if (vc != null) {
            try { vc.latch.await(900, TimeUnit.MILLISECONDS); } catch (Throwable t) { }
            if (vc.task > 0 && vc.displayId > 0) {
                instTask = vc.task;
                origTask = 0; // 原 App 一直在主屏最上面，不用也不应该再 moveTaskToFront（避免任何转场）
                ready = 1;
                vdMode = true;
                vdCardPending = true;
                log("offer vd ready inst=" + instTask + " disp=" + vc.displayId + " (" + (System.currentTimeMillis() - t0) + "ms)");
            } else {
                vdCardPending = false;
                log("offer vd miss, fallback legacy (" + (System.currentTimeMillis() - t0) + "ms)");
            }
        }
        if (!vdMode) {
            long deadline = System.currentTimeMillis() + 2600;
            while (System.currentTimeMillis() < deadline) {
                String list = execCmdFast(2000, "/system/bin/am", "stack", "list");
                int[] tasks = parseOfferTasks(list, provPkg);
                if (tasks[0] > 0) instTask = tasks[0];
                if (tasks[1] > 0) origTask = tasks[1];
                if (instTask > 0 && tasks[2] == 1) {
                    ready = 1;
                    break;
                }
                try { Thread.sleep(10); } catch (Throwable t) { }
            }
        }
        log("offer tasks inst=" + instTask + " orig=" + origTask + " ready=" + ready + " vd=" + vdMode
                + " provPkg=" + provPkg + " (" + (System.currentTimeMillis() - t0) + "ms)");
        // 原 App 任务由 OfferReceiver 用 REORDER_TASKS 权限 moveTaskToFront 拉回前台（此时动画缩放已被压 0，瞬时切回不滑屏）
        // v12.22：优先由控制器直接 startActivity 唤起 InstallActivity。
        // 之前只发广播，App 进程在后台被 vivo 冻结 / 处于 stopped 状态时广播会排队几秒甚至不送达，
        // 表现为「点安装 5 秒后才弹 / 根本不弹」。直接 startActivity 会唤醒进程并立即把弹窗拉起来。
        boolean sent = launchOfferUi(label, body, auth, instTask, origTask, vdMode, false);
        if (!sent) {
            try {
                android.content.Intent bi = new android.content.Intent("com.actctl.installer.action.SHOW_OFFER_FLOAT");
                bi.setPackage(APP_PKG);
                bi.putExtra("l", label);
                bi.putExtra("b", body);
                bi.putExtra("a", auth);
                bi.putExtra("inst", instTask);
                bi.putExtra("orig", origTask);
                if (vdMode) bi.putExtra("vd", true);
                bi.addFlags(android.content.Intent.FLAG_RECEIVER_FOREGROUND);
                getShellCtx().sendBroadcast(bi);
                sent = true;
                log("offer broadcast sent (fallback) (" + (System.currentTimeMillis() - t0) + "ms) l=" + label
                        + " inst=" + instTask + " orig=" + origTask + " vd=" + vdMode);
            } catch (Throwable t) {
                log("offer broadcast err " + t);
            }
        } else {
            log("offer direct start sent (" + (System.currentTimeMillis() - t0) + "ms) l=" + label
                    + " inst=" + instTask + " orig=" + origTask + " vd=" + vdMode);
        }
        // 广播/直接启动都失败（App 被冻结/杀进程等极端情况）才用 am start 兜底；已成功时千万别再 am 一次，
        // 否则 400ms 后 onNewIntent 会把提示卡原地重建一次 → 看起来像又弹了一遍
        if (!sent) {
            try {
                ArrayList<String> cmd = new ArrayList<String>();
            cmd.add("/system/bin/am");
            cmd.add("start");
            cmd.add("-n");
            cmd.add(APP_PKG + "/" + APP_ACT);
            cmd.add("-a");
            cmd.add("com.actctl.installer.action.SHOW_OFFER_FLOAT");
            cmd.add("-f");
            cmd.add("0x10000000");
            cmd.add("--es");
            cmd.add("l");
            cmd.add(label);
            cmd.add("--es");
            cmd.add("b");
            cmd.add(body);
            if (auth != null) {
                cmd.add("--es");
                cmd.add("a");
                cmd.add(auth);
            }
            if (instTask > 0) {
                cmd.add("--ei");
                cmd.add("inst");
                cmd.add(String.valueOf(instTask));
            }
            if (origTask > 0) {
                cmd.add("--ei");
                cmd.add("orig");
                cmd.add(String.valueOf(origTask));
            }
            if (vdMode) {
                cmd.add("--ez");
                cmd.add("vd");
                cmd.add("true");
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) {
                log("offer> " + line);
            }
            log("offer am rc=" + p.waitFor());
            } catch (Throwable t) {
                log("offer am err " + t);
            }
        }
        scheduleRestoreTransitions(animHold[0], animHold[1]);
    }

    /** 控制器持有的 IActivityManager 代理（start0 里赋值），force-stop 系统安装器用 */
    static Object amProxy;
    static volatile boolean shuttingDown = false;
    static volatile Method amSetCtl;
    static volatile Object amCtl;

    /** 彻底关闭：解除 ActivityController、恢复状态栏/动画/冻结，退出进程，安装全交回系统安装器 */
    static void shutdownCore() {
        if (shuttingDown) return;
        shuttingDown = true;
        log("shutdown cmd → begin");
        try { resolveHold(false); } catch (Throwable t) { }
        try {
            File barMark = new File(CTL_DIR, "bar_hidden");
            if (barMark.exists()) {
                Process bp = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                        "cmd statusbar send-disable-flag none; settings put global policy_control null"});
                bp.waitFor();
                barMark.delete();
            }
        } catch (Throwable t) { log("shutdown bar restore err " + t); }
        try { restoreStaleAnimHold(); } catch (Throwable t) { log("shutdown anim restore err " + t); }
        try { restoreStaleVdFreeze(); } catch (Throwable t) { log("shutdown vd restore err " + t); }
        try {
            Object vd = vdObj;
            if (vd instanceof android.hardware.display.VirtualDisplay) ((android.hardware.display.VirtualDisplay) vd).release();
        } catch (Throwable t) { }
        try { if (vdReader != null) vdReader.close(); } catch (Throwable t) { }
        vdObj = null;
        vdReader = null;
        vdDisplayId = -1;
        try {
            Method set = amSetCtl;
            Object am = amProxy;
            Object ctl = amCtl;
            if (set != null && am != null && ctl != null) {
                set.invoke(am, null, Boolean.FALSE);
                log("ActivityController cleared");
            }
        } catch (Throwable t) { log("clear ActivityController err " + t); }
        try { new File(CTL_DIR, "ctl_ver").delete(); } catch (Throwable t) { }
        try {
            File dir = new File(CTL_DIR);
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    String n = f.getName();
                    if (n.endsWith(".cmd")) f.delete();
                }
            }
        } catch (Throwable t) { }
        log("shutdown done → exit");
        try { Thread.sleep(120); } catch (Throwable t) { }
        try { android.os.Process.killProcess(android.os.Process.myPid()); } catch (Throwable t) { }
        Runtime.getRuntime().halt(0);
    }

    /** 「取消」：把被放行的系统安装器 force-stop 掉，回到原来的 App（结果写 <token>.res 让 App 知道可以收卡片了） */
    static void closeInstaller(String token) {
        passFlowUntil = 0;
        replayApkPath = null;
        replayBypassUntil = 0;
        vdCardPending = false;
        pendingInterceptIntent = null;
        boolean ok = false;
        String out = "";
        synchronized (vdFreezeLock) {
            try {
                Object am = amProxy;
                if (am != null) {
                    Method m = am.getClass().getMethod("forceStopPackage", String.class, int.class);
                    m.invoke(am, "com.android.packageinstaller", 0);
                    ok = true;
                    out = "reflection ok";
                }
            } catch (Throwable t) {
                out = "refl err " + t;
            }
            if (!ok) {
                out = execCmd(8000, false, "/system/bin/am", "force-stop", "com.android.packageinstaller");
            }
            if (vdFrozen) {
                String uout = execCmd(2000, false, "/system/bin/cmd", "activity", "unfreeze", "com.android.packageinstaller");
                vdFrozen = false;
                log("vd cleanup unfreeze out=" + oneLine(uout));
            }
            try { new File(CTL_DIR, "vd_frozen").delete(); } catch (Throwable t3) { }
        }
        vdInstTask = -1; // v12.18：虚拟显示里的安装器任务已被 force-stop 清掉
        log("closeinstaller ok=" + ok + " " + oneLine(out));
        try {
            File rf = new File(CTL_DIR, token + ".res");
            writeAllText(rf, "ok=1\nout=" + oneLine(out));
            try { android.system.Os.chmod(rf.getAbsolutePath(), 0666); } catch (Throwable t3) { }
        } catch (Throwable t2) {
        }
    }

    static String topResumedLine() {
        try {
            String dump = execCmdFast(1200, "/system/bin/dumpsys", "activity", "activities");
            if (dump == null) return null;
            int p = dump.indexOf("topResumedActivity=");
            if (p < 0) return null;
            int e = dump.indexOf('\n', p);
            return e > p ? dump.substring(p, e) : dump.substring(p);
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean isInstallerTopLine(String line) {
        if (line == null) return false;
        if (line.contains(".InstallStart")) return false;
        return line.contains("packageinstaller");
    }

    static String newOfferToken() {
        return Long.toString(System.currentTimeMillis(), 36)
                + Integer.toString(new java.util.Random().nextInt(0xffff), 36);
    }

    /** v13.80：无法接管的安装直接放行后，等系统安装器成为顶层界面，再用真实 Activity 窗口盖一张
     *  旧版同款小提示卡（贴顶、无确认按钮、2 秒自动缩回）。
     *  用 Activity 而不是悬浮窗：系统安装器窗口带 HIDE_NON_SYSTEM_OVERLAY_WINDOWS，悬浮窗会被压住，
     *  但 Activity 不会被压住；提示卡自动消失后直接露出系统安装器。 */
    static void promptPassThrough(final Intent orig) {
        String label;
        String auth = null;
        try {
            label = rawAppLabelOf(orig == null ? null : orig.getData());
        } catch (Throwable t) {
            label = "该应用";
        }
        if (label == null || label.trim().length() == 0) label = "该应用";
        try {
            auth = (orig == null || orig.getData() == null) ? null : orig.getData().getAuthority();
        } catch (Throwable t) { }
        boolean top = false;
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && !shuttingDown) {
            String line = topResumedLine();
            if (line != null && isInstallerTopLine(line)) {
                top = true;
                log("prompt-pass: installer on top (" + line.trim() + ")");
                break;
            }
            try { Thread.sleep(40); } catch (Throwable t) { break; }
        }
        if (shuttingDown) return;
        if (top) {
            // 给系统安装器一点时间把确认页/检测页画出来，避免我们 Activity 先上、安装器后上把它盖住
            try { Thread.sleep(80); } catch (Throwable t) { }
        }
        cleanupOldOfferState();
        final String tok = newOfferToken();
        boolean ok = startOfferPromptViaAm(label, auth, tok);
        log("prompt-pass: offer activity am ok=" + ok + " top=" + top + " l=" + label + " tok=" + tok);
        // v13.82：只弹一次。旧版 keepOfferPromptOnTop 会在系统安装器切到 PackageInterceptActivity 时
        // 再次 am start OfferPromptActivity（时间点正好撞上 2 秒自动收起），产生第二次弹窗。
        if (!ok) {
            // 兜底前先确认 OfferPromptActivity 是否其实已经拉起（am 输出解析失败时避免双弹：
            // OfferPromptActivity + NoticeActivity 同时出现）
            boolean alive = false;
            for (int i = 0; i < 6; i++) {
                if (new File(CTL_DIR, "offer_" + tok + ".active").exists()
                        || new File(CTL_DIR, "offer_" + tok + ".done").exists()) {
                    alive = true;
                    break;
                }
                String cur = topResumedLine();
                if (cur != null && cur.contains("OfferPromptActivity")) {
                    alive = true;
                    break;
                }
                try { Thread.sleep(40); } catch (Throwable t) { break; }
            }
            if (alive) {
                log("prompt-pass: am parse failed but prompt active, skip fallback tok=" + tok);
            } else {
                // 兜底：启动确实失败时才走旧提示卡，且只走这一条路
                runAmNoticeText("无法接管安装", "无法直接读取，已交给系统安装器。");
            }
        }
    }

    /** 清理旧的提示卡状态文件（v13.82：提示卡只弹一次，不再由后台线程回收状态） */
    static void cleanupOldOfferState() {
        try {
            File dir = new File(CTL_DIR);
            File[] fs = dir.listFiles();
            if (fs == null) return;
            long cutoff = System.currentTimeMillis() - 60000L;
            for (File f : fs) {
                String n = f.getName();
                if (n.startsWith("offer_") && (n.endsWith(".active") || n.endsWith(".done"))
                        && f.lastModified() < cutoff) {
                    f.delete();
                }
            }
        } catch (Throwable t) { }
    }

    static boolean startOfferPromptViaAm(String label, String auth, String tok) {
        try {
            ArrayList<String> cmd = new ArrayList<String>();
            cmd.add("/system/bin/am");
            cmd.add("start");
            cmd.add("--user");
            cmd.add("0");
            cmd.add("-n");
            cmd.add(APP_PKG + "/.OfferPromptActivity");
            cmd.add("-f");
            cmd.add("0x10000000");
            cmd.add("--es");
            cmd.add("l");
            cmd.add(label == null ? "该应用" : label);
            if (auth != null && auth.length() > 0) {
                cmd.add("--es");
                cmd.add("a");
                cmd.add(auth);
            }
            if (tok != null && tok.length() > 0) {
                cmd.add("--es");
                cmd.add("tok");
                cmd.add(tok);
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            boolean started = false;
            boolean error = false;
            while ((line = br.readLine()) != null) {
                log("prompt-pass> " + line);
                if (line.contains("Starting: Intent") || line.contains("Warning: Activity not started")) started = true;
                if (line.startsWith("Error:") || line.contains("Exception")) error = true;
            }
            int rc = p.waitFor();
            log("prompt-pass am rc=" + rc + " started=" + started + " err=" + error);
            return rc == 0 && started && !error;
        } catch (Throwable t) {
            log("prompt-pass am err " + t);
            return false;
        }
    }

    /** v13.50：放行给系统安装器后，确认 3 秒内安装器界面是否到了前台；没起来才弹「无法接管安装」提示 */
    static void watchPassThrough() {
        Thread th = new Thread(new Runnable() {
            public void run() {
                long deadline = System.currentTimeMillis() + 3000;
                while (System.currentTimeMillis() < deadline) {
                    try {
                        String top = execCmdFast(1500, "/system/bin/dumpsys", "activity", "activities");
                        if (top != null) {
                            int p = top.indexOf("topResumedActivity=");
                            if (p >= 0) {
                                int e = top.indexOf('\n', p);
                                String line = e > p ? top.substring(p, e) : top.substring(p);
                                if (line.contains("com.android.packageinstaller")) {
                                    log("pass-through OK installer on top (" + line.trim() + ")");
                                    return;
                                }
                            }
                        }
                    } catch (Throwable t) { }
                    try { Thread.sleep(150); } catch (Throwable t) { break; }
                }
                log("pass-through FAIL installer not on top → notice");
                runAmNoticeText("无法接管安装", "该安装包已交给系统安装器处理；若没有弹出安装界面，请回到原应用重新发起安装。");
            }
        });
        th.setDaemon(true);
        th.start();
    }

    /** 接管失败时把「无法接管安装」提示卡交给 App 的 InstallActivity（复用灵动岛提示卡 UI） */
    static void runAmNotice(Uri d) {
        String app = appLabelOf(d);
        runAmNoticeText("无法接管安装", app + " 的安装包无法读取，已尝试交给系统安装器；若没有弹出安装界面，请回到原应用重新发起安装。");
    }

    static String shellQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    static volatile int noticeBarSeq = 0;

    static void runAmNoticeText(String title, String body) {
        try {
            final int myBarSeq = ++noticeBarSeq;
            try {
                File mark = new File(CTL_DIR, "bar_hidden");
                if (mark.getParentFile() != null) mark.getParentFile().mkdirs();
                if (!mark.exists()) mark.createNewFile();
                try { android.system.Os.chmod(mark.getAbsolutePath(), 0666); } catch (Throwable t) { }
                Process hp = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                        "cmd statusbar send-disable-flag clock system-icons notification-icons"});
                hp.waitFor();
            } catch (Throwable t) { log("notice hide bar err " + t); }
            // v13.58：不依赖 root！控制器本身以 shell(uid2000) 身份运行，直接 `am start` 透明 NoticeActivity 即可唤醒被 vivo 冻结的 App。
            // （vivo 退后台约 5 秒强行 PACKAGE_FREEZE，广播会被系统 Skipped；am start 不受影响）
            log("notice: " + title + " | " + body + " (uid2000 am start)");
            boolean started = false;
            try {
                ArrayList<String> c1 = new ArrayList<String>();
                c1.add("/system/bin/am");
                c1.add("start");
                c1.add("--user");
                c1.add("0");
                c1.add("-n");
                c1.add(APP_PKG + "/.NoticeActivity");
                c1.add("--es");
                c1.add("t");
                c1.add(title);
                c1.add("--es");
                c1.add("b");
                c1.add(body);
                ProcessBuilder pb = new ProcessBuilder(c1);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line;
                while ((line = br.readLine()) != null) {
                    log("notice> " + line);
                    if (line.contains("Starting: Intent") || line.contains("Warning: Activity not started")) started = true;
                }
                log("notice rc=" + p.waitFor() + " started=" + started);
            } catch (Throwable t) {
                log("notice am start err " + t);
            }
            if (!started) {
                // 兜底：广播（App 未被冻结时仍可用）
                ArrayList<String> cmd2 = new ArrayList<String>();
                cmd2.add("/system/bin/am");
                cmd2.add("broadcast");
                cmd2.add("-n");
                cmd2.add(APP_PKG + "/com.actctl.installer.OfferReceiver");
                cmd2.add("-a");
                cmd2.add("com.actctl.installer.action.TAKEOVER_FAILED_OVERLAY");
                cmd2.add("--es");
                cmd2.add("t");
                cmd2.add(title);
                cmd2.add("--es");
                cmd2.add("b");
                cmd2.add(body);
                try {
                    ProcessBuilder pb = new ProcessBuilder(cmd2);
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                    String line;
                    while ((line = br.readLine()) != null) log("notice-bc> " + line);
                    log("notice-bc rc=" + p.waitFor());
                } catch (Throwable t) { log("notice-bc err " + t); }
            }
            // 2 秒自动收起；这里 2.5 秒后恢复状态栏
            Thread rt = new Thread(new Runnable() {
                public void run() {
                    try { Thread.sleep(2500L); } catch (Throwable t) { }
                    if (myBarSeq != noticeBarSeq) return;
                    try {
                        Process rp = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                                "cmd statusbar send-disable-flag none"});
                        rp.waitFor();
                    } catch (Throwable t) { }
                    try { new File(CTL_DIR, "bar_hidden").delete(); } catch (Throwable t) { }
                }
            });
            rt.setDaemon(true);
            rt.start();
        } catch (Throwable t) {
            log("runAmNotice err " + t);
        }
    }

    static void doRedirect(Intent it) {
        try {
            Uri d = it.getData();
            String type = it.getType();
            if (d == null) {
                log("redirect: no data, skip");
                return;
            }
            int f = it.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            File ctl = new File(CTL_DIR);
            File in = new File(IN_DIR);
            if (!in.exists()) in.mkdirs();
            cleanDir(in, 86400000L);
            String token = mkToken();
            String scheme = d.getScheme() == null ? "" : d.getScheme();
            if ("content".equals(scheme)) {
                File dst = new File(in, token + ".apk");
                String p = guessPath(d);
                log("guessPath(" + d + ") -> " + p);
                if (isAutoWatchSourcePath(p) && !claimAdPath(p)) {
                    log("dedup: autodata watcher already handling " + p + ", skip duplicate intent");
                    return;
                }
                boolean staged = false;
                long t0 = System.currentTimeMillis();
                if (p != null) {
                    staged = copyFileTo(p, dst);
                    log("stage L1 copy -> " + staged + " (" + dst.length() + "B, " + (System.currentTimeMillis() - t0) + "ms)");
                }
                if (!staged) {
                    staged = contentReadTo(d, dst);
                    log("stage content-read -> " + staged + " (" + dst.length() + "B, " + (System.currentTimeMillis() - t0) + "ms)");
                }
                if (staged) {
                    File out = dst;
                    if (PackageBundles.isBundleFile(dst)) {
                        File bdst = new File(in, token + PackageBundles.BUNDLE_EXT);
                        if (dst.renameTo(bdst)) out = bdst;
                    }
                    openPerms(out);
                    runAm(Uri.fromFile(out).toString(), type, f, token, d.toString(), p);
                } else {
                    log("stage failed, forward raw content uri (app may still try grant)");
                    String out = runAm(d.toString(), type, f | Intent.FLAG_GRANT_READ_URI_PERMISSION, token);
                    if (out != null && (out.contains("Exception") || out.contains("Error") || out.contains("Permission Denial"))) {
                        // 系统把该 content:// 只授权给了系统安装器；我们（uid 2000）既读不到也无法转授权
                        // → 两头落空。不能静默：弹提示卡告诉用户为什么没弹安装界面。
                        log("raw forward failed -> notify takeover failed");
                        runAmNotice(d);
                    }
                }
            } else if ("file".equals(scheme)) {
                File src = new File(d.getPath() == null ? "" : d.getPath());
                if (isAutoWatchSourcePath(src.getAbsolutePath()) && !claimAdPath(src.getAbsolutePath())) {
                    log("dedup: autodata watcher already handling " + src.getAbsolutePath() + ", skip duplicate intent");
                    return;
                }
                File dst = new File(in, token + ".apk");
                String uriStr;
                String srcPath = null;
                if (src.isFile() && src.canRead() && copyFileTo(src.getAbsolutePath(), dst)) {
                    srcPath = src.getAbsolutePath();
                    File out = dst;
                    if (PackageBundles.isBundleFile(dst)) {
                        File bdst = new File(in, token + PackageBundles.BUNDLE_EXT);
                        if (dst.renameTo(bdst)) out = bdst;
                    }
                    openPerms(out);
                    uriStr = Uri.fromFile(out).toString();
                    log("stage file copy -> " + out.length() + "B" + (out != dst ? " (bundle)" : ""));
                } else {
                    uriStr = d.toString();
                }
                runAm(uriStr, type, f, token, d.toString(), srcPath);
            } else {
                runAm(d.toString(), type, f, token);
            }
        } catch (Throwable t) {
            log("redirect err " + t);
        }
    }

    // ---------------- 安装指令队列：APK 写 <token>.cmd，守护进程执行 pm install 后写 <token>.res ----------------

    static void pollCmds() {
        File dir = new File(CTL_DIR);
        String[] names = dir.list();
        if (names == null) return;
        for (String n : names) {
            if (!n.endsWith(".cmd")) continue;
            File cf = new File(dir, n);
            String token = n.substring(0, n.length() - 4);
            String body = readAllText(cf);
            cf.delete();
            String cmd = null;
            String path = null;
            String taskStr = null;
            String holdStr = null;
            String vdStr = null;
            String pkg = null;
            for (String line : body.split("\n")) {
                int i = line.indexOf('=');
                if (i <= 0) continue;
                String k = line.substring(0, i).trim();
                String v = line.substring(i + 1).trim();
                if (k.equals("cmd")) cmd = v;
                else if (k.equals("path")) path = v;
                else if (k.equals("task")) taskStr = v;
                else if (k.equals("hold")) holdStr = v;
                else if (k.equals("vd")) vdStr = v;
                else if (k.equals("pkg")) pkg = v;
            }
            log("cmd recv token=" + token + " cmd=" + cmd + " path=" + path + " pkg=" + pkg + " hold=" + holdStr + " vd=" + vdStr);
            if ("shutdown".equals(cmd)) {
                shutdownCore();
                return;
            } else if ("install".equals(cmd) && path != null) {
                submitInstall(token, path);
            } else if ("launch".equals(cmd) && pkg != null) {
                launchApp(pkg);
            } else if ("closeinstaller".equals(cmd)) {
                if ("1".equals(holdStr)) {
                    // v12.16：挂起卡点「取消」→ 让 decide() 返回 false，原始启动被拒绝，系统安装器从未启动过
                    log("hold cancel cmd → resolveHold(false)");
                    resolveHold(false);
                } else {
                    // v12.13：提示卡点「取消」→ 关掉被放行的系统安装器
                    closeInstaller(token);
                }
            } else if ("showinstaller".equals(cmd)) {
                if ("1".equals(holdStr)) {
                    // v12.16：挂起卡点「去安装」→ 让 decide() 返回 true，此刻才真正放行原始 intent 给系统安装器
                    log("hold go cmd → resolveHold(true)");
                    resolveHold(true);
                } else {
                    // v12.15：App 侧 moveTaskToFront 失败时兜底，由控制器把系统安装器任务调到前台
                    int tid = -1;
                    try { if (taskStr != null) tid = Integer.parseInt(taskStr); } catch (Throwable t) { }
                    if ("1".equals(vdStr)) {
                        // v12.18：安装器任务在虚拟显示里，必须先 moveRootTaskToDisplay 回主屏再置前
                        boolean ok = vdRestoreInstaller(tid);
                        log("showinstaller(VD) task=" + tid + " ok=" + ok);
                    } else {
                        boolean ok = moveTaskToFront(tid, "cmd");
                        log("showinstaller task=" + tid + " ok=" + ok);
                    }
                }
            }
        }
    }

    static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() > 300 ? t.substring(0, 300) : t;
    }

    static int parseSid(String s) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[(\\d+)\\]").matcher(s);
            if (m.find()) return Integer.parseInt(m.group(1));
        } catch (Throwable t) {
        }
        return -1;
    }

    /**
     * v12.17：vivo 的 DefaultTransitionHandler 无视 ActivityOptions 自定义动画，任务切回原 App 会播 ~660~860ms 滑入。
     * vivo 的 SettingsProvider 又对 uid2000 shell 静默拦截 settings put（logcat: block put global:window_animation_scale），
     * 但 shell 自带 android.permission.SET_ANIMATION_SCALE，可直接走 IWindowManager.setAnimationScales(float[])
     * 把 window / transition 动画缩放临时压 0（第三个 animator_duration_scale 原值原样传回，Q 弹属性动画不受影响），
     * 切回原 App 与提示卡入场都不再滑屏；0.75s 后按原值还原，原值写 anim_hold 标记供控制器异常重启时恢复。
     */
    static Object getWinMgrProxy() throws Throwable {
        Class<?> smc = Class.forName("android.os.ServiceManager");
        IBinder b = (IBinder) smc.getMethod("getService", String.class).invoke(null, "window");
        if (b == null) throw new Exception("no window service");
        Class<?> stub = Class.forName("android.view.IWindowManager$Stub");
        return stub.getMethod("asInterface", IBinder.class).invoke(null, b);
    }

    static float[] getAnimScalesRaw() throws Throwable {
        Object wm = getWinMgrProxy();
        Object r = Class.forName("android.view.IWindowManager").getMethod("getAnimationScales").invoke(wm);
        return (float[]) r;
    }

    static void setAnimScalesRaw(float w, float t, float anim) throws Throwable {
        Object wm = getWinMgrProxy();
        Class.forName("android.view.IWindowManager").getMethod("setAnimationScales", float[].class)
                .invoke(wm, (Object) new float[]{w, t, anim});
    }

    static float[] holdTransitionsEarly() {
        try {
            float[] cur = getAnimScalesRaw();
            float w = cur.length > 0 ? cur[0] : 1f;
            float t = cur.length > 1 ? cur[1] : 1f;
            float anim = cur.length > 2 ? cur[2] : 1f;
            if (w == 0.0f && t == 0.0f) return new float[]{0f, 0f};
            try {
                File mark = new File(CTL_DIR, "anim_hold");
                writeAllText(mark, w + "\n" + t + "\n");
                try { android.system.Os.chmod(mark.getAbsolutePath(), 0666); } catch (Throwable t3) { }
            } catch (Throwable t2) { }
            setAnimScalesRaw(0f, 0f, anim);
            log("anim hold(IWindowManager) w=" + w + " t=" + t + " anim=" + anim);
            return new float[]{w, t};
        } catch (Throwable e) {
            log("anim hold err " + e);
            try { new File(CTL_DIR, "anim_hold").delete(); } catch (Throwable t3) { }
            return new float[]{0f, 0f};
        }
    }

    static void restoreSystemTransitions(float w, float t) {
        try {
            float anim = 1f;
            try {
                float[] cur = getAnimScalesRaw();
                if (cur != null && cur.length > 2) anim = cur[2];
            } catch (Throwable t2) { }
            setAnimScalesRaw(w, t, anim);
            try { new File(CTL_DIR, "anim_hold").delete(); } catch (Throwable t3) { }
            log("anim restore(IWindowManager) w=" + w + " t=" + t + " anim=" + anim);
        } catch (Throwable e) {
            log("anim restore err " + e);
        }
    }

    static void scheduleRestoreTransitions(final float w, final float t) {
        if (w == 0.0f && t == 0.0f) return;
        Thread rr = new Thread(new Runnable() {
            public void run() {
                try { Thread.sleep(750); } catch (Throwable t2) { }
                restoreSystemTransitions(w, t);
            }
        });
        rr.setDaemon(true);
        rr.start();
    }

    /** 控制器启动时检查上次异常退出残留的动画缩放标记并还原 */
    static void restoreStaleAnimHold() {
        try {
            File mark = new File(CTL_DIR, "anim_hold");
            if (!mark.exists()) return;
            String s = readAllText(mark);
            String[] ls = s == null ? new String[0] : s.trim().split("\\s+");
            float w = ls.length > 0 ? Float.parseFloat(ls[0]) : 1f;
            float t = ls.length > 1 ? Float.parseFloat(ls[1]) : 1f;
            restoreSystemTransitions(w, t);
            log("restored system animation scales from stale anim_hold marker");
        } catch (Throwable t) {
            log("restore stale anim err " + t);
        }
    }

    /** 轻量版 execCmd：给 offer 轮询 am stack list 用（exitValue 5ms 轮询 + 读线程最多等 150ms，比 execCmd 快 ~300ms） */
    static String execCmdFast(long timeoutMs, String... args) {
        final StringBuilder out = new StringBuilder();
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(args);
            pb.redirectErrorStream(true);
            p = pb.start();
            final InputStream in = p.getInputStream();
            Thread rd = new Thread(new Runnable() {
                public void run() {
                    try {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            synchronized (out) {
                                out.append(new String(buf, 0, n, "UTF-8"));
                            }
                        }
                    } catch (Throwable t) {
                    }
                }
            });
            rd.setDaemon(true);
            rd.start();
            long deadline = System.currentTimeMillis() + timeoutMs;
            boolean exited = false;
            while (System.currentTimeMillis() < deadline) {
                try {
                    p.exitValue();
                    exited = true;
                    break;
                } catch (Throwable t) {
                }
                try { Thread.sleep(5); } catch (Throwable t) { break; }
            }
            if (!exited) {
                try { p.destroy(); } catch (Throwable t) { }
            }
            try { rd.join(150); } catch (Throwable t) { }
        } catch (Throwable t) {
            synchronized (out) {
                out.append("EXC ").append(t);
            }
        }
        synchronized (out) {
            return out.toString();
        }
    }

    /** 跑一条命令并收集合并输出；breakOnResult=true 时一看到 Success/Failure/Exception 就提前收工（vivo 上 commit 后进程可能不退） */
    static String execCmd(long timeoutMs, boolean breakOnResult, String... args) {
        final StringBuilder out = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(args);
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            Thread rd = new Thread(new Runnable() {
                public void run() {
                    try {
                        BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                        String l;
                        while ((l = br.readLine()) != null) {
                            synchronized (out) {
                                out.append(l).append('\n');
                            }
                        }
                    } catch (Throwable t) {
                    }
                }
            });
            rd.setDaemon(true);
            rd.start();
            long t0 = System.currentTimeMillis();
            boolean exited = false;
            while (System.currentTimeMillis() - t0 < timeoutMs) {
                try {
                    p.exitValue();
                    exited = true;
                    break;
                } catch (Throwable t) {
                }
                if (breakOnResult) {
                    String cur;
                    synchronized (out) {
                        cur = out.toString();
                    }
                    if (cur.contains("Success") || cur.contains("Failure") || cur.contains("Exception")) {
                        long wend = System.currentTimeMillis() + 800;
                        while (System.currentTimeMillis() < wend) {
                            try {
                                p.exitValue();
                                exited = true;
                                break;
                            } catch (Throwable t) {
                            }
                            Thread.sleep(100);
                        }
                        break;
                    }
                }
                try {
                    Thread.sleep(150);
                } catch (Throwable ie) {
                    break;
                }
            }
            if (!exited) {
                try { p.destroy(); } catch (Throwable t) {
                }
            }
            Thread.sleep(120);
        } catch (Throwable t) {
            synchronized (out) {
                out.append("EXC ").append(t);
            }
        }
        synchronized (out) {
            return out.toString();
        }
    }

    // ---------------- 静默安装：uid2000 直接建 PackageInstaller 会话 + vivo 私有 installFlags 位 ----------------
    // 依据 SILENT_INSTALL.md：installFlags = 0x40000000 | 8192 → vivo 的 isNeedVerifyAdbInstall() 判为“自己人”→
    // 不走 CONFIRM_INSTALL 弹窗/abandon，直接静默安装（Android 13/16/17 通吃）。

    static android.content.Context silentCtx;

    static synchronized android.content.Context getShellCtx() throws Throwable {
        if (silentCtx != null) return silentCtx;
        try {
            if (android.os.Looper.getMainLooper() == null) android.os.Looper.prepareMainLooper();
        } catch (Throwable t) {
        }
        Class<?> atCls = Class.forName("android.app.ActivityThread");
        Object at = null;
        try {
            java.lang.reflect.Constructor<?> c = atCls.getDeclaredConstructor();
            c.setAccessible(true);
            at = c.newInstance();
        } catch (Throwable t) {
            at = atCls.getMethod("systemMain").invoke(null);
        }
        android.content.Context sys = (android.content.Context) atCls.getMethod("getSystemContext").invoke(at);
        silentCtx = sys.createPackageContext("com.android.shell", android.content.Context.CONTEXT_IGNORE_SECURITY);
        // v13.54：createPackageContext 出来的 ContextImpl 的 mOpPackageName 还是 "android"，
        // 直接拿来 new View / 查 Settings 会被 AMS 拒绝（calling package android != uid 2000），这里改回 com.android.shell
        try {
            String[] names = {"mOpPackageName", "mBasePackageName", "mPackageName"};
            Class<?> cc = silentCtx.getClass();
            while (cc != null) {
                for (String fn : names) {
                    try {
                        java.lang.reflect.Field f = cc.getDeclaredField(fn);
                        f.setAccessible(true);
                        Object before = f.get(silentCtx);
                        if (f.getType() == String.class) f.set(silentCtx, "com.android.shell");
                        log("shellCtx " + cc.getSimpleName() + "." + fn + " type=" + f.getType().getName()
                                + " before=" + before + " after=" + f.get(silentCtx));
                    } catch (Throwable t) { }
                }
                cc = cc.getSuperclass();
            }
        } catch (Throwable t) { log("shellCtx reflect err " + t); }
        try { log("shellCtx op=" + silentCtx.getOpPackageName() + " pkg=" + silentCtx.getPackageName()); } catch (Throwable t) { }
        // v13.54：ContextImpl.getOpPackageName 仍是 android（设置反射不生效），new View 时 vivo 内部会查 Settings.Global，
        // 被 AMS 以 calling package android != uid 2000 拒绝；这里套一层 ContextWrapper，并给 ContentResolver 绑定
        // 这个 wrapper，让 ContentResolver 取 provider 时用 com.android.shell 作为 calling package。
        final android.content.Context base = silentCtx;
        android.content.Context wrapped = new android.content.ContextWrapper(base) {
            private android.content.ContentResolver cr;
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public android.content.Context getApplicationContext() { return this; }
            @Override public android.content.ContentResolver getContentResolver() {
                if (cr == null) {
                    try {
                        java.lang.reflect.Constructor<android.content.ContentResolver> ctor =
                                android.content.ContentResolver.class.getDeclaredConstructor(android.content.Context.class);
                        ctor.setAccessible(true);
                        cr = ctor.newInstance(this);
                    } catch (Throwable t) {
                        cr = super.getContentResolver();
                    }
                }
                return cr;
            }
        };
        silentCtx = wrapped;
        return silentCtx;
    }

    static void runPmInstall(String token, String path) {
        String outText = "";
        boolean ok = false;
        int sid = -1;
        File bundleFile = null;
        try {
            android.content.Context ctx = getShellCtx();
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            android.content.pm.PackageInfo npi = pm.getPackageArchiveInfo(path, 0);
            if (npi == null) {
                throw new Exception("getPackageArchiveInfo null: " + path);
            }
            final String pkg = npi.packageName;
            File baseFile = new File(path);
            bundleFile = new File(IN_DIR, token + PackageBundles.BUNDLE_EXT);
            java.util.List<PackageBundles.Entry> parts = null;
            if (bundleFile.isFile()) {
                try {
                    parts = PackageBundles.selectApks(bundleFile);
                } catch (Throwable te) {
                    throw new Exception("分包解析失败：" + oneLine(String.valueOf(te.getMessage() == null ? te.toString() : te.getMessage())));
                }
                if (parts == null || parts.isEmpty()) throw new Exception("分包合集里没有可安装的 APK");
                log("bundle install format parts=" + parts.size() + " file=" + bundleFile.getName());
            }
            long len = baseFile.length();
            if (parts != null) {
                for (int i = 1; i < parts.size(); i++) {
                    PackageBundles.Entry pe = parts.get(i);
                    if (pe != null && pe.size > 0) len += pe.size;
                }
            }
            android.content.pm.PackageInstaller pi = pm.getPackageInstaller();
            long before = -1;
            try {
                before = pm.getPackageInfo(pkg, 0).lastUpdateTime;
            } catch (Throwable t) {
            }
            android.content.pm.PackageInstaller.SessionParams params =
                    new android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(pkg);
            params.setSize(len);
            Field f = android.content.pm.PackageInstaller.SessionParams.class.getDeclaredField("installFlags");
            f.setAccessible(true);
            int cur = f.getInt(params);
            int sdk = android.os.Build.VERSION.SDK_INT;
            // —— vvb2060 PackageInstaller 2.1 的通用位（不含任何 vivo 私有位）——
            // ALLOW_TEST(0x4) | REPLACE_EXISTING(0x2) | REQUEST_DOWNGRADE(0x80) | FULL_APP(0x4000)
            // 注意：INSTALL_ALLOW_DOWNGRADE 是 0x100000，不是 0x100（0x100 是 GRANT_RUNTIME_PERMISSIONS）
            int flags = cur | 0x4 | 0x2 | 0x80 | 0x4000;
            if (sdk >= 34) flags |= 0x01000000 | 0x02000000; // BYPASS_LOW_TARGET_SDK_BLOCK | REQUEST_UPDATE_OWNERSHIP
            // —— 叠加 INSTALLER_DESIGN.md 的 vivo 版本特征位（按 SDK 分流，不再一把梭全带）——
            int vivoBit = (sdk >= 36) ? 0x2000 : (sdk >= 33 ? 0x40000000 : 0);
            // 调试开关：/data/local/tmp/actctl_novivo 存在时假装“未知新版本 vivo”——不带私有位，
            // 走 vivo 闸门 PENDING_USER_ACTION → setPermissionsResult(true) 的通用兜底路。
            if (new File("/data/local/tmp/actctl_novivo").exists()) vivoBit = 0;
            flags |= vivoBit;
            f.setInt(params, flags);
            // vvb2060 2.1：安装来源伪装成 Google Play + PACKAGE_SOURCE_STORE（A13+）
            String installerName = "com.android.shell";
            try {
                pm.getPackageInfo("com.android.vending", 0);
                installerName = "com.android.vending";
            } catch (Throwable t) {
            }
            try { params.setInstallerPackageName(installerName); } catch (Throwable t) { }
            if (sdk >= 33) {
                try { params.setPackageSource(android.content.pm.PackageInstaller.PACKAGE_SOURCE_STORE); } catch (Throwable t) { }
            }
            sid = pi.createSession(params);
            log("silent createSession sid=" + sid + " pkg=" + pkg + " len=" + len + " flags=0x" + Integer.toHexString(f.getInt(params))
                    + " installer=" + installerName + " vivoBit=0x" + Integer.toHexString(vivoBit));
            android.content.pm.PackageInstaller.Session s = pi.openSession(sid);
            OutputStream os = s.openWrite("base.apk", 0, baseFile.length());
            FileInputStream in = new FileInputStream(path);
            byte[] buf = new byte[262144];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                total += n;
            }
            in.close();
            s.fsync(os);
            os.close();
            // 分包合集：按本机 ABI/密度/语言挑出的 split 逐个写进同一个会话（名字保留 split_config.*.apk）
            if (parts != null) {
                java.util.HashSet<String> usedNames = new java.util.HashSet<String>();
                usedNames.add("base.apk");
                for (int i = 1; i < parts.size(); i++) {
                    PackageBundles.Entry pe = parts.get(i);
                    if (pe == null) continue;
                    String partName = PackageBundles.baseNameOf(pe);
                    if (!partName.toLowerCase(java.util.Locale.US).endsWith(".apk")) partName = partName + ".apk";
                    if (!usedNames.add(partName.toLowerCase(java.util.Locale.US))) {
                        partName = "split_" + i + "_" + partName;
                        usedNames.add(partName.toLowerCase(java.util.Locale.US));
                    }
                    long psz = pe.size > 0 ? pe.size : 0;
                    OutputStream pos = s.openWrite(partName, 0, psz);
                    PackageBundles.copyEntry(bundleFile, pe.zipName, pos);
                    try { s.fsync(pos); } catch (Throwable t) { }
                    pos.close();
                    log("bundle write part " + partName + " " + psz + "B");
                }
            }
            log("silent write done " + total + "B" + (parts != null ? (" + " + (parts.size() - 1) + " splits") : ""));
            // 结果回执走 ResultSink 广播，按 token 落独立文件，避免批量并行安装时结果互相覆盖/串线
            String safeToken = token == null ? "x" : token.replaceAll("[^A-Za-z0-9_-]", "_");
            final String RES_FILE = "/storage/emulated/0/Android/data/com.actctl.installer/files/session_result_" + safeToken + ".txt";
            try { new File(RES_FILE).delete(); } catch (Throwable t) { }
            android.content.Intent rint = new android.content.Intent("com.actctl.installer.SESSION_RESULT").setPackage("com.actctl.installer");
            try { rint.putExtra("actctl_token", safeToken); } catch (Throwable t) { }
            int reqCode = token == null ? safeToken.hashCode() : token.hashCode();
            android.app.PendingIntent pend = android.app.PendingIntent.getBroadcast(ctx, reqCode, rint,
                    android.app.PendingIntent.FLAG_MUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            s.commit(pend.getIntentSender());
            try { s.close(); } catch (Throwable t) { }
            log("silent commit sent sid=" + sid + ", waiting result");
            long t0 = System.currentTimeMillis();
            String failMsg = null;
            boolean pendingAccepted = false;
            boolean updated = false;
            long endedAt = 0;
            while (System.currentTimeMillis() - t0 < 90000) {
                Thread.sleep(200);
                // 以系统回执 STATUS=0 为准。lastUpdateTime 在 installPackageLI 早期就会变，
                // 此时包还被 PackageFreezer 冻结（大包后面还有几秒 dexopt/校验），提前报完成会让紧接着的「打开」启动失败。
                try {
                    File rf = new File(RES_FILE);
                    if (rf.isFile()) {
                        String txt = readAllText(rf);
                        if (txt != null && txt.contains("SESSION_ID=" + sid)) {
                            if (txt.contains("extra.STATUS=0")) {
                                ok = true;
                                break;
                            }
                            if (txt.contains("extra.STATUS=-1")) {
                                // vivo 闸门触发：会话进入 PENDING_USER_ACTION。用 vvb2060 2.1 的招：
                                // 直接调 IPackageInstaller.setPermissionsResult(sid,true)，等价于在确认页点「继续安装」；
                                // controller 已把 packageinstaller 的 CONFIRM_INSTALL Activity 拦掉 → 用户看不到任何界面。
                                if (!pendingAccepted) {
                                    pendingAccepted = true;
                                    log("silent PENDING_USER_ACTION sid=" + sid + " -> setPermissionsResult(true)");
                                    try {
                                        Object rr = call(getPI(), "setPermissionsResult", new Class<?>[]{int.class, boolean.class}, sid, Boolean.TRUE);
                                        log("silent setPermissionsResult -> " + rr);
                                    } catch (Throwable t2) {
                                        log("silent setPermissionsResult err " + t2);
                                    }
                                }
                                try { new File(RES_FILE).delete(); } catch (Throwable t3) { }
                            } else if (txt.contains("extra.STATUS=")) {
                                log("silent result txt: " + oneLine(txt));
                                failMsg = txt;
                                break;
                            }
                        }
                    }
                } catch (Throwable t) {
                }
                try {
                    android.content.pm.PackageInfo now = pm.getPackageInfo(pkg, 0);
                    if (now != null && now.lastUpdateTime != before) updated = true;
                } catch (Throwable t) {
                }
                try {
                    if (pi.getSessionInfo(sid) == null) {
                        if (endedAt == 0) endedAt = System.currentTimeMillis();
                    }
                } catch (Throwable t) {
                }
                // 会话已结束但回执广播还没落盘：最多再等 2.5s；包确实更新过则兜底成功
                if (endedAt > 0 && System.currentTimeMillis() - endedAt > 2500) {
                    if (updated) ok = true;
                    break;
                }
            }
            outText = ok ? ("Success silent sid=" + sid + " " + (System.currentTimeMillis() - t0) + "ms")
                    : ("silent fail sid=" + sid + (failMsg != null ? (" " + oneLine(failMsg)) : ""));
            log("silent install " + (ok ? "OK" : "FAIL") + " -> " + outText);
            if (!ok) {
                try { pi.abandonSession(sid); } catch (Throwable t) {
                }
            }
        } catch (Throwable t) {
            outText = "silent EXC " + t;
            log("silent install err " + t);
        }
        try {
            String s2 = oneLine(outText);
            String res = "ok=" + (ok ? 1 : 0) + "\nrc=0\nout=" + s2.replace('\r', ' ');
            File rt = new File(CTL_DIR, token + ".res.tmp");
            File dst = new File(CTL_DIR, token + ".res");
            writeAllText(rt, res);
            try { android.system.Os.chmod(rt.getAbsolutePath(), 0666); } catch (Throwable t) { }
            rt.renameTo(dst);
            if (ok) {
                try { new File(path).delete(); } catch (Throwable t) { }
                try { if (bundleFile.isFile()) bundleFile.delete(); } catch (Throwable t) { }
            }
        } catch (Throwable t) {
            log("write res err " + t);
        }
    }

    static void runCmdInstallOld(String token, String path) {
        try {
            // system_server 读不了 /storage/emulated 下的文件（scoped storage/FUSE），先拷到 /data/local/tmp
            File tmp = new File("/data/local/tmp", "actctl_" + token + ".apk");
            boolean copied = copyFileTo(path, tmp);
            log("copy to tmp -> " + copied + " (" + tmp.length() + "B)");
            String installPath = (copied && tmp.isFile() && tmp.length() > 0) ? tmp.getAbsolutePath() : path;

            String c1 = execCmd(20000, true, "/system/bin/cmd", "package", "install-create", "-r", "-d", "--user", "0");
            int sid = parseSid(c1);
            log("install-create sid=" + sid + " out=" + oneLine(c1));
            boolean ok = false;
            String outText = c1;
            if (sid > 0) {
                pendingShellSid = sid;
                String c2 = execCmd(30000, true, "/system/bin/cmd", "package", "install-write", String.valueOf(sid), "base.apk", installPath);
                log("install-write out=" + oneLine(c2));
                outText = c2;
                if (c2.contains("Success")) {
                    String c3 = execCmd(90000, true, "/system/bin/cmd", "package", "install-commit", String.valueOf(sid));
                    log("install-commit out=" + oneLine(c3));
                    outText = c3;
                    ok = c3.contains("Success") && !c3.contains("Failure");
                }
                pendingShellSid = 0;
                if (!ok) {
                    try {
                        execCmd(8000, false, "/system/bin/cmd", "package", "install-abandon", String.valueOf(sid));
                    } catch (Throwable t) {
                    }
                }
            }
            String s = oneLine(outText);
            String res = "ok=" + (ok ? 1 : 0) + "\nrc=" + (ok ? 0 : 1) + "\nout=" + s.replace('\r', ' ');
            File rt = new File(CTL_DIR, token + ".res.tmp");
            File dst = new File(CTL_DIR, token + ".res");
            writeAllText(rt, res);
            try { android.system.Os.chmod(rt.getAbsolutePath(), 0666); } catch (Throwable t) { }
            rt.renameTo(dst);
            log("pm install " + (ok ? "OK" : "FAIL") + " out=" + s);
            try { tmp.delete(); } catch (Throwable t) { }
            if (ok) {
                try { new File(path).delete(); } catch (Throwable t) { }
            }
        } catch (Throwable t) {
            log("runPmInstall err " + t);
            try {
                File rf = new File(CTL_DIR, token + ".res");
                writeAllText(rf, "ok=0\nrc=-1\nout=" + t.toString().replace('\n', ' '));
                try { android.system.Os.chmod(rf.getAbsolutePath(), 0666); } catch (Throwable t3) { }
            } catch (Throwable t2) {
            }
        }
    }

    // ---------------- v13.79：自动发现 Android/data 里应用下载的更新安装包 ----------------
    // 很多 App 把更新包下到 /storage/emulated/0/Android/data/<自己的包名>/files|Downloads|...，
    // Android 14+ 普通 App 进程无权限读，但 root / Shizuku shell（带 ext_data_rw 组）控制器可读。
    // 这里由控制器常驻线程盯住「当前前台 App」自己的 Android/data 目录：
    //  - 首次进入某 App 时把已有安装包记为基线（不打扰）；
    //  - 之后新出现 / 被同名覆盖（大小或 mtime 变化）的安装包稳定 0.7s 后，复制到 ctl/in 并走原有确认卡流程（安全检测/静默安装/清理全复用）；
    //  - 不新增页面、不新增控件、不需要用户手动选包。
    static final String ANDROID_DATA_DIR = "/storage/emulated/0/Android/data";
    static final Object adLock = new Object();
    static final HashMap<String, String> adSeen = new HashMap<String, String>();
    static final HashMap<String, String> adPending = new HashMap<String, String>();
    static final HashMap<String, Long> adPendingAt = new HashMap<String, Long>();
    static final HashSet<String> adBaselinedPkgs = new HashSet<String>();
    /** 已被自动发现或原安装流程接手的 Android/data 原包路径 → 认领时间，避免同一文件弹两张确认卡 */
    static final HashMap<String, Long> adClaims = new HashMap<String, Long>();
    static volatile boolean adWatchLoggedNoPerm = false;

    static boolean isAutoWatchSourcePath(String path) {
        if (path == null) return false;
        return (path.startsWith(ANDROID_DATA_DIR + "/") || path.startsWith("/sdcard/Android/data/"))
                && !path.contains("/Android/data/" + APP_PKG + "/");
    }

    /** 认领一个 Android/data 原包路径；15 秒内只允许一个流程（自动发现 / 原安装 Intent）接手 */
    static boolean claimAdPath(String path) {
        if (!isAutoWatchSourcePath(path)) return true;
        synchronized (adLock) {
            long now = System.currentTimeMillis();
            Long t = adClaims.get(path);
            if (t != null && now - t < 15000L) return false;
            adClaims.put(path, now);
            if (adClaims.size() > 64) {
                Iterator<Map.Entry<String, Long>> it = adClaims.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<String, Long> en = it.next();
                    if (now - en.getValue() > 15000L) it.remove();
                }
            }
            return true;
        }
    }

    static void releaseAdPath(String path) {
        if (path == null) return;
        synchronized (adLock) { adClaims.remove(path); }
    }

    static boolean isWatchedPackageFile(File f) {
        if (f == null) return false;
        String n = f.getName();
        if (n == null || n.length() == 0 || n.startsWith(".")) return false;
        String l = n.toLowerCase(java.util.Locale.US);
        if (l.endsWith(".tmp") || l.endsWith(".part") || l.endsWith(".downloading") || l.endsWith(".crdownload")) return false;
        if (!(l.endsWith(".apk") || l.endsWith(".apks") || l.endsWith(".xapk") || l.endsWith(".apkm"))) return false;
        try { return f.isFile() && f.length() > 0 && f.canRead(); } catch (Throwable t) { return false; }
    }

    static void scanAndroidDataDir(File dir, int depth, List<File> out, long deadline, int[] visited) {
        if (dir == null || depth > 7 || System.currentTimeMillis() > deadline || visited[0] > 6000) return;
        File[] fs;
        try { fs = dir.listFiles(); } catch (Throwable t) { fs = null; }
        if (fs == null) return;
        for (File f : fs) {
            if (f == null || System.currentTimeMillis() > deadline || visited[0] > 6000) break;
            visited[0]++;
            String n = f.getName();
            if (n == null || n.startsWith(".")) continue;
            try {
                if (f.isDirectory()) scanAndroidDataDir(f, depth + 1, out, deadline, visited);
                else if (isWatchedPackageFile(f)) out.add(f);
            } catch (Throwable t) { }
        }
    }

    static String topPackageForWatch() {
        try {
            String line = execCmdFast(900, "/system/bin/sh", "-c",
                    "dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity");
            if (line == null) return null;
            int p = line.indexOf("ActivityRecord{");
            String s = p >= 0 ? line.substring(p) : line;
            String[] parts = s.split("\\s+");
            for (String part : parts) {
                int slash = part.indexOf('/');
                if (slash <= 0) continue;
                String pkg = part.substring(0, slash);
                if (pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) return pkg;
            }
        } catch (Throwable t) { }
        return null;
    }

    /** 自动发现的新安装包：复制到 ctl/in，带原始路径，拉起原有 InstallActivity 确认卡 */
    static void autoInstallFromData(File src) {
        String orig = src.getAbsolutePath();
        try {
            if (!claimAdPath(orig)) {
                log("autodata skip: already handled recently " + orig);
                return;
            }
            File in = new File(IN_DIR);
            if (!in.exists()) in.mkdirs();
            String token = mkToken();
            File dst = new File(in, token + ".apk");
            long t0 = System.currentTimeMillis();
            long srcLen = src.length();
            boolean ok = copyFileTo(src.getAbsolutePath(), dst);
            log("autodata stage " + src.getAbsolutePath() + " -> " + ok + " (" + dst.length() + "B, " + (System.currentTimeMillis() - t0) + "ms)");
            if (!ok || dst.length() != srcLen || src.length() != srcLen) {
                // 复制失败或源文件在复制期间又被追加/替换：丢掉本次暂存，下一轮重新判定
                try { dst.delete(); } catch (Throwable t) { }
                synchronized (adLock) {
                    adSeen.remove(orig);
                    adPending.remove(orig);
                    adPendingAt.remove(orig);
                }
                releaseAdPath(orig);
                log("autodata stage unstable/failed, retry later " + orig);
                return;
            }
            File out = dst;
            if (PackageBundles.isBundleFile(dst)) {
                File bdst = new File(in, token + PackageBundles.BUNDLE_EXT);
                if (dst.renameTo(bdst)) out = bdst;
            }
            openPerms(out);
            String uriStr = Uri.fromFile(out).toString();
            log("autodata trigger " + orig + " -> " + out.getAbsolutePath());
            // srcPath 带原始 Android/data 路径：安装成功后自动清理原包（含同名覆盖更新）；
            // srcName 带原始文件名，给安全检测「恶意落地文件名」核对与确认卡去重使用
            runAm(uriStr, "application/vnd.android.package-archive", 0, token, null, orig, src.getName());
        } catch (Throwable t) {
            releaseAdPath(orig);
            log("autodata autoInstall err " + t);
        }
    }

    static void androidDataWatchTick() {
        if (shuttingDown) return;
        String pkg = topPackageForWatch();
        if (pkg == null || APP_PKG.equals(pkg) || isInstallerPkg(pkg)) return;
        File pkgDir = new File(ANDROID_DATA_DIR, pkg);
        if (!pkgDir.isDirectory()) return;
        List<File> files = new ArrayList<File>();
        scanAndroidDataDir(pkgDir, 0, files, System.currentTimeMillis() + 700L, new int[]{0});
        if (files.isEmpty() && !adWatchLoggedNoPerm) {
            String[] probe = null;
            try { probe = new File(ANDROID_DATA_DIR).list(); } catch (Throwable t) { }
            if (probe == null || probe.length == 0) {
                adWatchLoggedNoPerm = true;
                log("autodata: cannot list Android/data with uid=" + android.os.Process.myUid()
                        + " (need root or Shizuku shell started by adb/wireless debugging with ext_data_rw)");
            }
        }
        long now = System.currentTimeMillis();
        String prefix = pkgDir.getAbsolutePath() + "/";
        synchronized (adLock) {
            boolean first = !adBaselinedPkgs.contains(pkg);
            if (first) adBaselinedPkgs.add(pkg);
            HashSet<String> current = new HashSet<String>();
            for (File f : files) current.add(f.getAbsolutePath());
            Iterator<Map.Entry<String, String>> it = adSeen.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, String> en = it.next();
                if (en.getKey().startsWith(prefix) && !current.contains(en.getKey())) it.remove();
            }
            Iterator<String> pit = adPending.keySet().iterator();
            while (pit.hasNext()) {
                String k = pit.next();
                if (k.startsWith(prefix) && !current.contains(k)) { pit.remove(); adPendingAt.remove(k); }
            }
            for (File f : files) {
                String path = f.getAbsolutePath();
                String stamp = f.length() + ":" + f.lastModified();
                if (first) { adSeen.put(path, stamp); continue; }
                String old = adSeen.get(path);
                if (stamp.equals(old)) { adPending.remove(path); adPendingAt.remove(path); continue; }
                String pend = adPending.get(path);
                if (!stamp.equals(pend)) {
                    adPending.put(path, stamp);
                    adPendingAt.put(path, now);
                } else {
                    Long since = adPendingAt.get(path);
                    if (since != null && now - since >= 700L) {
                        adSeen.put(path, stamp);
                        adPending.remove(path);
                        adPendingAt.remove(path);
                        final File target = f;
                        log("autodata found new package " + path + " (" + stamp + ") in foreground " + pkg);
                        Q.add(new Runnable() {
                            public void run() {
                                autoInstallFromData(target);
                            }
                        });
                    }
                }
            }
        }
    }

    static void startAndroidDataWatcher() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try { Thread.sleep(2500L); } catch (Throwable t) { return; }
                while (!shuttingDown) {
                    try { androidDataWatchTick(); } catch (Throwable t) { log("autodata watch err " + t); }
                    try { Thread.sleep(1000L); } catch (Throwable t) { return; }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    static void startCmdWatcher() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(100);
                    } catch (Throwable e) {
                        return;
                    }
                    try {
                        pollCmds();
                    } catch (Throwable t) {
                        log("pollCmds err " + t);
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    static volatile boolean wdOk = true;
    static volatile long wdSets = 0;

    /** mController 在 AMS 里是单槽（monkey / vivo 安全服务等都会顶掉），每 8s 幂等重设一次。 */
    static void startWatchdog(final Object am, final Method set, final Object ctl) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(8000);
                    } catch (Throwable ie) {
                        return;
                    }
                    if (shuttingDown) return;
                    try {
                        set.invoke(am, ctl, Boolean.FALSE);
                        wdSets++;
                        if (!wdOk) {
                            wdOk = true;
                            log("watchdog re-set OK (sets=" + wdSets + ")");
                        }
                    } catch (Throwable e) {
                        if (wdOk) {
                            wdOk = false;
                            log("watchdog re-set FAIL " + e);
                        }
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    static boolean started = false;

    public static synchronized void start() {
        if (started) return;
        started = true;
        try {
            start0();
        } catch (Throwable t) {
            started = false;
            log("CtlCore start err " + t);
        }
    }

    static void start0() throws Exception {
        log("=== CtlCore(ActivityCtl v8) start uid=" + android.os.Process.myUid());
        Thread w = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        Q.take().run();
                    } catch (Throwable t) {
                        log("worker err " + t);
                    }
                }
            }
        });
        w.setDaemon(true);
        w.start();

        loadExtraBlock();
        new File(CTL_DIR).mkdirs();
        new File(IN_DIR).mkdirs();
        // root 模式 Shizuku（ksu 域、空附加组）进来后：自己建的 ctl / in 目录也要对其他 uid 放开，App 才能读写指令与结果
        try { android.system.Os.chmod(CTL_DIR, 0777); } catch (Throwable t) { }
        try { android.system.Os.chmod(IN_DIR, 0777); } catch (Throwable t) { }
        // 防呆：上一次弹窗隐藏状态栏后进程异常死亡没恢复 → 启动时还原（statusbar disable 标志 + 旧版 policy_control）
        try {
            File barMark = new File(CTL_DIR, "bar_hidden");
            if (barMark.exists()) {
                Process bp = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                        "cmd statusbar send-disable-flag none; settings put global policy_control null"});
                bp.waitFor();
                barMark.delete();
                log("restored status bar flags from stale bar_hidden marker");
            }
        } catch (Throwable t) {
            log("restore status bar err " + t);
        }
        restoreStaleAnimHold();
        restoreStaleVdFreeze();
        // v12.18：提前建好主屏外的虚拟显示（360x800 @160，挂 ImageReader Surface 保持 ON），
        // 放行系统安装器后能第一时间把安装器任务挪进去，主屏原 App 零帧变化。
        try { ensureVd(); } catch (Throwable tvd0) { log("vd precreate err " + tvd0); }
        try {
            // 记录“本控制器对应的 APK 版本(lastUpdateTime)”，LauncherActivity 据此判断是否需要重启旧控制器
            long lut = getShellCtx().getPackageManager().getPackageInfo(APP_PKG, 0).lastUpdateTime;
            File vf = new File(CTL_DIR, "ctl_ver");
            writeAllText(vf, String.valueOf(lut));
            try { android.system.Os.chmod(vf.getAbsolutePath(), 0666); } catch (Throwable t) { }
        } catch (Throwable t) {
            log("write ctl_ver err " + t);
        }
        startCmdWatcher();
        startAndroidDataWatcher();

        IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "activity");
        Object am = Class.forName("android.app.IActivityManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, b);
        amProxy = am;
        final Ctl ctl = new Ctl();
        Method set = null;
        for (Method m : am.getClass().getMethods()) {
            if (m.getName().equals("setActivityController")) {
                set = m;
            }
        }
        log("setMethod=" + set);
        amCtl = ctl;
        amSetCtl = set;
        set.invoke(am, ctl, Boolean.FALSE);
        log("controller set OK, target=" + APP_PKG + "/" + APP_ACT + " ctlDir=" + CTL_DIR);
        startWatchdog(am, set, ctl);

        final Method jtp = Class.forName("android.os.Binder").getMethod("joinThreadPool");
        for (int i = 0; i < 3; i++) {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try {
                        jtp.invoke(null);
                    } catch (Throwable e) {
                        log("jtp " + e);
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }
        log("threads started");
        // (service mode: return after init; Binder threads keep process alive)
    }
}

