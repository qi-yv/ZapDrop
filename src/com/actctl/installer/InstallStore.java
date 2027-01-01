package com.actctl.installer;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 本机偏好（两个开关）与最近安装记录（SharedPreferences 里按行存的纯文本） */
final class InstallStore {
    private InstallStore() { }

    private static final String P = "actctl_prefs";
    private static final String K_SILENT = "silent_install";
    private static final String K_OVERLAY = "overlay_result";
    private static final String K_ASKED_NOTIF = "asked_notif";
    private static final String K_RECORDS = "records";
    private static final String K_SIDE_STYLE = "side_style";
    private static final String K_TOP_STYLE = "top_style";
    private static final String K_SIDE_ENABLED = "side_enabled";
    private static final String K_ANIM = "anim";
    private static final int MAX = 40;

    // v12.30：侧边按键弹窗的 6 种样式（默认 classic）
    static final String SIDE_CLASSIC = "classic";
    static final String SIDE_OUTLINE = "outline";
    static final String SIDE_SPLIT = "split";
    static final String SIDE_GLASS = "glass";
    static final String SIDE_MONO = "mono";
    static final String SIDE_MINIMAL = "minimal";
    static final String[] SIDE_STYLES = {SIDE_CLASSIC, SIDE_OUTLINE, SIDE_SPLIT, SIDE_GLASS, SIDE_MONO, SIDE_MINIMAL};

    // v12.32：顶部灵动岛弹窗的 4 种边缘样式（默认经典；02 流光 / 04 玻璃 / 07 霓虹）
    static final String TOP_CLASSIC = "classic";
    static final String TOP_AURORA = "aurora";
    static final String TOP_GLASS = "glass";
    static final String TOP_NEON = "neon";
    static final String[] TOP_STYLES = {TOP_CLASSIC, TOP_AURORA, TOP_GLASS, TOP_NEON};

    // v13.23：个性化主题 · 安装动效（默认新版叠片；保留经典波浪/钩子动效可切换）
    static final String ANIM_STACK = "stack";
    static final String ANIM_CLASSIC = "classic";
    static final String[] ANIM_STYLES = {ANIM_STACK, ANIM_CLASSIC};

    static final class Rec {
        String name = "";
        String pkg = "";
        String ver = "";
        String msg = "";
        long size = 0;
        long time = 0;
        boolean ok = true;
        /** v13.65：安装前安全检测的风险级别（0 安全/未检测，2 中风险，3 高风险） */
        int risk = 0;

        String sub() {
            StringBuilder sb = new StringBuilder();
            if (ver != null && ver.length() > 0) sb.append(ver).append(" · ");
            sb.append(formatSize(size)).append(" · ").append(hhmm(time));
            return sb.toString();
        }
    }

    static String formatSize(long b) {
        if (b <= 0) return "未知大小";
        return String.format(Locale.US, "%.2f MB", b / 1048576.0);
    }

    static String hhmm(long t) {
        if (t <= 0) return "--:--";
        return new SimpleDateFormat("HH:mm", Locale.US).format(new Date(t));
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(P, Context.MODE_PRIVATE);
    }

    static boolean silent(Context c) {
        return sp(c).getBoolean(K_SILENT, true);
    }

    static void setSilent(Context c, boolean v) {
        sp(c).edit().putBoolean(K_SILENT, v).apply();
    }

    static boolean overlayResult(Context c) {
        return sp(c).getBoolean(K_OVERLAY, true);
    }

    static void setOverlayResult(Context c, boolean v) {
        sp(c).edit().putBoolean(K_OVERLAY, v).apply();
    }

    static boolean isSideStyle(String v) {
        if (v == null) return false;
        for (String s : SIDE_STYLES) if (s.equals(v)) return true;
        return false;
    }

    static String sideStyle(Context c) {
        String v = sp(c).getString(K_SIDE_STYLE, SIDE_CLASSIC);
        return isSideStyle(v) ? v : SIDE_CLASSIC;
    }

    static void setSideStyle(Context c, String v) {
        if (!isSideStyle(v)) v = SIDE_CLASSIC;
        sp(c).edit().putString(K_SIDE_STYLE, v).apply();
    }

    static boolean isTopStyle(String v) {
        if (v == null) return false;
        for (String s : TOP_STYLES) if (s.equals(v)) return true;
        return false;
    }

    static String topStyle(Context c) {
        String v = sp(c).getString(K_TOP_STYLE, TOP_AURORA);
        return isTopStyle(v) ? v : TOP_AURORA;
    }

    static void setTopStyle(Context c, String v) {
        if (!isTopStyle(v)) v = TOP_AURORA;
        sp(c).edit().putString(K_TOP_STYLE, v).apply();
    }

    static boolean sideEnabled(Context c) {
        return sp(c).getBoolean(K_SIDE_ENABLED, true);
    }

    static void setSideEnabled(Context c, boolean v) {
        sp(c).edit().putBoolean(K_SIDE_ENABLED, v).apply();
    }

    static boolean isAnim(String v) {
        if (v == null) return false;
        for (String s : ANIM_STYLES) if (s.equals(v)) return true;
        return false;
    }

    static String anim(Context c) {
        String v = sp(c).getString(K_ANIM, ANIM_CLASSIC);
        return isAnim(v) ? v : ANIM_CLASSIC;
    }

    static void setAnim(Context c, String v) {
        if (!isAnim(v)) v = ANIM_CLASSIC;
        sp(c).edit().putString(K_ANIM, v).apply();
    }

    static boolean stackAnim(Context c) {
        return ANIM_STACK.equals(anim(c));
    }

    static boolean askedNotif(Context c) {
        return sp(c).getBoolean(K_ASKED_NOTIF, false);
    }

    static void setAskedNotif(Context c) {
        sp(c).edit().putBoolean(K_ASKED_NOTIF, true).apply();
    }

    static synchronized List<Rec> records(Context c) {
        List<Rec> out = new ArrayList<Rec>();
        String raw = sp(c).getString(K_RECORDS, "");
        if (raw == null || raw.length() == 0) return out;
        for (String line : raw.split("\n")) {
            if (line.length() == 0) continue;
            String[] f = line.split("\t", -1);
            if (f.length < 7) continue;
            try {
                Rec r = new Rec();
                r.name = dec(f[0]);
                r.pkg = dec(f[1]);
                r.ver = dec(f[2]);
                r.size = Long.parseLong(f[3]);
                r.time = Long.parseLong(f[4]);
                r.ok = "1".equals(f[5]);
                r.msg = dec(f[6]);
                if (f.length >= 8) {
                    try { r.risk = Integer.parseInt(f[7]); } catch (Throwable t) { r.risk = 0; }
                }
                out.add(r);
            } catch (Throwable t) {
                // 跳过坏行
            }
        }
        return out;
    }

    static synchronized void add(Context c, Rec r) {
        List<Rec> list = records(c);
        list.add(0, r);
        while (list.size() > MAX) list.remove(list.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (Rec x : list) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(enc(x.name)).append('\t')
                    .append(enc(x.pkg)).append('\t')
                    .append(enc(x.ver)).append('\t')
                    .append(x.size).append('\t')
                    .append(x.time).append('\t')
                    .append(x.ok ? '1' : '0').append('\t')
                    .append(enc(x.msg)).append('\t')
                    .append(x.risk);
        }
        sp(c).edit().putString(K_RECORDS, sb.toString()).apply();
    }

    static synchronized void clear(Context c) {
        sp(c).edit().remove(K_RECORDS).apply();
    }

    private static String enc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\t", " ").replace("\r", " ").replace("\n", " ");
    }

    private static String dec(String s) {
        return s == null ? "" : s;
    }
}