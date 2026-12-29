package org.securechat.mobile;

import android.app.Application;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;

public class CrashApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Diag.log(this, "Application.onCreate");
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
            StringWriter sw = new StringWriter();
            ex.printStackTrace(new PrintWriter(sw));
            String trace = sw.toString();
            Diag.log(this, "UNCAUGHT " + thread.getName() + ": " + trace);
            exportCrash(thread.getName(), trace);
            if (prev != null) prev.uncaughtException(thread, ex);
        });
    }

    /** 崩溃瞬间把堆栈和诊断日志写到公共下载目录，便于排查（不依赖下次启动）。 */
    private void exportCrash(String threadName, String trace) {
        try {
            String text = "thread=" + threadName + "\n" + trace
                    + "\n--- diag ---\n" + Diag.read(this, 5000);
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME,
                        "securechat-crash-" + System.currentTimeMillis() + ".txt");
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/DSH-Go");
                Uri uri = getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        try {
                            os.write(text.getBytes(StandardCharsets.UTF_8));
                        } finally {
                            os.close();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }
}
