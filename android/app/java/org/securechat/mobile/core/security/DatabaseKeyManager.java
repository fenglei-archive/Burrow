package org.securechat.mobile.core.security;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.security.Key;
import java.security.KeyStore;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 社区 SQLCipher 数据库的口令管理。
 *
 * <p>随机 32 字节口令只在内存中使用；持久化到应用私有 SharedPreferences 的只有
 * Android Keystore AES-GCM 主密钥包装后的密文和 IV（"v1:ivB64:ctB64"）。
 * 口令明文、Keystore 原始密钥都不会写入磁盘或日志。</p>
 */
public final class DatabaseKeyManager {
    private static final String TAG = "BurrowDbKey";
    private static final String PREFS_NAME = "burrow_db_key_v1";
    private static final String KEY_WRAPPED = "wrapped_db_passphrase";
    private static final String KEY_ALIAS = "burrow_community_db_wrap_v1";
    private static final String PREFIX = "v1:";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int PASSPHRASE_BYTES = 32;
    private static final int GCM_TAG_BITS = 128;

    private DatabaseKeyManager() {}

    /**
     * 取出数据库口令；没有记录时生成新口令并包装保存。
     *
     * @param encryptedDbExists 已有加密库（或已完成过迁移）时为 true：此时若包装记录或
     *                          Keystore 密钥丢失，直接失败，绝不生成新密钥覆盖旧数据。
     */
    public static byte[] getOrCreate(Context context, boolean encryptedDbExists) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String stored;
        try {
            stored = prefs.getString(KEY_WRAPPED, null);
        } catch (Throwable e) {
            Log.e(TAG, "database key record read failed (" + e.getClass().getSimpleName() + ")");
            throw new DatabaseEncryptionException("无法读取数据库密钥记录，保留现有数据库不覆盖", e);
        }
        if (stored != null) {
            try {
                byte[] passphrase = unwrap(stored);
                if (passphrase == null || passphrase.length != PASSPHRASE_BYTES) {
                    throw new IllegalStateException("unexpected wrapped key length");
                }
                return passphrase;
            } catch (Throwable e) {
                Log.e(TAG, "database key unwrap failed (" + e.getClass().getSimpleName()
                        + "); encrypted database left untouched");
                throw new DatabaseEncryptionException(
                        "数据库密钥不可用（Keystore 密钥丢失或密文无法解密），保留现有数据库不覆盖", e);
            }
        }
        if (encryptedDbExists) {
            Log.e(TAG, "encrypted database exists but wrapped key record is missing");
            throw new DatabaseEncryptionException(
                    "加密数据库存在但包装密钥记录缺失，保留现有数据库不覆盖");
        }
        try {
            byte[] passphrase = new byte[PASSPHRASE_BYTES];
            new SecureRandom().nextBytes(passphrase);
            String wrapped = wrap(passphrase);
            if (!prefs.edit().putString(KEY_WRAPPED, wrapped).commit()) {
                throw new DatabaseEncryptionException("无法保存数据库密钥密文（SharedPreferences 提交失败）");
            }
            return passphrase;
        } catch (DatabaseEncryptionException e) {
            throw e;
        } catch (Throwable e) {
            Log.e(TAG, "database key creation failed (" + e.getClass().getSimpleName() + ")");
            throw new DatabaseEncryptionException(
                    "无法创建数据库加密密钥（Android Keystore 不可用）", e);
        }
    }

    private static String wrap(byte[] passphrase) throws Exception {
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey(true));
        byte[] iv = cipher.getIV();
        byte[] ciphertext = cipher.doFinal(passphrase);
        return PREFIX + Base64.encodeToString(iv, Base64.NO_WRAP)
                + ":" + Base64.encodeToString(ciphertext, Base64.NO_WRAP);
    }

    private static byte[] unwrap(String stored) throws Exception {
        if (!stored.startsWith(PREFIX)) throw new IllegalArgumentException("unsupported key format");
        String[] parts = stored.substring(PREFIX.length()).split(":", -1);
        if (parts.length != 2) throw new IllegalArgumentException("bad key format");
        byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
        byte[] ciphertext = Base64.decode(parts[1], Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(false), new GCMParameterSpec(GCM_TAG_BITS, iv));
        return cipher.doFinal(ciphertext);
    }

    private static SecretKey wrappingKey(boolean create) throws Exception {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
        keyStore.load(null);
        Key existing = keyStore.getKey(KEY_ALIAS, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;
        if (existing != null) throw new IllegalStateException("keystore alias is not a secret key");
        if (!create) throw new IllegalStateException("keystore wrapping key is missing");
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }
}
