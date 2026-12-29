package org.securechat.mobile.core.security;

import android.content.Context;
import android.util.Log;

import java.io.File;

/** 把 GroupController 的 JSON 状态文件接入 SecretVault 加解密。 */
public final class SecureJsonCrypto {
    private static final String TAG = "BurrowJson";
    private static volatile Context appContext;
    private static volatile boolean installed;

    private SecureJsonCrypto() {}

    public static synchronized void install(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        appContext = app;
        JsonFileCodec.setCrypto(new JsonFileCodec.Crypto() {
            @Override
            public String encrypt(String plain) throws Exception {
                Context c = appContext;
                if (c == null) throw new IllegalStateException("context not ready");
                return SecretVault.encrypt(c, plain);
            }

            @Override
            public String decrypt(String stored) throws Exception {
                Context c = appContext;
                if (c == null) throw new IllegalStateException("context not ready");
                return SecretVault.decrypt(c, stored);
            }
        });
        installed = true;
    }

    /**
     * 将旧的明文状态文件改写成密文；不触碰 profile 目录和纯文本摘要文件。
     * 文件已经带加密头时跳过，可重复执行。
     */
    public static void encryptExistingState(Context context, File filesDir) {
        if (context == null || filesDir == null) return;
        install(context);
        if (!installed) return;
        File[] files = filesDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.isFile() || !isStateFile(f.getName())) continue;
            try {
                if (JsonFileCodec.isEncrypted(f)) continue;
                String plain = JsonFileCodec.readText(f);
                JsonFileCodec.writeText(f, plain);
            } catch (Throwable e) {
                Log.w(TAG, "state file encryption skipped: " + f.getName() + " ("
                        + e.getClass().getSimpleName() + ")");
            }
        }
    }

    private static boolean isStateFile(String name) {
        if (name == null) return false;
        return name.equals("group_role.json")
                || name.equals("group_host.json")
                || name.equals("private_contacts.json")
                || name.equals("dm_local.json")
                || name.startsWith("group_key_") && name.endsWith(".json")
                || name.startsWith("group_peers_") && name.endsWith(".json");
    }
}
