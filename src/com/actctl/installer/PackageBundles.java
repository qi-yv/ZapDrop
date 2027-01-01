package com.actctl.installer;

import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.os.LocaleList;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 安装包合集（APKS / XAPK / APKM / 含 APK 的 ZIP）解析与按本机规格挑选分包。
 * APKS 是 bundletool 的 zip：base.apk 或 base-master.apk + split_config.*.apk；
 * XAPK：manifest.json（split_apks 列文件/id）+ apk；
 * APKM：info.json + base.apk + split_config.*.apk。
 */
final class PackageBundles {
    static final String BUNDLE_EXT = ".bundle";

    private static final Set<String> ABIS = new HashSet<String>();
    private static final Map<String, Integer> DENSITIES = new HashMap<String, Integer>();

    static {
        ABIS.add("arm64_v8a");
        ABIS.add("armeabi_v7a");
        ABIS.add("armeabi");
        ABIS.add("x86");
        ABIS.add("x86_64");
        ABIS.add("mips");
        ABIS.add("mips64");
        ABIS.add("riscv64");
        DENSITIES.put("ldpi", 120);
        DENSITIES.put("mdpi", 160);
        DENSITIES.put("tvdpi", 213);
        DENSITIES.put("hdpi", 240);
        DENSITIES.put("xhdpi", 320);
        DENSITIES.put("xxhdpi", 480);
        DENSITIES.put("xxxhdpi", 640);
    }

    static final class Entry {
        String zipName;
        String fileName;
        long size;
        boolean base;
        String token; // 已识别出的 config token；null 表示普通功能分包（直接保留）
        String module = ""; // bundletool 功能模块名（base-xx / feature-xx），空串代表基础模块
    }

    private PackageBundles() { }

    static boolean isSupportedName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".apk") || n.contains(".apk.") || n.endsWith(".apks") || n.endsWith(".xapk")
                || n.endsWith(".apkm") || n.endsWith(".zip") || n.endsWith(BUNDLE_EXT);
    }

    static boolean isSupportedMime(String type) {
        if (type == null) return false;
        String t = type.toLowerCase(Locale.US);
        return CtlUtil.APK_MIME.equals(t) || "application/octet-stream".equals(t)
                || "application/zip".equals(t) || "application/x-zip-compressed".equals(t)
                || "application/x-apks".equals(t) || "application/vnd.android.bundle".equals(t);
    }

    /** 判断文件是不是分包合集：扩展名命中且是合法 zip；或即便没有扩展名也含 base.apk/base-master.apk */
    static boolean isBundleFile(File f) {
        if (f == null || !f.isFile() || f.length() <= 0) return false;
        String n = f.getName().toLowerCase(Locale.US);
        boolean ext = n.endsWith(".apks") || n.endsWith(".xapk") || n.endsWith(".apkm")
                || n.endsWith(".zip") || n.endsWith(BUNDLE_EXT);
        try {
            ZipFile zf = new ZipFile(f);
            try {
                boolean nestedBase = false;
                boolean marker = false;
                int apkCount = 0;
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    if (ze.isDirectory()) continue;
                    String zn = normalize(ze.getName());
                    String bn = baseName(zn).toLowerCase(Locale.US);
                    if (bn.equals("base.apk") || bn.equals("base-master.apk")) nestedBase = true;
                    if (zn.equalsIgnoreCase("manifest.json") || zn.equalsIgnoreCase("info.json")
                            || zn.equalsIgnoreCase("toc.pb")) marker = true;
                    if (bn.endsWith(".apk")) apkCount++;
                }
                if (nestedBase) return true;
                if (marker && apkCount > 0) return true;
                return ext && apkCount > 0;
            } finally {
                zf.close();
            }
        } catch (Throwable t) {
            return false;
        }
    }

    static File companionBundle(File stagedApk, String token) {
        if (stagedApk == null || token == null) return null;
        File dir = stagedApk.getParentFile();
        return new File(dir, token + BUNDLE_EXT);
    }

    /** 解析合集并挑出本机应安装的 APK 列表：第 0 个一定是 base，其后是适配本机的 split */
    static List<Entry> selectApks(File archive) throws IOException {
        ZipFile zf = new ZipFile(archive);
        try {
            ZipEntry manifestZe = null;
            List<Entry> all = new ArrayList<Entry>();
            Map<String, Entry> byFull = new LinkedHashMap<String, Entry>();
            Map<String, Entry> byBase = new LinkedHashMap<String, Entry>();
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                if (ze.isDirectory()) continue;
                String zn = normalize(ze.getName());
                String low = zn.toLowerCase(Locale.US);
                if (low.startsWith("__macosx/") || low.contains("/._") || low.startsWith(".")) continue;
                String bn = baseName(zn);
                if (low.equals("manifest.json") || low.endsWith("/manifest.json")) manifestZe = ze;
                if (low.endsWith(".apk")) {
                    Entry e = new Entry();
                    e.zipName = ze.getName();
                    e.fileName = bn;
                    e.size = ze.getSize();
                    all.add(e);
                    byFull.put(low, e);
                    byBase.put(bn.toLowerCase(Locale.US), e);
                }
            }
            if (all.isEmpty()) throw new IOException("压缩包里没有 APK 文件");

            Entry base = null;
            List<Entry> candidates = new ArrayList<Entry>();

            // 1) XAPK manifest.json 最准确：split_apks 里 id=base 的是主包，其余按 id 识别 config 类型
            if (manifestZe != null) {
                try {
                    String txt = readEntryText(zf, manifestZe);
                    JSONObject jo = new JSONObject(txt);
                    JSONArray arr = jo.optJSONArray("split_apks");
                    List<Entry> declared = new ArrayList<Entry>();
                    Entry manBase = null;
                    String pkg = jo.optString("package_name", "");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject sp = arr.optJSONObject(i);
                            if (sp == null) continue;
                            String file = sp.optString("file", "");
                            String id = sp.optString("id", "");
                            Entry e = findEntry(byFull, byBase, file);
                            if (e == null) continue;
                            if ("base".equalsIgnoreCase(id)) {
                                manBase = e;
                            } else {
                                String tk = configTokenFromId(id);
                                if (tk != null) e.token = tk;
                                declared.add(e);
                            }
                        }
                    }
                    if (manBase == null && pkg != null && pkg.length() > 0) {
                        Entry e = byBase.get((pkg + ".apk").toLowerCase(Locale.US));
                        if (e != null) manBase = e;
                    }
                    if (manBase != null) {
                        base = manBase;
                        for (Entry e : declared) if (e != base) candidates.add(e);
                    }
                } catch (Throwable t) {
                    // manifest 解析失败不影响按文件名兜底
                }
            }

            // 2) 文件名兜底（APKS / APKM）：base.apk 优先，其次 base-master.apk / base-master 变体
            if (base == null) base = byBase.get("base.apk");
            if (base == null) base = byBase.get("base-master.apk");
            if (base == null) {
                for (Entry e : all) {
                    String bn = e.fileName.toLowerCase(Locale.US);
                    if (bn.startsWith("base-master")) { base = e; break; }
                }
            }
            if (base == null && all.size() == 1) base = all.get(0);
            if (base == null) {
                for (Entry e : all) {
                    String bn = e.fileName.toLowerCase(Locale.US);
                    if (bn.startsWith("split") || bn.startsWith("config") || bn.startsWith("base-")
                            || bn.startsWith("feature-")) continue;
                    base = e;
                    break;
                }
            }
            if (base == null) base = all.get(0);
            base.base = true;

            if (candidates.isEmpty()) {
                for (Entry e : all) if (e != base) candidates.add(e);
            }

            // 3) 识别 split 的 config token，并按模块分组、按本机 ABI / 密度 / 语言筛选
            String deviceAbi = primaryAbi();
            int deviceDpi = deviceDensityDpi();
            List<Locale> deviceLocales = deviceLocales();

            Map<String, List<Entry>> abiMap = new LinkedHashMap<String, List<Entry>>();
            Map<String, List<Entry>> denMap = new LinkedHashMap<String, List<Entry>>();
            Map<String, List<Entry>> langMap = new LinkedHashMap<String, List<Entry>>();
            List<Entry> keep = new ArrayList<Entry>();

            for (Entry e : candidates) {
                if (e.token == null) parseConfigFromName(e);
                if (e.token == null) {
                    keep.add(e); // 功能模块主包 / 普通 split，保留
                    continue;
                }
                String tok = normToken(e.token);
                if (ABIS.contains(tok)) {
                    addToMap(abiMap, moduleKey(e), e);
                } else if (DENSITIES.containsKey(tok) || tok.matches("\\d+dpi")) {
                    addToMap(denMap, moduleKey(e), e);
                } else if (isLanguageToken(tok)) {
                    addToMap(langMap, moduleKey(e), e);
                } else {
                    keep.add(e); // 不认识的 config（SDK/纹理等）保留，避免漏装
                }
            }

            List<Entry> selected = new ArrayList<Entry>();
            // ABI：每个模块只装本机主 ABI；没有主 ABI 时按 SUPPORTED_ABIS 顺序找
            for (Map.Entry<String, List<Entry>> me : abiMap.entrySet()) {
                List<Entry> list = me.getValue();
                Entry pick = null;
                for (Entry e : list) {
                    if (normToken(e.token).equals(deviceAbi)) { pick = e; break; }
                }
                if (pick == null && Build.SUPPORTED_ABIS != null) {
                    for (String abi : Build.SUPPORTED_ABIS) {
                        String na = normToken(abi);
                        for (Entry e : list) {
                            if (normToken(e.token).equals(na)) { pick = e; break; }
                        }
                        if (pick != null) break;
                    }
                }
                if (pick == null) pick = list.get(0);
                selected.add(pick);
            }
            // 密度：每个模块选与设备 densityDpi 最接近的一档（差值相同优先更高档）
            for (Map.Entry<String, List<Entry>> me : denMap.entrySet()) {
                Entry pick = null;
                int bestDiff = Integer.MAX_VALUE;
                int bestDpi = -1;
                for (Entry e : me.getValue()) {
                    int d = densityOf(normToken(e.token));
                    if (d <= 0) continue;
                    int diff = Math.abs(d - deviceDpi);
                    if (diff < bestDiff || (diff == bestDiff && d > bestDpi)) {
                        bestDiff = diff;
                        bestDpi = d;
                        pick = e;
                    }
                }
                if (pick == null) pick = me.getValue().get(0);
                selected.add(pick);
            }
            // 语言：每个模块优先设备语言；都没命中时退回该模块全部语言分包，避免缺资源
            for (Map.Entry<String, List<Entry>> me : langMap.entrySet()) {
                List<Entry> list = me.getValue();
                List<Entry> hits = new ArrayList<Entry>();
                for (Entry e : list) {
                    if (langMatches(normToken(e.token), deviceLocales)) hits.add(e);
                }
                if (hits.isEmpty()) hits.addAll(list);
                selected.addAll(hits);
            }

            List<Entry> out = new ArrayList<Entry>();
            out.add(base);
            out.addAll(keep);
            out.addAll(selected);
            return out;
        } finally {
            zf.close();
        }
    }

    static boolean extractBase(File archive, File outBase) throws IOException {
        List<Entry> list = selectApks(archive);
        if (list.isEmpty()) throw new IOException("合集里找不到主安装包");
        Entry base = list.get(0);
        ZipFile zf = new ZipFile(archive);
        try {
            ZipEntry ze = zf.getEntry(base.zipName);
            if (ze == null) throw new IOException("主安装包条目不存在");
            InputStream in = zf.getInputStream(ze);
            FileOutputStream fo = null;
            try {
                fo = new FileOutputStream(outBase);
                copy(in, fo);
                fo.flush();
            } finally {
                closeQuietly(in);
                closeQuietly(fo);
            }
        } finally {
            zf.close();
        }
        if (!outBase.isFile() || outBase.length() <= 0) throw new IOException("主安装包解压失败");
        try { android.system.Os.chmod(outBase.getAbsolutePath(), 0666); } catch (Throwable t) { }
        return true;
    }

    /** 把合集里指定条目写到输出流（控制器写 PackageInstaller 会话用） */
    static void copyEntry(File archive, String zipName, OutputStream os) throws IOException {
        ZipFile zf = new ZipFile(archive);
        try {
            ZipEntry ze = zf.getEntry(zipName);
            if (ze == null) throw new IOException("缺少分包 " + zipName);
            InputStream in = zf.getInputStream(ze);
            try { copy(in, os); } finally { closeQuietly(in); }
        } finally {
            zf.close();
        }
    }

    static String baseNameOf(Entry e) {
        String n = baseName(e == null ? "" : e.fileName);
        return n.isEmpty() ? "split.apk" : n;
    }

    private static Entry findEntry(Map<String, Entry> byFull, Map<String, Entry> byBase, String file) {
        if (file == null) return null;
        String n = normalize(file).toLowerCase(Locale.US);
        Entry e = byFull.get(n);
        if (e != null) return e;
        return byBase.get(baseName(n));
    }

    private static void addToMap(Map<String, List<Entry>> map, String key, Entry e) {
        List<Entry> l = map.get(key);
        if (l == null) {
            l = new ArrayList<Entry>();
            map.put(key, l);
        }
        l.add(e);
    }

    private static String moduleKey(Entry e) {
        return e == null || e.module == null ? "" : e.module;
    }

    private static String configTokenFromId(String id) {
        if (id == null) return null;
        String s = id.trim().toLowerCase(Locale.US);
        if (s.startsWith("split_config.")) return s.substring("split_config.".length());
        if (s.startsWith("config.")) return s.substring("config.".length());
        // 其它 id（如 split_xxx 功能模块）不当作 config，按普通 split 整体保留
        return null;
    }

    /** 从 split 文件名推模块与 config token：split_config.xxhdpi / config.zh / base-arm64_v8a / feature-xxhdpi */
    private static void parseConfigFromName(Entry e) {
        String s = e.fileName == null ? "" : e.fileName;
        String low = s.toLowerCase(Locale.US);
        if (low.endsWith(".apk")) s = s.substring(0, s.length() - 4);
        low = s.toLowerCase(Locale.US);
        e.module = "";
        if (low.startsWith("split_config.")) { e.token = s.substring("split_config.".length()); return; }
        if (low.startsWith("config.")) { e.token = s.substring("config.".length()); return; }
        int ci = low.indexOf(".config.");
        if (ci >= 0) {
            e.module = s.substring(0, ci);
            e.token = s.substring(ci + ".config.".length());
            return;
        }
        if (low.startsWith("base-")) {
            e.module = "base";
            e.token = s.substring("base-".length());
            return;
        }
        if (low.startsWith("split_")) {
            // split_xxx 是功能模块 split 本身，不是配置分包
            e.token = null;
            return;
        }
        int dash = low.indexOf('-');
        if (dash > 0) {
            e.module = s.substring(0, dash);
            String cfg = s.substring(dash + 1);
            if (cfg.equalsIgnoreCase("master")) e.token = null; // feature-master.apk 属于功能模块主包
            else e.token = cfg;
        }
    }

    private static String normToken(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US).replace('-', '_');
    }

    private static int densityOf(String tok) {
        Integer d = DENSITIES.get(tok);
        if (d != null) return d;
        if (tok.endsWith("dpi")) {
            try { return Integer.parseInt(tok.substring(0, tok.length() - 3)); } catch (Throwable t) { }
        }
        return -1;
    }

    private static boolean isLanguageToken(String tok) {
        if (tok == null) return false;
        if (tok.startsWith("b+")) return true;
        // 只把 2 字母语言（zh / zh_cn / pt_br）当语言分包；3 字母令牌多半是功能模块名，保留更安全
        return tok.matches("[a-z]{2}(_[a-z0-9]{2,4})?");
    }

    private static boolean langMatches(String tok, List<Locale> locales) {
        String t = tok;
        if (t.startsWith("b+")) {
            t = t.substring(2).replace('+', '_');
        }
        int us = t.indexOf('_');
        String tlang = us > 0 ? t.substring(0, us) : t;
        String tregion = us > 0 ? t.substring(us + 1) : "";
        for (Locale loc : locales) {
            if (loc == null) continue;
            String ll = loc.getLanguage() == null ? "" : loc.getLanguage().toLowerCase(Locale.US);
            String lc = loc.getCountry() == null ? "" : loc.getCountry().toLowerCase(Locale.US);
            if (ll.length() == 0) continue;
            if (tlang.equals(ll)) {
                if (tregion.length() == 0) return true;
                if (tregion.equals(lc)) return true;
                // 脚本子标签（zh_hans / zh_hant）无法仅靠 Locale 精确比对，按同语言放行
                if (tregion.length() >= 4) return true;
            }
        }
        return false;
    }

    private static String primaryAbi() {
        try {
            if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
                return normToken(Build.SUPPORTED_ABIS[0]);
            }
        } catch (Throwable t) { }
        return "";
    }

    private static int deviceDensityDpi() {
        try {
            Configuration c = Resources.getSystem().getConfiguration();
            int d = c.densityDpi;
            if (d > 0) return d;
        } catch (Throwable t) { }
        return 480;
    }

    private static List<Locale> deviceLocales() {
        List<Locale> out = new ArrayList<Locale>();
        try {
            LocaleList ll = Resources.getSystem().getConfiguration().getLocales();
            for (int i = 0; i < ll.size(); i++) {
                Locale l = ll.get(i);
                if (l != null) out.add(l);
            }
        } catch (Throwable t) { }
        if (out.isEmpty()) {
            try { out.add(Locale.getDefault()); } catch (Throwable t) { }
        }
        return out;
    }

    private static String readEntryText(ZipFile zf, ZipEntry ze) throws IOException {
        InputStream in = zf.getInputStream(ze);
        try {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            copy(in, bo);
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            closeQuietly(in);
        }
    }

    private static String normalize(String s) {
        if (s == null) return "";
        s = s.replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        return s;
    }

    private static String baseName(String path) {
        if (path == null) return "";
        int i = path.lastIndexOf('/');
        return i >= 0 ? path.substring(i + 1) : path;
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[262144];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) try { c.close(); } catch (Throwable t) { }
    }
}
