package com.actctl.installer;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * v13.44：移植「巡甲卫士 ShieldPatrol v1.0.0」的检测侧引擎到安装前扫描。
 * 移植内容：28 条内置行为规则（权限/导出组件/Dex 特征串/动态加载/调试标志/targetSdk）、
 * 木马/勒索/广告劫持/隐私窃取/挖矿/后门/通用 类别归类与 100 分制打分（宽松模式：≥85 高风险、≥60 中风险）、
 * APK SHA256 + 签名 SHA256 两级恶意哈希库、自定义规则文本格式、黑白名单文本导入、Dex 特征串按需探测。
 * 只做安装前检测：安装来源标志 FlagUnknown 在安装前无区分意义（所有侧载 APK 都是未知来源），固定为 false；
 * 安装后的实时防护/Shizuku 处置/全盘扫描等运行期能力不搬。
 */
final class ShieldPatrolScanner {
    private static final String TAG = "ActCtlShield";
    private static final String DIR = "shield";
    private static final String FILE_CUSTOM_RULES = "custom_rules.txt";
    private static final String FILE_HASH_DB = "malware_db.txt";
    private static final String FILE_LISTS = "lists.txt";
    private static final String[] DYN_PROBES = {"dalvik.system.DexClassLoader", "dalvik.system.DexCode"};

    private ShieldPatrolScanner() { }

    static final class Component {
        final String name;
        final String type;
        final boolean exported;
        final String permission;

        Component(String name, String type, boolean exported, String permission) {
            this.name = name == null ? "?" : name;
            this.type = type;
            this.exported = exported;
            this.permission = permission;
        }
    }

    static final class Result {
        boolean ready;
        boolean hit;
        int level = CloudScan.LEVEL_SAFE;
        int score;
        String category = "";
        String text = "";
        String reason = "";
        final List<String> reasons = new ArrayList<String>();
        long scanMs;
    }

    // ---------------- 规则与条件 ----------------

    private static final int PERM_ALL = 1;
    private static final int PERM_ANY = 2;
    private static final int DEX_ANY = 3;
    private static final int COMP_ANY = 4;
    private static final int FLAG_DYNAMIC = 5;
    private static final int FLAG_DEBUG = 6;
    private static final int FLAG_UNKNOWN = 7;
    private static final int MAX_SDK = 8;

    private static final class Condition {
        int kind;
        Set<String> values;
        String compType;
        String compNeedle;
        int maxSdk;

        boolean matches(Features f) {
            switch (kind) {
                case PERM_ALL:
                    return f.perms.containsAll(values);
                case PERM_ANY:
                    for (String p : values) if (f.perms.contains(p)) return true;
                    return false;
                case DEX_ANY:
                    for (String hit : f.dexHits) {
                        for (String needle : values) {
                            if (hit.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT))) return true;
                        }
                    }
                    return false;
                case COMP_ANY: {
                    String n = compNeedle.toLowerCase(Locale.ROOT);
                    for (Component c : f.components) {
                        if (compType != null && !compType.equals(c.type)) continue;
                        String perm = c.permission == null ? "" : c.permission.toLowerCase(Locale.ROOT);
                        String name = c.name == null ? "" : c.name.toLowerCase(Locale.ROOT);
                        if (perm.contains(n) || name.contains(n)) return true;
                    }
                    return false;
                }
                case FLAG_DYNAMIC:
                    return f.dynamic;
                case FLAG_DEBUG:
                    return f.debuggable;
                case FLAG_UNKNOWN:
                    return f.unknown;
                case MAX_SDK:
                    return f.targetSdk > 0 && f.targetSdk <= maxSdk;
                default:
                    return false;
            }
        }

        String describe() {
            switch (kind) {
                case PERM_ALL: return "permAll=" + join(values, "|");
                case PERM_ANY: return "permAny=" + join(values, "|");
                case DEX_ANY: return "dexAny=" + join(values, "|");
                case COMP_ANY: return "compAny=" + (compType == null ? "ANY" : compType) + ":" + compNeedle;
                case FLAG_DYNAMIC: return "flag=dynamic";
                case FLAG_DEBUG: return "flag=debug";
                case FLAG_UNKNOWN: return "flag=unknown";
                case MAX_SDK: return "maxTargetSdk=" + maxSdk;
                default: return "";
            }
        }
    }

    private static final class Finding {
        final String ruleId;
        final String detail;
        final String category;
        final int weight;

        Finding(String ruleId, String detail, String category, int weight) {
            this.ruleId = ruleId;
            this.detail = detail;
            this.category = category;
            this.weight = weight;
        }
    }

    private static final class Rule {
        final String id;
        final String category;
        final int weight;
        final List<Condition> conds;
        final String note;

        Rule(String id, String category, int weight, List<Condition> conds, String note) {
            this.id = id;
            this.category = category;
            this.weight = weight;
            this.conds = conds;
            this.note = note == null ? "" : note;
        }

        Finding match(Features f) {
            if (conds.isEmpty()) return null;
            for (Condition c : conds) if (!c.matches(f)) return null;
            String detail = note;
            if (detail.length() == 0) {
                StringBuilder sb = new StringBuilder();
                for (Condition c : conds) {
                    if (sb.length() > 0) sb.append(" 且 ");
                    sb.append(c.describe());
                }
                detail = sb.toString();
            }
            String cat = categoryLabel(category);
            if (cat == null || cat.length() == 0) cat = category;
            return new Finding(id, detail, cat, weight);
        }
    }

    private static final class Features {
        String pkgName;
        String label;
        Set<String> perms = new HashSet<String>();
        List<Component> components = new ArrayList<Component>();
        Set<String> dexHits = new HashSet<String>();
        boolean dynamic;
        boolean debuggable;
        boolean unknown = false; // 安装前无法区分来源，按 false 处理
        int targetSdk;
    }

    private static Condition permAll(String... p) { return cond(PERM_ALL, set(p), null, null, 0); }
    private static Condition permAny(String... p) { return cond(PERM_ANY, set(p), null, null, 0); }
    private static Condition dexAny(String... p) { return cond(DEX_ANY, set(p), null, null, 0); }
    private static Condition compAny(String type, String needle) { return cond(COMP_ANY, null, type, needle, 0); }
    private static Condition flag(int kind) { return cond(kind, null, null, null, 0); }
    private static Condition maxSdk(int n) { return cond(MAX_SDK, null, null, null, n); }

    private static Condition cond(int kind, Set<String> values, String compType, String needle, int maxSdk) {
        Condition c = new Condition();
        c.kind = kind;
        c.values = values;
        c.compType = compType;
        c.compNeedle = needle;
        c.maxSdk = maxSdk;
        return c;
    }

    private static Set<String> set(String... a) {
        return new LinkedHashSet<String>(Arrays.asList(a));
    }

    private static List<Condition> conds(Condition... c) {
        return new ArrayList<Condition>(Arrays.asList(c));
    }

    private static final String INTERNET = "android.permission.INTERNET";
    private static final String READ_SMS = "android.permission.READ_SMS";
    private static final String SEND_SMS = "android.permission.SEND_SMS";
    private static final String RECEIVE_SMS = "android.permission.RECEIVE_SMS";
    private static final String READ_CONTACTS = "android.permission.READ_CONTACTS";
    private static final String WRITE_CONTACTS = "android.permission.WRITE_CONTACTS";
    private static final String READ_CALL_LOG = "android.permission.READ_CALL_LOG";
    private static final String CAMERA = "android.permission.CAMERA";
    private static final String RECORD_AUDIO = "android.permission.RECORD_AUDIO";
    private static final String READ_EXTERNAL = "android.permission.READ_EXTERNAL_STORAGE";
    private static final String WRITE_EXTERNAL = "android.permission.WRITE_EXTERNAL_STORAGE";
    private static final String SAW = "android.permission.SYSTEM_ALERT_WINDOW";
    private static final String QAP = "android.permission.QUERY_ALL_PACKAGES";
    private static final String BOOT = "android.permission.RECEIVE_BOOT_COMPLETED";
    private static final String WAKE = "android.permission.WAKE_LOCK";

    private static final List<Rule> BUILTIN = buildBuiltin();

    /** 移植自 ShieldPatrol BuiltinRules.all()：28 条内置行为规则（分值、类别、条件、说明保持一致） */
    private static List<Rule> buildBuiltin() {
        List<Rule> l = new ArrayList<Rule>();
        // —— 隐私窃取 ——
        l.add(new Rule("SMS_READ", "TROJAN", 30, conds(permAny(READ_SMS)), "读取短信内容"));
        l.add(new Rule("SMS_SEND", "TROJAN", 25, conds(permAny(SEND_SMS)), "发送短信"));
        l.add(new Rule("SMS_INTERCEPT", "TROJAN", 15, conds(permAny(RECEIVE_SMS)), "拦截短信"));
        l.add(new Rule("CONTACTS_WRITE", "PRIVACY_STEALER", 15, conds(permAny(WRITE_CONTACTS)), "改写通讯录"));
        l.add(new Rule("MIC_CAMERA_BOTH", "PRIVACY_STEALER", 20, conds(permAll(CAMERA, RECORD_AUDIO)), "同时调用摄像头与麦克风"));
        l.add(new Rule("LOCATION_BG_NET", "PRIVACY_STEALER", 30, conds(permAll("android.permission.ACCESS_BACKGROUND_LOCATION", INTERNET)), "后台定位+联网（位置跟踪）"));
        l.add(new Rule("PRIVACY_EXFIL", "PRIVACY_STEALER", 40, conds(
                permAny(READ_SMS, READ_CONTACTS, READ_CALL_LOG),
                permAny(INTERNET),
                dexAny("getWallpaper", "sms://", "content://sms", "telephony.Sms")), "敏感数据+联网+短信/通话内容访问"));
        l.add(new Rule("ACCESSIBILITY_ABUSE", "PRIVACY_STEALER", 75, conds(
                compAny("SERVICE", "accessibility"),
                permAny(READ_SMS, INTERNET, "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")), "无障碍服务+敏感能力（可读取屏幕验证码并静默操作）"));
        l.add(new Rule("DEVICE_ADMIN_REQUEST", "TROJAN", 30, conds(permAny("android.permission.BIND_DEVICE_ADMIN")), "申请设备管理器（强卸载门槛）"));
        // —— 短信扣费木马 ——
        l.add(new Rule("SPAM_SMS_COMBINATION", "TROJAN", 70, conds(permAll(READ_SMS, RECEIVE_SMS, SEND_SMS)), "短信读+收+发三权限组合（验证码窃取/扣费）"));
        l.add(new Rule("SPAM_SMS_MAXSDK", "TROJAN", 70, conds(permAny(SEND_SMS), maxSdk(22)), "低targetSdk自申请短信发送（规避权限弹窗）"));
        // —— 提权/危险命令 ——
        l.add(new Rule("ROOT_PROBE", "BACKDOOR", 20, conds(dexAny("su -c", "/system/xbin/su")), "探测 root 执行环境"));
        l.add(new Rule("ROOT_EXPLOIT", "TROJAN", 60, conds(dexAny("id=0", "permissive=1", "setenforce"), flag(FLAG_UNKNOWN)), "疑似 root 提权特征"));
        l.add(new Rule("DEBUG_BUILD", "GENERIC", 10, conds(flag(FLAG_DEBUG)), "调试版安装包（常见于二次打包）"));
        l.add(new Rule("UNKNOWN_SOURCE", "GENERIC", 15, conds(flag(FLAG_UNKNOWN)), "非应用商店侧载安装"));
        // —— 后门/远控 ——
        l.add(new Rule("DYN_CODELOADER", "GENERIC", 25, conds(flag(FLAG_DYNAMIC)), "运行时动态加载代码"));
        l.add(new Rule("DYN_NET", "BACKDOOR", 35, conds(flag(FLAG_DYNAMIC), permAny(INTERNET)), "动态加载代码+联网（可热更恶意逻辑）"));
        l.add(new Rule("REVSHELL", "BACKDOOR", 60, conds(dexAny("/system/bin/sh -c"), permAny(INTERNET)), "执行 shell 命令+联网"));
        l.add(new Rule("ROOT_SHELL", "BACKDOOR", 50, conds(dexAny("/system/bin/sh -c", "/system/xbin/su"), flag(FLAG_DYNAMIC)), "shell+动态加载组合"));
        l.add(new Rule("C2_OVERLAY", "BACKDOOR", 70, conds(
                permAll(SAW, QAP, INTERNET), dexAny("/system/bin/sh -c")), "命令控制特征：悬浮窗+全包查询+shell"));
        // —— 勒索 ——
        l.add(new Rule("RANSOM_FILEOPS", "RANSOMWARE", 60, conds(
                dexAny("listFiles", "renameTo"), permAll(READ_EXTERNAL, WRITE_EXTERNAL)), "大范围文件枚举+重命名（加密勒索前置行为）"));
        l.add(new Rule("RANSOM_NOTE", "RANSOMWARE", 75, conds(
                dexAny("HOWTORECOVERFILES.txt", "recover", "decrypt", "aes_encrypt"), permAny(WRITE_EXTERNAL)), "勒索提示/加密特征"));
        l.add(new Rule("RANSOM_DISABLE_SETTINGS", "RANSOMWARE", 50, conds(
                dexAny("Settings.ACTION_SECURITY", "Settings.ACTION_DEVICE_ADMIN_SETTINGS", "device_admin")), "诱导关闭系统安全设置"));
        // —— 广告劫持 ——
        l.add(new Rule("AD_OVERLAY", "ADWARE", 20, conds(permAll(SAW, INTERNET), maxSdk(25)), "低targetSdk申请悬浮窗（绕过授权弹窗）"));
        l.add(new Rule("QUERY_ALL_PACKAGES", "ADWARE", 5, conds(permAny(QAP)), "枚举全部已安装应用"));
        l.add(new Rule("AD_OVERLAY_HIJACK", "ADWARE", 70, conds(
                permAll(SAW, QAP), permAny(INTERNET), dexAny("TYPE_APPLICATION_OVERLAY")), "全屏覆盖+应用枚举（可劫持登录/支付界面）"));
        // —— 挖矿 ——
        l.add(new Rule("MINER_POOL", "MINER", 80, conds(dexAny("stratum", "xmrig", "minerd", "coinhive", "monero")), "矿池地址或矿工程序特征"));
        l.add(new Rule("MINER_WAKE", "MINER", 30, conds(dexAny("wakelock"), permAny(BOOT, WAKE)), "保活+开机驻留（配合高耗电）"));
        return l;
    }

    private static String cap(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // v13.46：风险卡文字精简为「等级 · 类别：短原因」，避免单行被截断；完整说明仍写入 reasons 日志
    private static String briefRule(Finding f) {
        String id = f.ruleId == null ? "" : f.ruleId;
        if ("SMS_READ".equals(id)) return "读取短信";
        if ("SMS_SEND".equals(id)) return "发送短信";
        if ("SMS_INTERCEPT".equals(id)) return "拦截短信";
        if ("CONTACTS_WRITE".equals(id)) return "改写通讯录";
        if ("MIC_CAMERA_BOTH".equals(id)) return "调用相机麦克风";
        if ("LOCATION_BG_NET".equals(id)) return "后台定位";
        if ("PRIVACY_EXFIL".equals(id)) return "窃取隐私数据";
        if ("ACCESSIBILITY_ABUSE".equals(id)) return "滥用无障碍";
        if ("DEVICE_ADMIN_REQUEST".equals(id)) return "申请设备管理";
        if ("SPAM_SMS_COMBINATION".equals(id)) return "短信三权限";
        if ("SPAM_SMS_MAXSDK".equals(id)) return "低版本发短信";
        if ("ROOT_PROBE".equals(id)) return "探测Root";
        if ("ROOT_EXPLOIT".equals(id)) return "Root提权";
        if ("DEBUG_BUILD".equals(id)) return "调试版安装包";
        if ("UNKNOWN_SOURCE".equals(id)) return "非商店来源";
        if ("DYN_CODELOADER".equals(id)) return "动态加载代码";
        if ("DYN_NET".equals(id)) return "动态加载联网";
        if ("REVSHELL".equals(id)) return "联网执行命令";
        if ("ROOT_SHELL".equals(id)) return "Shell动态加载";
        if ("C2_OVERLAY".equals(id)) return "悬浮窗远控";
        if ("RANSOM_FILEOPS".equals(id)) return "文件加密重命名";
        if ("RANSOM_NOTE".equals(id)) return "勒索加密特征";
        if ("RANSOM_DISABLE_SETTINGS".equals(id)) return "诱导关闭安全";
        if ("AD_OVERLAY".equals(id)) return "低版本悬浮窗";
        if ("QUERY_ALL_PACKAGES".equals(id)) return "枚举全部应用";
        if ("AD_OVERLAY_HIJACK".equals(id)) return "全屏广告劫持";
        if ("MINER_POOL".equals(id)) return "矿池挖矿";
        if ("MINER_WAKE".equals(id)) return "保活驻留";
        String d = f.detail == null ? "" : f.detail;
        int p = d.indexOf('（');
        if (p > 0) d = d.substring(0, p);
        return cap(d, 9);
    }
    private static String categoryLabel(String code) {
        if (code == null) return null;
        String c = code.trim().toUpperCase(Locale.ROOT);
        if ("TROJAN".equals(c)) return "木马";
        if ("RANSOMWARE".equals(c)) return "勒索";
        if ("ADWARE".equals(c)) return "广告劫持";
        if ("PRIVACY_STEALER".equals(c)) return "隐私窃取";
        if ("MINER".equals(c)) return "挖矿";
        if ("BACKDOOR".equals(c)) return "后门";
        if ("GENERIC".equals(c)) return "通用";
        return null;
    }

    private static String categoryCode(String label) {
        if (label == null) return "";
        String c = label.trim().toUpperCase(Locale.ROOT);
        if ("木马".equals(label)) return "TROJAN";
        if ("勒索".equals(label)) return "RANSOMWARE";
        if ("广告劫持".equals(label)) return "ADWARE";
        if ("隐私窃取".equals(label)) return "PRIVACY_STEALER";
        if ("挖矿".equals(label)) return "MINER";
        if ("后门".equals(label)) return "BACKDOOR";
        if ("通用".equals(label)) return "GENERIC";
        return c;
    }

    // ---------------- 外部规则/哈希库/名单文本加载 ----------------

    private static String readText(File f) {
        if (f == null || !f.isFile()) return "";
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable t) { }
        }
    }

    /** 移植 CustomRuleFormat：ID;类别;权重;条件1[;条件2...][;note=说明]，无法识别的条件整行作废 */
    private static List<Rule> parseCustomRules(String text) {
        List<Rule> out = new ArrayList<Rule>();
        if (text == null || text.length() == 0) return out;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.length() == 0 || line.startsWith("#")) continue;
            Rule r = parseRuleLine(line);
            if (r != null) out.add(r);
        }
        return out;
    }

    private static Rule parseRuleLine(String line) {
        String[] parts = line.split(";", -1);
        if (parts.length < 4) return null;
        String id = parts[0].trim();
        if (id.length() == 0) return null;
        String catLabel = categoryLabel(parts[1].trim());
        if (catLabel == null) return null;
        int weight;
        try {
            weight = Integer.parseInt(parts[2].trim());
        } catch (Throwable t) {
            return null;
        }
        if (weight < 0) weight = 0;
        if (weight > 100) weight = 100;
        List<Condition> conds = new ArrayList<Condition>();
        String note = "";
        for (int i = 3; i < parts.length; i++) {
            String raw = parts[i].trim();
            if (raw.startsWith("note=")) {
                note = raw.substring(5);
                continue;
            }
            Condition c = parseCondition(raw);
            if (c == null) return null;
            conds.add(c);
        }
        if (conds.isEmpty()) return null;
        return new Rule(id, catLabel, weight, conds, note);
    }

    private static Condition parseCondition(String s) {
        int eq = s.indexOf('=');
        if (eq <= 0) return null;
        String key = s.substring(0, eq).toLowerCase(Locale.ROOT);
        String value = s.substring(eq + 1);
        if (value.length() == 0) return null;
        if ("permall".equals(key)) return permAll(splitPipe(value));
        if ("permany".equals(key)) return permAny(splitPipe(value));
        if ("dexany".equals(key)) return dexAny(splitPipe(value));
        if ("company".equals(key)) {
            int idx = value.indexOf(':');
            if (idx < 0) return null;
            String type = value.substring(0, idx).trim().toUpperCase(Locale.ROOT);
            String rest = value.substring(idx + 1);
            if (rest.length() == 0) return null;
            if (!"ACTIVITY".equals(type) && !"SERVICE".equals(type)
                    && !"RECEIVER".equals(type) && !"PROVIDER".equals(type)) {
                type = null; // 上游 CompAny(type=null) 匹配任意组件类型
            }
            return compAny(type, rest);
        }
        if ("flag".equals(key)) {
            String v = value.toLowerCase(Locale.ROOT);
            if ("dynamic".equals(v)) return flag(FLAG_DYNAMIC);
            if ("debug".equals(v)) return flag(FLAG_DEBUG);
            if ("unknown".equals(v)) return flag(FLAG_UNKNOWN);
            return null;
        }
        if ("maxtargetsdk".equals(key)) {
            try {
                return maxSdk(Integer.parseInt(value.trim()));
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static String[] splitPipe(String v) {
        String[] arr = v.split("\\|");
        List<String> out = new ArrayList<String>();
        for (String s : arr) {
            String t = s.trim();
            if (t.length() > 0) out.add(t);
        }
        return out.toArray(new String[0]);
    }

    /** 移植 MalwareHashDb.parse：hash;APK|SIG;类别;名称 */
    private static void loadHashDb(String text, Map<String, String[]> byApk, Map<String, String[]> bySig) {
        if (text == null || text.length() == 0) return;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.length() == 0 || line.startsWith("#")) continue;
            String[] parts = line.split(";", -1);
            if (parts.length < 3) continue;
            String hash = parts[0].trim().toLowerCase(Locale.ROOT);
            if (hash.length() == 0) continue;
            String kind = parts[1].trim().toUpperCase(Locale.ROOT);
            if (!"APK".equals(kind) && !"SIG".equals(kind)) continue;
            String catLabel = categoryLabel(parts[2].trim());
            if (catLabel == null) continue;
            String name = parts.length > 3 ? parts[3].trim() : "";
            String[] entry = new String[]{catLabel, name};
            Map<String, String[]> target = "APK".equals(kind) ? byApk : bySig;
            if (!target.containsKey(hash)) target.put(hash, entry);
        }
    }

    /** 移植 ListManager.import：WHITE;pkg;note / BLACK;pkg;note */
    private static void loadLists(String text, Set<String> white, Set<String> black, Map<String, String> notes) {
        if (text == null || text.length() == 0) return;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.length() == 0 || line.startsWith("#")) continue;
            String[] parts = line.split(";", -1);
            if (parts.length < 2) continue;
            String kind = parts[0].trim().toUpperCase(Locale.ROOT);
            String pkg = parts[1].trim();
            if (pkg.length() == 0) continue;
            String note = parts.length > 2 ? parts[2].trim() : "";
            if ("WHITE".equals(kind)) {
                white.add(pkg);
                notes.put("W:" + pkg, note);
            } else if ("BLACK".equals(kind)) {
                black.add(pkg);
                notes.put("B:" + pkg, note);
            }
        }
    }

    // ---------------- 扫描入口 ----------------

    static Result scan(Context ctx, File apk, String pkgName, String label, String[] perms,
                       String sigSha256, int targetSdk, boolean debuggable, List<Component> components,
                       boolean trustedSource) {
        long t0 = System.currentTimeMillis();
        Result r = new Result();
        try {
            if (apk == null || !apk.isFile() || pkgName == null || pkgName.length() == 0) {
                r.ready = false;
                r.reason = "安装包元数据缺失";
                r.scanMs = System.currentTimeMillis() - t0;
                return r;
            }
            File dir = new File(ctx.getFilesDir(), DIR);
            try { dir.mkdirs(); } catch (Throwable ignored) { }
            List<Rule> rules = new ArrayList<Rule>(BUILTIN);
            rules.addAll(parseCustomRules(readText(new File(dir, FILE_CUSTOM_RULES))));

            Map<String, String[]> hashByApk = new HashMap<String, String[]>();
            Map<String, String[]> hashBySig = new HashMap<String, String[]>();
            loadHashDb(readText(new File(dir, FILE_HASH_DB)), hashByApk, hashBySig);

            Set<String> white = new HashSet<String>();
            Set<String> black = new HashSet<String>();
            Map<String, String> listNotes = new HashMap<String, String>();
            loadLists(readText(new File(dir, FILE_LISTS)), white, black, listNotes);

            // 1. 黑白名单：白名单直接豁免，黑名单直接判恶意
            if (white.contains(pkgName)) {
                r.ready = true;
                r.level = CloudScan.LEVEL_SAFE;
                r.text = "安全检测 · 巡甲白名单豁免";
                r.scanMs = System.currentTimeMillis() - t0;
                return r;
            }
            if (black.contains(pkgName)) {
                r.ready = true;
                r.hit = true;
                r.score = 100;
                r.level = CloudScan.LEVEL_BAD;
                r.category = "通用";
                String note = listNotes.get("B:" + pkgName);
                r.reason = "BLACKLIST: " + (note == null || note.length() == 0 ? pkgName : note);
                r.reasons.add(r.reason);
                r.text = "高风险 · 黑名单命中";
                r.scanMs = System.currentTimeMillis() - t0;
                return r;
            }

            // 1.5 官方商店来源 / 同签名官方更新，或内置可信白名单（与设置页开关共用）免误杀
            if (trustedSource || (whitelistEnabled(ctx) && ZhiweiDb.isTrusted(pkgName))) {
                r.ready = true;
                r.level = CloudScan.LEVEL_SAFE;
                r.text = trustedSource ? "安全检测 · 可信来源豁免" : "安全检测 · 巡甲可信白名单豁免";
                r.scanMs = System.currentTimeMillis() - t0;
                return r;
            }

            // 2. 恶意哈希库：APK 完整文件 SHA256 / 签名 DER SHA256
            if (!hashByApk.isEmpty() || !hashBySig.isEmpty()) {
                String sha = sha256(apk);
                String[] hit = sha.length() == 64 ? hashByApk.get(sha.toLowerCase(Locale.ROOT)) : null;
                String hitKind = "APK";
                if (hit == null && sigSha256 != null && sigSha256.length() > 0) {
                    hit = hashBySig.get(sigSha256.toLowerCase(Locale.ROOT));
                    hitKind = "SIG";
                }
                if (hit != null) {
                    r.ready = true;
                    r.hit = true;
                    r.score = 100;
                    r.level = CloudScan.LEVEL_BAD;
                    r.category = hit[0];
                    r.reason = "MALWARE_DB: 命中巡甲恶意库 " + hitKind + " " + hit[1];
                    r.reasons.add(r.reason);
                    r.text = "高风险 · 恶意库：" + cap(hit[1].length() == 0 ? hit[0] : hit[1], 8);
                    r.scanMs = System.currentTimeMillis() - t0;
                    return r;
                }
            }

            // 3. 采集安装前特征
            Features f = new Features();
            f.pkgName = pkgName;
            f.label = label == null ? "" : label;
            if (perms != null) {
                for (String p : perms) if (p != null && p.length() > 0) f.perms.add(p);
            }
            if (components != null) f.components.addAll(components);
            f.debuggable = debuggable;
            f.targetSdk = targetSdk;
            f.unknown = false;
            f.dexHits = scanDex(apk, collectProbes(rules));
            f.dynamic = f.dexHits.contains("dalvik.system.DexClassLoader")
                    || f.dexHits.contains("dalvik.system.DexCode");

            // 4. 规则匹配与打分
            List<Finding> findings = new ArrayList<Finding>();
            for (Rule rule : rules) {
                Finding fd = rule.match(f);
                if (fd != null) findings.add(fd);
            }
            Collections.sort(findings, new Comparator<Finding>() {
                public int compare(Finding a, Finding b) {
                    return Integer.compare(b.weight, a.weight);
                }
            });
            int score = 0;
            for (Finding fd : findings) {
                score += fd.weight;
                r.reasons.add(fd.ruleId + "[" + fd.category + "]:" + fd.detail + " +" + fd.weight);
            }
            if (score > 100) score = 100;
            r.ready = true;
            r.score = score;
            // v13.46 宽松阈值：原 70/40 过严，正常应用容易因规则叠加被误报；调整为 ≥85 高风险、≥60 中风险
            if (!findings.isEmpty() && score >= 60) {
                Finding top = findings.get(0);
                r.hit = true;
                r.category = top.category;
                r.reason = top.ruleId + ": " + top.detail;
                r.level = score >= 85 ? CloudScan.LEVEL_BAD : CloudScan.LEVEL_WARN;
                r.text = (score >= 85 ? "高风险 · " : "中风险 · ") + top.category + "：" + briefRule(top);
            } else {
                r.hit = false;
                r.level = CloudScan.LEVEL_SAFE;
                r.text = "安全检测 · 巡甲规则未发现风险";
            }
        } catch (Throwable t) {
            Log.w(TAG, "shield scan err " + apk, t);
            r.ready = false;
            r.reason = "巡甲引擎异常: " + t;
        }
        r.scanMs = System.currentTimeMillis() - t0;
        return r;
    }

    /** 所有 DexAny 探测串 + 动态加载探测串（上游 allDexProbes 遗漏了 dynamic 串，这里补齐使 FlagDynamic 规则真实生效） */
    private static Set<String> collectProbes(List<Rule> rules) {
        Set<String> probes = new LinkedHashSet<String>();
        probes.addAll(Arrays.asList(DYN_PROBES));
        for (Rule r : rules) {
            for (Condition c : r.conds) {
                if (c.kind == DEX_ANY && c.values != null) probes.addAll(c.values);
            }
        }
        return probes;
    }

    // ---------------- Dex 原始字节探测 ----------------

    private static Set<String> scanDex(File apk, Set<String> probes) {
        Set<String> hits = new HashSet<String>();
        if (probes == null || probes.isEmpty()) return hits;
        List<String> list = new ArrayList<String>(probes);
        List<byte[]> needles = new ArrayList<byte[]>();
        for (String p : list) needles.add(p.getBytes(StandardCharsets.UTF_8));
        @SuppressWarnings("unchecked")
        List<Integer>[] byFirst = new List[256];
        for (int i = 0; i < needles.size(); i++) {
            byte[] nb = needles.get(i);
            if (nb.length == 0) continue;
            int b = nb[0] & 0xff;
            if (byFirst[b] == null) byFirst[b] = new ArrayList<Integer>();
            byFirst[b].add(i);
        }
        ZipFile z = null;
        try {
            z = new ZipFile(apk);
            Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (!n.startsWith("classes") || !n.endsWith(".dex")) continue;
                long sz = e.getSize();
                if (sz > 32L * 1024 * 1024) continue;
                byte[] bytes = readEntry(z, e, 32 * 1024 * 1024);
                if (bytes == null || bytes.length == 0) continue;
                int len = bytes.length;
                outer:
                for (int pos = 0; pos < len; pos++) {
                    List<Integer> cand = byFirst[bytes[pos] & 0xff];
                    if (cand == null) continue;
                    for (int k = 0; k < cand.size(); k++) {
                        int idx = cand.get(k);
                        String probe = list.get(idx);
                        if (hits.contains(probe)) continue;
                        byte[] nb = needles.get(idx);
                        if (pos + nb.length > len) continue;
                        boolean ok = true;
                        for (int j = 1; j < nb.length; j++) {
                            if (bytes[pos + j] != nb[j]) { ok = false; break; }
                        }
                        if (ok) {
                            hits.add(probe);
                            if (hits.size() == list.size()) break outer;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "scanDex fail " + apk, t);
        } finally {
            if (z != null) try { z.close(); } catch (Throwable ignored) { }
        }
        return hits;
    }

    private static byte[] readEntry(ZipFile z, ZipEntry e, long max) throws Exception {
        InputStream in = z.getInputStream(e);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[32 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > max) return null;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    // ---------------- 工具 ----------------

    private static boolean whitelistEnabled(Context ctx) {
        if (ctx == null) return true;
        try {
            return ctx.getApplicationContext().getSharedPreferences("launcher_ui", Context.MODE_PRIVATE)
                    .getBoolean("builtinWhitelist", true);
        } catch (Throwable t) {
            return true;
        }
    }

    private static String sha256(File f) {
        FileInputStream in = null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            in = new FileInputStream(f);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte x : d) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static String join(Set<String> set, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }
        return sb.toString();
    }
}
