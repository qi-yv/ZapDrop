package com.actctl.installer;

import android.content.Context;
import android.content.pm.PackageManager;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/** 提权通道（优先 root，其次 Shizuku）与控制器（actctl 进程）相关的公共小工具 */
final class CtlUtil {
    private CtlUtil() { }

    static final String APK_MIME = "application/vnd.android.package-archive";

    // 当前选中的提权通道：uid 0 永远优先于 uid 2000
    static final int CH_NONE = 0;
    static final int CH_ROOT_DIRECT = 1;   // 直连 su（Magisk / KernelSU 等授予 root）
    static final int CH_ROOT_SHIZUKU = 2;  // Shizuku 自己运行在 uid 0
    static final int CH_SHIZUKU = 3;       // Shizuku 运行在 uid 2000
    private static volatile int channel = CH_NONE;

    static String rootSuPath() {
        String[] paths = {"/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su", "/sbin/su", "/su/bin/su"};
        for (String p : paths) {
            try { if (new File(p).exists()) return p; } catch (Throwable t) { }
        }
        return "su";
    }

    /** 直连 root 进程（su -c <cmd>）；调用方负责读管道/销毁 */
    static Process newRootProcess(String cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(rootSuPath(), "-c", cmd);
        pb.redirectErrorStream(true);
        return pb.start();
    }

    /** 通过 Shizuku 以 shell 身份启动进程（反射调用 Shizuku.newProcess，避免依赖隐藏 API 的编译期签名） */
    static Process newRemoteProcess(String[] cmd) throws Exception {
        Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
        m.setAccessible(true);
        return (Process) m.invoke(null, cmd, null, null);
    }

    /**
     * 控制器（actctl）远程进程句柄。必须强引用保活并持续排空它的输出管道：
     * 以前 newRemoteProcess 的返回值直接丢掉 → GC 把 ShizukuRemoteProcess 连同管道 FD 一起回收（close）
     * → Shizuku 服务端泵管道的线程写失败 → 把整个子进程（actctl）杀掉
     * → 表现就是「激活时好的，过几十秒~几分钟控制器自己没了 / 版本落后」。
     */
    static volatile Process ctlProc = null;

    static void holdCtlProc(final Process p) {
        if (p == null) return;
        try { if (ctlProc != null && ctlProc != p) ctlProc.destroy(); } catch (Throwable t) { }
        ctlProc = p;
        try {
            final InputStream i1 = p.getInputStream();
            Thread t = new Thread(new Runnable() {
                public void run() {
                    byte[] b = new byte[1024];
                    try { while (i1.read(b) >= 0) { } } catch (Throwable t) { }
                }
            });
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) { }
        try {
            final InputStream i2 = p.getErrorStream();
            Thread t2 = new Thread(new Runnable() {
                public void run() {
                    byte[] b = new byte[1024];
                    try { while (i2.read(b) >= 0) { } } catch (Throwable t) { }
                }
            });
            t2.setDaemon(true);
            t2.start();
        } catch (Throwable t) { }
    }

    static String sh(String cmd) {
        return sh(cmd, 6000);
    }

    /** 按当前选中的通道执行：root 直连 → Shizuku root → Shizuku shell（uid2000） */
    static String sh(String cmd, long timeoutMs) {
        int ch = channel;
        if (ch == CH_ROOT_DIRECT) return rootSh(cmd, timeoutMs);
        if (ch == CH_ROOT_SHIZUKU || ch == CH_SHIZUKU) return shizukuSh(cmd, timeoutMs);
        // 还没选过通道（如控制器刚拉起的新进程）：先按 UID 判 root，再退回 Shizuku
        if (directRootUid(false) == 0) {
            channel = CH_ROOT_DIRECT;
            return rootSh(cmd, timeoutMs);
        }
        if (shizukuAlive()) return shizukuSh(cmd, timeoutMs);
        return "sh err: no root / shizuku channel";
    }

    static String rootSh(String cmd, long timeoutMs) {
        try {
            return collect(newRootProcess(cmd), timeoutMs);
        } catch (Throwable t) {
            return "sh err: " + t;
        }
    }

    static String shizukuSh(String cmd, long timeoutMs) {
        try {
            return collect(newRemoteProcess(new String[]{"/system/bin/sh", "-c", cmd}), timeoutMs);
        } catch (Throwable t) {
            return "sh err: " + t;
        }
    }

    static String collect(Process p, long timeoutMs) {
        StringBuilder sb = new StringBuilder();
        try {
            if (p == null) return "sh err: null process";
            InputStream in = p.getInputStream();
            byte[] buf = new byte[4096];
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                int av = 0;
                try { av = in.available(); } catch (Throwable t) { }
                if (av > 0) {
                    int n = in.read(buf, 0, Math.min(av, buf.length));
                    if (n > 0) sb.append(new String(buf, 0, n, "UTF-8"));
                } else {
                    boolean done = false;
                    try { p.exitValue(); done = true; } catch (Throwable t) { }
                    if (done) {
                        try {
                            int n2;
                            while (in.available() > 0 && (n2 = in.read(buf)) > 0) {
                                sb.append(new String(buf, 0, n2, "UTF-8"));
                            }
                        } catch (Throwable t) { }
                        break;
                    }
                    try { Thread.sleep(50); } catch (Throwable t) { break; }
                }
            }
            try { p.destroy(); } catch (Throwable t) { }
        } catch (Throwable t) {
            sb.append("sh err: ").append(t);
        }
        return sb.toString();
    }

    static boolean shizukuAlive() {
        try { return Shizuku.pingBinder(); } catch (Throwable t) { return false; }
    }

    /**
     * 当前所有残留的 actctl 控制器 PID。
     * 只走 ps：之前遍历 /proc 的脚本在部分机型（Android 16 + SELinux）读不到其它域进程，
     * 且每个进程 cat 多次会拖到 5s 超时，导致「关闭服务 / 激活」卡十几秒。
     */
    static String actctlPidList() {
        return sh("ps -A -o PID,NAME 2>/dev/null | grep ' actctl$'", 2500);
    }

    /**
     * 彻底清理残留控制器进程（旧版本 / 失联孤儿 / 半启动的 app_process）：
     * 连续 kill -9 并复查，直到 ps 里看不到为止；返回仍未清掉的 PID（空串 = 已干净）。
     */
    /** 解析 ps 行（形如 " 2644 actctl"），返回 PID 集合（纯数字，去重） */
    static java.util.LinkedHashSet<String> parseActctlPids(String out) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<String>();
        if (out == null) return set;
        for (String l : out.split("\n")) {
            String t = l.trim();
            if (!t.endsWith(" actctl")) continue;
            String[] p = t.split("\\s+");
            if (p.length >= 2 && p[0].matches("[0-9]+")) set.add(p[0]);
        }
        return set;
    }

    /**
     * 彻底清理残留控制器进程（旧版本 / 失联孤儿 / 半启动的 app_process）：
     * 连续 kill -9 并复查，直到 ps 里看不到为止；返回仍未清掉的 PID（空串 = 已干净）。
     */
    static String killAllActctl() {
        try { if (ctlProc != null) ctlProc.destroy(); } catch (Throwable t) { }
        ctlProc = null;
        for (int round = 0; round < 3; round++) {
            java.util.LinkedHashSet<String> set = parseActctlPids(actctlPidList());
            if (set.isEmpty()) return "";
            StringBuilder ids = new StringBuilder();
            for (String p : set) {
                if (ids.length() > 0) ids.append(' ');
                ids.append(p);
            }
            sh("kill -9 " + ids + " 2>/dev/null; pkill -9 -x actctl 2>/dev/null", 2000);
            try { Thread.sleep(150); } catch (Throwable t) { }
        }
        // 最后一轮复查
        java.util.LinkedHashSet<String> still = parseActctlPids(actctlPidList());
        if (still.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String p : still) {
            if (sb.length() > 0) sb.append(',');
            sb.append(p);
        }
        return sb.toString();
    }

    /** 截取 ac.log 末尾若干行（诊断用，单行压平、限长） */
    static String logTail(int lines, int maxChars) {
        String t = sh("tail -n " + lines + " /data/local/tmp/ac.log 2>/dev/null | tr '\\n' ' ' | cut -c1-" + maxChars, 4000).trim();
        return t;
    }

    static boolean shizukuGranted() {
        try { return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED; } catch (Throwable t) { return false; }
    }

    /**
     * 清掉 Shizuku API 在本进程里的权限缓存（permissionGranted 静态字段）：
     * pm revoke 之后如果不清理，Shizuku.checkSelfPermission() 会直接返回旧的 true，
     * 下次点卡片就不会再去请求权限、也不会弹授权窗。清掉后由服务端重新判定。
     */
    static void resetPermissionCache() {
        try {
            java.lang.reflect.Field f = Shizuku.class.getDeclaredField("permissionGranted");
            f.setAccessible(true);
            f.setBoolean(null, false);
        } catch (Throwable t) { }
        try {
            java.lang.reflect.Field f = Shizuku.class.getDeclaredField("shouldShowRequestPermissionRationale");
            f.setAccessible(true);
            f.setBoolean(null, false);
        } catch (Throwable t) { }
    }

    private static volatile boolean rootProbeDone = false;
    private static volatile long rootProbeAt = 0L;
    private static volatile int rootProbeUid = -1;

    static int parseUid(String s) {
        if (s == null) return -1;
        for (String line : s.split("\n")) {
            String t = line.trim();
            if (t.matches("[0-9]+")) {
                try { return Integer.parseInt(t); } catch (Throwable e) { }
            }
        }
        return -1;
    }

    /**
     * 直连 root 权限探测：走 su -c id -u，返回 0 就是 root 管理器已经授权。
     * 拿到 root 不缓存（随时尊重管理器的撤销）；没拿到缓存 2.5 秒，避免主页刷新反复拉起 su。
     */
    static int directRootUid(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && rootProbeDone) {
            long ttl = rootProbeUid == 0 ? 0L : 2500L;
            if (now - rootProbeAt < ttl) return rootProbeUid;
        }
        int uid = -1;
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(rootSuPath(), "-c", "id -u");
            pb.redirectErrorStream(true);
            p = pb.start();
            boolean finished = p.waitFor(force ? 15000L : 8000L, TimeUnit.MILLISECONDS);
            if (!finished) {
                try { p.destroyForcibly(); } catch (Throwable t) { }
            } else if (p.exitValue() == 0) {
                StringBuilder sb = new StringBuilder();
                InputStream in = p.getInputStream();
                byte[] buf = new byte[256];
                int n;
                while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
                int v = parseUid(sb.toString());
                if (v == 0) uid = 0;
            }
        } catch (Throwable t) {
            uid = -1;
        } finally {
            if (p != null) { try { p.destroy(); } catch (Throwable t) { } }
        }
        rootProbeDone = true;
        rootProbeAt = now;
        rootProbeUid = uid;
        return uid;
    }

    /** Shizuku 当前给子进程的身份 uid：0 = root 激活，2000 = shell 激活；未知返回 -1 */
    static int shizukuUid() {
        return parseUid(shizukuSh("id -u", 3000));
    }

    static String ctlDir(Context c) {
        File base = c.getExternalFilesDir(null);
        if (base == null) base = new File("/storage/emulated/0/Android/data/" + c.getPackageName() + "/files");
        return new File(base, "ctl").getAbsolutePath();
    }

    static String inDir(Context c) {
        return ctlDir(c) + "/in";
    }

    /**
     * 放通共享目录链的 other 权限。
     * root 模式 Shizuku（KernelSU / Magisk 域）用 newProcess 拉起的 uid 2000 子进程 supplementary groups 为空
     * （adb shell 有 ext_data_rw 等 13 个组），进不了 Android/data/<pkg>（drwxrws---，other 无权限），
     * 导致控制器 mkdir / 写 ctl_ver 全部 EACCES。本 App 拥有这条链的前两级，chmod 0777 后 ksu 域就能正常进出。
     */
    static void openChainPerms() {
        try {
            String base = "/storage/emulated/0/Android/data/" + "com.actctl.installer";
            String[] dirs = { base, base + "/files", base + "/files/ctl", base + "/files/ctl/in" };
            for (String d : dirs) {
                try { new File(d).mkdirs(); } catch (Throwable t) { }
                try { android.system.Os.chmod(d, 0777); } catch (Throwable t) { }
            }
        } catch (Throwable t) { }
    }

    static String mkToken() {
        return Long.toHexString(System.currentTimeMillis()) + Integer.toHexString(new Random().nextInt(0xffff));
    }

    static final class Status {
        boolean shizuku;
        boolean granted;
        /** root 管理器（Magisk / KernelSU 等）直接授予 su 的 uid 0 */
        boolean rootDirect;
        /** Shizuku 本身运行在 uid 0 */
        boolean rootShizuku;
        boolean alive;
        boolean verOk;
        String pid = "";
        /** Shizuku 子进程的 uid：2000 = shell，0 = root（Shizuku 以 root 启动）；-1 = 未知 */
        int shizukuUid = -1;
        /** 当前 actctl 控制器进程自己的 uid（0 = root，2000 = shizuku/shell）；-1 = 拿不到 */
        int ctlUid = -1;

        boolean rootAvailable() {
            return rootDirect || rootShizuku;
        }

        boolean hasChannel() {
            return rootDirect || (shizuku && granted);
        }

        /** 真正可用：有提权通道 + 控制器存活 + 控制器版本与已装 APK 一致 */
        boolean kindActive() {
            return hasChannel() && alive && verOk;
        }

        /** 展示/自检用身份：0 = root，2000 = shizuku（不显示 shell） */
        String serviceIdentity() {
            if (kindActive()) {
                if (ctlUid == 0) return "root";
                if (ctlUid == 2000) return "shizuku";
            }
            return rootAvailable() ? "root" : "shizuku";
        }

        /** 按 UID 取高者：0 永远优先；没有 root 才落到 2000 */
        int preferredUid() {
            if (rootAvailable()) return 0;
            if (kindActive() && ctlUid >= 0) return ctlUid;
            if (shizukuUid >= 0) return shizukuUid;
            return shizuku ? 2000 : -1;
        }

        String uidLabel() {
            int u = ctlUid >= 0 ? ctlUid : preferredUid();
            if (u == 0) return "root";
            if (u == 2000) return "shizuku";
            return rootAvailable() ? "root" : "shizuku";
        }

        int activeUid() {
            return ctlUid >= 0 ? ctlUid : preferredUid();
        }
    }

    /** 选择提权通道：直连 root（0）> Shizuku root（0）> Shizuku shell（2000） */
    static Status selectChannel(boolean forceRoot) {
        Status s = new Status();
        s.rootDirect = directRootUid(forceRoot) == 0;
        s.shizuku = shizukuAlive();
        if (s.shizuku) s.granted = shizukuGranted();
        if (s.shizuku && s.granted) {
            s.shizukuUid = shizukuUid();
            s.rootShizuku = s.shizukuUid == 0;
        }
        if (s.rootDirect) channel = CH_ROOT_DIRECT;
        else if (s.rootShizuku) channel = CH_ROOT_SHIZUKU;
        else if (s.shizuku && s.granted) channel = CH_SHIZUKU;
        else channel = CH_NONE;
        return s;
    }

    static Status probe(Context c) {
        return probe(c, false);
    }

    /** 探测：root 优先级最高（0）→ Shizuku root（0）→ Shizuku shell（2000），再查控制器存活/版本/真实 uid */
    static Status probe(Context c, boolean forceRoot) {
        Status s = selectChannel(forceRoot);
        long myLut = 0;
        try { myLut = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime; } catch (Throwable t) { }
        if (s.rootDirect || (s.shizuku && s.granted)) {
            String out = sh("ps -A -o PID,NAME | grep ' actctl$'");
            if (out != null) {
                for (String line : out.split("\n")) {
                    String t = line.trim();
                    if (t.endsWith(" actctl")) {
                        String[] parts = t.split("\\s+");
                        if (parts.length >= 2) {
                            s.pid = parts[0];
                            s.alive = true;
                            break;
                        }
                    }
                }
            }
            if (s.alive) {
                String ver = sh("cat '" + ctlDir(c) + "/ctl_ver' 2>/dev/null").trim();
                s.ctlUid = readProcUid(s.pid);
                s.verOk = myLut != 0 && ver.equals(String.valueOf(myLut));
            }
        } else {
            // 没有 root 也没有 Shizuku 授权时退而求其次：ctl_ver 存在仅用于入口判断，不用于激活逻辑
            File vf = new File(ctlDir(c), "ctl_ver");
            s.alive = vf.isFile();
            s.verOk = s.alive;
        }
        return s;
    }

    /** 读 /proc/<pid>/status 的 Uid 字段：0=root 控制器，2000=shizuku/shell 控制器 */
    static int readProcUid(String pid) {
        try {
            String u = sh("cat /proc/" + pid + "/status 2>/dev/null | grep '^Uid:' | cut -f2", 3000).trim();
            if (u.length() == 0) return -1;
            String[] p = u.split("\\s+");
            return Integer.parseInt(p[0]);
        } catch (Throwable t) {
            return -1;
        }
    }
}