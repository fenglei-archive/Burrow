package org.securechat.mobile.core.security;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * JSON 状态文件的统一读写层。运行时配置加解密回调后写成密文文件；
 * 没有配置回调时（纯 JVM 导入测试）继续按明文读写。
 */
public final class JsonFileCodec {
    public interface Crypto {
        String encrypt(String plain) throws Exception;
        String decrypt(String stored) throws Exception;
    }

    private static final String HEADER = "BURROW-JSON-V1\n";
    private static volatile Crypto crypto;

    private JsonFileCodec() {}

    public static void setCrypto(Crypto c) {
        crypto = c;
    }

    public static boolean isEncrypted(File file) {
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            return text.startsWith(HEADER);
        } catch (Throwable e) {
            return false;
        }
    }

    public static String readText(File file) throws IOException {
        if (file == null) throw new IOException("file is null");
        String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        if (!text.startsWith(HEADER)) return text;
        Crypto c = crypto;
        if (c == null) throw new IOException("encrypted JSON state requires configured crypto");
        try {
            return c.decrypt(text.substring(HEADER.length()));
        } catch (Throwable e) {
            throw new IOException("cannot decrypt JSON state: " + file.getName(), e);
        }
    }

    public static void writeText(File file, String text) throws Exception {
        if (file == null) throw new IOException("file is null");
        Crypto c = crypto;
        String out;
        if (c == null) {
            out = text;
        } else {
            out = HEADER + c.encrypt(text);
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(file, false)) {
            fos.write(out.getBytes(StandardCharsets.UTF_8));
        }
    }
}
