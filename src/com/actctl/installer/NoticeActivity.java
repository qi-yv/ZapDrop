package com.actctl.installer;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

/**
 * v13.57：由控制器通过 root（su）执行 `am start` 拉起。
 * 目的：vivo 会在 App 退后台约 5 秒后强制 PACKAGE_FREEZE（前台服务也拦不住，被冻结后广播会被系统直接跳过）。
 * 但 root 的 am start 能稳定把 App 唤醒/拉到前台，因此用这个透明 Activity 唤醒进程后立刻挂系统悬浮窗提示卡并自行结束，
 * 让系统安装器留在下面，提示卡浮在最上面；2 秒自动收起由 IslandOverlay.showError 处理。
 */
public class NoticeActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        } catch (Throwable t) { }
        final String title = getIntent() != null ? getIntent().getStringExtra("t") : null;
        final String body = getIntent() != null ? getIntent().getStringExtra("b") : null;
        final android.content.Context app = getApplicationContext();
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            public void run() {
                try {
                    IslandOverlay.showError(app,
                            title == null ? "无法接管安装" : title,
                            body == null ? "" : body,
                            new Runnable() {
                                public void run() {
                                    IslandOverlay.hidePop(null);
                                }
                            });
                } catch (Throwable t) { }
                finish();
                try { overridePendingTransition(0, 0); } catch (Throwable t) { }
            }
        });
    }
}
