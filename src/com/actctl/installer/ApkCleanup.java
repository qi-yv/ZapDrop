package com.actctl.installer;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * v13.40：自动清理安装包。
 * 用户在「选择 APK 安装」里选中的原始安装包（如 Download/xxx.apk）在暂存复制时记下来源 URI，
 * 安装成功后如果主页开关「自动清理安装包」开启（默认开启），就删除原始安装包释放空间。
 * v13.64：修复 DownloadsProvider 的 msf: 文档 URI 与部分文件管理器 URI 解析失败导致原包不删的问题：
 *  - 暂存时尽量解析并缓存真实路径（查询 _data / /proc/self/fd 软链）
 *  - 清理时再解析一次，msf/home 文档 id 回查 MediaStore Downloads（应用内失败则借用 root/Shizuku 通道查询）
 *  - 仍然解析不到时，仅对下载目录文档按唯一显示文件名兜底
 * 删除方式：先尝试 ContentResolver.delete，不行再用解析出的共享存储路径 rm；失败只记录日志，不影响安装结果。
 */
final class ApkCleanup {
    private static final String PREFS = "launcher_ui";
    private static final String KEY = "autoCleanApk";
    private static final Map<String, String> SOURCES = new HashMap<String, String>();
    /** 暂存文件 → 原始安装包在共享存储里的真实路径（尽量在暂存阶段拿到） */
    private static final Map<String, String> PATHS = new HashMap<String, String>();
    /** 暂存文件 → 用户选中的原始显示文件名（DocumentsUI 显示名，如 AntSpa.apk） */
    private static final Map<String, String> NAMES = new HashMap<String, String>();

    private ApkCleanup() { }

    /** 暂存复制前记下原始安装包的来源 URI；key 是暂存文件绝对路径 */
    static void remember(Context ctx, File staged, Uri source) {
        if (staged == null || source == null) return;
        String key = staged.getAbsolutePath();
        synchronized (SOURCES) {
            SOURCES.put(key, source.toString());
        }
        // 此时 URI 读授权仍然有效，尽量先把真实路径解析出来缓存，避免安装完成后授权失效
        String local = null;
        try { local = resolvePath(ctx, source, false, null); } catch (Throwable t) { }
        if (local != null && local.startsWith("/")) {
            synchronized (PATHS) {
                PATHS.put(key, local);
            }
        }
    }

    /** 控制器把原始包转存到 inDir 后，把原始安装包路径/URI 补记到暂存文件上（v13.66） */
    static void rememberPath(File staged, String localPath) {
        if (staged == null || localPath == null) return;
        String p = localPath.trim();
        if (!isSharedPath(p)) return;
        String key = staged.getAbsolutePath();
        synchronized (PATHS) {
            PATHS.put(key, p);
        }
        synchronized (SOURCES) {
            if (SOURCES.get(key) == null) SOURCES.put(key, "file://" + p);
        }
    }

    /** 记下原始显示文件名，供知微引擎核对「恶意落地文件名」名单（暂存文件名是随机 token） */
    static void rememberName(File staged, String displayName) {
        if (staged == null || displayName == null || displayName.length() == 0) return;
        synchronized (NAMES) {
            NAMES.put(staged.getAbsolutePath(), displayName);
        }
    }

    static String originalName(File staged) {
        if (staged == null) return null;
        synchronized (NAMES) {
            return NAMES.get(staged.getAbsolutePath());
        }
    }

    /** 暂存文件对应的原始来源 URI（用于识别是否由官方应用商店直接转交安装） */
    static String originalUri(File staged) {
        if (staged == null) return null;
        synchronized (SOURCES) {
            return SOURCES.get(staged.getAbsolutePath());
        }
    }

    static void forget(File staged) {
        if (staged == null) return;
        String key = staged.getAbsolutePath();
        synchronized (SOURCES) {
            SOURCES.remove(key);
        }
        synchronized (PATHS) {
            PATHS.remove(key);
        }
        synchronized (NAMES) {
            NAMES.remove(key);
        }
    }

    static boolean enabled(Context ctx) {
        if (ctx == null) return true;
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return p.getBoolean(KEY, true);
        } catch (Throwable t) {
            return true;
        }
    }

    static void setEnabled(Context ctx, boolean on) {
        if (ctx == null) return;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY, on).apply();
        } catch (Throwable t) { }
    }

    /**
     * 安装成功后调用：删除本次安装对应的原始 APK。
     * @return true 表示原始安装包已删除（或本来就不在共享存储里，无需清理）
     */
    static boolean cleanupOriginal(Context ctx, File staged) {
        if (ctx == null || staged == null) return false;
        String key = staged.getAbsolutePath();
        String src;
        synchronized (SOURCES) {
            src = SOURCES.remove(key);
        }
        String cachedPath;
        synchronized (PATHS) {
            cachedPath = PATHS.remove(key);
        }
        String dispName;
        synchronized (NAMES) {
            dispName = NAMES.get(key);
        }
        if (src == null || src.length() == 0) return false;
        Uri uri = null;
        try { uri = Uri.parse(src); } catch (Throwable t) { }
        if (uri == null) return false;

        ContentResolver cr = ctx.getContentResolver();
        boolean done = false;
        String how = "";
        String prePath = null;
        try {
            if ("file".equals(uri.getScheme())) {
                prePath = uri.getPath();
            } else {
                String doc = extractDocumentId(uri);
                if (doc != null && doc.startsWith("primary:")) {
                    String rel = doc.substring("primary:".length());
                    if (rel.length() > 0) prePath = "/storage/emulated/0/" + rel;
                }
            }
        } catch (Throwable t) { }
        try {
            int n = cr.delete(uri, null, null);
            if (n > 0) { done = true; how = "resolver:" + n; }
        } catch (Throwable t) {
            IslandOverlay.note(ctx, "cleanup resolver fail " + src + " " + t);
        }

        String path = null;
        if (!done) {
            try { path = resolvePath(ctx, uri, true, dispName); } catch (Throwable t) { path = null; }
            if (!isSafeToDelete(path, staged)) {
                if (isSafeToDelete(cachedPath, staged)) path = cachedPath;
                else path = null;
            }
            if (path == null) {
                // 下载目录文档 URI 的最后兜底：目录内唯一同名文件
                try {
                    String docId = extractDocumentId(uri);
                    boolean downloadDoc = (uri.toString().contains("downloads.documents"))
                            || (docId != null && (docId.startsWith("msf:") || docId.startsWith("home:")));
                    if (downloadDoc && dispName != null && dispName.length() > 0) {
                        path = findUniqueInDownloadDir(dispName);
                    }
                } catch (Throwable t) { }
            }
            if (isSafeToDelete(path, staged)) {
                File orig = new File(path);
                boolean dataPath = isAndroidDataPath(path);
                if (!dataPath && !orig.exists()) {
                    done = true; how = "already-gone";
                } else {
                    // 共享存储普通路径：App 进程可直接删就先删
                    if (!dataPath) {
                        try {
                            if (orig.delete()) { done = true; how = "file"; }
                        } catch (Throwable t) { }
                    }
                    if (!done) {
                        try {
                            String q = shellQuote(path);
                            CtlUtil.sh("rm -f -- " + q, 5000);
                            // v13.77：Android/data 对 App 进程不可 stat，必须用 shell 通道确认是否真的删掉，
                            // 否则 !orig.exists() 恒为 true，会误判成 already-gone 而不删原包
                            boolean gone = dataPath ? !shellExists(path) : !orig.exists();
                            if (gone) { done = true; how = "shell"; }
                        } catch (Throwable t) { }
                    }
                    if (!done) {
                        // 某些文件管理器把文件放在子目录，root 通道仍失败时再用 -rf 删单文件
                        try {
                            String q = shellQuote(path);
                            CtlUtil.sh("rm -rf -- " + q, 5000);
                            boolean gone = dataPath ? !shellExists(path) : !orig.exists();
                            if (gone) { done = true; how = "shell-rf"; }
                        } catch (Throwable t) { }
                    }
                }
            }
        }
        IslandOverlay.note(ctx, "cleanup original " + done + " (" + how + ") " + src
                + (path == null ? "" : " -> " + path));
        return done;
    }

    /** 通过 Root / Shizuku 通道确认文件是否存在（App 进程无法 stat Android/data） */
    private static boolean shellExists(String path) {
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

    private static boolean isAndroidDataPath(String path) {
        return path != null && (path.startsWith("/storage/emulated/0/Android/data/")
                || path.startsWith("/sdcard/Android/data/"));
    }

    /** 只允许删除共享存储里的文件，且不能碰我们自己的暂存目录 */
    private static boolean isSafeToDelete(String path, File staged) {
        if (path == null || path.length() == 0) return false;
        if (!path.startsWith("/storage/") && !path.startsWith("/sdcard/")) return false;
        String stagedPath = staged.getAbsolutePath();
        if (stagedPath != null && stagedPath.equals(path)) return false;
        if (path.contains("/Android/data/" + "com.actctl.installer/")) return false;
        if (path.contains("/files/ctl/in/")) return false;
        return true;
    }

    /** 把 DocumentsUI / MediaStore / 文件管理器的 content URI 尽量还原成共享存储路径 */
    private static String resolvePath(Context ctx, Uri uri, boolean allowShell, String displayName) {
        if (uri == null) return null;
        String scheme = uri.getScheme();
        if ("file".equals(scheme)) {
            String p = uri.getPath();
            return (p != null && p.length() > 0) ? p : null;
        }
        String authority = uri.getAuthority() == null ? "" : uri.getAuthority();
        String doc = extractDocumentId(uri);
        long msfId = -1;
        if (doc != null) {
            if (doc.startsWith("raw:")) {
                String p = doc.substring(4);
                if (isSharedPath(p)) return p;
            }
            if (doc.startsWith("primary:")) {
                String rel = doc.substring("primary:".length());
                if (rel.length() > 0) return "/storage/emulated/0/" + rel;
            }
            int colon = doc.indexOf(':');
            if (colon > 0) {
                String vol = doc.substring(0, colon);
                String rel = doc.substring(colon + 1);
                if ("msf".equalsIgnoreCase(vol) || "home".equalsIgnoreCase(vol)) {
                    // msf:123 / home:123 走 MediaStore Downloads 查 _data
                    String num = rel;
                    int slash = num.indexOf('/');
                    if (slash > 0) num = num.substring(0, slash);
                    try { msfId = Long.parseLong(num); } catch (Throwable t) { msfId = -1; }
                } else if (vol.length() > 0 && rel.length() > 0) {
                    // SD 卡卷：1234-ABCD:Download/foo.apk
                    String p = "/storage/" + vol + "/" + rel;
                    if (isSharedPath(p)) return p;
                }
            }
        }

        // 1) 应用内查 MediaStore Downloads（msf/home 文档 id）
        if (msfId >= 0) {
            String p = queryMediaStoreById(ctx, msfId);
            if (p != null) return p;
        }

        // 2) 尝试查询 URI 自身的 _data（部分文件管理器 / 下载 Provider 支持）
        String direct = queryDataColumn(ctx, uri);
        if (direct != null) return direct;

        // 3) 路径里直接带着共享存储路径（某些文件管理器 content://.../storage/emulated/0/...）
        String enc = uri.getEncodedPath();
        if (enc != null) {
            String dec = enc;
            try { dec = Uri.decode(enc); } catch (Throwable t) { }
            int si = dec.indexOf("/storage/");
            if (si < 0) si = dec.indexOf("/sdcard/");
            if (si >= 0) {
                String p = dec.substring(si);
                int q = p.indexOf('?');
                if (q > 0) p = p.substring(0, q);
                if (p.length() > 1 && new File(p).isFile()) return p;
            }
        }

        // 4) Linux fd 软链：ContentProvider 打开真实文件时会暴露共享存储路径（此时授权仍有效）
        String fdp = resolveByFd(ctx, uri);
        if (fdp != null) return fdp;

        if (!allowShell) return null;

        // 5) 控制器通道（root / Shizuku）代查 MediaStore Downloads
        if (msfId >= 0) {
            String p = queryMediaStoreByIdShell(msfId);
            if (p != null) return p;
        }

        // 6) 控制器通道（通常 root 可读）查询原 URI 的 _data 列
        try {
            String out = CtlUtil.sh("content query --uri " + shellQuote(uri.toString())
                    + " --projection _data", 4500);
            String p = parseDataFromContentQuery(out);
            if (p != null) return p;
        } catch (Throwable t) { }

        return null;
    }

    private static String extractDocumentId(Uri uri) {
        if (uri == null) return null;
        String enc = uri.getEncodedPath();
        if (enc == null) return null;
        int di = enc.indexOf("/document/");
        String raw;
        if (di >= 0) {
            raw = enc.substring(di + "/document/".length());
            int slash = raw.indexOf('/');
            // 仅取 document 段的 id（/document/<id>/... 后面的 children 之类不是 id 的一部分）
            if (slash >= 0) {
                String tail = raw.substring(slash + 1);
                if (tail.startsWith("children") || tail.startsWith("document")) raw = raw.substring(0, slash);
            }
        } else {
            raw = uri.getLastPathSegment();
        }
        if (raw == null) return null;
        try { raw = Uri.decode(raw); } catch (Throwable t) { }
        return raw;
    }

    private static String queryMediaStoreById(Context ctx, long id) {
        if (ctx == null || id < 0) return null;
        Uri[] uris = new Uri[]{
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                MediaStore.Files.getContentUri("external")
        };
        for (int i = 0; i < uris.length; i++) {
            Cursor c = null;
            try {
                c = ctx.getContentResolver().query(uris[i],
                        new String[]{MediaStore.MediaColumns.DATA},
                        "_id=?", new String[]{String.valueOf(id)}, null);
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(MediaStore.MediaColumns.DATA);
                    if (idx >= 0 && !c.isNull(idx)) {
                        String p = c.getString(idx);
                        if (isSharedPath(p)) return p;
                    }
                }
            } catch (Throwable t) {
            } finally {
                if (c != null) try { c.close(); } catch (Throwable t) { }
            }
        }
        return null;
    }

    private static String queryMediaStoreByIdShell(long id) {
        if (id < 0) return null;
        try {
            String out = CtlUtil.sh("content query --uri content://media/external/downloads"
                    + " --projection _data --where " + shellQuote("_id=" + id), 5000);
            String p = parseDataFromContentQuery(out);
            if (p != null) return p;
        } catch (Throwable t) { }
        try {
            String out = CtlUtil.sh("content query --uri content://media/external/file"
                    + " --projection _data --where " + shellQuote("_id=" + id), 5000);
            return parseDataFromContentQuery(out);
        } catch (Throwable t) { }
        return null;
    }

    private static String queryDataColumn(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return null;
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri, new String[]{"_data"}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex("_data");
                if (idx >= 0 && !c.isNull(idx)) {
                    String p = c.getString(idx);
                    if (isSharedPath(p)) return p;
                }
            }
        } catch (Throwable t) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable t) { }
        }
        return null;
    }

    private static String resolveByFd(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return null;
        ParcelFileDescriptor pfd = null;
        try {
            pfd = ctx.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) return null;
            String link = Os.readlink("/proc/self/fd/" + pfd.getFd());
            if (link == null || link.length() == 0 || link.endsWith(" (deleted)")) return null;
            String p = link;
            if (p.startsWith("/mnt/user/0/")) {
                p = p.substring("/mnt/user/0".length());
                if (p.startsWith("/emulated/")) p = "/storage" + p;
            } else if (p.startsWith("/data/media/0/")) {
                p = "/storage/emulated/0/" + p.substring("/data/media/0/".length());
            } else if (p.startsWith("/mnt/runtime/")) {
                int si = p.indexOf("/storage/");
                if (si >= 0) p = p.substring(si);
            }
            if (isSharedPath(p)) return p;
        } catch (Throwable t) {
        } finally {
            if (pfd != null) try { pfd.close(); } catch (Throwable t) { }
        }
        return null;
    }

    private static String parseDataFromContentQuery(String out) {
        if (out == null) return null;
        int from = 0;
        while (true) {
            int i = out.indexOf("_data=", from);
            if (i < 0) return null;
            int start = i + "_data=".length();
            int end = out.indexOf('\n', start);
            String v = (end < 0 ? out.substring(start) : out.substring(start, end)).trim();
            if (v.startsWith("_data=")) break;
            if (isSharedPath(v)) return v;
            from = start;
        }
        return null;
    }

    private static boolean isSharedPath(String p) {
        if (p == null) return false;
        p = p.trim();
        return (p.startsWith("/storage/") || p.startsWith("/sdcard/")) && p.length() > 9;
    }

    private static String shellQuote(String s) {
        return "'" + (s == null ? "" : s.replace("'", "'\\''")) + "'";
    }

    /** 下载目录唯一同名文件兜底（仅用于 downloads 文档 URI 无法解析出路径时） */
    private static String findUniqueInDownloadDir(String name) {
        if (name == null || name.length() == 0 || name.indexOf('/') >= 0) return null;
        File root = new File("/storage/emulated/0/Download");
        if (!root.isDirectory()) return null;
        List<String> hits = new ArrayList<String>();
        List<File> queue = new ArrayList<File>();
        List<Integer> depths = new ArrayList<Integer>();
        queue.add(root);
        depths.add(0);
        int visited = 0;
        while (!queue.isEmpty() && visited < 4000 && hits.size() <= 1) {
            File cur = queue.remove(0);
            int depth = depths.remove(0);
            visited++;
            File[] children = cur.listFiles();
            if (children == null) continue;
            for (int i = 0; i < children.length; i++) {
                File f = children[i];
                if (f.isDirectory()) {
                    if (depth < 4 && !f.getName().startsWith(".")) {
                        queue.add(f);
                        depths.add(depth + 1);
                    }
                } else if (name.equals(f.getName())) {
                    hits.add(f.getAbsolutePath());
                    if (hits.size() > 1) break;
                }
            }
        }
        return hits.size() == 1 ? hits.get(0) : null;
    }
}
