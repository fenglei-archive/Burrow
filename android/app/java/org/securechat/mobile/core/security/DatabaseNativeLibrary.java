package org.securechat.mobile.core.security;

import android.util.Log;

/**
 * SQLCipher 原生库加载器（net.zetetic:sqlcipher-android:4.7.2）。
 *
 * <p>该版本的 AAR 不自动调用 System.loadLibrary，需要在任何 SQLCipher 类使用前
 * 显式加载 "sqlcipher"（libsqlcipher.so）。加载失败只记录错误并抛异常，
 * 绝不回退到 Android 明文 SQLite。</p>
 */
public final class DatabaseNativeLibrary {
    private static final String TAG = "BurrowDbNative";
    private static final boolean LOADED;

    static {
        boolean ok = false;
        try {
            System.loadLibrary("sqlcipher");
            ok = true;
        } catch (Throwable e) {
            Log.e(TAG, "loadLibrary(\"sqlcipher\") failed: " + e.getClass().getSimpleName());
        }
        LOADED = ok;
    }

    private DatabaseNativeLibrary() {}

    public static void ensureLoaded() {
        if (!LOADED) {
            throw new DatabaseEncryptionException("SQLCipher 原生库 libsqlcipher.so 加载失败，数据库保持未打开");
        }
    }
}
