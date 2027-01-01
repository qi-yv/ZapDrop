package com.actctl.installer;

import android.content.Context;

import java.io.File;

/**
 * 弹窗期间隐藏状态栏里的时间/电池/图标（vivo 状态栏图层 151000 高于第三方悬浮窗 111000，盖不住）：
 * 顶层没有 Activity 时不能用 WindowInsetsController（policy_control immersive 在 vivo 上实测无效），
 * 改用 Shizuku（uid 2000）执行 `cmd statusbar send-disable-flag clock system-icons notification-icons`
 * 让 SystemUI 把状态栏内容隐藏（壁纸透出来，弹窗卡片贴顶悬浮），弹窗收起/安装结束 `send-disable-flag none` 立即恢复。
 * 防呆：设置时写 bar_hidden 标记文件；本进程异常死亡没恢复时，控制器下次启动看到标记会自动还原。
 */
final class BarHider {
    private static final String MARK = "bar_hidden";
    static final String CMD_HIDE = "cmd statusbar send-disable-flag clock system-icons notification-icons";
    static final String CMD_RESTORE = "cmd statusbar send-disable-flag none";

    private BarHider() { }

    static void hideAsync(final Context c) {
        final Context app = c.getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                try {
                    File m = new File(CtlUtil.ctlDir(app), MARK);
                    if (m.getParentFile() != null) m.getParentFile().mkdirs();
                    if (!m.exists()) m.createNewFile();
                    try { android.system.Os.chmod(m.getAbsolutePath(), 0666); } catch (Throwable t) { }
                } catch (Throwable t) { }
                try { CtlUtil.sh(CMD_HIDE, 3000); } catch (Throwable t) { }
            }
        }, "actctl-bar-hide").start();
    }

    static void restoreAsync(final Context c) {
        final Context app = c.getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                try { CtlUtil.sh(CMD_RESTORE, 3000); } catch (Throwable t) { }
                try { new File(CtlUtil.ctlDir(app), MARK).delete(); } catch (Throwable t) { }
            }
        }, "actctl-bar-restore").start();
    }
}