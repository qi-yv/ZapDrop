package com.actctl.installer;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * v13.41/v13.42：用「知微安全 zhiwei-security v1.11.0（2026-12-04）」的国内查杀逻辑替换 Hypatia 哈希库。
 * v13.42 继续从官方源码/安装包移植：
 * 1) 知微 VirusDb：恶意包名 / 恶意包名前缀 / 恶意落地文件名（原始文件名）/ 恶意签名 MD5 / 恶意应用名关键词；
 * 2) 知微风险应用名单（广告木马 / 猎手家族）；
 * 3) 知微权限评分：18 项危险权限权重 + 5 组锁机/验证码窃取/间谍组合，白名单（416 个主流应用与游戏 + 19 个厂商前缀，可开关）豁免；
 * 4) 知微 LovelaceAV：sha256.lst 整包哈希 + rules.txt 字符串规则 + C2 失联指标；
 * 5) 特征库播种到 filesDir/zhiwei，支持从知微仓库在线更新（rules.txt / sha256.lst）。
 * 纯权限评分最高只判高风险，不会单独判病毒，避免把申请权限多的正常应用一棍子打死。
 */
final class ZhiweiScanner {
    private static final String TAG = "ActCtlZhiwei";
    private static final String DIR_NAME = "zhiwei";
    private static final String FILE_HASH = "sha256.lst";
    private static final String FILE_RULES = "rules.txt";
    // assets 根目录平铺文件名（aapt2 在 Windows 下不会给子目录生成反斜杠 entry）
    private static final String ASSET_HASH = "zhiwei_sha256.lst";
    private static final String ASSET_RULES = "zhiwei_rules.txt";
    private static final String PREFS = "launcher_ui";
    private static final String REPO_BASE_JS = "https://cdn.jsdelivr.net/gh/mingxiozsg-star/zhiwei-security@master/app/src/main/assets/avdb/";
    private static final String REPO_BASE_RAW = "https://raw.githubusercontent.com/mingxiozsg-star/zhiwei-security/master/app/src/main/assets/avdb/";
    private static final int MAX_DB_BYTES = 2 * 1024 * 1024;

    private static final Object LOAD_LOCK = new Object();
    private static boolean loaded = false;
    private static final Map<String, String[]> HASH_DB = new HashMap<String, String[]>(); // sha256 -> {family, severity}
    private static final List<Rule> RULES = new ArrayList<Rule>();
    private static String loadNote = "未加载";

    private static final class Rule {
        final String name;
        final String severity;
        final boolean matchAll;
        final String[] patterns;

        Rule(String name, String severity, boolean matchAll, String[] patterns) {
            this.name = name;
            this.severity = severity;
            this.matchAll = matchAll;
            this.patterns = patterns;
        }
    }

    static final class LocalResult {
        boolean ready = true;
        boolean hit = false;
        boolean virus = false;   // 精确病毒判定（黑名单/关键词/签名/SUPER 规则）；纯权限/普通 HIGH 规则不算
        int level = CloudScan.LEVEL_SAFE;
        String text = "";
        int score = 0;
        int bestLevel = 0;
        int bestScore = 0;
        final List<String> reasons = new ArrayList<String>();
        String hash;      // sha256
        String hashType;  // 命中类型（包名/关键词/权限/Av 规则/SHA256）
        long scanMs = 0;
        String error = null;
    }

    private ZhiweiScanner() { }

    static String dbNote(Context ctx) {
        ensureLoaded(ctx);
        return "知微安全 v1.11.0 · 规则 " + RULES.size() + " 条 · 哈希 " + HASH_DB.size() + " 条";
    }

    static String dbNote() {
        ensureLoaded(null);
        return loadNote;
    }

    private static boolean whitelistEnabled(Context ctx) {
        if (ctx == null) return true;
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return p.getBoolean("builtinWhitelist", true);
        } catch (Throwable t) {
            return true;
        }
    }

    private static File dbDir(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getFilesDir(), DIR_NAME);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /** 首启把内置特征库从 assets 播种到 filesDir/zhiwei（不覆盖已更新/用户已有的库） */
    private static void seedIfMissing(Context ctx, File dir, String name, String assetName) {
        try {
            File out = new File(dir, name);
            if (out.exists() && out.length() > 0) return;
            AssetManager am = ctx.getApplicationContext().getAssets();
            InputStream in = am.open(assetName);
            try {
                FileOutputStream fo = new FileOutputStream(out);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
                    fo.flush();
                } finally {
                    try { fo.close(); } catch (Throwable t) { }
                }
            } finally {
                try { in.close(); } catch (Throwable t) { }
            }
        } catch (Throwable t) {
            Log.w(TAG, "seed " + name + " fail", t);
        }
    }

    private static void ensureLoaded(Context ctx) {
        synchronized (LOAD_LOCK) {
            if (ctx == null) { loadNote = "等待初始化"; return; }
            if (loaded) return;
            loaded = true;
            HASH_DB.clear();
            RULES.clear();
            File dir = dbDir(ctx);
            seedIfMissing(ctx, dir, FILE_HASH, ASSET_HASH);
            seedIfMissing(ctx, dir, FILE_RULES, ASSET_RULES);
            boolean okHash = loadHashFile(new File(dir, FILE_HASH));
            boolean okRules = loadRuleFile(new File(dir, FILE_RULES));
            // filesDir 文件异常/为空时回退 assets
            if (!okHash) {
                try {
                    AssetManager am = ctx.getApplicationContext().getAssets();
                    InputStream in = am.open(ASSET_HASH);
                    try { loadHash(in); okHash = true; } finally { try { in.close(); } catch (Throwable t) { } }
                } catch (Throwable t) { Log.w(TAG, "read asset hash fail", t); }
            }
            if (!okRules) {
                try {
                    AssetManager am = ctx.getApplicationContext().getAssets();
                    InputStream in = am.open(ASSET_RULES);
                    try { loadRules(in); okRules = true; } finally { try { in.close(); } catch (Throwable t) { } }
                } catch (Throwable t) { Log.w(TAG, "read asset rules fail", t); }
            }
            loadNote = "规则 " + RULES.size() + " 条，哈希 " + HASH_DB.size() + " 条";
            Log.d(TAG, "loaded " + loadNote);
        }
    }

    private static boolean loadHashFile(File f) {
        if (f == null || !f.isFile() || f.length() == 0) return false;
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            loadHash(in);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "read sha256.lst fail", t);
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable t) { }
        }
    }

    private static boolean loadRuleFile(File f) {
        if (f == null || !f.isFile() || f.length() == 0) return false;
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            loadRules(in);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "read rules.txt fail", t);
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable t) { }
        }
    }

    private static void loadHash(InputStream in) throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.length() == 0 || line.startsWith("#")) continue;
                String[] p = line.split("\\|");
                if (p.length >= 3 && p[0].trim().length() == 64) {
                    HASH_DB.put(p[0].trim().toLowerCase(), new String[]{p[1].trim(), p[2].trim().toUpperCase()});
                }
            }
        } finally {
            try { br.close(); } catch (Throwable t) { }
        }
    }

    private static void loadRules(InputStream in) throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.length() == 0 || line.startsWith("#")) continue;
                String[] p = line.split("\\|");
                if (p.length >= 4) {
                    String[] pats = p[3].split(";");
                    List<String> list = new ArrayList<String>();
                    for (String s : pats) {
                        s = s.trim();
                        if (s.length() > 0) list.add(s);
                    }
                    if (list.size() > 0) {
                        RULES.add(new Rule(p[0].trim(), p[1].trim().toUpperCase(),
                                "all".equalsIgnoreCase(p[2].trim()), list.toArray(new String[0])));
                    }
                }
            }
        } finally {
            try { br.close(); } catch (Throwable t) { }
        }
    }

    private static void reload(Context ctx) {
        synchronized (LOAD_LOCK) {
            loaded = false;
        }
        ensureLoaded(ctx);
    }

    /**
     * 在线更新知微规则库（移植自 LocalAvScannerManager.updateDb / Prefs.avdbUrl 思路）。
     * 默认从知微仓库的 assets/avdb 拉取 rules.txt + sha256.lst，依次尝试 jsDelivr / GitHub Raw 镜像；
     * 成功写入 filesDir/zhiwei 并热加载，失败保留旧库不影响离线查杀。
     */
    static String updateDb(Context ctx) {
        if (ctx == null) return "规则库更新失败：上下文为空";
        ensureLoaded(ctx);
        File dir = dbDir(ctx);
        boolean any = false;
        String err = "";
        String[][] files = {
                {FILE_RULES, "rules.txt"},
                {FILE_HASH, "sha256.lst"}
        };
        for (String[] item : files) {
            String name = item[0];
            String remote = item[1];
            String text = null;
            String[] bases = {REPO_BASE_JS, REPO_BASE_RAW};
            for (String base : bases) {
                try {
                    String t = fetchText(base + remote, 2500, 3000);
                    if (t != null && validDbText(name, t)) { text = t; break; }
                } catch (Throwable t) {
                    Log.w(TAG, "update db mirror fail " + base + remote, t);
                }
            }
            if (text == null) {
                if (err.length() == 0) err = "网络不可用或镜像无法访问";
                continue;
            }
            try {
                File tmp = new File(dir, name + ".tmp");
                FileOutputStream fo = new FileOutputStream(tmp);
                try { fo.write(text.getBytes(StandardCharsets.UTF_8)); fo.flush(); } finally { try { fo.close(); } catch (Throwable t) { } }
                File out = new File(dir, name);
                if (out.exists()) out.delete();
                if (!tmp.renameTo(out)) {
                    // 少数文件系统 rename 覆盖失败，退回复制
                    FileOutputStream fo2 = new FileOutputStream(out);
                    try { fo2.write(text.getBytes(StandardCharsets.UTF_8)); fo2.flush(); } finally { try { fo2.close(); } catch (Throwable t) { } }
                    tmp.delete();
                }
                any = true;
            } catch (Throwable t) {
                Log.w(TAG, "write db fail " + name, t);
            }
        }
        if (!any) return "规则库更新失败：" + (err.length() == 0 ? "无有效数据" : err);
        reload(ctx);
        return "知微规则库已更新：规则 " + RULES.size() + " 条 · 哈希 " + HASH_DB.size() + " 条";
    }

    private static boolean validDbText(String name, String t) {
        if (t == null) return false;
        if (t.length() == 0 || t.length() > MAX_DB_BYTES) return false;
        if (FILE_RULES.equals(name)) {
            for (String line : t.split("\\r?\\n")) {
                line = line.trim();
                if (line.length() == 0 || line.startsWith("#")) continue;
                String[] p = line.split("\\|");
                if (p.length >= 4 && p[3].trim().length() > 0) return true;
            }
            return false;
        }
        // sha256.lst 允许只有注释（上游当前就是 0 条哈希）
        for (String line : t.split("\\r?\\n")) {
            line = line.trim();
            if (line.length() == 0 || line.startsWith("#")) continue;
            String[] p = line.split("\\|");
            if (p.length >= 3 && p[0].trim().length() == 64) return true;
        }
        return t.contains("#");
    }

    private static String fetchText(String url, int connectMs, int readMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "actctl-installer");
            if (conn.getResponseCode() != 200) throw new Exception("HTTP " + conn.getResponseCode());
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (bos.size() + n > MAX_DB_BYTES) throw new Exception("too large");
                    bos.write(buf, 0, n);
                }
            } finally {
                try { in.close(); } catch (Throwable t) { }
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable t) { }
        }
    }

    /**
     * 扫描一个待安装 APK。
     * @param perms         APK 清单里声明的权限（由 PackageManager.getPackageArchiveInfo 解析得到）
     * @param sigMd5        签名证书 DER 的 MD5（用于恶意签名名单）
     * @param originalName  用户选中的原始显示文件名（暂存文件名是随机 token，不能用来核对恶意落地文件名）
     * @param trustedSource 应用商店直接转交，或与已安装应用同包同签名（官方更新）：跳过权限/规则等启发式，仅保留精确黑名单
     */
    static LocalResult scan(Context ctx, File apk, String pkgName, String label, String[] perms,
                            String sigMd5, String originalName, boolean trustedSource) {
        long t0 = System.currentTimeMillis();
        LocalResult r = new LocalResult();
        try {
            ensureLoaded(ctx);
            if (apk == null || !apk.isFile() || pkgName == null || pkgName.length() == 0) {
                r.ready = false;
                r.error = "安装包元数据缺失";
                r.scanMs = System.currentTimeMillis() - t0;
                return r;
            }
            String appName = label == null ? "" : label;
            boolean builtinTrusted = ZhiweiDb.isTrusted(pkgName);
            boolean trusted = whitelistEnabled(ctx) && builtinTrusted;

            // 1. 恶意包名名单：无论是否白名单都先判（精确病毒）
            if (ZhiweiDb.MALICIOUS_PACKAGES.contains(pkgName)) {
                setResult(r, CloudScan.LEVEL_BAD, 100, "恶意应用名单", "包名 " + pkgName, true);
            }
            // 1.2 恶意包名前缀（锁机载体随机后缀变体）
            if (!r.hit) {
                for (String pre : ZhiweiDb.MALICIOUS_PACKAGE_PREFIXES) {
                    if (pkgName.startsWith(pre)) {
                        setResult(r, CloudScan.LEVEL_BAD, 95, "恶意包名前缀", "「" + pre + "」 锁机载体变体", true);
                        break;
                    }
                }
            }
            // 1.3 恶意落地文件名：优先使用原始显示文件名（v13.42 修复：之前用随机暂存名永远匹配不到）
            if (!r.hit) {
                String fn = originalName != null && originalName.length() > 0 ? originalName : apk.getName();
                if (ZhiweiDb.MALICIOUS_FILE_NAMES.contains(fn)) {
                    setResult(r, CloudScan.LEVEL_BAD, 100, "恶意文件名", "「" + fn + "」 锁机主体典型落地名", true);
                }
            }
            // 2. 恶意签名 MD5（知微 VirusDb.maliciousSignatures；名单随上游样本持续补充）
            if (!r.hit && sigMd5 != null && sigMd5.length() > 0
                    && ZhiweiDb.MALICIOUS_SIGNATURES.contains(sigMd5.toLowerCase())) {
                setResult(r, CloudScan.LEVEL_BAD, 100, "恶意签名", "证书 MD5 " + sigMd5, true);
            }
            // 2.5 恶意应用名关键词（内置可信应用/可信来源豁免：避免正常应用被名称关键词带走）
            if (!r.hit && !builtinTrusted && !trustedSource) {
                for (String kw : ZhiweiDb.MALICIOUS_NAME_KEYWORDS) {
                    if (appName.contains(kw)) {
                        setResult(r, CloudScan.LEVEL_BAD, 95, "恶意关键词", "应用名「" + appName + "」含「" + kw + "」", true);
                        break;
                    }
                }
            }

            // 3. 内置可信白名单（主流应用/游戏）短路：精确黑名单已在上方判定完毕
            if (!r.hit && !trusted && !trustedSource) {
                // 3.2 风险应用名单（广告木马/猎手家族）：高风险，不判病毒
                if (ZhiweiDb.SUSPICIOUS_PACKAGES.contains(pkgName)) {
                    setResult(r, CloudScan.LEVEL_BAD, 60, "广告木马风险应用", "风险应用名单（广告木马/猎手家族）· 捆绑恶意 SDK", false);
                }
            }

            // 4. 权限评分仅作诊断参考，不再单独判风险（v13.45：修复正常商店 App 因权限数量被误判高风险）
            if (!trusted && !trustedSource) {
                scorePermissions(r, perms);
            }

            // 5. 本地 AV 特征库：sha256 哈希 + C2 指标 + 规则字符串（可信白名单/可信来源跳过）
            if (!r.virus && !trusted && !trustedSource) {
                scanAv(ctx, apk, r);
            }

            if (!r.hit) {
                r.level = CloudScan.LEVEL_SAFE;
                r.text = trustedSource ? "安全检测 · 可信来源未发现风险" : "安全检测 · 知微安全未发现风险";
            }
        } catch (Throwable t) {
            Log.w(TAG, "zhiwei scan err " + apk, t);
            r.error = String.valueOf(t);
            if (!r.hit) {
                r.ready = false;
                r.level = CloudScan.LEVEL_SAFE;
                r.text = "安全检测 · 知微本地引擎异常";
            }
        }
        r.scanMs = System.currentTimeMillis() - t0;
        Log.d(TAG, "zhiwei " + apk.getName() + " hit=" + r.hit + " level=" + r.level + " score=" + r.score
                + " virus=" + r.virus + " " + r.scanMs + "ms " + loadNote);
        return r;
    }

    private static void setResult(LocalResult r, int level, int score, String reason, String detail, boolean virus) {
        String full = (detail == null || detail.length() == 0) ? reason : reason + "（" + detail + "）";
        boolean better = !r.hit || level > r.bestLevel || (level == r.bestLevel && score > r.bestScore);
        r.hit = true;
        if (virus) r.virus = true;
        r.reasons.add(full);
        r.score = Math.max(r.score, score);
        if (better) {
            r.bestLevel = level;
            r.bestScore = score;
            if (level > r.level) r.level = level;
            // v13.46：风险卡文案精简，只显示简短原因；完整原因（含包名/哈希/详情）保留在 reasons 日志里
            if (r.level >= CloudScan.LEVEL_BAD) {
                r.text = "高风险 · " + reason;
            } else if (r.level == CloudScan.LEVEL_WARN) {
                r.text = "中风险 · " + reason;
            } else {
                r.text = "低风险 · " + reason;
            }
            r.hashType = reason;
        }
    }

    private static void scorePermissions(LocalResult r, String[] perms) {
        if (perms == null || perms.length == 0) return;
        Set<String> set = new HashSet<String>();
        List<String> dangerous = new ArrayList<String>();
        int score = 0;
        for (String p : perms) {
            if (p == null) continue;
            set.add(p);
            Integer w = ZhiweiDb.DANGEROUS_PERMISSIONS.get(p);
            if (w != null) {
                score += w.intValue();
                dangerous.add(p);
            }
        }
        List<String> reasons = new ArrayList<String>();
        for (String[] combo : ZhiweiDb.DANGEROUS_COMBOS) {
            boolean all = true;
            for (String need : combo[0].split("\\|")) {
                if (!set.contains(need)) { all = false; break; }
            }
            if (all) {
                score += Integer.parseInt(combo[1]);
                reasons.add(combo[2]);
            }
        }
        if (set.contains("android.permission.BIND_DEVICE_ADMIN")) reasons.add("请求设备管理器权限（可锁屏/改密码）");
        if (set.contains("android.permission.BIND_ACCESSIBILITY_SERVICE")) reasons.add("包含无障碍服务（可模拟操作）");
        if (set.contains("android.permission.DISABLE_KEYGUARD")) reasons.add("请求禁用锁屏权限");
        if (dangerous.size() >= 8) {
            score += 10;
            reasons.add("请求高危权限过多（" + dangerous.size() + " 项）");
        }
        score = Math.min(100, score);
        // v13.45：权限评分只记入诊断日志，不再单独触发风险卡（官方商店正常 App 常因权限数量多被误标高风险）
        if (score >= 30) {
            String detail = reasons.isEmpty() ? ("综合权限评分 " + score) : ("综合权限评分 " + score + "：" + join(reasons, "；"));
            r.reasons.add("权限评分仅参考 " + detail);
        }
    }

    private static void scanAv(Context ctx, File apk, LocalResult r) throws Exception {
        String sha = sha256(apk);
        r.hash = sha;
        r.hashType = "sha256";
        if (sha.length() == 64) {
            String[] sig = HASH_DB.get(sha);
            if (sig != null) {
                String sev = sig[1];
                int lv;
                int sc;
                if ("SUPER".equals(sev)) { lv = CloudScan.LEVEL_BAD; sc = 98; }
                else if ("HIGH".equals(sev)) { lv = CloudScan.LEVEL_BAD; sc = 85; }
                else { lv = CloudScan.LEVEL_WARN; sc = 55; }
                setResult(r, lv, sc, "知微哈希命中", sig[0] + " · SHA256 " + sha.substring(0, 16) + "…", "SUPER".equals(sev));
            }
        }
        String hay = extractStrings(apk, 4 * 1024 * 1024L);
        // C2 失陷指标（移植自知微 VirusDb.c2Indicators）
        for (String c2 : ZhiweiDb.C2_INDICATORS) {
            if (hay.contains(c2)) {
                setResult(r, CloudScan.LEVEL_BAD, 90, "远控C2地址", "「" + c2 + "」 公开远控木马服务器地址", false);
            }
        }
        for (Rule rule : RULES) {
            boolean hit;
            if (rule.matchAll) {
                hit = true;
                for (String pat : rule.patterns) { if (!hay.contains(pat)) { hit = false; break; } }
            } else {
                hit = false;
                for (String pat : rule.patterns) { if (hay.contains(pat)) { hit = true; break; } }
            }
            if (hit) {
                String sev = rule.severity;
                int lv;
                int sc;
                boolean virus = false;
                if ("SUPER".equals(sev)) { lv = CloudScan.LEVEL_BAD; sc = 98; virus = true; }
                else if ("HIGH".equals(sev)) { lv = CloudScan.LEVEL_BAD; sc = 80; }
                else { lv = CloudScan.LEVEL_WARN; sc = 55; }
                setResult(r, lv, sc, "知微规则：" + rule.name, "命中" + (rule.matchAll ? "全部" : "任一") + "特征串", virus);
            }
        }
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally {
            try { in.close(); } catch (Throwable t) { }
        }
        return hex(md.digest());
    }

    private static String hex(byte[] b) {
        char[] h = "0123456789abcdef".toCharArray();
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xFF;
            out[i * 2] = h[v >>> 4];
            out[i * 2 + 1] = h[v & 15];
        }
        return new String(out);
    }

    /** 从 APK 的 classes*.dex / resources.arsc / *.xml 提取可见字符流（单文件限 4MB，总量限 8MB，防大包拖死/OOM） */
    private static String extractStrings(File apk, long maxPerEntry) throws Exception {
        StringBuilder sb = new StringBuilder(512 * 1024);
        long budget = 8 * 1024 * 1024L;
        ZipFile z = new ZipFile(apk);
        try {
            Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements() && budget > 0) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (!(n.endsWith(".dex") || n.equals("resources.arsc") || n.endsWith(".xml"))) continue;
                long size = e.getSize();
                if (size > maxPerEntry) continue;
                InputStream in = z.getInputStream(e);
                try {
                    byte[] buf = new byte[32 * 1024];
                    int got;
                    while ((got = in.read(buf)) > 0 && budget > 0) {
                        int take = (int) Math.min(got, budget);
                        // 知微原实现用 ISO-8859-1 会把 UTF-8 中文规则串读坏，这里用 UTF-8 才能匹配中文锁机话术
                        sb.append(new String(buf, 0, take, StandardCharsets.UTF_8));
                        budget -= take;
                    }
                } finally {
                    try { in.close(); } catch (Throwable t) { }
                }
            }
        } finally {
            try { z.close(); } catch (Throwable t) { }
        }
        return sb.toString();
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }
        return sb.toString();
    }
}
