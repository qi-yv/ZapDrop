package com.actctl.installer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * v13.55：控制器运行期间的常驻前台服务（激活时由主页前台启动）。
 * 作用：让 App 进程保持前台服务优先级、不被 vivo 冻结/回收，控制器发出的「无法接管安装」广播才能 100% 送达并弹悬浮窗。
 * 也兼容直接带 t/b 启动来显示提示卡（2 秒自动收起）。
 */
public class NoticeService extends Service {
    static final String ACTION_NOTICE = "com.actctl.installer.action.NOTICE";
    static final String ACTION_KEEP = "com.actctl.installer.action.KEEP_ALIVE";
    private static final String CH_ID = "actctl_notice";
    private static final int NOTI_ID = 9911;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable stopTask = new Runnable() {
        public void run() {
            try { IslandOverlay.hideNow(); } catch (Throwable t) { }
            try { stopSelf(); } catch (Throwable t) { }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureChannel() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CH_ID, "安装安全服务", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable t) { }
    }

    private void goForeground(boolean keep) {
        try {
            Notification.Builder nb;
            if (Build.VERSION.SDK_INT >= 26) nb = new Notification.Builder(this, CH_ID);
            else nb = new Notification.Builder(this);
            nb.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(keep ? "ZapDrop运行中" : "无法接管安装")
                    .setContentText(keep ? "安装安全检测与接管服务运行中" : "已交给系统安装器处理")
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setCategory(Notification.CATEGORY_SERVICE);
            startForeground(NOTI_ID, nb.build());
        } catch (Throwable t) { }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureChannel();
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_KEEP.equals(action)) {
            ui.removeCallbacks(stopTask);
            goForeground(true);
            return START_STICKY;
        }
        goForeground(false);
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String t = intent.getStringExtra("t");
        String b = intent.getStringExtra("b");
        ui.removeCallbacks(stopTask);
        try {
            IslandOverlay.showError(this,
                    t == null ? "无法接管安装" : t,
                    b == null ? "" : b,
                    new Runnable() {
                        public void run() {
                            IslandOverlay.hidePop(null);
                        }
                    });
        } catch (Throwable th) {
        }
        ui.postDelayed(stopTask, 2400L);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        ui.removeCallbacks(stopTask);
        try { stopForeground(true); } catch (Throwable t) { }
        super.onDestroy();
    }
}
