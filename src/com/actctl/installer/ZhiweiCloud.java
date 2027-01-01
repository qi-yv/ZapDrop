package com.actctl.installer;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * v13.42：移植自知微安全 CloudHashVerifier.kt —— 云端哈希复核（二级校验层，不替代本地扫描）。
 *
 * 铁律（与知微官方一致）：
 * - 只提交 APK 的 SHA256，禁止上传样本本体；
 * - 仅对本地判定「可疑」（中风险 / 高风险，且不是已确认的精确病毒）的样本触发；干净应用零云端调用；
 * - MalwareBazaar 需要免费 Auth-Key（2026 年起官方 API 强制），VirusTotal v3 需要用户自备 API Key；
 *   未填 Key 的引擎直接跳过，不发起请求、不拖慢安装检测；
 * - 429 / 超时 / 无网 / 401 → 静默降级，保留本地判定，不阻塞、不弹窗。
 */
final class ZhiweiCloud {
    private static final String TAG = "ActCtlZhiweiCloud";
    private static final String PREFS = "launcher_ui";
    private static final String MB_API = "https://mb-api.abuse.ch/api/v1/";
    private static final String VT_API = "https://www.virustotal.com/api/v3/files/";
    private static final int VT_PER_MIN = 4;
    private static final int VT_PER_DAY = 500;
    private static final long[] VT_TIMES = new long[8];
    private static int vtTimeCount = 0;

    private static final String[] SUPER_HIGH_TAGS = {
            "locker", "ransom", "ransomware", "rat", "spyware", "stealer",
            "banker", "banking", "keylogger", "backdoor", "accessibility"
    };

    static final class Verdict {
        String engine;
        String family;
        String detail;
        List<String> tags = new ArrayList<String>();
        boolean malicious;
        boolean superHigh;

        String line() {
            return engine + " 检出 " + detail;
        }
    }

    private ZhiweiCloud() { }

    static boolean enabled(Context ctx) {
        try {
            return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean("cloudRecheck", true);
        } catch (Throwable t) {
            return true;
        }
    }

    static String mbKey(Context ctx) {
        try {
            return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString("mbAuthKey", "");
        } catch (Throwable t) {
            return "";
        }
    }

    static String vtKey(Context ctx) {
        try {
            return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString("vtApiKey", "");
        } catch (Throwable t) {
            return "";
        }
    }

    static boolean hasEngineKey(Context ctx) {
        return mbKey(ctx).trim().length() > 0 || vtKey(ctx).trim().length() > 0;
    }

    /**
     * 对本地可疑样本做云端哈希复核；只查已填 Key 的引擎，异常全部吞掉返回 null。
     * 返回最严重的恶意判定；无命中/不可用返回 null。
     */
    static Verdict recheck(Context ctx, File apk, String sha256) {
        if (ctx == null || !enabled(ctx) || !hasEngineKey(ctx)) return null;
        String sha = sha256;
        if (sha == null || sha.length() != 64) sha = sha256(apk);
        if (sha == null || sha.length() != 64) return null;
        sha = sha.toLowerCase();
        Verdict best = null;
        String mb = mbKey(ctx).trim();
        if (mb.length() > 0) {
            try {
                Verdict v = queryMalwareBazaar(sha, mb);
                Log.d(TAG, "MB sha=" + sha.substring(0, 12) + " " + (v == null ? "null" : v.detail));
                if (v != null && v.malicious) best = v;
            } catch (Throwable t) {
                Log.w(TAG, "MB fail", t);
            }
        }
        String vt = vtKey(ctx).trim();
        if (vt.length() > 0 && vtQuotaOk(ctx)) {
            try {
                Verdict v = queryVirusTotal(sha, vt);
                Log.d(TAG, "VT sha=" + sha.substring(0, 12) + " " + (v == null ? "null" : v.detail));
                if (v != null && v.malicious && (best == null || v.superHigh || !best.superHigh)) best = v;
            } catch (Throwable t) {
                Log.w(TAG, "VT fail", t);
            }
        }
        return best;
    }

    /** ① MalwareBazaar (abuse.ch)：POST query=get_info&hash=sha256，Auth-Key 头为用户免费 Key */
    private static Verdict queryMalwareBazaar(String sha, String authKey) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(MB_API).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3500);
            conn.setDoOutput(true);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setRequestProperty("Auth-Key", authKey);
            byte[] data = ("query=get_info&hash=" + sha).getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(data.length);
            OutputStream os = conn.getOutputStream();
            try { os.write(data); os.flush(); } finally { try { os.close(); } catch (Throwable t) { } }
            int code = conn.getResponseCode();
            if (code != 200) return null;
            String body = readAll(conn.getInputStream());
            JSONObject j = new JSONObject(body);
            String status = j.optString("query_status", "");
            if (!"ok".equals(status)) return null;
            JSONArray dataArr = j.optJSONArray("data");
            if (dataArr == null || dataArr.length() == 0) return null;
            JSONObject first = dataArr.optJSONObject(0);
            if (first == null) return null;
            String sig = first.optString("signature", "");
            if (sig.length() == 0 || "null".equals(sig)) sig = "";
            String fileName = first.optString("file_name", "");
            List<String> tags = new ArrayList<String>();
            JSONArray tagArr = first.optJSONArray("tags");
            if (tagArr != null) {
                for (int i = 0; i < tagArr.length(); i++) {
                    String t = tagArr.optString(i, "");
                    if (t.length() > 0) tags.add(t);
                }
            }
            if (sig.length() == 0 && tags.isEmpty()) return null; // hash_not_found / 未收录
            Verdict v = new Verdict();
            v.engine = "MalwareBazaar";
            v.family = sig.length() > 0 ? sig : "未知家族";
            v.tags = tags;
            v.malicious = true;
            v.superHigh = anySuperHigh(tags) || containsSuperHigh(v.family.toLowerCase());
            v.detail = v.family + (tags.isEmpty() ? "" : "（" + join(tags, "/") + "）")
                    + (fileName.length() > 0 ? " · " + fileName : "");
            return v;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable t) { }
        }
    }

    /** ③ VirusTotal v3：GET /api/v3/files/<sha>，x-apikey 头；严格 4 次/分 + 500 次/日 */
    private static Verdict queryVirusTotal(String sha, String apiKey) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(VT_API + sha).openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3500);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("x-apikey", apiKey);
            int code = conn.getResponseCode();
            if (code != 200) return null; // 404 未收录 / 429 限流 / 401 Key 无效
            String body = readAll(conn.getInputStream());
            JSONObject j = new JSONObject(body);
            JSONObject attrs = j.optJSONObject("data") == null ? null : j.optJSONObject("data").optJSONObject("attributes");
            if (attrs == null) return null;
            JSONObject stats = attrs.optJSONObject("last_analysis_stats");
            int mal = stats == null ? 0 : stats.optInt("malicious", 0);
            if (mal <= 0) return null;
            String label = attrs.optString("suggested_threat_label", "");
            List<String> tags = new ArrayList<String>();
            JSONArray tagArr = attrs.optJSONArray("tags");
            if (tagArr != null) {
                for (int i = 0; i < tagArr.length(); i++) {
                    String t = tagArr.optString(i, "");
                    if (t.length() > 0) tags.add(t);
                }
            }
            Verdict v = new Verdict();
            v.engine = "VirusTotal";
            v.family = label.length() > 0 ? label : "未知家族";
            v.tags = tags;
            v.malicious = true;
            v.superHigh = mal >= 5 || anySuperHigh(tags) || containsSuperHigh(label.toLowerCase());
            v.detail = mal + " 家引擎报毒" + (label.length() > 0 ? "（" + label + "）" : "");
            return v;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable t) { }
        }
    }

    private static synchronized boolean vtQuotaOk(Context ctx) {
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
            String saved = p.getString("vtDailyDate", "");
            int count = p.getInt("vtDailyCount", 0);
            if (!today.equals(saved)) {
                count = 0;
                p.edit().putString("vtDailyDate", today).putInt("vtDailyCount", 0).apply();
            }
            if (count >= VT_PER_DAY) return false;
            long now = System.currentTimeMillis();
            int kept = 0;
            for (int i = 0; i < vtTimeCount; i++) {
                if (now - VT_TIMES[i] <= 60000L && kept < VT_TIMES.length) VT_TIMES[kept++] = VT_TIMES[i];
            }
            vtTimeCount = kept;
            if (vtTimeCount >= VT_PER_MIN) return false;
            if (vtTimeCount < VT_TIMES.length) VT_TIMES[vtTimeCount++] = now;
            p.edit().putInt("vtDailyCount", count + 1).apply();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean anySuperHigh(List<String> tags) {
        for (String t : tags) {
            if (t != null && containsSuperHigh(t.toLowerCase())) return true;
        }
        return false;
    }

    private static boolean containsSuperHigh(String s) {
        if (s == null) return false;
        for (String k : SUPER_HIGH_TAGS) {
            if (s.contains(k)) return true;
        }
        return false;
    }

    private static String readAll(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        try {
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
        } finally {
            try { br.close(); } catch (Throwable t) { }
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

    private static String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            } finally {
                try { in.close(); } catch (Throwable t) { }
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                int v = b & 0xff;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }
}
