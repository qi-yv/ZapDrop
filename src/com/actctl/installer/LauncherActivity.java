package com.actctl.installer;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import rikka.shizuku.Shizuku;

/**
 * 主界面：暖白极简（WebView 壳 + 原生桥接）。
 * UI 为 assets/app.html 的单文件界面（含 iOS 26 Liquid Glass 底栏），
 * 所有真实能力（Shizuku 激活 / 控制器 / 记录 / 权限 / 安装器接管 / 弹窗设置）走 AndroidHost 桥接。
 */
public class LauncherActivity extends Activity {
    static final int REQ_PERM = 1001;
    static final int REQ_NOTIF = 1002;
    static final int REQ_PICK = 1003;
    static final String TAG = "ZapDrop";

    // 设置页「获取更新」检查路径：优先读仓库 update.json（raw / jsDelivr 双通道），不可用时回退 GitHub Releases API
    static final String[] UPDATE_MANIFEST_URLS = {
            "https://raw.githubusercontent.com/qi-yv/ZapDrop/main/update.json",
            "https://cdn.jsdelivr.net/gh/qi-yv/ZapDrop@latest/update.json"
    };
    static final String UPDATE_API_URL = "https://api.github.com/repos/qi-yv/ZapDrop/releases/latest";
    static final String UPDATE_FALLBACK_URL = "https://github.com/qi-yv/ZapDrop/releases/latest";

    final Handler ui = new Handler(Looper.getMainLooper());
    volatile boolean updateChecking = false;
    FrameLayout root;
    WebView web;
    boolean pageReady = false;
    int topInset = 0, bottomInset = 0;

    volatile boolean activating = false;
    volatile boolean launching = false;
    volatile boolean stopping = false;
    static final int THEME_BG_DARK = 0xFF171916;
    static final int THEME_BG_LIGHT = 0xFFF5F4EF;
    boolean darkTheme = false;
    boolean overlayGrantTried = false;
    CtlUtil.Status lastStatus = new CtlUtil.Status();

    final Runnable actWatch = new Runnable() {
        public void run() {
            if (activating || launching) {
                activating = false;
                launching = false;
                jsToast("激活超时，请重试");
                refreshStatusAsync();
            }
        }
    };

    final Shizuku.OnRequestPermissionResultListener permListener = new Shizuku.OnRequestPermissionResultListener() {
        public void onRequestPermissionResult(int requestCode, int grantResult) {
            if (requestCode != REQ_PERM) return;
            ui.removeCallbacks(actWatch);
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                if (!activating && !lastStatus.kindActive()) {
                    activating = true;
                    jsSetActivating(true);
                }
                jsToast("Shizuku 已授权，正在启动控制器…");
                ui.postDelayed(actWatch, 30000);
                launchController(false);
            } else {
                activating = false;
                launching = false;
                ui.removeCallbacks(actWatch);
                jsSetActivating(false);
                jsToast("Shizuku 授权被拒绝");
                refreshStatusAsync();
            }
        }
    };

    // =====================================================================
    // 生命周期
    // =====================================================================

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        darkTheme = resolveDarkTheme();
        setupWindow();
        // 首帧之前就把系统栏安全区算好：页面 <head> 里同步读取，避免加载完成才撑开状态栏导致整页下移
        try {
            WindowMetrics wm = getWindowManager().getCurrentWindowMetrics();
            Insets pre = wm.getWindowInsets().getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            topInset = pre.top;
            bottomInset = pre.bottom;
        } catch (Throwable t) { }
        root = new FrameLayout(this);
        root.setBackgroundColor(themeBg(darkTheme));
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public WindowInsets onApplyWindowInsets(View v, WindowInsets in) {
                Insets sb = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                topInset = sb.top;
                bottomInset = sb.bottom;
                pushInsets();
                return WindowInsets.CONSUMED;
            }
        });
        buildWeb();
        setContentView(root);
        root.requestApplyInsets();
        Shizuku.addRequestPermissionResultListener(permListener);
        setBarIconsDark(darkTheme);
    }

    int themeBg(boolean dark) {
        return dark ? THEME_BG_DARK : THEME_BG_LIGHT;
    }

    /** 读取原生保存的主题选择，提前决定窗口/WebView 底色，避免重启时闪白 */
    boolean resolveDarkTheme() {
        try {
            String t = getSharedPreferences("launcher_ui", MODE_PRIVATE).getString("theme", "light");
            if ("dark".equals(t)) return true;
            if ("system".equals(t)) return systemDark();
        } catch (Throwable ignored) { }
        return false;
    }

    /** 系统当前是否处于深色模式（以应用资源配置的 uiMode 为准） */
    boolean systemDark() {
        try {
            int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            return mode == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return false;
        }
    }

    boolean effectiveDarkTheme() {
        try {
            String t = uiPrefs().getString("theme", "light");
            if ("dark".equals(t)) return true;
            if ("system".equals(t)) return systemDark();
        } catch (Throwable ignored) { }
        return false;
    }

    void pushSystemDarkToPage() {
        if (!pageReady) return;
        evalJs("window.__app&&window.__app.setSystemDark&&window.__app.setSystemDark("
                + (systemDark() ? "1" : "0") + ");");
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean dark = newConfig != null
                ? ((newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
                : systemDark();
        // 跟随系统时页面会切深浅；固定浅色/深色时保持原样
        try {
            String t = uiPrefs().getString("theme", "light");
            darkTheme = "dark".equals(t) || ("system".equals(t) && dark);
            applyThemeSurface(darkTheme);
            setBarIconsDark(darkTheme);
        } catch (Throwable ignored) { }
        if (pageReady) {
            evalJs("window.__app&&window.__app.setSystemDark&&window.__app.setSystemDark("
                    + (dark ? "1" : "0") + ");");
        }
    }

    void applyThemeSurface(boolean dark) {
        int c = themeBg(dark);
        try { if (getWindow() != null) getWindow().setBackgroundDrawable(new ColorDrawable(c)); } catch (Throwable t) { }
        try { if (root != null) root.setBackgroundColor(c); } catch (Throwable t) { }
        try { if (web != null) web.setBackgroundColor(c); } catch (Throwable t) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pageReady) {
            pushSystemDarkToPage();
            refreshStatusAsync();
        }
        maybeAskNotifications();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && pageReady) refreshStatusAsync();
    }

    @Override
    protected void onDestroy() {
        try { Shizuku.removeRequestPermissionResultListener(permListener); } catch (Throwable t) { }
        if (web != null) {
            try {
                web.removeJavascriptInterface("AndroidHost");
                web.stopLoading();
                web.destroy();
            } catch (Throwable t) { }
            web = null;
        }
        pageReady = false;
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null) return;
        ArrayList<Uri> uris = new ArrayList<Uri>();
        ClipData cd = data.getClipData();
        if (cd != null) {
            for (int i = 0; i < cd.getItemCount(); i++) {
                Uri u = cd.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) {
            jsToast("没有选择文件");
            return;
        }
        Intent it = new Intent(this, InstallActivity.class);
        if (uris.size() == 1) {
            it.setAction(Intent.ACTION_VIEW);
            it.setDataAndType(uris.get(0), CtlUtil.APK_MIME);
            it.setClipData(ClipData.newRawUri("apk", uris.get(0)));
        } else {
            it.setAction(Intent.ACTION_SEND_MULTIPLE);
            it.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            it.setType(CtlUtil.APK_MIME);
        }
        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        it.putExtra("ixc", CtlUtil.mkToken());
        try {
            startActivity(it);
        } catch (Throwable t) {
            jsToast("无法打开安装弹窗：" + t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF) refreshStatusAsync();
    }

    @Override
    public void onBackPressed() {
        if (!pageReady || web == null) {
            superBack();
            return;
        }
        try {
            web.evaluateJavascript(
                    "(function(){try{return (window.__app&&window.__app.back&&window.__app.back())?'1':'0';}catch(e){return '0';}})()",
                    new ValueCallback<String>() {
                        public void onReceiveValue(String value) {
                            if (!"\"1\"".equals(value)) superBack();
                        }
                    });
        } catch (Throwable t) {
            superBack();
        }
    }

    void superBack() {
        try { LauncherActivity.super.onBackPressed(); } catch (Throwable t) { finish(); }
    }

    // =====================================================================
    // 窗口 / 状态栏
    // =====================================================================

    void setupWindow() {
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(themeBg(darkTheme)));
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            w.setStatusBarContrastEnforced(false);
            w.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        }
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    void setBarIconsDark(boolean darkMode) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    c.setSystemBarsAppearance(darkMode ? 0 : mask, mask);
                }
            } else {
                int flags = getWindow().getDecorView().getSystemUiVisibility();
                if (darkMode) flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                else flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                getWindow().getDecorView().setSystemUiVisibility(flags);
            }
        } catch (Throwable t) { }
    }

    float density() {
        return getResources().getDisplayMetrics().density;
    }

    void pushInsets() {
        if (!pageReady || web == null) return;
        float d = density();
        final String js = "window.__app&&window.__app.setInsets&&window.__app.setInsets("
                + (topInset / d) + "," + (bottomInset / d) + ");";
        runOnUiThread(new Runnable() {
            public void run() { evalJs(js); }
        });
    }

    // =====================================================================
    // WebView
    // =====================================================================

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    void buildWeb() {
        web = new WebView(this);
        web.setBackgroundColor(themeBg(darkTheme));
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setTextZoom(100);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);

        web.addJavascriptInterface(new HostBridge(), "AndroidHost");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageReady = true;
                pushInsets();
                refreshStatusAsync();
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.loadUrl("file:///android_asset/app.html");
    }

    void evalJs(final String js) {
        if (!pageReady || web == null) return;
        try {
            web.evaluateJavascript(js, null);
        } catch (Throwable t) { }
    }

    void pushStateJson(final JSONObject st) {
        if (st == null) return;
        final String js = "window.__app&&window.__app.applyState&&window.__app.applyState(" + st.toString() + ");";
        runOnUiThread(new Runnable() {
            public void run() { evalJs(js); }
        });
    }

    void jsToast(String msg) {
        if (msg == null) return;
        if (!pageReady) {
            try { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); } catch (Throwable t) { }
            return;
        }
        final String js = "window.__app&&window.__app.toast&&window.__app.toast(" + JSONObject.quote(msg) + ");";
        runOnUiThread(new Runnable() {
            public void run() { evalJs(js); }
        });
    }

    void jsSetActivating(boolean on) {
        final String js = "window.__app&&window.__app.setActivating&&window.__app.setActivating(" + (on ? "true" : "false") + ");";
        runOnUiThread(new Runnable() {
            public void run() { evalJs(js); }
        });
    }

    /** 未激活时禁用 InstallActivity 入口，系统里点 APK 不会再出现本应用，完全交回系统安装器 */
    void setInstallActivityEnabled(boolean enabled) {
        try {
            getPackageManager().setComponentEnabledSetting(
                    new ComponentName(this, InstallActivity.class),
                    enabled ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP);
        } catch (Throwable t) { }
    }

    void toast(String s) {
        try { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); } catch (Throwable t) { }
    }

    // =====================================================================
    // JS 桥
    // =====================================================================

    final class HostBridge {
        /** 首帧同步安全区（px 字符串 "top,bottom"），页面 head 内即可拿到，避免加载后再撑开造成下移 */
        @JavascriptInterface
        public String getInsets() {
            float d = density();
            return (topInset / d) + "," + (bottomInset / d);
        }

        @JavascriptInterface
        public String getPrefs() {
            return buildPrefs().toString();
        }

        @JavascriptInterface
        public String getSystemDark() {
            return systemDark() ? "1" : "0";
        }

        @JavascriptInterface
        public void setPref(String key, String value) {
            if (key == null) return;
            try {
                if ("theme".equals(key) || "nav".equals(key) || "card".equals(key)) {
                    uiPrefs().edit().putString(key, value == null ? "" : value).apply();
                } else if ("top".equals(key)) {
                    InstallStore.setTopStyle(LauncherActivity.this, value);
                } else if ("side".equals(key)) {
                    InstallStore.setSideStyle(LauncherActivity.this, value);
                } else if ("anim".equals(key)) {
                    InstallStore.setAnim(LauncherActivity.this, value);
                } else if ("silent".equals(key)) {
                    InstallStore.setSilent(LauncherActivity.this, truthy(value));
                } else if ("overlayResult".equals(key)) {
                    InstallStore.setOverlayResult(LauncherActivity.this, truthy(value));
                } else if ("sideEnabled".equals(key)) {
                    InstallStore.setSideEnabled(LauncherActivity.this, truthy(value));
                } else if ("cloudOn".equals(key)) {
                    uiPrefs().edit().putBoolean("cloudOn", truthy(value)).apply();
                } else if ("autoCleanApk".equals(key)) {
                    ApkCleanup.setEnabled(LauncherActivity.this, truthy(value));
                } else if ("cloudRecheck".equals(key) || "builtinWhitelist".equals(key)) {
                    uiPrefs().edit().putBoolean(key, truthy(value)).apply();
                } else if ("mbAuthKey".equals(key) || "vtApiKey".equals(key)) {
                    uiPrefs().edit().putString(key, value == null ? "" : value.trim()).apply();
                }
            } catch (Throwable t) { }
        }

        @JavascriptInterface
        public void refreshState() {
            ui.post(new Runnable() { public void run() { refreshStatusAsync(); } });
        }

        @JavascriptInterface
        public void activateService() {
            ui.post(new Runnable() { public void run() { requestActivation(); } });
        }

        @JavascriptInterface
        public void stopService() {
            ui.post(new Runnable() { public void run() { stopServiceInternal(); } });
        }

        @JavascriptInterface
        public void toggleService() {
            ui.post(new Runnable() { public void run() { requestActivation(); } });
        }

        @JavascriptInterface
        public void runSelfCheck() {
            ui.post(new Runnable() { public void run() { runSelfCheckAsync(); } });
        }

        @JavascriptInterface
        public void openPermission(final String key) {
            ui.post(new Runnable() { public void run() { openPermissionInternal(key); } });
        }

        @JavascriptInterface
        public void pickApk() {
            ui.post(new Runnable() { public void run() { pickApkInternal(); } });
        }

        @JavascriptInterface
        public void clearRecords() {
            ui.post(new Runnable() {
                public void run() {
                    InstallStore.clear(LauncherActivity.this);
                    jsToast("已清空安装记录");
                    refreshStatusAsync();
                }
            });
        }

        @JavascriptInterface
        public void checkUpdate() {
            ui.post(new Runnable() {
                public void run() {
                    if (updateChecking) return;
                    updateChecking = true;
                    new Thread(new Runnable() {
                        public void run() {
                            final UpdateInfo info = fetchLatestRelease();
                            ui.post(new Runnable() {
                                public void run() {
                                    updateChecking = false;
                                    String cur = appVersion();
                                    if (info.error != null && info.error.length() > 0) {
                                        dispatchUpdateResult("error", cur, "", info.error);
                                    } else if (compareVersions(info.version, cur) > 0) {
                                        dispatchUpdateResult("available", info.version, info.url, info.fallbackUrl);
                                    } else {
                                        dispatchUpdateResult("latest", cur, info.url, info.fallbackUrl);
                                    }
                                }
                            });
                        }
                    }, "actctl-update-check").start();
                }
            });
        }

        @JavascriptInterface
        public void openUpdateUrl(final String url, final String fallback) {
            ui.post(new Runnable() {
                public void run() {
                    String target = safeUpdateUrl(url);
                    if (target.length() == 0) target = safeUpdateUrl(fallback);
                    if (target.length() == 0) target = UPDATE_FALLBACK_URL;
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Throwable t) {
                        jsToast("无法打开浏览器，请手动访问 GitHub Releases");
                    }
                }
            });
        }

        @JavascriptInterface
        public String zhiweiNote() {
            try { return ZhiweiScanner.dbNote(LauncherActivity.this); } catch (Throwable t) { return ""; }
        }

        @JavascriptInterface
        public void updateZhiweiDb() {
            new Thread(new Runnable() {
                public void run() {
                    final String res = ZhiweiScanner.updateDb(LauncherActivity.this);
                    ui.post(new Runnable() {
                        public void run() {
                            jsToast(res);
                            try {
                                String note = JSONObject.quote(ZhiweiScanner.dbNote(LauncherActivity.this));
                                evalJs("window.__app&&window.__app.setZhiweiNote&&window.__app.setZhiweiNote(" + note + ");");
                            } catch (Throwable t) { }
                        }
                    });
                }
            }, "actctl-zwdb").start();
        }

        @JavascriptInterface
        public void setBars(final String dark) {
            final boolean darkMode = truthy(dark);
            ui.post(new Runnable() {
                public void run() {
                    darkTheme = darkMode;
                    applyThemeSurface(darkMode);
                    setBarIconsDark(darkMode);
                }
            });
        }
    }

    static boolean truthy(String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v);
    }

    SharedPreferences uiPrefs() {
        return getSharedPreferences("launcher_ui", MODE_PRIVATE);
    }

    JSONObject buildPrefs() {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences p = uiPrefs();
            o.put("theme", p.getString("theme", "light"));
            o.put("nav", p.getString("nav", "glass"));
            o.put("card", p.getString("card", "service"));
            o.put("top", InstallStore.topStyle(this));
            o.put("side", InstallStore.sideStyle(this));
            o.put("anim", InstallStore.anim(this));
            o.put("silent", InstallStore.silent(this));
            o.put("overlayResult", InstallStore.overlayResult(this));
            o.put("sideEnabled", InstallStore.sideEnabled(this));
            o.put("cloudOn", p.getBoolean("cloudOn", true));
            o.put("autoCleanApk", p.getBoolean("autoCleanApk", true));
            o.put("cloudRecheck", p.getBoolean("cloudRecheck", true));
            o.put("builtinWhitelist", p.getBoolean("builtinWhitelist", true));
            o.put("mbAuthKey", p.getString("mbAuthKey", ""));
            o.put("vtApiKey", p.getString("vtApiKey", ""));
            o.put("zhiweiDb", ZhiweiScanner.dbNote(this));
            o.put("version", appVersion());
            o.put("device", deviceName());
            o.put("android", Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE);
            o.put("kernel", kernelVersion());
        } catch (Throwable t) { }
        return o;
    }

    JSONObject buildState(CtlUtil.Status s, boolean overlay, boolean notif) {
        JSONObject o = new JSONObject();
        try {
            o.put("active", s.kindActive());
            o.put("activating", activating && !s.kindActive());
            o.put("shizuku", s.shizuku);
            o.put("granted", s.granted);
            o.put("root", s.rootAvailable());
            o.put("rootDirect", s.rootDirect);
            o.put("rootShizuku", s.rootShizuku);
            o.put("preferredUid", s.preferredUid());
            o.put("activeUid", s.activeUid());
            o.put("identity", s.serviceIdentity());
            o.put("alive", s.alive);
            o.put("verOk", s.verOk);
            o.put("pid", s.pid == null ? "" : s.pid);
            o.put("uid", s.uidLabel());
            o.put("shizukuVer", shizukuVer());
            o.put("overlay", overlay);
            o.put("notif", notif);
            o.put("silent", InstallStore.silent(this));
            o.put("overlayResult", InstallStore.overlayResult(this));
            o.put("sideEnabled", InstallStore.sideEnabled(this));
            o.put("version", appVersion());
            o.put("device", deviceName());
            o.put("android", Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE);
            o.put("kernel", kernelVersion());
            JSONArray arr = new JSONArray();
            List<InstallStore.Rec> rs = InstallStore.records(this);
            for (int i = 0; i < rs.size(); i++) {
                InstallStore.Rec r = rs.get(i);
                JSONObject j = new JSONObject();
                j.put("name", r.name == null ? "" : r.name);
                j.put("pkg", r.pkg == null ? "" : r.pkg);
                j.put("ver", r.ver == null ? "" : r.ver);
                j.put("size", r.size);
                j.put("time", r.time);
                j.put("ok", r.ok);
                j.put("risk", r.ok ? r.risk : 0);
                j.put("msg", r.msg == null ? "" : r.msg);
                arr.put(j);
            }
            o.put("records", arr);
        } catch (Throwable t) { }
        return o;
    }

    // =====================================================================
    // 设备 / 版本文案
    // =====================================================================

    String appVersion() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            if (v != null && v.length() > 0) return v;
        } catch (Throwable t) { }
        return "13.77";
    }

    static class UpdateInfo {
        String version = "";
        String url = "";
        String fallbackUrl = "";
        String pageUrl = "";
        String error = "";
    }

    /** 读取更新源文本；失败返回 null 并记录日志 */
    String httpGetText(String endpoint, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(endpoint);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setRequestProperty("User-Agent", "ZapDrop/" + appVersion());
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "update fetch HTTP " + code + " @ " + endpoint);
                return null;
            }
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "update fetch fail @ " + endpoint + ": " + t);
            return null;
        } finally {
            if (conn != null) { try { conn.disconnect(); } catch (Throwable t) { } }
        }
    }

    /** 依次读取 update.json（GitHub raw / jsDelivr），都失败时回退 GitHub Releases 最新发布接口 */
    UpdateInfo fetchLatestRelease() {
        UpdateInfo info = new UpdateInfo();
        for (int i = 0; i < UPDATE_MANIFEST_URLS.length; i++) {
            String body = httpGetText(UPDATE_MANIFEST_URLS[i], 5000);
            if (body == null || body.length() == 0) continue;
            try {
                JSONObject obj = new JSONObject(body);
                String ver = normalizeVersion(obj.optString("version", ""));
                if (ver.length() == 0) continue;
                info.version = ver;
                info.url = obj.optString("url", "").trim();
                info.fallbackUrl = obj.optString("fallback_url", "").trim();
                info.pageUrl = obj.optString("page", "").trim();
                if (info.url.length() == 0) info.url = info.fallbackUrl;
                if (info.fallbackUrl.length() == 0 && info.pageUrl.length() > 0) info.fallbackUrl = info.pageUrl;
                if (info.url.length() == 0) info.url = UPDATE_FALLBACK_URL;
                return info;
            } catch (Throwable t) {
                Log.w(TAG, "update manifest parse fail @" + UPDATE_MANIFEST_URLS[i] + ": " + t);
            }
        }
        String body = httpGetText(UPDATE_API_URL, 5000);
        if (body != null && body.length() > 0) {
            try {
                JSONObject obj = new JSONObject(body);
                info.version = normalizeVersion(obj.optString("tag_name", ""));
                if (info.version.length() == 0) {
                    info.error = "检查更新失败：版本信息无效";
                    return info;
                }
                String htmlUrl = obj.optString("html_url", "").trim();
                String apkUrl = "";
                JSONArray assets = obj.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a == null) continue;
                        String name = a.optString("name", "");
                        String dl = a.optString("browser_download_url", "").trim();
                        if (name.toLowerCase().endsWith(".apk") && dl.length() > 0) {
                            apkUrl = dl;
                            break;
                        }
                    }
                }
                info.url = apkUrl.length() > 0 ? apkUrl : (htmlUrl.length() > 0 ? htmlUrl : UPDATE_FALLBACK_URL);
                info.fallbackUrl = htmlUrl.length() > 0 ? htmlUrl : UPDATE_FALLBACK_URL;
                info.pageUrl = htmlUrl;
                return info;
            } catch (Throwable t) {
                Log.w(TAG, "update api parse fail: " + t);
            }
        }
        info.error = "检查更新失败，请检查网络后重试";
        return info;
    }

    static String normalizeVersion(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        int end = 0;
        boolean dot = false;
        while (end < s.length()) {
            char c = s.charAt(end);
            if (c >= '0' && c <= '9') { dot = false; end++; }
            else if (c == '.' && end > 0 && !dot) { dot = true; end++; }
            else break;
        }
        while (end > 0 && s.charAt(end - 1) == '.') end--;
        return s.substring(0, end);
    }

    static int compareVersions(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = 0, vb = 0;
            try { va = i < pa.length ? Integer.parseInt(pa[i]) : 0; } catch (Throwable t) { }
            try { vb = i < pb.length ? Integer.parseInt(pb[i]) : 0; } catch (Throwable t) { }
            if (va != vb) return va > vb ? 1 : -1;
        }
        return 0;
    }

    static String safeUpdateUrl(String raw) {
        String u = raw == null ? "" : raw.trim();
        if (u.equals("https://github.com/qi-yv/ZapDrop")
                || u.startsWith("https://github.com/qi-yv/ZapDrop/")
                || u.startsWith("https://api.github.com/repos/qi-yv/ZapDrop/")
                || u.startsWith("https://raw.githubusercontent.com/qi-yv/ZapDrop/")
                || u.startsWith("https://cdn.jsdelivr.net/gh/qi-yv/ZapDrop@")) {
            return u;
        }
        return "";
    }

    void dispatchUpdateResult(String status, String version, String url, String fallbackUrl) {
        try {
            JSONObject o = new JSONObject();
            o.put("status", status == null ? "error" : status);
            o.put("version", version == null ? "" : version);
            o.put("url", url == null ? "" : url);
            o.put("fallback", fallbackUrl == null ? "" : fallbackUrl);
            evalJs("window.__app&&window.__app.onUpdateResult&&window.__app.onUpdateResult(" + o.toString() + ");");
        } catch (Throwable t) { }
        if ("available".equals(status)) jsToast("发现新版本 v" + version);
        else if ("latest".equals(status)) jsToast("当前已是最新版本 v" + version);
        else jsToast("检查更新失败，请检查网络后重试");
    }

    String deviceName() {
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        String mfr = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        // 1) 厂商市场名（vivo: ro.vivo.market.name）
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getMethod("get", String.class, String.class);
            String mk = (String) get.invoke(null, "ro.vivo.market.name", "");
            if (mk != null && mk.trim().length() > 0) return mk.trim();
        } catch (Throwable t) { }
        // 2) 蓝厂内部型号 → 上市机型名
        if ("V2352A".equalsIgnoreCase(model)) return "iQOO Z9 Turbo";
        if ("V2046A".equalsIgnoreCase(model)) return "vivo X60";
        if (model.length() == 0) return mfr;
        if (mfr.length() == 0) return model;
        if (model.toLowerCase().startsWith(mfr.toLowerCase())) return model;
        return Character.toUpperCase(mfr.charAt(0)) + mfr.substring(1) + " " + model;
    }

    String kernelVersion() {
        try {
            String k = System.getProperty("os.version");
            return k == null ? "" : k;
        } catch (Throwable t) {
            return "";
        }
    }

    String shizukuVer() {
        try {
            int v = Shizuku.getVersion();
            if (v > 0) return String.valueOf(v);
        } catch (Throwable t) { }
        return "-";
    }

    boolean notifGranted() {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
            }
        } catch (Throwable t) { }
        return true;
    }

    boolean overlayGranted() {
        try { return Settings.canDrawOverlays(this); } catch (Throwable t) { return false; }
    }

    // =====================================================================
    // 状态探测 / 激活 / 停止
    // =====================================================================

    boolean keepAliveStarted = false;

    /** v13.55：控制器激活时由主页（前台）启动常驻前台服务，保活 App 进程，避免 vivo 冻结后广播收不到 */
    void startKeepAlive() {
        if (keepAliveStarted) return;
        keepAliveStarted = true;
        try {
            Intent i = new Intent(this, NoticeService.class);
            i.setAction(NoticeService.ACTION_KEEP);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable t) {
            keepAliveStarted = false;
        }
    }

    void stopKeepAlive() {
        keepAliveStarted = false;
        try { stopService(new Intent(this, NoticeService.class)); } catch (Throwable t) { }
    }

    void refreshStatusAsync() {
        new Thread(new Runnable() {
            public void run() {
                final CtlUtil.Status s = CtlUtil.probe(LauncherActivity.this);
                if (s.kindActive()) {
                    AndroidDataBridge.syncIfStale(LauncherActivity.this, 15000L);
                }
                final boolean ov = overlayGranted();
                final boolean nf = notifGranted();
                final JSONObject st = buildState(s, ov, nf);
                ui.post(new Runnable() {
                    public void run() {
                        if (s.kindActive()) {
                            activating = false;
                            launching = false;
                            ui.removeCallbacks(actWatch);
                            try { st.put("activating", false); } catch (Throwable t) { }
                            setInstallActivityEnabled(true);
                            tryAutoGrantOverlay();
                        } else {
                            if (activating) {
                                try { st.put("activating", true); } catch (Throwable t) { }
                            } else if (!stopping) {
                                setInstallActivityEnabled(false);
                            }
                        }
                        lastStatus = s;
                        pushStateJson(st);
                    }
                });
            }
        }, "actctl-probe").start();
    }

    void requestActivation() {
        if (stopping) { jsToast("正在关闭服务…"); return; }
        if (lastStatus.kindActive()) return;
        if (activating) { jsToast("正在激活中，请稍候…"); return; }
        activating = true;
        launching = false;
        jsSetActivating(true);
        ui.removeCallbacks(actWatch);
        ui.postDelayed(actWatch, 40000);
        new Thread(new Runnable() {
            public void run() {
                // 后台按 UID 选通道：root 管理器直授（0）> Shizuku root（0）> Shizuku shell（2000）
                final CtlUtil.Status s = CtlUtil.probe(LauncherActivity.this, true);
                ui.post(new Runnable() {
                    public void run() {
                        if (!activating || stopping) return;
                        if (s.rootDirect) {
                            jsToast("检测到 Root 权限，正在以 root 激活…");
                            launchController(false);
                            return;
                        }
                        if (s.shizuku && s.granted) {
                            jsToast(s.rootShizuku ? "检测到 root Shizuku，正在激活…" : "正在激活服务…");
                            launchController(false);
                            return;
                        }
                        if (s.shizuku && !s.granted) {
                            jsToast("正在申请 Shizuku 授权…");
                            ui.removeCallbacks(actWatch);
                            ui.postDelayed(actWatch, 30000);
                            try {
                                Shizuku.requestPermission(REQ_PERM);
                            } catch (Throwable t) {
                                activating = false;
                                launching = false;
                                ui.removeCallbacks(actWatch);
                                jsSetActivating(false);
                                jsToast("申请授权失败：" + t);
                                refreshStatusAsync();
                            }
                            return;
                        }
                        activating = false;
                        launching = false;
                        ui.removeCallbacks(actWatch);
                        jsSetActivating(false);
                        jsToast("未检测到 root 授权，Shizuku 也未运行；可在 root 管理器授权后重试");
                        refreshStatusAsync();
                    }
                });
            }
        }, "actctl-activate-pick").start();
    }

    /** 彻底关闭：解除 ActivityController、停控制器/前台服务/悬浮窗、恢复系统状态、撤销 Shizuku 授权，安装全部交回系统安装器 */
    void stopServiceInternal() {
        if (stopping) return;
        stopping = true;
        activating = false;
        launching = false;
        ui.removeCallbacks(actWatch);
        jsSetActivating(false);
        jsToast("正在关闭服务…");
        new Thread(new Runnable() {
            public void run() {
                final String ctlDir = CtlUtil.ctlDir(LauncherActivity.this);
                try {
                    // 1) 直接由 App 写 shutdown.cmd（App 拥有该目录，避免 Shizuku shell 写文件超时），让控制器自己解除接管后退出
                    try {
                        java.io.File dir = new java.io.File(ctlDir);
                        if (!dir.exists()) dir.mkdirs();
                        java.io.File cmdFile = new java.io.File(dir, "shutdown.cmd");
                        java.io.FileOutputStream fos = new java.io.FileOutputStream(cmdFile, false);
                        try {
                            fos.write("cmd=shutdown\n".getBytes("UTF-8"));
                            fos.flush();
                        } finally {
                            fos.close();
                        }
                        try { android.system.Os.chmod(cmdFile.getAbsolutePath(), 0666); } catch (Throwable t) { }
                    } catch (Throwable t) { }
                    // 等控制器自己解除 ActivityController、恢复状态栏/冻结后退出（正常 0.1~0.5s，最多等 5s）
                    long deadline = System.currentTimeMillis() + 5000;
                    boolean exited = false;
                    while (System.currentTimeMillis() < deadline) {
                        try { Thread.sleep(160); } catch (Throwable ie) { break; }
                        String ps = CtlUtil.sh("ps -A -o PID,NAME 2>/dev/null | grep ' actctl$'", 1200);
                        if (ps == null || ps.trim().length() == 0) { exited = true; break; }
                    }
                    // 2) 兜底：还没退的残留控制器强杀；并直接删队列/标记文件，确保挂起请求直接作废
                    if (!exited) { try { CtlUtil.sh("pkill -9 -x actctl 2>/dev/null; true", 2000); } catch (Throwable t2) { } }
                    try {
                        java.io.File dir = new java.io.File(ctlDir);
                        String[] kills = {"ctl_ver", "shutdown.cmd", "vd_frozen", "bar_hidden", "anim_hold"};
                        for (String n : kills) { try { new java.io.File(dir, n).delete(); } catch (Throwable t3) { } }
                        java.io.File[] fs = dir.listFiles();
                        if (fs != null) {
                            for (java.io.File f : fs) {
                                if (f.getName().endsWith(".cmd")) { try { f.delete(); } catch (Throwable t3) { } }
                            }
                        }
                    } catch (Throwable t2) { }
                } catch (Throwable t) { }
                ui.post(new Runnable() {
                    public void run() {
                        try { InstallService.forceShutdown(LauncherActivity.this); } catch (Throwable t) { }
                        try { IslandOverlay.hideNow(); } catch (Throwable t) { }
                        try { TopProgress.hideNow(); } catch (Throwable t) { }
                        try { SideOverlay.hideNow(); } catch (Throwable t) { }
                        try { BarHider.restoreAsync(LauncherActivity.this); } catch (Throwable t) { }
                        try { setInstallActivityEnabled(false); } catch (Throwable t) { }
                        stopping = false;
                        activating = false;
                        launching = false;
                        lastStatus = new CtlUtil.Status();
                        jsToast("服务已彻底关闭");
                        // 不再 pm revoke：那会直接杀掉本应用进程再 am start 拉回，界面会闪切/错位。
                        // 保留 Shizuku 授权，只停控制器即可原地刷新成未激活。
                        refreshStatusAsync();
                    }
                });
            }
        }, "actctl-stop-all").start();
    }

    void launchController(final boolean force) {
        if (launching) return;
        launching = true;
        if (!activating) {
            activating = true;
            jsSetActivating(true);
        }
        setInstallActivityEnabled(true);
        final String apk = getApplicationInfo().sourceDir;
        long lut0 = 0;
        try { lut0 = getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime; } catch (Throwable t) { }
        final long myLut = lut0;
        final String ctlDir = CtlUtil.ctlDir(this);
        ui.postDelayed(actWatch, 25000);
        new Thread(new Runnable() {
            public void run() {
                boolean ok = false;
                String err = null;
                boolean rootMode = false;
                try {
                    // 重新按 UID 选一次通道（root 0 永远优先于 Shizuku 2000）
                    CtlUtil.Status sel = CtlUtil.selectChannel(false);
                    rootMode = sel.rootDirect || sel.rootShizuku;
                    if (!sel.rootDirect && !(sel.shizuku && sel.granted)) {
                        err = "激活失败：未检测到 root 权限，Shizuku 也未授权";
                    } else {
                        CtlUtil.openChainPerms();
                        String curVer = CtlUtil.sh("cat '" + ctlDir + "/ctl_ver' 2>/dev/null", 3000).trim();
                        String pids0 = CtlUtil.actctlPidList();
                        java.util.LinkedHashSet<String> p0 = CtlUtil.parseActctlPids(pids0);
                        boolean alive0 = !p0.isEmpty();
                        boolean uidSame = true;
                        if (alive0) {
                            String firstPid = p0.iterator().next();
                            int lu = CtlUtil.readProcUid(firstPid);
                            int wantUid = rootMode ? 0 : 2000;
                            if (lu >= 0 && lu != wantUid) uidSame = false;
                        }
                        if (alive0 && uidSame && !force && myLut != 0 && curVer.equals(String.valueOf(myLut))) {
                            ok = true;
                        } else {
                            String left = CtlUtil.killAllActctl();
                            if (left != null && left.length() > 0) {
                                String hint = "";
                                try {
                                    String firstPid = left.split("[,\\s]+")[0];
                                    int lu = CtlUtil.readProcUid(firstPid);
                                    int wantUid = rootMode ? 0 : 2000;
                                    if (lu >= 0 && lu != wantUid) {
                                        hint = "（残留 PID 是 uid " + lu + "，当前通道是 uid " + wantUid
                                                + " → 请重启手机后再激活）";
                                    }
                                } catch (Throwable t) { }
                                err = "激活失败：残留进程杀不掉 PID " + left + hint;
                            } else {
                                CtlUtil.sh("rm -f '" + ctlDir + "/ctl_ver'; rm -f /data/local/tmp/ac.log", 4000);
                                if (sel.rootDirect) {
                                    // 直连 root：su 进程前台持着 app_process，整个控制器 uid=0
                                    String cmd = "CLASSPATH='" + apk + "' exec app_process /system/bin --nice-name=actctl com.actctl.installer.CtlMain >/dev/null 2>&1";
                                    CtlUtil.holdCtlProc(CtlUtil.newRootProcess(cmd));
                                } else {
                                    String cmd = "CLASSPATH='" + apk + "' nohup app_process /system/bin --nice-name=actctl com.actctl.installer.CtlMain >/dev/null 2>&1 < /dev/null &";
                                    CtlUtil.holdCtlProc(CtlUtil.newRemoteProcess(new String[]{"/system/bin/sh", "-c", cmd}));
                                }
                                long deadline = System.currentTimeMillis() + 6000;
                                boolean logOk = false, verOk = false;
                                String tail = "";
                                while (System.currentTimeMillis() < deadline) {
                                    Thread.sleep(320);
                                    tail = CtlUtil.logTail(4, 240);
                                    if (tail.contains("controller set OK")) logOk = true;
                                    // ac.log 后续还会追加 vd create err 等非致命日志，tail 4 行可能把成功行顶掉 → 全文 grep 兜底
                                    if (!logOk) {
                                        String hit = CtlUtil.sh("grep -q 'controller set OK' /data/local/tmp/ac.log 2>/dev/null && echo 1 || echo 0", 2500).trim();
                                        if ("1".equals(hit)) logOk = true;
                                    }
                                    String v = CtlUtil.sh("cat '" + ctlDir + "/ctl_ver' 2>/dev/null", 3000).trim();
                                    if (myLut != 0 && v.equals(String.valueOf(myLut))) verOk = true;
                                    if (logOk && verOk) break;
                                }
                                ok = logOk && verOk;
                                if (!ok) {
                                    // 只取真正的失败信息，过滤掉无害的虚拟屏反射失败日志，避免误导
                                    String raw = CtlUtil.sh("tail -n 16 /data/local/tmp/ac.log 2>/dev/null", 3000);
                                    StringBuilder sb = new StringBuilder();
                                    if (raw != null) {
                                        for (String line : raw.split("\n")) {
                                            String l = line.trim();
                                            if (l.isEmpty() || l.contains("vd create err") || l.contains("vd precreate err")) continue;
                                            if (sb.length() > 0) sb.append(' ');
                                            sb.append(l);
                                        }
                                    }
                                    String diag = sb.length() > 0 ? sb.toString() : tail;
                                    err = "激活失败：" + (diag.length() == 0 ? "控制器进程没起来（ac.log 为空）" : abbreviate(diag, 92));
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    err = "激活失败：" + t;
                }
                final boolean fok = ok;
                final String ferr = err;
                final boolean fRoot = rootMode;
                ui.post(new Runnable() {
                    public void run() {
                        activating = false;
                        launching = false;
                        ui.removeCallbacks(actWatch);
                        if (fok) jsToast(force ? "控制器已重启" : (fRoot ? "root 服务已启动" : "shizuku 服务已启动"));
                        else if (ferr != null) jsToast(ferr);
                        refreshStatusAsync();
                    }
                });
            }
        }, "actctl-launch").start();
    }

    static String abbreviate(String s, int n) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    void tryAutoGrantOverlay() {
        if (overlayGrantTried) return;
        if (overlayGranted()) return;
        overlayGrantTried = true;
        new Thread(new Runnable() {
            public void run() {
                try { CtlUtil.sh("appops set " + getPackageName() + " SYSTEM_ALERT_WINDOW allow", 5000); } catch (Throwable t) { }
                ui.post(new Runnable() {
                    public void run() { refreshStatusAsync(); }
                });
            }
        }, "actctl-overlay-auto").start();
    }

    // =====================================================================
    // 权限 / 安装 / 自检
    // =====================================================================

    void openOverlaySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            jsToast("无法打开悬浮窗设置：" + t);
        }
    }

    void openNotificationSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable t2) {
                jsToast("无法打开通知设置");
            }
        }
    }

    void openPermissionInternal(String key) {
        if ("float".equals(key)) {
            if (overlayGranted()) jsToast("已授权悬浮窗权限");
            else openOverlaySettings();
        } else if ("notify".equals(key)) {
            if (Build.VERSION.SDK_INT >= 33 && !notifGranted()) {
                try {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
                } catch (Throwable t) {
                    openNotificationSettings();
                }
            } else {
                openNotificationSettings();
            }
        } else if ("battery".equals(key)) {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Throwable t) {
                try {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                } catch (Throwable t2) {
                    jsToast("无法打开电池优化设置");
                }
            }
        }
    }

    void pickApkInternal() {
        // v13.77：点「选择安装包」时自动用 Root / Shizuku 把 Android/data 里的更新包镜像到
        // Download/AndroidData（系统文件选择器可见），无需新增页面或控件；
        // 同步完成后直接打开系统选择器并定位到该目录，用户像平时一样选包即可。
        AndroidDataBridge.sync(this, new AndroidDataBridge.Callback() {
            public void onDone(final AndroidDataBridge.SyncResult r) {
                final boolean startInData = r != null && r.ok && r.total > 0;
                ui.post(new Runnable() {
                    public void run() {
                        if (isFinishing()) return;
                        openApkPicker(startInData);
                    }
                });
            }
        });
    }

    private void openApkPicker(boolean startInData) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        // 不再用 EXTRA_MIME_TYPES 只筛 apk/octet-stream，否则 APKS / XAPK / APKM / zip 选不到
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        if (startInData && Build.VERSION.SDK_INT >= 26) {
            try {
                Uri dir = DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents", "primary:Download/AndroidData");
                i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, dir);
            } catch (Throwable ignored) { }
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Throwable t) {
            jsToast("没有可用的文件选择器");
        }
    }

    JSONObject checkRow(String name, String desc, String value, String tone) {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("desc", desc);
            o.put("value", value);
            o.put("tone", tone);
        } catch (Throwable t) { }
        return o;
    }

    void runSelfCheckAsync() {
        new Thread(new Runnable() {
            public void run() {
                CtlUtil.Status s = CtlUtil.probe(LauncherActivity.this);
                boolean overlay = overlayGranted();
                boolean notif = notifGranted();
                boolean sideOn = InstallStore.sideEnabled(LauncherActivity.this);
                final JSONArray rows = new JSONArray();
                boolean rootId = "root".equals(s.serviceIdentity());
                if (rootId) {
                    rows.put(checkRow("Root 权限", s.rootDirect ? "uid 0 · root 管理器已授权" : "uid 0 · Shizuku 以 root 运行", "已授权", "ok"));
                    rows.put(checkRow("服务身份", "root 优先于 shizuku", "root", "ok"));
                } else {
                    rows.put(checkRow("Shizuku 服务", "跨进程通道", s.shizuku ? "运行中" : "未激活", s.shizuku ? "ok" : "bad"));
                    rows.put(checkRow("Shizuku 授权", "API 权限", s.granted ? "已授权" : "未授权", s.granted ? "ok" : "bad"));
                }
                boolean ctlOk = s.alive && s.verOk;
                String ctlVal = ctlOk ? "运行中" : (s.alive ? "版本落后" : "未激活");
                String ctlDesc = s.pid != null && s.pid.length() > 0 ? ("PID " + s.pid + " · " + s.uidLabel()) : "controller 未启动";
                rows.put(checkRow("控制器 actctl", ctlDesc, ctlVal, ctlOk ? "ok" : "bad"));
                boolean active = s.kindActive();
                rows.put(checkRow("静默安装通道", "vivo 静默位 / 自动确认兜底", active ? "就绪" : "未激活", active ? "ok" : "bad"));
                rows.put(checkRow("悬浮窗权限", "顶部弹窗、进度条与侧边按键", overlay ? "已授权" : "未授权", overlay ? "ok" : "bad"));
                rows.put(checkRow("通知权限", "安装进度与结果通知", notif ? "已开启" : "未开启", notif ? "ok" : "off"));
                rows.put(checkRow("侧边弹窗", "音量键加减选择安装 / 取消", sideOn ? "已开启" : "已关闭", sideOn ? "ok" : "off"));
                ui.post(new Runnable() {
                    public void run() {
                        evalJs("window.__app&&window.__app.showCheck&&window.__app.showCheck(" + rows.toString() + ");");
                    }
                });
            }
        }, "actctl-check").start();
    }

    void maybeAskNotifications() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            boolean granted = checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
            if (!granted && !InstallStore.askedNotif(this)) {
                InstallStore.setAskedNotif(this);
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
            }
        } catch (Throwable t) { }
    }
}