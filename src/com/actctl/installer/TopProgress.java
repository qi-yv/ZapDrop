package com.actctl.installer;

import android.content.Context;

/**
 * 顶部进度浮条 —— 已并入 IslandOverlay（同一个灵动岛悬浮窗：
 * 确认卡 → 原地变成 L3 安装进度 → 完成绿条 + 钩子）。
 * 这里只保留 InstallService 用的薄适配接口。
 */
final class TopProgress {
    static final long HOLD_MS = 2000L;

    private TopProgress() { }

    static boolean available(Context c) {
        return IslandOverlay.available(c);
    }

    static void note(Context c, String s) {
        IslandOverlay.note(c, s);
    }

    static boolean isShowing() {
        return IslandOverlay.isShowing();
    }

    /** 服务启动时调用：确保灵动岛处于「安装中」态（确认弹窗点安装时已原地变形） */
    static boolean show(Context context) {
        return IslandOverlay.beginInstall(context, null);
    }

    /** v13.36：带上本次实际要安装的应用名，安全检测通过后叠片进度卡可还原为对应图标 */
    static boolean show(Context context, java.util.List<String> labels) {
        return IslandOverlay.beginInstall(context, labels);
    }

    /** 安装中刷新：idx 从 1 开始，pct 为总体进度 0–100（浮点，视图里逐帧缓动） */
    static void update(int idx, int total, String name, float pct) {
        IslandOverlay.updateProgress(idx, total, name, pct);
    }

    /** 结束态：全部成功 ✓ / 部分 ✕? / 失败 ✕；停留 holdMs 后缩回胶囊消失，返回是否用浮层展示了结果 */
    static boolean done(Context context, int okN, int failN, String failReason, Runnable onHidden, long holdMs) {
        return IslandOverlay.done(context, okN, failN, failReason, onHidden, holdMs);
    }

    /** 提前收起顶部完成卡（安装完成后的侧窗选「关闭 / 打开」时），缩回后执行 after */
    static void hidePop(Runnable after) {
        IslandOverlay.hidePop(after);
    }

    static void hideNow() {
        IslandOverlay.hideNow();
    }
}