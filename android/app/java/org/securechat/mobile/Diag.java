package org.securechat.mobile;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/** 轻量诊断日志：保存在应用私有目录，启动时显示在界面底部。 */
public final class Diag {
    private static final Object LOCK = new Object();
    private Diag() {}

    public static void log(Context context, String msg) {
        synchronized (LOCK) {
            try {
                File f = new File(context.getFilesDir(), "diag.log");
                byte[] line = (new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date())
                        + " " + msg + "\n").getBytes(StandardCharsets.UTF_8);
                byte[] old = f.exists() ? readAll(f) : new byte[0];
                byte[] merged = new byte[old.length + line.length];
                System.arraycopy(old, 0, merged, 0, old.length);
                System.arraycopy(line, 0, merged, old.length, line.length);
                if (merged.length > 12000) {
                    merged = Arrays.copyOfRange(merged, merged.length - 8000, merged.length);
                }
                FileOutputStream out = new FileOutputStream(f, false);
                try {
                    out.write(merged);
                } finally {
                    out.close();
                }
            } catch (Throwable ignored) {}
        }
    }

    public static String read(Context context, int maxChars) {
        synchronized (LOCK) {
            try {
                File f = new File(context.getFilesDir(), "diag.log");
                if (!f.exists()) return "";
                String s = new String(readAll(f), StandardCharsets.UTF_8).trim();
                if (s.length() > maxChars) s = s.substring(s.length() - maxChars);
                return s;
            } catch (Throwable e) {
                return "";
            }
        }
    }

    private static byte[] readAll(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }
}
