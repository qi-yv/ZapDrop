package com.actctl.installer;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.util.ArrayList;

/** 结果卡片兜底页：没有悬浮窗权限时，用透明 Activity 弹同一张结果卡（仿 AEGIS InstallResultActivity） */
public class ResultActivity extends Activity {
    static final String EXTRA_OK = "ok_names";
    static final String EXTRA_FAIL = "fail_lines";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(0));
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams a = w.getAttributes();
        a.dimAmount = 0.58f;
        w.setAttributes(a);

        ArrayList<String> ok = getIntent().getStringArrayListExtra(EXTRA_OK);
        ArrayList<String> fail = getIntent().getStringArrayListExtra(EXTRA_FAIL);
        if (ok == null) ok = new ArrayList<String>();
        if (fail == null) fail = new ArrayList<String>();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.argb(150, 0, 0, 0));
        int p = Ui.dp(this, 22);
        root.setPadding(p, Ui.dp(this, 34), p, Ui.dp(this, 34));
        root.setClickable(true);
        View card = OverlayResult.buildCard(this, ok, fail, new Runnable() {
            public void run() {
                finish();
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        root.addView(card, lp);
        setContentView(root);
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        overridePendingTransition(0, 0);
    }
}