package org.securechat.mobile.core.sync;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import org.securechat.mobile.core.Event;

/**
 * 事件/正文的稳定 SHA-256 摘要工具。
 *
 * <p>{@link #hashEvent(Event)} 对 {@link Event#signingMaterial()} 做摘要，
 * 因此不依赖事件 id 和签名字节；同一事件内容在不同设备/传输层得到相同结果，
 * 可直接作为下一条同作者事件的 prevHash。签名覆盖 prevHash，因此摘要链和签名链
 * 互相绑定。</p>
 */
public final class EventHasher {
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final byte[] EMPTY = new byte[0];

    private EventHasher() {}

    /**
     * 对事件签名原文做 SHA-256，返回 64 位小写十六进制字符串。
     */
    public static String hashEvent(Event event) {
        if (event == null) throw new IllegalArgumentException("event");
        return sha256Hex(event.signingMaterial());
    }

    /**
     * 对不透明 payload 做 SHA-256。null 与空 payload 一致。
     */
    public static String hashPayload(byte[] payload) {
        return sha256Hex(payload == null ? EMPTY : payload);
    }

    /**
     * 同 {@link #hashEvent(Event)}，用于表达“前一条事件摘要”的意图。
     */
    public static String hashPrev(Event previousEvent) {
        return hashEvent(previousEvent);
    }

    /**
     * 通用 SHA-256 十六进制工具。每次调用创建独立 MessageDigest，线程安全。
     */
    public static String sha256Hex(byte[] bytes) {
        if (bytes == null) throw new IllegalArgumentException("bytes");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xff;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0f];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
