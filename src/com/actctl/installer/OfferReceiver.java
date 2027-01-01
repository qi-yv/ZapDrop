package com.actctl.installer;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

/**
 * v12.15：控制器放行「交给系统安装器」的同时广播过来。
 * 1) 先把原 App 任务拉回前台（系统安装器已经悄悄起在后台），避免系统安装器界面闪出来；
 * 2) 再拉起 1×1 透明 InstallActivity 显示顶部灵动岛提示卡（真实悬浮窗，不是截图）。
 */
public class OfferReceiver extends BroadcastReceiver {
    static final String ACTION = "com.actctl.installer.action.SHOW_OFFER_FLOAT";
    /** v13.52：无法接管安装提示，直接由广播接收器拉悬浮窗（不启动 Activity，避开后台启动 Activity 被系统拦截导致弹窗时有时无） */
    static final String ACTION_NOTICE = "com.actctl.installer.action.TAKEOVER_FAILED_OVERLAY";
    /** 立即执行；控制器在广播前已经把系统窗口/转场动画缩放临时压 0（v12.15 holdSystemTransitions），切回原 App 瞬时完成 */
    static final long SETTLE_DELAY_MS = 0L;

    @Override
    public void onReceive(final Context context, final Intent intent) {
        try {
            if (intent == null) return;
            if (ACTION_NOTICE.equals(intent.getAction())) {
                final String t = intent.getStringExtra("t");
                final String b = intent.getStringExtra("b");
                final Context app = context.getApplicationContext();
                final PendingResult pr = goAsync();
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    public void run() {
                        try {
                            IslandOverlay.showError(app,
                                    t == null ? "无法接管安装" : t,
                                    b == null ? "" : b,
                                    new Runnable() {
                                        public void run() {
                                            IslandOverlay.hidePop(null);
                                        }
                                    });
                        } catch (Throwable th) {
                        } finally {
                            // 让进程多活过 2 秒自动收起，避免悬浮窗还没收起就被回收
                            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                                public void run() {
                                    try { pr.finish(); } catch (Throwable th) { }
                                }
                            }, 2300L);
                        }
                    }
                });
                return;
            }
            if (!ACTION.equals(intent.getAction())) return;
            final int origTask = intent.getIntExtra("orig", -1);
            final String l = intent.getStringExtra("l");
            final String b = intent.getStringExtra("b");
            final String a = intent.getStringExtra("a");
            final int inst = intent.getIntExtra("inst", -1);
            final boolean hold = intent.getBooleanExtra("hold", false);
            final boolean vd = intent.getBooleanExtra("vd", false);
            final PendingResult pr = goAsync();
            final Context ctx = context.getApplicationContext();
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                public void run() {
                    try {
                        if (!hold && origTask > 0) {
                            try {
                                ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                                if (am != null) {
                                    android.app.ActivityOptions opts = android.app.ActivityOptions.makeCustomAnimation(ctx, 0, 0);
                                    am.moveTaskToFront(origTask, ActivityManager.MOVE_TASK_NO_USER_ACTION, opts.toBundle());
                                }
                            } catch (Throwable t) { }
                        }
                        Intent i = new Intent(ctx, InstallActivity.class);
                        i.setAction(InstallActivity.ACTION_OFFER_FLOAT);
                        i.putExtra("l", l);
                        i.putExtra("b", b);
                        i.putExtra("a", a);
                        i.putExtra("inst", inst);
                        i.putExtra("orig", origTask);
                        i.putExtra("hold", hold);
                        i.putExtra("vd", vd);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
                        ctx.startActivity(i);
                    } catch (Throwable t) {
                    } finally {
                        try { pr.finish(); } catch (Throwable t) { }
                    }
                }
            }, SETTLE_DELAY_MS);
        } catch (Throwable t) { }
    }
}