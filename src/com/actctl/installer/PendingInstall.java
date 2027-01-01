package com.actctl.installer;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * InstallActivity → InstallService 的进程内交接箱（同一 App 进程）：
 * Activity 解析完暂存 APK 后把本次会话数据放在这里，启动 InstallService 后立刻 finish()；
 * 之后确认弹窗、状态栏隐藏、静默安装、完成态全部由前台服务接管（顶层没有 Activity，
 * Android 13 的 ActivityRecordInputSink 才不会拦截弹窗外的触摸）。
 */
final class PendingInstall {
    static final ArrayList<String> paths = new ArrayList<String>();
    static final ArrayList<String> names = new ArrayList<String>();
    static final ArrayList<String> tokens = new ArrayList<String>();
    static final ArrayList<String> metas = new ArrayList<String>();
    static final ArrayList<IslandOverlay.ConfirmItem> confirmItems = new ArrayList<IslandOverlay.ConfirmItem>();
    static final ArrayList<File> files = new ArrayList<File>();

    private PendingInstall() { }

    static synchronized void set(List<String> p, List<String> n, List<String> t, List<String> m,
                                 List<IslandOverlay.ConfirmItem> ci, List<File> fs) {
        clear();
        if (p != null) paths.addAll(p);
        if (n != null) names.addAll(n);
        if (t != null) tokens.addAll(t);
        if (m != null) metas.addAll(m);
        if (ci != null) confirmItems.addAll(ci);
        if (fs != null) files.addAll(fs);
    }

    static synchronized boolean hasItems() {
        return !paths.isEmpty() && !confirmItems.isEmpty();
    }

    static synchronized void deleteFiles() {
        for (File f : files) {
            try { if (f != null) { ApkCleanup.forget(f); f.delete(); } } catch (Throwable t) { }
        }
        files.clear();
    }

    static synchronized void clear() {
        paths.clear();
        names.clear();
        tokens.clear();
        metas.clear();
        confirmItems.clear();
        files.clear();
    }
}