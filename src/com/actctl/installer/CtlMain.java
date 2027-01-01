package com.actctl.installer;

import android.os.Looper;

/**
 * app_process 入口（由 Shizuku 以 shell/uid 2000 身份拉起）：
 *   CLASSPATH=<本 APK> app_process /system/bin --nice-name=actctl com.actctl.installer.CtlMain
 * 启动 CtlCore（注册 IActivityController + 命令队列/安装执行），随后停在主 Looper 上保活进程。
 */
public class CtlMain {
    public static void main(String[] args) {
        try {
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        } catch (Throwable t) {
        }
        try {
            CtlCore.getShellCtx(); // 主线程里先建好 shell Context（ActivityThread.getSystemContext），供静默安装用
        } catch (Throwable t) {
        }
        CtlCore.start();
        try {
            Looper.loop();
        } catch (Throwable t) {
        }
    }
}