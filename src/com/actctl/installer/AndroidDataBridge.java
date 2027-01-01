package com.actctl.installer;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v13.77：自动把 Android/data 里各应用下载的更新安装包镜像到系统文件选择器可见的
 * /storage/emulated/0/Download/AndroidData 下。
 *
 * 背景：Android 11+ 的 DocumentsUI（系统文件选择器/文件管理）不允许进入 Android/data，
 * 但很多应用把更新包下载在那里。ZapDrop 不新增页面和控件，只在用户点原有「选择安装包」时，
 * 用 Root / Shizuku 通道自动扫描并同步这些安装包，然后直接打开系统选择器，用户像平时一样选包安装。
 * 安装完成后「自动清理安装包」会同时清理镜像副本和 Android/data 里的原文件。
 */
final class AndroidDataBridge {
    static final String DATA_ROOT = "/storage/emulated/0/Android/data";
    static final String MIRROR_ROOT = "/storage/emulated/0/Download/AndroidData";
    private static final int MAX_FILES = 120;
    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile long lastSyncAt = 0L;

    interface Callback {
        void onDone(SyncResult r);
    }

    static final class SyncResult {
        boolean ok;
        int total;
        int copied;
        String error;
    }

    private AndroidDataBridge() { }

    /** 生成与原路径等价的镜像路径；不在 Android/data 下则返回 null */
    static String mirrorPathOf(String original) {
        if (original == null) return null;
        if (!original.startsWith(DATA_ROOT + "/")) return null;
        return MIRROR_ROOT + original.substring(DATA_ROOT.length());
    }

    static boolean isMirrorPath(String path) {
        return path != null && path.startsWith(MIRROR_ROOT + "/");
    }

    static void sync(final Context ctx, final Callback cb) {
        final Context app = ctx == null ? null : ctx.getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                SyncResult r;
                synchronized (LOCK) {
                    r = syncNow(app);
                }
                final SyncResult fr = r;
                if (cb != null) {
                    MAIN.post(new Runnable() {
                        public void run() {
                            cb.onDone(fr);
                        }
                    });
                }
            }
        }, "zapdrop-data-sync").start();
    }

    /** 界面回到前台时低频预热，提前把 Android/data 的新包镜像出来 */
    static void syncIfStale(Context ctx, long minIntervalMs) {
        long now = System.currentTimeMillis();
        if (now - lastSyncAt < minIntervalMs) return;
        lastSyncAt = now;
        sync(ctx, null);
    }

    private static SyncResult syncNow(Context ctx) {
        SyncResult r = new SyncResult();
        try {
            String script = "DATA='" + DATA_ROOT + "'\n"
                    + "DST='" + MIRROR_ROOT + "'\n"
                    + "mkdir -p \"$DST\" || { echo 'E|mkdir'; exit 0; }\n"
                    + "LIST=/data/local/tmp/.zd_sync_list\n"
                    + "find \"$DATA\" -path \"$DATA/com.actctl.installer\" -prune -o -type f "
                    + "\\( -iname '*.apk' -o -iname '*.apks' -o -iname '*.xapk' -o -iname '*.apkm' \\) "
                    + "-exec stat -c '%Y|%s|%n' {} + 2>/dev/null | sort -t'|' -k1,1nr | head -n " + MAX_FILES + " > \"$LIST\"\n"
                    + "total=0\n"
                    + "copied=0\n"
                    + "while IFS='|' read -r mt sz src; do\n"
                    + "  [ -n \"$src\" ] || continue\n"
                    + "  case \"$src\" in \"$DATA\"/*) ;; *) continue;; esac\n"
                    + "  rel=\"${src#$DATA/}\"\n"
                    + "  case \"$rel\" in *..*) continue;; esac\n"
                    + "  out=\"$DST/$rel\"\n"
                    + "  dir=$(dirname \"$out\")\n"
                    + "  mkdir -p \"$dir\" 2>/dev/null || continue\n"
                    + "  total=$((total+1))\n"
                    + "  osz=$(stat -c %s \"$out\" 2>/dev/null)\n"
                    + "  if [ \"$osz\" != \"$sz\" ]; then\n"
                    + "    tmp=\"$dir/.zd_$$.tmp\"\n"
                    + "    if cp -f \"$src\" \"$tmp\" 2>/dev/null; then\n"
                    + "      chmod 0666 \"$tmp\" 2>/dev/null || true\n"
                    + "      if mv -f \"$tmp\" \"$out\" 2>/dev/null; then copied=$((copied+1)); else rm -f \"$tmp\" 2>/dev/null; fi\n"
                    + "    else rm -f \"$tmp\" 2>/dev/null; fi\n"
                    + "  fi\n"
                    + "done < \"$LIST\"\n"
                    + "rm -f \"$LIST\" 2>/dev/null\n"
                    + "find \"$DST\" -type f \\( -iname '*.apk' -o -iname '*.apks' -o -iname '*.xapk' -o -iname '*.apkm' \\) 2>/dev/null "
                    + "| while IFS= read -r f; do rel=\"${f#$DST/}\"; [ -e \"$DATA/$rel\" ] || rm -f \"$f\" 2>/dev/null; done\n"
                    + "find \"$DST\" -mindepth 1 -type d -empty -delete 2>/dev/null\n"
                    + "echo \"S|$total|$copied\"\n";
            String out = CtlUtil.sh(script, 12000L);
            if (out == null) {
                r.error = "无返回";
                return r;
            }
            if (out.trim().startsWith("sh err:")) {
                r.error = out.trim();
                return r;
            }
            Matcher m = Pattern.compile("S\\|(\\d+)\\|(\\d+)").matcher(out);
            if (m.find()) {
                r.ok = true;
                r.total = parseInt(m.group(1));
                r.copied = parseInt(m.group(2));
            } else {
                r.error = out.trim();
            }
        } catch (Throwable t) {
            r.error = String.valueOf(t);
        }
        try {
            IslandOverlay.note(ctx, "autodata sync ok=" + r.ok + " total=" + r.total
                    + " copied=" + r.copied + (r.error == null ? "" : " err=" + r.error));
        } catch (Throwable ignored) { }
        return r;
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s); } catch (Throwable t) { return 0; }
    }

    /** 删除镜像副本对应的 Android/data 原安装包（App 进程看不到该目录，必须走 shell 判断） */
    static void cleanupMirrorSource(Context ctx, String mirrorPath) {
        if (ctx == null || !isMirrorPath(mirrorPath)) return;
        String rel = mirrorPath.substring(MIRROR_ROOT.length() + 1);
        if (rel.length() == 0 || rel.indexOf("..") >= 0) return;
        String orig = DATA_ROOT + "/" + rel;
        try {
            String q = "'" + orig.replace("'", "'\\''") + "'";
            CtlUtil.sh("rm -f -- " + q, 5000);
            boolean gone = !shellExists(orig);
            if (!gone) {
                CtlUtil.sh("rm -rf -- " + q, 5000);
                gone = !shellExists(orig);
            }
            IslandOverlay.note(ctx, "cleanup mirror original " + gone + " " + orig);
        } catch (Throwable t) {
            IslandOverlay.note(ctx, "cleanup mirror original err " + t);
        }
    }

    /** 通过 Root / Shizuku 通道确认文件是否存在（用于 App 无法 stat 的 Android/data） */
    static boolean shellExists(String path) {
        try {
            String q = "'" + (path == null ? "" : path.replace("'", "'\\''")) + "'";
            String out = CtlUtil.sh("[ -e " + q + " ] && echo Y || echo N", 5000L);
            if (out == null) return true;
            out = out.trim();
            if (out.endsWith("Y")) return true;
            if (out.endsWith("N")) return false;
            return true;
        } catch (Throwable t) {
            return true;
        }
    }
}
