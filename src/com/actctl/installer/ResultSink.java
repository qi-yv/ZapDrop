package com.actctl.installer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import java.io.File;
import java.io.FileOutputStream;

/** 接收 PackageInstaller 会话结果广播，落盘到外部 files 目录供 shell 读取（诊断用） */
public class ResultSink extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("action=").append(intent.getAction()).append('\n');
            Bundle b = intent.getExtras();
            if (b != null) {
                for (String k : b.keySet()) {
                    sb.append(k).append('=').append(b.get(k)).append('\n');
                }
            }
            String token = null;
            try { token = intent.getStringExtra("actctl_token"); } catch (Throwable ignored) { }
            String fileName = "session_result.txt";
            if (token != null && token.length() > 0) {
                fileName = "session_result_" + token.replaceAll("[^A-Za-z0-9_-]", "_") + ".txt";
            }
            File dir = context.getExternalFilesDir(null);
            if (dir == null) dir = context.getFilesDir();
            File f = new File(dir, fileName);
            FileOutputStream fo = new FileOutputStream(f);
            fo.write(sb.toString().getBytes("UTF-8"));
            fo.flush();
            fo.close();
            f.setReadable(true, false);
            f.setWritable(true, false);
            try {
                Runtime.getRuntime().exec(new String[]{"chmod", "0666", f.getAbsolutePath()}).waitFor();
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            // swallow
        }
    }
}